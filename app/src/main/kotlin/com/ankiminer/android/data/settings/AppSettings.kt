package com.ankiminer.android.data.settings

import com.ankiminer.android.anki.generated.AnkiLimitsV1
import com.ankiminer.android.anki.generated.UnicodeContractV151
import com.ankiminer.android.anki.protocol.AnkiTargetNames
import com.ankiminer.android.anki.provider.AnkiFieldMapPolicy
import com.ankiminer.android.anki.provider.AnkiFieldKeys
import com.ankiminer.android.anki.provider.AnkiMinerNoteModel
import com.ankiminer.android.engine.BridgeJsonValue
import com.ankiminer.android.engine.MiningConfigSnapshot
import java.text.DecimalFormatSymbols

enum class AudioFormat(val wireValue: String) {
    MP3("mp3"),
    OPUS("opus"),
}

enum class AnimatedScreenshotFormat(val wireValue: String) {
    AVIF("avif"),
    WEBP("webp"),
}

/**
 * JP Mining Note card modes. The engine stamps `"x"` into the field mapped for the active mode, and
 * the note type's own templates render that as the card type.
 *
 * [conventionalField] is the name JP Mining Note itself uses, offered as the default pick when the
 * chosen note type has it.
 */
enum class CardType(val wireValue: String, val conventionalField: String) {
    WORD_AND_SENTENCE("word_and_sentence", "IsWordAndSentenceCard"),
    CLICK("click", "IsClickCard"),
    SENTENCE("sentence", "IsSentenceCard"),
    AUDIO("audio", "IsAudioCard"),
    ;

    companion object {
        fun fromWire(stored: String?): CardType? = entries.singleOrNull { it.wireValue == stored }
    }
}

enum class PitchCategoryFormat(val wireValue: String) {
    JAPANESE("jp"),
    ROMAJI("romaji"),
}

enum class ThemeMode(val wireValue: String) {
    LIGHT("light"),
    DARK("dark"),

    /** Follows the device's light/dark setting, switching between the two palette picks. */
    SYSTEM("system"),
    ;

    companion object {
        /** Absent or unrecognised stored values fall back to the dark default. */
        fun fromWire(stored: String?): ThemeMode = entries.singleOrNull { it.wireValue == stored } ?: DARK
    }
}

/** Persisted ordering and enable state for one Android-owned local resource chain. */
data class ResourceChainSelection(
    val resourceId: String,
    val enabled: Boolean = true,
)

/**
 * Android-owned preferences. Nullable processing fields mean "use the current engine default";
 * tags stay explicit because an empty string means no tags, and the Android-owned Anki model
 * contract is always emitted explicitly by the snapshot mapper.
 *
 * [deduplicateSentences] is the one deliberate exception: it is always stored and emitted as an
 * explicit boolean rather than null. See the field for why.
 *
 * Defaults here are NOT the defaults the app reads. [AppSettingsRepository] names every constructor
 * parameter and supplies each value from `decoder.read(key, <literal>, …)`, which returns that
 * literal when the key is absent — so a default only takes effect once both sites agree.
 */
