package nz.eloque.foss_wallet.api

import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import dagger.Lazy
import jakarta.inject.Inject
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
        fun disableSync() {
            Log.i(TAG, "Canceled all pass updates")
            workManager.get().cancelAllWorkByTag(WORK_TAG)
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
            if (settingsStore.isSyncEnabled()) {
                Log.i(TAG, "Scheduled update for pass ${pass.id}")
                val workRequest =
                    PeriodicWorkRequestBuilder<UpdateWorker>(settingsStore.syncInterval().toJavaDuration())
                        .setInputData(Data.Builder().putString("id", pass.id).build())
                        .addTag(WORK_TAG)
                        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                        .build()
                workManager.get().enqueueUniquePeriodicWork(
                    pass.id,
                    ExistingPeriodicWorkPolicy.REPLACE,
                    workRequest,
                )
            }
        }

        fun cancelUpdate(pass: Pass) {
            Log.i(TAG, "Canceled update for pass ${pass.id}")
            workManager.get().cancelUniqueWork(pass.id)
        }

        companion object {
            const val TAG = "UpdateScheduler"
            private const val WORK_TAG = "update"
        }
    }
