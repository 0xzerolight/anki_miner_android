package com.ankiminer.android.ui.video

import androidx.compose.runtime.Immutable
import com.ankiminer.android.dictionary.CurationDefinition
import com.ankiminer.android.engine.AudioTrackInfo
import com.ankiminer.android.engine.SubtitleCue
import com.ankiminer.android.media.SafDocument
import com.ankiminer.android.mining.CurationCandidate
import com.ankiminer.android.mining.CurationLineExpansion
import com.ankiminer.android.mining.CurationPage
import com.ankiminer.android.mining.ENGINE_DEFAULT_SUBTITLE_OFFSET
import com.ankiminer.android.mining.MiningRunState
import com.ankiminer.android.mining.acceptsInputEdits
import com.ankiminer.android.mining.RuntimeWorkConflict
import com.ankiminer.android.ui.mining.ClipWindowUiState
import com.ankiminer.android.ui.mining.ExpansionPreview
import com.ankiminer.android.ui.mining.MiningFieldAdvisories
import com.ankiminer.android.ui.mining.MiningReceipt

enum class DocumentSelectionError {
    VIDEO,
    AUDIO_TYPE,
    SUBTITLE,
    SECONDARY_SUBTITLE,

    /** A subtitle pick whose extension is not a supported subtitle format; not lost access. */
    SUBTITLE_TYPE,
    SECONDARY_SUBTITLE_TYPE,
}

enum class MiningCommandError {
    START,
    CURATION,
    CANCEL,
    UNDO,
    UNDO_WORDS,
}

enum class TimingPreviewError {
    BUSY,
    TOKENIZER_REQUIRED,
    OPEN,
}

enum class AudioTrackPickerError {
    BUSY,
    PROBE,
}

@Immutable
data class AudioTrackPickerState(
    val tracks: List<AudioTrackInfo>,
    val autoAudioIndex: Long?,
    /** null = Auto */
    val selectedAudioIndex: Long?,
)

data class DocumentSlotState(
    val document: SafDocument? = null,
    val isResolving: Boolean = false,
    val error: DocumentSelectionError? = null,
)

@Immutable
data class CurationPlayerUiState(
    val videoPath: String,
    val cues: List<SubtitleCue>,
    val cuesUnavailable: Boolean,
    val audioOnly: Boolean = false,
    val audioTrackOverride: Long? = null,
    /** The track the run extracts from ([com.ankiminer.android.mining.CurationRequest.audioIndex]). */
    val audioIndex: Long? = null,
) {
    /**
     * The track every preview binder plays: the user's pick, else the run's own. Null leaves the
     * player's tag rule ([com.ankiminer.android.player.preferredAudioGroup]).
     */
    val previewAudioTrack: Long?
        get() = audioTrackOverride ?: audioIndex
}

@Immutable
data class CurationUiState(
    val runId: String,
    val requestId: String,
    val candidates: List<CurationCandidate>,
    val selectedCandidateIds: Set<String>,
    val sentenceIds: Map<String, String>,
    val focusedCandidateId: String?,
    val knownCandidateIds: Set<String> = emptySet(),
    val previousPageSelectedCount: Int = 0,
    val page: CurationPage? = null,
    val definition: CurationDefinition? = null,
    val player: CurationPlayerUiState? = null,
    val lineExpansions: Map<String, CurationLineExpansion> = emptyMap(),
    /** Merged-window preview for the focused candidate's chosen sentence; null hides the controls. */
    val expansionPreview: ExpansionPreview? = null,
    /** Clip trim state for the focused candidate; null hides the trim row. */
    val clipWindow: ClipWindowUiState? = null,
) {
    val selectedCount: Int
        get() = selectedCandidateIds.size

    val isFinalPage: Boolean
        get() = page?.let { it.pageIndex == it.pageCount - 1 } ?: true

    val hasSelectionToLose: Boolean
        get() = selectedCount > 0 || previousPageSelectedCount > 0
}