data class AppSettings(
    /** The onboarding wizard was offered once and completed or skipped. */
    val setupWizardSeen: Boolean = false,
    /** An absent key follows the device; a fresh store gets [ThemeMode.DARK] written at migration. */
    val theme: ThemeMode = ThemeMode.SYSTEM,
    /** Palette keys from the generated theme table; see `ui/theme/ThemePalette.kt`. */
    val lightThemeKey: String = "light",
    val darkThemeKey: String = "dark",
    /** Material You device colours, honoured only on API 31 and above. */
    val dynamicColorEnabled: Boolean = false,
    val deckName: String? = null,
    /** Anki deck scopes omitted while collecting known vocabulary. Parent names cover children. */
    val excludedDecks: List<String> = emptyList(),
    val noteType: String? = null,
    val fieldMap: Map<String, String> = emptyMap(),
    /**
     * Card mode and the note-type field that marks it. Desktop keeps a name per mode as a rename
     * escape hatch, but only the active mode's field is ever read, so one destination is enough.
     * Both must be set for either to reach the engine.
     */
    val cardType: CardType? = null,
    val cardTypeMarkerField: String? = null,
    val tags: String = EngineDefaults.TAGS,
    val audioPaddingSeconds: Double? = null,
    val screenshotOffsetSeconds: Double? = null,
    val subtitleOffsetSeconds: Double? = null,
    val audioFormat: AudioFormat? = null,
    val audioBitrateKbps: Int? = null,
    /**
     * Animated screenshots: the card's Picture field gets a short looping clip instead of a single
     * frame. Off by default — it is materially slower to mine and the media is far larger.
     */
    val animatedScreenshotsEnabled: Boolean = false,
    val animatedScreenshotDurationSeconds: Double? = null,
    val animatedScreenshotQuality: Int? = null,
    /**
     * Clip spans the padded audio window rather than the configured length, matching desktop's
     * "Match audio duration". It overrides [animatedScreenshotDurationSeconds] outright and is not
     * bound by that field's 0.5–10 s range, so the UI disables the length field while this is on —
     * the same answer desktop's media panel gives.
     */
    val animatedScreenshotMatchAudio: Boolean = false,
    /**
     * Desktop's animated Size, set as a pair with [animatedScreenshotQuality]. Null inherits
     * [EngineDefaults.ANIMATED_SCREENSHOT_FPS] and [EngineDefaults.ANIMATED_SCREENSHOT_HEIGHT].
     */
    val animatedScreenshotFps: Int? = null,
    val animatedScreenshotHeight: Int? = null,
    /**
     * Null keeps the choice made before this was a setting: AVIF wherever the device can name it.
     * The engine downgrades AVIF to WebP when the AV1 encoder is missing, and
     * [EngineSettingsSnapshotMapper] does too when the device's MIME table cannot name a `.avif`.
     */
    val animatedScreenshotFormat: AnimatedScreenshotFormat? = null,
    /** Python `re` pattern removed from subtitle text before mining. See [SubtitleRegexCheck]. */
    val subtitleRegexFilter: String? = null,
    /** Inserted in place of each match. Python backreferences (`\1`), not `$1`. */
    val subtitleRegexReplacement: String? = null,
    val useSubtitleRegexFilter: Boolean? = null,
    /**
     * Word-list toggles. The paths are not persisted: the files live at a fixed location owned by
     * the resource manager, so a stored absolute path could only go stale.
     */
    val useBlacklist: Boolean? = null,
    val useWhitelist: Boolean? = null,
    val useKnownWordsDatabase: Boolean? = null,
    val excludeHiraganaOnly: Boolean? = null,
    val excludeKatakanaOnly: Boolean? = null,
    val boldTargetInSentence: Boolean? = null,
    /**
     * Off by default. Android turned it off while the desktop engine still defaulted
     * `deduplicate_sentences` to `True`; the engine has since flipped to `False` too. The filter
     * keeps only the first word per sentence and runs BEFORE curation, so on a phone — where
     * curation is the whole interaction — it silently withholds candidates the user never sees.
     * Stored and emitted as an explicit value, never null, so the engine default does not decide
     * it. Keep in sync with the decode fallback in [AppSettingsRepository].
     */
    val deduplicateSentences: Boolean? = false,
    val useIPlusOneFilter: Boolean? = null,
    /**
     * The N of the sentence rule's i+N, 1 to 3: the most unknown words a mined sentence may hold.
     * Null is 1, plain i+1. Read only while [useIPlusOneFilter] is on.
     */
    val sentenceRuleMaxUnknown: Int? = null,
    /** Either cap above zero turns the sentence-length filter on; there is no separate toggle. */
    val maxSentenceDurationSeconds: Double? = null,
    val maxSentenceCharacters: Int? = null,
    val readingMinimumOccurrence: Int? = null,
    val maxFrequencyRank: Int? = null,
    /**
     * The common end of the frequency band, [maxFrequencyRank] the rare end; zero leaves an end
     * open. Neither the engine nor the bridge orders the two, so the settings UI has to.
     */
    val minFrequencyRank: Int? = null,
    val frequencyKeepUnranked: Boolean? = null,
    val knownWordsMatchKanaVariants: Boolean? = null,
    /**
     * The script or regional variety the language mines in (zh simplified/traditional, pt br/pt).
     * Null leaves the profile's default; only a profile that offers variants shows the picker.
     */
    val scriptVariant: String? = null,
    /** Colour readings by tone, for a language with the `tone_color` capability. Null = profile. */
    val readingToneColor: Boolean? = null,
    val strictCardOrder: Boolean? = null,
    val mergeIncompleteCues: Boolean? = null,
    /**
     * Desktop's 2026-10 feature batch, portable and global. Null takes the engine default: on for
     * the first four ([EngineDefaults.PICK_BEST_SENTENCE] and its neighbours), off for
     * [knownFromReviewedCards]. A store from before them is migrated to an explicit `false`, as
     * desktop's `keep_legacy_feature_switches` keeps an existing install's behaviour.
     */
    val pickBestSentence: Boolean? = null,
    val skipOpeningEnding: Boolean? = null,
    val normalizeAudioLoudness: Boolean? = null,
    val cropMangaToText: Boolean? = null,
    val knownFromReviewedCards: Boolean? = null,
    /**
     * Desktop 3.12.0's two switches, portable and global, both off by default for every install
     * (no upgrader split). [ignoreSuspendedCards] leaves a note whose every card is suspended out of
     * the known words; [mineNumberCounters] mines a number with its counter (Japanese only).
     */
    val ignoreSuspendedCards: Boolean? = null,
    val mineNumberCounters: Boolean? = null,
    /**
     * Desktop 3.13.0's Grammar switches (Japanese only), portable and global, with no upgrader
     * split: grammar points and the words after a て-form are on by default, interjections off.
     * Desktop's fourth, Mine person names, is not offered: Android has no part-of-speech filter,
     * so proper nouns stay excluded and the switch could change nothing.
     */
    val mineGrammarPoints: Boolean? = null,
    val mineInterjections: Boolean? = null,
    val mineTeAuxiliaries: Boolean? = null,
    /**
     * Shows the Video tab's second subtitle picker. Kotlin-only: the engine now reads its own
     * `secondary_subtitle_enabled` to pick a translation track itself (through the deferred
     * `audio_condenser`), so the snapshot mapper must never emit it; `test_config_map.py` pins it.
     */
    val secondarySubtitleEnabled: Boolean = false,
    val pitchCategoryFormat: PitchCategoryFormat? = null,
    val maxParallelWorkers: Int? = null,
    val dictionarySources: List<ResourceChainSelection> = emptyList(),
    val frequencySources: List<ResourceChainSelection> = emptyList(),
    val pitchSources: List<ResourceChainSelection> = emptyList(),
    val audioPacks: List<ResourceChainSelection> = emptyList(),
    /** Bundled proper-noun rejection sets enabled for mining. Wire name stays excluded_wordsets. */
    val enabledWordsets: List<String> = DEFAULT_ENABLED_WORDSETS,
    val readingTtsEnabled: Boolean = false,
    /**
     * Desktop `auto_update_dictionaries`: a weekly check of each installed dictionary, frequency
     * and pitch source's publisher for a newer revision. Portable and global, and never on the
     * engine snapshot: Android runs the check itself.
     */
    val autoUpdateDictionaries: Boolean = true,
    /** The mining language's registry code; the settings in [LanguageScope.SETTINGS] are its own. */
    val language: String = LanguageScope.JAPANESE,
    /**
     * The scoped settings of every language that is not active, keyed by code, each held as its
     * stored preference values (`null` = unset). Machine-local: kept out of backups and never sent
     * to the engine. See [switchLanguage].
     */
    val languageStash: Map<String, Map<String, Any?>> = emptyMap(),
) {
    /** Restore processing behavior without changing onboarding, appearance, target, or resources. */
    fun restoreMiningDefaults(): AppSettings =
        copy(
            tags = EngineDefaults.TAGS,
            audioPaddingSeconds = null,
            screenshotOffsetSeconds = null,
            subtitleOffsetSeconds = null,
            audioFormat = null,
            audioBitrateKbps = null,
            animatedScreenshotsEnabled = false,
            animatedScreenshotDurationSeconds = null,
            animatedScreenshotQuality = null,
            animatedScreenshotMatchAudio = false,
            animatedScreenshotFps = null,
            animatedScreenshotHeight = null,
            animatedScreenshotFormat = null,
            subtitleRegexFilter = null,
            subtitleRegexReplacement = null,
            useSubtitleRegexFilter = null,
            useBlacklist = null,
            useWhitelist = null,
            useKnownWordsDatabase = null,
            excludeHiraganaOnly = null,
            excludeKatakanaOnly = null,
            boldTargetInSentence = null,
            deduplicateSentences = false,
            useIPlusOneFilter = null,
            sentenceRuleMaxUnknown = null,
            maxSentenceDurationSeconds = null,
            maxSentenceCharacters = null,
            readingMinimumOccurrence = null,
            maxFrequencyRank = null,
            minFrequencyRank = null,
            frequencyKeepUnranked = null,
            knownWordsMatchKanaVariants = null,
            scriptVariant = null,
            readingToneColor = null,
            strictCardOrder = null,
            mergeIncompleteCues = null,
            pickBestSentence = null,
            skipOpeningEnding = null,
            normalizeAudioLoudness = null,
            cropMangaToText = null,
            knownFromReviewedCards = null,
            ignoreSuspendedCards = null,
            mineNumberCounters = null,
            mineGrammarPoints = null,
            mineInterjections = null,
            mineTeAuxiliaries = null,
            secondarySubtitleEnabled = false,
            pitchCategoryFormat = null,
            maxParallelWorkers = null,
            readingTtsEnabled = false,
        )

    companion object {
        val DEFAULT_ENABLED_WORDSETS =
            listOf("surnames", "given-names", "place-names", "org-product")
    }
}

