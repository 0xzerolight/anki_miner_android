package com.ankiminer.android.vm

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.ankiminer.android.R
import com.ankiminer.android.data.RuntimeWorkCoordinator
import com.ankiminer.android.data.resources.DictionaryUpdateActions
import com.ankiminer.android.data.resources.DictionaryUpdateUiState
import com.ankiminer.android.data.resources.ResourceManager
import com.ankiminer.android.data.resources.ResourceManagerState
import com.ankiminer.android.data.resources.ResourceDocumentWriter
import com.ankiminer.android.data.resources.ResourceStartupReadiness
import com.ankiminer.android.data.settings.AppliedSettingsBackup
import com.ankiminer.android.data.settings.AnimatedScreenshotFormat
import com.ankiminer.android.data.settings.AnimatedScreenshotLimits
import com.ankiminer.android.data.settings.AppSettings
import com.ankiminer.android.data.settings.AppSettingsDraftParser
import com.ankiminer.android.data.settings.AppSettingsRepository
import com.ankiminer.android.data.settings.AudioFormat
import com.ankiminer.android.data.settings.EngineDefaults
import com.ankiminer.android.data.settings.EngineSettingsSnapshotMapper
import com.ankiminer.android.data.settings.InvalidAppSettingCode
import com.ankiminer.android.data.settings.InvalidAppSettingException
import com.ankiminer.android.data.settings.LanguageDefaults
import com.ankiminer.android.data.settings.LanguageProfileSource
import com.ankiminer.android.data.settings.MediaWorkers
import com.ankiminer.android.data.settings.PitchCategoryFormat
import com.ankiminer.android.data.settings.ResourceChainSelection
import com.ankiminer.android.data.settings.SettingsBackupCodec
import com.ankiminer.android.data.settings.SettingsBackupException
import com.ankiminer.android.data.settings.SettingsBackupFailure
import com.ankiminer.android.data.settings.SettingsBackupWriter
import com.ankiminer.android.data.settings.SettingsDocumentReader
import com.ankiminer.android.data.settings.SettingsDocumentWriter
import com.ankiminer.android.data.settings.SubtitleRegexCheck
import com.ankiminer.android.data.settings.ThemeMode
import com.ankiminer.android.data.settings.switchLanguage
import com.ankiminer.android.diagnostics.log.AppLog
import com.ankiminer.android.diagnostics.log.LogComponent
import com.ankiminer.android.engine.LanguageProfileInfo
import com.ankiminer.android.engine.LanguageUnavailableReason
import com.ankiminer.android.localization.LocalizedStringResource
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class SettingsFieldKey {
    AUDIO_PADDING,
    SCREENSHOT_OFFSET,
    ANIMATED_SCREENSHOT_DURATION,
    ANIMATED_SCREENSHOT_QUALITY,
    SUBTITLE_OFFSET,
    BITRATE,
    MAX_DURATION,
    MAX_CHARACTERS,
    READING_OCCURRENCE,
    MIN_FREQUENCY,
    MAX_FREQUENCY,
    WORKERS,
    SUBTITLE_REGEX,
    SUBTITLE_REGEX_REPLACEMENT,
}

/** Which end of the frequency band the user just left; that end wins when the band is ordered. */
internal enum class FrequencyBandEnd {
    MIN,
    MAX,
}

/** Band text as a rank: blank inherits [default], text that is not a whole number gives null. */
private fun frequencyBandRank(
    value: String,
    default: Int,
): Int? = if (value.isEmpty()) default else value.toIntOrNull()

/** Both ends set and the minimum above the maximum. 0 is an open end, so it never inverts. */
private fun frequencyBandInverted(
    minFrequency: String,
    maxFrequency: String,
): Boolean {
    val low = frequencyBandRank(minFrequency, EngineDefaults.MIN_FREQUENCY_RANK) ?: return false
    val high = frequencyBandRank(maxFrequency, EngineDefaults.MAX_FREQUENCY_RANK) ?: return false
    return low > 0 && high > 0 && low > high
}

internal sealed interface SettingsSaveState {
    val revision: Long

    data class Pending(
        override val revision: Long,
    ) : SettingsSaveState

    data class Saving(
        override val revision: Long,
    ) : SettingsSaveState

    data class Saved(
        override val revision: Long,
    ) : SettingsSaveState

    data class Failed(
        override val revision: Long,
    ) : SettingsSaveState
}

internal sealed interface SettingsBackupState {
    data object Idle : SettingsBackupState

    data object Working : SettingsBackupState

    data object Exported : SettingsBackupState

    data class Imported(
        val applied: Int,
        val ignored: Int,
        val rejected: Int,
        /** The file's mining language when this build cannot mine it; the current one was kept. */
        val unknownLanguage: String? = null,
    ) : SettingsBackupState

    data class Failed(
        val message: LocalizedStringResource,
        /** Which action failed, so Retry repeats it rather than the other one. */
        val operation: SettingsBackupOperation,
    ) : SettingsBackupState
}

internal enum class SettingsBackupOperation {
    EXPORT,
    IMPORT,
}

/**
 * [range] carries its own message because the generic non-negative/positive wording would not tell
 * a user which numbers to type.
 */
private fun validateOptionalDouble(
    value: String,
    nonNegative: Boolean = false,
    range: ClosedFloatingPointRange<Double>? = null,
    rangeMessage: Int? = null,
): LocalizedStringResource? {
    if (value.isEmpty()) return null
    val parsed =
        AppSettingsDraftParser.doubleOrNull(value)
            ?: return LocalizedStringResource(R.string.b3_validation_numeric_incomplete)
    if (!parsed.isFinite()) {
        return LocalizedStringResource(rangeMessage ?: R.string.b3_validation_finite)
    }
    return when {
        range != null && parsed !in range -> LocalizedStringResource(rangeMessage!!)
        nonNegative && parsed < 0 -> LocalizedStringResource(R.string.b3_validation_non_negative)
        else -> null
    }
}

private fun validateOptionalInt(
    value: String,
    nonNegative: Boolean = false,
    positive: Boolean = false,
    range: IntRange? = null,
    rangeMessage: Int? = null,
): LocalizedStringResource? {
    if (value.isEmpty()) return null
    val parsed =
        value.toIntOrNull()
            ?: return LocalizedStringResource(R.string.b3_validation_numeric_incomplete)
    return when {
        range != null && parsed !in range -> LocalizedStringResource(rangeMessage!!)
        positive && parsed <= 0 ->
            LocalizedStringResource(R.string.b3_validation_positive)
        nonNegative && parsed < 0 ->
            LocalizedStringResource(R.string.b3_validation_non_negative)
        else -> null
    }
}

/**
 * The text an inherit-capable field shows: the stored override, or the engine default the field
 * would inherit while it stays unset.
 *
 * Storage semantics do not change — null still means inherit. The default is drawn as real field
 * text because an empty box read as "no value" rather than "the engine's value", and
 * [SettingsDraft.toSettings] normalizes a value equal to the default straight back to null, so a
 * re-pinned engine default keeps flowing through instead of freezing at whatever the field showed.
 *
 * [default] must be an [EngineDefaults] constant, never a re-typed literal: the mirror is the side
 * CI checks against the engine.
 */
private fun inheritedText(
    value: Any?,
    default: Any,
): String = (value ?: default).toString()

