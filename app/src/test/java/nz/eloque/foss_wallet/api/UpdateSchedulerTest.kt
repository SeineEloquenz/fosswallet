package nz.eloque.foss_wallet.api

import android.content.Context
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import androidx.work.BackoffPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.Operation
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.runBlocking
import nz.eloque.foss_wallet.model.Pass
import nz.eloque.foss_wallet.model.PassType
import nz.eloque.foss_wallet.persistence.SettingsStore
import nz.eloque.foss_wallet.persistence.pass.PassRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.`when`
import org.mockito.invocation.InvocationOnMock
import org.mockito.stubbing.Answer
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateSchedulerTest {
    private val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("test", Context.MODE_PRIVATE)
    private val settings = SettingsStore(prefs)
    private val workManager = mock(WorkManager::class.java)
    private val scheduler = UpdateScheduler(mock(PassRepository::class.java), settings) { workManager }
    private val pass =
        Pass(
            id = "id",
            description = "desc",
            formatVersion = 1,
            organization = "org",
            serialNumber = "serial",
            type = PassType.Generic,
            barCodes = emptySet(),
            addedAt = Instant.EPOCH,
        )
    private val updatablePass =
        pass.copy(
            webServiceUrl = "https://example.com",
            authToken = "token",
            passTypeIdentifier = "pass.type",
        )

    @Before
    fun clearPreferences() {
        prefs.edit { clear() }
    }

    private fun enqueued(manager: WorkManager = workManager) =
        mockingDetails(manager).invocations.filter { it.method.name == "enqueueUniquePeriodicWork" }

    private fun canceled(manager: WorkManager = workManager) =
        mockingDetails(manager).invocations.filter { it.method.name == "cancelUniqueWork" }

    private fun canceledAll(manager: WorkManager = workManager) =
        mockingDetails(manager).invocations.filter { it.method.name == "cancelAllWorkByTag" }

    private fun repositoryWith(vararg passes: Pass): PassRepository =
        mock(
            PassRepository::class.java,
            Answer { invocation ->
                if (invocation.method.name == "updatable") passes.toList() else null
            },
        )

    private fun repositoryChanging(
        vararg passes: Pass,
        onUpdatable: () -> Unit,
    ): PassRepository =
        mock(
            PassRepository::class.java,
            Answer { invocation ->
                if (invocation.method.name == "updatable") {
                    onUpdatable()
                    passes.toList()
                } else {
                    null
                }
            },
        )

    @Suppress("UNCHECKED_CAST")
    private fun operation(success: Boolean = true): Operation {
        val future = mock(ListenableFuture::class.java) as ListenableFuture<Operation.State.SUCCESS>
        if (success) {
            `when`(future.get()).thenReturn(Operation.SUCCESS)
        } else {
            `when`(future.get()).thenThrow(ExecutionException(RuntimeException("failure")))
        }
        val operation = mock(Operation::class.java)
        `when`(operation.result).thenReturn(future)
        return operation
    }

    private fun workManagerReturning(vararg operations: Operation): WorkManager {
        val remaining = ArrayDeque(operations.toList())
        return mock(
            WorkManager::class.java,
            Answer { invocation ->
                if (invocation.method.name == "enqueueUniquePeriodicWork") remaining.removeFirst() else null
            },
        )
    }

    private fun assertMigratedRequest(
        invocation: InvocationOnMock,
        expectedId: String,
    ) {
        val arguments = invocation.arguments
        assertEquals(expectedId, arguments[0])
        assertEquals(ExistingPeriodicWorkPolicy.UPDATE, arguments[1])
        val request = arguments[2] as PeriodicWorkRequest
        assertTrue("update" in request.tags)
        val spec = request.workSpec
        assertEquals(expectedId, spec.input.getString("id"))
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
        assertEquals(60.minutes.inWholeMilliseconds, spec.intervalDuration)
        assertEquals(BackoffPolicy.EXPONENTIAL, spec.backoffPolicy)
        assertEquals(1.minutes.inWholeMilliseconds, spec.backoffDelayDuration)
    }

    @Test
    fun `does not schedule updates by default`() {
        scheduler.scheduleUpdate(pass)

        assertTrue(enqueued().isEmpty())
    }

    @Test
    fun `reconcile keeps eligible update work without resetting its schedule`() {
        settings.enableSync(true)
        scheduler.reconcileUpdate(updatablePass)

        val arguments = enqueued().single().arguments
        assertEquals(updatablePass.id, arguments[0])
        assertEquals(ExistingPeriodicWorkPolicy.KEEP, arguments[1])
        val request = arguments[2] as PeriodicWorkRequest
        assertTrue(UpdateScheduler.UPDATE_TAG in request.tags)
        assertEquals(updatablePass.id, request.workSpec.input.getString("id"))
        assertTrue(canceled().isEmpty())
    }

    @Test
    fun `reconcile cancels stale work for a pass that is no longer updatable`() {
        settings.enableSync(true)
        scheduler.reconcileUpdate(pass)

        assertTrue(enqueued().isEmpty())
        assertEquals(pass.id, canceled().single().arguments[0])
    }

    @Test
    fun `reconcile does not schedule while sync is disabled`() {
        settings.enableSync(false)
        scheduler.reconcileUpdate(updatablePass)

        assertTrue(enqueued().isEmpty())
        assertTrue(canceled().isEmpty())
    }

    @Test
    fun `reconcile keeps fixed mode eligibility for archived or expired updatable passes`() {
        settings.enableSync(true)
        val expired =
            updatablePass.copy(
                voided = true,
                expirationDate =
                    java.time.Instant.EPOCH
                        .atZone(java.time.ZoneOffset.UTC),
            )
        scheduler.reconcileUpdate(expired)

        val arguments = enqueued().single().arguments
        assertEquals(expired.id, arguments[0])
        assertEquals(ExistingPeriodicWorkPolicy.KEEP, arguments[1])
    }

    @Test
    fun `disable sync cancels all update tagged work including orphans`() =
        runBlocking {
            settings.enableSync(true)
            val repository = repositoryWith(pass)
            val scheduler = UpdateScheduler(repository, settings) { workManager }

            scheduler.disableSync()

            val calls = mockingDetails(workManager).invocations
            assertEquals(listOf("cancelAllWorkByTag"), calls.map { it.method.name })
            assertEquals(UpdateScheduler.UPDATE_TAG, calls.single().arguments[0])
            assertTrue(mockingDetails(repository).invocations.isEmpty())
        }

    @Test
    fun `requires connectivity and retains per-pass scheduling and backoff`() {
        settings.enableSync(true)
        scheduler.scheduleUpdate(pass)

        val arguments = enqueued().single().arguments
        assertEquals(pass.id, arguments[0])
        assertEquals(ExistingPeriodicWorkPolicy.REPLACE, arguments[1])
        val request = arguments[2] as PeriodicWorkRequest
        assertTrue("update" in request.tags)
        val spec = request.workSpec
        assertEquals(pass.id, spec.input.getString("id"))
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
        assertEquals(60.minutes.inWholeMilliseconds, spec.intervalDuration)
        assertEquals(BackoffPolicy.EXPONENTIAL, spec.backoffPolicy)
        assertEquals(1.minutes.inWholeMilliseconds, spec.backoffDelayDuration)
    }

    @Test
    fun `reads legacy short intervals at the periodic minimum`() {
        prefs.edit { putLong("syncInterval", 1) }

        assertEquals(15.minutes, settings.syncInterval())
    }

    @Test
    fun `stores at least fifteen minutes and preserves longer intervals`() {
        settings.setSyncInterval(14.minutes)
        assertEquals(15L, prefs.getLong("syncInterval", 0))
        settings.setSyncInterval(15.minutes)
        assertEquals(15.minutes, settings.syncInterval())
        settings.setSyncInterval(45.minutes)
        assertEquals(45.minutes, settings.syncInterval())
    }

    @Test
    fun `migrates opted-in legacy work to connected constraints with update policy`() =
        runBlocking {
            settings.enableSync(true)
            val otherPass = pass.copy(id = "other")
            val manager = workManagerReturning(operation(), operation())
            val scheduler =
                UpdateScheduler(repositoryWith(pass, otherPass), settings) { manager }

            scheduler.migrateSchedulingIfNeeded()

            val calls = enqueued(manager)
            assertEquals(2, calls.size)
            assertMigratedRequest(calls[0], pass.id)
            assertMigratedRequest(calls[1], otherPass.id)
            assertEquals(UpdateScheduler.SCHEDULING_VERSION, settings.schedulingVersion())
            assertTrue(settings.isSyncEnabled())
        }

    @Test
    fun `marks already migrated scheduling without touching work or passes`() =
        runBlocking {
            settings.enableSync(true)
            settings.setSchedulingVersion(UpdateScheduler.SCHEDULING_VERSION)
            val repository = repositoryWith(pass)
            val manager = workManagerReturning()
            val scheduler = UpdateScheduler(repository, settings) { manager }

            scheduler.migrateSchedulingIfNeeded()

            assertTrue(enqueued(manager).isEmpty())
            assertTrue(mockingDetails(repository).invocations.isEmpty())
            assertEquals(UpdateScheduler.SCHEDULING_VERSION, settings.schedulingVersion())
        }

    @Test
    fun `disabled sync marks the migration without scheduling or enabling sync`() =
        runBlocking {
            settings.enableSync(false)
            val repository = repositoryWith(pass)
            val manager = workManagerReturning()
            val scheduler = UpdateScheduler(repository, settings) { manager }

            scheduler.migrateSchedulingIfNeeded()

            assertTrue(enqueued(manager).isEmpty())
            assertFalse(settings.isSyncEnabled())
            assertEquals(UpdateScheduler.SCHEDULING_VERSION, settings.schedulingVersion())
        }

    @Test
    fun `partial failure leaves version unmarked and permits safe retry`() =
        runBlocking {
            settings.enableSync(true)
            val otherPass = pass.copy(id = "other")
            val manager =
                workManagerReturning(operation(), operation(success = false), operation(), operation())
            val scheduler = UpdateScheduler(repositoryWith(pass, otherPass), settings) { manager }

            scheduler.migrateSchedulingIfNeeded()

            assertEquals(0, settings.schedulingVersion())
            assertEquals(2, enqueued(manager).size)

            scheduler.migrateSchedulingIfNeeded()

            assertEquals(UpdateScheduler.SCHEDULING_VERSION, settings.schedulingVersion())
            val calls = enqueued(manager)
            assertEquals(4, calls.size)
            assertMigratedRequest(calls[2], pass.id)
            assertMigratedRequest(calls[3], otherPass.id)
        }

    @Test
    fun `does not schedule if sync is disabled while migration is reading passes`() =
        runBlocking {
            settings.enableSync(true)
            val manager = workManagerReturning()
            val repository =
                repositoryChanging(pass, onUpdatable = { settings.enableSync(false) })
            val scheduler = UpdateScheduler(repository, settings) { manager }

            scheduler.migrateSchedulingIfNeeded()

            assertTrue(enqueued(manager).isEmpty())
            assertFalse(settings.isSyncEnabled())
            assertEquals(0, settings.schedulingVersion())
        }

    @Test
    fun `does not override a concurrent interval change during migration`() =
        runBlocking {
            settings.enableSync(true)
            val manager = workManagerReturning()
            val repository =
                repositoryChanging(pass, onUpdatable = { settings.setSyncInterval(30.minutes) })
            val scheduler = UpdateScheduler(repository, settings) { manager }

            scheduler.migrateSchedulingIfNeeded()

            assertTrue(enqueued(manager).isEmpty())
            assertEquals(30.minutes, settings.syncInterval())
            assertEquals(0, settings.schedulingVersion())
        }

    @Test
    fun `disable and cancel wait for migration submission across scheduler instances`() =
        runBlocking {
            settings.enableSync(true)
            val events = Collections.synchronizedList(mutableListOf<String>())
            val migrationEntered = CountDownLatch(1)
            val releaseMigration = CountDownLatch(1)
            val cancelFinished = CountDownLatch(1)
            val migrationOperation = operation()
            val manager =
                mock(
                    WorkManager::class.java,
                    Answer { invocation ->
                        when (invocation.method.name) {
                            "enqueueUniquePeriodicWork" -> {
                                migrationEntered.countDown()
                                releaseMigration.await(5, TimeUnit.SECONDS)
                                events.add("enqueue:${invocation.arguments[0]}:${invocation.arguments[1]}")
                                migrationOperation
                            }
                            "cancelAllWorkByTag" -> {
                                events.add("cancelAll:${invocation.arguments[0]}")
                                null
                            }
                            else -> null
                        }
                    },
                )
            val migrationScheduler = UpdateScheduler(repositoryWith(pass), settings) { manager }
            val userScheduler = UpdateScheduler(repositoryWith(pass), settings) { manager }
            val migrationThread =
                Thread(
                    { runBlocking { migrationScheduler.migrateSchedulingIfNeeded() } },
                    "migration-submit",
                ).apply { isDaemon = true }
            val cancelThread =
                Thread(
                    {
                        runBlocking { userScheduler.disableSync() }
                        cancelFinished.countDown()
                    },
                    "disable-cancel",
                ).apply { isDaemon = true }

            migrationThread.start()
            try {
                assertTrue(migrationEntered.await(5, TimeUnit.SECONDS))
                settings.enableSync(false)
                cancelThread.start()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (cancelThread.isAlive && cancelThread.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                    Thread.onSpinWait()
                }
                assertEquals(Thread.State.BLOCKED, cancelThread.state)
            } finally {
                releaseMigration.countDown()
            }
            assertTrue(cancelFinished.await(5, TimeUnit.SECONDS))
            migrationThread.join(5_000)
            cancelThread.join(5_000)
            assertFalse(migrationThread.isAlive)
            assertFalse(cancelThread.isAlive)
            assertEquals(
                listOf(
                    "enqueue:${pass.id}:${ExistingPeriodicWorkPolicy.UPDATE}",
                    "cancelAll:${UpdateScheduler.UPDATE_TAG}",
                ),
                events.toList(),
            )
            assertFalse(settings.isSyncEnabled())
            assertEquals(0, settings.schedulingVersion())
        }
}