/**
 * The animated screenshot tuning bounds, defined once for the Kotlin side.
 *
 * `android_bridge/config_map.py` and the config snapshot schema repeat these numbers on purpose —
 * the bridge is a trust boundary and has to reject the same values without trusting the caller.
 * Three copies inside Kotlin were just drift sites.
 */
internal object AnimatedScreenshotLimits {
    val CLIP_DURATION_SECONDS = 0.5..10.0
    val QUALITY = 0..100

    /** The wire parses integers as [Long]; narrowing to compare against [QUALITY] would truncate. */
    val QUALITY_WIRE = QUALITY.first.toLong()..QUALITY.last.toLong()
}

internal enum class InvalidAppSettingCode {
    NUMERIC_INCOMPLETE,
    EXCLUDED_DECKS_INVALID,
    CANONICAL_NAME_INVALID,
    INVALID_UNICODE,
    NON_FINITE,
    NEGATIVE,
    NOT_POSITIVE,
    PARALLEL_WORKERS_RANGE,
    ANIMATED_SCREENSHOT_DURATION_RANGE,
    ANIMATED_SCREENSHOT_QUALITY_RANGE,
    NETWORK_AUDIO_UNSUPPORTED,
    WORDSETS_INVALID,
    FIELD_MAP_UNKNOWN_KEY,
    FIELD_MAP_CONFLICT,
    RESOURCE_IDS_INVALID,
    CARD_TYPE_MARKER_CONFLICT,
    SUBTITLE_REGEX_TOO_LONG,
    SUBTITLE_REGEX_REPLACEMENT_TOO_LONG,
    SUBTITLE_REGEX_UNBOUNDED_REPEAT,
    SUBTITLE_REGEX_BACKREFERENCE,
    UNKNOWN,
}

internal class InvalidAppSettingException(
    internal val code: InvalidAppSettingCode,
    internal val arguments: List<Any>,
    message: String,
) : IllegalArgumentException(message) {
    constructor(message: String) : this(
        code = InvalidAppSettingCode.UNKNOWN,
        arguments = listOf(message),
        message = message,
    )
}

/**
 * Parsing rules for editable settings fields, kept separate from persisted-value validation.
 *
 * Persisted values stay locale-invariant [Double]s. Editable decimal text also accepts the current
 * locale's decimal separator because [androidx.compose.ui.text.input.KeyboardType.Decimal] may emit
 * it; invariant dots remain valid so a value rendered by [Double.toString] survives a locale change.
 */
internal object AppSettingsDraftParser {
    fun isOptionalDouble(
        value: String,
        decimalSeparator: Char = DecimalFormatSymbols.getInstance().decimalSeparator,
    ): Boolean =
        value.isEmpty() || doubleOrNull(value, decimalSeparator)?.isFinite() == true

    fun isOptionalInt(value: String): Boolean = value.isEmpty() || value.toIntOrNull() != null

    fun optionalDouble(
        value: String,
        decimalSeparator: Char = DecimalFormatSymbols.getInstance().decimalSeparator,
    ): Double? =
        if (value.isEmpty()) {
            null
        } else {
            doubleOrNull(value, decimalSeparator)?.takeIf { it.isFinite() }
                ?: throw InvalidAppSettingException(
                    code = InvalidAppSettingCode.NUMERIC_INCOMPLETE,
                    arguments = emptyList(),
                    message = "Complete or clear every numeric value",
                )
        }

    fun doubleOrNull(
        value: String,
        decimalSeparator: Char = DecimalFormatSymbols.getInstance().decimalSeparator,
    ): Double? =
        value
            .let { if (decimalSeparator == '.') it else it.replace(decimalSeparator, '.') }
            .toDoubleOrNull()

    fun optionalInt(value: String): Int? =
        if (value.isEmpty()) {
            null
        } else {
            value.toIntOrNull()
                ?: throw InvalidAppSettingException(
                    code = InvalidAppSettingCode.NUMERIC_INCOMPLETE,
                    arguments = emptyList(),
                    message = "Complete or clear every numeric value",
                )
        }
}