data class VideoMiningUiState(
    val video: DocumentSlotState = DocumentSlotState(),
    val subtitle: DocumentSlotState = DocumentSlotState(),
    val subtitleOffsetDraft: String = "",
    val subtitleOffsetDraftInvalid: Boolean = false,
    /** Settings → Sentences toggle; false on lanes without a translation track. */
    val secondarySubtitleEnabled: Boolean = false,
    /** Translation track, kept while the toggle is off but then neither shown nor sent. */
    val secondarySubtitle: DocumentSlotState = DocumentSlotState(),
    /** Whole milliseconds; empty means no shift. */
    val secondarySubtitleOffsetDraft: String = "",
    val secondarySubtitleOffsetDraftInvalid: Boolean = false,
    val effectiveSubtitleOffset: Double = ENGINE_DEFAULT_SUBTITLE_OFFSET,
    val advisories: MiningFieldAdvisories = MiningFieldAdvisories(),
    /** The deck the shown result's run wrote to. */
    val resultDeckName: String? = null,
    val runState: MiningRunState = MiningRunState.Idle,
    val curation: CurationUiState? = null,
    val startPending: Boolean = false,
    val curationPending: Boolean = false,
    val cancelPending: Boolean = false,
    val resetPending: Boolean = false,
    val commandError: MiningCommandError? = null,
    val runtimeConflict: RuntimeWorkConflict? = null,
    val timingPreviewPending: Boolean = false,
    val timingPreviewError: TimingPreviewError? = null,
    val undoConfirmationNoteCount: Int? = null,
    val undoneNoteCount: Int? = null,
    val undoAvailable: Boolean = false,
    /** The tab's own Undo is deleting notes; Mine waits for it. */
    val undoPending: Boolean = false,
    /** A finished run's Undo receipt restored after a background process kill; shown while Idle. */
    val restoredReceipt: MiningReceipt? = null,
    val audioTrackOverride: Long? = null,
    /** The track picker's auto pick for the current video; null until the picker has probed it. */
    val audioTrackAutoIndex: Long? = null,
    val audioTrackProbePending: Boolean = false,
    val audioTrackPickerError: AudioTrackPickerError? = null,
) {
    /**
     * The track the pre-run timing preview plays: the user's pick, else the engine's own pick once
     * the track picker has probed this video (by tag or title, the rule extraction uses). Null
     * keeps the player's tag-only rule, so opening the preview never costs a probe of its own.
     */
    val timingPreviewAudioTrack: Long?
        get() = audioTrackOverride ?: audioTrackAutoIndex

    /** The error shown above Mine. A failed Undo is one: in the list, open details push it off screen. */
    val mineBarError: MiningCommandError?
        get() =
            commandError?.takeIf {
                it == MiningCommandError.START ||
                    it == MiningCommandError.UNDO ||
                    it == MiningCommandError.UNDO_WORDS
            }

    val canStart: Boolean
        get() =
            runState.acceptsInputEdits &&
                video.document != null &&
                subtitle.document != null &&
                !video.isResolving &&
                !subtitle.isResolving &&
                !subtitleOffsetDraftInvalid &&
                !(secondarySubtitleEnabled && secondarySubtitle.isResolving) &&
                !secondarySubtitleOffsetDraftInvalid &&
                !startPending &&
                !resetPending &&
                !undoPending &&
                !timingPreviewPending &&
                !audioTrackProbePending &&
                runtimeConflict == null

    val canTestTiming: Boolean
        get() =
            runState.acceptsInputEdits &&
                video.document != null &&
                subtitle.document != null &&
                !video.isResolving &&
                !subtitle.isResolving &&
                !subtitleOffsetDraftInvalid &&
                !startPending &&
                !timingPreviewPending &&
                !audioTrackProbePending

    val canPickAudioTracks: Boolean
        get() =
            runState.acceptsInputEdits &&
                video.document != null &&
                !video.isResolving &&
                !startPending &&
                !resetPending &&
                !audioTrackProbePending &&
                !timingPreviewPending

    /**
     * The guard MediaMiningViewModel applies to every source pick and clear, minus its modal
     * timing-preview and audio-track dialogs, which already cover the screen. Kept in one place
     * so the rows never offer a pick the ViewModel would silently drop.
     */
    val canEditSources: Boolean
        get() =
            runState.acceptsInputEdits &&
                !startPending &&
                !timingPreviewPending &&
                !audioTrackProbePending
}
