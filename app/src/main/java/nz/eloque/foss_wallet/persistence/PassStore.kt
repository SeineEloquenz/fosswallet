package nz.eloque.foss_wallet.persistence

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.map
import nz.eloque.foss_wallet.api.FailureReason
import nz.eloque.foss_wallet.api.ImportOutcome
import nz.eloque.foss_wallet.api.ImportResult
import nz.eloque.foss_wallet.api.PassbookApi
import nz.eloque.foss_wallet.api.UpdateContent
import nz.eloque.foss_wallet.api.UpdateResult
import nz.eloque.foss_wallet.api.UpdateScheduler
import nz.eloque.foss_wallet.model.Attachment
import nz.eloque.foss_wallet.model.Pass
import nz.eloque.foss_wallet.model.PassGroup
import nz.eloque.foss_wallet.model.PassImages
import nz.eloque.foss_wallet.model.Tag
import nz.eloque.foss_wallet.notifications.NotificationService
import nz.eloque.foss_wallet.parsing.PassParser
import nz.eloque.foss_wallet.persistence.loader.InvalidInputException
import nz.eloque.foss_wallet.persistence.loader.InvalidPassException
import nz.eloque.foss_wallet.persistence.loader.Loader
import nz.eloque.foss_wallet.persistence.loader.PassLoadLimits
import nz.eloque.foss_wallet.persistence.loader.PassLoadResult
import nz.eloque.foss_wallet.persistence.loader.PassLoader
import nz.eloque.foss_wallet.persistence.loader.PassUpdateValidation
import nz.eloque.foss_wallet.persistence.localization.PassLocalizationRepository
import nz.eloque.foss_wallet.persistence.pass.PassRepository
import nz.eloque.foss_wallet.shortcut.ShortcutService
import java.util.Locale
import kotlin.coroutines.CoroutineContext

private const val TAG = "PassStore"

class PassStore
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val transactionalExecutor: TransactionalExecutor,
        private val notificationService: NotificationService,
        private val passRepository: PassRepository,
        private val localizationRepository: PassLocalizationRepository,
        private val updateScheduler: UpdateScheduler,
        private val shortcutService: ShortcutService,
        private val passbookApi: PassbookApi,
    ) {
        fun allPasses() = passRepository.all().map { passes -> passes.map { it.applyLocalization(Locale.getDefault().toLanguageTag()) } }

        suspend fun passById(id: String) = passRepository.findById(id)

        fun passFlowById(id: String) = passRepository.flowById(id)

        fun passesInGroup(groupId: Long) = passRepository.flowByGroup(groupId)

        fun filtered(query: String) =
            passRepository.filtered(query).map { passes ->
                passes.map {
                    it.applyLocalization(Locale.getDefault().toLanguageTag())
                }
            }

        suspend fun create(
            pass: Pass,
            images: PassImages,
        ) {
            passRepository.insert(pass, images, null)
        }

        suspend fun add(loadResult: PassLoadResult): ImportResult {
            val pass = loadResult.pass.pass
            val existing = passRepository.findById(pass.id)

            insert(loadResult)
            if (existing != null) {
                updateScheduler.reconcileUpdate(pass)
            } else if (pass.updatable()) {
                updateScheduler.scheduleUpdate(pass)
            }
            if (existing != null) return ImportResult.Replaced
            if (passRepository.metadata(pass.id)?.archived == true) {
                passRepository.archive(pass)
                return ImportResult.AutoArchived
            }
            return ImportResult.New
        }

        suspend fun update(pass: Pass): UpdateResult {
            val context = currentCoroutineContext()
            context.ensureActive()
            return PassUpdateFlights.update(pass.id, context) { performUpdate(pass.id) }
        }

        private suspend fun performUpdate(passId: String): UpdateResult {
            val pass = passRepository.findById(passId)?.pass ?: return UpdateResult.NotUpdated
            val service = pass.webService() ?: return UpdateResult.NotUpdated
            val updated =
                passbookApi.getUpdated(
                    service = service,
                    registered = passRepository.isRegistered(pass),
                    onRegistered = {
                        transactionalExecutor.runTransactionally {
                            val current = passRepository.findById(passId)?.pass
                            if (current == pass) passRepository.setRegistered(pass)
                        }
                    },
                )
            if (updated !is UpdateResult.Success || updated.content !is UpdateContent.Downloaded) return updated
            val loadResult =
                try {
                    val loaded =
                        PassLoader(PassParser()).load(
                            bytes = updated.content.bytes,
                            resultingId = passId,
                            addedAt = pass.addedAt,
                            deviceId = pass.deviceId,
                            limits = PassLoadLimits.UPDATE,
                        )
                    PassUpdateValidation.requireMatchingIdentity(pass, loaded.pass.pass)
                    loaded
                } catch (e: InvalidPassException) {
                    return UpdateResult.Failed(FailureReason.Exception(e))
                }
            currentCoroutineContext().ensureActive()
            // The pass may have been deleted or replaced while the request was in flight.
            if (!applyUpdateIfCurrent(pass, loadResult)) return UpdateResult.NotUpdated
            notificationService.createNotificationChannel()
            val localizedPass =
                loadResult.pass
                    .applyLocalization(Locale.getDefault().toLanguageTag())
            localizedPass.updatedFields(pass).forEach { notificationService.post(it.changeMessage) }
            updateScheduler.reconcileUpdate(loadResult.pass.pass)
            return UpdateResult.Success(UpdateContent.Pass(localizedPass))
        }

        private suspend fun applyUpdateIfCurrent(
            expected: Pass,
            loadResult: PassLoadResult,
        ): Boolean =
            transactionalExecutor.runTransactionally {
                val current = passRepository.findById(expected.id)?.pass
                if (current == null || current != expected) return@runTransactionally false
                insertContent(loadResult)
                passRepository.setUpdatedAt(expected)
                true
            }

        /** Re-parses every pass from its stored original, keeping its id, addedAt and deviceId like an update does. */
        suspend fun backfill() {
            passRepository.allPasses().forEach { pass ->
                val original = pass.originalPassFile(context) ?: return@forEach
                try {
                    insert(PassLoader(PassParser()).load(original.readBytes(), pass.id, pass.addedAt, pass.deviceId))
                } catch (e: InvalidPassException) {
                    Log.w(TAG, "Failed to backfill pass ${pass.id}", e)
                }
            }
        }

        suspend fun archive(pass: Pass) = passRepository.archive(pass)

        suspend fun unarchive(pass: Pass) = passRepository.unarchive(pass)

        suspend fun tag(
            pass: Pass,
            tag: Tag,
        ) = passRepository.tag(pass, tag)

        suspend fun untag(
            pass: Pass,
            tag: Tag,
        ) = passRepository.untag(pass, tag)

        suspend fun group(passes: Set<Pass>): PassGroup {
            val group = passRepository.insert(PassGroup())
            passes.forEach { passRepository.associate(it, group) }
            return group
        }

        suspend fun delete(pass: Pass) {
            val registered = passRepository.isRegistered(pass)
            passRepository.delete(pass)
            updateScheduler.cancelUpdate(pass)
            shortcutService.disable(pass)
            if (registered) pass.webService()?.let { passbookApi.unregister(it) }
        }

        suspend fun delete(attachment: Attachment) {
            passRepository.delete(attachment)
        }

        suspend fun import(bytes: ByteArray): ImportOutcome {
            val barcodeFallbacks = linkedSetOf<String>()
            val loaded =
                try {
                    Loader(context).load(bytes) { barcodeFallbacks.add(it) }
                } catch (e: InvalidInputException) {
                    Log.w(TAG, "Failed to import file", e)
                    return ImportOutcome.Invalid
                }
            return when (loaded.size) {
                0 -> {
                    ImportOutcome.Empty
                }

                1 -> {
                    val single = loaded.first()
                    ImportOutcome.Single(single.pass.pass.id, add(single), barcodeFallbacks)
                }

                else -> {
                    loaded.forEach { add(it) }
                    group(loaded.map { it.pass.pass }.toSet())
                    ImportOutcome.Multiple(loaded.size, barcodeFallbacks)
                }
            }
        }

        private suspend fun insert(loadResult: PassLoadResult) {
            transactionalExecutor.runTransactionally {
                insertContent(loadResult)
            }
        }

        private suspend fun insertContent(loadResult: PassLoadResult) {
            val passWithLocalization = loadResult.pass
            passRepository.insert(passWithLocalization.pass, loadResult.images, loadResult.originalPass)
            passWithLocalization.localizations
                .map {
                    it.copy(
                        passId = passWithLocalization.pass.id,
                    )
                }.forEach { localizationRepository.insert(it) }
        }

        suspend fun archiveExpiredPasses() = passRepository.archiveExpiredPasses()

        suspend fun deleteGroup(groupId: Long) = passRepository.deleteGroup(groupId)

        suspend fun associate(
            groupId: Long,
            passes: Set<Pass>,
        ) = passRepository.associate(groupId, passes)

        suspend fun dissociate(
            pass: Pass,
            groupId: Long,
        ) = passRepository.dissociate(pass, groupId)

        suspend fun attach(
            pass: Pass,
            name: String,
            bytes: ByteArray,
        ) = passRepository.insertAttachment(pass, name, bytes)
    }