object AppSettingsValidator {
    fun validate(settings: AppSettings): AppSettings =
        settings.also {
            if (
                !LanguageScope.LANGUAGE_CODE.matches(it.language) ||
                    it.languageStash.keys.any { code -> !LanguageScope.LANGUAGE_CODE.matches(code) }
            ) {
                invalid(InvalidAppSettingCode.UNKNOWN, "Saved setting is invalid")
            }
            // The profile's own offer is the bridge's check; this is the shape every offer has.
            if (it.scriptVariant != null && it.scriptVariant !in SCRIPT_VARIANTS) {
                invalid(InvalidAppSettingCode.UNKNOWN, "Saved setting is invalid")
            }
            it.deckName?.let { value ->
                canonicalName(
                    "Deck name",
                    value,
                    AnkiLimitsV1.Names.Deck.MAX_CODE_POINTS,
                    AnkiLimitsV1.Names.Deck.MAX_UTF8_BYTES,
                    allowNameJoiners = true,
                )
            }
            if (
                it.excludedDecks.size > AnkiLimitsV1.Names.ExcludedDecks.MAX_ITEM_COUNT ||
                    it.excludedDecks.distinct().size != it.excludedDecks.size ||
                    it.excludedDecks.any { deck ->
                        deck.toByteArray(Charsets.UTF_8).size > AnkiLimitsV1.Names.Deck.MAX_UTF8_BYTES ||
                            (UnicodeContractV151.scalarCount(deck) ?: Int.MAX_VALUE) >
                            AnkiLimitsV1.Names.Deck.MAX_CODE_POINTS
                    } ||
                    it.excludedDecks.sumOf { deck -> deck.toByteArray(Charsets.UTF_8).size.toLong() } >
                    AnkiLimitsV1.Names.ExcludedDecks.MAX_TOTAL_UTF8_BYTES.toLong()
            ) {
                invalid(
                    InvalidAppSettingCode.EXCLUDED_DECKS_INVALID,
                    "Excluded Anki decks are invalid",
                )
            }
            it.excludedDecks.forEach { deck ->
                canonicalName(
                    "Excluded deck name",
                    deck,
                    AnkiLimitsV1.Names.Deck.MAX_CODE_POINTS,
                    AnkiLimitsV1.Names.Deck.MAX_UTF8_BYTES,
                    allowNameJoiners = true,
                )
            }
            it.noteType?.let { value ->
                canonicalName(
                    "Note type",
                    value,
                    AnkiLimitsV1.Names.Model.MAX_CODE_POINTS,
                    AnkiLimitsV1.Names.Model.MAX_UTF8_BYTES,
                    allowNameJoiners = true,
                )
            }
            fieldMap(it.fieldMap, it.language)
            cardTypeMarker(it.cardTypeMarkerField, it.fieldMap)
            tags(it.tags)
            it.subtitleRegexFilter?.let { value -> validScalarText("Subtitle regex filter", value) }
            it.subtitleRegexReplacement?.let { value ->
                validScalarText("Subtitle regex replacement", value)
            }
            subtitleRegex(it.subtitleRegexFilter, it.subtitleRegexReplacement)
            nonNegative("Audio padding", it.audioPaddingSeconds)
            nonNegative("Screenshot offset", it.screenshotOffsetSeconds)
            finite("Subtitle offset", it.subtitleOffsetSeconds)
            positive("Audio bitrate", it.audioBitrateKbps)
            // Desktop's Size presets are the only values the UI offers; this guards what a backup or
            // a corrupt store could carry, so it holds whether or not the feature is on.
            positive("Animated screenshot frame rate", it.animatedScreenshotFps)
            positive("Animated screenshot height", it.animatedScreenshotHeight)
            it.sentenceRuleMaxUnknown?.let { maxUnknown ->
                if (maxUnknown !in 1..3) {
                    // The combo writes only these three, so this guards a backup or a corrupt store.
                    throw InvalidAppSettingException("Sentence rule unknown words must be between 1 and 3")
                }
            }
            nonNegative("Maximum sentence duration", it.maxSentenceDurationSeconds)
            nonNegative("Maximum sentence characters", it.maxSentenceCharacters)
            positive("Reading minimum occurrence", it.readingMinimumOccurrence)
            nonNegative("Maximum frequency rank", it.maxFrequencyRank)
            nonNegative("Minimum frequency rank", it.minFrequencyRank)
            it.maxParallelWorkers?.let { workers ->
                if (workers !in 1..20) {
                    invalid(
                        InvalidAppSettingCode.PARALLEL_WORKERS_RANGE,
                        "Parallel workers must be between 1 and 20",
                    )
                }
            }
            // Checked under the same condition the mapper emits them, so what is validated is
            // exactly what can reach the wire — a stale value behind a disabled toggle goes nowhere
            // and must not block every other setting from saving.
            if (it.animatedScreenshotsEnabled) {
                // Match-audio disables the length field and the mapper drops it, so the same rule
                // applies: a value the user cannot reach must not block the write.
                if (!it.animatedScreenshotMatchAudio) {
                    it.animatedScreenshotDurationSeconds?.let { seconds ->
                        if (!seconds.isFinite() || seconds !in AnimatedScreenshotLimits.CLIP_DURATION_SECONDS) {
                            invalid(
                                InvalidAppSettingCode.ANIMATED_SCREENSHOT_DURATION_RANGE,
                                "Clip length must be between 0.5 and 10 seconds",
                            )
                        }
                    }
                }
                it.animatedScreenshotQuality?.let { quality ->
                    if (quality !in AnimatedScreenshotLimits.QUALITY) {
                        invalid(
                            InvalidAppSettingCode.ANIMATED_SCREENSHOT_QUALITY_RANGE,
                            "Clip quality must be between 0 and 100",
                        )
                    }
                }
            }
            resourceChain("Dictionaries", it.dictionarySources)
            resourceChain("Frequency sources", it.frequencySources)
            resourceChain("Pitch sources", it.pitchSources)
            resourceChain("Audio packs", it.audioPacks)
            if (it.audioPacks.any { selection -> selection.resourceId == "jpod101" }) {
                invalid(
                    InvalidAppSettingCode.NETWORK_AUDIO_UNSUPPORTED,
                    "Network audio sources are not supported on Android",
                )
            }
            if (
                it.enabledWordsets.size > MAX_WORDSET_SELECTIONS ||
                    it.enabledWordsets.distinct().size != it.enabledWordsets.size ||
                    it.enabledWordsets.any { id -> !RESOURCE_ID.matches(id) }
            ) {
                invalid(
                    InvalidAppSettingCode.WORDSETS_INVALID,
                    "Selected bundled wordsets are invalid",
                )
            }
        }

