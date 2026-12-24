package com.ankiminer.android.data.settings

/**
 * The engine values that take effect when an Android setting is left unset.
 *
 * [AppSettings] models most processing fields as nullable, and
 * [EngineSettingsSnapshotMapper] omits every null from the snapshot, so the engine falls back to
 * the `AnkiMinerConfig` dataclass default. Those defaults were previously invisible: the settings
 * UI rendered an empty field, and the resolved values were re-typed as literals at each
 * `NullableToggle` / `NullableChoice` call site and once more in `MiningModels.kt`.
 *
 * This object is the one place Kotlin states them. Every constant here mirrors a field of
 * `anki_miner/config/config.py`; `tools/engine-sync/tests/test_engine_defaults_mirror.py` fails CI
 * when the two drift apart, because a stale mirror would replace an honest blank field with a
 * confidently wrong number.
 *
 * The Android-side name is paired with its wire key in the mirror test — rename either side and the
 * test tells you which.
 */
internal object EngineDefaults {
    // anki_deck_name / anki_tags
    const val DECK_NAME: String = "Anki Miner"
    const val TAGS: String = "auto-mined"

    // Media capture.
    const val AUDIO_PADDING_SECONDS: Double = 0.3
    const val SCREENSHOT_OFFSET_SECONDS: Double = 1.0
    const val SUBTITLE_OFFSET_SECONDS: Double = 0.0
    const val AUDIO_BITRATE_KBPS: Int = 96
    val AUDIO_FORMAT: AudioFormat = AudioFormat.MP3

    // Animated screenshots.
    const val ANIMATED_SCREENSHOTS_ENABLED: Boolean = false
    const val ANIMATED_SCREENSHOT_MATCH_AUDIO: Boolean = false
    const val ANIMATED_SCREENSHOT_DURATION_SECONDS: Double = 2.0
    const val ANIMATED_SCREENSHOT_QUALITY: Int = 30

    /** Desktop's Balanced size: the engine default an unset frame rate and height inherit. */
    const val ANIMATED_SCREENSHOT_FPS: Int = 20
    const val ANIMATED_SCREENSHOT_HEIGHT: Int = 720

    // Subtitle text handling.

    /**
     * Desktop's built-in subtitle cleanup (`SUBTITLE_CLEANUP_PIECES`) for a language whose profile
     * ships no pattern of its own (ja, zh, yue): parenthesised notes, bracketed sound effects, music
     * marks, a speaker label and a dialogue dash. Python `re` source, never rewritten for `java.util.regex`.
     */
    val SUBTITLE_CLEANUP_PIECES: List<String> =
        listOf(
            """\([^)]*\)|（[^）]*）""",
            """\[[^\]]*\]|［[^］]*］""",
            """[♪♬♫#]+|(?<!\d)[～〜]+|[～〜]+(?!\d)""",
            """^[^「『:：]+[:：](?!\d)\s*""",
            """(?:^|(?<=[.!?…]\s))[-–—]\s+""",
        )

    /** [SUBTITLE_CLEANUP_PIECES] joined with `|`: desktop's `DEFAULT_SUBTITLE_CLEANUP_PATTERN`. */
    const val SUBTITLE_REGEX_FILTER: String =
        """\([^)]*\)|（[^）]*）|\[[^\]]*\]|［[^］]*］|[♪♬♫#]+|(?<!\d)[～〜]+|[～〜]+(?!\d)|^[^「『:：]+[:：](?!\d)\s*|(?:^|(?<=[.!?…]\s))[-–—]\s+"""

    /**
     * Desktop's `PREVIOUS_SUBTITLE_CLEANUP_DEFAULTS` (14aaea729): v3.10.0's joined pattern and the
     * 2026-11-12 interim one. A stored pattern equal to one is the untouched default and reads as
     * unset, so it inherits [SUBTITLE_REGEX_FILTER]; anything else is the user's own. When the
     * default changes again, add the outgoing string here.
     */
    val PREVIOUS_SUBTITLE_REGEX_FILTERS: Set<String> =
        setOf(
            """\([^)]*\)|（[^）]*）|\[[^\]]*\]|［[^］]*］|[♪♬♫#～〜]+|^[^「『:：]+[:：]\s*|(?:^|(?<=[.!?…]\s))[-–—]\s+""",
            """\([^)]*\)|（[^）]*）|\[[^\]]*\]|［[^］]*］|[♪♬♫#]+|(?<!\d)[～〜]+|[～〜]+(?!\d)|^[^「『:：\d]+[:：](?!\d)\s*|(?:^|(?<=[.!?…]\s))[-–—]\s+""",
        )
    const val SUBTITLE_REGEX_REPLACEMENT: String = ""
    const val USE_SUBTITLE_REGEX_FILTER: Boolean = true

    // Candidate filtering.
    const val USE_KNOWN_WORDS_DATABASE: Boolean = false
    const val USE_BLACKLIST: Boolean = false
    const val USE_WHITELIST: Boolean = false
    const val EXCLUDE_HIRAGANA_ONLY: Boolean = false
    const val EXCLUDE_KATAKANA_ONLY: Boolean = false
    const val BOLD_TARGET_IN_SENTENCE: Boolean = true

    /** Off in the engine too since it stopped deduplicating by default; Android always stored `false`. */
    const val DEDUPLICATE_SENTENCES: Boolean = false
    const val USE_I_PLUS_ONE_FILTER: Boolean = false

    /** The N of i+N: one unknown word, i.e. plain i+1. */
    const val SENTENCE_RULE_MAX_UNKNOWN: Int = 1

    /** Both caps use zero for "no limit"; either one above zero turns the filter on. */
    const val MAX_SENTENCE_DURATION_SECONDS: Double = 0.0
    const val MAX_SENTENCE_CHARACTERS: Int = 0
    const val MAX_FREQUENCY_RANK: Int = 0

    /** Zero leaves the common end of the frequency band open. */
    const val MIN_FREQUENCY_RANK: Int = 0
    const val FREQUENCY_KEEP_UNRANKED: Boolean = false
    const val KNOWN_WORDS_MATCH_KANA_VARIANTS: Boolean = true
    const val STRICT_CARD_ORDER: Boolean = true
    const val MERGE_INCOMPLETE_CUES: Boolean = false

    // Desktop's 2026-10 feature batch. The first four are on for a fresh install only: an upgraded
    // store keeps them off (see AppSettingsRepository's legacy-defaults migration).
    const val PICK_BEST_SENTENCE: Boolean = true
    const val SKIP_OPENING_ENDING: Boolean = true
    const val NORMALIZE_AUDIO_LOUDNESS: Boolean = true
    const val CROP_MANGA_TO_TEXT: Boolean = true
    const val KNOWN_FROM_REVIEWED_CARDS: Boolean = false

    // Desktop 3.12.0, off for every install.
    const val IGNORE_SUSPENDED_CARDS: Boolean = false
    const val MINE_NUMBER_COUNTERS: Boolean = false

    // Desktop 3.13.0's Grammar switches, the same for every install.
    const val MINE_GRAMMAR_POINTS: Boolean = true
    const val MINE_INTERJECTIONS: Boolean = false
    const val MINE_TE_AUXILIARIES: Boolean = true

    /** One occurrence, i.e. no minimum. */
    const val READING_MINIMUM_OCCURRENCE: Int = 1

    val PITCH_CATEGORY_FORMAT: PitchCategoryFormat = PitchCategoryFormat.JAPANESE
}