internal data class SettingsDraft(
    val deckName: String,
    val excludedDecks: List<String>,
    val tags: String,
    val audioPadding: String,
    val screenshotOffset: String,
    val animatedScreenshots: Boolean,
    val animatedScreenshotDuration: String,
    val animatedScreenshotQuality: String,
    val animatedScreenshotMatchAudio: Boolean,
    val animatedScreenshotFps: Int?,
    val animatedScreenshotHeight: Int?,
    val animatedScreenshotFormat: AnimatedScreenshotFormat?,
    val subtitleOffset: String,
    val bitrate: String,
    val maxDuration: String,
    val maxCharacters: String,
    val readingOccurrence: String,
    val minFrequency: String,
    val maxFrequency: String,
    val workers: String,
    val audioFormat: AudioFormat?,
    val subtitleRegex: String,
    val subtitleRegexReplacement: String,
    val useSubtitleRegex: Boolean?,
    val useBlacklist: Boolean?,
    val useWhitelist: Boolean?,
    val knownWords: Boolean?,
    val hiragana: Boolean?,
    val katakana: Boolean?,
    val boldTarget: Boolean?,
    val deduplicate: Boolean?,
    val iPlusOne: Boolean?,
    val sentenceRuleMaxUnknown: Int?,
    val frequencyKeepUnranked: Boolean?,
    val knownWordsMatchKanaVariants: Boolean?,
    val strictCardOrder: Boolean?,
    val mergeIncompleteCues: Boolean?,
    val pickBestSentence: Boolean?,
    val skipOpeningEnding: Boolean?,
    val normalizeAudioLoudness: Boolean?,
    val cropMangaToText: Boolean?,
    val knownFromReviewedCards: Boolean?,
    val ignoreSuspendedCards: Boolean? = null,
    val mineNumberCounters: Boolean? = null,
    val mineGrammarPoints: Boolean? = null,
    val mineInterjections: Boolean? = null,
    val mineTeAuxiliaries: Boolean? = null,
    val scriptVariant: String? = null,
    val readingToneColor: Boolean? = null,
    val secondarySubtitleEnabled: Boolean,
    val pitchFormat: PitchCategoryFormat?,
    val theme: ThemeMode,
    val lightThemeKey: String,
    val darkThemeKey: String,
    val dynamicColorEnabled: Boolean,
    val dictionarySources: List<ResourceChainSelection>,
    val frequencySources: List<ResourceChainSelection>,
    val pitchSources: List<ResourceChainSelection>,
    val audioPacks: List<ResourceChainSelection>,
    val enabledWordsets: List<String>,
    val readingTts: Boolean,
    val autoUpdateDictionaries: Boolean,
    /** This device's engine default for [workers] ([MediaWorkers]): not edited, not stored. */
    val mediaWorkersDefault: Int,
) {
    val validation: Map<SettingsFieldKey, LocalizedStringResource>
        get() =
            buildMap {
                validateOptionalDouble(
                    audioPadding,
                    nonNegative = true,
                )?.let { put(SettingsFieldKey.AUDIO_PADDING, it) }
                validateOptionalDouble(
                    screenshotOffset,
                    nonNegative = true,
                )?.let { put(SettingsFieldKey.SCREENSHOT_OFFSET, it) }
                // Only while the feature is on: the fields are disabled when it is off, so a
                // value left over from a previous edit would block every settings write with no way
                // to reach the field and fix it.
                if (animatedScreenshots) {
                    // Match-audio disables the length field for the same reason, so its leftover
                    // value must stop blocking writes too.
                    if (!animatedScreenshotMatchAudio) {
                        validateOptionalDouble(
                            animatedScreenshotDuration,
                            range = AnimatedScreenshotLimits.CLIP_DURATION_SECONDS,
                            rangeMessage = R.string.b3_validation_animated_clip_duration,
                        )?.let { put(SettingsFieldKey.ANIMATED_SCREENSHOT_DURATION, it) }
                    }
                    validateOptionalInt(
                        animatedScreenshotQuality,
                        range = AnimatedScreenshotLimits.QUALITY,
                        rangeMessage = R.string.b3_validation_animated_quality,
                    )?.let { put(SettingsFieldKey.ANIMATED_SCREENSHOT_QUALITY, it) }
                }
                validateOptionalDouble(
                    subtitleOffset,
                )?.let { put(SettingsFieldKey.SUBTITLE_OFFSET, it) }
                validateOptionalInt(bitrate, positive = true)
                    ?.let { put(SettingsFieldKey.BITRATE, it) }
                validateOptionalDouble(
                    maxDuration,
                    nonNegative = true,
                )?.let { put(SettingsFieldKey.MAX_DURATION, it) }
                validateOptionalInt(
                    maxCharacters,
                    nonNegative = true,
                )?.let { put(SettingsFieldKey.MAX_CHARACTERS, it) }
                validateOptionalInt(
                    readingOccurrence,
                    positive = true,
                )?.let { put(SettingsFieldKey.READING_OCCURRENCE, it) }
                validateOptionalInt(
                    minFrequency,
                    nonNegative = true,
                )?.let { put(SettingsFieldKey.MIN_FREQUENCY, it) }
                validateOptionalInt(
                    maxFrequency,
                    nonNegative = true,
                )?.let { put(SettingsFieldKey.MAX_FREQUENCY, it) }
                validateOptionalInt(workers)
                    ?.let { put(SettingsFieldKey.WORKERS, it) }
                workers.toIntOrNull()
                    ?.takeIf { it !in 1..20 }
                    ?.let {
                        put(
                            SettingsFieldKey.WORKERS,
                            LocalizedStringResource(
                                R.string.b3_validation_parallel_workers,
                            ),
                        )
                    }
                subtitleRegexRejection
                    ?.let { code -> put(subtitleRegexField(code), subtitleRegexMessage(code)) }
            }

    private val subtitleRegexRejection: InvalidAppSettingCode?
        get() =
            SubtitleRegexCheck.rejection(
                subtitleRegex.takeIf(String::isNotEmpty),
                subtitleRegexReplacement,
            )

    /** Java rejected the pattern. Python `re` still decides, so this warns instead of blocking. */
    val subtitleRegexWarning: Boolean
        get() =
            subtitleRegex.isNotEmpty() &&
                SettingsFieldKey.SUBTITLE_REGEX !in validation &&
                !SubtitleRegexCheck.compiles(subtitleRegex)

    val numericValuesValid: Boolean
        get() = validation.isEmpty()

    /** Either end of the frequency band is set; 0 on both means no band. */
    val frequencyBandSet: Boolean
        get() =
            (frequencyBandRank(minFrequency, EngineDefaults.MIN_FREQUENCY_RANK) ?: 0) > 0 ||
                (frequencyBandRank(maxFrequency, EngineDefaults.MAX_FREQUENCY_RANK) ?: 0) > 0

    /**
     * Desktop's band rule: pushing one end past the other moves the other end with it, so the band
     * is never inverted. 0 is an open end, not rank zero, so an open end is never dragged along.
     * Text that is not a whole number is left for validation to report.
     */
    fun withOrderedFrequencyBand(edited: FrequencyBandEnd): SettingsDraft {
        if (!frequencyBandInverted(minFrequency, maxFrequency)) return this
        return when (edited) {
            FrequencyBandEnd.MIN -> copy(maxFrequency = minFrequency)
            FrequencyBandEnd.MAX -> copy(minFrequency = maxFrequency)
        }
    }

    /**
     * Fields that carry an engine default are prefilled with it, so the value the user never
     * touched must normalize back to null here — otherwise the first save would freeze today's
     * default as an explicit override and a re-pinned engine value would stop reaching the run.
     * Value equality, not text equality: a trailing zero and a comma decimal separator both spell
     * the same number, and the parser has already resolved them by the time the check runs.
     */
    fun toSettings(base: AppSettings): AppSettings =
        base.copy(
            theme = theme,
            lightThemeKey = lightThemeKey,
            darkThemeKey = darkThemeKey,
            dynamicColorEnabled = dynamicColorEnabled,
            deckName = deckName.takeIf { it.isNotEmpty() && it != EngineDefaults.DECK_NAME },
            excludedDecks = excludedDecks,
            tags = tags,
            audioPaddingSeconds =
                AppSettingsDraftParser.optionalDouble(audioPadding)
                    ?.takeUnless { it == EngineDefaults.AUDIO_PADDING_SECONDS },
            screenshotOffsetSeconds =
                AppSettingsDraftParser.optionalDouble(screenshotOffset)
                    ?.takeUnless { it == EngineDefaults.SCREENSHOT_OFFSET_SECONDS },
            animatedScreenshotsEnabled = animatedScreenshots,
            animatedScreenshotDurationSeconds =
                AppSettingsDraftParser.optionalDouble(animatedScreenshotDuration)
                    ?.takeUnless { it == EngineDefaults.ANIMATED_SCREENSHOT_DURATION_SECONDS },
            animatedScreenshotQuality =
                AppSettingsDraftParser.optionalInt(animatedScreenshotQuality)
                    ?.takeUnless { it == EngineDefaults.ANIMATED_SCREENSHOT_QUALITY },
            animatedScreenshotMatchAudio = animatedScreenshotMatchAudio,
            animatedScreenshotFps =
                animatedScreenshotFps?.takeUnless { it == EngineDefaults.ANIMATED_SCREENSHOT_FPS },
            animatedScreenshotHeight =
                animatedScreenshotHeight?.takeUnless { it == EngineDefaults.ANIMATED_SCREENSHOT_HEIGHT },
            animatedScreenshotFormat = animatedScreenshotFormat,
            subtitleOffsetSeconds =
                AppSettingsDraftParser.optionalDouble(subtitleOffset)
                    ?.takeUnless { it == EngineDefaults.SUBTITLE_OFFSET_SECONDS },
            audioFormat = audioFormat,
            audioBitrateKbps =
                AppSettingsDraftParser.optionalInt(bitrate)
                    ?.takeUnless { it == EngineDefaults.AUDIO_BITRATE_KBPS },
            // Blank text inherits the active language's default, and that is a real pattern: ja,
            // zh and yue take desktop's built-in cleanup, he strips bracketed captions. A blank
            // field keeps filtering with it until the filter toggle is turned off, which is why
            // the schema 4 migration keeps an upgrader's cleanup off through the toggle and never
            // through an empty pattern.
            subtitleRegexFilter = subtitleRegex.takeIf(String::isNotEmpty),
            subtitleRegexReplacement = subtitleRegexReplacement.takeIf(String::isNotEmpty),
            useSubtitleRegexFilter = useSubtitleRegex,
            useBlacklist = useBlacklist,
            useWhitelist = useWhitelist,
            useKnownWordsDatabase = knownWords,
            excludeHiraganaOnly = hiragana,
            excludeKatakanaOnly = katakana,
            boldTargetInSentence = boldTarget,
            deduplicateSentences = deduplicate,
            useIPlusOneFilter = iPlusOne,
            sentenceRuleMaxUnknown = sentenceRuleMaxUnknown,
            frequencyKeepUnranked = frequencyKeepUnranked,
            knownWordsMatchKanaVariants = knownWordsMatchKanaVariants,
            strictCardOrder = strictCardOrder,
            mergeIncompleteCues = mergeIncompleteCues,
            pickBestSentence = pickBestSentence,
            skipOpeningEnding = skipOpeningEnding,
            normalizeAudioLoudness = normalizeAudioLoudness,
            cropMangaToText = cropMangaToText,
            knownFromReviewedCards = knownFromReviewedCards,
            ignoreSuspendedCards = ignoreSuspendedCards,
            mineNumberCounters = mineNumberCounters,
            mineGrammarPoints = mineGrammarPoints,
            mineInterjections = mineInterjections,
            mineTeAuxiliaries = mineTeAuxiliaries,
            scriptVariant = scriptVariant,
            readingToneColor = readingToneColor,
            secondarySubtitleEnabled = secondarySubtitleEnabled,
            maxSentenceDurationSeconds =
                AppSettingsDraftParser.optionalDouble(maxDuration)
                    ?.takeUnless { it == EngineDefaults.MAX_SENTENCE_DURATION_SECONDS },
            maxSentenceCharacters =
                AppSettingsDraftParser.optionalInt(maxCharacters)
                    ?.takeUnless { it == EngineDefaults.MAX_SENTENCE_CHARACTERS },
            readingMinimumOccurrence =
                AppSettingsDraftParser.optionalInt(readingOccurrence)
                    ?.takeUnless { it == EngineDefaults.READING_MINIMUM_OCCURRENCE },
            minFrequencyRank =
                AppSettingsDraftParser.optionalInt(minFrequency)
                    ?.takeUnless { it == EngineDefaults.MIN_FREQUENCY_RANK },
            maxFrequencyRank =
                AppSettingsDraftParser.optionalInt(maxFrequency)
                    ?.takeUnless { it == EngineDefaults.MAX_FREQUENCY_RANK },
            pitchCategoryFormat = pitchFormat,
            maxParallelWorkers =
                AppSettingsDraftParser.optionalInt(workers)
                    ?.takeUnless { it == mediaWorkersDefault },
            dictionarySources = dictionarySources,
            frequencySources = frequencySources,
            pitchSources = pitchSources,
            audioPacks = audioPacks,
            enabledWordsets = enabledWordsets,
            readingTtsEnabled = readingTts,
            autoUpdateDictionaries = autoUpdateDictionaries,
        )

    /**
     * Apply every valid field while retaining persisted values for invalid numeric text.
     *
     * A field the user has broken falls back to the same text [SettingsDraft.from] would hydrate:
     * the persisted override, or the engine default when the setting is still inherited. Falling
     * back to a blank instead would round-trip through [toSettings] to the same null, but the draft
     * this returns is also what the next comparison sees, and a blank there reads as a user edit.
     */
    fun toPersistableSettings(base: AppSettings): AppSettings {
        val keepPersistedSubtitleRegexPair = subtitleRegexRejection != null
        val persistedMinFrequency =
            inheritedText(base.minFrequencyRank, EngineDefaults.MIN_FREQUENCY_RANK)
        val persistedMaxFrequency =
            inheritedText(base.maxFrequencyRank, EngineDefaults.MAX_FREQUENCY_RANK)
        val minFrequencyText =
            minFrequency.takeIf { SettingsFieldKey.MIN_FREQUENCY !in validation }
                ?: persistedMinFrequency
        val maxFrequencyText =
            maxFrequency.takeIf { SettingsFieldKey.MAX_FREQUENCY !in validation }
                ?: persistedMaxFrequency
        // An inverted band drops every ranked word, so it never reaches storage. The UI orders the
        // band when its field is left; until then the stored band stays as it was, the same way a
        // field holding unparseable text keeps its stored value.
        val keepPersistedBand = frequencyBandInverted(minFrequencyText, maxFrequencyText)
        return copy(
            audioPadding =
                audioPadding.takeIf { SettingsFieldKey.AUDIO_PADDING !in validation }
                    ?: inheritedText(
                        base.audioPaddingSeconds,
                        EngineDefaults.AUDIO_PADDING_SECONDS,
                    ),
            screenshotOffset =
                screenshotOffset.takeIf { SettingsFieldKey.SCREENSHOT_OFFSET !in validation }
                    ?: inheritedText(
                        base.screenshotOffsetSeconds,
                        EngineDefaults.SCREENSHOT_OFFSET_SECONDS,
                    ),
            animatedScreenshotDuration =
                animatedScreenshotDuration.takeIf {
                    SettingsFieldKey.ANIMATED_SCREENSHOT_DURATION !in validation &&
                        AppSettingsDraftParser.isOptionalDouble(animatedScreenshotDuration)
                } ?: inheritedText(
                    base.animatedScreenshotDurationSeconds,
                    EngineDefaults.ANIMATED_SCREENSHOT_DURATION_SECONDS,
                ),
            animatedScreenshotQuality =
                animatedScreenshotQuality.takeIf {
                    SettingsFieldKey.ANIMATED_SCREENSHOT_QUALITY !in validation &&
                        AppSettingsDraftParser.isOptionalInt(animatedScreenshotQuality)
                } ?: inheritedText(
                    base.animatedScreenshotQuality,
                    EngineDefaults.ANIMATED_SCREENSHOT_QUALITY,
                ),
            subtitleOffset =
                subtitleOffset.takeIf { SettingsFieldKey.SUBTITLE_OFFSET !in validation }
                    ?: inheritedText(
                        base.subtitleOffsetSeconds,
                        EngineDefaults.SUBTITLE_OFFSET_SECONDS,
                    ),
            bitrate =
                bitrate.takeIf { SettingsFieldKey.BITRATE !in validation }
                    ?: inheritedText(base.audioBitrateKbps, EngineDefaults.AUDIO_BITRATE_KBPS),
            maxDuration =
                maxDuration.takeIf { SettingsFieldKey.MAX_DURATION !in validation }
                    ?: inheritedText(
                        base.maxSentenceDurationSeconds,
                        EngineDefaults.MAX_SENTENCE_DURATION_SECONDS,
                    ),
            maxCharacters =
                maxCharacters.takeIf { SettingsFieldKey.MAX_CHARACTERS !in validation }
                    ?: inheritedText(
                        base.maxSentenceCharacters,
                        EngineDefaults.MAX_SENTENCE_CHARACTERS,
                    ),
            readingOccurrence =
                readingOccurrence.takeIf {
                    SettingsFieldKey.READING_OCCURRENCE !in validation
                }
                    ?: inheritedText(
                        base.readingMinimumOccurrence,
                        EngineDefaults.READING_MINIMUM_OCCURRENCE,
                    ),
            minFrequency = if (keepPersistedBand) persistedMinFrequency else minFrequencyText,
            maxFrequency = if (keepPersistedBand) persistedMaxFrequency else maxFrequencyText,
            workers =
                workers.takeIf { SettingsFieldKey.WORKERS !in validation }
                    ?: inheritedText(base.maxParallelWorkers, mediaWorkersDefault),
            subtitleRegex =
                subtitleRegex.takeUnless { keepPersistedSubtitleRegexPair }
                    ?: base.subtitleRegexFilter.orEmpty(),
            subtitleRegexReplacement =
                subtitleRegexReplacement.takeUnless { keepPersistedSubtitleRegexPair }
                    ?: base.subtitleRegexReplacement.orEmpty(),
        ).toSettings(base)
    }

    /**
     * Re-derive the three ordered resource-chain fields against [resources] while preserving every
     * scalar edit (including raw numeric text). [EngineSettingsSnapshotMapper.resolveResourceChain]
     * keeps the draft's own order and enable choices and only appends newly installed resources, so
     * merging the same inventory twice is a fixed point.
     *
     * Only slots stamped for [language] can enter a chain, so an edit made under one language never
     * saves another language's slot ids into its settings.
     */
    fun withInventory(
        resources: ResourceManagerState,
        language: String,
    ): SettingsDraft {
        return copy(
            dictionarySources =
                EngineSettingsSnapshotMapper.resolveResourceChain(
                    dictionarySources,
                    resources.usableDictionaryIds(language),
                ),
            frequencySources =
                EngineSettingsSnapshotMapper.resolveResourceChain(
                    frequencySources,
                    resources.usableFrequencyIds(language),
                ),
            pitchSources =
                EngineSettingsSnapshotMapper.resolveResourceChain(
                    pitchSources,
                    resources.usablePitchIds(language),
                ),
            audioPacks =
                EngineSettingsSnapshotMapper.resolveResourceChain(
                    audioPacks,
                    resources.usableAudioPackIds(language),
                ),
        )
    }

    companion object {
        /**
         * Build a draft from persisted [settings], merging live [resources] into the chains.
         * [mediaWorkersDefault] is the device's ([MediaWorkers.device]); the cap stands in for tests.
         */
        fun from(
            settings: AppSettings,
            resources: ResourceManagerState,
            mediaWorkersDefault: Int = MediaWorkers.CAP,
        ): SettingsDraft =
            SettingsDraft(
                deckName = inheritedText(settings.deckName, EngineDefaults.DECK_NAME),
                excludedDecks = settings.excludedDecks,
                tags = settings.tags,
                audioPadding =
                    inheritedText(
                        settings.audioPaddingSeconds,
                        EngineDefaults.AUDIO_PADDING_SECONDS,
                    ),
                screenshotOffset =
                    inheritedText(
                        settings.screenshotOffsetSeconds,
                        EngineDefaults.SCREENSHOT_OFFSET_SECONDS,
                    ),
                animatedScreenshots = settings.animatedScreenshotsEnabled,
                animatedScreenshotDuration =
                    inheritedText(
                        settings.animatedScreenshotDurationSeconds,
                        EngineDefaults.ANIMATED_SCREENSHOT_DURATION_SECONDS,
                    ),
                animatedScreenshotQuality =
                    inheritedText(
                        settings.animatedScreenshotQuality,
                        EngineDefaults.ANIMATED_SCREENSHOT_QUALITY,
                    ),
                animatedScreenshotMatchAudio = settings.animatedScreenshotMatchAudio,
                animatedScreenshotFps = settings.animatedScreenshotFps,
                animatedScreenshotHeight = settings.animatedScreenshotHeight,
                animatedScreenshotFormat = settings.animatedScreenshotFormat,
                subtitleOffset =
                    inheritedText(
                        settings.subtitleOffsetSeconds,
                        EngineDefaults.SUBTITLE_OFFSET_SECONDS,
                    ),
                bitrate =
                    inheritedText(settings.audioBitrateKbps, EngineDefaults.AUDIO_BITRATE_KBPS),
                maxDuration =
                    inheritedText(
                        settings.maxSentenceDurationSeconds,
                        EngineDefaults.MAX_SENTENCE_DURATION_SECONDS,
                    ),
                maxCharacters =
                    inheritedText(
                        settings.maxSentenceCharacters,
                        EngineDefaults.MAX_SENTENCE_CHARACTERS,
                    ),
                readingOccurrence =
                    inheritedText(
                        settings.readingMinimumOccurrence,
                        EngineDefaults.READING_MINIMUM_OCCURRENCE,
                    ),
                minFrequency =
                    inheritedText(settings.minFrequencyRank, EngineDefaults.MIN_FREQUENCY_RANK),
                maxFrequency =
                    inheritedText(settings.maxFrequencyRank, EngineDefaults.MAX_FREQUENCY_RANK),
                workers =
                    inheritedText(settings.maxParallelWorkers, mediaWorkersDefault),
                audioFormat = settings.audioFormat,
                subtitleRegex = settings.subtitleRegexFilter.orEmpty(),
                subtitleRegexReplacement = settings.subtitleRegexReplacement.orEmpty(),
                useSubtitleRegex = settings.useSubtitleRegexFilter,
                useBlacklist = settings.useBlacklist,
                useWhitelist = settings.useWhitelist,
                knownWords = settings.useKnownWordsDatabase,
                hiragana = settings.excludeHiraganaOnly,
                katakana = settings.excludeKatakanaOnly,
                boldTarget = settings.boldTargetInSentence,
                deduplicate = settings.deduplicateSentences,
                iPlusOne = settings.useIPlusOneFilter,
                sentenceRuleMaxUnknown = settings.sentenceRuleMaxUnknown,
                frequencyKeepUnranked = settings.frequencyKeepUnranked,
                knownWordsMatchKanaVariants = settings.knownWordsMatchKanaVariants,
                strictCardOrder = settings.strictCardOrder,
                mergeIncompleteCues = settings.mergeIncompleteCues,
                pickBestSentence = settings.pickBestSentence,
                skipOpeningEnding = settings.skipOpeningEnding,
                normalizeAudioLoudness = settings.normalizeAudioLoudness,
                cropMangaToText = settings.cropMangaToText,
                knownFromReviewedCards = settings.knownFromReviewedCards,
                ignoreSuspendedCards = settings.ignoreSuspendedCards,
                mineNumberCounters = settings.mineNumberCounters,
                mineGrammarPoints = settings.mineGrammarPoints,
                mineInterjections = settings.mineInterjections,
                mineTeAuxiliaries = settings.mineTeAuxiliaries,
                scriptVariant = settings.scriptVariant,
                readingToneColor = settings.readingToneColor,
                secondarySubtitleEnabled = settings.secondarySubtitleEnabled,
                pitchFormat = settings.pitchCategoryFormat,
                theme = settings.theme,
                lightThemeKey = settings.lightThemeKey,
                darkThemeKey = settings.darkThemeKey,
                dynamicColorEnabled = settings.dynamicColorEnabled,
                dictionarySources = settings.dictionarySources,
                frequencySources = settings.frequencySources,
                pitchSources = settings.pitchSources,
                audioPacks = settings.audioPacks,
                enabledWordsets = settings.enabledWordsets,
                readingTts = settings.readingTtsEnabled,
                autoUpdateDictionaries = settings.autoUpdateDictionaries,
                mediaWorkersDefault = mediaWorkersDefault,
            ).withInventory(resources, settings.language)
    }
}