    /**
     * [allowNameJoiners] is for deck and note-type names only: [AnkiTargetNames] admits ZWNJ and
     * ZWJ there. Field names and the card-type marker keep the full category-C rule.
     */
    fun canonicalName(
        label: String,
        value: String,
        maxCodePoints: Int = Int.MAX_VALUE,
        maxUtf8Bytes: Int = Int.MAX_VALUE,
        allowNameJoiners: Boolean = false,
    ): String {
        validScalarText(label, value, allowNameJoiners)
        if (
            value.isEmpty() ||
                !UnicodeContractV151.isNfc(value) ||
                UnicodeContractV151.hasLeadingOrTrailingPythonWhitespace(value)
        ) {
            invalid(
                InvalidAppSettingCode.CANONICAL_NAME_INVALID,
                "$label must be non-empty, NFC text without surrounding whitespace",
                label,
            )
        }
        if (
            checkNotNull(UnicodeContractV151.scalarCount(value)) > maxCodePoints ||
                value.toByteArray(Charsets.UTF_8).size > maxUtf8Bytes
        ) {
            invalid(InvalidAppSettingCode.UNKNOWN, "Saved setting is invalid")
        }
        return value
    }

    private fun validScalarText(
        label: String,
        value: String,
        allowNameJoiners: Boolean = false,
    ) {
        if (
            UnicodeContractV151.scalarCount(value) == null ||
            (if (allowNameJoiners) AnkiTargetNames.containsRefused(value) else containsCategoryC(value))
        ) {
            invalid(
                InvalidAppSettingCode.INVALID_UNICODE,
                "$label contains unsupported control or malformed Unicode characters",
                label,
            )
        }
    }

    private fun tags(value: String) {
        validScalarText("Tags", value)
        val tags = splitPythonWhitespace(value)
        if (
            tags.size > AnkiLimitsV1.CreateNotes.MAX_TAG_COUNT_PER_NOTE ||
                tags.any { tag ->
                    checkNotNull(UnicodeContractV151.scalarCount(tag)) >
                        AnkiLimitsV1.CreateNotes.TAG_MAX_CODE_POINTS ||
                        tag.toByteArray(Charsets.UTF_8).size >
                        AnkiLimitsV1.CreateNotes.TAG_MAX_UTF8_BYTES
                } ||
                tags.sumOf { tag -> tag.toByteArray(Charsets.UTF_8).size.toLong() } >
                AnkiLimitsV1.CreateNotes.TAGS_PER_NOTE_MAX_UTF8_BYTES.toLong()
        ) {
            invalid(
                InvalidAppSettingCode.UNKNOWN,
                "Saved setting is invalid",
            )
        }
    }

