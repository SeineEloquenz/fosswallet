package nz.eloque.foss_wallet.api

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import nz.eloque.foss_wallet.model.LocalizedPassWithTags
import nz.eloque.foss_wallet.model.Pass
import nz.eloque.foss_wallet.model.PassType
import nz.eloque.foss_wallet.notifications.NotificationService
import nz.eloque.foss_wallet.persistence.PassStore
import nz.eloque.foss_wallet.persistence.SettingsStore
import nz.eloque.foss_wallet.persistence.TransactionalExecutor
import nz.eloque.foss_wallet.persistence.loader.InvalidPassException
import nz.eloque.foss_wallet.persistence.localization.PassLocalizationRepository
import nz.eloque.foss_wallet.persistence.pass.PassRepository
import nz.eloque.foss_wallet.shortcut.ShortcutService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.`when`
import org.mockito.stubbing.Answer
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import java.time.Instant
import java.util.UUID
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateWorkerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val pass =
        Pass(
            id = "id",
            description = "desc",
            formatVersion = 1,
            organization = "org",
            serialNumber = "serial-1",
            type = PassType.Generic,
            barCodes = emptySet(),
            addedAt = Instant.EPOCH,
            webServiceUrl = "https://example.com",
            authToken = "token",
            passTypeIdentifier = "pass.type",
        )
    private val stored = LocalizedPassWithTags.placeholder().copy(pass = pass)
    private val workerId = UUID.fromString("00000000-0000-0000-0000-000000000010")

    private fun data(id: String?): Data =
        if (id == null) {
            Data.Builder().build()
        } else {
            Data.Builder().putString("id", id).build()
        }

    private fun settings(enabled: Boolean = true): SettingsStore =
        mock(
            SettingsStore::class.java,
            Answer { invocation ->
                if (invocation.method.name == "isSyncEnabled") enabled else null
            },
        )

    private fun worker(
        store: PassStore,
        input: Data,
        attempt: Int,
        settingsStore: SettingsStore = settings(),
        workManager: WorkManager = mock(WorkManager::class.java),
        id: UUID = workerId,
    ): UpdateWorker {
        val params = mock(WorkerParameters::class.java)
        `when`(params.inputData).thenReturn(input)
        `when`(params.runAttemptCount).thenReturn(attempt)
        `when`(params.id).thenReturn(id)
        return UpdateWorker(context, params, store, settingsStore) { workManager }
    }

    private fun canceledWorkIds(manager: WorkManager): List<UUID> =
        mockingDetails(manager)
            .invocations
            .filter { it.method.name == "cancelWorkById" }
            .map { it.arguments[0] as UUID }

    private fun uniqueWorkCancellations(manager: WorkManager) =
        mockingDetails(manager).invocations.filter { it.method.name == "cancelUniqueWork" }

    private fun store(
        pass: LocalizedPassWithTags? = stored,
        result: UpdateResult = UpdateResult.NotUpdated,
        error: Throwable? = null,
        lookups: MutableList<String?> = mutableListOf(),
        updates: MutableList<Pass> = mutableListOf(),
    ): PassStore =
        mock(
            PassStore::class.java,
            Answer { invocation ->
                when (invocation.method.name) {
                    "passById" -> {
                        lookups += invocation.arguments[0] as String?
                        pass
                    }

                    "update" -> {
                        updates += invocation.arguments[0] as Pass
                        error?.let { throw it }
                        result
                    }

                    else -> null
                }
            },
        )

    private fun passStore(
        api: PassbookApi,
        storedPass: Pass,
    ): PassStore {
        val repository =
            mock(
                PassRepository::class.java,
                Answer { invocation ->
                    when (invocation.method.name) {
                        "findById" -> LocalizedPassWithTags.placeholder().copy(pass = storedPass)
                        "isRegistered" -> false
                        "setRegistered" -> Unit
                        else -> null
                    }
                },
            )
        return PassStore(
            context,
            object : TransactionalExecutor {
                override suspend fun <T> runTransactionally(callable: suspend () -> T): T = callable()
            },
            mock(NotificationService::class.java),
            repository,
            mock(PassLocalizationRepository::class.java),
            mock(UpdateScheduler::class.java),
            mock(ShortcutService::class.java),
            api,
        )
    }

    @Test
    fun `outcome policy retries temporary failures for two additional attempts`() {
        val temporary =
            listOf(
                UpdateResult.Failed(FailureReason.Timeout),
                UpdateResult.Failed(FailureReason.Status(408)),
                UpdateResult.Failed(FailureReason.Status(429)),
                UpdateResult.Failed(FailureReason.Status(500)),
                UpdateResult.Failed(FailureReason.Status(502)),
                UpdateResult.Failed(FailureReason.Status(503)),
                UpdateResult.Failed(FailureReason.Status(504)),
                UpdateResult.Failed(FailureReason.Exception(IOException("connection reset"))),
                UpdateResult.Failed(FailureReason.Exception(ConnectException("refused"))),
                UpdateResult.Failed(FailureReason.Exception(SocketTimeoutException("timed out"))),
            )

        for (result in temporary) {
            assertTrue("$result should retry on first run", UpdateRetryPolicy.shouldRetry(result, 0))
            assertTrue("$result should retry on second run", UpdateRetryPolicy.shouldRetry(result, 1))
            assertFalse("$result should finish on third run", UpdateRetryPolicy.shouldRetry(result, 2))
            assertFalse("$result should stay finished later", UpdateRetryPolicy.shouldRetry(result, 3))
        }
    }

    @Test
    fun `outcome policy finishes unchanged and permanent failures`() {
        val permanent =
            listOf(
                null,
                UpdateResult.Success(UpdateContent.Downloaded(byteArrayOf(1))),
                UpdateResult.NotUpdated,
                UpdateResult.Failed(FailureReason.Forbidden),
                UpdateResult.Failed(FailureReason.Status(400)),
                UpdateResult.Failed(FailureReason.Status(401)),
                UpdateResult.Failed(FailureReason.Status(403)),
                UpdateResult.Failed(FailureReason.Status(404)),
                UpdateResult.Failed(FailureReason.Status(410)),
                UpdateResult.Failed(FailureReason.Status(501)),
                UpdateResult.Failed(FailureReason.Status(505)),
                UpdateResult.Failed(FailureReason.Status(429, retryAfter = true)),
                UpdateResult.Failed(FailureReason.Status(503, retryAfter = true)),
                UpdateResult.Failed(FailureReason.Exception(InvalidPassException())),
                UpdateResult.Failed(FailureReason.Exception(InvalidPassException(IOException("corrupt archive")))),
                UpdateResult.Failed(FailureReason.Exception(RuntimeException("unknown"))),
                UpdateResult.Failed(FailureReason.Exception(SSLHandshakeException("bad certificate"))),
                UpdateResult.Failed(FailureReason.Exception(SSLPeerUnverifiedException("wrong host"))),
                UpdateResult.Failed(FailureReason.Exception(CertificateException("invalid certificate"))),
                UpdateResult.Failed(
                    FailureReason.Exception(
                        IOException("wrapped", SSLHandshakeException("bad certificate")),
                    ),
                ),
            )

        for (result in permanent) {
            assertFalse("$result should finish on first run", UpdateRetryPolicy.shouldRetry(result, 0))
            assertFalse("$result should finish on second run", UpdateRetryPolicy.shouldRetry(result, 1))
        }
    }

    @Test
    fun `missing or blank id is a safe no-op`() {
        for ((index, input) in listOf(data(null), data(" "), data("")).withIndex()) {
            val lookups = mutableListOf<String?>()
            val updates = mutableListOf<Pass>()
            val store = store(lookups = lookups, updates = updates)
            val manager = mock(WorkManager::class.java)
            val id = UUID.fromString("00000000-0000-0000-0000-00000000002$index")

            val result = runBlocking { worker(store, input, 0, workManager = manager, id = id).doWork() }

            assertEquals(ListenableWorker.Result.success(), result)
            assertTrue(lookups.isEmpty())
            assertTrue(updates.isEmpty())
            assertEquals(listOf(id), canceledWorkIds(manager))
            assertTrue(uniqueWorkCancellations(manager).isEmpty())
        }
    }

    @Test
    fun `deleted pass retires its own work request`() {
        val lookups = mutableListOf<String?>()
        val updates = mutableListOf<Pass>()
        val store = store(pass = null, lookups = lookups, updates = updates)
        val manager = mock(WorkManager::class.java)
        val id = UUID.fromString("00000000-0000-0000-0000-000000000030")

        val result = runBlocking { worker(store, data("missing"), 0, workManager = manager, id = id).doWork() }

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(listOf("missing"), lookups)
        assertTrue(updates.isEmpty())
        assertEquals(listOf(id), canceledWorkIds(manager))
        assertTrue(uniqueWorkCancellations(manager).isEmpty())
    }

    @Test
    fun `disabled sync retires legacy work without lookup or network update`() {
        val lookups = mutableListOf<String?>()
        val updates = mutableListOf<Pass>()
        val store = store(lookups = lookups, updates = updates)
        val manager = mock(WorkManager::class.java)
        val id = UUID.fromString("00000000-0000-0000-0000-000000000031")

        val result =
            runBlocking {
                worker(store, data(pass.id), 0, settings(enabled = false), manager, id).doWork()
            }

        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue(lookups.isEmpty())
        assertTrue(updates.isEmpty())
        assertEquals(listOf(id), canceledWorkIds(manager))
        assertTrue(uniqueWorkCancellations(manager).isEmpty())
    }

    @Test
    fun `sync disabled while loading pass retires work without updating`() {
        val lookups = mutableListOf<String?>()
        val updates = mutableListOf<Pass>()
        val store = store(lookups = lookups, updates = updates)
        val manager = mock(WorkManager::class.java)
        val id = UUID.fromString("00000000-0000-0000-0000-000000000032")
        var checks = 0
        val settings =
            mock(
                SettingsStore::class.java,
                Answer { invocation ->
                    if (invocation.method.name == "isSyncEnabled") checks++ == 0 else null
                },
            )

        val result = runBlocking { worker(store, data(pass.id), 0, settings, manager, id).doWork() }

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(listOf(pass.id), lookups)
        assertTrue(updates.isEmpty())
        assertEquals(listOf(id), canceledWorkIds(manager))
    }

    @Test
    fun `non-updatable pass retires its own work request without updating`() {
        val nonUpdatable = pass.copy(webServiceUrl = null, authToken = null, passTypeIdentifier = null)
        val lookups = mutableListOf<String?>()
        val updates = mutableListOf<Pass>()
        val store =
            store(
                pass = LocalizedPassWithTags.placeholder().copy(pass = nonUpdatable),
                lookups = lookups,
                updates = updates,
            )
        val manager = mock(WorkManager::class.java)
        val id = UUID.fromString("00000000-0000-0000-0000-000000000033")

        val result = runBlocking { worker(store, data(nonUpdatable.id), 0, workManager = manager, id = id).doWork() }

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(listOf(nonUpdatable.id), lookups)
        assertTrue(updates.isEmpty())
        assertEquals(listOf(id), canceledWorkIds(manager))
        assertTrue(uniqueWorkCancellations(manager).isEmpty())
    }

    @Test
    fun `valid update does not cancel its work request`() {
        val updates = mutableListOf<Pass>()
        val store = store(result = UpdateResult.NotUpdated, updates = updates)
        val manager = mock(WorkManager::class.java)
        val id = UUID.fromString("00000000-0000-0000-0000-000000000034")

        val result = runBlocking { worker(store, data(pass.id), 0, workManager = manager, id = id).doWork() }

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(listOf(pass), updates)
        assertTrue(canceledWorkIds(manager).isEmpty())
        assertTrue(uniqueWorkCancellations(manager).isEmpty())
    }

    @Test
    fun `success unchanged and permanent failures finish the cycle`() {
        val outcomes =
            listOf(
                UpdateResult.Success(UpdateContent.Downloaded(byteArrayOf(1))),
                UpdateResult.NotUpdated,
                UpdateResult.Failed(FailureReason.Forbidden),
                UpdateResult.Failed(FailureReason.Status(400)),
                UpdateResult.Failed(FailureReason.Status(404)),
                UpdateResult.Failed(FailureReason.Exception(InvalidPassException())),
                UpdateResult.Failed(FailureReason.Exception(SSLHandshakeException("bad certificate"))),
                UpdateResult.Failed(FailureReason.Exception(RuntimeException("unknown"))),
            )

        for (outcome in outcomes) {
            val updates = mutableListOf<Pass>()
            val store = store(result = outcome, updates = updates)
            val manager = mock(WorkManager::class.java)

            val result = runBlocking { worker(store, data(pass.id), 0, workManager = manager).doWork() }

            assertEquals("$outcome should finish", ListenableWorker.Result.success(), result)
            assertEquals(listOf(pass), updates)
            assertTrue(canceledWorkIds(manager).isEmpty())
        }
    }

    @Test
    fun `temporary failures retry until the attempt cap`() {
        val outcomes =
            listOf(
                UpdateResult.Failed(FailureReason.Timeout),
                UpdateResult.Failed(FailureReason.Status(429)),
                UpdateResult.Failed(FailureReason.Status(500)),
                UpdateResult.Failed(FailureReason.Status(503)),
                UpdateResult.Failed(FailureReason.Exception(IOException("network"))),
            )

        for (outcome in outcomes) {
            val store = store(result = outcome)

            assertEquals(ListenableWorker.Result.retry(), runBlocking { worker(store, data(pass.id), 0).doWork() })
            assertEquals(ListenableWorker.Result.retry(), runBlocking { worker(store, data(pass.id), 1).doWork() })
            assertEquals(ListenableWorker.Result.success(), runBlocking { worker(store, data(pass.id), 2).doWork() })
            assertEquals(ListenableWorker.Result.success(), runBlocking { worker(store, data(pass.id), 3).doWork() })
        }
    }

    @Test
    fun `retry-after response does not trigger an early retry`() {
        val store = store(result = UpdateResult.Failed(FailureReason.Status(429, retryAfter = true)))

        val result = runBlocking { worker(store, data(pass.id), 0).doWork() }

        assertEquals(ListenableWorker.Result.success(), result)
    }

    @Test
    fun `unexpected failure while updating finishes the cycle`() {
        val updates = mutableListOf<Pass>()
        val store = store(error = IllegalStateException("unexpected"), updates = updates)

        val result = runBlocking { worker(store, data(pass.id), 0).doWork() }

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(listOf(pass), updates)
    }

    @Test
    fun `coroutine cancellation is not swallowed`() {
        val store = store(error = CancellationException("cancelled"))

        val thrown =
            assertThrows(CancellationException::class.java) {
                runBlocking { worker(store, data(pass.id), 0).doWork() }
            }

        assertEquals("cancelled", thrown.message)
    }

    @Test
    fun `malformed pass response through api and pass store finishes the cycle`() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(200)
                    .body("not a pkpass")
                    .build(),
            )
            val api = PassbookApi()
            val storedPass =
                pass.copy(
                    webServiceUrl = server.url("/").toString().trimEnd('/'),
                    authToken = "token",
                    passTypeIdentifier = "pass.type.id",
                )

            val result = runBlocking { worker(passStore(api, storedPass), data(storedPass.id), 0).doWork() }

            assertEquals(ListenableWorker.Result.success(), result)
            assertEquals(1, server.requestCount)
        } finally {
            server.close()
        }
    }

    @Test
    fun `retry-after response through api and pass store finishes the cycle`() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(429)
                    .addHeader("Retry-After", "120")
                    .build(),
            )
            val api = PassbookApi()
            val storedPass =
                pass.copy(
                    webServiceUrl = server.url("/").toString().trimEnd('/'),
                    authToken = "token",
                    passTypeIdentifier = "pass.type.id",
                )

            val result = runBlocking { worker(passStore(api, storedPass), data(storedPass.id), 0).doWork() }

            assertEquals(ListenableWorker.Result.success(), result)
            assertEquals(1, server.requestCount)
        } finally {
            server.close()
        }
    }
}