private fun SettingsDraft.rebaseChangesSince(
    baseline: SettingsDraft,
    persisted: SettingsDraft,
): SettingsDraft =
    persisted.copy(
        deckName = changedValue(baseline.deckName, deckName, persisted.deckName),
        excludedDecks =
            changedValue(baseline.excludedDecks, excludedDecks, persisted.excludedDecks),
        tags = changedValue(baseline.tags, tags, persisted.tags),
        audioPadding = changedValue(baseline.audioPadding, audioPadding, persisted.audioPadding),
        screenshotOffset =
            changedValue(baseline.screenshotOffset, screenshotOffset, persisted.screenshotOffset),
        animatedScreenshots =
            changedValue(
                baseline.animatedScreenshots,
                animatedScreenshots,
                persisted.animatedScreenshots,
            ),
        animatedScreenshotDuration =
            changedValue(
                baseline.animatedScreenshotDuration,
                animatedScreenshotDuration,
                persisted.animatedScreenshotDuration,
            ),
        animatedScreenshotMatchAudio =
            changedValue(
                baseline.animatedScreenshotMatchAudio,
                animatedScreenshotMatchAudio,
                persisted.animatedScreenshotMatchAudio,
            ),
        animatedScreenshotQuality =
            changedValue(
                baseline.animatedScreenshotQuality,
                animatedScreenshotQuality,
                persisted.animatedScreenshotQuality,
            ),
        animatedScreenshotFps =
            changedValue(baseline.animatedScreenshotFps, animatedScreenshotFps, persisted.animatedScreenshotFps),
        animatedScreenshotHeight =
            changedValue(
                baseline.animatedScreenshotHeight,
                animatedScreenshotHeight,
                persisted.animatedScreenshotHeight,
            ),
        animatedScreenshotFormat =
            changedValue(
                baseline.animatedScreenshotFormat,
                animatedScreenshotFormat,
                persisted.animatedScreenshotFormat,
            ),
        subtitleOffset =
            changedValue(baseline.subtitleOffset, subtitleOffset, persisted.subtitleOffset),
        bitrate = changedValue(baseline.bitrate, bitrate, persisted.bitrate),
        maxDuration = changedValue(baseline.maxDuration, maxDuration, persisted.maxDuration),
        maxCharacters =
            changedValue(baseline.maxCharacters, maxCharacters, persisted.maxCharacters),
        readingOccurrence =
            changedValue(
                baseline.readingOccurrence,
                readingOccurrence,
                persisted.readingOccurrence,
            ),
        minFrequency = changedValue(baseline.minFrequency, minFrequency, persisted.minFrequency),
        maxFrequency = changedValue(baseline.maxFrequency, maxFrequency, persisted.maxFrequency),
        workers = changedValue(baseline.workers, workers, persisted.workers),
        audioFormat = changedValue(baseline.audioFormat, audioFormat, persisted.audioFormat),
        subtitleRegex = changedValue(baseline.subtitleRegex, subtitleRegex, persisted.subtitleRegex),
        subtitleRegexReplacement =
            changedValue(
                baseline.subtitleRegexReplacement,
                subtitleRegexReplacement,
                persisted.subtitleRegexReplacement,
            ),
        useSubtitleRegex =
            changedValue(baseline.useSubtitleRegex, useSubtitleRegex, persisted.useSubtitleRegex),
        useBlacklist = changedValue(baseline.useBlacklist, useBlacklist, persisted.useBlacklist),
        useWhitelist = changedValue(baseline.useWhitelist, useWhitelist, persisted.useWhitelist),
        knownWords = changedValue(baseline.knownWords, knownWords, persisted.knownWords),
        hiragana = changedValue(baseline.hiragana, hiragana, persisted.hiragana),
        katakana = changedValue(baseline.katakana, katakana, persisted.katakana),
        boldTarget = changedValue(baseline.boldTarget, boldTarget, persisted.boldTarget),
        deduplicate = changedValue(baseline.deduplicate, deduplicate, persisted.deduplicate),
        iPlusOne = changedValue(baseline.iPlusOne, iPlusOne, persisted.iPlusOne),
        sentenceRuleMaxUnknown =
            changedValue(
                baseline.sentenceRuleMaxUnknown,
                sentenceRuleMaxUnknown,
                persisted.sentenceRuleMaxUnknown,
            ),
        frequencyKeepUnranked =
            changedValue(
                baseline.frequencyKeepUnranked,
                frequencyKeepUnranked,
                persisted.frequencyKeepUnranked,
            ),
        knownWordsMatchKanaVariants =
            changedValue(
                baseline.knownWordsMatchKanaVariants,
                knownWordsMatchKanaVariants,
                persisted.knownWordsMatchKanaVariants,
            ),
        strictCardOrder =
            changedValue(baseline.strictCardOrder, strictCardOrder, persisted.strictCardOrder),
        mergeIncompleteCues =
            changedValue(
                baseline.mergeIncompleteCues,
                mergeIncompleteCues,
                persisted.mergeIncompleteCues,
            ),
        pickBestSentence =
            changedValue(baseline.pickBestSentence, pickBestSentence, persisted.pickBestSentence),
        skipOpeningEnding =
            changedValue(baseline.skipOpeningEnding, skipOpeningEnding, persisted.skipOpeningEnding),
        normalizeAudioLoudness =
            changedValue(
                baseline.normalizeAudioLoudness,
                normalizeAudioLoudness,
                persisted.normalizeAudioLoudness,
            ),
        cropMangaToText =
            changedValue(baseline.cropMangaToText, cropMangaToText, persisted.cropMangaToText),
        knownFromReviewedCards =
            changedValue(
                baseline.knownFromReviewedCards,
                knownFromReviewedCards,
                persisted.knownFromReviewedCards,
            ),
        ignoreSuspendedCards =
            changedValue(baseline.ignoreSuspendedCards, ignoreSuspendedCards, persisted.ignoreSuspendedCards),
        mineNumberCounters =
            changedValue(baseline.mineNumberCounters, mineNumberCounters, persisted.mineNumberCounters),
        mineGrammarPoints =
            changedValue(baseline.mineGrammarPoints, mineGrammarPoints, persisted.mineGrammarPoints),
        mineInterjections =
            changedValue(baseline.mineInterjections, mineInterjections, persisted.mineInterjections),
        mineTeAuxiliaries =
            changedValue(baseline.mineTeAuxiliaries, mineTeAuxiliaries, persisted.mineTeAuxiliaries),
        scriptVariant = changedValue(baseline.scriptVariant, scriptVariant, persisted.scriptVariant),
        readingToneColor =
            changedValue(baseline.readingToneColor, readingToneColor, persisted.readingToneColor),
        secondarySubtitleEnabled =
            changedValue(
                baseline.secondarySubtitleEnabled,
                secondarySubtitleEnabled,
                persisted.secondarySubtitleEnabled,
            ),
        pitchFormat = changedValue(baseline.pitchFormat, pitchFormat, persisted.pitchFormat),
        theme = changedValue(baseline.theme, theme, persisted.theme),
        lightThemeKey =
            changedValue(baseline.lightThemeKey, lightThemeKey, persisted.lightThemeKey),
        darkThemeKey = changedValue(baseline.darkThemeKey, darkThemeKey, persisted.darkThemeKey),
        dynamicColorEnabled =
            changedValue(
                baseline.dynamicColorEnabled,
                dynamicColorEnabled,
                persisted.dynamicColorEnabled,
            ),
        dictionarySources =
            changedValue(
                baseline.dictionarySources,
                dictionarySources,
                persisted.dictionarySources,
            ),
        frequencySources =
            changedValue(
                baseline.frequencySources,
                frequencySources,
                persisted.frequencySources,
            ),
        pitchSources =
            changedValue(
                baseline.pitchSources,
                pitchSources,
                persisted.pitchSources,
            ),
        audioPacks = changedValue(baseline.audioPacks, audioPacks, persisted.audioPacks),
        enabledWordsets =
            changedValue(
                baseline.enabledWordsets,
                enabledWordsets,
                persisted.enabledWordsets,
            ),
        readingTts = changedValue(baseline.readingTts, readingTts, persisted.readingTts),
        autoUpdateDictionaries =
            changedValue(
                baseline.autoUpdateDictionaries,
                autoUpdateDictionaries,
                persisted.autoUpdateDictionaries,
            ),
    )