    /** Python `str.split()` whitespace after category-C input has already been rejected. */
    private fun splitPythonWhitespace(value: String): List<String> {
        val result = mutableListOf<String>()
        var start = -1
        var index = 0
        while (index < value.length) {
            val codePoint = Character.codePointAt(value, index)
            val whitespace =
                Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)
            if (whitespace) {
                if (start >= 0) {
                    result += value.substring(start, index)
                    start = -1
                }
            } else if (start < 0) {
                start = index
            }
            index += Character.charCount(codePoint)
        }
        if (start >= 0) result += value.substring(start)
        return result
    }

    private fun containsCategoryC(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val first = value[index]
            val codePoint =
                if (first.isHighSurrogate()) {
                    Character.toCodePoint(first, value[index + 1]).also { index += 2 }
                } else {
                    first.code.also { index += 1 }
                }
            if (UnicodeContractV151.isCategoryC(codePoint)) return true
        }
        return false
    }

    private fun finite(label: String, value: Double?) {
        if (value != null && !value.isFinite()) {
            invalid(InvalidAppSettingCode.NON_FINITE, "$label must be finite", label)
        }
    }

    private fun nonNegative(label: String, value: Double?) {
        finite(label, value)
        if (value != null && value < 0.0) {
            invalid(InvalidAppSettingCode.NEGATIVE, "$label must not be negative", label)
        }
    }

    private fun nonNegative(label: String, value: Int?) {
        if (value != null && value < 0) {
            invalid(InvalidAppSettingCode.NEGATIVE, "$label must not be negative", label)
        }
    }

    private fun positive(label: String, value: Int?) {
        if (value != null && value <= 0) {
            invalid(InvalidAppSettingCode.NOT_POSITIVE, "$label must be positive", label)
        }
    }

    /**
     * Japanese maps exactly [AnkiFieldKeys.ALL]. Another language adds its profile's own card fields
     * (he `transliteration`); the bridge holds that exact set, so only their shape is checked here,
     * the same rule the snapshot codec applies.
     */
    private fun fieldMap(
        values: Map<String, String>,
        language: String,
    ) {
        values.forEach { (key, value) ->
            if (
                key !in AnkiFieldKeys.ALL &&
                (language == LanguageScope.JAPANESE || !PROFILE_FIELD_KEY.matches(key))
            ) {
                invalid(
                    InvalidAppSettingCode.FIELD_MAP_UNKNOWN_KEY,
                    "Field map contains an unknown key",
                )
            }
            if (value.isNotEmpty()) {
                canonicalName(
                    "Field name",
                    value,
                    AnkiLimitsV1.Names.Field.MAX_CODE_POINTS,
                    AnkiLimitsV1.Names.Field.MAX_UTF8_BYTES,
                )
            }
        }
        AnkiFieldMapPolicy.firstConflict(values)?.let { conflict ->
            invalid(
                InvalidAppSettingCode.FIELD_MAP_CONFLICT,
                "Anki field '${conflict.destination}' is mapped from multiple logical fields: " +
                    conflict.logicalKeys.joinToString(),
                conflict.destination,
                conflict.logicalKeys.joinToString(),
            )
        }
    }

    /**
     * The marker destination is not part of `anki_fields`, so the field-map uniqueness rule does not
     * cover it. Python enforces the combined uniqueness at the snapshot boundary; reject it here
     * first so the collision surfaces as a settings error rather than a failed run.
     */
    private fun cardTypeMarker(
        marker: String?,
        fieldMap: Map<String, String>,
    ) {
        val destination = marker?.takeIf { it.isNotEmpty() } ?: return
        canonicalName(
            "Card type marker field",
            destination,
            AnkiLimitsV1.Names.Field.MAX_CODE_POINTS,
            AnkiLimitsV1.Names.Field.MAX_UTF8_BYTES,
        )
        fieldMap.entries
            .firstOrNull { (_, mapped) -> mapped == destination }
            ?.let { (key, _) ->
                invalid(
                    InvalidAppSettingCode.CARD_TYPE_MARKER_CONFLICT,
                    "Anki field '$destination' is already mapped from '$key'",
                    destination,
                    key,
                )
            }
    }

    /**
     * The two size caps, the unsafe-repeat rejects, and the replacement's group references. Checked
     * even when the filter is switched off, so a stored pattern can never become dangerous by
     * flipping one toggle — the same reason desktop validates the trio together.
     */
    private fun subtitleRegex(
        pattern: String?,
        replacement: String?,
    ) {
        if (pattern == null && replacement == null) return
        when (val code = SubtitleRegexCheck.rejection(pattern, replacement.orEmpty())) {
            null -> Unit
            InvalidAppSettingCode.SUBTITLE_REGEX_TOO_LONG ->
                invalid(
                    code,
                    "Subtitle filter exceeds ${SubtitleRegexCheck.MAX_PATTERN_CHARS} characters",
                    SubtitleRegexCheck.MAX_PATTERN_CHARS,
                )
            InvalidAppSettingCode.SUBTITLE_REGEX_REPLACEMENT_TOO_LONG ->
                invalid(
                    code,
                    "Replacement exceeds ${SubtitleRegexCheck.MAX_REPLACEMENT_CHARS} characters",
                    SubtitleRegexCheck.MAX_REPLACEMENT_CHARS,
                )
            InvalidAppSettingCode.SUBTITLE_REGEX_UNBOUNDED_REPEAT ->
                invalid(code, "Subtitle filter must not contain unsafe repeated expressions")
            else ->
                invalid(code, "Replacement references a group the subtitle filter does not capture")
        }
    }

    private fun resourceChain(
        label: String,
        values: List<ResourceChainSelection>,
    ) {
        if (
            values.size > MAX_CHAIN_ENTRIES ||
                values.map(ResourceChainSelection::resourceId).distinct().size != values.size ||
                values.any { !RESOURCE_ID.matches(it.resourceId) }
        ) {
            invalid(
                InvalidAppSettingCode.RESOURCE_IDS_INVALID,
                "$label contain invalid or duplicate resource IDs",
                label,
            )
        }
    }

    private fun invalid(
        code: InvalidAppSettingCode,
        message: String,
        vararg arguments: Any,
    ): Nothing = throw InvalidAppSettingException(code, arguments.toList(), message)

    private val RESOURCE_ID = Regex("(?!.*(?:\\.\\.|--))[a-z0-9](?:[a-z0-9._-]{0,62}[a-z0-9])?")
    private val PROFILE_FIELD_KEY = Regex("[a-z][a-z0-9_]*")
    private const val MAX_CHAIN_ENTRIES = 128

    /** Every value `language.profiles` may list in `scriptVariants`. */
    val SCRIPT_VARIANTS = setOf("", "simplified", "traditional", "br", "pt")
    private const val MAX_WORDSET_SELECTIONS = 32
}

/** The bridge-only `expression_audio_chain` kind: the device's offline TextToSpeech voice. */
internal const val ANDROID_TTS_AUDIO_KIND = "android_tts"

internal object EngineSettingsSnapshotMapper {
    private val dictionaryId = Regex("(?!.*\\.\\.)[A-Za-z0-9](?:[A-Za-z0-9._-]{0,126}[A-Za-z0-9_-])?")

