package nz.eloque.foss_wallet.api

import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import dagger.Lazy
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import nz.eloque.foss_wallet.model.Pass
import nz.eloque.foss_wallet.persistence.SettingsStore
import nz.eloque.foss_wallet.persistence.pass.PassRepository
import java.util.concurrent.TimeUnit
import kotlin.time.toJavaDuration

class UpdateScheduler
    @Inject
    constructor(
        private val passRepository: PassRepository,
        private val settingsStore: SettingsStore,
        private val workManager: Lazy<WorkManager>,
    ) {
        suspend fun disableSync() {
            synchronized(SUBMISSION_LOCK) {
                Log.i(TAG, "Canceled all pass updates")
                workManager.get().cancelAllWorkByTag(UPDATE_TAG)
            }
        }

        suspend fun enableSync() {
            val updatablePasses = passRepository.updatable()
            updatablePasses.forEach { scheduleUpdate(it) }
        }

        suspend fun updateSyncInterval() {
            val updatablePasses = passRepository.updatable()
            updatablePasses.forEach { cancelUpdate(it) }
            updatablePasses.forEach { scheduleUpdate(it) }
        }

        fun scheduleUpdate(pass: Pass) {
            synchronized(SUBMISSION_LOCK) {
                if (settingsStore.isSyncEnabled()) {
                    Log.i(TAG, "Scheduled update for pass ${pass.id}")
                    workManager
                        .get()
                        .enqueueUniquePeriodicWork(pass.id, ExistingPeriodicWorkPolicy.REPLACE, workRequest(pass))
                }
            }
        }

        fun reconcileUpdate(pass: Pass) {
            synchronized(SUBMISSION_LOCK) {
                if (!pass.updatable()) {
                    Log.i(TAG, "Canceled update for pass ${pass.id}")
                    workManager.get().cancelUniqueWork(pass.id)
                } else if (settingsStore.isSyncEnabled()) {
                    Log.i(TAG, "Reconciled update for pass ${pass.id}")
                    workManager
                        .get()
                        .enqueueUniquePeriodicWork(pass.id, ExistingPeriodicWorkPolicy.KEEP, workRequest(pass))
                }
            }
        }

        suspend fun migrateSchedulingIfNeeded() {
            if (settingsStore.schedulingVersion() >= SCHEDULING_VERSION) return
            try {
                if (!settingsStore.isSyncEnabled()) {
                    settingsStore.setSchedulingVersion(SCHEDULING_VERSION)
                    return
                }
                val interval = settingsStore.syncInterval()
                val passes = passRepository.updatable()
                for (pass in passes) {
                    val operation =
                        synchronized(SUBMISSION_LOCK) {
                            if (!settingsStore.isSyncEnabled() || settingsStore.syncInterval() != interval) return
                            workManager
                                .get()
                                .enqueueUniquePeriodicWork(pass.id, ExistingPeriodicWorkPolicy.UPDATE, workRequest(pass))
                        }
                    operation.result.get()
                }
                synchronized(SUBMISSION_LOCK) {
                    if (settingsStore.isSyncEnabled() && settingsStore.syncInterval() == interval) {
                        settingsStore.setSchedulingVersion(SCHEDULING_VERSION)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is InterruptedException) Thread.currentThread().interrupt()
                // Leave the scheduling version unmarked so the next launch retries.
            }
        }

        private fun workRequest(pass: Pass): PeriodicWorkRequest =
            PeriodicWorkRequestBuilder<UpdateWorker>(settingsStore.syncInterval().toJavaDuration())
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(Data.Builder().putString("id", pass.id).build())
                .addTag(UPDATE_TAG)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()

        fun cancelUpdate(pass: Pass) {
            synchronized(SUBMISSION_LOCK) {
                Log.i(TAG, "Canceled update for pass ${pass.id}")
                workManager.get().cancelUniqueWork(pass.id)
            }
        }

        companion object {
            const val TAG = "UpdateScheduler"
            const val UPDATE_TAG = "update"
            const val SCHEDULING_VERSION = 1
            private val SUBMISSION_LOCK = Any()
        }
    }