private fun <T> changedValue(
    baseline: T,
    current: T,
    persisted: T,
): T = if (current != baseline) current else persisted

internal data class SettingsDraftState(
    val draft: SettingsDraft,
    val dirty: Boolean,
    val loaded: Boolean,
    val deckDirty: Boolean,
    // "Fill in automatically" writes these two from SetupViewModel, as the wizard writes the deck.
    val pitchFormatDirty: Boolean,
    val boldTargetDirty: Boolean,
    val dictionarySourcesDirty: Boolean,
    val frequencySourcesDirty: Boolean,
    val pitchSourcesDirty: Boolean,
    val audioPacksDirty: Boolean,
    val editRevision: Long,
    val writeCadence: SettingsWriteCadence,
)

internal class SettingsDraftStore(
    initial: SettingsDraft,
    initiallyLoaded: Boolean = true,
) {
    // Fixed for the process: every draft this store hydrates keeps the first one's.
    private val mediaWorkersDefault = initial.mediaWorkersDefault
    private val mutableState =
        MutableStateFlow(
            SettingsDraftState(
                initial,
                dirty = false,
                loaded = initiallyLoaded,
                deckDirty = false,
                pitchFormatDirty = false,
                boldTargetDirty = false,
                dictionarySourcesDirty = false,
                frequencySourcesDirty = false,
                pitchSourcesDirty = false,
                audioPacksDirty = false,
                editRevision = 0,
                writeCadence = SettingsWriteCadence.IMMEDIATE,
            ),
        )
    val state: StateFlow<SettingsDraftState> = mutableState.asStateFlow()

    fun update(value: SettingsDraft) {
        mutableState.update { current ->
            if (current.loaded && value != current.draft) {
                SettingsDraftState(
                    draft = value,
                    dirty = true,
                    loaded = true,
                    deckDirty = current.deckDirty || value.deckName != current.draft.deckName,
                    pitchFormatDirty =
                        current.pitchFormatDirty || value.pitchFormat != current.draft.pitchFormat,
                    boldTargetDirty =
                        current.boldTargetDirty || value.boldTarget != current.draft.boldTarget,
                    dictionarySourcesDirty =
                        current.dictionarySourcesDirty ||
                            value.dictionarySources != current.draft.dictionarySources,
                    frequencySourcesDirty =
                        current.frequencySourcesDirty ||
                            value.frequencySources != current.draft.frequencySources,
                    pitchSourcesDirty =
                        current.pitchSourcesDirty ||
                            value.pitchSources != current.draft.pitchSources,
                    audioPacksDirty =
                        current.audioPacksDirty ||
                            value.audioPacks != current.draft.audioPacks,
                    editRevision = current.editRevision + 1,
                    writeCadence = settingsWriteCadence(current.draft, value),
                )
            } else {
                current
            }
        }
    }

    fun reconcile(
        settings: AppSettings,
        resources: ResourceManagerState,
    ) {
        mutableState.update { current ->
            if (current.loaded && current.dirty) {
                // Auto-save keeps the draft dirty for the rest of the activity-scoped session, so
                // this branch must still merge newly installed resources into the pending edit
                // instead of hiding them. Only explicit local edits own the deck, the fields a
                // note-type preset also writes, or the resource-chain fields; otherwise adopt
                // persisted state so projections cannot copy display-only inventory merges or
                // out-of-band wizard and preset writes back into storage.
                val persistedDraft = SettingsDraft.from(settings, resources, mediaWorkersDefault)
                val deckDirty = current.deckDirty && current.draft.deckName != persistedDraft.deckName
                val pitchFormatDirty =
                    current.pitchFormatDirty && current.draft.pitchFormat != persistedDraft.pitchFormat
                val boldTargetDirty =
                    current.boldTargetDirty && current.draft.boldTarget != persistedDraft.boldTarget
                val mergedDraft = current.draft.withInventory(resources, settings.language)
                SettingsDraftState(
                    draft =
                        mergedDraft.copy(
                            deckName = if (deckDirty) mergedDraft.deckName else persistedDraft.deckName,
                            pitchFormat =
                                if (pitchFormatDirty) {
                                    mergedDraft.pitchFormat
                                } else {
                                    persistedDraft.pitchFormat
                                },
                            boldTarget =
                                if (boldTargetDirty) mergedDraft.boldTarget else persistedDraft.boldTarget,
                        ),
                    dirty = true,
                    loaded = true,
                    deckDirty = deckDirty,
                    pitchFormatDirty = pitchFormatDirty,
                    boldTargetDirty = boldTargetDirty,
                    dictionarySourcesDirty =
                        current.dictionarySourcesDirty &&
                            mergedDraft.dictionarySources != persistedDraft.dictionarySources,
                    frequencySourcesDirty =
                        current.frequencySourcesDirty &&
                            mergedDraft.frequencySources != persistedDraft.frequencySources,
                    pitchSourcesDirty =
                        current.pitchSourcesDirty &&
                            mergedDraft.pitchSources != persistedDraft.pitchSources,
                    audioPacksDirty =
                        current.audioPacksDirty &&
                            mergedDraft.audioPacks != persistedDraft.audioPacks,
                    editRevision = current.editRevision,
                    writeCadence = current.writeCadence,
                )
            } else {
                SettingsDraftState(
                    draft = SettingsDraft.from(settings, resources, mediaWorkersDefault),
                    dirty = false,
                    loaded = true,
                    deckDirty = false,
                    pitchFormatDirty = false,
                    boldTargetDirty = false,
                    dictionarySourcesDirty = false,
                    frequencySourcesDirty = false,
                    pitchSourcesDirty = false,
                    audioPacksDirty = false,
                    editRevision = current.editRevision,
                    writeCadence = SettingsWriteCadence.IMMEDIATE,
                )
            }
        }
    }

    fun markClean(
        settings: AppSettings,
        resources: ResourceManagerState,
    ) {
        mutableState.value =
            SettingsDraftState(
                draft = SettingsDraft.from(settings, resources, mediaWorkersDefault),
                dirty = false,
                loaded = true,
                deckDirty = false,
                pitchFormatDirty = false,
                boldTargetDirty = false,
                dictionarySourcesDirty = false,
                frequencySourcesDirty = false,
                pitchSourcesDirty = false,
                audioPacksDirty = false,
                editRevision = mutableState.value.editRevision,
                writeCadence = SettingsWriteCadence.IMMEDIATE,
            )
    }

    /** Rebuild after a scoped save, carrying only edits whose revision arrived during that save. */
    fun completeScopedSave(
        started: SettingsDraftState,
        settings: AppSettings,
        resources: ResourceManagerState,
    ) {
        while (true) {
            val current = mutableState.value
            val persistedDraft = SettingsDraft.from(settings, resources, mediaWorkersDefault)
            val completed =
                if (current.editRevision == started.editRevision) {
                    SettingsDraftState(
                        draft = persistedDraft,
                        dirty = false,
                        loaded = true,
                        deckDirty = false,
                        pitchFormatDirty = false,
                        boldTargetDirty = false,
                        dictionarySourcesDirty = false,
                        frequencySourcesDirty = false,
                        pitchSourcesDirty = false,
                        audioPacksDirty = false,
                        editRevision = current.editRevision,
                        writeCadence = SettingsWriteCadence.IMMEDIATE,
                    )
                } else {
                    val baseline = started.draft.withInventory(resources, settings.language)
                    val currentDraft = current.draft.withInventory(resources, settings.language)
                    val rebased = currentDraft.rebaseChangesSince(baseline, persistedDraft)
                    val dirty = rebased != persistedDraft
                    SettingsDraftState(
                        draft = rebased,
                        dirty = dirty,
                        loaded = true,
                        deckDirty =
                            dirty &&
                                currentDraft.deckName != baseline.deckName &&
                                rebased.deckName != persistedDraft.deckName,
                        pitchFormatDirty =
                            dirty &&
                                currentDraft.pitchFormat != baseline.pitchFormat &&
                                rebased.pitchFormat != persistedDraft.pitchFormat,
                        boldTargetDirty =
                            dirty &&
                                currentDraft.boldTarget != baseline.boldTarget &&
                                rebased.boldTarget != persistedDraft.boldTarget,
                        dictionarySourcesDirty =
                            dirty &&
                                currentDraft.dictionarySources != baseline.dictionarySources &&
                                rebased.dictionarySources != persistedDraft.dictionarySources,
                        frequencySourcesDirty =
                            dirty &&
                                currentDraft.frequencySources != baseline.frequencySources &&
                                rebased.frequencySources != persistedDraft.frequencySources,
                        pitchSourcesDirty =
                            dirty &&
                                currentDraft.pitchSources != baseline.pitchSources &&
                                rebased.pitchSources != persistedDraft.pitchSources,
                        audioPacksDirty =
                            dirty &&
                                currentDraft.audioPacks != baseline.audioPacks &&
                                rebased.audioPacks != persistedDraft.audioPacks,
                        editRevision = current.editRevision,
                        writeCadence =
                            if (dirty) {
                                settingsWriteCadence(persistedDraft, rebased)
                            } else {
                                SettingsWriteCadence.IMMEDIATE
                            },
                    )
                }
            if (mutableState.compareAndSet(current, completed)) return
        }
    }
}

