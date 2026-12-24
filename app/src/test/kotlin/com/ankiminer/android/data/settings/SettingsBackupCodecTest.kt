package com.ankiminer.android.data.settings

import com.ankiminer.android.data.resources.InstalledDictionary
import com.ankiminer.android.data.resources.InstalledFrequencySource
import com.ankiminer.android.data.resources.InstalledPitchSource
import com.ankiminer.android.data.resources.ResourceManagerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsBackupCodecTest {
    private val populated =
        AppSettings(
            setupWizardSeen = true,
            theme = ThemeMode.LIGHT,
            deckName = "Mining",
            excludedDecks = listOf("Default"),
            noteType = "Lapis",
            fieldMap = mapOf("word" to "Word", "sentence" to "Sentence"),
            cardType = CardType.CLICK,
            cardTypeMarkerField = "IsClickCard",
            tags = "mined",
            audioPaddingSeconds = 0.25,
            screenshotOffsetSeconds = 0.5,
            subtitleOffsetSeconds = 0.1,
            audioFormat = AudioFormat.OPUS,
            audioBitrateKbps = 96,
            animatedScreenshotsEnabled = true,
            animatedScreenshotDurationSeconds = 2.0,
            animatedScreenshotQuality = 60,
            animatedScreenshotFps = 24,
            animatedScreenshotHeight = 1080,
            animatedScreenshotFormat = AnimatedScreenshotFormat.WEBP,
            subtitleRegexFilter = "\\(.*?\\)",
            subtitleRegexReplacement = "",
            useSubtitleRegexFilter = true,
            useBlacklist = true,
            useWhitelist = false,
            useKnownWordsDatabase = true,
            excludeHiraganaOnly = true,
            excludeKatakanaOnly = false,
            boldTargetInSentence = true,
            deduplicateSentences = true,
            useIPlusOneFilter = true,
            sentenceRuleMaxUnknown = 3,
            maxSentenceDurationSeconds = 12.0,
            maxSentenceCharacters = 80,
            readingMinimumOccurrence = 2,
            maxFrequencyRank = 30000,
            minFrequencyRank = 500,
            frequencyKeepUnranked = true,
            knownWordsMatchKanaVariants = false,
            strictCardOrder = true,
            mergeIncompleteCues = true,
            pickBestSentence = false,
            skipOpeningEnding = false,
            normalizeAudioLoudness = true,
            cropMangaToText = false,
            knownFromReviewedCards = true,
            ignoreSuspendedCards = true,
            mineNumberCounters = true,
            mineGrammarPoints = false,
            mineInterjections = true,
            mineTeAuxiliaries = false,
            secondarySubtitleEnabled = true,
            pitchCategoryFormat = PitchCategoryFormat.ROMAJI,
            maxParallelWorkers = 4,
            dictionarySources = listOf(ResourceChainSelection("jitendex", enabled = true)),
            frequencySources = listOf(ResourceChainSelection("bccwj", enabled = false)),
            pitchSources = listOf(ResourceChainSelection("kanjium", enabled = true)),
            audioPacks = listOf(ResourceChainSelection("nhk16", enabled = true)),
            enabledWordsets = listOf("surnames"),
            readingTtsEnabled = true,
            autoUpdateDictionaries = false,
        )

    @Test
    fun `every portable field survives a round trip`() {
        val applied =
            with(SettingsBackupCodec) {
                parse(SettingsBackupCodec.encode(populated, "0.4.1")).applyTo(AppSettings())
            }

        assertEquals(populated.copy(setupWizardSeen = false), applied.settings)
        assertEquals(emptyList<String>(), applied.rejectedKeys)
        assertEquals(emptyList<String>(), applied.ignoredKeys)
    }

    @Test
    fun `onboarding state never travels`() {
        val json = SettingsBackupCodec.encode(populated, "0.4.1")

        assertTrue("setup_wizard_seen" !in json)
        assertTrue("wordset_defaults_policy" !in json)
    }

    @Test
    fun `an absent key keeps the current value`() {
        val json =
            """{"ankiMinerAndroidSettings":1,"appVersion":"0.4.1","schemaVersion":2,""" +
                """"settings":{"theme_mode":"light"}}"""

        val applied = with(SettingsBackupCodec) { parse(json).applyTo(populated) }

        assertEquals(ThemeMode.LIGHT, applied.settings.theme)
        assertEquals("Mining", applied.settings.deckName)
        assertEquals("mined", applied.settings.tags)
        assertEquals(1, applied.appliedCount)
    }

    @Test
    fun `blank tags survive a portable backup round trip`() {
        val noTags = populated.copy(tags = "")

        val applied =
            with(SettingsBackupCodec) {
                parse(SettingsBackupCodec.encode(noTags, "0.4.1")).applyTo(AppSettings())
            }

        assertEquals("", applied.settings.tags)
    }

    @Test
    fun `current backup clears every nullable and collection field on a populated destination`() {
        val cleared = AppSettings(enabledWordsets = emptyList())

        val applied =
            with(SettingsBackupCodec) {
                parse(SettingsBackupCodec.encode(cleared, "0.5.0")).applyTo(populated)
            }

        assertEquals(cleared.copy(setupWizardSeen = true), applied.settings)
        assertEquals(SettingsBackupCodec.portableKeyNames.size, applied.appliedCount)
        assertEquals(emptyList<String>(), applied.rejectedKeys)
        assertEquals(emptyList<String>(), applied.ignoredKeys)
    }

    @Test
    fun `an unknown key is ignored, not fatal`() {
        val json =
            """{"ankiMinerAndroidSettings":1,"appVersion":"9.9.9","schemaVersion":99,""" +
                """"settings":{"theme_mode":"light","invented_future_key":true}}"""

        val applied = with(SettingsBackupCodec) { parse(json).applyTo(AppSettings()) }

        assertEquals(listOf("invented_future_key"), applied.ignoredKeys)
        assertEquals(ThemeMode.LIGHT, applied.settings.theme)
    }

    @Test
    fun `a value of the wrong JSON type is rejected and the current value survives`() {
        val json =
            """{"ankiMinerAndroidSettings":1,"appVersion":"0.4.1","schemaVersion":2,""" +
                """"settings":{"max_parallel_workers":"four"}}"""

        val applied = with(SettingsBackupCodec) { parse(json).applyTo(populated) }

        assertEquals(listOf("max_parallel_workers"), applied.rejectedKeys)
        assertEquals(4, applied.settings.maxParallelWorkers)
    }

    @Test
    fun `a value the validator refuses is quarantined, not thrown`() {
        val json =
            """{"ankiMinerAndroidSettings":1,"appVersion":"0.4.1","schemaVersion":2,""" +
                """"settings":{"max_parallel_workers":9999}}"""

        val applied = with(SettingsBackupCodec) { parse(json).applyTo(populated) }

        assertEquals(listOf("max_parallel_workers"), applied.rejectedKeys)
        assertEquals(4, applied.settings.maxParallelWorkers)
    }

    @Test
    fun `a file without the marker is not a backup`() {
        val failure =
            runCatching { SettingsBackupCodec.parse("""{"settings":{"theme_mode":"light"}}""") }
                .exceptionOrNull()

        assertEquals(
            SettingsBackupFailure.NOT_A_BACKUP,
            (failure as SettingsBackupException).reason,
        )
    }

    @Test
    fun `malformed JSON is reported as malformed`() {
        val failure = runCatching { SettingsBackupCodec.parse("{not json") }.exceptionOrNull()

        assertEquals(
            SettingsBackupFailure.MALFORMED,
            (failure as SettingsBackupException).reason,
        )
    }

    @Test
    fun `the codec key table matches the persisted key registry`() {
        val expected =
            DataStoreAppSettingsRepository.persistedPreferenceKeyNames -
                SettingsBackupCodec.NON_PORTABLE_KEY_NAMES

        assertEquals(expected, SettingsBackupCodec.portableKeyNames)
        assertTrue("use_sentence_length" !in SettingsBackupCodec.portableKeyNames)
    }

    @Test
    fun `a backup with resources is written as format 5`() {
        val json = SettingsBackupCodec.encode(populated, "0.7.0", ResourceManagerState())

        assertTrue(json, "\"ankiMinerAndroidSettings\" : 5" in json)
    }

    @Test
    fun `the mining language travels and the parked languages stay on this device`() {
        val hebrew =
            populated.copy(
                language = "he",
                fieldMap = mapOf("word" to "Word", "transliteration" to "Translit"),
                languageStash = mapOf("ja" to mapOf("deck_name" to "Japanese")),
            )
        val json = SettingsBackupCodec.encode(hebrew, "0.8.0", ResourceManagerState())

        val applied =
            with(SettingsBackupCodec) {
                parse(json).applyTo(AppSettings(), ResourceManagerState(), knownLanguages = setOf("ja", "he"))
            }

        assertTrue(json, "language_stash" !in json)
        assertEquals("he", applied.settings.language)
        assertEquals(hebrew.fieldMap, applied.settings.fieldMap)
        assertEquals(emptyMap<String, Map<String, Any?>>(), applied.settings.languageStash)
        assertEquals(null, applied.unknownLanguage)
    }

    @Test
    fun `an import never replaces this device's parked languages`() {
        val local = AppSettings(languageStash = mapOf("he" to mapOf("deck_name" to "Hebrew")))
        val json = SettingsBackupCodec.encode(populated, "0.8.0", ResourceManagerState())

        val applied = with(SettingsBackupCodec) { parse(json).applyTo(local, ResourceManagerState()) }

        assertEquals(local.languageStash, applied.settings.languageStash)
    }

    @Test
    fun `a language this build cannot mine keeps the current one and its settings`() {
        val json =
            """{"ankiMinerAndroidSettings":5,"appVersion":"9.9.9","schemaVersion":3,""" +
                """"settings":{"mining_language":"zh","deck_name":"Chinese","dictionary_sources_v1":null,""" +
                """"frequency_sources_v1":null,"pitch_sources_v1":null,"audio_packs_v1":null},""" +
                """"resourceChains":{"dictionary_sources_v1":[],"frequency_sources_v1":[],""" +
                """"pitch_sources_v1":[],"audio_packs_v1":[]}}"""
        val current = AppSettings(language = "he")

        val applied =
            with(SettingsBackupCodec) {
                parse(json).applyTo(current, ResourceManagerState(), knownLanguages = setOf("ja", "he"))
            }

        assertEquals("he", applied.settings.language)
        assertEquals("zh", applied.unknownLanguage)
        assertEquals(null, applied.settings.deckName)
        assertEquals(
            listOf(
                "mining_language",
                "deck_name",
                "dictionary_sources_v1",
                "frequency_sources_v1",
                "pitch_sources_v1",
                "audio_packs_v1",
            ),
            applied.rejectedKeys,
        )
    }

    @Test
    fun `a rejected language's card fields never land in the current language`() {
        val chinese =
            AppSettings(
                language = "zh",
                deckName = "Chinese",
                noteType = "Chinese Mining",
                fieldMap = mapOf("word" to "Hanzi", "expression_pinyin" to "Pinyin"),
                cardTypeMarkerField = "IsClick",
                theme = ThemeMode.DARK,
            )
        val hebrew =
            AppSettings(
                language = "he",
                deckName = "Hebrew",
                fieldMap = mapOf("word" to "Word", "transliteration" to "Translit"),
            )
        val json = SettingsBackupCodec.encode(chinese, "9.9.9", ResourceManagerState())

        val applied =
            with(SettingsBackupCodec) {
                parse(json).applyTo(hebrew, ResourceManagerState(), knownLanguages = setOf("ja", "he"))
            }

        assertEquals("he", applied.settings.language)
        assertEquals("Hebrew", applied.settings.deckName)
        assertEquals(hebrew.fieldMap, applied.settings.fieldMap)
        assertEquals(null, applied.settings.cardTypeMarkerField)
        assertEquals(ThemeMode.DARK, applied.settings.theme)
        assertEquals("zh", applied.unknownLanguage)
        assertEquals(
            setOf("mining_language") + LanguageScope.PREFERENCE_NAMES,
            applied.rejectedKeys.toSet(),
        )
    }

    @Test
    fun `a malformed language code is reported the same way`() {
        val json =
            """{"ankiMinerAndroidSettings":2,"appVersion":"9.9.9","schemaVersion":3,""" +
                """"settings":{"mining_language":"Klingon"}}"""

        val applied = with(SettingsBackupCodec) { parse(json).applyTo(AppSettings()) }

        assertEquals("ja", applied.settings.language)
        assertEquals("Klingon", applied.unknownLanguage)
    }

    @Test
    fun `a file from before languages restores as Japanese`() {
        // Only the Japanese-only v1.x builds wrote a file without a mining language (desktop 4bc5ec214).
        val json =
            """{"ankiMinerAndroidSettings":2,"appVersion":"0.5.0","schemaVersion":2,""" +
                """"settings":{"deck_name":"Mining"}}"""
        val parsed = SettingsBackupCodec.parse(json)

        val applied = with(SettingsBackupCodec) { parsed.applyTo(AppSettings(language = "he")) }

        assertEquals("ja", parsed.miningLanguage)
        assertEquals("ja", applied.settings.language)
        assertEquals("Mining", applied.settings.deckName)
        assertEquals(null, applied.unknownLanguage)
        // The language was set for the file, not read from it.
        assertEquals(1, applied.appliedCount)
        assertEquals(emptyList<String>(), applied.rejectedKeys)
    }

    @Test
    fun `a v3 backup with the length toggle absent imports its caps as zero`() {
        val applied = applyPinEraBackup(toggle = "null")

        assertEquals(0.0, applied.settings.maxSentenceDurationSeconds)
        assertEquals(0, applied.settings.maxSentenceCharacters)
        assertEquals(emptyList<String>(), applied.ignoredKeys)
        assertEquals(emptyList<String>(), applied.rejectedKeys)
    }

    @Test
    fun `a v3 backup with the length toggle off imports its caps as zero`() {
        val applied = applyPinEraBackup(toggle = "false")

        assertEquals(0.0, applied.settings.maxSentenceDurationSeconds)
        assertEquals(0, applied.settings.maxSentenceCharacters)
    }

    @Test
    fun `a v3 backup with the length toggle on keeps its caps`() {
        val applied = applyPinEraBackup(toggle = "true")

        assertEquals(12.0, applied.settings.maxSentenceDurationSeconds)
        assertEquals(80, applied.settings.maxSentenceCharacters)
        assertEquals(emptyList<String>(), applied.ignoredKeys)
    }

    @Test
    fun `a v2 backup folds the length toggle the same way`() {
        val json =
            """{"ankiMinerAndroidSettings":2,"appVersion":"0.5.0","schemaVersion":2,""" +
                """"settings":{"use_sentence_length":false,"max_sentence_duration_seconds":12.0,""" +
                """"max_sentence_characters":80}}"""

        val applied = with(SettingsBackupCodec) { parse(json).applyTo(AppSettings()) }

        assertEquals(0.0, applied.settings.maxSentenceDurationSeconds)
        assertEquals(0, applied.settings.maxSentenceCharacters)
    }

    @Test
    fun `a pin-era file silent on the length toggle applies its caps as written`() {
        // An absent key keeps the current value, and the current store has no toggle any more.
        val json =
            """{"ankiMinerAndroidSettings":2,"appVersion":"0.5.0","schemaVersion":2,""" +
                """"settings":{"max_sentence_duration_seconds":12.0}}"""

        val applied = with(SettingsBackupCodec) { parse(json).applyTo(AppSettings()) }

        assertEquals(12.0, applied.settings.maxSentenceDurationSeconds)
    }

    @Test
    fun `a format 4 backup has no length toggle to honour`() {
        val json =
            """{"ankiMinerAndroidSettings":4,"appVersion":"0.7.0","schemaVersion":3,""" +
                """"settings":{"use_sentence_length":false,"max_sentence_duration_seconds":12.0,""" +
                """"dictionary_sources_v1":null,"frequency_sources_v1":null,""" +
                """"pitch_sources_v1":null,"audio_packs_v1":null},""" +
                """"resourceChains":{"dictionary_sources_v1":[],"frequency_sources_v1":[],""" +
                """"pitch_sources_v1":[],"audio_packs_v1":[]}}"""

        val applied =
            with(SettingsBackupCodec) { parse(json).applyTo(AppSettings(), ResourceManagerState()) }

        assertEquals(12.0, applied.settings.maxSentenceDurationSeconds)
        assertEquals(listOf("use_sentence_length"), applied.ignoredKeys)
    }

    @Test
    fun `a v5 backup carrying the retired jisho key imports without a notice`() {
        listOf("true", "false", "null").forEach { stored ->
            val json =
                """{"ankiMinerAndroidSettings":5,"appVersion":"1.1.0","schemaVersion":3,""" +
                    """"settings":{"jisho_enabled":$stored,"deck_name":"Mining","mining_language":"ja",""" +
                    """"dictionary_sources_v1":null,"frequency_sources_v1":null,""" +
                    """"pitch_sources_v1":null,"audio_packs_v1":null},""" +
                    """"resourceChains":{"dictionary_sources_v1":[],"frequency_sources_v1":[],""" +
                    """"pitch_sources_v1":[],"audio_packs_v1":[]}}"""

            val applied =
                with(SettingsBackupCodec) { parse(json).applyTo(AppSettings(), ResourceManagerState()) }

            assertEquals(stored, emptyList<String>(), applied.ignoredKeys)
            assertEquals(stored, emptyList<String>(), applied.rejectedKeys)
            assertEquals(stored, "Mining", applied.settings.deckName)
        }
    }

    @Test
    fun `a v5 backup from before the v3_8 settings leaves them at their defaults`() {
        // No fps, height or format: the animated size reads Balanced (desktop's 20 fps, 720 px)
        // and the format keeps the device's own choice; dictionary updates stay on.
        val json =
            """{"ankiMinerAndroidSettings":5,"appVersion":"1.1.0","schemaVersion":3,""" +
                """"settings":{"screenshot_animated_enabled":true,"screenshot_animated_quality":30,""" +
                """"mining_language":"ja","dictionary_sources_v1":null,"frequency_sources_v1":null,""" +
                """"pitch_sources_v1":null,"audio_packs_v1":null},""" +
                """"resourceChains":{"dictionary_sources_v1":[],"frequency_sources_v1":[],""" +
                """"pitch_sources_v1":[],"audio_packs_v1":[]}}"""

        val applied = with(SettingsBackupCodec) { parse(json).applyTo(AppSettings(), ResourceManagerState()) }

        assertEquals(emptyList<String>(), applied.ignoredKeys)
        assertEquals(emptyList<String>(), applied.rejectedKeys)
        assertTrue(applied.settings.animatedScreenshotsEnabled)
        assertEquals(null, applied.settings.animatedScreenshotFps)
        assertEquals(null, applied.settings.animatedScreenshotHeight)
        assertEquals(null, applied.settings.animatedScreenshotFormat)
        assertTrue(applied.settings.autoUpdateDictionaries)
    }

    @Test
    fun `a non-positive animated size in a backup is rejected, not applied`() {
        val json =
            """{"ankiMinerAndroidSettings":2,"appVersion":"9.9.9","schemaVersion":3,""" +
                """"settings":{"screenshot_animated_fps":0,"screenshot_animated_height":480}}"""

        val applied = with(SettingsBackupCodec) { parse(json).applyTo(AppSettings()) }

        assertEquals(listOf("screenshot_animated_fps"), applied.rejectedKeys)
        assertEquals(null, applied.settings.animatedScreenshotFps)
        assertEquals(480, applied.settings.animatedScreenshotHeight)
    }

    @Test
    fun `a backup never carries the retired jisho key`() {
        val json = SettingsBackupCodec.encode(populated, "1.2.0", ResourceManagerState())

        assertTrue(json, "jisho_enabled" !in json)
        assertTrue("jisho_enabled" !in SettingsBackupCodec.portableKeyNames)
    }

    @Test
    fun `a pre-upgrade backup keeps desktop v3_8_0's defaults, into an upgraded store or a fresh one`() {
        // v2.0.0 wrote format 5 at schema 3, every portable key present and null where unset.
        val json = formatFiveBackup(schemaVersion = 3, settings = """"mining_language":"ja",$unsetFlipped""")

        listOf(populated, AppSettings()).forEach { current ->
            val applied = with(SettingsBackupCodec) { parse(json).applyTo(current, ResourceManagerState()) }

            assertPreUpgradeDefaults(applied.settings, cleanupPinnedOff = true)
            assertEquals(current.knownFromReviewedCards, applied.settings.knownFromReviewedCards)
            assertEquals(emptyList<String>(), applied.rejectedKeys)
            assertEquals(emptyList<String>(), applied.ignoredKeys)
            // The language, the five unset settings and the four chains; the four switches the file
            // predates are set without counting as loaded from it.
            assertEquals(10, applied.appliedCount)
        }
    }

    @Test
    fun `a v1_0_0 backup takes the same defaults into a fresh install`() {
        // v1.0.0 wrote format 3 at schema 2, with no mining language and the length toggle. It had
        // no strict card order setting, so its export never carries that key.
        val json =
            """{"ankiMinerAndroidSettings":3,"appVersion":"1.0.0","schemaVersion":2,""" +
                """"settings":{"use_sentence_length":null,"audio_bitrate_kbps":null,"bold_target":null,""" +
                """"use_subtitle_regex_filter":null,"subtitle_regex_filter":null,"deck_name":"Mining",""" +
                """"dictionary_sources_v1":null,"frequency_sources_v1":null,""" +
                """"pitch_sources_v1":null,"audio_packs_v1":null},""" +
                """"resourceChains":{"dictionary_sources_v1":[],"frequency_sources_v1":[],""" +
                """"pitch_sources_v1":[],"audio_packs_v1":[]}}"""

        val applied = with(SettingsBackupCodec) { parse(json).applyTo(AppSettings(), ResourceManagerState()) }

        assertPreUpgradeDefaults(applied.settings, cleanupPinnedOff = true)
        // Off, as the store migration leaves a 1.0.0 install; a fresh install's null would mean on.
        assertEquals(false, applied.settings.strictCardOrder)
        assertEquals("Mining", applied.settings.deckName)
        assertEquals(null, applied.settings.knownFromReviewedCards)
        // Only the keys from the file count as loaded: the deck, the four unset settings, the chains.
        assertEquals(9, applied.appliedCount)
    }

    @Test
    fun `a backup without a schema version is a pre-upgrade one`() {
        val json =
            """{"ankiMinerAndroidSettings":2,"appVersion":"0.5.0",""" +
                """"settings":{"audio_bitrate_kbps":null,"theme_mode":"light"}}"""

        val applied = with(SettingsBackupCodec) { parse(json).applyTo(populated) }

        assertEquals(192, applied.settings.audioBitrateKbps)
        assertEquals(false, applied.settings.pickBestSentence)
        assertEquals(false, applied.settings.normalizeAudioLoudness)
        // No export before v2.0.0 has strict order, so the missing key means unset: off.
        assertEquals(false, applied.settings.strictCardOrder)
        // Absent from the file, so the current values stay.
        assertEquals(populated.boldTargetInSentence, applied.settings.boldTargetInSentence)
        assertEquals(populated.subtitleRegexFilter, applied.settings.subtitleRegexFilter)
        assertEquals(2, applied.appliedCount)
    }

    @Test
    fun `pre-upgrade cleanup is kept off only for a file in ja, zh or yue`() {
        mapOf("ja" to false, "zh" to false, "yue" to false, "de" to null).forEach { (language, expected) ->
            val json =
                formatFiveBackup(schemaVersion = 3, settings = """"mining_language":"$language",$unsetFlipped""")

            val applied =
                with(SettingsBackupCodec) {
                    parse(json).applyTo(
                        AppSettings(),
                        ResourceManagerState(),
                        knownLanguages = setOf("ja", "zh", "yue", "de"),
                    )
                }

            assertEquals(language, language, applied.settings.language)
            assertEquals(language, expected, applied.settings.useSubtitleRegexFilter)
            assertEquals(language, null, applied.settings.subtitleRegexFilter)
            assertEquals(language, 192, applied.settings.audioBitrateKbps)
        }
    }

    @Test
    fun `a pre-upgrade file in a refused language leaves the current cleanup alone`() {
        val json = formatFiveBackup(schemaVersion = 3, settings = """"mining_language":"zh",$unsetFlipped""")
        val current = AppSettings(subtitleRegexFilter = "x+", useSubtitleRegexFilter = true)

        val applied =
            with(SettingsBackupCodec) {
                parse(json).applyTo(current, ResourceManagerState(), knownLanguages = setOf("ja"))
            }

        assertEquals("ja", applied.settings.language)
        assertEquals(true, applied.settings.useSubtitleRegexFilter)
        assertEquals("x+", applied.settings.subtitleRegexFilter)
        // The global settings still arrive.
        assertEquals(192, applied.settings.audioBitrateKbps)
    }

    @Test
    fun `a file from before the minimum rank clears it instead of inverting the band`() {
        val json =
            formatFiveBackup(schemaVersion = 3, settings = """"mining_language":"ja","max_frequency_rank":5000,""")
        val current = AppSettings(minFrequencyRank = 10_000)

        val applied = with(SettingsBackupCodec) { parse(json).applyTo(current, ResourceManagerState()) }

        assertEquals(null, applied.settings.minFrequencyRank)
        assertEquals(5_000, applied.settings.maxFrequencyRank)
        assertEquals(emptyList<String>(), applied.rejectedKeys)
        // The language, the maximum and the four chains; the cleared minimum was not in the file.
        assertEquals(6, applied.appliedCount)
    }

    @Test
    fun `a file from before the minimum rank in a refused language leaves the current band alone`() {
        val json =
            formatFiveBackup(schemaVersion = 3, settings = """"mining_language":"zh","max_frequency_rank":5000,""")
        val current = AppSettings(minFrequencyRank = 10_000, maxFrequencyRank = 20_000)

        val applied =
            with(SettingsBackupCodec) {
                parse(json).applyTo(current, ResourceManagerState(), knownLanguages = setOf("ja"))
            }

        assertEquals(10_000, applied.settings.minFrequencyRank)
        assertEquals(20_000, applied.settings.maxFrequencyRank)
    }

    @Test
    fun `a schema 4 backup's nulls clear and the switches it lacks keep their current value`() {
        val json = formatFiveBackup(schemaVersion = 4, settings = """"mining_language":"ja",$unsetFlipped""")

        val applied = with(SettingsBackupCodec) { parse(json).applyTo(populated, ResourceManagerState()) }

        assertEquals(null, applied.settings.audioBitrateKbps)
        assertEquals(null, applied.settings.boldTargetInSentence)
        assertEquals(null, applied.settings.strictCardOrder)
        assertEquals(null, applied.settings.useSubtitleRegexFilter)
        assertEquals(null, applied.settings.subtitleRegexFilter)
        assertEquals(populated.pickBestSentence, applied.settings.pickBestSentence)
        assertEquals(populated.skipOpeningEnding, applied.settings.skipOpeningEnding)
        assertEquals(populated.normalizeAudioLoudness, applied.settings.normalizeAudioLoudness)
        assertEquals(populated.cropMangaToText, applied.settings.cropMangaToText)
    }

    @Test
    fun `a backup from before the suspended and counter switches keeps their current values`() {
        // v2.1.x wrote format 5 at schema 4 without either key; a file that lacks a key keeps it.
        val json = formatFiveBackup(schemaVersion = 4, settings = """"mining_language":"ja",""")

        listOf(populated, AppSettings(ignoreSuspendedCards = false, mineNumberCounters = false)).forEach { current ->
            val applied = with(SettingsBackupCodec) { parse(json).applyTo(current, ResourceManagerState()) }

            assertEquals(current.ignoreSuspendedCards, applied.settings.ignoreSuspendedCards)
            assertEquals(current.mineNumberCounters, applied.settings.mineNumberCounters)
        }
        // A new backup carries both, null when unset, and they apply over the current values.
        val cleared =
            with(SettingsBackupCodec) {
                parse(SettingsBackupCodec.encode(AppSettings(), "2.2.0", ResourceManagerState()))
                    .applyTo(populated, ResourceManagerState())
            }
        assertEquals(null, cleared.settings.ignoreSuspendedCards)
        assertEquals(null, cleared.settings.mineNumberCounters)
    }

    @Test
    fun `a backup from before the Grammar switches keeps their current values`() {
        // v2.2.x wrote format 5 at schema 4 without these keys; a file that lacks a key keeps it.
        val json = formatFiveBackup(schemaVersion = 4, settings = """"mining_language":"ja",""")
        val flipped =
            AppSettings(
                mineGrammarPoints = true,
                mineInterjections = false,
                mineTeAuxiliaries = true,
            )

        listOf(populated, flipped).forEach { current ->
            val applied = with(SettingsBackupCodec) { parse(json).applyTo(current, ResourceManagerState()) }

            assertEquals(current.mineGrammarPoints, applied.settings.mineGrammarPoints)
            assertEquals(current.mineInterjections, applied.settings.mineInterjections)
            assertEquals(current.mineTeAuxiliaries, applied.settings.mineTeAuxiliaries)
        }
        // A new backup carries all four, null when unset, and they apply over the current values.
        val cleared =
            with(SettingsBackupCodec) {
                parse(SettingsBackupCodec.encode(AppSettings(), "2.3.0", ResourceManagerState()))
                    .applyTo(populated, ResourceManagerState())
            }
        assertEquals(null, cleared.settings.mineGrammarPoints)
        assertEquals(null, cleared.settings.mineInterjections)
        assertEquals(null, cleared.settings.mineTeAuxiliaries)
    }

    @Test
    fun `a backup from before i+2 and i+3 restores its sentence rule as i+1`() {
        val json =
            formatFiveBackup(
                schemaVersion = 4,
                settings = """"mining_language":"ja","deduplicate_sentences":false,"use_i_plus_one":true,""",
            )

        val applied = with(SettingsBackupCodec) { parse(json).applyTo(populated, ResourceManagerState()) }

        assertEquals(true, applied.settings.useIPlusOneFilter)
        assertEquals(null, applied.settings.sentenceRuleMaxUnknown)
        assertEquals(emptyList<String>(), applied.rejectedKeys)
        // The language, the two rule switches and the four chains; the N was set for the file.
        assertEquals(7, applied.appliedCount)
        // A file that says nothing about the rule leaves this device's whole rule alone.
        val silent = formatFiveBackup(schemaVersion = 4, settings = """"mining_language":"ja",""")
        val kept = with(SettingsBackupCodec) { parse(silent).applyTo(populated, ResourceManagerState()) }
        assertEquals(true, kept.settings.useIPlusOneFilter)
        assertEquals(3, kept.settings.sentenceRuleMaxUnknown)
    }

    @Test
    fun `a sentence rule outside i+1 to i+3 is rejected, not applied`() {
        listOf(0, 4).forEach { outside ->
            val json =
                """{"ankiMinerAndroidSettings":2,"appVersion":"9.9.9","schemaVersion":4,""" +
                    """"settings":{"use_i_plus_one":true,"sentence_rule_max_unknown":$outside}}"""

            val applied = with(SettingsBackupCodec) { parse(json).applyTo(AppSettings()) }

            assertEquals(listOf("sentence_rule_max_unknown"), applied.rejectedKeys)
            assertEquals(true, applied.settings.useIPlusOneFilter)
            assertEquals(null, applied.settings.sentenceRuleMaxUnknown)
        }
    }

    @Test
    fun `a new backup is written at schema 4`() {
        val json = SettingsBackupCodec.encode(AppSettings(), "2.1.0", ResourceManagerState())

        assertTrue(json, "\"schemaVersion\" : 4" in json)
        assertTrue(json, "\"ankiMinerAndroidSettings\" : 5" in json)
    }

    private fun assertPreUpgradeDefaults(
        settings: AppSettings,
        cleanupPinnedOff: Boolean,
    ) {
        assertEquals(192, settings.audioBitrateKbps)
        assertEquals(false, settings.boldTargetInSentence)
        assertEquals(false, settings.strictCardOrder)
        assertEquals(if (cleanupPinnedOff) false else null, settings.useSubtitleRegexFilter)
        assertEquals(null, settings.subtitleRegexFilter)
        assertEquals(false, settings.pickBestSentence)
        assertEquals(false, settings.skipOpeningEnding)
        assertEquals(false, settings.normalizeAudioLoudness)
        assertEquals(false, settings.cropMangaToText)
    }

    private fun formatFiveBackup(
        schemaVersion: Int,
        settings: String,
    ): String =
        """{"ankiMinerAndroidSettings":5,"appVersion":"2.0.0","schemaVersion":$schemaVersion,""" +
            """"settings":{$settings"dictionary_sources_v1":null,"frequency_sources_v1":null,""" +
            """"pitch_sources_v1":null,"audio_packs_v1":null},""" +
            """"resourceChains":{"dictionary_sources_v1":[],"frequency_sources_v1":[],""" +
            """"pitch_sources_v1":[],"audio_packs_v1":[]}}"""

    /** Every setting whose default the re-pin flipped, unset, as an older app exported it. */
    private val unsetFlipped =
        """"audio_bitrate_kbps":null,"bold_target":null,"strict_card_order":null,""" +
            """"use_subtitle_regex_filter":null,"subtitle_regex_filter":null,"""

    /** A format-3 export as the pin-era app wrote it: every portable key present, null when unset. */
    private fun applyPinEraBackup(toggle: String): AppliedSettingsBackup {
        val json =
            """{"ankiMinerAndroidSettings":3,"appVersion":"0.6.0","schemaVersion":2,""" +
                """"settings":{"use_sentence_length":$toggle,""" +
                """"max_sentence_duration_seconds":12.0,"max_sentence_characters":80,""" +
                """"dictionary_sources_v1":null,"frequency_sources_v1":null,""" +
                """"pitch_sources_v1":null,"audio_packs_v1":null},""" +
                """"resourceChains":{"dictionary_sources_v1":[],"frequency_sources_v1":[],""" +
                """"pitch_sources_v1":[],"audio_packs_v1":[]}}"""
        return with(SettingsBackupCodec) {
            parse(json).applyTo(AppSettings(), ResourceManagerState())
        }
    }

    @Test
    fun `portable chains follow semantic content across slot and filename changes`() {
        val sourceInventory =
            ResourceManagerState(
                dictionaries =
                    listOf(
                        dictionary("dictionary", "Shared title", entries = 10),
                        dictionary("dictionary-2", "Shared title", entries = 20),
                    ),
                frequencySources =
                    listOf(frequency("legacy-frequency", "old-frequency-name", entries = 30)),
                pitchSources =
                    listOf(pitch("legacy-pitch", "old-pitch-name", entries = 40)),
            )
        val restoredInventory =
            ResourceManagerState(
                dictionaries =
                    listOf(
                        dictionary("dictionary", "Shared title", entries = 20),
                        dictionary("dictionary-2", "Shared title", entries = 10),
                    ),
                frequencySources =
                    listOf(frequency("renamed-frequency", "new-frequency-name", entries = 30)),
                pitchSources =
                    listOf(pitch("renamed-pitch", "new-pitch-name", entries = 40)),
            )
        val source =
            AppSettings(
                dictionarySources =
                    listOf(
                        ResourceChainSelection("dictionary-2", enabled = true),
                        ResourceChainSelection("dictionary", enabled = false),
                    ),
                frequencySources =
                    listOf(ResourceChainSelection("legacy-frequency", enabled = false)),
                pitchSources = listOf(ResourceChainSelection("legacy-pitch", enabled = true)),
            )

        val applied =
            with(SettingsBackupCodec) {
                parse(encode(source, "0.5.0", sourceInventory))
                    .applyTo(AppSettings(), restoredInventory)
            }.settings

        assertEquals(
            listOf(
                ResourceChainSelection("dictionary", enabled = true),
                ResourceChainSelection("dictionary-2", enabled = false),
            ),
            applied.dictionarySources,
        )
        assertEquals(
            listOf(ResourceChainSelection("renamed-frequency", enabled = false)),
            applied.frequencySources,
        )
        assertEquals(
            listOf(ResourceChainSelection("renamed-pitch", enabled = true)),
            applied.pitchSources,
        )
    }

    @Test
    fun `an imported chain resolves only against its own language's slots`() {
        // zh and vi lists of one shape share a match key; a ja dictionary must not join a zh chain.
        val inventory =
            ResourceManagerState(
                dictionaries = listOf(dictionary("jitendex", "Jitendex", entries = 10)),
                frequencySources =
                    listOf(
                        frequency("opensubtitles-zh-word", "OpenSubtitles zh", entries = 50_000, language = "zh"),
                        frequency("opensubtitles-vi-word", "OpenSubtitles vi", entries = 50_000, language = "vi"),
                    ),
            )
        val chinese =
            AppSettings(
                language = "zh",
                frequencySources = listOf(ResourceChainSelection("opensubtitles-zh-word", enabled = true)),
            )

        val applied =
            with(SettingsBackupCodec) {
                parse(encode(chinese, "0.9.0", inventory))
                    .applyTo(chinese, inventory, knownLanguages = setOf("ja", "zh", "vi"))
            }.settings

        assertEquals(
            listOf(ResourceChainSelection("opensubtitles-zh-word", enabled = true)),
            applied.frequencySources,
        )
        assertEquals(emptyList<ResourceChainSelection>(), applied.dictionarySources)
    }

    @Test
    fun `ambiguous portable resource identities are left visible and disabled`() {
        val sourceInventory =
            ResourceManagerState(
                dictionaries =
                    listOf(
                        dictionary("dictionary", "Shared title", entries = 10),
                        dictionary("dictionary-2", "Shared title", entries = 10),
                    ),
            )
        val restoredInventory =
            ResourceManagerState(
                dictionaries =
                    listOf(
                        dictionary("dictionary", "Shared title", entries = 10),
                        dictionary("dictionary-2", "Shared title", entries = 10),
                    ),
            )
        val source =
            AppSettings(
                dictionarySources =
                    listOf(
                        ResourceChainSelection("dictionary-2", enabled = true),
                        ResourceChainSelection("dictionary", enabled = false),
                    ),
            )

        val applied =
            with(SettingsBackupCodec) {
                parse(encode(source, "0.5.0", sourceInventory))
                    .applyTo(AppSettings(), restoredInventory)
            }.settings

        assertEquals(
            listOf(
                ResourceChainSelection("dictionary", enabled = false),
                ResourceChainSelection("dictionary-2", enabled = false),
            ),
            applied.dictionarySources,
        )
    }

    @Test
    fun `a slot hint never takes the slot a later entry matches by content`() {
        // Equal titles share a derived slot id, so the only one installed here took the base slot.
        val sourceInventory =
            ResourceManagerState(
                dictionaries =
                    listOf(
                        dictionary("dictionary", "Shared title", entries = 10),
                        dictionary("dictionary-2", "Shared title", entries = 20),
                    ),
            )
        val restoredInventory =
            ResourceManagerState(
                dictionaries = listOf(dictionary("dictionary", "Shared title", entries = 20)),
            )
        val source =
            AppSettings(
                dictionarySources =
                    listOf(
                        ResourceChainSelection("dictionary", enabled = true),
                        ResourceChainSelection("dictionary-2", enabled = true),
                    ),
            )

        val applied =
            with(SettingsBackupCodec) {
                parse(encode(source, "2.3.0", sourceInventory))
                    .applyTo(AppSettings(), restoredInventory)
            }.settings

        assertEquals(
            listOf(ResourceChainSelection("dictionary", enabled = true)),
            applied.dictionarySources,
        )
    }

    @Test
    fun `a resource updated in its slot since the export keeps its state`() {
        // An update rebuilds the slot in place: same id, new title, revision and entry count.
        val sourceInventory =
            ResourceManagerState(
                dictionaries =
                    listOf(
                        dictionary("jitendex", "Jitendex [2026-07-09]", entries = 433_885),
                        dictionary("other", "Other [1]", entries = 10),
                    ),
                frequencySources = listOf(frequency("jpdb", "JPDB", entries = 30)),
                pitchSources = listOf(pitch("kanjium", "Kanjium", entries = 40)),
            )
        val updatedInventory =
            ResourceManagerState(
                dictionaries =
                    listOf(
                        dictionary("jitendex", "Jitendex [2026-10-03]", entries = 436_555, revision = "new"),
                        dictionary("other", "Other [2]", entries = 11, revision = "new"),
                    ),
                frequencySources = listOf(frequency("jpdb", "JPDB", entries = 31)),
                pitchSources = listOf(pitch("kanjium", "Kanjium", entries = 41)),
            )
        val source =
            AppSettings(
                dictionarySources =
                    listOf(
                        ResourceChainSelection("other", enabled = false),
                        ResourceChainSelection("jitendex", enabled = true),
                    ),
                frequencySources = listOf(ResourceChainSelection("jpdb", enabled = true)),
                pitchSources = listOf(ResourceChainSelection("kanjium", enabled = true)),
            )

        val applied =
            with(SettingsBackupCodec) {
                parse(encode(source, "2.3.0", sourceInventory))
                    .applyTo(AppSettings(), updatedInventory)
            }.settings

        assertEquals(source.dictionarySources, applied.dictionarySources)
        assertEquals(source.frequencySources, applied.frequencySources)
        assertEquals(source.pitchSources, applied.pitchSources)
    }

    private fun dictionary(
        id: String,
        title: String,
        entries: Long,
        revision: String = "same-revision",
    ) =
        InstalledDictionary(
            slotId = id,
            occupied = true,
            valid = true,
            sourceName = title,
            sourceRevision = revision,
            format = "yomitan",
            entryCount = entries,
            schemaOk = true,
            embeddedAttribution = emptyMap(),
            catalogResourceId = null,
            attribution = emptyList(),
            rebuildSourcePath = null,
        )

    private fun frequency(
        id: String,
        name: String,
        entries: Long,
        language: String = LanguageScope.JAPANESE,
    ) =
        InstalledFrequencySource(
            sourceId = id,
            sourceName = name,
            format = "yomitan",
            entryCount = entries,
            schemaOk = true,
            schemaVersion = 1,
            isCategorical = false,
            rebuildSourcePath = null,
            language = language,
        )

    private fun pitch(
        id: String,
        name: String,
        entries: Long,
    ) =
        InstalledPitchSource(
            sourceId = id,
            sourceName = name,
            sourceRevision = "same-revision",
            format = "yomitan",
            entryCount = entries,
            schemaOk = true,
            schemaVersion = 1,
            rebuildSourcePath = null,
        )
}
