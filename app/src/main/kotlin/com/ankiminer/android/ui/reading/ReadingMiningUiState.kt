package com.ankiminer.android.ui.reading

import androidx.compose.runtime.Immutable
import com.ankiminer.android.dictionary.CurationDefinition
import com.ankiminer.android.media.SafDocument
import com.ankiminer.android.mining.CurationCandidate
import com.ankiminer.android.mining.CurationPage
import com.ankiminer.android.mining.MiningRunState
import com.ankiminer.android.mining.acceptsInputEdits
import com.ankiminer.android.mining.RuntimeWorkConflict
import com.ankiminer.android.ui.mining.MiningFieldAdvisories
import com.ankiminer.android.ui.mining.MiningReceipt
import java.nio.charset.StandardCharsets
import java.text.Normalizer
import java.util.Locale

enum class ReadingSourceKindUi {
    TXT,
    EPUB,
    SUBTITLE,
    MOKURO,
    MOKURO_ARCHIVE,
}

enum class ReadingSourceMode {
    FILE,
    PASTED_TEXT,
}

enum class ReadingDocumentSelectionError {
    SOURCE_ACCESS,
    SOURCE_TYPE,
    ARCHIVE_ACCESS,
    ARCHIVE_TYPE,
    ARCHIVE_NAME,
}

enum class ReadingMiningCommandError {
    START,
    CURATION,
    CANCEL,
    UNDO,
    UNDO_WORDS,
}

data class ReadingDocumentSlotState(
    val document: SafDocument? = null,
    val isResolving: Boolean = false,
    val error: ReadingDocumentSelectionError? = null,
)

@Immutable
data class CurationPageImageUiState(
    val archivePath: String,
)

@Immutable
data class ReadingCurationUiState(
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
    val pageImage: CurationPageImageUiState? = null,
) {
    val selectedCount: Int
        get() = selectedCandidateIds.size

    val isFinalPage: Boolean
        get() = page?.let { it.pageIndex == it.pageCount - 1 } ?: true

    val hasSelectionToLose: Boolean
        get() = selectedCount > 0 || previousPageSelectedCount > 0
}

data class ReadingMiningUiState(
    val source: ReadingDocumentSlotState = ReadingDocumentSlotState(),
    val archive: ReadingDocumentSlotState = ReadingDocumentSlotState(),
    val sourceMode: ReadingSourceMode = ReadingSourceMode.FILE,
    val sourceKind: ReadingSourceKindUi? = null,
    val pastedText: String = "",
    val pastedTextTruncated: Boolean = false,
    val subtitleSeriesName: String = "",
    val advisories: MiningFieldAdvisories = MiningFieldAdvisories(),
    /** The deck the shown result's run wrote to. */
    val resultDeckName: String? = null,
    val runState: MiningRunState = MiningRunState.Idle,
    val curation: ReadingCurationUiState? = null,
    val startPending: Boolean = false,
    val curationPending: Boolean = false,
    val cancelPending: Boolean = false,
    val resetPending: Boolean = false,
    val commandError: ReadingMiningCommandError? = null,
    val runtimeConflict: RuntimeWorkConflict? = null,
    val undoConfirmationNoteCount: Int? = null,
    val undoneNoteCount: Int? = null,
    val undoAvailable: Boolean = false,
    /** The tab's own Undo is deleting notes; Mine waits for it. */
    val undoPending: Boolean = false,
    /** A finished run's Undo receipt restored after a background process kill; shown while Idle. */
    val restoredReceipt: MiningReceipt? = null,
) {
    val acceptsArchive: Boolean
        get() =
            sourceMode == ReadingSourceMode.FILE &&
                sourceKind == ReadingSourceKindUi.MOKURO

    val archiveNamesMatch: Boolean
        get() {
            if (sourceMode != ReadingSourceMode.FILE) return false
            val sourceName = source.document?.displayName ?: return false
            val archiveName = archive.document?.displayName ?: return false
            return readingArchiveMatches(sourceName, archiveName)
        }

    /** The error shown above Mine. A failed Undo is one: in the list, open details push it off screen. */
    val mineBarError: ReadingMiningCommandError?
        get() =
            commandError?.takeIf {
                it == ReadingMiningCommandError.START ||
                    it == ReadingMiningCommandError.UNDO ||
                    it == ReadingMiningCommandError.UNDO_WORDS
            }

    val canStart: Boolean
        get() {
            if (
                !runState.acceptsInputEdits ||
                startPending ||
                resetPending ||
                undoPending ||
                runtimeConflict != null
            ) {
                return false
            }
            return when (sourceMode) {
                ReadingSourceMode.FILE ->
                    source.document != null &&
                        sourceKind != null &&
                        !source.isResolving &&
                        !archive.isResolving &&
                        (!acceptsArchive || archive.document == null || archiveNamesMatch)
                ReadingSourceMode.PASTED_TEXT -> pastedText.isNotBlank()
            }
        }
}

internal fun readingSourceKind(displayName: String): ReadingSourceKindUi? =
    when (readingExtension(displayName)) {
        "txt" -> ReadingSourceKindUi.TXT
        "epub" -> ReadingSourceKindUi.EPUB
        "ass", "lrc", "srt", "ssa", "vtt" -> ReadingSourceKindUi.SUBTITLE
        "mokuro" -> ReadingSourceKindUi.MOKURO
        // A lone cbz/zip is a self-contained Mokuro volume; its .mokuro sidecar
        // is extracted from the archive during staging, so no archive slot.
        "cbz", "zip" -> ReadingSourceKindUi.MOKURO_ARCHIVE
        else -> null
    }

internal fun isReadingArchive(displayName: String): Boolean =
    readingExtension(displayName) in setOf("cbz", "zip")

internal fun readingArchiveMatches(
    sidecarDisplayName: String,
    archiveDisplayName: String,
): Boolean =
    readingSourceKind(sidecarDisplayName) == ReadingSourceKindUi.MOKURO &&
        isReadingArchive(archiveDisplayName) &&
        canonicalReadingStem(sidecarDisplayName) == canonicalReadingStem(archiveDisplayName)

private fun readingExtension(displayName: String): String =
    safeReadingDisplayName(displayName)
        ?.substringAfterLast('.', missingDelimiterValue = "")
        ?.lowercase(Locale.ROOT)
        .orEmpty()

private fun canonicalReadingStem(displayName: String): String =
    requireNotNull(safeReadingDisplayName(displayName))
        .substringBeforeLast('.', missingDelimiterValue = displayName)
        .lowercase(Locale.ROOT)

private fun safeReadingDisplayName(displayName: String): String? {
    val normalized = Normalizer.normalize(displayName, Normalizer.Form.NFC)
    val separator = normalized.lastIndexOf('.')
    val stem = normalized.takeIf { separator > 0 }?.substring(0, separator)
    return normalized.takeIf {
        it.isNotBlank() &&
            it != "." &&
            it != ".." &&
            !it.contains('/') &&
            !it.contains('\\') &&
            it.none { character -> Character.isISOControl(character) } &&
            it.toByteArray(StandardCharsets.UTF_8).size <= MAX_DISPLAY_NAME_UTF8_BYTES &&
            separator > 0 &&
            !stem.isNullOrBlank() &&
            separator < it.lastIndex
    }
}

private const val MAX_DISPLAY_NAME_UTF8_BYTES = 255