private data class ProjectedSettingsWrite(
    val state: SettingsDraftState,
    val value: AppSettings,
)

private fun settingsValidationError(
    failure: InvalidAppSettingException,
): LocalizedStringResource =
    when (failure.code) {
        InvalidAppSettingCode.NUMERIC_INCOMPLETE ->
            LocalizedStringResource(R.string.settings_validation_numeric_incomplete)
        InvalidAppSettingCode.EXCLUDED_DECKS_INVALID ->
            LocalizedStringResource(R.string.settings_validation_excluded_decks)
        InvalidAppSettingCode.CANONICAL_NAME_INVALID ->
            LocalizedStringResource(
                R.string.settings_validation_canonical_name,
                failure.arguments,
            )
        InvalidAppSettingCode.INVALID_UNICODE ->
            LocalizedStringResource(
                R.string.settings_validation_invalid_unicode,
                failure.arguments,
            )
        InvalidAppSettingCode.NON_FINITE ->
            LocalizedStringResource(
                R.string.settings_validation_finite,
                failure.arguments,
            )
        InvalidAppSettingCode.NEGATIVE ->
            LocalizedStringResource(
                R.string.settings_validation_non_negative,
                failure.arguments,
            )
        InvalidAppSettingCode.NOT_POSITIVE ->
            LocalizedStringResource(
                R.string.settings_validation_positive,
                failure.arguments,
            )
        InvalidAppSettingCode.PARALLEL_WORKERS_RANGE ->
            LocalizedStringResource(R.string.settings_validation_parallel_workers)
        InvalidAppSettingCode.ANIMATED_SCREENSHOT_DURATION_RANGE ->
            LocalizedStringResource(R.string.b3_validation_animated_clip_duration)
        InvalidAppSettingCode.ANIMATED_SCREENSHOT_QUALITY_RANGE ->
            LocalizedStringResource(R.string.b3_validation_animated_quality)
        InvalidAppSettingCode.NETWORK_AUDIO_UNSUPPORTED ->
            LocalizedStringResource(R.string.settings_validation_network_audio)
        InvalidAppSettingCode.WORDSETS_INVALID ->
            LocalizedStringResource(R.string.settings_validation_wordsets)
        InvalidAppSettingCode.FIELD_MAP_UNKNOWN_KEY ->
            LocalizedStringResource(R.string.settings_validation_field_map_unknown_key)
        InvalidAppSettingCode.FIELD_MAP_CONFLICT ->
            LocalizedStringResource(
                R.string.settings_validation_field_map_conflict,
                failure.arguments,
            )
        InvalidAppSettingCode.RESOURCE_IDS_INVALID ->
            LocalizedStringResource(
                R.string.settings_validation_resource_ids,
                failure.arguments,
            )
        InvalidAppSettingCode.CARD_TYPE_MARKER_CONFLICT ->
            LocalizedStringResource(
                R.string.settings_validation_card_type_marker,
                failure.arguments,
            )
        InvalidAppSettingCode.SUBTITLE_REGEX_TOO_LONG,
        InvalidAppSettingCode.SUBTITLE_REGEX_REPLACEMENT_TOO_LONG,
        InvalidAppSettingCode.SUBTITLE_REGEX_UNBOUNDED_REPEAT,
        InvalidAppSettingCode.SUBTITLE_REGEX_BACKREFERENCE,
        -> subtitleRegexMessage(failure.code)
        InvalidAppSettingCode.UNKNOWN ->
            LocalizedStringResource(
                R.string.settings_validation_unknown,
                failure.arguments.ifEmpty { listOf(failure.message.orEmpty()) },
            )
    }