    fun map(
        rawSettings: AppSettings,
        installedDictionaryIds: List<String>,
        installedFrequencyIds: List<String> = emptyList(),
        installedPitchIds: List<String> = emptyList(),
        installedAudioPackIds: List<String> = emptyList(),
        availableWordsetIds: List<String> = emptyList(),
        blacklistPath: String? = null,
        whitelistPath: String? = null,
        /**
         * Whether this device's MIME table can name a `.avif` file. Defaults to false so tests keep
         * the format that works everywhere; `AppSettingsRepository.snapshot` passes the measured
         * value. API 26 answers no, API 36 answers yes, and a `.avif` AnkiDroid cannot name is
         * stored as `.bin`.
         *
         * Worth the plumbing: measured on a 720p anime clip, AVIF is 10-46x smaller than animated
         * WebP at equal SSIM, so a device stuck on WebP pays several hundred KB per card for a
         * visibly worse image.
         */
        avifNameable: Boolean = false,
    ): MiningConfigSnapshot {
        val settings = AppSettingsValidator.validate(rawSettings)
        require(installedDictionaryIds.distinct() == installedDictionaryIds)
        require(installedDictionaryIds.all(dictionaryId::matches))
        require(installedFrequencyIds.distinct() == installedFrequencyIds)
        require(installedFrequencyIds.all(dictionaryId::matches))
        require(installedPitchIds.distinct() == installedPitchIds)
        require(installedPitchIds.all(dictionaryId::matches))
        require(installedAudioPackIds.distinct() == installedAudioPackIds)
        require(installedAudioPackIds.all(dictionaryId::matches))
        require(installedAudioPackIds.none { it == "jpod101" })
        require(availableWordsetIds.distinct() == availableWordsetIds)
        require(availableWordsetIds.all(dictionaryId::matches))
        val values = linkedMapOf<String, BridgeJsonValue>()
        // The bridge overlays the snapshot on this language's first-visit config, so every key the
        // snapshot leaves out resolves to the active profile's value. Japanese is the bridge's
        // default, so a Japanese snapshot stays byte-for-byte what it was before languages
        // existed. The stash never crosses.
        if (settings.language != LanguageScope.JAPANESE) values["language"] = text(settings.language)
        // The deck keeps an Android-owned default, but the note type and field map are the user's.
        // Emit them fail-closed rather than inheriting the desktop Lapis default or the first-party
        // model, so an unconfigured target can never silently mine into "Anki Miner".
        values["anki_deck_name"] =
            text(settings.deckName ?: AnkiMinerNoteModel.DEFAULT_DECK_NAME)
        values["excluded_decks"] = BridgeJsonValue.ArrayValue(settings.excludedDecks.map(::text))
        // No first-party fallback: an empty note type is fail-closed. config_map rejects it and
        // mining admission blocks upstream, so a blank here never injects "Anki Miner".
        values["anki_note_type"] = text(settings.noteType ?: "")
        // Emit a complete map over every logical key so config_map's {**defaults, **value} overlay
        // cannot let an unmapped key inherit a desktop default. Unmatched keys emit "". A
        // language's own extra card fields default to "" in every profile, so only the mapped
        // ones need to cross.
        values["anki_fields"] =
            stringMap(
                (AnkiFieldKeys.ALL + settings.fieldMap.keys.filterNot(AnkiFieldKeys.ALL::contains))
                    .associateWith { settings.fieldMap[it] ?: "" },
            )
        // Emit all four modes explicitly, blank unless the user picked one. An absent key would let
        // config_map's overlay reinstate the engine's JP Mining Note field names on a note type that
        // may not have them.
        val marker = settings.cardTypeMarkerField?.takeIf { it.isNotEmpty() }
        val activeCardType = settings.cardType?.takeIf { marker != null }
        values["card_type_marker_fields"] =
            stringMap(
                CardType.entries.associate { type ->
                    type.wireValue to if (type == activeCardType) marker.orEmpty() else ""
                },
            )
        values["card_type"] = text(activeCardType?.wireValue ?: "")
        values["anki_tags"] = text(settings.tags)
        settings.audioPaddingSeconds?.let { values["audio_padding"] = decimal(it) }
        settings.screenshotOffsetSeconds?.let { values["screenshot_offset"] = decimal(it) }
        settings.subtitleOffsetSeconds?.let { values["subtitle_offset"] = decimal(it) }
        settings.audioFormat?.let { values["audio_format"] = text(it.wireValue) }
        settings.audioBitrateKbps?.let { values["audio_bitrate"] = integer(it) }
        settings.subtitleRegexFilter?.let { values["subtitle_regex_filter"] = text(it) }
        settings.subtitleRegexReplacement?.let { values["subtitle_regex_replacement"] = text(it) }
        settings.useSubtitleRegexFilter?.let { values["use_subtitle_regex_filter"] = bool(it) }
        // Fail closed: a toggle without an installed file would make the engine raise on every run,
        // so the toggle only reaches the engine once the path it needs exists.
        wordList(values, "blacklist_path", "use_blacklist", blacklistPath, settings.useBlacklist)
        wordList(values, "whitelist_path", "use_whitelist", whitelistPath, settings.useWhitelist)
        settings.useKnownWordsDatabase?.let { values["use_known_words_db"] = bool(it) }
        settings.excludeHiraganaOnly?.let { values["exclude_hiragana_only_words"] = bool(it) }
        settings.excludeKatakanaOnly?.let { values["exclude_katakana_only_words"] = bool(it) }
        settings.boldTargetInSentence?.let { values["bold_target_in_sentence"] = bool(it) }
        settings.deduplicateSentences?.let { values["deduplicate_sentences"] = bool(it) }
        settings.useIPlusOneFilter?.let { values["use_i_plus_one_filter"] = bool(it) }
        settings.sentenceRuleMaxUnknown?.let { values["sentence_rule_max_unknown"] = integer(it) }
        settings.maxSentenceDurationSeconds?.let {
            values["max_sentence_duration_seconds"] = decimal(it)
        }
        settings.maxSentenceCharacters?.let { values["max_sentence_chars"] = integer(it) }
        settings.readingMinimumOccurrence?.let { values["reading_min_occurrence"] = integer(it) }
        settings.maxFrequencyRank?.let { values["max_frequency_rank"] = integer(it) }
        settings.minFrequencyRank?.let { values["min_frequency_rank"] = integer(it) }
        settings.frequencyKeepUnranked?.let { values["frequency_keep_unranked"] = bool(it) }
        settings.knownWordsMatchKanaVariants?.let {
            values["known_words_match_kana_variants"] = bool(it)
        }
        settings.scriptVariant?.let { values["script_variant"] = text(it) }
        settings.readingToneColor?.let { values["reading_tone_color"] = bool(it) }
        settings.strictCardOrder?.let { values["strict_card_order"] = bool(it) }
        settings.mergeIncompleteCues?.let { values["merge_incomplete_cues"] = bool(it) }
        settings.pickBestSentence?.let { values["pick_best_sentence"] = bool(it) }
        settings.skipOpeningEnding?.let { values["skip_opening_ending"] = bool(it) }
        settings.normalizeAudioLoudness?.let { values["normalize_audio_loudness"] = bool(it) }
        settings.cropMangaToText?.let { values["crop_manga_to_text"] = bool(it) }
        settings.knownFromReviewedCards?.let { values["known_from_reviewed_cards"] = bool(it) }
        settings.ignoreSuspendedCards?.let { values["ignore_suspended_cards"] = bool(it) }
        settings.mineNumberCounters?.let { values["mine_number_counters"] = bool(it) }
        settings.mineGrammarPoints?.let { values["mine_grammar_points"] = bool(it) }
        settings.mineInterjections?.let { values["mine_interjections"] = bool(it) }
        settings.mineTeAuxiliaries?.let { values["mine_te_auxiliaries"] = bool(it) }
        // secondarySubtitleEnabled is deliberately absent: it only gates the Video tab's picker.
        settings.pitchCategoryFormat?.let { values["pitch_category_format"] = text(it.wireValue) }
        settings.maxParallelWorkers?.let { values["max_parallel_workers"] = integer(it) }
        values["excluded_wordsets"] =
            BridgeJsonValue.ArrayValue(
                settings.enabledWordsets
                    .filter { it in availableWordsetIds }
                    .map(::text),
            )

        // Resource-backed chains are Android-owned. Never retain the desktop placeholder slot.
        val dictionaries =
            resolveResourceChain(settings.dictionarySources, installedDictionaryIds).map { selection ->
                BridgeJsonValue.ObjectValue(
                    mapOf(
                        "kind" to text("indexed"),
                        "dict_id" to text(selection.resourceId),
                        "enabled" to bool(selection.enabled),
                    ),
                )
            }
        values["dictionary_chain"] = BridgeJsonValue.ArrayValue(dictionaries)

        val frequencyChain =
            resolveResourceChain(settings.frequencySources, installedFrequencyIds).map { selection ->
                BridgeJsonValue.ObjectValue(
                    mapOf(
                        "source_id" to text(selection.resourceId),
                        "enabled" to bool(selection.enabled),
                    ),
                )
            }
        values["frequency_chain"] = BridgeJsonValue.ArrayValue(frequencyChain)

        // Pitch became a first-hit-wins chain of per-source indexes with the
        // engine re-pin; it carries the same source_id/enabled shape as frequency.
        val pitchChain =
            resolveResourceChain(settings.pitchSources, installedPitchIds).map { selection ->
                BridgeJsonValue.ObjectValue(
                    mapOf(
                        "source_id" to text(selection.resourceId),
                        "enabled" to bool(selection.enabled),
                    ),
                )
            }
        values["pitch_chain"] = BridgeJsonValue.ArrayValue(pitchChain)

        // Only private local packs and, outside Japanese, the device's own offline voice cross this
        // boundary. Network audio kinds remain mechanically unrepresentable even if a desktop default
        // or stale preference tries to introduce one.
        val expressionAudioChain =
            resolveResourceChain(settings.audioPacks, installedAudioPackIds).map { selection ->
                BridgeJsonValue.ObjectValue(
                    mapOf(
                        "kind" to text("pack"),
                        "pack_id" to text(selection.resourceId),
                        "enabled" to bool(selection.enabled),
                    ),
                )
            }
        // Every other language's desktop default is Google or Edge read-aloud; Android speaks with
        // the device voice instead, after the packs, so a recording always outranks synthesis.
        val deviceVoice =
            if (settings.language == LanguageScope.JAPANESE) {
                emptyList()
            } else {
                listOf(BridgeJsonValue.ObjectValue(mapOf("kind" to text(ANDROID_TTS_AUDIO_KIND))))
            }
        values["expression_audio_chain"] = BridgeJsonValue.ArrayValue(expressionAudioChain + deviceVoice)
        // Emitted unconditionally so the key set does not depend on user settings; the tuning is
        // emitted only when the feature is on, since nothing reads it otherwise.
        values["screenshot_animated"] = bool(settings.animatedScreenshotsEnabled)
        if (settings.animatedScreenshotsEnabled) {
            val avif = avifNameable && settings.animatedScreenshotFormat != AnimatedScreenshotFormat.WEBP
            values["screenshot_animated_format"] = text(if (avif) "avif" else "webp")
            values["screenshot_animated_match_audio"] = bool(settings.animatedScreenshotMatchAudio)
            // Match-audio computes the clip window from the subtitle and the audio padding, so the
            // engine never reads the configured length. Omit it rather than emit a value this run
            // will not use.
            if (!settings.animatedScreenshotMatchAudio) {
                settings.animatedScreenshotDurationSeconds?.let {
                    values["screenshot_animated_clip_duration"] = decimal(it)
                }
            }
            settings.animatedScreenshotQuality?.let {
                values["screenshot_animated_quality"] = integer(it)
            }
            // Unset leaves the bridge's base config at the desktop default.
            settings.animatedScreenshotFps?.let { values["screenshot_animated_fps"] = integer(it) }
            settings.animatedScreenshotHeight?.let { values["screenshot_animated_height"] = integer(it) }
        }
        return MiningConfigSnapshot(
            settings = values,
            androidTtsEnabled = settings.readingTtsEnabled,
        )
    }

