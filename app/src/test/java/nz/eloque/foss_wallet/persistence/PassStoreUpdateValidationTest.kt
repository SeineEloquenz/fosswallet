package nz.eloque.foss_wallet.persistence

import android.content.Context
import androidx.core.content.edit
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import nz.eloque.foss_wallet.api.FailureReason
import nz.eloque.foss_wallet.api.PassbookApi
import nz.eloque.foss_wallet.api.UpdateResult
import nz.eloque.foss_wallet.api.UpdateRetryPolicy
import nz.eloque.foss_wallet.api.UpdateScheduler
import nz.eloque.foss_wallet.model.OriginalPass
import nz.eloque.foss_wallet.model.Pass
import nz.eloque.foss_wallet.model.PassImages
import nz.eloque.foss_wallet.notifications.NotificationService
import nz.eloque.foss_wallet.parsing.PassParser
import nz.eloque.foss_wallet.persistence.loader.InvalidInputException
import nz.eloque.foss_wallet.persistence.loader.PassLoader
import nz.eloque.foss_wallet.persistence.loader.PassUpdateLimits
import nz.eloque.foss_wallet.persistence.localization.PassLocalizationRepository
import nz.eloque.foss_wallet.persistence.pass.PassRepository
import nz.eloque.foss_wallet.shortcut.ShortcutService
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.util.Collections
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PassStoreUpdateValidationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prefs = context.getSharedPreferences("pass-store-update-validation-test", Context.MODE_PRIVATE)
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
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        prefs.edit { clear() }
        settings.enableSync(true)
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
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
        db.close()
    }

    private fun store(): PassStore =
        PassStore(
            context,
            object : TransactionalExecutor {
                override suspend fun <T> runTransactionally(callable: suspend () -> T): T = callable()
            },
            notificationService,
            passRepository,
            localizationRepository,
            scheduler,
            mock(ShortcutService::class.java),
            PassbookApi(),
        )

    private fun enqueued() = mockingDetails(workManager).invocations.filter { it.method.name == "enqueueUniquePeriodicWork" }

    private fun canceled() = mockingDetails(workManager).invocations.filter { it.method.name == "cancelUniqueWork" }

    private fun passJson(
        serialNumber: String?,
        webServiceUrl: String,
        balance: String,
        passTypeIdentifier: String? = "pass.type",
    ): JSONObject {
        val field =
            JSONObject()
                .put("key", "balance")
                .put("label", "Balance")
                .put("value", balance)
                .put("changeMessage", "Balance changed")
        return JSONObject()
            .put("formatVersion", 1)
            .put("description", "Example")
            .put("organizationName", "Org")
            .put("webServiceURL", webServiceUrl)
            .put("authenticationToken", "token")
            .put("eventTicket", JSONObject().put("primaryFields", JSONArray().put(field)))
            .also { json ->
                if (serialNumber != null) json.put("serialNumber", serialNumber)
                if (passTypeIdentifier != null) json.put("passTypeIdentifier", passTypeIdentifier)
            }
    }

    private fun pkpass(
        serialNumber: String?,
        webServiceUrl: String,
        balance: String,
        passTypeIdentifier: String? = "pass.type",
    ): ByteArray {
        val pass = passJson(serialNumber, webServiceUrl, balance, passTypeIdentifier).toString().toByteArray()
        return pkpass(mapOf("pass.json" to pass))
    }

    private fun pkpass(contents: Map<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            contents.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun oversizedPng(
        width: Int = 5000,
        height: Int = 4000,
    ): ByteArray {
        val bytes = ByteArrayOutputStream()
        bytes.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val header =
            ByteBuffer
                .allocate(13)
                .order(ByteOrder.BIG_ENDIAN)
                .putInt(width)
                .putInt(height)
                .put(8)
                .put(6)
                .put(0)
                .put(0)
                .put(0)
                .array()
        writePngChunk(bytes, "IHDR", header)
        writePngChunk(bytes, "IDAT", byteArrayOf(0x78, 0x9C.toByte(), 0x03, 0x00, 0x00, 0x00, 0x00, 0x01))
        writePngChunk(bytes, "IEND", ByteArray(0))
        return bytes.toByteArray()
    }

    private fun writePngChunk(
        output: ByteArrayOutputStream,
        type: String,
        data: ByteArray,
    ) {
        writeBigEndianInt(output, data.size)
        val typeBytes = type.toByteArray()
        output.write(typeBytes)
        output.write(data)
        val crc = CRC32().apply { update(typeBytes) }
        crc.update(data)
        writeBigEndianInt(output, crc.value.toInt())
    }

    private fun writeBigEndianInt(
        output: ByteArrayOutputStream,
        value: Int,
    ) {
        output.write((value ushr 24) and 0xFF)
        output.write((value ushr 16) and 0xFF)
        output.write((value ushr 8) and 0xFF)
        output.write(value and 0xFF)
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

    private suspend fun insertStoredPass(
        id: String,
        serialNumber: String,
        serviceUrl: String,
    ): Pair<Pass, ByteArray> {
        val bytes = pkpass(serialNumber, serviceUrl, "10")
        val pass = parse(bytes, id)
        passRepository.insert(pass, PassImages(emptyMap()), OriginalPass(bytes))
        clearInvocations(workManager)
        notificationMessages.clear()
        return pass to bytes
    }

    private suspend fun assertRejectedWithoutMutation(
        result: UpdateResult,
        id: String,
        originalBytes: ByteArray,
    ) {
        assertTrue("expected failure but was $result", result is UpdateResult.Failed)
        val reason = (result as UpdateResult.Failed).reason as FailureReason.Exception
        assertTrue(
            "expected invalid content but was ${reason.exception}",
            reason.exception is InvalidInputException || reason.exception.cause is InvalidInputException,
        )
        assertFalse(UpdateRetryPolicy.shouldRetry(result, 0))
        val stored = db.passDao().findById(id)!!
        assertEquals("10", balanceOf(stored.pass))
        assertNull(stored.metadata.updatedAt)
        assertNull(stored.metadata.registeredDeviceId)
        assertTrue(notificationMessages.isEmpty())
        assertTrue(enqueued().isEmpty())
        assertTrue(canceled().isEmpty())
        val originalFile = stored.pass.originalPassFile(context)!!
        assertArrayEquals(originalBytes, originalFile.readBytes())
    }

    @Test
    fun `matching identity replaces the stored pass`() =
        runTest {
            val id = "matching-identity"
            val serviceUrl = server.url("/").toString().trimEnd('/')
            val (original, _) = insertStoredPass(id, "serial-match", serviceUrl)
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body(Buffer().write(pkpass("serial-match", serviceUrl, "20")))
                    .build(),
            )

            val result = store().update(original)

            assertTrue(result is UpdateResult.Success)
            val stored = db.passDao().findById(id)!!
            assertEquals("20", balanceOf(stored.pass))
            assertTrue(stored.metadata.updatedAt != null)
            assertEquals(listOf("Balance changed"), notificationMessages.toList())
            assertEquals(1, enqueued().size)
            assertTrue(canceled().isEmpty())
        }

    @Test
    fun `mismatched or missing downloaded identities are rejected without mutation`() =
        runTest {
            val serviceUrl = server.url("/").toString().trimEnd('/')
            val cases =
                listOf(
                    "serial mismatch" to { pkpass("other-serial", serviceUrl, "20") },
                    "type mismatch" to { pkpass("serial-identity", serviceUrl, "20", "other.type") },
                    "missing type" to { pkpass("serial-identity", serviceUrl, "20", null) },
                    "missing serial" to { pkpass(null, serviceUrl, "20") },
                )

            cases.forEachIndexed { index, (label, badPass) ->
                clearInvocations(workManager)
                notificationMessages.clear()
                val id = "identity-reject-$index"
                val (original, originalBytes) = insertStoredPass(id, "serial-identity", serviceUrl)
                server.enqueue(
                    MockResponse
                        .Builder()
                        .code(200)
                        .body(Buffer().write(badPass()))
                        .build(),
                )

                val result = store().update(original)

                assertTrue("$label should fail", result is UpdateResult.Failed)
                assertRejectedWithoutMutation(result, id, originalBytes)
            }
        }

    @Test
    fun `rejected update preserves previous good update metadata and notifications`() =
        runTest {
            val id = "identity-after-good"
            val serviceUrl = server.url("/").toString().trimEnd('/')
            val (original, _) = insertStoredPass(id, "serial-good", serviceUrl)
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body(Buffer().write(pkpass("serial-good", serviceUrl, "20")))
                    .build(),
            )
            assertTrue(store().update(original) is UpdateResult.Success)
            val good = db.passDao().findById(id)!!
            val goodUpdatedAt = good.metadata.updatedAt
            val goodOriginal = original.originalPassFile(context)!!.readBytes()
            val goodNotifications = notificationMessages.toList()
            val goodEnqueued = enqueued().size
            clearInvocations(workManager)
            notificationMessages.clear()
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body(Buffer().write(pkpass("wrong-serial", serviceUrl, "30")))
                    .build(),
            )

            val rejected = store().update(good.pass)

            assertTrue(rejected is UpdateResult.Failed)
            assertFalse(UpdateRetryPolicy.shouldRetry(rejected, 0))
            val after = db.passDao().findById(id)!!
            assertEquals("20", balanceOf(after.pass))
            assertEquals(goodUpdatedAt, after.metadata.updatedAt)
            assertArrayEquals(goodOriginal, original.originalPassFile(context)!!.readBytes())
            assertTrue(notificationMessages.isEmpty())
            assertTrue(enqueued().isEmpty())
            assertTrue(canceled().isEmpty())
            assertEquals(1, goodEnqueued)
            assertEquals(listOf("Balance changed"), goodNotifications)
        }

    @Test
    fun `malformed archive is rejected without mutation and is not retryable`() =
        runTest {
            val id = "malformed-archive"
            val serviceUrl = server.url("/").toString().trimEnd('/')
            val (original, originalBytes) = insertStoredPass(id, "serial-malformed", serviceUrl)
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body("not a pkpass")
                    .build(),
            )

            val result = store().update(original)

            assertRejectedWithoutMutation(result, id, originalBytes)
        }

    @Test
    fun `truncated archive is rejected without mutation and is not retryable`() =
        runTest {
            val id = "truncated-archive"
            val serviceUrl = server.url("/").toString().trimEnd('/')
            val (original, originalBytes) = insertStoredPass(id, "serial-truncated", serviceUrl)
            val valid = pkpass("serial-truncated", serviceUrl, "20")
            val truncated = valid.copyOf(valid.size - 10)
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body(Buffer().write(truncated))
                    .build(),
            )

            val result = store().update(original)

            assertRejectedWithoutMutation(result, id, originalBytes)
        }

    @Test
    fun `oversized HTTP response is rejected without mutation and is not retryable`() =
        runTest {
            val id = "oversized-http"
            val serviceUrl = server.url("/").toString().trimEnd('/')
            val (original, originalBytes) = insertStoredPass(id, "serial-http", serviceUrl)
            val payload = ByteArray(PassUpdateLimits.MAX_DOWNLOAD_BYTES.toInt() + 1)
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body(Buffer().write(payload))
                    .build(),
            )

            val result = store().update(original)

            assertRejectedWithoutMutation(result, id, originalBytes)
        }

    @Test
    fun `update with oversized recognized image is rejected without mutation`() =
        runTest {
            val id = "oversized-image"
            val serviceUrl = server.url("/").toString().trimEnd('/')
            val (original, originalBytes) = insertStoredPass(id, "serial-image", serviceUrl)
            val contents =
                mapOf(
                    "pass.json" to passJson("serial-image", serviceUrl, "20").toString().toByteArray(),
                    "logo.png" to oversizedPng(),
                )
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body(Buffer().write(pkpass(contents)))
                    .build(),
            )

            val result = store().update(original)

            assertRejectedWithoutMutation(result, id, originalBytes)
        }

    @Test
    fun `archive expanding past the update limit is rejected without mutation`() =
        runTest {
            val id = "expanded-overflow"
            val serviceUrl = server.url("/").toString().trimEnd('/')
            val (original, originalBytes) = insertStoredPass(id, "serial-expanded", serviceUrl)
            val passBytes = passJson("serial-expanded", serviceUrl, "20").toString().toByteArray()
            val paddingBytes = PassUpdateLimits.MAX_EXPANDED_BYTES + 1 - passBytes.size
            val expanded = ByteArrayOutputStream()
            ZipOutputStream(expanded).use { zip ->
                zip.putNextEntry(ZipEntry("pass.json"))
                zip.write(passBytes)
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("padding.bin"))
                val zeros = ByteArray(8192)
                var remaining = paddingBytes
                while (remaining > 0) {
                    val count = minOf(remaining, zeros.size.toLong()).toInt()
                    zip.write(zeros, 0, count)
                    remaining -= count
                }
                zip.closeEntry()
            }
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body(Buffer().write(expanded.toByteArray()))
                    .build(),
            )

            val result = store().update(original)

            assertRejectedWithoutMutation(result, id, originalBytes)
        }

    @Test
    fun `archive with too many entries is rejected without mutation`() =
        runTest {
            val id = "entry-overflow"
            val serviceUrl = server.url("/").toString().trimEnd('/')
            val (original, originalBytes) = insertStoredPass(id, "serial-entries", serviceUrl)
            val contents =
                linkedMapOf("pass.json" to passJson("serial-entries", serviceUrl, "20").toString().toByteArray())
            repeat(PassUpdateLimits.MAX_ARCHIVE_ENTRIES) { index ->
                contents["ignored-$index.txt"] = byteArrayOf(1)
            }
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body(Buffer().write(pkpass(contents)))
                    .build(),
            )

            val result = store().update(original)

            assertRejectedWithoutMutation(result, id, originalBytes)
        }
}
