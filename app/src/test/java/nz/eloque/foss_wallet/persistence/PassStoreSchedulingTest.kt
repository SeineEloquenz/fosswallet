package nz.eloque.foss_wallet.persistence

import android.content.Context
import androidx.core.content.edit
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.WorkManager
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import nz.eloque.foss_wallet.api.PassbookApi
import nz.eloque.foss_wallet.api.UpdateContent
import nz.eloque.foss_wallet.api.UpdateResult
import nz.eloque.foss_wallet.api.UpdateScheduler
import nz.eloque.foss_wallet.model.OriginalPass
import nz.eloque.foss_wallet.model.Pass
import nz.eloque.foss_wallet.model.PassImages
import nz.eloque.foss_wallet.model.PassType
import nz.eloque.foss_wallet.model.PassWithLocalization
import nz.eloque.foss_wallet.notifications.NotificationService
import nz.eloque.foss_wallet.parsing.PassParser
import nz.eloque.foss_wallet.persistence.loader.PassLoadResult
import nz.eloque.foss_wallet.persistence.loader.PassLoader
import nz.eloque.foss_wallet.persistence.localization.PassLocalizationRepository
import nz.eloque.foss_wallet.persistence.pass.PassRepository
import nz.eloque.foss_wallet.shortcut.ShortcutService
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.stubbing.Answer
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PassStoreSchedulingTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prefs = context.getSharedPreferences("pass-store-scheduling-test", Context.MODE_PRIVATE)
    private val settings = SettingsStore(prefs)
    private val workManager = mock(WorkManager::class.java)
    private val notificationService = mock(NotificationService::class.java)
    private val passbookApi = mock(PassbookApi::class.java)
    private val addedAt = Instant.parse("2026-01-01T00:00:00Z")
    private val deviceId = UUID.fromString("00000000-0000-0000-0000-000000000001")

    private lateinit var db: WalletDb
    private lateinit var passRepository: PassRepository
    private lateinit var localizationRepository: PassLocalizationRepository
    private lateinit var scheduler: UpdateScheduler
    private lateinit var passStore: PassStore

    @Before
    fun setUp() {
        prefs.edit { clear() }
        db =
            Room
                .inMemoryDatabaseBuilder(context, WalletDb::class.java)
                .setDriver(AndroidSQLiteDriver())
                .build()
        passRepository = PassRepository(context, db.passDao())
        localizationRepository = PassLocalizationRepository(db.localizationDao())
        scheduler = UpdateScheduler(passRepository, settings) { workManager }
        passStore = store()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun store(
        api: PassbookApi = passbookApi,
        notifications: NotificationService = notificationService,
        updateScheduler: UpdateScheduler = scheduler,
    ): PassStore =
        PassStore(
            context,
            object : TransactionalExecutor {
                override suspend fun <T> runTransactionally(callable: suspend () -> T): T = callable()
            },
            notifications,
            passRepository,
            localizationRepository,
            updateScheduler,
            mock(ShortcutService::class.java),
            api,
        )

    private fun enqueued(manager: WorkManager = workManager) =
        mockingDetails(manager).invocations.filter { it.method.name == "enqueueUniquePeriodicWork" }

    private fun canceled(manager: WorkManager = workManager) =
        mockingDetails(manager).invocations.filter { it.method.name == "cancelUniqueWork" }

    private fun notifications() = mockingDetails(notificationService).invocations.filter { it.method.name == "post" }

    private fun pass(
        id: String,
        updatable: Boolean = true,
        description: String = "desc",
    ): Pass =
        Pass(
            id = id,
            description = description,
            formatVersion = 1,
            organization = "org",
            serialNumber = "serial-$id",
            type = PassType.Generic,
            barCodes = emptySet(),
            addedAt = addedAt,
            deviceId = deviceId,
            webServiceUrl = if (updatable) "https://example.com" else null,
            authToken = if (updatable) "token" else null,
            passTypeIdentifier = if (updatable) "pass.type" else null,
        )

    private fun loadResult(pass: Pass): PassLoadResult =
        PassLoadResult(
            PassWithLocalization(pass, emptyList()),
            PassImages(emptyMap()),
            OriginalPass(byteArrayOf(1)),
        )

    private fun pkpass(
        serialNumber: String,
        webServiceUrl: String?,
        balance: String,
        changeMessage: String? = "Balance changed",
    ): ByteArray {
        val field =
            JSONObject()
                .put("key", "balance")
                .put("label", "Balance")
                .put("value", balance)
        changeMessage?.let { field.put("changeMessage", it) }
        val passJson =
            JSONObject()
                .put("formatVersion", 1)
                .put("description", "Example")
                .put("organizationName", "Org")
                .put("serialNumber", serialNumber)
                .put("passTypeIdentifier", "pass.type")
                .put("eventTicket", JSONObject().put("primaryFields", JSONArray().put(field)))
        if (webServiceUrl != null) {
            passJson
                .put("webServiceURL", webServiceUrl)
                .put("authenticationToken", "token")
        }
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("pass.json"))
            zip.write(passJson.toString().toByteArray())
            zip.closeEntry()
        }
        return bytes.toByteArray()
    }

    private fun parse(
        bytes: ByteArray,
        id: String,
    ): Pass = PassLoader(PassParser()).load(bytes, id, addedAt, deviceId).pass.pass

    private fun balanceOf(pass: Pass): String =
        pass
            .primaryFields
            .first()
            .content
            .prettyPrint()

    @Test
    fun `reimport keeps healthy schedule without replacing it`() =
        runTest {
            settings.enableSync(true)
            val original = pass("reimport")
            passStore.add(loadResult(original))
            clearInvocations(workManager)

            passStore.add(loadResult(original.copy(description = "changed")))

            val call = enqueued().single()
            assertEquals(original.id, call.arguments[0])
            assertEquals(ExistingPeriodicWorkPolicy.KEEP, call.arguments[1])
            assertTrue(canceled().isEmpty())
        }

    @Test
    fun `reimport that removes update eligibility cancels stale work`() =
        runTest {
            settings.enableSync(true)
            val original = pass("removed")
            passStore.add(loadResult(original))
            clearInvocations(workManager)

            passStore.add(loadResult(original.copy(webServiceUrl = null, authToken = null, passTypeIdentifier = null)))

            assertTrue(enqueued().isEmpty())
            assertEquals(original.id, canceled().single().arguments[0])
        }

    @Test
    fun `reimport that gains update eligibility schedules work`() =
        runTest {
            settings.enableSync(true)
            val original = pass("gained", updatable = false)
            passStore.add(loadResult(original))
            assertTrue(enqueued().isEmpty())

            passStore.add(
                loadResult(
                    original.copy(
                        webServiceUrl = "https://example.com",
                        authToken = "token",
                        passTypeIdentifier = "pass.type",
                    ),
                ),
            )

            val call = enqueued().single()
            assertEquals(original.id, call.arguments[0])
            assertEquals(ExistingPeriodicWorkPolicy.KEEP, call.arguments[1])
        }

    @Test
    fun `deleting a pass cancels its scheduled update`() =
        runTest {
            settings.enableSync(true)
            val original = pass("delete")
            passStore.add(loadResult(original))
            clearInvocations(workManager)

            passStore.delete(original)

            assertEquals(original.id, canceled().single().arguments[0])
        }

    @Test
    fun `successful update keeps healthy schedule without replacing it`() =
        runTest {
            val server = MockWebServer()
            server.start()
            try {
                val serviceUrl = server.url("/").toString().trimEnd('/')
                val oldPass = parse(pkpass("serial-keep", serviceUrl, "10"), "update-keep")
                passRepository.insert(oldPass, PassImages(emptyMap()), null)
                settings.enableSync(true)
                scheduler.scheduleUpdate(oldPass)
                clearInvocations(workManager)
                server.enqueue(
                    MockResponse
                        .Builder()
                        .code(200)
                        .body(Buffer().write(pkpass("serial-keep", serviceUrl, "20")))
                        .build(),
                )

                val result = store(api = PassbookApi()).update(oldPass)

                assertTrue(result is UpdateResult.Success)
                assertTrue((result as UpdateResult.Success).content is UpdateContent.Pass)
                assertEquals("20", balanceOf(db.passDao().findById(oldPass.id)!!.pass))
                assertEquals(1, notifications().size)
                val call = enqueued().single()
                assertEquals(oldPass.id, call.arguments[0])
                assertEquals(ExistingPeriodicWorkPolicy.KEEP, call.arguments[1])
                assertTrue(canceled().isEmpty())
            } finally {
                server.close()
            }
        }

    @Test
    fun `successful update that removes eligibility cancels only after persistence and notifications`() =
        runTest {
            val server = MockWebServer()
            server.start()
            try {
                val serviceUrl = server.url("/").toString().trimEnd('/')
                val oldPass = parse(pkpass("serial-cancel", serviceUrl, "10"), "update-cancel")
                passRepository.insert(oldPass, PassImages(emptyMap()), null)
                settings.enableSync(true)
                val events = mutableListOf<String>()
                val manager =
                    mock(
                        WorkManager::class.java,
                        Answer { invocation ->
                            if (invocation.method.name == "cancelUniqueWork") {
                                events.add("cancel:${invocation.arguments[0]}")
                            }
                            null
                        },
                    )
                val notifications =
                    mock(
                        NotificationService::class.java,
                        Answer { invocation ->
                            when (invocation.method.name) {
                                "post" -> {
                                    events.add("notify:${invocation.arguments[0]}")
                                    null
                                }
                                else -> null
                            }
                        },
                    )
                val customScheduler = UpdateScheduler(passRepository, settings) { manager }
                val customStore = store(api = PassbookApi(), notifications = notifications, updateScheduler = customScheduler)
                server.enqueue(
                    MockResponse
                        .Builder()
                        .code(200)
                        .body(Buffer().write(pkpass("serial-cancel", null, "20")))
                        .build(),
                )

                val result = customStore.update(oldPass)

                assertTrue(result is UpdateResult.Success)
                assertFalse(
                    db
                        .passDao()
                        .findById(oldPass.id)!!
                        .pass
                        .updatable(),
                )
                assertEquals(
                    "20",
                    balanceOf(
                        db
                            .passDao()
                            .findById(oldPass.id)!!
                            .pass,
                    ),
                )
                assertEquals(listOf("notify:Balance changed", "cancel:${oldPass.id}"), events)
            } finally {
                server.close()
            }
        }

    @Test
    fun `manual refresh still updates while sync is disabled`() =
        runTest {
            val server = MockWebServer()
            server.start()
            try {
                val serviceUrl = server.url("/").toString().trimEnd('/')
                val oldPass = parse(pkpass("serial-manual", serviceUrl, "10"), "update-manual")
                passRepository.insert(oldPass, PassImages(emptyMap()), null)
                settings.enableSync(false)
                server.enqueue(
                    MockResponse
                        .Builder()
                        .code(200)
                        .body(Buffer().write(pkpass("serial-manual", serviceUrl, "20")))
                        .build(),
                )

                val result = store(api = PassbookApi()).update(oldPass)

                assertTrue(result is UpdateResult.Success)
                assertEquals(1, server.requestCount)
                assertEquals("20", balanceOf(db.passDao().findById(oldPass.id)!!.pass))
                assertTrue(enqueued().isEmpty())
                assertTrue(canceled().isEmpty())
            } finally {
                server.close()
            }
        }
}
