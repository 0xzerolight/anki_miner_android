package com.ankiminer.android.data.resources

import java.io.IOException
import java.util.Locale

/** The mining language every request without one means, as on the Python side. */
internal const val JAPANESE = "ja"

data class ResourceAttribution(
    val name: String,
    val copyright: String,
    val license: String,
    val url: String,
)

data class ResourceArchive(
    val url: String,
    val sha256: String,
    val sizeBytes: Long,
    val format: String,
)

sealed interface CatalogResource {
    val resourceId: String
    val displayName: String
    val archive: ResourceArchive
    val attribution: List<ResourceAttribution>
}

data class UniDicInstallIdentity(
    val memberPrefix: String,
    val treeSha256: String,
    val fileCount: Long,
    val sizeBytes: Long,
    val archiveMemberLimit: Long,
)

data class UniDicCatalogResource(
    override val resourceId: String,
    override val displayName: String,
    override val archive: ResourceArchive,
    val install: UniDicInstallIdentity,
    override val attribution: List<ResourceAttribution>,
) : CatalogResource

data class YomitanDictionaryIdentity(
    val title: String,
    val revision: String,
    val format: Long,
    val memberCount: Long,
    val uncompressedBytes: Long,
    val archiveMemberLimit: Long,
    val uncompressedBytesLimit: Long,
    val fileBytesLimit: Long,
)

data class YomitanCatalogResource(
    override val resourceId: String,
    override val displayName: String,
    val slotId: String,
    override val archive: ResourceArchive,
    val dictionary: YomitanDictionaryIdentity,
    override val attribution: List<ResourceAttribution>,
) : CatalogResource

/**
 * A pinned frequency source installed through `resource.frequency.import`.
 *
 * The bridge op takes an absolute path and cannot tell a downloaded file from a SAF-staged one,
 * so no import machinery is specific to this kind.
 */
data class FrequencyCatalogResource(
    override val resourceId: String,
    override val displayName: String,
    val sourceId: String,
    override val archive: ResourceArchive,
    override val attribution: List<ResourceAttribution>,
) : CatalogResource {
    /** For a local resource the pinned archive format IS the importer's wire format. */
    val sourceFormat: FrequencySourceFormat =
        requireNotNull(FrequencySourceFormat.entries.firstOrNull { it.wireValue == archive.format }) {
            "Unsupported pinned frequency format: ${archive.format}"
        }
}

/** A pinned pitch-accent source installed through `resource.pitch.import`. */
data class PitchCatalogResource(
    override val resourceId: String,
    override val displayName: String,
    val sourceId: String,
    override val archive: ResourceArchive,
    override val attribution: List<ResourceAttribution>,
) : CatalogResource {
    /** See [FrequencyCatalogResource.sourceFormat]. */
    val sourceFormat: PitchAccentSourceFormat =
        requireNotNull(PitchAccentSourceFormat.entries.firstOrNull { it.wireValue == archive.format }) {
            "Unsupported pinned pitch format: ${archive.format}"
        }
}

data class LanguageDataInnerDigest(
    val path: String,
    val sha256: String,
)

/** How the vendored pack installer unpacks one data component (its `ArtifactSpec`). */
data class LanguageDataInstallIdentity(
    val memberPrefix: String,
    val exclude: List<String>,
    val sentinels: List<String>,
    val innerSha256: List<LanguageDataInnerDigest>,
)

/**
 * A data-only component of a vendored language pack, installed through
 * `resource.languagedata.install` into `language_packs/<language>/<importName>/`.
 *
 * Generated from the vendored `pack.py`; engine code is never downloaded.
 */
data class LanguageDataCatalogResource(
    override val resourceId: String,
    override val displayName: String,
    val importName: String,
    override val archive: ResourceArchive,
    val install: LanguageDataInstallIdentity,
    override val attribution: List<ResourceAttribution>,
) : CatalogResource

data class InstalledLanguageData(
    val resourceId: String,
    val language: String,
    val importName: String,
)

/**
 * One mining language's pinned resources (`resource_catalog/<language>.json`, schema 3).
 *
 * Resource ids are unique across every language's catalog, so a persisted id (a retry target, a
 * dictionary's `catalogResourceId`) names one resource without a language beside it.
 */
