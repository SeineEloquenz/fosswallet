package nz.eloque.foss_wallet.persistence

import android.content.Context
import androidx.core.content.edit
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import nz.eloque.foss_wallet.api.FailureReason
import nz.eloque.foss_wallet.api.PassbookApi
import nz.eloque.foss_wallet.api.UpdateContent
import nz.eloque.foss_wallet.api.UpdateResult
import nz.eloque.foss_wallet.api.UpdateScheduler
import nz.eloque.foss_wallet.model.Pass
import nz.eloque.foss_wallet.model.PassImages
import nz.eloque.foss_wallet.model.PassWebService
import nz.eloque.foss_wallet.notifications.NotificationService
import nz.eloque.foss_wallet.parsing.PassParser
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.stubbing.Answer
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PassStoreUpdateConcurrencyTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prefs = context.getSharedPreferences("pass-store-concurrency-test", Context.MODE_PRIVATE)
    private val settings = SettingsStore(prefs)
    private val workManager = mock(WorkManager::class.java)
    private val addedAt = Instant.parse("2026-01-01T00:00:00Z")
    private val deviceId = UUID.fromString("00000000-0000-0000-0000-000000000001")
    private val notificationMessages = Collections.synchronizedList(mutableListOf<String?>())

    private lateinit var db: WalletDb
    private lateinit var passRepository: PassRepository
    private lateinit var localizationRepository: PassLocalizationRepository
    private lateinit var scheduler: UpdateScheduler
    private lateinit var notificationService: NotificationService

    @Before
    fun setUp() {
        prefs.edit { clear() }
        notificationMessages.clear()
        notificationService =
            mock(
                NotificationService::class.java,
                Answer { invocation ->
                    if (invocation.method.name == "post") {
                        notificationMessages.add(invocation.arguments[0] as String?)
                    }
                    null
                },
            )
        db =
            Room
                .inMemoryDatabaseBuilder(context, WalletDb::class.java)
                .setDriver(AndroidSQLiteDriver())
                .build()
        passRepository = PassRepository(context, db.passDao())
        localizationRepository = PassLocalizationRepository(db.localizationDao())
        scheduler = UpdateScheduler(passRepository, settings) { workManager }
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun store(
        api: PassbookApi,
        executor: TransactionalExecutor = immediateExecutor(),
        notifications: NotificationService = notificationService,
        updateScheduler: UpdateScheduler = scheduler,
    ): PassStore =
        PassStore(
            context,
            executor,
            notifications,
            passRepository,
            localizationRepository,
            updateScheduler,
            mock(ShortcutService::class.java),
            api,
        )

    private fun immediateExecutor(): TransactionalExecutor =
        object : TransactionalExecutor {
            override suspend fun <T> runTransactionally(callable: suspend () -> T): T = callable()
        }

    private fun api(answer: (PassWebService, Boolean) -> UpdateResult): PassbookApi =
        mock(
            PassbookApi::class.java,
            Answer { invocation ->
                if (invocation.method.name == "getUpdated") {
                    answer(
                        invocation.arguments[0] as PassWebService,
                        invocation.arguments[1] as Boolean,
                    )
                } else {
                    null
                }
            },
        )

    private fun blockingApi(
        entered: CountDownLatch,
        release: CountDownLatch,
        answer: (PassWebService) -> UpdateResult,
    ): PassbookApi =
        mock(
            PassbookApi::class.java,
            Answer { invocation ->
                if (invocation.method.name == "getUpdated") {
                    val service = invocation.arguments[0] as PassWebService
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS)) { "timed out waiting for test barrier" }
                    answer(service)
                } else {
                    null
                }
            },
        )

    private fun enqueued() = mockingDetails(workManager).invocations.filter { it.method.name == "enqueueUniquePeriodicWork" }

    private fun canceled() = mockingDetails(workManager).invocations.filter { it.method.name == "cancelUniqueWork" }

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
                .put("eventTicket", JSONObject().put("primaryFields", JSONArray().put(field)))
        if (webServiceUrl != null) {
            passJson
                .put("webServiceURL", webServiceUrl)
                .put("authenticationToken", "token")
                .put("passTypeIdentifier", "pass.type")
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
        addedAt: Instant = this.addedAt,
        deviceId: UUID = this.deviceId,
    ): Pass = PassLoader(PassParser()).load(bytes, id, addedAt, deviceId).pass.pass

    private fun balanceOf(pass: Pass): String =
        pass
            .primaryFields
            .first()
            .content
            .prettyPrint()

    private fun successfulPass(result: UpdateResult): Pass {
        assertTrue("expected success but was $result", result is UpdateResult.Success)
        val content = (result as UpdateResult.Success).content
        assertTrue("expected pass content but was $content", content is UpdateContent.Pass)
        return (content as UpdateContent.Pass).pass
    }

    private class FirstCallBarrierExecutor : TransactionalExecutor {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        private val calls = AtomicInteger()

        override suspend fun <T> runTransactionally(callable: suspend () -> T): T {
            if (calls.incrementAndGet() == 1) {
                entered.complete(Unit)
                release.await()
            }
            return callable()
        }
    }

    private class NonCancellableCleanupExecutor : TransactionalExecutor {
        val entered = CompletableDeferred<Unit>()
        val cleanupEntered = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        private val calls = AtomicInteger()

        override suspend fun <T> runTransactionally(callable: suspend () -> T): T {
            if (calls.incrementAndGet() == 1) {
                try {
                    entered.complete(Unit)
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        cleanupEntered.complete(Unit)
                        releaseCleanup.await()
                    }
                }
            }
            return callable()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun registrationApi(
        entered: CountDownLatch,
        release: CountDownLatch,
        fetchCount: AtomicInteger,
        bytes: () -> ByteArray,
    ): PassbookApi =
        mock(
            PassbookApi::class.java,
            Answer { invocation ->
                if (invocation.method.name == "getUpdated") {
                    fetchCount.incrementAndGet()
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS)) { "timed out waiting for test barrier" }
                    val onRegistered = invocation.arguments[2] as suspend () -> Unit
                    runBlocking { onRegistered() }
                    UpdateResult.Success(UpdateContent.Downloaded(bytes()))
                } else {
                    null
                }
            },
        )

    @Test
    fun `same pass id across separate stores shares one fetch and all side effects`() =
        runTest {
            settings.enableSync(true)
            val id = "share-same-id"
            val original = parse(pkpass("serial-share", "https://example.com", "10"), id)
            passRepository.insert(original, PassImages(emptyMap()), null)
            val executor = FirstCallBarrierExecutor()
            val fetchCount = AtomicInteger()
            val api =
                api { _, _ ->
                    fetchCount.incrementAndGet()
                    UpdateResult.Success(UpdateContent.Downloaded(pkpass("serial-share", "https://example.com", "20")))
                }
            val firstStore = store(api, executor)
            val secondStore = store(api, executor)

            val first = async { firstStore.update(original) }
            executor.entered.await()
            val second = async { secondStore.update(original) }
            yield()
            executor.release.complete(Unit)

            val firstResult = first.await()
            val secondResult = second.await()

            assertEquals("20", balanceOf(successfulPass(firstResult)))
            assertEquals("20", balanceOf(successfulPass(secondResult)))
            assertEquals(1, fetchCount.get())
            assertEquals("20", balanceOf(db.passDao().findById(id)!!.pass))
            assertEquals(
                addedAt,
                db
                    .passDao()
                    .findById(id)!!
                    .pass
                    .addedAt,
            )
            assertTrue(
                db
                    .passDao()
                    .findById(id)!!
                    .metadata
                    .updatedAt != null,
            )
            assertEquals(listOf("Balance changed"), notificationMessages.toList())
            assertEquals(1, enqueued().size)
            assertEquals(id, enqueued().single().arguments[0])
            assertTrue(canceled().isEmpty())
        }

    @Test
    fun `same pass id shares registration flow across separate stores`() =
        runTest {
            val server = MockWebServer()
            server.start()
            try {
                val serviceUrl = server.url("/").toString().trimEnd('/')
                val id = "share-registration"
                val original = parse(pkpass("serial-reg", serviceUrl, "10"), id)
                passRepository.insert(original, PassImages(emptyMap()), null)
                server.enqueue(MockResponse.Builder().code(204).build())
                server.enqueue(MockResponse.Builder().code(200).build())
                server.enqueue(
                    MockResponse
                        .Builder()
                        .code(200)
                        .body(Buffer().write(pkpass("serial-reg", serviceUrl, "20")))
                        .build(),
                )
                val executor = FirstCallBarrierExecutor()
                val firstStore = store(PassbookApi(), executor)
                val secondStore = store(PassbookApi(), executor)

                val first = async { firstStore.update(original) }
                executor.entered.await()
                val second = async { secondStore.update(original) }
                yield()
                executor.release.complete(Unit)

                assertEquals("20", balanceOf(successfulPass(first.await())))
                assertEquals("20", balanceOf(successfulPass(second.await())))
                assertEquals(3, server.requestCount)
                assertEquals(original.deviceId, db.passDao().metadata(id)!!.registeredDeviceId)
                assertEquals(listOf("Balance changed"), notificationMessages.toList())
            } finally {
                server.close()
            }
        }

    @Test
    fun `different pass ids proceed concurrently`() =
        runBlocking {
            val firstId = "concurrent-first"
            val secondId = "concurrent-second"
            val firstPass = parse(pkpass("serial-concurrent-1", "https://example.com", "10"), firstId)
            val secondPass = parse(pkpass("serial-concurrent-2", "https://example.com", "10"), secondId)
            passRepository.insert(firstPass, PassImages(emptyMap()), null)
            passRepository.insert(secondPass, PassImages(emptyMap()), null)
            val bothEntered = CountDownLatch(2)
            val release = CountDownLatch(1)
            val fetchCount = AtomicInteger()
            val api =
                blockingApi(bothEntered, release) { service ->
                    fetchCount.incrementAndGet()
                    UpdateResult.Success(UpdateContent.Downloaded(pkpass(service.serialNumber, service.url, "20")))
                }
            val firstStore = store(api)
            val secondStore = store(api)
            val first = async(Dispatchers.IO) { firstStore.update(firstPass) }
            val second = async(Dispatchers.IO) { secondStore.update(secondPass) }
            try {
                assertTrue(bothEntered.await(5, TimeUnit.SECONDS))
                release.countDown()
                assertEquals("20", balanceOf(successfulPass(first.await())))
                assertEquals("20", balanceOf(successfulPass(second.await())))
                assertEquals(2, fetchCount.get())
                assertEquals("20", balanceOf(db.passDao().findById(firstId)!!.pass))
                assertEquals("20", balanceOf(db.passDao().findById(secondId)!!.pass))
                assertEquals(listOf("Balance changed", "Balance changed"), notificationMessages.toList())
            } finally {
                release.countDown()
            }
        }

    @Test
    fun `failed result cleans up and later retry fetches again`() =
        runTest {
            val id = "failure-retry"
            val original = parse(pkpass("serial-fail", "https://example.com", "10"), id)
            passRepository.insert(original, PassImages(emptyMap()), null)
            val fetchCount = AtomicInteger()
            val api =
                api { _, _ ->
                    if (fetchCount.incrementAndGet() == 1) {
                        UpdateResult.Failed(FailureReason.Status(500))
                    } else {
                        UpdateResult.Success(UpdateContent.Downloaded(pkpass("serial-fail", "https://example.com", "20")))
                    }
                }
            val store = store(api)

            val failed = store.update(original)
            assertTrue(failed is UpdateResult.Failed)
            assertEquals("10", balanceOf(db.passDao().findById(id)!!.pass))
            assertNull(db.passDao().metadata(id)!!.updatedAt)
            assertTrue(notificationMessages.isEmpty())

            assertEquals("20", balanceOf(successfulPass(store.update(original))))
            assertEquals(2, fetchCount.get())
            assertEquals(listOf("Balance changed"), notificationMessages.toList())
        }

    @Test
    fun `unexpected exception cleans up and later retry succeeds`() =
        runTest {
            val id = "exception-retry"
            val original = parse(pkpass("serial-throw", "https://example.com", "10"), id)
            passRepository.insert(original, PassImages(emptyMap()), null)
            val fetchCount = AtomicInteger()
            val api =
                api { _, _ ->
                    if (fetchCount.incrementAndGet() == 1) {
                        throw IllegalStateException("boom")
                    } else {
                        UpdateResult.Success(UpdateContent.Downloaded(pkpass("serial-throw", "https://example.com", "20")))
                    }
                }
            val store = store(api)

            val failure = runCatching { store.update(original) }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals("boom", failure?.message)
            assertEquals("10", balanceOf(db.passDao().findById(id)!!.pass))
            assertNull(db.passDao().metadata(id)!!.updatedAt)
            assertTrue(notificationMessages.isEmpty())

            assertEquals("20", balanceOf(successfulPass(store.update(original))))
            assertEquals(2, fetchCount.get())
            assertEquals(listOf("Balance changed"), notificationMessages.toList())
        }

    @Test
    fun `cancelled waiter does not cancel owner`() =
        runTest {
            val id = "cancel-waiter"
            val original = parse(pkpass("serial-waiter", "https://example.com", "10"), id)
            passRepository.insert(original, PassImages(emptyMap()), null)
            val executor = FirstCallBarrierExecutor()
            val fetchCount = AtomicInteger()
            val api =
                api { _, _ ->
                    fetchCount.incrementAndGet()
                    UpdateResult.Success(UpdateContent.Downloaded(pkpass("serial-waiter", "https://example.com", "20")))
                }
            val firstStore = store(api, executor)
            val secondStore = store(api, executor)

            val owner = async { firstStore.update(original) }
            executor.entered.await()
            val waiter = launch { secondStore.update(original) }
            yield()
            waiter.cancelAndJoin()
            executor.release.complete(Unit)

            assertEquals("20", balanceOf(successfulPass(owner.await())))
            assertEquals(1, fetchCount.get())
            assertEquals(listOf("Balance changed"), notificationMessages.toList())
        }

    @Test
    fun `owner cancellation does not cancel active waiter`() =
        runTest {
            val id = "cancel-owner"
            val original = parse(pkpass("serial-owner", "https://example.com", "10"), id)
            passRepository.insert(original, PassImages(emptyMap()), null)
            val executor = FirstCallBarrierExecutor()
            val fetchCount = AtomicInteger()
            val api =
                api { _, _ ->
                    fetchCount.incrementAndGet()
                    UpdateResult.Success(UpdateContent.Downloaded(pkpass("serial-owner", "https://example.com", "20")))
                }
            val firstStore = store(api, executor)
            val secondStore = store(api, executor)

            val owner = launch { firstStore.update(original) }
            executor.entered.await()
            val waiter = async { secondStore.update(original) }
            yield()
            owner.cancelAndJoin()
            executor.release.complete(Unit)

            assertEquals("20", balanceOf(successfulPass(waiter.await())))
            assertEquals(1, fetchCount.get())
            assertEquals("20", balanceOf(db.passDao().findById(id)!!.pass))
            assertEquals(listOf("Balance changed"), notificationMessages.toList())
        }

    @Test
    fun `cancelling last caller cleans up and later retry succeeds`() =
        runTest {
            val id = "cancel-last"
            val original = parse(pkpass("serial-last", "https://example.com", "10"), id)
            passRepository.insert(original, PassImages(emptyMap()), null)
            val executor = FirstCallBarrierExecutor()
            val fetchCount = AtomicInteger()
            val api =
                api { _, _ ->
                    fetchCount.incrementAndGet()
                    UpdateResult.Success(UpdateContent.Downloaded(pkpass("serial-last", "https://example.com", "20")))
                }
            val firstStore = store(api, executor)
            val secondStore = store(api, executor)

            val caller = launch { firstStore.update(original) }
            executor.entered.await()
            caller.cancelAndJoin()

            assertEquals("20", balanceOf(successfulPass(secondStore.update(original))))
            assertEquals(2, fetchCount.get())
            assertEquals("20", balanceOf(db.passDao().findById(id)!!.pass))
            assertEquals(listOf("Balance changed"), notificationMessages.toList())
        }

    @Test
    fun `new caller waits for cancelled flight cleanup before fetching again`() =
        runTest {
            val id = "draining-cleanup"
            val original = parse(pkpass("serial-draining", "https://example.com", "10"), id)
            passRepository.insert(original, PassImages(emptyMap()), null)
            val executor = NonCancellableCleanupExecutor()
            val fetchCount = AtomicInteger()
            val api =
                api { service, _ ->
                    val balance = if (fetchCount.incrementAndGet() == 1) "20" else "30"
                    UpdateResult.Success(UpdateContent.Downloaded(pkpass(service.serialNumber, service.url, balance)))
                }
            val firstStore = store(api, executor)
            val secondStore = store(api, executor)

            val first = launch { firstStore.update(original) }
            executor.entered.await()
            first.cancelAndJoin()
            executor.cleanupEntered.await()
            val second = async { secondStore.update(original) }
            yield()
            assertEquals(1, fetchCount.get())
            assertFalse(second.isCompleted)
            executor.releaseCleanup.complete(Unit)

            assertEquals("30", balanceOf(successfulPass(second.await())))
            assertEquals(2, fetchCount.get())
            assertEquals("30", balanceOf(db.passDao().findById(id)!!.pass))
            assertEquals(listOf("Balance changed"), notificationMessages.toList())
        }

    @Test
    fun `registration callback ignores a pass replaced during registration`() =
        runBlocking {
            val id = "register-replaced"
            val original = parse(pkpass("serial-reg-replaced", "https://example.com", "10"), id)
            passRepository.insert(original, PassImages(emptyMap()), null)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val fetchCount = AtomicInteger()
            val api =
                registrationApi(entered, release, fetchCount) {
                    pkpass("serial-reg-replaced", "https://example.com", "20")
                }
            val store = store(api)
            val update = async(Dispatchers.IO) { store.update(original) }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                val replacement = original.copy(description = "Replacement", deviceId = UUID.randomUUID())
                passRepository.insert(replacement, PassImages(emptyMap()), null)
                release.countDown()

                assertEquals(UpdateResult.NotUpdated, update.await())
                assertEquals(1, fetchCount.get())
                assertEquals(replacement, db.passDao().findById(id)!!.pass)
                assertNull(db.passDao().metadata(id)!!.registeredDeviceId)
                assertNull(db.passDao().metadata(id)!!.updatedAt)
                assertTrue(notificationMessages.isEmpty())
                assertTrue(enqueued().isEmpty())
            } finally {
                release.countDown()
                update.cancel()
            }
        }

    @Test
    fun `registration callback ignores a pass deleted during registration`() =
        runBlocking {
            val id = "register-deleted"
            val original = parse(pkpass("serial-reg-deleted", "https://example.com", "10"), id)
            passRepository.insert(original, PassImages(emptyMap()), null)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val fetchCount = AtomicInteger()
            val api =
                registrationApi(entered, release, fetchCount) {
                    pkpass("serial-reg-deleted", "https://example.com", "20")
                }
            val store = store(api)
            val update = async(Dispatchers.IO) { store.update(original) }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                passRepository.delete(original)
                release.countDown()

                assertEquals(UpdateResult.NotUpdated, update.await())
                assertEquals(1, fetchCount.get())
                assertNull(db.passDao().findById(id))
                assertTrue(notificationMessages.isEmpty())
                assertTrue(enqueued().isEmpty())
            } finally {
                release.countDown()
                update.cancel()
            }
        }

    @Test
    fun `response for a pass replaced midflight is discarded`() =
        runBlocking {
            val id = "stale-replaced"
            val original = parse(pkpass("serial-replaced", "https://example.com", "10"), id)
            passRepository.insert(original, PassImages(emptyMap()), null)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val fetchCount = AtomicInteger()
            val api =
                blockingApi(entered, release) {
                    fetchCount.incrementAndGet()
                    UpdateResult.Success(UpdateContent.Downloaded(pkpass("serial-replaced", "https://example.com", "20")))
                }
            val store = store(api)
            val update = async(Dispatchers.IO) { store.update(original) }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                val replacement = original.copy(description = "Replacement", deviceId = UUID.randomUUID())
                passRepository.insert(replacement, PassImages(emptyMap()), null)
                release.countDown()

                assertEquals(UpdateResult.NotUpdated, update.await())
                assertEquals(1, fetchCount.get())
                assertEquals(replacement, db.passDao().findById(id)!!.pass)
                assertNull(db.passDao().metadata(id)!!.updatedAt)
                assertTrue(notificationMessages.isEmpty())
                assertTrue(enqueued().isEmpty())
                assertTrue(canceled().isEmpty())
            } finally {
                release.countDown()
                update.cancel()
            }
        }

    @Test
    fun `response for a pass deleted before persistence is discarded`() =
        runTest {
            val id = "stale-deleted"
            val original = parse(pkpass("serial-deleted", "https://example.com", "10"), id)
            passRepository.insert(original, PassImages(emptyMap()), null)
            val executor = FirstCallBarrierExecutor()
            val fetchCount = AtomicInteger()
            val api =
                api { _, _ ->
                    fetchCount.incrementAndGet()
                    UpdateResult.Success(UpdateContent.Downloaded(pkpass("serial-deleted", "https://example.com", "20")))
                }
            val store = store(api, executor)
            val update = async { store.update(original) }
            executor.entered.await()
            passRepository.delete(original)
            executor.release.complete(Unit)

            assertEquals(UpdateResult.NotUpdated, update.await())
            assertEquals(1, fetchCount.get())
            assertNull(db.passDao().findById(id))
            assertTrue(notificationMessages.isEmpty())
            assertTrue(enqueued().isEmpty())
            assertTrue(canceled().isEmpty())
        }

    @Test
    fun `update uses fresh repository state before fetching`() =
        runTest {
            val id = "fresh-state"
            val stale = parse(pkpass("serial-fresh", "https://old.example", "10"), id)
            val fresh = parse(pkpass("serial-fresh", "https://fresh.example", "10"), id)
            passRepository.insert(fresh, PassImages(emptyMap()), null)
            val seenUrls = mutableListOf<String>()
            val api =
                api { service, _ ->
                    seenUrls += service.url
                    UpdateResult.Success(UpdateContent.Downloaded(pkpass(service.serialNumber, service.url, "20")))
                }
            val store = store(api)

            val updated = store.update(stale)
            assertEquals("20", balanceOf(successfulPass(updated)))
            assertEquals(listOf("https://fresh.example"), seenUrls)

            passRepository.delete(fresh)
            assertEquals(UpdateResult.NotUpdated, store.update(stale))
            assertEquals(listOf("https://fresh.example"), seenUrls)
        }

    @Test
    fun `valid sequential refreshes each fetch fresh state`() =
        runTest {
            settings.enableSync(true)
            val id = "sequential-refresh"
            val original = parse(pkpass("serial-sequential", "https://example.com", "10"), id)
            passRepository.insert(original, PassImages(emptyMap()), null)
            val fetchCount = AtomicInteger()
            val api =
                api { service, _ ->
                    val balance = if (fetchCount.incrementAndGet() == 1) "20" else "30"
                    UpdateResult.Success(UpdateContent.Downloaded(pkpass(service.serialNumber, service.url, balance)))
                }
            val firstStore = store(api)
            val secondStore = store(api)

            assertEquals("20", balanceOf(successfulPass(firstStore.update(original))))
            assertEquals("30", balanceOf(successfulPass(secondStore.update(original))))
            assertEquals(2, fetchCount.get())
            assertEquals("30", balanceOf(db.passDao().findById(id)!!.pass))
            assertEquals(listOf("Balance changed", "Balance changed"), notificationMessages.toList())
            assertEquals(2, enqueued().size)
        }
}
