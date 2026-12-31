package nz.eloque.foss_wallet.ui.screens.wallet

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import jakarta.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapMerge
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import nz.eloque.foss_wallet.api.ImportOutcome
import nz.eloque.foss_wallet.model.LocalizedPassWithTags
import nz.eloque.foss_wallet.model.Pass
import nz.eloque.foss_wallet.model.PassType
import nz.eloque.foss_wallet.model.SortOption
import nz.eloque.foss_wallet.model.Tag
import nz.eloque.foss_wallet.persistence.BarcodePosition
import nz.eloque.foss_wallet.persistence.PassStore
import nz.eloque.foss_wallet.persistence.SettingsStore
import nz.eloque.foss_wallet.persistence.tag.TagRepository

data class QueryState(
    val query: String = "",
)

/** The outcome of one imported file, and whether the app should open the imported pass. */
data class ImportEvent(
    val outcome: ImportOutcome,
    val openPass: Boolean,
)

/** Display rows keyed by their (nullable) group id; each ungrouped pass is its own row. */
typealias GroupedPasses = List<Pair<Long?, List<LocalizedPassWithTags>>>

/**
 * Turns already sorted passes into display rows without reordering them.
 * Ungrouped passes become individual rows; earliest-date sorting places each group at its first member,
 * while other sort options keep all groups before the ungrouped passes.
 */
internal fun orderedPassRows(
    sortedPasses: List<LocalizedPassWithTags>,
    sortOption: SortOption,
): GroupedPasses {
    val grouped = sortedPasses.groupBy { it.metadata.groupId }
    if (sortOption != SortOption.RelevantDateEarliest) {
        return grouped.filterKeys { it != null }.toList() +
            grouped[null].orEmpty().map { null to listOf(it) }
    }
    val seenGroups = mutableSetOf<Long>()
    return sortedPasses.mapNotNull { pass ->
        val groupId = pass.metadata.groupId
        when {
            groupId == null -> null to listOf(pass)
            seenGroups.add(groupId) -> groupId to grouped.getValue(groupId)
            else -> null
        }
    }
}

@HiltViewModel
class WalletViewModel
    @Inject
    constructor(
        application: Application,
        private val passStore: PassStore,
        private val tagRepository: TagRepository,
        val settingsStore: SettingsStore,
    ) : AndroidViewModel(application) {
        private val baseQueryState = MutableStateFlow(QueryState())
        private val queryState: StateFlow<QueryState> = baseQueryState.asStateFlow()

        @OptIn(ExperimentalCoroutinesApi::class)
        private val filteredPasses = queryState.flatMapMerge { passStore.filtered(it.query) }

        val allTags = tagRepository.all()

        private val _sortOptionState: MutableStateFlow<SortOption> = MutableStateFlow(SortOption.TimeAdded)
        val sortOptionState = _sortOptionState.asStateFlow()

        private val _selectedPassTypes = MutableStateFlow(PassType.all().toSet())
        val selectedPassTypes = _selectedPassTypes.asStateFlow()

        private val _tagFilter = MutableStateFlow<Tag?>(null)
        val tagFilter = _tagFilter.asStateFlow()

        /**
         * Fully filtered, sorted display rows, partitioned by their archived state.
         */
        val displayedPasses: StateFlow<Map<Boolean, GroupedPasses>> =
            combine(
                filteredPasses,
                sortOptionState,
                selectedPassTypes,
                tagFilter,
            ) { passes, sortOption, passTypes, tag ->
                passes
                    .filter { localizedPass -> passTypes.any { localizedPass.pass.type.isSameType(it) } }
                    .filter { localizedPass -> tag == null || localizedPass.tags.contains(tag) }
                    .sortedWith(sortOption.comparator)
                    .groupBy { it.metadata.archived }
                    .mapValues { (_, list) -> orderedPassRows(list, sortOption) }
            }.flowOn(Dispatchers.Default)
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

        init {
            update()
            viewModelScope.launch(Dispatchers.IO) {
                passStore.archiveExpiredPasses()
            }
        }

        private fun update() {
            viewModelScope.launch {
                _sortOptionState.value = settingsStore.sortOption()
            }
        }

        fun setSortOption(sortOption: SortOption) {
            settingsStore.setSortOption(sortOption)
            update()
        }

        fun selectPassType(passType: PassType) {
            _selectedPassTypes.value = _selectedPassTypes.value + passType
        }

        fun deselectPassType(passType: PassType) {
            _selectedPassTypes.value = _selectedPassTypes.value - passType
        }

        fun setTagFilter(tag: Tag?) {
            _tagFilter.value = tag
        }

        fun group(passes: Set<Pass>) = viewModelScope.launch(Dispatchers.IO) { passStore.group(passes) }

        fun deleteGroup(groupId: Long) = viewModelScope.launch(Dispatchers.IO) { passStore.deleteGroup(groupId) }

        fun filter(query: String) =
            viewModelScope.launch(Dispatchers.IO) { baseQueryState.value = baseQueryState.value.copy(query = query) }

        private val importEventChannel = Channel<ImportEvent>(Channel.BUFFERED)
        val importEvents: Flow<ImportEvent> = importEventChannel.receiveAsFlow()

        private val _importing = MutableStateFlow(false)
        val importing: StateFlow<Boolean> = _importing.asStateFlow()

        fun import(uris: List<Uri>) {
            val contentResolver = getApplication<Application>().contentResolver
            importFiles(uris.map { uri -> { contentResolver.openInputStream(uri)?.use { it.readBytes() } } })
        }

        fun import(bytes: ByteArray) = importFiles(listOf { bytes })

        private fun importFiles(files: List<suspend () -> ByteArray?>) =
            viewModelScope.launch(Dispatchers.IO) {
                _importing.value = true
                files.forEach { read ->
                    val bytes = runCatching { read() }.getOrNull()
                    val outcome = bytes?.let { passStore.import(it) } ?: ImportOutcome.Invalid
                    importEventChannel.send(ImportEvent(outcome, openPass = files.size == 1))
                }
                _importing.value = false
            }

        fun addTag(tag: Tag) = viewModelScope.launch(Dispatchers.IO) { tagRepository.insert(tag) }

        fun removeTag(tag: Tag) = viewModelScope.launch(Dispatchers.IO) { tagRepository.remove(tag) }

        fun delete(pass: Pass) = viewModelScope.launch(Dispatchers.IO) { passStore.delete(pass) }

        fun associate(
            groupId: Long,
            passes: Set<Pass>,
        ) = viewModelScope.launch(Dispatchers.IO) { passStore.associate(groupId, passes) }

        fun dissociate(
            pass: Pass,
            groupId: Long,
        ) = viewModelScope.launch(Dispatchers.IO) { passStore.dissociate(pass, groupId) }

        fun archive(pass: Pass) = viewModelScope.launch(Dispatchers.IO) { passStore.archive(pass) }

        fun unarchive(pass: Pass) = viewModelScope.launch(Dispatchers.IO) { passStore.unarchive(pass) }

        fun barcodePosition(): BarcodePosition = settingsStore.barcodePosition()

        fun increasePassViewBrightness(): Boolean = settingsStore.increasePassViewBrightness()
    }