data class ResourceCatalog(
    val schemaVersion: Long,
    val language: String,
    val resources: List<CatalogResource>,
    /** Resource ids of the recommended set, in the order they are installed. */
    val recommended: List<String>,
) {
    /** Japanese only: no other language tokenizes with UniDic. */
    val unidic: UniDicCatalogResource
        get() = resources.filterIsInstance<UniDicCatalogResource>().single()

    val dictionaries: List<YomitanCatalogResource>
        get() = resources.filterIsInstance<YomitanCatalogResource>()

    val frequencies: List<FrequencyCatalogResource>
        get() = resources.filterIsInstance<FrequencyCatalogResource>()

    val pitchSources: List<PitchCatalogResource>
        get() = resources.filterIsInstance<PitchCatalogResource>()

    /** Engine data the language cannot mine without; installed with the language, never recommended. */
    val languageData: List<LanguageDataCatalogResource>
        get() = resources.filterIsInstance<LanguageDataCatalogResource>()

    fun dictionary(resourceId: String): YomitanCatalogResource? =
        dictionaries.singleOrNull { it.resourceId == resourceId }

    /** The recommended members themselves; catalog order is install order. */
    val recommendedResources: List<CatalogResource>
        get() = recommended.mapNotNull { id -> resources.firstOrNull { it.resourceId == id } }
}

data class InstalledUniDic(
    val resourceId: String,
    val dicDir: String,
    val treeSha256: String,
    val fileCount: Long,
    val sizeBytes: Long,
    val alreadyInstalled: Boolean,
    val attribution: List<ResourceAttribution>,
)

data class ImportedDictionary(
    val slotId: String,
    val catalogResourceId: String?,
    val sourceName: String,
    val sourceRevision: String,
    val entryCount: Long,
    val skippedMalformed: Long,
    val mediaWarnings: List<String>,
    val archiveSha256: String,
    val attribution: List<ResourceAttribution>,
    /** The language the archive's `index.json` declares (primary subtag), or "". */
    val sourceLanguage: String = "",
    /** The declared language is not the one the slot was imported for. */
    val sourceLanguageMismatch: Boolean = false,
)

/** A custom dictionary whose own index names another language than the one it was imported for. */
data class DictionaryLanguageMismatch(
    val slotId: String,
    val sourceName: String,
    val sourceLanguage: String,
)

data class InstalledDictionary(
    val slotId: String,
    /** A private-storage entry currently owns this stable slot. */
    val occupied: Boolean,
    /** The index is readable and uses the current engine schema. */
    val valid: Boolean,
    val sourceName: String,
    val sourceRevision: String,
    val format: String,
    val entryCount: Long,
    val schemaOk: Boolean,
    val embeddedAttribution: Map<String, String>,
    val catalogResourceId: String?,
    val attribution: List<ResourceAttribution>,
    /** See [InstalledFrequencySource.rebuildSourcePath]. */
    val rebuildSourcePath: String?,
    /** The mining language the slot was imported for; unstamped legacy slots are Japanese. */
    val language: String = JAPANESE,
    /**
     * The publisher's update replaced the archive this slot was built from. A catalog slot keeps
     * its [catalogResourceId] and [attribution], but its title and revision are the publisher's
     * latest, not the frozen catalog pin's.
     */
    val publisherUpdate: Boolean = false,
) {
    val isUsable: Boolean
        get() = occupied && valid && schemaOk

    /**
     * Mirrors the engine's offline-provider gate: schema-current AND at least one entry.
     * [isUsable] alone is the startup-corruption rule and must stay weaker — a 0-entry slot
     * is intact, just ineligible for the mining chain.
     */
    val isChainEligible: Boolean
        get() = isUsable && entryCount > 0
}

/**
 * Deletable installed resource kinds.
 *
 * UniDic is absent by construction: it is the tokenizer the whole engine depends on and has no
 * delete. [wireValue] is the `kind` discriminator of `resource.local.delete`; dictionary slots
 * carry their own bridge op and never put theirs on the wire.
 */
enum class InstalledResourceKind(
    val wireValue: String,
) {
    DICTIONARY("dictionary"),
    PITCH("pitch"),
    FREQUENCY("frequency"),
    AUDIO_PACK("audio-pack"),
}

