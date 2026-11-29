package com.ankiminer.android.vm

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.ankiminer.android.data.RuntimeWorkCoordinator
import com.ankiminer.android.data.anki.MiningRunUndoManager
import com.ankiminer.android.data.anki.UndoRunOutcome
import com.ankiminer.android.data.anki.UndoneRunReceipt
import com.ankiminer.android.data.resources.InstalledAudioPack
import com.ankiminer.android.data.settings.AppSettingsDraftParser
import com.ankiminer.android.data.settings.CurationPreviewSettingsRepository
import com.ankiminer.android.data.settings.EngineDefaults
import com.ankiminer.android.dictionary.CurationDefinition
import com.ankiminer.android.dictionary.DefinitionLookupService
import com.ankiminer.android.diagnostics.log.AppLog
import com.ankiminer.android.diagnostics.log.LogComponent
import com.ankiminer.android.diagnostics.log.LogContext
import com.ankiminer.android.engine.SubtitleCue
import com.ankiminer.android.engine.VideoMiningWireRequest
import com.ankiminer.android.media.SafBroker
import com.ankiminer.android.media.SafDocument
import com.ankiminer.android.media.SafSelectionInventory
import com.ankiminer.android.media.hasSupportedSubtitleExtension
import com.ankiminer.android.mining.CurationClipWindow
import com.ankiminer.android.mining.CurationMediaBinding
import com.ankiminer.android.mining.CurationRequest
import com.ankiminer.android.mining.CurationSelection
import com.ankiminer.android.mining.ENGINE_DEFAULT_SUBTITLE_OFFSET
import com.ankiminer.android.mining.MiningLane
import com.ankiminer.android.mining.acceptsInputEdits
import com.ankiminer.android.mining.MiningRepository
import com.ankiminer.android.mining.MiningRunState
import com.ankiminer.android.mining.MiningSource
import com.ankiminer.android.mining.RuntimeWorkConflict
import com.ankiminer.android.mining.TokenizerConfigurationFailure
import com.ankiminer.android.mining.VideoMiningInput
import com.ankiminer.android.mining.cancellationPending
import com.ankiminer.android.mining.cancellationToken
import com.ankiminer.android.mining.isTerminal
import com.ankiminer.android.mining.runId
import com.ankiminer.android.mining.terminalResult
import com.ankiminer.android.subtitles.SubtitleCueLookupService
import com.ankiminer.android.timing.TimingPreviewBusyException
import com.ankiminer.android.timing.TimingPreviewOpener
import com.ankiminer.android.timing.TimingPreviewSession
import com.ankiminer.android.tracks.AudioTrackList
import com.ankiminer.android.tracks.AudioTrackProbeBusyException
import com.ankiminer.android.tracks.AudioTrackProbeOpener
import com.ankiminer.android.ui.mining.ClipWindowUiState
import com.ankiminer.android.ui.mining.CurationDefinitionState
import com.ankiminer.android.ui.mining.DefinitionQuery
import com.ankiminer.android.ui.mining.ExpansionPreview
import com.ankiminer.android.ui.mining.clipWindowUiState
import com.ankiminer.android.ui.mining.expansionPreview
import com.ankiminer.android.ui.mining.miningFieldAdvisories
import com.ankiminer.android.ui.mining.MiningPendingAction
import com.ankiminer.android.ui.mining.MiningReceipt
import com.ankiminer.android.ui.mining.MiningPendingState
import com.ankiminer.android.ui.mining.SharedCurationDraft
import com.ankiminer.android.ui.mining.TimingPreviewState
import com.ankiminer.android.ui.mining.completed
import com.ankiminer.android.ui.mining.defaultCurationDraft
import com.ankiminer.android.ui.mining.draftFor
import com.ankiminer.android.ui.mining.forRequest
import com.ankiminer.android.ui.mining.request
import com.ankiminer.android.ui.mining.toCurationSessionState
import com.ankiminer.android.ui.video.AudioTrackPickerError
import com.ankiminer.android.ui.video.AudioTrackPickerState
import com.ankiminer.android.ui.video.CurationPlayerUiState
import com.ankiminer.android.ui.video.CurationUiState
import com.ankiminer.android.ui.video.DocumentSelectionError
import com.ankiminer.android.ui.video.DocumentSlotState
import com.ankiminer.android.ui.video.MiningCommandError
import com.ankiminer.android.ui.video.TimingPreviewError
import com.ankiminer.android.ui.video.VideoMiningUiState
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val DEFINITION_DEBOUNCE_MS = 150L
private const val MAX_SUBTITLE_OFFSET_DRAFT_CODE_POINTS = 64
internal val AUDIO_EXTENSIONS = setOf("m4b", "mp3", "m4a", "aac", "ogg", "opus", "flac", "wav")