/** Which field owns [code]: the two replacement rules point at the replacement, the rest at the pattern. */
private fun subtitleRegexField(code: InvalidAppSettingCode): SettingsFieldKey =
    when (code) {
        InvalidAppSettingCode.SUBTITLE_REGEX_REPLACEMENT_TOO_LONG,
        InvalidAppSettingCode.SUBTITLE_REGEX_BACKREFERENCE,
        -> SettingsFieldKey.SUBTITLE_REGEX_REPLACEMENT
        else -> SettingsFieldKey.SUBTITLE_REGEX
    }

private fun subtitleRegexMessage(code: InvalidAppSettingCode): LocalizedStringResource =
    when (code) {
        InvalidAppSettingCode.SUBTITLE_REGEX_TOO_LONG ->
            LocalizedStringResource(
                R.string.settings_validation_subtitle_regex_length,
                listOf(SubtitleRegexCheck.MAX_PATTERN_CHARS),
            )
        InvalidAppSettingCode.SUBTITLE_REGEX_REPLACEMENT_TOO_LONG ->
            LocalizedStringResource(
                R.string.settings_validation_subtitle_replacement_length,
                listOf(SubtitleRegexCheck.MAX_REPLACEMENT_CHARS),
            )
        InvalidAppSettingCode.SUBTITLE_REGEX_UNBOUNDED_REPEAT ->
            LocalizedStringResource(R.string.settings_validation_subtitle_regex_repeat)
        InvalidAppSettingCode.SUBTITLE_REGEX_BACKREFERENCE ->
            LocalizedStringResource(R.string.settings_validation_subtitle_backreference)
        else -> LocalizedStringResource(R.string.settings_validation_unknown, listOf(code.name))
    }