private class PassUpdateFlight(
    val passId: String,
    val job: Deferred<UpdateResult>,
) {
    var waiters = 0
    var cancelled = false
}

private class PassUpdateLease(
    val flight: PassUpdateFlight,
    val owner: Boolean,
)

private object PassUpdateFlights {
    private val lock = Any()
    private val flights = mutableMapOf<String, PassUpdateFlight>()

    suspend fun update(
        passId: String,
        context: CoroutineContext,
        block: suspend () -> UpdateResult,
    ): UpdateResult {
        while (true) {
            var lease: PassUpdateLease? = null
            var draining: Deferred<UpdateResult>? = null
            synchronized(lock) {
                val existing = flights[passId]
                when {
                    existing == null -> {
                        val scope = CoroutineScope(context.minusKey(Job) + SupervisorJob())
                        val job = scope.async(start = CoroutineStart.LAZY) { block() }
                        val flight = PassUpdateFlight(passId, job).also { it.waiters = 1 }
                        flights[passId] = flight
                        job.invokeOnCompletion {
                            synchronized(lock) {
                                if (flights[passId] === flight) flights.remove(passId)
                            }
                        }
                        lease = PassUpdateLease(flight, owner = true)
                    }

                    existing.job.isCompleted -> {
                        if (flights[passId] === existing) flights.remove(passId)
                    }

                    existing.cancelled -> {
                        draining = existing.job
                    }

                    else -> {
                        existing.waiters++
                        lease = PassUpdateLease(existing, owner = false)
                    }
                }
            }
            val active = lease
            if (active != null) {
                try {
                    if (active.owner) active.flight.job.start()
                    return active.flight.job.await()
                } finally {
                    leave(active)
                }
            }
            draining?.join()
        }
    }

    private fun leave(lease: PassUpdateLease) {
        val flight = lease.flight
        var cancel = false
        synchronized(lock) {
            if (flight.waiters > 0) flight.waiters--
            if (flight.waiters == 0 && !flight.cancelled && !flight.job.isCompleted) {
                flight.cancelled = true
                cancel = true
            }
        }
        if (cancel) flight.job.cancel()
    }
}