    private fun wordList(
        values: MutableMap<String, BridgeJsonValue>,
        pathKey: String,
        toggleKey: String,
        path: String?,
        enabled: Boolean?,
    ) {
        val usable = path != null && enabled == true
        if (usable) values[pathKey] = text(path)
        enabled?.let { values[toggleKey] = bool(usable) }
    }

    /** Preserve saved order/disable choices and append only newly installed resources enabled. */
    internal fun resolveResourceChain(
        persisted: List<ResourceChainSelection>,
        installedIds: List<String>,
    ): List<ResourceChainSelection> {
        val installed = installedIds.toSet()
        val retained = persisted.filter { it.resourceId in installed }
        val retainedIds = retained.mapTo(mutableSetOf(), ResourceChainSelection::resourceId)
        return retained +
            installedIds
                .filterNot(retainedIds::contains)
                .map { ResourceChainSelection(it, enabled = true) }
    }

    private fun text(value: String) = BridgeJsonValue.Text(value)

    private fun bool(value: Boolean) = BridgeJsonValue.Bool(value)

    private fun integer(value: Int) = BridgeJsonValue.Integer(value.toLong())

    private fun decimal(value: Double) = BridgeJsonValue.Decimal(value)

    private fun stringMap(values: Map<String, String>) =
        BridgeJsonValue.ObjectValue(values.mapValues { (_, value) -> text(value) })
}