/**
 * The resource a failed operation was deleting.
 *
 * A failed delete and a failed import share a [ResourceFailureOrigin], so without this Retry
 * cannot tell which one to redo.
 */
data class ResourceDeleteTarget(
    val kind: InstalledResourceKind,
    val id: String,
)

enum class FrequencySourceFormat(
    val wireValue: String,
    val fileSuffix: String,
) {
    YOMITAN_ZIP("zip", ".zip"),
    CSV("csv", ".csv"),
    TSV("tsv", ".tsv"),
    TEXT("txt", ".txt"),
}

enum class PitchAccentSourceFormat(
    val wireValue: String,
    val fileSuffix: String,
) {
    YOMITAN_ZIP("zip", ".zip"),
    CSV("csv", ".csv"),
    TSV("tsv", ".tsv"),
}

enum class ResourceImportFileKind {
    YOMITAN_ZIP,
    JSON,
    CSV,
    TSV,
    TEXT,
}

data class RetainedResourceImport(
    val uri: String,
    val displayName: String,
    val fileKind: ResourceImportFileKind,
)

internal suspend fun detectResourceImportFileKind(
    displayName: String,
    mimeType: String?,
    readLeadingBytes: suspend () -> ByteArray,
): ResourceImportFileKind {
    val extension =
        displayName.substringAfterLast('.', missingDelimiterValue = "").lowercase(Locale.ROOT)
    val mime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
    if (
        extension == "json" ||
            mime?.let { it in JSON_MIME_TYPES || it.endsWith("+json") } == true
    ) {
        return ResourceImportFileKind.JSON
    }
    if (
        extension == "zip" ||
            mime?.let { it in ZIP_MIME_TYPES || it.endsWith("+zip") } == true
    ) {
        return ResourceImportFileKind.YOMITAN_ZIP
    }
    when (extension) {
        "csv" -> return ResourceImportFileKind.CSV
        "tsv" -> return ResourceImportFileKind.TSV
        "txt", "text" -> return ResourceImportFileKind.TEXT
    }
    when {
        mime?.let { it in CSV_MIME_TYPES } == true -> return ResourceImportFileKind.CSV
        mime?.let { it in TSV_MIME_TYPES } == true -> return ResourceImportFileKind.TSV
        mime?.startsWith("text/") == true -> return ResourceImportFileKind.TEXT
    }
    if (extension.isEmpty() || mime == OCTET_STREAM_MIME_TYPE) {
        val leadingBytes = readLeadingBytes()
        if (
            leadingBytes.size >= ZIP_MAGIC.size &&
                ZIP_MAGIC.indices.all { leadingBytes[it] == ZIP_MAGIC[it] }
        ) {
            return ResourceImportFileKind.YOMITAN_ZIP
        }
    }
    return ResourceImportFileKind.TEXT
}

enum class KnownWordsSourceFormat(
    val wireValue: String,
    val fileSuffix: String,
) {
    JSON("json", ".json"),
    CSV("csv", ".csv"),
    TSV("tsv", ".tsv"),
    TEXT("txt", ".txt"),
}

private val ZIP_MAGIC = byteArrayOf(0x50, 0x4b, 0x03, 0x04)

// Internal rather than private so the SAF picker allowlists can be tested against them. A
// classifier that accepts a MIME type the picker does not offer is a file the user cannot select.
internal val ZIP_MIME_TYPES =
    setOf("application/zip", "application/x-zip", "application/x-zip-compressed")
internal val CSV_MIME_TYPES = setOf("text/csv", "application/csv")
internal val TSV_MIME_TYPES = setOf("text/tab-separated-values", "text/tsv")
internal val JSON_MIME_TYPES = setOf("application/json", "text/json")
private const val OCTET_STREAM_MIME_TYPE = "application/octet-stream"

/**
 * A plain-text word list the engine reads by path at the start of every run.
 *
 * Unlike dictionaries and known words, Python never ingests these into a store of its own, so the
 * imported file is kept rather than deleted once the operation ends. Each mining language has its
 * own pair, as desktop scopes `blacklist_path` and `whitelist_path` per language.
 */
enum class WordListKind(val fileName: String) {
    BLACKLIST("blacklist.txt"),
    WHITELIST("whitelist.txt"),
}