class MediaMiningViewModel internal constructor(
    private val repository: MiningRepository,
    private val safBroker: SafBroker,
    internal val lane: MiningLane,
    private val runtimeWorkState: StateFlow<RuntimeWorkCoordinator.Kind?> = MutableStateFlow(null),
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    selectionInventory: SafSelectionInventory? = null,
    selectionIoDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val definitionLookup: DefinitionLookupService? = null,
    private val cueLookup: SubtitleCueLookupService = NO_CUE_LOOKUP,
    effectiveSubtitleOffset: Flow<Double?> = flowOf(null),
    audioPaddingSeconds: Flow<Double?> = flowOf(null),
    fieldMap: Flow<Map<String, String>> = flowOf(emptyMap()),
    audioPacks: Flow<List<InstalledAudioPack>> = flowOf(emptyList()),
    private val timingPreviewOpener: TimingPreviewOpener? = null,
    timingPreviewCleanupDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val undoManager: MiningRunUndoManager? = null,
    private val audioTrackProbeOpener: AudioTrackProbeOpener? = null,
    secondarySubtitleEnabled: Flow<Boolean> = flowOf(false),
    deckName: Flow<String?> = flowOf(null),
    private val curationPreviewSettings: CurationPreviewSettingsRepository? = null,
) : ViewModel() {
    private val subtitleOffsetDraftKey = "${lane.savedStateKeyPrefix}.subtitleOffsetDraft"
    private val secondarySubtitleOffsetDraftKey =
        "${lane.savedStateKeyPrefix}.secondarySubtitleOffsetDraft"

    private data class LocalState(
        val video: DocumentSlotState = DocumentSlotState(),
        val subtitle: DocumentSlotState = DocumentSlotState(),
        val subtitleOffsetDraft: String = "",
        /** Settings toggle, already gated to lanes that have a translation slot. */
        val secondarySubtitleEnabled: Boolean = false,
        val secondarySubtitle: DocumentSlotState = DocumentSlotState(),
        val secondarySubtitleOffsetDraft: String = "",
        val globalSubtitleOffset: Double? = null,
        val audioPaddingSeconds: Double? = null,
        val fieldMap: Map<String, String> = emptyMap(),
        val audioPacks: List<InstalledAudioPack> = emptyList(),
        val curationDraft: SharedCurationDraft? = null,
        val previousPageSelectedCount: Int = 0,
        val pending: MiningPendingState = MiningPendingState(),
        val commandError: MiningCommandError? = null,
        val timingPreviewPending: Boolean = false,
        val timingPreviewError: TimingPreviewError? = null,
        val audioTrackOverride: Long? = null,
        /** The track picker's probe of the current video: the track the engine picks by itself. */
        val audioTrackAutoIndex: Long? = null,
        val audioTrackProbePending: Boolean = false,
        val audioTrackPickerError: AudioTrackPickerError? = null,
        val undoConfirmationNoteCount: Int? = null,
        val deckName: String? = null,
        /** The deck the current run started with; the result line names it even if Settings changed since. */
        val runDeckName: String? = null,
        /** The last run's Undo receipt, restored after Android killed the app in the background. */
        val restoredReceipt: MiningReceipt? = null,
    )

    /**
     * Everything the undo affordance needs beyond [repository]/[localState]: the raw runtime-work
     * lease (unlike [VideoMiningUiState.runtimeConflict], not gated to [MiningRunState.Idle]) and
     * the process-owned undo manager's own bookkeeping, folded into one flow so the top-level
     * `combine` below stays at five arguments.
     */
    private data class AuxState(
        val activeKind: RuntimeWorkCoordinator.Kind?,
        val undoneRuns: Map<String, UndoneRunReceipt>,
        val undoActive: Boolean,
    )

    private enum class DocumentKind {
        VIDEO,
        SUBTITLE,
        SECONDARY_SUBTITLE,
    }

    private data class DefinitionFocusKey(
        val runId: String,
        val requestId: String,
        val pageIndex: Long?,
        val focusedCandidateId: String?,
    )

    private data class CueLookupKey(
        val runId: String,
        val videoPath: String,
        val subtitlePath: String,
    )

    private data class CueState(
        val key: CueLookupKey,
        val cues: List<SubtitleCue> = emptyList(),
        val unavailable: Boolean = false,
    )

    private val localState =
        MutableStateFlow(
            LocalState(
                subtitleOffsetDraft =
                    savedOffsetDraft(
                        subtitleOffsetDraftKey,
                        savedStateHandle.get<String>(subtitleOffsetDraftKey).orEmpty(),
                    ),
                secondarySubtitleOffsetDraft =
                    savedOffsetDraft(
                        secondarySubtitleOffsetDraftKey,
                        savedStateHandle.get<String>(secondarySubtitleOffsetDraftKey).orEmpty(),
                    ),
            ),
        )
    private val definitionState = MutableStateFlow(CurationDefinitionState())
    private val receiptStore = MiningReceiptStore(savedStateHandle, "${lane.savedStateKeyPrefix}.receipt")

    /**
     * The terminal state found at construction when it is the process-start placeholder for a run an
     * earlier process lost: no run id, no result. One durable interruption record covers every lane,
     * so it may stand for another tab's run; it is not a run of this lane and must not replace this
     * lane's saved receipt, which shows again once the lane is back to Idle.
     */
    private val startupPlaceholder: MiningRunState? =
        repository.state.value.takeIf { it.isTerminal && it.runId == null && it.terminalResult == null }
    private val cueState = MutableStateFlow<CueState?>(null)
    private val mutableTimingPreviewState = MutableStateFlow<TimingPreviewState?>(null)
    val timingPreviewState: StateFlow<TimingPreviewState?> = mutableTimingPreviewState
    private val mutableAudioTrackPickerState = MutableStateFlow<AudioTrackPickerState?>(null)
    val audioTrackPickerState: StateFlow<AudioTrackPickerState?> = mutableAudioTrackPickerState
    private val mutableCurationSubtitlesShown = MutableStateFlow(true)

    /** Whether curation draws the cue over the video; remembered across runs by the store. */
    val curationSubtitlesShown: StateFlow<Boolean> = mutableCurationSubtitlesShown
    private val timingPreviewCleanupScope =
        CoroutineScope(SupervisorJob() + timingPreviewCleanupDispatcher)
    private var timingPreviewSession: TimingPreviewSession? = null
    private var timingPreviewOpenJob: Job? = null
    private var definitionJob: Job? = null
    private var videoDocumentRequest = 0L
    private var subtitleDocumentRequest = 0L
    private var secondarySubtitleDocumentRequest = 0L
    private var videoDocumentJob: Job? = null
    private var subtitleDocumentJob: Job? = null
    private var secondarySubtitleDocumentJob: Job? = null
    private val videoSelection =
        SavedDocumentSelectionStore(
            savedStateHandle = savedStateHandle,
            keyPrefix = "${lane.savedStateKeyPrefix}.document",
            inventory = selectionInventory,
            inventorySlot = lane.documentSlot,
            ioDispatcher = selectionIoDispatcher,
        )
    private val subtitleSelection =
        SavedDocumentSelectionStore(
            savedStateHandle = savedStateHandle,
            keyPrefix = "${lane.savedStateKeyPrefix}.subtitle",
            inventory = selectionInventory,
            inventorySlot = lane.subtitleSlot,
            ioDispatcher = selectionIoDispatcher,
        )

    /** Null on lanes without a translation track; every secondary entry point checks it. */
    private val secondarySubtitleSelection =
        lane.secondarySubtitleSlot?.let { slot ->
            SavedDocumentSelectionStore(
                savedStateHandle = savedStateHandle,
                keyPrefix = "${lane.savedStateKeyPrefix}.secondarySubtitle",
                inventory = selectionInventory,
                inventorySlot = slot,
                ioDispatcher = selectionIoDispatcher,
            )
        }

    /** Small app-shell state; progress-only repository updates are filtered before composition. */
    internal val navigationWorkflowState: StateFlow<NavigationWorkflowState> =
        repository.state
            .map { it.toNavigationWorkflowState() }
            .distinctUntilChanged()
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = repository.state.value.toNavigationWorkflowState(),
            )

    private val auxState: Flow<AuxState> =
        combine(
            runtimeWorkState,
            undoManager?.undoneRuns ?: flowOf(emptyMap()),
            undoManager?.undoActive ?: flowOf(false),
        ) { activeKind, undoneRuns, undoActive -> AuxState(activeKind, undoneRuns, undoActive) }

    val uiState: StateFlow<VideoMiningUiState> =
        combine(
            repository.state,
            localState,
            auxState,
            definitionState,
            cueState,
        ) { runState, local, aux, definition, cues ->
            val curating = runState as? MiningRunState.Curating
            val curation =
                curating?.request?.let { request ->
                    request.toUiState(
                        draft = local.curationDraft,
                        previousPageSelectedCount = local.previousPageSelectedCount,
                        definition = definition.visible,
                        player = curating.toPlayerUiState(cues),
                        audioPaddingSeconds =
                            local.audioPaddingSeconds ?: EngineDefaults.AUDIO_PADDING_SECONDS,
                    )
                }
            val repositoryCurationPending =
                (runState as? MiningRunState.Curating)?.pageSubmissionPending == true
            // Own-lane in-flight is `local.pending.undo`; `aux.undoActive` catches the sibling
            // lane's undo (same process-owned manager) plus the narrow handoff gap between the
            // delete phase releasing its ANKI_SETUP lease and the revert phase acquiring RESOURCE,
            // during which `aux.activeKind` alone would read null.
            val restored = local.restoredReceipt?.takeIf { runState == MiningRunState.Idle }
            // A receipt whose known-words revert is still owed is not a finished undo: Undo stays
            // offered so it can retry the revert.
            val undoneReceipt =
                (runState.runId ?: restored?.runId)
                    ?.let { aux.undoneRuns[it] }
                    ?.takeIf { it.knownWordsReverted }
            val undoAvailable =
                undoManager != null &&
                    (
                        (runState.isTerminal && runState.terminalResult?.cardIds?.isNotEmpty() == true) ||
                            restored != null
                    ) &&
                    undoneReceipt == null &&
                    aux.activeKind == null &&
                    !aux.undoActive &&
                    !local.pending.undo &&
                    !local.pending.reset
            VideoMiningUiState(
                video = local.video,
                subtitle = local.subtitle,
                subtitleOffsetDraft = local.subtitleOffsetDraft,
                subtitleOffsetDraftInvalid = local.subtitleOffsetDraftInvalid,
                secondarySubtitleEnabled = local.secondarySubtitleEnabled,
                secondarySubtitle = local.secondarySubtitle,
                secondarySubtitleOffsetDraft = local.secondarySubtitleOffsetDraft,
                secondarySubtitleOffsetDraftInvalid =
                    local.secondarySubtitleEnabled && local.secondarySubtitleOffsetMs == null,
                effectiveSubtitleOffset =
                    local.subtitleOffsetOverride
                        ?: local.globalSubtitleOffset
                        ?: ENGINE_DEFAULT_SUBTITLE_OFFSET,
                advisories =
                    miningFieldAdvisories(local.fieldMap, local.audioPacks, audioLane = lane == MiningLane.AUDIO),
                resultDeckName = local.runDeckName,
                runState = runState,
                curation = curation,
                startPending = local.pending.start,
                curationPending = local.pending.curation || repositoryCurationPending,
                cancelPending = local.pending.cancel || runState.cancellationPending,
                resetPending = local.pending.reset,
                commandError = local.commandError,
                timingPreviewPending = local.timingPreviewPending,
                timingPreviewError = local.timingPreviewError,
                audioTrackOverride = local.audioTrackOverride,
                audioTrackAutoIndex = local.audioTrackAutoIndex,
                audioTrackProbePending = local.audioTrackProbePending,
                audioTrackPickerError = local.audioTrackPickerError,
                // The tab's own probe or timing preview holds that lease; its button spinner already
                // says so, and a banner calling it another run would be wrong.
                runtimeConflict =
                    aux.activeKind?.toRuntimeConflict()?.takeIf {
                        runState.acceptsInputEdits &&
                            // The tab's own undo is not another run either.
                            !local.pending.undo &&
                            !local.timingPreviewPending &&
                            !local.audioTrackProbePending
                    },
                undoConfirmationNoteCount = local.undoConfirmationNoteCount,
                undoneNoteCount = undoneReceipt?.deletedNotes,
                undoAvailable = undoAvailable,
                undoPending = local.pending.undo,
                restoredReceipt = restored,
            )
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = VideoMiningUiState(runState = repository.state.value),
        )

    init {
        if (startupPlaceholder != null || repository.state.value == MiningRunState.Idle) {
            receiptStore.restore()?.let { receipt -> localState.update { it.copy(restoredReceipt = receipt) } }
        }
        curationPreviewSettings?.let { store ->
            viewModelScope.launch {
                store.subtitlesShown.collect { mutableCurationSubtitlesShown.value = it }
            }
        }
        viewModelScope.launch {
            effectiveSubtitleOffset.distinctUntilChanged().collect { offset ->
                localState.update { local ->
                    local.copy(globalSubtitleOffset = offset?.takeIf { it.isFinite() })
                }
            }
        }
        if (secondarySubtitleSelection != null) {
            viewModelScope.launch {
                secondarySubtitleEnabled.distinctUntilChanged().collect { enabled ->
                    localState.update { local -> local.copy(secondarySubtitleEnabled = enabled) }
                }
            }
        }
        viewModelScope.launch {
            audioPaddingSeconds.distinctUntilChanged().collect { padding ->
                localState.update { local ->
                    local.copy(audioPaddingSeconds = padding?.takeIf { it.isFinite() && it >= 0 })
                }
            }
        }
        viewModelScope.launch {
            deckName.distinctUntilChanged().collect { name ->
                localState.update { local -> local.copy(deckName = name) }
            }
        }
        viewModelScope.launch {
            fieldMap.distinctUntilChanged().collect { currentFieldMap ->
                localState.update { local -> local.copy(fieldMap = currentFieldMap) }
            }
        }
        viewModelScope.launch {
            audioPacks.distinctUntilChanged().collect { currentPacks ->
                localState.update { local -> local.copy(audioPacks = currentPacks) }
            }
        }
        viewModelScope.launch {
            repository.state.collect { runState ->
                // StateFlow conflates, so Starting alone may never be seen: any in-flight state means a
                // new run, and Undo must not reach the older run's notes after a process kill.
                if (!runState.acceptsInputEdits) forgetReceipt()
                if (runState is MiningRunState.Curating) {
                    val saved = repository.curationSessionState()
                    localState.update { local ->
                        if (local.curationDraft?.matches(runState.request) == true) {
                            local
                        } else {
                            local.copy(
                                curationDraft =
                                    saved?.draftFor(runState.request)
                                        ?: runState.request.defaultCurationDraft(),
                                previousPageSelectedCount =
                                    saved
                                        ?.previousPageSelectedCount
                                        ?.takeIf { saved.runId == runState.request.runId }
                                        ?: local.previousPageSelectedCount.takeIf {
                                            local.curationDraft?.runId == runState.request.runId
                                        } ?: 0,
                            )
                        }
                    }
                    saveCurationSession(runState.request)
                } else if (runState.isTerminal) {
                    // Identity, not equality: only the placeholder object found at construction is
                    // exempt, never a later run of this lane that fails the same way.
                    if (runState !== startupPlaceholder) saveReceipt(runState)
                    definitionJob?.cancel()
                    definitionJob = null
                    requestDefinition(null, null)
                    repository.clearCurationSessionState(runState.runId)
                    localState.update { local ->
                        local.copy(
                            curationDraft = null,
                            previousPageSelectedCount = 0,
                            pending = local.pending.afterTerminalState(),
                            audioTrackOverride =
                                if (runState is MiningRunState.Success) null else local.audioTrackOverride,
                        )
                    }
                }
            }
        }
        if (definitionLookup != null) {
            viewModelScope.launch {
                uiState
                    .map { state ->
                        state.curation?.let { curation ->
                            DefinitionFocusKey(
                                runId = curation.runId,
                                requestId = curation.requestId,
                                pageIndex = curation.page?.pageIndex,
                                focusedCandidateId = curation.focusedCandidateId,
                            )
                        }
                    }.distinctUntilChanged()
                    .collect { focus ->
                        val request =
                            (repository.state.value as? MiningRunState.Curating)
                                ?.request
                                ?.takeIf {
                                    focus != null &&
                                        it.runId == focus.runId &&
                                        it.requestId == focus.requestId &&
                                        it.page?.pageIndex == focus.pageIndex
                                }
                        requestDefinition(request, focus?.focusedCandidateId)
                    }
            }
        }
        viewModelScope.launch {
            repository.state
                .map { runState -> (runState as? MiningRunState.Curating)?.cueLookupKey() }
                .distinctUntilChanged()
                .collectLatest { key -> loadCues(key) }
        }
        videoSelection.restore()?.let { selection ->
            resolveDocument(DocumentKind.VIDEO, selection.uri, restoring = true)
        } ?: videoSelection.clear()
        subtitleSelection.restore()?.let { selection ->
            resolveDocument(DocumentKind.SUBTITLE, selection.uri, restoring = true)
        } ?: subtitleSelection.clear()
        // Restored even while the toggle is off: a hidden pick is kept, as desktop keeps it, but
        // never sent.
        secondarySubtitleSelection?.let { store ->
            store.restore()?.let { selection ->
                resolveDocument(DocumentKind.SECONDARY_SUBTITLE, selection.uri, restoring = true)
            } ?: store.clear()
        }
    }

    fun onVideoPicked(uri: String) = resolveDocument(DocumentKind.VIDEO, uri)

    fun onSubtitlePicked(uri: String) = resolveDocument(DocumentKind.SUBTITLE, uri)

    fun onSecondarySubtitlePicked(uri: String) {
        if (secondarySubtitleSelection == null) return
        resolveDocument(DocumentKind.SECONDARY_SUBTITLE, uri)
    }

    fun clearVideo() {
        if (
            !repository.state.value.acceptsInputEdits ||
            localState.value.pending.start ||
            localState.value.timingPreviewPending ||
            mutableTimingPreviewState.value != null ||
            localState.value.audioTrackProbePending ||
            mutableAudioTrackPickerState.value != null
        ) {
            return
        }
        AppLog.i(
            LogComponent.UI,
            "command",
            "command" to "source_clear",
            "source" to "video",
            "outcome" to "ok",
        )
        videoDocumentRequest += 1
        videoDocumentJob?.cancel()
        val document = localState.value.video.document
        localState.update {
            it.copy(video = DocumentSlotState(), audioTrackOverride = null, audioTrackAutoIndex = null)
        }
        videoSelection.clear()
        document?.let(::releaseDocument)
    }

    fun clearSubtitle() = clearSubtitleDocument(DocumentKind.SUBTITLE)

    fun clearSecondarySubtitle() {
        if (secondarySubtitleSelection == null) return
        clearSubtitleDocument(DocumentKind.SECONDARY_SUBTITLE)
    }

    private fun clearSubtitleDocument(kind: DocumentKind) {
        if (
            !repository.state.value.acceptsInputEdits ||
            localState.value.pending.start ||
            localState.value.timingPreviewPending ||
            mutableTimingPreviewState.value != null ||
            localState.value.audioTrackProbePending ||
            mutableAudioTrackPickerState.value != null
        ) {
            return
        }
        AppLog.i(
            LogComponent.UI,
            "command",
            "command" to "source_clear",
            "source" to kind.name.lowercase(),
            "outcome" to "ok",
        )
        when (kind) {
            DocumentKind.SUBTITLE -> {
                subtitleDocumentRequest += 1
                subtitleDocumentJob?.cancel()
            }
            DocumentKind.SECONDARY_SUBTITLE -> {
                secondarySubtitleDocumentRequest += 1
                secondarySubtitleDocumentJob?.cancel()
            }
            DocumentKind.VIDEO -> error("Video has its own clear")
        }
        val document = localState.value.document(kind)
        localState.update { local ->
            when (kind) {
                DocumentKind.SECONDARY_SUBTITLE -> local.copy(secondarySubtitle = DocumentSlotState())
                else -> local.copy(subtitle = DocumentSlotState())
            }
        }
        selectionStore(kind).clear()
        document?.let(::releaseDocument)
    }

    fun dismissDocumentError(kind: DocumentSelectionError) {
        localState.update { local ->
            when (kind) {
                DocumentSelectionError.VIDEO ->
                    local.copy(video = local.video.copy(error = null))
                DocumentSelectionError.AUDIO_TYPE ->
                    local.copy(video = local.video.copy(error = null))
                DocumentSelectionError.SUBTITLE,
                DocumentSelectionError.SUBTITLE_TYPE,
                ->
                    local.copy(subtitle = local.subtitle.copy(error = null))
                DocumentSelectionError.SECONDARY_SUBTITLE,
                DocumentSelectionError.SECONDARY_SUBTITLE_TYPE,
                ->
                    local.copy(secondarySubtitle = local.secondarySubtitle.copy(error = null))
            }
        }
    }

    fun dismissCommandError() {
        localState.update { it.copy(commandError = null) }
    }

    fun dismissTimingPreviewError() {
        localState.update { it.copy(timingPreviewError = null) }
    }

    fun setSubtitleOffsetDraft(value: String) {
        val local = localState.value
        if (
            !repository.state.value.acceptsInputEdits ||
            local.pending.start ||
            local.pending.reset ||
            local.timingPreviewPending ||
            mutableTimingPreviewState.value != null
        ) {
            return
        }
        updateSubtitleOffsetDraft(value)
    }

    fun setSecondarySubtitleOffsetDraft(value: String) {
        val local = localState.value
        if (
            secondarySubtitleSelection == null ||
            !repository.state.value.acceptsInputEdits ||
            local.pending.start ||
            local.pending.reset ||
            local.timingPreviewPending ||
            mutableTimingPreviewState.value != null
        ) {
            return
        }
        updateSecondarySubtitleOffsetDraft(value)
    }

    fun openTimingPreview() {
        val opener = timingPreviewOpener ?: return
        while (true) {
            val local = localState.value
            val video = local.video.document ?: return
            val subtitle = local.subtitle.document ?: return
            if (
                local.video.isResolving ||
                local.subtitle.isResolving ||
                !repository.state.value.acceptsInputEdits ||
                local.subtitleOffsetDraftInvalid ||
                local.pending.start ||
                local.pending.reset ||
                local.timingPreviewPending ||
                mutableTimingPreviewState.value != null ||
                local.audioTrackProbePending ||
                mutableAudioTrackPickerState.value != null
            ) {
                return
            }
            if (
                localState.compareAndSet(
                    local,
                    local.copy(
                        timingPreviewPending = true,
                        timingPreviewError = null,
                    ),
                )
            ) {
                val videoRequest = videoDocumentRequest
                val subtitleRequest = subtitleDocumentRequest
                val initialOffset =
                    local.subtitleOffsetOverride
                        ?: local.globalSubtitleOffset
                        ?: ENGINE_DEFAULT_SUBTITLE_OFFSET
                timingPreviewOpenJob =
                    viewModelScope.launch {
                        try {
                            val result = opener.open(subtitle)
                            result.fold(
                                onSuccess = { session ->
                                    val current = localState.value
                                    if (
                                        !repository.state.value.acceptsInputEdits ||
                                        current.video.isResolving ||
                                        current.subtitle.isResolving ||
                                        current.video.document?.uri != video.uri ||
                                        current.subtitle.document?.uri != subtitle.uri ||
                                        !isCurrentDocumentRequest(
                                            DocumentKind.VIDEO,
                                            videoRequest,
                                        ) ||
                                        !isCurrentDocumentRequest(
                                            DocumentKind.SUBTITLE,
                                            subtitleRequest,
                                        ) ||
                                        mutableTimingPreviewState.value != null
                                    ) {
                                        queueTimingPreviewClose(session)
                                    } else {
                                        timingPreviewSession = session
                                        mutableTimingPreviewState.value =
                                            TimingPreviewState(
                                                initialOffset = initialOffset,
                                                workingOffset = initialOffset,
                                                previewingUnshifted = false,
                                                cues = session.cues,
                                                selectedCueIndex = null,
                                            )
                                    }
                                },
                                onFailure = { failure ->
                                    publishTimingPreviewFailure(failure)
                                },
                            )
                        } catch (failure: CancellationException) {
                            throw failure
                        } catch (failure: Exception) {
                            publishTimingPreviewFailure(failure)
                        } finally {
                            localState.update { it.copy(timingPreviewPending = false) }
                            timingPreviewOpenJob = null
                        }
                    }
                return
            }
        }
    }

    fun selectTimingPreviewCue(index: Int) {
        mutableTimingPreviewState.update { state -> state?.selectCue(index) }
    }

    fun nudgeTimingPreview(delta: Double) {
        mutableTimingPreviewState.update { state -> state?.nudge(delta) }
    }

    fun setTimingPreviewWorkingOffset(value: Double) {
        if (!value.isFinite()) return
        mutableTimingPreviewState.update { state -> state?.setWorking(value) }
    }

    fun toggleTimingPreviewUnshifted() {
        mutableTimingPreviewState.update { state -> state?.toggleUnshifted() }
    }

    fun applyTimingPreview() {
        val state = mutableTimingPreviewState.value ?: return
        updateSubtitleOffsetDraft(state.workingOffset.toString())
        closeTimingPreview()
    }

    fun closeTimingPreview() {
        mutableTimingPreviewState.value = null
        val session = timingPreviewSession
        timingPreviewSession = null
        if (session != null) {
            localState.update { it.copy(timingPreviewPending = true) }
            queueTimingPreviewClose(session, clearPendingOnFinish = true)
        }
    }

    fun openAudioTrackPicker() {
        val opener = audioTrackProbeOpener ?: return
        while (true) {
            val local = localState.value
            val video = local.video.document ?: return
            if (
                local.video.isResolving ||
                !repository.state.value.acceptsInputEdits ||
                local.pending.start ||
                local.pending.reset ||
                local.timingPreviewPending ||
                mutableTimingPreviewState.value != null ||
                local.audioTrackProbePending ||
                mutableAudioTrackPickerState.value != null
            ) {
                return
            }
            if (
                localState.compareAndSet(
                    local,
                    local.copy(
                        audioTrackProbePending = true,
                        audioTrackPickerError = null,
                    ),
                )
            ) {
                val videoRequest = videoDocumentRequest
                viewModelScope.launch {
                    try {
                        val result = opener.probe(video)
                        result.fold(
                            onSuccess = { list ->
                                publishAudioTrackPicker(video, videoRequest, list)
                            },
                            onFailure = { failure ->
                                publishAudioTrackPickerFailure(failure)
                            },
                        )
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (failure: Exception) {
                        publishAudioTrackPickerFailure(failure)
                    } finally {
                        localState.update { it.copy(audioTrackProbePending = false) }
                    }
                }
                return
            }
        }
    }

    fun selectAudioTrack(index: Long?) {
        mutableAudioTrackPickerState.update { state -> state?.copy(selectedAudioIndex = index) }
    }

    fun applyAudioTrackPicker() {
        val state = mutableAudioTrackPickerState.value ?: return
        if (state.tracks.size >= 2) {
            localState.update { it.copy(audioTrackOverride = state.selectedAudioIndex) }
        }
        mutableAudioTrackPickerState.value = null
    }

    fun dismissAudioTrackPicker() {
        mutableAudioTrackPickerState.value = null
    }

    /** The curation preview's CC button: applies at once and is remembered for the next run. */
    fun setCurationSubtitlesShown(shown: Boolean) {
        mutableCurationSubtitlesShown.value = shown
        val store = curationPreviewSettings ?: return
        viewModelScope.launch {
            try {
                store.setSubtitlesShown(shown)
            } catch (failure: IOException) {
                AppLog.w(
                    LogComponent.UI,
                    "curationSubtitles.write",
                    failure,
                    "shown" to shown,
                    "outcome" to "fail",
                )
            }
        }
    }

    fun dismissAudioTrackPickerError() {
        localState.update { it.copy(audioTrackPickerError = null) }
    }

    fun start() {
        while (true) {
            val local = localState.value
            val input = buildVideoInput(local) ?: return
            val runState = repository.state.value
            if (!runState.acceptsInputEdits ||
                runtimeWorkState.value != null ||
                local.video.isResolving ||
                local.subtitle.isResolving ||
                (local.secondarySubtitleEnabled && local.secondarySubtitle.isResolving) ||
                local.pending.start ||
                local.pending.reset ||
                local.pending.undo ||
                local.timingPreviewPending ||
                mutableTimingPreviewState.value != null ||
                local.audioTrackProbePending ||
                mutableAudioTrackPickerState.value != null
            ) {
                return
            }
            val restart = runState.isTerminal
            if (localState.compareAndSet(
                    local,
                    local.copy(
                        pending =
                            if (restart) {
                                local.pending.beginRetry()
                            } else {
                                local.pending.begin(MiningPendingAction.START)
                            },
                        commandError = null,
                        previousPageSelectedCount = 0,
                        runDeckName = local.deckName,
                    ),
                )
            ) {
                if (restart) launchRestart(runState.runId, input) else launchStart(input)
                return
            }
        }
    }

    /** Row taps: move the detail, leave inclusion alone. */
    fun focusCandidate(candidateId: String?) {
        val request = (repository.state.value as? MiningRunState.Curating)?.request ?: return
        if (isCurationSubmissionPending() || localState.value.pending.cancel) return
        localState.update { local ->
            val draft = local.curationDraft?.forRequest(request) ?: request.defaultCurationDraft()
            local.copy(curationDraft = draft.focusCandidate(request, candidateId))
        }
        saveCurationSession(request)
    }

    /** Checkbox: change inclusion, leave the detail where it is. */
    fun setCandidateSelected(
        candidateId: String,
        selected: Boolean,
    ) {
        val request = (repository.state.value as? MiningRunState.Curating)?.request ?: return
        if (isCurationSubmissionPending() || localState.value.pending.cancel) return
        LogContext.withRunId(request.runId) {
            AppLog.i(
                LogComponent.UI,
                "command",
                "command" to "target_change",
                "target" to "candidate",
                "selected" to selected,
                "outcome" to "ok",
            )
        }
        localState.update { local ->
            val draft = local.curationDraft?.forRequest(request) ?: request.defaultCurationDraft()
            local.copy(curationDraft = draft.setCandidateSelected(request, candidateId, selected))
        }
        saveCurationSession(request)
    }

    /** Stage one row for the known-word list; the repository commits only after final confirm. */
    fun markCandidateKnown(
        candidateId: String,
        known: Boolean,
    ) {
        val request = (repository.state.value as? MiningRunState.Curating)?.request ?: return
        if (isCurationSubmissionPending() || localState.value.pending.cancel) return
        localState.update { local ->
            val draft = local.curationDraft?.forRequest(request) ?: request.defaultCurationDraft()
            local.copy(curationDraft = draft.markKnown(request, candidateId, known))
        }
        saveCurationSession(request)
    }

    /**
     * Bulk change over the rows the user can actually see. Hidden selections survive, and focus is
     * reconciled against the projection the caller supplies.
     */
    fun setSelectionForVisible(
        visibleCandidateIds: List<String>,
        selected: Boolean,
    ) {
        val request = (repository.state.value as? MiningRunState.Curating)?.request ?: return
        if (isCurationSubmissionPending() || localState.value.pending.cancel) return
        LogContext.withRunId(request.runId) {
            AppLog.i(
                LogComponent.UI,
                "command",
                "command" to "target_change",
                "target" to "selection",
                "count" to visibleCandidateIds.size,
                "selected" to selected,
                "outcome" to "ok",
            )
        }
        localState.update { local ->
            val draft = local.curationDraft?.forRequest(request) ?: request.defaultCurationDraft()
            local.copy(
                curationDraft =
                    draft
                        .setSelectionForVisible(request, visibleCandidateIds, selected)
                        .reconcileFocus(visibleCandidateIds),
            )
        }
        saveCurationSession(request)
    }

    /** Called when search, filter, or sort changes which candidates remain on screen. */
    fun reconcileCurationFocus(
        visibleCandidateIds: List<String>,
        previousVisibleIds: List<String>,
    ) {
        val request = (repository.state.value as? MiningRunState.Curating)?.request ?: return
        localState.update { local ->
            val draft = local.curationDraft?.forRequest(request) ?: return@update local
            local.copy(
                curationDraft = draft.reconcileFocus(visibleCandidateIds, previousVisibleIds),
            )
        }
        saveCurationSession(request)
    }

    fun selectSentence(
        candidateId: String,
        sentenceId: String,
    ) {
        val request = (repository.state.value as? MiningRunState.Curating)?.request ?: return
        if (isCurationSubmissionPending() || localState.value.pending.cancel) return
        LogContext.withRunId(request.runId) {
            AppLog.i(
                LogComponent.UI,
                "command",
                "command" to "target_change",
                "target" to "sentence",
                "outcome" to "ok",
            )
        }
        localState.update { local ->
            val draft = local.curationDraft?.forRequest(request) ?: request.defaultCurationDraft()
            val updated = draft.selectSentence(request, candidateId, sentenceId) ?: return@update local
            local.copy(curationDraft = updated)
        }
        saveCurationSession(request)
    }

    fun expandSentencePrev(candidateId: String) =
        changeCurationTarget(candidateId, target = "expansion") { draft, request ->
            draft.expandSentence(request, candidateId, 1, 0)
        }

    fun expandSentenceNext(candidateId: String) =
        changeCurationTarget(candidateId, target = "expansion") { draft, request ->
            draft.expandSentence(request, candidateId, 0, 1)
        }

    fun resetSentenceExpansion(candidateId: String) =
        changeCurationTarget(candidateId, target = "expansion") { draft, request ->
            draft.resetExpansion(request, candidateId)
        }

    fun setClipWindow(
        candidateId: String,
        window: CurationClipWindow,
    ) = changeCurationTarget(candidateId, target = "clip") { draft, request ->
        draft.setClipWindow(request, candidateId, window)
    }

    fun resetClipWindow(candidateId: String) =
        changeCurationTarget(candidateId, target = "clip") { draft, request ->
            draft.resetClipWindow(request, candidateId)
        }

    private fun changeCurationTarget(
        candidateId: String,
        target: String,
        transform: (SharedCurationDraft, CurationRequest) -> SharedCurationDraft?,
    ) {
        val request = (repository.state.value as? MiningRunState.Curating)?.request ?: return
        if (isCurationSubmissionPending() || localState.value.pending.cancel) return
        if (request.candidates.none { it.candidateId == candidateId }) return
        LogContext.withRunId(request.runId) {
            AppLog.i(
                LogComponent.UI,
                "command",
                "command" to "target_change",
                "target" to target,
                "outcome" to "ok",
            )
        }
        localState.update { local ->
            val draft = local.curationDraft?.forRequest(request) ?: request.defaultCurationDraft()
            val updated = transform(draft, request) ?: return@update local
            local.copy(curationDraft = updated)
        }
        saveCurationSession(request)
    }

    fun confirmCuration() = submitCuration(finishRemainingPages = false)

    /** Finish (N): this page with its selection, every later page with [] (D5). Cancel still sends null. */
    fun finishCuration() = submitCuration(finishRemainingPages = true)

    private fun submitCuration(finishRemainingPages: Boolean) {
        val runState = repository.state.value as? MiningRunState.Curating ?: return
        if (runState.pageSubmissionPending) return
        val finishing = finishRemainingPages && !runState.request.isFinalPage
        var acceptedSelection: List<CurationSelection>? = null
        var acceptedDraft: SharedCurationDraft? = null
        var submittedPreviousPageCount: Int? = null
        while (acceptedSelection == null) {
            val local = localState.value
            if (local.pending.curation || local.pending.cancel) return
            val draft =
                local.curationDraft?.forRequest(runState.request)
                    ?: runState.request.defaultCurationDraft()
            val currentSelection = draft.selections(runState.request)
            if (localState.compareAndSet(
                    local,
                    local.copy(
                        pending = local.pending.begin(MiningPendingAction.CURATION),
                        commandError = null,
                    ),
                )
            ) {
                acceptedSelection = currentSelection
                acceptedDraft = draft
                if (!runState.request.isFinalPage) {
                    submittedPreviousPageCount =
                        Math.addExact(local.previousPageSelectedCount, currentSelection.size)
                }
            }
        }
        val selection = requireNotNull(acceptedSelection)
        val draft = requireNotNull(acceptedDraft)
        viewModelScope.launch(LogContext.asContextElement(runState.request.runId)) {
            AppLog.i(
                LogComponent.UI,
                "command",
                "command" to if (finishing) "curation_finish" else "curation",
                "outcome" to "ok",
            )
            try {
                if (finishing) {
                    repository.finishCuration(
                        runId = runState.request.runId,
                        requestId = runState.request.requestId,
                        selection = selection,
                        pageIndex = requireNotNull(runState.request.page).pageIndex,
                        knownCandidateIds = draft.knownCandidateIds.toList(),
                    )
                } else {
                    repository.confirmCuration(
                        runId = runState.request.runId,
                        requestId = runState.request.requestId,
                        selection = selection,
                        pageIndex = runState.request.page?.pageIndex,
                        knownCandidateIds = draft.knownCandidateIds.toList(),
                    )
                }
                if (!runState.request.isFinalPage) {
                    val previousPageSelectedCount =
                        requireNotNull(submittedPreviousPageCount)
                    repository.saveCurationSessionState(
                        draft.toCurationSessionState(previousPageSelectedCount),
                    )
                    localState.update { local ->
                        local.copy(
                            previousPageSelectedCount = previousPageSelectedCount,
                        )
                    }
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: RuntimeException) {
                AppLog.e(
                    LogComponent.UI,
                    "command",
                    failure,
                    "command" to "curation",
                    "outcome" to "fail",
                )
                localState.update { it.copy(commandError = MiningCommandError.CURATION) }
            } finally {
                localState.update {
                    it.copy(pending = it.pending.complete(MiningPendingAction.CURATION))
                }
            }
        }
    }

    fun cancel() {
        val runState = repository.state.value
        val cancellationToken = runState.cancellationToken
        val runId = runState.runId
        if (cancellationToken == null && runId == null) return
        while (true) {
            val local = localState.value
            if (local.pending.cancel) return
            if (localState.compareAndSet(
                    local,
                    local.copy(
                        pending = local.pending.begin(MiningPendingAction.CANCEL),
                        commandError = null,
                    ),
                )
            ) {
                break
            }
        }
        viewModelScope.launch(LogContext.asContextElement(runId)) {
            AppLog.i(
                LogComponent.UI,
                "command",
                "command" to "cancel",
                "outcome" to "ok",
            )
            try {
                if (cancellationToken != null) {
                    repository.cancel(cancellationToken)
                } else {
                    repository.cancel(requireNotNull(runId))
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: RuntimeException) {
                AppLog.e(
                    LogComponent.UI,
                    "command",
                    failure,
                    "command" to "cancel",
                    "outcome" to "fail",
                )
                localState.update {
                    it.copy(
                        pending = it.pending.complete(MiningPendingAction.CANCEL),
                        commandError = MiningCommandError.CANCEL,
                    )
                }
            }
        }
    }

    fun requestUndo() {
        if (!uiState.value.undoAvailable) return
        val target = undoTarget() ?: return
        if (undoManager?.undoneRuns?.value?.containsKey(target.runId) == true) {
            // The notes are already gone and only the known-words revert is retried: there is no
            // delete left to confirm.
            confirmUndo()
            return
        }
        localState.update { it.copy(undoConfirmationNoteCount = target.noteIds.size) }
    }

    fun dismissUndoConfirmation() {
        localState.update { it.copy(undoConfirmationNoteCount = null) }
    }

    fun confirmUndo() {
        val manager = undoManager ?: return
        val target = undoTarget() ?: return
        if (localState.value.pending.undo) return
        localState.update {
            it.copy(
                pending = it.pending.begin(MiningPendingAction.UNDO),
                commandError = null,
                undoConfirmationNoteCount = null,
            )
        }
        viewModelScope.launch(LogContext.asContextElement(target.runId)) {
            AppLog.i(LogComponent.UI, "command", "command" to "undo", "outcome" to "ok")
            try {
                when (val outcome = manager.undoRun(target.runId, target.noteIds, target.minedForms, target.minedFormsLanguage)) {
                    is UndoRunOutcome.Undone -> {
                        if (outcome.receipt.knownWordsReverted) {
                            receiptStore.clear()
                        } else {
                            // The revert is still owed, so the receipt stays and Undo retries it,
                            // after a process kill too.
                            localState.update { it.copy(commandError = MiningCommandError.UNDO_WORDS) }
                        }
                    }
                    UndoRunOutcome.Busy, UndoRunOutcome.DeleteFailed ->
                        localState.update { it.copy(commandError = MiningCommandError.UNDO) }
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: RuntimeException) {
                AppLog.e(LogComponent.UI, "command", failure, "command" to "undo", "outcome" to "fail")
                localState.update { it.copy(commandError = MiningCommandError.UNDO) }
            } finally {
                localState.update { it.copy(pending = it.pending.complete(MiningPendingAction.UNDO)) }
            }
        }
    }

    /** The run Undo acts on: the finished run on screen, or the receipt restored after a process kill. */
    private fun undoTarget(): MiningReceipt? {
        val runState = repository.state.value
        val result = runState.terminalResult
        val runId = runState.runId
        if (result != null && runId != null && result.cardIds.isNotEmpty()) {
            return MiningReceipt(runId, result.cardsCreated, null, result.cardIds, result.minedForms, result.minedFormsLanguage)
        }
        return localState.value.restoredReceipt.takeIf { runState == MiningRunState.Idle }
    }

    private fun forgetReceipt() {
        receiptStore.clear()
        if (localState.value.restoredReceipt != null) localState.update { it.copy(restoredReceipt = null) }
    }

    private fun saveReceipt(runState: MiningRunState) {
        val runId = runState.runId
        val result = runState.terminalResult
        if (runId == null || result == null || result.cardIds.isEmpty()) {
            // This run left nothing to undo, so no older receipt, saved or restored, may stand in for it.
            forgetReceipt()
            return
        }
        if (undoManager?.undoneRuns?.value?.get(runId)?.knownWordsReverted == true) {
            // Fully undone in this process. A saved copy would offer the same Undo again once a
            // process kill empties the manager's in-memory record; a revert still owed keeps it.
            forgetReceipt()
            return
        }
        receiptStore.save(
            MiningReceipt(runId, result.cardsCreated, localState.value.runDeckName, result.cardIds, result.minedForms, result.minedFormsLanguage),
        )
    }

    private fun launchStart(input: VideoMiningInput) {
        viewModelScope.launch {
            AppLog.i(
                LogComponent.UI,
                "command",
                "command" to "start",
                "outcome" to "ok",
            )
            try {
                repository.startVideo(input)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: RuntimeException) {
                AppLog.e(
                    LogComponent.UI,
                    "command",
                    failure,
                    "command" to "start",
                    "outcome" to "fail",
                )
                localState.update { it.copy(commandError = MiningCommandError.START) }
            } finally {
                localState.update {
                    it.copy(pending = it.pending.complete(MiningPendingAction.START))
                }
            }
        }
    }

    /** Mine from a finished run: clear its terminal state, then start with the inputs now on screen. */
    private fun launchRestart(
        previousRunId: String?,
        input: VideoMiningInput,
    ) {
        viewModelScope.launch(LogContext.asContextElement(previousRunId)) {
            AppLog.i(
                LogComponent.UI,
                "command",
                "command" to "start",
                "after" to "terminal",
                "outcome" to "ok",
            )
            try {
                repository.reset()
                localState.update { it.copy(pending = it.pending.complete(MiningPendingAction.RESET)) }
                repository.startVideo(input)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: RuntimeException) {
                AppLog.e(
                    LogComponent.UI,
                    "command",
                    failure,
                    "command" to "start",
                    "outcome" to "fail",
                )
                localState.update { it.copy(commandError = MiningCommandError.START) }
            } finally {
                localState.update {
                    it.copy(
                        pending =
                            it.pending
                                .complete(MiningPendingAction.RESET)
                                .complete(MiningPendingAction.START),
                    )
                }
            }
        }
    }

    private fun resolveDocument(
        kind: DocumentKind,
        uri: String,
        restoring: Boolean = false,
    ) {
        if (uri.isBlank() ||
            (!restoring && !repository.state.value.acceptsInputEdits) ||
            localState.value.pending.start ||
            localState.value.timingPreviewPending ||
            mutableTimingPreviewState.value != null ||
            localState.value.audioTrackProbePending ||
            mutableAudioTrackPickerState.value != null
        ) {
            return
        }
        if (!restoring) {
            AppLog.i(
                LogComponent.UI,
                "command",
                "command" to "source_pick",
                "source" to kind.name.lowercase(),
                "outcome" to "ok",
            )
        }
        val sequence =
            when (kind) {
                DocumentKind.VIDEO -> ++videoDocumentRequest
                DocumentKind.SUBTITLE -> ++subtitleDocumentRequest
                DocumentKind.SECONDARY_SUBTITLE -> ++secondarySubtitleDocumentRequest
            }
        localState.update { local ->
            when (kind) {
                DocumentKind.VIDEO ->
                    local.copy(video = local.video.copy(isResolving = true, error = null))
                DocumentKind.SUBTITLE ->
                    local.copy(subtitle = local.subtitle.copy(isResolving = true, error = null))
                DocumentKind.SECONDARY_SUBTITLE ->
                    local.copy(
                        secondarySubtitle =
                            local.secondarySubtitle.copy(isResolving = true, error = null),
                    )
            }
        }
        when (kind) {
            DocumentKind.VIDEO -> videoDocumentJob?.cancel()
            DocumentKind.SUBTITLE -> subtitleDocumentJob?.cancel()
            DocumentKind.SECONDARY_SUBTITLE -> secondarySubtitleDocumentJob?.cancel()
        }
        val job =
            viewModelScope.launch {
                try {
                    var rejectionError: DocumentSelectionError? = null
                    val result =
                        SafSelectionOwnershipTransaction(
                            broker = safBroker,
                            store = selectionStore(kind),
                        ).acquirePersistPublish(
                            uri = uri,
                            accept = { document ->
                                val error =
                                    when (kind) {
                                        DocumentKind.VIDEO -> documentSelectionError(document)
                                        DocumentKind.SUBTITLE ->
                                            if (hasSupportedSubtitleExtension(document.displayName)) {
                                                null
                                            } else {
                                                DocumentSelectionError.SUBTITLE_TYPE
                                            }
                                        DocumentKind.SECONDARY_SUBTITLE ->
                                            if (hasSupportedSubtitleExtension(document.displayName)) {
                                                null
                                            } else {
                                                DocumentSelectionError.SECONDARY_SUBTITLE_TYPE
                                            }
                                    }
                                error.also { rejectionError = it } == null
                            },
                            discardPersistedOnRejection = restoring,
                            publish = { document ->
                                check(isCurrentDocumentRequest(kind, sequence)) {
                                    "Document request became stale before publication"
                                }
                                var replaced: SafDocument? = null
                                localState.update { local ->
                                    replaced = local.document(kind)
                                    local.withDocument(kind, document)
                                }
                                replaced
                            },
                        )
                    when (result) {
                        is SafSelectionOwnershipResult.Published ->
                            result.supersededDocuments(result.value).forEach(::releaseDocument)
                        is SafSelectionOwnershipResult.Rejected ->
                            localState.update { local ->
                                local.withSelectionRejection(kind, rejectionError)
                            }
                    }
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    if (isCurrentDocumentRequest(kind, sequence)) {
                        localState.update { local -> local.withDocumentFailure(kind) }
                        if (restoring && failure.provesPermanentSafAccessLoss()) {
                            clearPermanentlyLostSelection(kind)
                        }
                    }
                }
            }
        when (kind) {
            DocumentKind.VIDEO -> {
                videoDocumentJob = job
            }
            DocumentKind.SUBTITLE -> {
                subtitleDocumentJob = job
            }
            DocumentKind.SECONDARY_SUBTITLE -> {
                secondarySubtitleDocumentJob = job
            }
        }
    }

    private suspend fun clearPermanentlyLostSelection(kind: DocumentKind) {
        try {
            SafSelectionOwnershipTransaction(safBroker, selectionStore(kind))
                .clearPersistPublishRelease(localState.value.document(kind)) { Unit }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            // Failed durable clear leaves the saved selection and grant retryable.
        }
    }

    override fun onCleared() {
        // Any acquisition completing after ViewModel teardown must take the stale path and release
        // its grant rather than publishing ownership into an unreachable LocalState.
        videoDocumentRequest += 1
        subtitleDocumentRequest += 1
        secondarySubtitleDocumentRequest += 1
        timingPreviewOpenJob?.cancel()
        timingPreviewOpenJob = null
        closeTimingPreview()
        val local = localState.value
        val video = local.video.document
        val subtitle = local.subtitle.document
        val secondarySubtitle = local.secondarySubtitle.document
        val transferredInput =
            if (video != null && subtitle != null) {
                try {
                    buildVideoInput(local)?.takeIf(repository::detachActiveSources)
                } catch (_: RuntimeException) {
                    null
                }
            } else {
                null
            }
        if (transferredInput == null) {
            video?.let { safBroker.releaseReadAccessEventually(it.uri) }
            subtitle?.let { safBroker.releaseReadAccessEventually(it.uri) }
        }
        // A hidden (toggle off) translation pick was never part of the run, so it is never transferred.
        if (transferredInput?.secondarySubtitle == null) {
            secondarySubtitle?.let { safBroker.releaseReadAccessEventually(it.uri) }
        }
        super.onCleared()
    }

    private fun releaseDocument(document: SafDocument) {
        // Once LocalState drops this document, the ViewModel no longer has enough information to
        // retry cleanup from onCleared. Transfer release to the process-scoped broker immediately;
        // a queued viewModelScope coroutine could be cancelled before its body ever starts.
        safBroker.releaseReadAccessEventually(document.uri)
    }

    private fun publishTimingPreviewFailure(failure: Throwable) {
        val error =
            when (failure) {
                is TimingPreviewBusyException -> TimingPreviewError.BUSY
                is TokenizerConfigurationFailure.Required ->
                    TimingPreviewError.TOKENIZER_REQUIRED
                else -> TimingPreviewError.OPEN
            }
        localState.update { it.copy(timingPreviewError = error) }
    }

    /** Re-validates against the current state before publishing, dropping a now-stale result. */
    private fun publishAudioTrackPicker(
        video: SafDocument,
        videoRequest: Long,
        list: AudioTrackList,
    ) {
        val current = localState.value
        if (
            !repository.state.value.acceptsInputEdits ||
            current.video.document?.uri != video.uri ||
            !isCurrentDocumentRequest(DocumentKind.VIDEO, videoRequest) ||
            mutableAudioTrackPickerState.value != null
        ) {
            return
        }
        val preselect =
            current.audioTrackOverride?.takeIf { override ->
                list.tracks.any { it.audioIndex == override }
            }
        mutableAudioTrackPickerState.value =
            AudioTrackPickerState(
                tracks = list.tracks,
                autoAudioIndex = list.autoAudioIndex,
                selectedAudioIndex = preselect,
            )
        localState.update { it.copy(audioTrackAutoIndex = list.autoAudioIndex) }
        if (list.tracks.size < 2) {
            localState.update { it.copy(audioTrackOverride = null) }
        }
    }

    private fun publishAudioTrackPickerFailure(failure: Throwable) {
        val error =
            when (failure) {
                is AudioTrackProbeBusyException -> AudioTrackPickerError.BUSY
                else -> AudioTrackPickerError.PROBE
            }
        localState.update { it.copy(audioTrackPickerError = error) }
    }

    private fun queueTimingPreviewClose(
        session: TimingPreviewSession,
        clearPendingOnFinish: Boolean = false,
    ) {
        timingPreviewCleanupScope.launch(NonCancellable) {
            try {
                session.close()
            } catch (failure: Exception) {
                AppLog.w(
                    LogComponent.SAF,
                    "timing_preview.close",
                    failure,
                    "outcome" to "fail",
                )
            } finally {
                if (clearPendingOnFinish) {
                    localState.update { it.copy(timingPreviewPending = false) }
                }
            }
        }
    }

    private fun isCurrentDocumentRequest(
        kind: DocumentKind,
        sequence: Long,
    ): Boolean =
        when (kind) {
            DocumentKind.VIDEO -> sequence == videoDocumentRequest
            DocumentKind.SUBTITLE -> sequence == subtitleDocumentRequest
            DocumentKind.SECONDARY_SUBTITLE -> sequence == secondarySubtitleDocumentRequest
        }

    private fun selectionStore(kind: DocumentKind): SavedDocumentSelectionStore =
        when (kind) {
            DocumentKind.VIDEO -> videoSelection
            DocumentKind.SUBTITLE -> subtitleSelection
            DocumentKind.SECONDARY_SUBTITLE -> requireNotNull(secondarySubtitleSelection)
        }

    private fun documentSelectionError(document: SafDocument): DocumentSelectionError? {
        if (lane != MiningLane.AUDIO) return null
        return if (isAcceptedAudioDocument(document)) null else DocumentSelectionError.AUDIO_TYPE
    }

    private fun LocalState.withDocument(
        kind: DocumentKind,
        document: SafDocument,
    ): LocalState =
        when (kind) {
            DocumentKind.VIDEO ->
                copy(
                    video = DocumentSlotState(document = document),
                    audioTrackOverride = null,
                    audioTrackAutoIndex = null,
                )
            DocumentKind.SUBTITLE -> copy(subtitle = DocumentSlotState(document = document))
            DocumentKind.SECONDARY_SUBTITLE ->
                copy(secondarySubtitle = DocumentSlotState(document = document))
        }

    private fun LocalState.document(kind: DocumentKind): SafDocument? =
        when (kind) {
            DocumentKind.VIDEO -> video.document
            DocumentKind.SUBTITLE -> subtitle.document
            DocumentKind.SECONDARY_SUBTITLE -> secondarySubtitle.document
        }

    private fun LocalState.withDocumentFailure(kind: DocumentKind): LocalState =
        when (kind) {
            DocumentKind.VIDEO ->
                copy(
                    video =
                        video.copy(
                            isResolving = false,
                            error = DocumentSelectionError.VIDEO,
                        ),
                )
            DocumentKind.SUBTITLE ->
                copy(
                    subtitle =
                        subtitle.copy(
                            isResolving = false,
                            error = DocumentSelectionError.SUBTITLE,
                        ),
                )
            DocumentKind.SECONDARY_SUBTITLE ->
                copy(
                    secondarySubtitle =
                        secondarySubtitle.copy(
                            isResolving = false,
                            error = DocumentSelectionError.SECONDARY_SUBTITLE,
                        ),
                )
        }

    private fun LocalState.withSelectionRejection(
        kind: DocumentKind,
        error: DocumentSelectionError?,
    ): LocalState =
        when (kind) {
            DocumentKind.VIDEO ->
                copy(
                    video =
                        video.copy(
                            isResolving = false,
                            error = error ?: DocumentSelectionError.VIDEO,
                        ),
                )
            DocumentKind.SUBTITLE ->
                copy(
                    subtitle =
                        subtitle.copy(
                            isResolving = false,
                            error = error ?: DocumentSelectionError.SUBTITLE,
                        ),
                )
            DocumentKind.SECONDARY_SUBTITLE ->
                copy(
                    secondarySubtitle =
                        secondarySubtitle.copy(
                            isResolving = false,
                            error = error ?: DocumentSelectionError.SECONDARY_SUBTITLE,
                        ),
                )
        }

    private fun buildVideoInput(local: LocalState): VideoMiningInput? {
        if (local.subtitleOffsetDraftInvalid) return null
        val video = local.video.document ?: return null
        val subtitle = local.subtitle.document ?: return null
        // Only an on-screen picker counts: a pick kept while the toggle is off is not sent.
        val secondary = local.secondarySubtitle.document?.takeIf { local.secondarySubtitleEnabled }
        val secondaryOffsetMs =
            if (local.secondarySubtitleEnabled) local.secondarySubtitleOffsetMs ?: return null else 0L
        return VideoMiningInput(
            video = MiningSource(uri = video.uri, displayName = video.displayName),
            subtitle = MiningSource(uri = subtitle.uri, displayName = subtitle.displayName),
            subtitleOffsetOverride = local.subtitleOffsetOverride,
            audioTrackOverride = local.audioTrackOverride,
            secondarySubtitle =
                secondary?.let { MiningSource(uri = it.uri, displayName = it.displayName) },
            secondarySubtitleOffsetMs = if (secondary != null) secondaryOffsetMs else 0L,
        )
    }

    /** Bounds [value], mirrors it into SavedState under [key], and returns what was kept. */
    private fun savedOffsetDraft(
        key: String,
        value: String,
    ): String {
        val bounded = value.takeCodePoints(MAX_SUBTITLE_OFFSET_DRAFT_CODE_POINTS)
        if (bounded.isEmpty()) {
            savedStateHandle.remove<String>(key)
        } else {
            savedStateHandle[key] = bounded
        }
        return bounded
    }

    private fun updateSubtitleOffsetDraft(value: String) {
        val bounded = savedOffsetDraft(subtitleOffsetDraftKey, value)
        localState.update { it.copy(subtitleOffsetDraft = bounded) }
    }

    private fun updateSecondarySubtitleOffsetDraft(value: String) {
        val bounded = savedOffsetDraft(secondarySubtitleOffsetDraftKey, value)
        localState.update { it.copy(secondarySubtitleOffsetDraft = bounded) }
    }

    /**
     * Whole milliseconds within the wire's ±300 s; empty means 0. Null when the text is not one,
     * which blocks the start only while the field is on screen.
     */
    private val LocalState.secondarySubtitleOffsetMs: Long?
        get() =
            if (secondarySubtitleOffsetDraft.isEmpty()) {
                0L
            } else {
                secondarySubtitleOffsetDraft
                    .toLongOrNull()
                    ?.takeIf { it in VideoMiningWireRequest.SECONDARY_SUBTITLE_OFFSET_MS }
            }

    private val LocalState.subtitleOffsetDraftInvalid: Boolean
        get() = !AppSettingsDraftParser.isOptionalDouble(subtitleOffsetDraft)

    private val LocalState.subtitleOffsetOverride: Double?
        get() =
            if (subtitleOffsetDraftInvalid) {
                null
            } else {
                AppSettingsDraftParser.optionalDouble(subtitleOffsetDraft)
            }

    private fun isCurationSubmissionPending(): Boolean =
        localState.value.pending.curation ||
            (repository.state.value as? MiningRunState.Curating)?.pageSubmissionPending == true

    private fun saveCurationSession(request: CurationRequest) {
        val local = localState.value
        val draft = local.curationDraft?.takeIf { it.matches(request) } ?: return
        repository.saveCurationSessionState(
            draft.toCurationSessionState(local.previousPageSelectedCount),
        )
    }

    private fun definitionCacheKey(request: CurationRequest?): String? =
        request?.let { "${it.runId}:${it.requestId}:${it.page?.pageIndex ?: -1L}" }

    /** Rebinds preview state, then requests the focused candidate's offline definition. */
    private fun requestDefinition(
        request: CurationRequest?,
        candidateId: String?,
    ) {
        val lookup = definitionLookup ?: return
        val cacheKey = definitionCacheKey(request)
        val current = definitionState.value
        if (current.cacheKey != cacheKey) {
            definitionJob?.cancel()
            definitionJob = null
        }
        val rebound = current.forRequest(cacheKey)
        val candidate = request?.candidates?.firstOrNull { it.candidateId == candidateId }
        val query =
            candidate?.let {
                DefinitionQuery(
                    term = it.minedForm,
                    // Miss-only: a canonical lemma may not replace a hit on card-front spelling.
                    fallbackTerm =
                        it.lemma.takeIf { lemma ->
                            lemma.isNotBlank() && lemma != it.minedForm
                        },
                    // The pane opens on the sense row the card opens on (desktop curator parity).
                    partOfSpeech = it.partOfSpeech,
                )
            }
        val transition = rebound.request(query)
        definitionState.value = transition.state
        val dispatch = transition.dispatch ?: return
        dispatchDefinition(lookup, requireNotNull(request).runId, dispatch, transition.generation)
    }

    private fun dispatchDefinition(
        lookup: DefinitionLookupService,
        runId: String,
        query: DefinitionQuery,
        generation: Long,
    ) {
        definitionJob =
            viewModelScope.launch {
                delay(DEFINITION_DEBOUNCE_MS)
                val outcome =
                    lookup.define(runId, query.term, query.fallbackTerm, query.partOfSpeech).fold(
                        onSuccess = { result ->
                            if (result.entries.isEmpty()) {
                                CurationDefinition.Missing
                            } else {
                                CurationDefinition.Loaded(result.matchedTerm, result.entries)
                            }
                        },
                        onFailure = { CurationDefinition.Unavailable },
                    )
                val landed = definitionState.value.completed(generation, query, outcome)
                definitionState.value = landed.state
                landed.dispatch?.let { next ->
                    dispatchDefinition(lookup, runId, next, landed.state.generation)
                }
            }
    }

    private fun RuntimeWorkCoordinator.Kind.toRuntimeConflict(): RuntimeWorkConflict =
        when (this) {
            RuntimeWorkCoordinator.Kind.MINING -> RuntimeWorkConflict.MINING
            RuntimeWorkCoordinator.Kind.RESOURCE -> RuntimeWorkConflict.RESOURCE
            RuntimeWorkCoordinator.Kind.ANKI_SETUP -> RuntimeWorkConflict.ANKI_SETUP
        }

    private suspend fun loadCues(key: CueLookupKey?) {
        if (key == null) {
            cueState.value = null
            return
        }
        cueState.value = CueState(key)
        val result =
            try {
                cueLookup.cues(key.runId, key.subtitlePath)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Result.failure(failure)
            }
        if ((repository.state.value as? MiningRunState.Curating)?.cueLookupKey() != key) return
        cueState.value =
            result.fold(
                onSuccess = { cues -> CueState(key = key, cues = cues) },
                onFailure = { CueState(key = key, unavailable = true) },
            )
    }

    private fun MiningRunState.Curating.cueLookupKey(): CueLookupKey? =
        media?.toCueLookupKey(request.runId)

    private fun CurationMediaBinding.toCueLookupKey(runId: String): CueLookupKey =
        CueLookupKey(
            runId = runId,
            videoPath = videoPath,
            subtitlePath = subtitlePath,
        )

    private fun MiningRunState.Curating.toPlayerUiState(cues: CueState?): CurationPlayerUiState? =
        media?.let { media ->
            val key = media.toCueLookupKey(request.runId)
            val current = cues?.takeIf { it.key == key }
            CurationPlayerUiState(
                videoPath = media.videoPath,
                cues = current?.cues.orEmpty(),
                cuesUnavailable = current?.unavailable == true,
                audioOnly = media.audioOnly,
                audioTrackOverride = media.audioTrackOverride,
                audioIndex = request.audioIndex,
            )
        }

    private fun CurationRequest.toUiState(
        draft: SharedCurationDraft?,
        previousPageSelectedCount: Int,
        definition: CurationDefinition?,
        player: CurationPlayerUiState?,
        audioPaddingSeconds: Double,
    ): CurationUiState {
        val current = draft?.forRequest(this) ?: defaultCurationDraft()
        return CurationUiState(
            runId = runId,
            requestId = requestId,
            page = page,
            candidates = candidates,
            selectedCandidateIds = current.selectedCandidateIds,
            knownCandidateIds = current.knownCandidateIds,
            sentenceIds = current.sentenceIds,
            focusedCandidateId = current.focusedCandidateId,
            previousPageSelectedCount = previousPageSelectedCount,
            definition = definition,
            player = player,
            lineExpansions = current.lineExpansions,
            expansionPreview = expansionPreviewFor(current, player, audioPaddingSeconds),
            clipWindow = clipWindowFor(current, player, audioPaddingSeconds),
        )
    }

    /**
     * Clip window for the focused candidate, seeded from whatever the card would actually cut:
     * the merged window when the line is expanded, the chosen sentence's own timings otherwise.
     */
    private fun CurationRequest.clipWindowFor(
        draft: SharedCurationDraft,
        player: CurationPlayerUiState?,
        audioPaddingSeconds: Double,
    ): ClipWindowUiState? {
        if (player == null) return null
        val focused = draft.focusedCandidateId ?: return null
        val candidate = candidates.firstOrNull { it.candidateId == focused } ?: return null
        val sentenceId = draft.sentenceIds[focused] ?: candidate.defaultSentenceId
        val sentence = candidate.sentences.firstOrNull { it.sentenceId == sentenceId } ?: return null
        val merged = expansionPreviewFor(draft, player, audioPaddingSeconds)
            ?.takeIf { draft.lineExpansions[focused] != null }
        return clipWindowUiState(
            startTime = merged?.startTime ?: sentence.startTime,
            endTime = merged?.endTime ?: sentence.endTime,
            audioPaddingSeconds = audioPaddingSeconds,
            override = draft.clipOverrides[focused],
        )
    }

    /** Preview for the focused candidate's chosen sentence, from the run's own cue list. */
    private fun CurationRequest.expansionPreviewFor(
        draft: SharedCurationDraft,
        player: CurationPlayerUiState?,
        audioPaddingSeconds: Double,
    ): ExpansionPreview? {
        val focused = draft.focusedCandidateId ?: return null
        val cues = player?.takeUnless { it.cuesUnavailable }?.cues ?: return null
        if (cues.isEmpty()) return null
        val candidate = candidates.firstOrNull { it.candidateId == focused } ?: return null
        val sentenceId = draft.sentenceIds[focused] ?: candidate.defaultSentenceId
        val sentence = candidate.sentences.firstOrNull { it.sentenceId == sentenceId } ?: return null
        val expansion = draft.lineExpansions[focused]
        return expansionPreview(
            cues = cues,
            sentence = sentence,
            linesBefore = expansion?.linesBefore ?: 0,
            linesAfter = expansion?.linesAfter ?: 0,
            audioPaddingSeconds = audioPaddingSeconds,
        )
    }

    internal class Factory(
        private val repository: MiningRepository,
        private val safBroker: SafBroker,
        private val lane: MiningLane,
        private val definitionLookup: DefinitionLookupService,
        private val cueLookup: SubtitleCueLookupService = NO_CUE_LOOKUP,
        private val effectiveSubtitleOffset: Flow<Double?> = flowOf(null),
        private val audioPaddingSeconds: Flow<Double?> = flowOf(null),
        private val fieldMap: Flow<Map<String, String>> = flowOf(emptyMap()),
        private val audioPacks: Flow<List<InstalledAudioPack>> = flowOf(emptyList()),
        private val timingPreviewOpener: TimingPreviewOpener? = null,
        private val timingPreviewCleanupDispatcher: CoroutineDispatcher = Dispatchers.IO,
        private val audioTrackProbeOpener: AudioTrackProbeOpener? = null,
        private val runtimeWorkState: StateFlow<RuntimeWorkCoordinator.Kind?> = MutableStateFlow(null),
        private val selectionInventory: SafSelectionInventory? = null,
        private val savedStateHandleFactory: (CreationExtras) -> SavedStateHandle =
            { extras -> extras.createSavedStateHandle() },
        private val undoManager: MiningRunUndoManager? = null,
        private val secondarySubtitleEnabled: Flow<Boolean> = flowOf(false),
        private val deckName: Flow<String?> = flowOf(null),
        private val curationPreviewSettings: CurationPreviewSettingsRepository? = null,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(
            modelClass: Class<T>,
            extras: CreationExtras,
        ): T {
            require(modelClass.isAssignableFrom(MediaMiningViewModel::class.java))
            return MediaMiningViewModel(
                repository = repository,
                safBroker = safBroker,
                lane = lane,
                runtimeWorkState = runtimeWorkState,
                savedStateHandle = savedStateHandleFactory(extras),
                selectionInventory = selectionInventory,
                definitionLookup = definitionLookup,
                cueLookup = cueLookup,
                effectiveSubtitleOffset = effectiveSubtitleOffset,
                audioPaddingSeconds = audioPaddingSeconds,
                fieldMap = fieldMap,
                audioPacks = audioPacks,
                timingPreviewOpener = timingPreviewOpener,
                timingPreviewCleanupDispatcher = timingPreviewCleanupDispatcher,
                undoManager = undoManager,
                audioTrackProbeOpener = audioTrackProbeOpener,
                secondarySubtitleEnabled = secondarySubtitleEnabled,
                deckName = deckName,
                curationPreviewSettings = curationPreviewSettings,
            ) as T
        }
    }

    private companion object {
        val NO_CUE_LOOKUP =
            SubtitleCueLookupService { _, _ -> Result.success(emptyList()) }
    }
}

private fun String.takeCodePoints(maximum: Int): String {
    require(maximum >= 0)
    var end = 0
    repeat(maximum) {
        if (end == length) return this
        end += Character.charCount(Character.codePointAt(this, end))
    }
    return if (end == length) this else substring(0, end)
}

/**
 * Whether the Audio tab takes [document]. An audio MIME type settles it: MediaStore's Audio root
 * reports the track title, not a file name, as the display name, so there may be no extension to
 * read. Providers that say only application/octet-stream, or nothing, are judged by extension.
 */
internal fun isAcceptedAudioDocument(document: SafDocument): Boolean =
    document.mimeType?.lowercase(Locale.ROOT)?.startsWith("audio/") == true ||
        document.displayName.substringAfterLast('.', "").lowercase(Locale.ROOT) in AUDIO_EXTENSIONS