internal class SettingsViewModel(
    private val repository: AppSettingsRepository,
    private val resources: ResourceManager,
    private val documentReader: SettingsDocumentReader? = null,
    documentWriter: ResourceDocumentWriter? = null,
    private val backupWriter: SettingsBackupWriter? =
        documentWriter?.let(::SettingsDocumentWriter),
    private val appVersion: String = "",
    private val languageProfileSource: LanguageProfileSource? = null,
    /** What holds the runtime; the mining language may not switch under it. */
    private val runtimeWorkState: StateFlow<RuntimeWorkCoordinator.Kind?> = MutableStateFlow(null),
    /** The dictionary-update coordinator: the Updates block's result line and Update Now. */
    private val dictionaryUpdateActions: DictionaryUpdateActions? = null,
    /** [MediaWorkers.device] from the factory; the cap stands in for tests. */
    private val mediaWorkersDefault: Int = MediaWorkers.CAP,
    /** Re-verifies the saved note type and Anki target, which a loaded backup can replace. */
    private val refreshExternalReadiness: () -> Unit = {},
) : ViewModel() {
    private val settings: StateFlow<AppSettings?> =
        repository.settings
            .map<AppSettings, AppSettings?> { it }
            .catch { failure ->
                if (failure is CancellationException) throw failure
                if (failure !is IOException) throw failure
                // No fallback emission: failed reads leave the draft unloaded and non-persistable.
            }
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val saving = MutableStateFlow(false)
    val error = MutableStateFlow<LocalizedStringResource?>(null)
    private val mutableSaveState =
        MutableStateFlow<SettingsSaveState>(SettingsSaveState.Saved(0))
    val saveState: StateFlow<SettingsSaveState> = mutableSaveState.asStateFlow()
    private val mutableBackupState =
        MutableStateFlow<SettingsBackupState>(SettingsBackupState.Idle)
    val backupState: StateFlow<SettingsBackupState> = mutableBackupState.asStateFlow()

    /** The Updates block under the dictionary panel. */
    val dictionaryUpdates: StateFlow<DictionaryUpdateUiState> =
        dictionaryUpdateActions?.state ?: MutableStateFlow(DictionaryUpdateUiState())

    /** Update Now: checks right away, joining a run already going, on any network. */
    fun updateDictionariesNow() {
        dictionaryUpdateActions?.updateNow()
    }

    /** The inventory as the active language's settings see it: only slots stamped for it. */
    val resourceState: StateFlow<ResourceManagerState> =
        combine(settings, resources.state) { persisted, inventory ->
            persisted?.let { inventory.slotsFor(it.language) } ?: inventory
        }.stateIn(viewModelScope, SharingStarted.Eagerly, resources.state.value)
    private val persistenceMutex = Mutex()
    private val successfulWrites = SuccessfulSettingsWriteTracker()
    private val draftStore =
        SettingsDraftStore(
            SettingsDraft.from(AppSettings(), resources.state.value, mediaWorkersDefault),
            initiallyLoaded = false,
        )
    val draftState: StateFlow<SettingsDraftState> = draftStore.state
    private val mutableLanguageProfiles = MutableStateFlow<List<LanguageProfileInfo>>(emptyList())

    /** The vendored mining languages in registry order; empty until the bridge answers. */
    val languageProfiles: StateFlow<List<LanguageProfileInfo>> = mutableLanguageProfiles.asStateFlow()

    /**
     * What the active language's unset scoped settings resolve to, and the Anki field keys it maps.
     * Null until settings load, or while a non-Japanese language's profile has not.
     */
    val languageDefaults: StateFlow<LanguageDefaults?> =
        combine(settings, mutableLanguageProfiles) { persisted, profiles ->
            persisted?.let { LanguageDefaults.forLanguage(it.language, profiles) }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    init {
        refreshLanguageProfiles()
        viewModelScope.launch {
            combine(settings, resources.state) { persisted, inventory -> persisted to inventory }
                .collect { (persisted, inventory) ->
                    persisted?.let { draftStore.reconcile(it, inventory) }
                }
        }
        // Invalid numeric fields are retained in the draft and omitted from the write candidate.
        // Continuous edits coalesce; discrete actions remain immediate.
        viewModelScope.launch {
            combine(draftStore.state, settings) { state, persisted ->
                if (state.loaded && persisted != null) {
                    ProjectedSettingsWrite(state, applyDraft(state, persisted))
                } else {
                    null
                }
            }
                .filterNotNull()
                .distinctUntilChangedBy { projected ->
                    projected.value to projected.state.editRevision
                }
                .filter { it.state.dirty }
                .map { it.state }
                .coalesceSettingsWrites()
                .collect { persist(it) }
        }
    }

    fun updateDraft(value: SettingsDraft) {
        val before = draftStore.state.value.editRevision
        draftStore.update(value)
        val after = draftStore.state.value.editRevision
        if (after != before) {
            mutableSaveState.value = SettingsSaveState.Pending(after)
        }
    }

    /**
     * Start a lifecycle flush synchronously, then finish its bounded repository transaction even if
     * ViewModel cancellation follows the stop callback.
     */
    fun flushPendingWrites() {
        val current = draftStore.state.value
        if (current.loaded && current.dirty) {
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                withContext(NonCancellable) { persistLatest() }
            }
        }
    }

    private suspend fun persist(state: SettingsDraftState) {
        persistenceMutex.withLock { persistLocked(state) }
    }

    private suspend fun persistLatest() {
        persistenceMutex.withLock {
            val latest = draftStore.state.value
            if (latest.loaded && latest.dirty) persistLocked(latest)
        }
    }

    private suspend fun persistLocked(state: SettingsDraftState): Boolean {
        // Scoped reset completion explicitly flushes any revision skipped by this guard.
        if (saving.value) return false
        if (!successfulWrites.shouldWrite(state)) return true
        val currentState = draftStore.state.value
        if (
            !currentState.dirty ||
                currentState.editRevision != state.editRevision ||
                currentState.draft != state.draft ||
                currentState.deckDirty != state.deckDirty ||
                currentState.pitchFormatDirty != state.pitchFormatDirty ||
                currentState.boldTargetDirty != state.boldTargetDirty ||
                currentState.dictionarySourcesDirty != state.dictionarySourcesDirty ||
                currentState.frequencySourcesDirty != state.frequencySourcesDirty ||
                currentState.pitchSourcesDirty != state.pitchSourcesDirty ||
                currentState.audioPacksDirty != state.audioPacksDirty
        ) {
            return false
        }
        error.value = null
        val persisted = settings.value ?: return false
        if (applyDraft(state, persisted) == persisted) {
            successfulWrites.markSuccessful(state)
            mutableSaveState.value =
                if (state.draft.validation.isEmpty()) {
                    SettingsSaveState.Saved(state.editRevision)
                } else {
                    SettingsSaveState.Pending(state.editRevision)
                }
            return true
        }
        saving.value = true
        mutableSaveState.value = SettingsSaveState.Saving(state.editRevision)
        return try {
            // Transactional transform reads the freshest persisted value. Deck is applied only
            // when explicitly edited, so wizard and note-type writes cannot be copied back.
            repository.update { current -> applyDraft(state, current) }
            successfulWrites.markSuccessful(state)
            mutableSaveState.value =
                if (state.draft.validation.isEmpty()) {
                    SettingsSaveState.Saved(state.editRevision)
                } else {
                    // Unrelated valid edits were saved, but malformed numeric text remains local.
                    SettingsSaveState.Pending(state.editRevision)
                }
            true
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: InvalidAppSettingException) {
            error.value = settingsValidationError(failure)
            mutableSaveState.value = SettingsSaveState.Failed(state.editRevision)
            false
        } catch (_: Exception) {
            error.value = LocalizedStringResource(R.string.b3_settings_save_failed)
            mutableSaveState.value = SettingsSaveState.Failed(state.editRevision)
            false
        } finally {
            saving.value = false
        }
    }

    private fun applyDraft(
        state: SettingsDraftState,
        current: AppSettings,
    ): AppSettings =
        state.draft.toPersistableSettings(current).let { candidate ->
            candidate.copy(
                deckName = if (state.deckDirty) candidate.deckName else current.deckName,
                pitchCategoryFormat =
                    if (state.pitchFormatDirty) {
                        candidate.pitchCategoryFormat
                    } else {
                        current.pitchCategoryFormat
                    },
                boldTargetInSentence =
                    if (state.boldTargetDirty) {
                        candidate.boldTargetInSentence
                    } else {
                        current.boldTargetInSentence
                    },
                dictionarySources =
                    if (state.dictionarySourcesDirty) {
                        candidate.dictionarySources
                    } else {
                        current.dictionarySources
                    },
                frequencySources =
                    if (state.frequencySourcesDirty) {
                        candidate.frequencySources
                    } else {
                        current.frequencySources
                    },
                pitchSources =
                    if (state.pitchSourcesDirty) {
                        candidate.pitchSources
                    } else {
                        current.pitchSources
                    },
                audioPacks =
                    if (state.audioPacksDirty) {
                        candidate.audioPacks
                    } else {
                        current.audioPacks
                    },
            )
        }

    /**
     * Accept a confirmed reset into the persistence queue.
     *
     * `true` means ownership transferred to this ViewModel: the reset will run after any active
     * autosave. `false` means settings have not loaded, so the caller must keep confirmation
     * visible. An active write never rejects or replaces an accepted reset.
     */
    private fun save(transform: (AppSettings) -> AppSettings): Boolean =
        save(transform, completion = null)

    private fun save(
        transform: (AppSettings) -> AppSettings,
        completion: CompletableDeferred<Boolean>?,
    ): Boolean {
        if (!draftState.value.loaded) return false
        viewModelScope.launch {
            var flushAfterReset = false
            var completedSuccessfully = false
            var cancellationFailure: CancellationException? = null
            persistenceMutex.withLock {
                val started = draftStore.state.value
                saving.value = true
                mutableSaveState.value = SettingsSaveState.Saving(started.editRevision)
                error.value = null
                try {
                    // Fold all persistable draft fields into the transaction, then apply the reset.
                    repository.update { current ->
                        transform(if (started.dirty) applyDraft(started, current) else current)
                    }
                    draftStore.completeScopedSave(
                        started = started,
                        settings = repository.settings.first(),
                        resources = resources.state.value,
                    )
                    val completedRevision = draftStore.state.value.editRevision
                    if (completedRevision == started.editRevision) {
                        mutableSaveState.value = SettingsSaveState.Saved(completedRevision)
                    }
                    completedSuccessfully = true
                } catch (failure: CancellationException) {
                    cancellationFailure = failure
                    throw failure
                } catch (failure: InvalidAppSettingException) {
                    error.value = settingsValidationError(failure)
                    mutableSaveState.value = SettingsSaveState.Failed(started.editRevision)
                } catch (_: Exception) {
                    error.value = LocalizedStringResource(R.string.b3_settings_save_failed)
                    mutableSaveState.value = SettingsSaveState.Failed(started.editRevision)
                } finally {
                    saving.value = false
                    flushAfterReset = draftStore.state.value.dirty
                    cancellationFailure?.let { failure ->
                        completion?.completeExceptionally(failure)
                    } ?: completion?.complete(completedSuccessfully)
                }
            }
            if (flushAfterReset) flushPendingWrites()
        }
        return true
    }

    fun dismissBackupState() {
        mutableBackupState.value = SettingsBackupState.Idle
    }

    fun exportSettings(uri: String) {
        val writer = backupWriter ?: return
        mutableBackupState.value = SettingsBackupState.Working
        viewModelScope.launch {
            try {
                val current =
                    persistenceMutex.withLock {
                        val latest = draftStore.state.value
                        if (!latest.loaded || (latest.dirty && !persistLocked(latest))) {
                            null
                        } else {
                            repository.settings.first()
                        }
                    } ?: throw IOException("Current settings could not be persisted")
                val inventory =
                    exportInventory(current) ?: run {
                        mutableBackupState.value =
                            SettingsBackupState.Failed(
                                LocalizedStringResource(R.string.settings_backup_export_not_ready),
                                SettingsBackupOperation.EXPORT,
                            )
                        return@launch
                    }
                val document =
                    SettingsBackupCodec.encode(
                        settings = current,
                        appVersion = appVersion,
                        resources = inventory,
                    )
                val bytes = document.toByteArray(Charsets.UTF_8)
                withContext(Dispatchers.IO) {
                    writer.write(uri, bytes)
                }
                mutableBackupState.value = SettingsBackupState.Exported
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                AppLog.w(
                    LogComponent.SETTINGS,
                    "backup.export",
                    failure,
                    "outcome" to "fail",
                )
                mutableBackupState.value =
                    SettingsBackupState.Failed(
                        LocalizedStringResource(R.string.settings_backup_export_failed),
                        SettingsBackupOperation.EXPORT,
                    )
            }
        }
    }

    fun importSettings(uri: String) {
        val reader = documentReader ?: return
        mutableBackupState.value = SettingsBackupState.Working
        viewModelScope.launch {
            val parsed =
                try {
                    withContext(Dispatchers.IO) {
                        SettingsBackupCodec.parse(reader.read(uri))
                    }
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    AppLog.w(
                        LogComponent.SETTINGS,
                        "backup.import",
                        failure,
                        "outcome" to "fail",
                    )
                    mutableBackupState.value =
                        SettingsBackupState.Failed(
                            settingsBackupImportFailureMessage(failure),
                            SettingsBackupOperation.IMPORT,
                        )
                    return@launch
                }

            val minableLanguages = minableLanguages()
            // The file's language when this build can mine it. Another language arrives the way the
            // Language tab switches: behind the same guards, with this language's scoped settings
            // parked first. A code it cannot mine is left to applyTo, which keeps the current
            // language and rejects the file's scoped values.
            val fileProfile =
                parsed.miningLanguage
                    ?.takeIf { code -> minableLanguages?.contains(code) == true }
                    ?.let { code -> languageProfiles.value.firstOrNull { it.code == code } }
            if (fileProfile != null && fileProfile.code != settings.value?.language) {
                switchRefusal(fileProfile)?.let { refusal ->
                    mutableBackupState.value =
                        SettingsBackupState.Failed(refusal, SettingsBackupOperation.IMPORT)
                    return@launch
                }
            }
            val saveCompletion = CompletableDeferred<Boolean>()
            var report: AppliedSettingsBackup? = null
            val accepted =
                save(
                    transform = { current ->
                        // Decided on the freshest settings: a Language-tab switch that landed after
                        // the check above is parked as well, not overwritten.
                        val base =
                            fileProfile
                                ?.takeIf { it.code != current.language }
                                ?.let { current.switchLanguage(it) }
                                ?: current
                        with(SettingsBackupCodec) {
                            parsed.applyTo(
                                base,
                                settledInventory(),
                                // Without the profiles nothing proves another code is minable, so
                                // only the current language may stay.
                                knownLanguages = minableLanguages ?: setOf(current.language),
                            )
                        }
                            .also { report = it }
                            .settings
                    },
                    completion = saveCompletion,
                )
            if (!accepted) {
                mutableBackupState.value =
                    SettingsBackupState.Failed(
                        LocalizedStringResource(R.string.settings_backup_import_failed),
                        SettingsBackupOperation.IMPORT,
                    )
                return@launch
            }

            val saveSucceeded = saveCompletion.await()
            val applied = report
            if (!saveSucceeded || applied == null) {
                mutableBackupState.value =
                    SettingsBackupState.Failed(
                        LocalizedStringResource(R.string.settings_backup_import_failed),
                        SettingsBackupOperation.IMPORT,
                    )
            } else {
                mutableBackupState.value =
                    SettingsBackupState.Imported(
                        applied = applied.appliedCount,
                        ignored = applied.ignoredKeys.size,
                        rejected = applied.rejectedKeys.size,
                        unknownLanguage = applied.unknownLanguage,
                    )
                // The refresh onResume ran as the picker closed read the settings from before
                // this load, and a load in the same language triggers no other one.
                refreshExternalReadiness()
            }
        }
    }

    fun restoreMiningDefaults(): Boolean = save(AppSettings::restoreMiningDefaults)

    /**
     * The inventory a settings load may resolve chains against: null until startup has read it.
     * Before that the lists are empty because nothing was read, not because nothing is installed,
     * and resolving against them would erase every chain; null keeps the current chains instead.
     */
    private fun settledInventory(): ResourceManagerState? =
        resources.state.value.takeIf { it.startupReadiness == ResourceStartupReadiness.READY }

    /**
     * The inventory a settings save may take match keys from, or null when the save must wait. A
     * FAILED startup counts when its lists name every slot [settings]' chains do: recovery publishes
     * the lists before failing on a broken slot (that slot then travels without a key, as it would
     * from READY), but it can also fail before reading them, and empty lists would strip every key.
     */
    private fun exportInventory(settings: AppSettings): ResourceManagerState? {
        val inventory = resources.state.value
        return when (inventory.startupReadiness) {
            ResourceStartupReadiness.READY -> inventory
            ResourceStartupReadiness.FAILED -> inventory.takeIf { it.listsEveryChainSlot(settings) }
            ResourceStartupReadiness.PENDING,
            ResourceStartupReadiness.RECOVERING,
            -> null
        }
    }

    /**
     * The codes this build can mine: the loaded profiles, or the bridge's answer awaited now when
     * none have loaded (an import right after a cold start), less any UNSUPPORTED one, which no
     * download can make minable. Null when the bridge cannot answer.
     */
    private suspend fun minableLanguages(): Set<String>? {
        val profiles =
            mutableLanguageProfiles.value.takeIf { it.isNotEmpty() }
                ?: (languageProfileSource ?: return null).profiles()
                    .onSuccess { mutableLanguageProfiles.value = it }
                    .onFailure { failure ->
                        AppLog.w(LogComponent.SETTINGS, "language.profiles", failure, "outcome" to "fail")
                    }
                    .getOrNull()
                ?: return null
        return profiles
            .filter { it.unavailableReason != LanguageUnavailableReason.UNSUPPORTED }
            .mapTo(mutableSetOf(), LanguageProfileInfo::code)
    }

    /** Ask the bridge again, e.g. after a language pack was installed. */
    fun refreshLanguageProfiles() {
        val source = languageProfileSource ?: return
        viewModelScope.launch {
            source.profiles()
                .onSuccess { mutableLanguageProfiles.value = it }
                .onFailure { failure ->
                    AppLog.w(LogComponent.SETTINGS, "language.profiles", failure, "outcome" to "fail")
                }
        }
    }

    /**
     * Make [code] the mining language: pending edits are saved to the outgoing language first, then
     * its scoped settings are parked and the incoming language's come back (or start from its
     * profile). `false` when settings have not loaded or [code] is not a loaded profile.
     */
    fun switchLanguage(code: String): Boolean {
        val profile = languageProfiles.value.firstOrNull { it.code == code } ?: return false
        // Missing data, a known-words import that would land in the other language, or work holding
        // the runtime: see [switchRefusal]. The Language tab gates its picker the same way; this
        // covers the post-download switch.
        if (switchRefusal(profile) != null) return false
        return save { current -> current.switchLanguage(profile) }
    }

    /**
     * Why the mining language may not switch to [target] now, or null when it may; worded for a
     * settings file, while [switchLanguage] only needs whether. A language whose data is missing,
     * or that this build cannot mine, would have every run refused (`language_unavailable` /
     * `unsupported_language`); a known-words import waiting for its confirm or Retry belongs to the
     * outgoing language; and work holding the runtime would finish in the other language.
     */
    private fun switchRefusal(target: LanguageProfileInfo): LocalizedStringResource? =
        when {
            target.unavailableReason != null ->
                LocalizedStringResource(R.string.settings_backup_language_unavailable, listOf(target.code))
            resources.state.value.languageSwitchRefusal() != null ->
                LocalizedStringResource(R.string.language_switch_blocked_known_words)
            runtimeWorkState.value != null ->
                LocalizedStringResource(R.string.settings_backup_language_busy, listOf(target.code))
            else -> null
        }

    private val mutableLanguageDownload = MutableStateFlow<String?>(null)

    /** The language whose data a "Download and switch" is fetching, if any. */
    val languageDownload: StateFlow<String?> = mutableLanguageDownload.asStateFlow()

    /**
     * Desktop's "Download and switch": install [code]'s recommended set (its language data first,
     * C.4's `RecommendedResources(code)`), ask the bridge again, and switch once the set ran to its
     * end and the profile reads available. A member that fails after the data still switches; its
     * failure carries the retry. A cancelled or refused install leaves the language where it was,
     * even when the data landed before the cancel.
     *
     * A language whose data is already in (Android ended the process mid-set, or the user cancelled
     * after the data) runs the same way: the rest of its set installs, or nothing when none is
     * left, and the switch follows, as the interrupted Next would have done.
     */
    fun downloadAndSwitchLanguage(code: String) {
        if (mutableLanguageDownload.value != null) return
        val profile = languageProfiles.value.firstOrNull { it.code == code } ?: return
        // A language this build cannot mine has nothing a download could supply.
        if (profile.unavailableReason == LanguageUnavailableReason.UNSUPPORTED) return
        val source = languageProfileSource ?: return
        mutableLanguageDownload.value = code
        viewModelScope.launch {
            try {
                val completed = resources.installRecommendedResources(code)
                source.profiles()
                    .onSuccess { profiles ->
                        mutableLanguageProfiles.value = profiles
                        if (completed && profiles.firstOrNull { it.code == code }?.unavailableReason == null) {
                            switchLanguage(code)
                        }
                    }.onFailure { failure ->
                        AppLog.w(LogComponent.SETTINGS, "language.profiles", failure, "outcome" to "fail")
                    }
            } finally {
                mutableLanguageDownload.value = null
            }
        }
    }

    fun retrySave() {
        if (saving.value) return
        viewModelScope.launch { persistLatest() }
    }

    fun dismissError() {
        error.value = null
    }

    class Factory(
        private val repository: AppSettingsRepository,
        private val resources: ResourceManager,
        private val documentReader: SettingsDocumentReader? = null,
        private val documentWriter: ResourceDocumentWriter? = null,
        private val appVersion: String = "",
        private val languageProfileSource: LanguageProfileSource? = null,
        private val runtimeWorkState: StateFlow<RuntimeWorkCoordinator.Kind?> = MutableStateFlow(null),
        private val dictionaryUpdateActions: DictionaryUpdateActions? = null,
        private val mediaWorkersDefault: Int,
        private val refreshExternalReadiness: () -> Unit = {},
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
            require(modelClass.isAssignableFrom(SettingsViewModel::class.java))
            return SettingsViewModel(
                repository = repository,
                resources = resources,
                documentReader = documentReader,
                documentWriter = documentWriter,
                appVersion = appVersion,
                languageProfileSource = languageProfileSource,
                runtimeWorkState = runtimeWorkState,
                dictionaryUpdateActions = dictionaryUpdateActions,
                mediaWorkersDefault = mediaWorkersDefault,
                refreshExternalReadiness = refreshExternalReadiness,
            ) as T
        }
    }
}

private fun settingsBackupImportFailureMessage(failure: Exception): LocalizedStringResource =
    when ((failure as? SettingsBackupException)?.reason) {
        SettingsBackupFailure.NOT_A_BACKUP ->
            LocalizedStringResource(R.string.settings_backup_not_a_backup)
        SettingsBackupFailure.TOO_LARGE ->
            LocalizedStringResource(R.string.settings_backup_too_large)
        SettingsBackupFailure.MALFORMED,
        null,
        -> LocalizedStringResource(R.string.settings_backup_import_failed)
    }

private fun ResourceManagerState.listsEveryChainSlot(settings: AppSettings): Boolean {
    val listed =
        dictionaries.mapTo(mutableSetOf()) { it.slotId } +
            frequencySources.map { it.sourceId } +
            pitchSources.map { it.sourceId } +
            audioPacks.map { it.packId }
    return (settings.dictionarySources + settings.frequencySources + settings.pitchSources + settings.audioPacks)
        .all { it.resourceId in listed }
}