data class InstalledWordList(
    val kind: WordListKind,
    val entryCount: Int,
    val sizeBytes: Long,
)

sealed interface LocalResourceImportResult

data class ImportedFrequencySource(
    val sourceId: String,
    val sourceName: String,
    val sourceRevision: String,
    val format: String,
    val entryCount: Long,
    val skippedDisplayOnly: Long,
    val skippedMalformed: Long,
    val convertedToRanks: Boolean,
    val isCategorical: Boolean,
    val archiveSha256: String,
) : LocalResourceImportResult

data class InstalledFrequencySource(
    val sourceId: String,
    val sourceName: String,
    val format: String,
    val entryCount: Long,
    val schemaOk: Boolean,
    val schemaVersion: Long,
    val isCategorical: Boolean,
    /**
     * The source.<ext> the importer kept beside the index, when one survives.
     *
     * Non-null means a schema-stale slot can be rebuilt in place without the
     * user re-picking the original file; null means the slot is unrecoverable.
     */
    val rebuildSourcePath: String?,
    /** See [InstalledDictionary.language]. */
    val language: String = JAPANESE,
)

data class ImportedPitchSource(
    val sourceId: String,
    val sourceName: String,
    val sourceRevision: String,
    val sourceFormat: String,
    val entryCount: Long,
    val skippedDisplayOnly: Long,
    val skippedMalformed: Long,
    val archiveSha256: String,
) : LocalResourceImportResult

data class InstalledPitchSource(
    val sourceId: String,
    val sourceName: String,
    val sourceRevision: String,
    val format: String,
    val entryCount: Long,
    val schemaOk: Boolean,
    val schemaVersion: Long,
    /** See [InstalledFrequencySource.rebuildSourcePath]. */
    val rebuildSourcePath: String?,
    /** See [InstalledDictionary.language]. */
    val language: String = JAPANESE,
)

/**
 * One importable pack found inside a picked archive.
 *
 * The upstream collection ships four packs in a single download, so a preflight
 * reports a list and the user chooses. [packPath] is the pack's location inside
 * the archive, empty when the archive root is itself the pack; the import
 * extracts only that subtree.
 */
data class AudioPackCandidate(
    val packId: String,
    val packPath: String,
    val format: String,
)

data class ImportedAudioPack(
    val packId: String,
    val sourceName: String,
    val format: String,
    val entryCount: Long,
    val archiveSha256: String,
) : LocalResourceImportResult

data class InstalledAudioPack(
    val packId: String,
    val sourceName: String,
    val format: String,
    val entryCount: Long,
    val contentAvailable: Boolean,
    /** See [InstalledDictionary.language]. */
    val language: String = JAPANESE,
)

data class ImportedKnownWords(
    val format: String,
    val importedCount: Long,
    val newRowCount: Long,
    val totalEntries: Long,
    val isGeneric: Boolean,
) : LocalResourceImportResult

data class KnownWordsImportPreview(
    val format: String,
    val importedCount: Long,
    val totalEntries: Long,
    val isGeneric: Boolean,
    val sampleWords: List<String>,
)

data class KnownWordsPage(
    val query: String,
    val offset: Int,
    val totalCount: Long,
    val words: List<String>,
    val hasMore: Boolean,
)

/**
 * Words one `resource.knownwords.*` mutation may carry.
 *
 * Mirrors `_MAX_KNOWN_WORD_MUTATION` in `android_bridge/local_resources.py`: the bridge rejects a
 * larger batch outright, so a selection UI must not offer one.
 */
const val MAX_KNOWN_WORDS_MUTATION = 256

enum class KnownWordsResetScope(val wireValue: String) {
    USER("user"),
    CACHE("cache"),
}

data class KnownWordsResetResult(
    val scope: KnownWordsResetScope,
    val removedCount: Long,
)

data class KnownWordsExport(
    val exportPath: String,
    val exportedCount: Long,
    val sizeBytes: Long,
)

data class KnownWordsInventory(
    val totalCount: Long,
    val userCount: Long,
    val ankiCount: Long,
    val minedCount: Long,
    val schemaOk: Boolean,
)

data class BundledWordset(
    val wordsetId: String,
    val displayName: String,
    val entryCount: Long,
)

