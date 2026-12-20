package nz.eloque.foss_wallet.api

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.Lazy
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import nz.eloque.foss_wallet.persistence.PassStore
import nz.eloque.foss_wallet.persistence.SettingsStore
import nz.eloque.foss_wallet.persistence.loader.InvalidInputException
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLException

@HiltWorker
class UpdateWorker
    @AssistedInject
    constructor(
        @Assisted appContext: Context,
        @Assisted workerParams: WorkerParameters,
        private val passStore: PassStore,
        private val settingsStore: SettingsStore,
        private val workManager: Lazy<WorkManager>,
    ) : CoroutineWorker(appContext, workerParams) {
        override suspend fun doWork(): Result {
            val passId = inputData.getString("id")
            if (passId.isNullOrBlank()) {
                retireStaleRequest()
                return Result.success()
            }
            if (!settingsStore.isSyncEnabled()) {
                retireStaleRequest()
                return Result.success()
            }
            val result =
                try {
                    val pass = passStore.passById(passId)
                    if (pass == null || !pass.pass.updatable()) {
                        retireStaleRequest()
                        return Result.success()
                    }
                    if (!settingsStore.isSyncEnabled()) {
                        retireStaleRequest()
                        return Result.success()
                    }
                    passStore.update(pass.pass)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Unexpected pass update failure")
                    null
                }
            return if (UpdateRetryPolicy.shouldRetry(result, runAttemptCount)) {
                Result.retry()
            } else {
                Result.success()
            }
        }

        private fun retireStaleRequest() {
            workManager.get().cancelWorkById(id)
        }

        companion object {
            private const val TAG = "UpdateWorker"
        }
    }

internal object UpdateRetryPolicy {
    const val MAX_RETRIES = 2
    private val RETRYABLE_STATUS_CODES = setOf(408, 429, 500, 502, 503, 504)

    fun shouldRetry(
        result: UpdateResult?,
        runAttemptCount: Int,
    ): Boolean {
        if (runAttemptCount >= MAX_RETRIES) return false
        val failure = result as? UpdateResult.Failed ?: return false
        return failure.reason.isTransient()
    }

    private fun FailureReason.isTransient(): Boolean =
        when (this) {
            is FailureReason.Timeout -> true
            is FailureReason.Status -> !retryAfter && status in RETRYABLE_STATUS_CODES
            is FailureReason.Forbidden -> false
            is FailureReason.Exception -> exception.isTransient()
        }

    private fun Throwable.isTransient(): Boolean {
        if (
            hasCause {
                it is InvalidInputException ||
                    it is GeneralSecurityException ||
                    it is SSLException
            }
        ) {
            return false
        }
        return hasCause { it is IOException || it is TimeoutException }
    }

    private fun Throwable.hasCause(predicate: (Throwable) -> Boolean): Boolean {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = this
        while (current != null && seen.add(current)) {
            if (predicate(current)) return true
            current = current.cause
        }
        return false
    }
}