data class LocalResourceInventory(
    val frequencies: List<InstalledFrequencySource>,
    val pitchSources: List<InstalledPitchSource>,
    val audioPacks: List<InstalledAudioPack>,
    val knownWords: KnownWordsInventory,
    val wordsets: List<BundledWordset>,
    /** Resource ids of the pinned language-data components complete on disk. */
    val languageData: Set<String> = emptySet(),
)

data class DictionaryLookup(
    val slotId: String,
    val term: String,
    val html: String,
)

enum class ResourceOperationPhase {
    PREPARING,
    DOWNLOADING,
    VERIFYING,
    INSTALLING,
    IMPORTING,

    /**
     * Commit, publish, and sidecar work after the last countable step. Reaching the final term bank
     * is not the end of an import, so the bar must stop being determinate here rather than sit full.
     */
    FINALIZING,
    REFRESHING,
    CANCELLING,
}

enum class ResourceStartupReadiness {
    PENDING,
    RECOVERING,
    READY,
    FAILED,
}

/** What [ResourceOperationProgress.completed] counts, so term banks never render as megabytes. */
enum class ResourceProgressUnit {
    BYTES,
    ITEMS,
}

/**
 * A single decoded `resource.progress` bridge envelope.
 *
 * [phase] is restricted to the three phases the reporter on the Python side ever emits
 * (`ResourceProgressReporter._PHASES`); every other phase in [ResourceOperationPhase] is
 * Kotlin-only UI state that never arrives over the wire.
 */
data class ResourceProgressEvent(
    val operationId: String,
    val phase: ResourceOperationPhase,
    val unit: ResourceProgressUnit,
    val current: Long,
    val total: Long,
)

/**
 * Counts are phase-local. A phase that cannot count reports `0/0` and renders as indeterminate
 * motion; carrying the previous phase's total forward is what left a full bar sitting motionless
 * over an import that had barely started.
 */
data class ResourceOperationProgress(
    val operationId: String,
    val label: String,
    val phase: ResourceOperationPhase,
    val completed: Long = 0,
    val total: Long = 0,
    val unit: ResourceProgressUnit = ResourceProgressUnit.BYTES,
) {
    val fraction: Float?
        get() = if (total <= 0L) null else (completed.toDouble() / total).toFloat()
}

/**
 * Advances an operation to [phase], keeping counts only while the phase is unchanged.
 *
 * Entering a new phase with no numbers of its own yields `0/0`, which renders as indeterminate
 * motion. Inheriting the previous phase's completed total is what produced a full, motionless bar
 * over an import that had not started.
 */
internal fun ResourceOperationProgress?.advancedTo(
    operationId: String,
    label: String,
    phase: ResourceOperationPhase,
    completed: Long? = null,
    total: Long? = null,
    unit: ResourceProgressUnit = ResourceProgressUnit.BYTES,
): ResourceOperationProgress {
    val carried = this?.takeIf { it.phase == phase && it.operationId == operationId }
    return ResourceOperationProgress(
        operationId = operationId,
        label = label,
        phase = phase,
        completed = (completed ?: carried?.completed ?: 0L).coerceAtLeast(0),
        total = (total ?: carried?.total ?: 0L).coerceAtLeast(0),
        unit = unit,
    )
}

enum class ResourceFailureOrigin {
    SETUP,
    UNIDIC,
    CATALOG_DICTIONARY,
    CUSTOM_DICTIONARY,
    PITCH,
    DICTIONARY_LOOKUP,
    AUDIO,
    FREQUENCY,
    KNOWN_WORDS,
    WORD_LIST,

    /** The pinned recommended set, downloaded and installed as one batch. */
    RECOMMENDED_SET,
}

enum class ResourceFailureAction {
    RETRY,
    CHOOSE_ANOTHER,
    RESOLVE,
}

enum class KnownWordsFailureOperation {
    IMPORT,
    PREVIEW,
    EXPORT,
}

data class ResourceFailureRetry(
    val action: ResourceFailureAction,
    val targetId: String? = null,
    val replace: Boolean = false,
    /** The list a failed removal was removing; [targetId] then names its mining language. */
    val wordListKind: WordListKind? = null,
)

data class ResourceFailure(
    val code: String,
    val message: String,
    val retryable: Boolean,
    /** Opaque key joining this failure to the Python traceback in the exported log. */
    val faultId: String? = null,
    val origin: ResourceFailureOrigin = ResourceFailureOrigin.SETUP,
    val retry: ResourceFailureRetry =
        ResourceFailureRetry(
            action =
                if (retryable) {
                    ResourceFailureAction.RETRY
                } else {
                    ResourceFailureAction.RESOLVE
                },
        ),
    val knownWordsOperation: KnownWordsFailureOperation? = null,
    val deleteTarget: ResourceDeleteTarget? = null,
)

/** Why the mining language must not switch now. */
enum class LanguageSwitchRefusal {
    /**
     * A known-words import was previewed against the active language's list and still waits for
     * its confirm (an open preview) or its Retry (a failed import, or one restored after process
     * death). It belongs to the language it was previewed for.
     */
    KNOWN_WORDS_IMPORT_PENDING,
}

data class ResourceManagerState(
    val startupReadiness: ResourceStartupReadiness = ResourceStartupReadiness.PENDING,
    /** The mining language [catalog], [knownWords] and [wordLists] were last read for. */
    val language: String = JAPANESE,
    /** The active mining language's catalog. */
    val catalog: ResourceCatalog? = null,
    /** Every language's catalog, Japanese first; empty before the first refresh. */
    val catalogs: List<ResourceCatalog> = emptyList(),
    val installedUniDic: InstalledUniDic? = null,
    val dictionaries: List<InstalledDictionary> = emptyList(),
    val frequencySources: List<InstalledFrequencySource> = emptyList(),
    val pitchSources: List<InstalledPitchSource> = emptyList(),
    val audioPacks: List<InstalledAudioPack> = emptyList(),
    val knownWords: KnownWordsInventory = KnownWordsInventory(0, 0, 0, 0, schemaOk = true),
    val wordsets: List<BundledWordset> = emptyList(),
    /** Resource ids of the pinned language-data components complete on disk. */
    val installedLanguageData: Set<String> = emptySet(),
    /** [language]'s own word lists. */
    val wordLists: List<InstalledWordList> = emptyList(),
    val lastLocalImport: LocalResourceImportResult? = null,
    val knownWordsImportPreview: KnownWordsImportPreview? = null,
    val knownWordsPage: KnownWordsPage? = null,
    /** Desktop's import receipt note, kept until the next dictionary import or language switch. */
    val dictionaryLanguageMismatch: DictionaryLanguageMismatch? = null,
    val activeOperation: ResourceOperationProgress? = null,
    val failure: ResourceFailure? = null,
    val lastLookup: DictionaryLookup? = null,
) {
    val hasUniDic: Boolean
        get() = installedUniDic != null

    fun wordList(kind: WordListKind): InstalledWordList? = wordLists.firstOrNull { it.kind == kind }

    /**
     * Why a mining-language switch is refused now, or null. Every path that changes the mining
     * language asks this one check. A pending import restored after process death has no preview:
     * recovery records its Retry as a known-words IMPORT failure, and that Retry is the only way
     * to reach it, so the failure is what counts here.
     */
    fun languageSwitchRefusal(): LanguageSwitchRefusal? {
        val importAwaitsRetry =
            failure?.origin == ResourceFailureOrigin.KNOWN_WORDS &&
                failure.knownWordsOperation == KnownWordsFailureOperation.IMPORT &&
                failure.retry.action == ResourceFailureAction.RETRY
        return if (knownWordsImportPreview != null || importAwaitsRetry) {
            LanguageSwitchRefusal.KNOWN_WORDS_IMPORT_PENDING
        } else {
            null
        }
    }

    /**
     * Slot ids a [language] chain may name: usable, and stamped for [language]. A slot imported for
     * another language never enters the chain, as desktop's `usable_enabled` skips it; an unstamped
     * legacy slot is Japanese.
     */
    fun usableDictionaryIds(language: String): List<String> =
        dictionaries.filter { it.isChainEligible && it.language == language }.map { it.slotId }

    /** See [usableDictionaryIds]. */
    fun usableFrequencyIds(language: String): List<String> =
        frequencySources
            .filter { it.schemaOk && it.entryCount > 0 && it.language == language }
            .map { it.sourceId }

    /** See [usableDictionaryIds]. */
    fun usablePitchIds(language: String): List<String> =
        pitchSources
            .filter { it.schemaOk && it.entryCount > 0 && it.language == language }
            .map { it.sourceId }

    /** See [usableDictionaryIds]. */
    fun usableAudioPackIds(language: String): List<String> =
        audioPacks
            .filter { it.contentAvailable && it.entryCount > 0 && it.language == language }
            .map { it.packId }

    /** Only [language]'s slots, broken ones included: what that language's resource panels list. */
    fun slotsFor(language: String): ResourceManagerState =
        copy(
            dictionaries = dictionaries.filter { it.language == language },
            frequencySources = frequencySources.filter { it.language == language },
            pitchSources = pitchSources.filter { it.language == language },
            audioPacks = audioPacks.filter { it.language == language },
        )

    /** What one press of the recommended-set download would install right now. */
    val recommendedPlan: RecommendedResourcePlan
        get() = recommendedResourcePlan(catalog)

    /**
     * The set one press would install for [language] — its engine data first, then its
     * recommended dictionary and lists. Empty before the first refresh or for a language with no
     * catalog.
     */
    fun recommendedPlan(language: String): RecommendedResourcePlan =
        recommendedResourcePlan(catalogs.firstOrNull { it.language == language })

    private fun recommendedResourcePlan(catalog: ResourceCatalog?): RecommendedResourcePlan =
        recommendedResourcePlan(catalog, dictionaries, frequencySources, pitchSources, installedLanguageData)

    val catalogDictionaries: List<CatalogDictionaryStatus>
        get() =
            catalog?.dictionaries.orEmpty().map { resource ->
                CatalogDictionaryStatus(
                    resource = resource,
                    installed =
                        dictionaries.any {
                            it.isUsable &&
                                it.slotId == resource.slotId &&
                                it.catalogResourceId == resource.resourceId
                        },
                    slotOccupied =
                        dictionaries.any { it.occupied && it.slotId == resource.slotId },
                )
            }
}

data class CatalogDictionaryStatus(
    val resource: YomitanCatalogResource,
    val installed: Boolean,
    val slotOccupied: Boolean,
) {
    val needsRepair: Boolean
        get() = slotOccupied && !installed
}

/** The slot families a publisher update can rebuild; [wireValue] is the bridge `kind`. */
enum class ResourceUpdateKind(
    val wireValue: String,
    /** The largest archive that family's import accepts (`dictionary_updates._FAMILIES`). */
    val maxArchiveBytes: Long,
) {
    DICTIONARY("dictionary", 1024L * 1024 * 1024),
    FREQUENCY("frequency", 512L * 1024 * 1024),
    PITCH("pitch", 512L * 1024 * 1024),
}

/** What `resource.updates.check` asks: the active language's chains, disabled entries included. */
data class ResourceUpdateCheckRequest(
    val operationId: String,
    val language: String,
    val dictionaryIds: List<String>,
    val frequencyIds: List<String>,
    val pitchIds: List<String>,
)

/** A newer revision one installed slot's publisher posts. Nothing pins [downloadUrl]'s archive. */
data class ResourceUpdate(
    val kind: ResourceUpdateKind,
    val slotId: String,
    val currentRevision: String,
    val latestRevision: String,
    /** The publisher's title, else the installed one, else the slot id. */
    val title: String,
    val downloadUrl: String,
    val maxArchiveBytes: Long,
)

/** Desktop `UpdateCheck`: [reached] is true when nothing was checkable or a publisher answered. */
data class ResourceUpdateCheck(
    val checked: Int,
    val reached: Boolean,
    val failedCount: Int,
    val updates: List<ResourceUpdate>,
)

class ResourceBridgeException(
    val code: String,
    override val message: String,
    /** Opaque key joining this failure to the Python traceback in the exported log. */
    val faultId: String? = null,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

class ResourceDownloadException(
    val stableCode: String,
    message: String,
    cause: Throwable? = null,
    val formatArguments: List<Any> = emptyList(),
    val retryAfterMillis: Long? = null,
) : IOException(message, cause)

class ResourceStorageException(
    val requiredBytes: Long?,
    val availableBytes: Long?,
    cause: Throwable? = null,
) : IOException("Not enough private storage for the resource operation", cause)
