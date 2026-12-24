package com.ankiminer.android.data.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.ankiminer.android.anki.provider.AnkiCancellation
import com.ankiminer.android.anki.provider.AnkiFieldKeys
import com.ankiminer.android.anki.provider.AnkiProviderReadService
import com.ankiminer.android.anki.provider.AnkiRunStateRegistry
import com.ankiminer.android.anki.provider.FakeAnkiProviderGateway
import com.ankiminer.android.anki.provider.FakeProviderCursor
import com.ankiminer.android.anki.provider.NoteTypeSetupStatus
import com.ankiminer.android.anki.provider.ProviderEndpoint
import com.ankiminer.android.anki.provider.modelRow
import com.ankiminer.android.anki.provider.templateRow
import com.ankiminer.android.engine.BridgeJsonValue
import com.ankiminer.android.ui.settings.SettingsResetAction
import com.ankiminer.android.ui.settings.SettingsResetConfirmationState
import com.ankiminer.android.ui.settings.confirmDispatching
import com.ankiminer.android.ui.settings.dispatchConfirmedSettingsReset
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class AppSettingsRepositoryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `a fresh store defaults sentence deduplication off and emits it to the engine`() {
        val fresh = DataStoreAppSettingsRepository.migratePreferences(preferencesOf())

        val settings = DataStoreAppSettingsRepository.decodePreferences(fresh)

        // Decoded from an actual empty store rather than constructed as AppSettings(). The
        // data-class default is dead on this path — decodePreferences names every parameter and
        // takes each value from a `decoder.read(key, <literal>, …)` fallback — so only a
        // store-backed assertion proves a fresh install really gets dedup off.
        assertEquals(false, settings.deduplicateSentences)
        assertEquals(
            BridgeJsonValue.Bool(false),
            EngineSettingsSnapshotMapper.map(settings, emptyList()).settings["deduplicate_sentences"],
        )
    }

    @Test
    fun `missing tags use the desktop default while stored empty tags remain empty`() {
        val missing = DataStoreAppSettingsRepository.decodePreferences(preferencesOf())
        val empty =
            DataStoreAppSettingsRepository.decodePreferences(
                preferencesOf(stringPreferencesKey("tags") to ""),
            )
        val encoded =
            DataStoreAppSettingsRepository.encodePreferences(empty, preferencesOf())

        assertEquals(EngineDefaults.TAGS, missing.tags)
        assertEquals("", empty.tags)
        assertEquals("", encoded[stringPreferencesKey("tags")])
    }

    @Test
    fun `schema v2 migration enables all wordsets only for a fresh store`() {
        val migrated =
            DataStoreAppSettingsRepository.migratePreferences(
                preferencesOf(),
            )

        assertEquals(
            DataStoreAppSettingsRepository.CURRENT_SCHEMA_VERSION,
            migrated[intPreferencesKey("settings_schema_version")],
        )
        assertEquals("fresh-defaults-v1", migrated[stringPreferencesKey("wordset_defaults_policy")])
        assertFalse(DataStoreAppSettingsRepository.migrationRequired(migrated))
        assertEquals(
            migrated.asMap(),
            DataStoreAppSettingsRepository.migratePreferences(migrated).asMap(),
        )
        assertEquals(
            AppSettings.DEFAULT_ENABLED_WORDSETS,
            DataStoreAppSettingsRepository.decodePreferences(migrated).enabledWordsets,
        )
    }

    @Test
    fun `schema v2 migration preserves an upgraded user's empty wordset choice`() {
        val migrated =
            DataStoreAppSettingsRepository.migratePreferences(
                preferencesOf(
                    intPreferencesKey("settings_schema_version") to 1,
                    booleanPreferencesKey("setup_wizard_seen") to true,
                ),
            )

        assertEquals("preserved-existing-v1", migrated[stringPreferencesKey("wordset_defaults_policy")])
        assertEquals(
            "enabled-wordsets-v1\n",
            migrated[stringPreferencesKey("enabled_wordsets_v2")],
        )
        assertFalse(DataStoreAppSettingsRepository.migrationRequired(migrated))
        assertEquals(
            emptyList<String>(),
            DataStoreAppSettingsRepository.decodePreferences(migrated).enabledWordsets,
        )
    }

    @Test
    fun `schema v2 migration preserves an upgraded user's explicit wordset subset`() {
        val migrated =
            DataStoreAppSettingsRepository.migratePreferences(
                preferencesOf(
                    intPreferencesKey("settings_schema_version") to 1,
                    stringPreferencesKey("excluded_wordsets_v1") to
                        "resource-selection-v1\n+place-names\n",
                ),
            )

        assertEquals(
            listOf("place-names"),
            DataStoreAppSettingsRepository.decodePreferences(migrated).enabledWordsets,
        )
    }

    @Test
    fun `every persisted preference decodes and quarantines independently`() =
        runTest {
            val dataStore = createDataStore(backgroundScope, "corruption")
            val repository = DataStoreAppSettingsRepository(dataStore)
            val original = populatedSettings()
            repository.update(original)
            val validPreferences = dataStore.data.first()
            val cases = corruptionCases(original)

            assertEquals(
                DataStoreAppSettingsRepository.persistedPreferenceKeyNames,
                cases.mapTo(linkedSetOf(), CorruptionCase::keyName),
            )

            cases.forEach { case ->
                val corrupted =
                    validPreferences.toMutablePreferences().apply {
                        removeByName(case.keyName)
                        case.writeCorruptValue(this)
                    }.toPreferences()

                val migrated = DataStoreAppSettingsRepository.migratePreferences(corrupted)

                validPreferences.asMap().forEach { (key, value) ->
                    if (key.name != case.keyName) {
                        assertEquals("${case.keyName} removed ${key.name}", value, migrated.asMap()[key])
                    }
                }
                if (case.keyName == "settings_schema_version") {
                    assertEquals(
                        DataStoreAppSettingsRepository.CURRENT_SCHEMA_VERSION,
                        migrated[intPreferencesKey(case.keyName)],
                    )
                } else if (case.keyName == "enabled_wordsets_v2") {
                    assertEquals(
                        "enabled-wordsets-v1\n",
                        migrated[stringPreferencesKey(case.keyName)],
                    )
                } else if (case.keyName == "wordset_defaults_policy") {
                    assertEquals(
                        "preserved-existing-v1",
                        migrated[stringPreferencesKey(case.keyName)],
                    )
                } else {
                    assertFalse(
                        "${case.keyName} was not quarantined",
                        migrated.asMap().keys.any { it.name == case.keyName },
                    )
                }
                assertEquals(
                    case.keyName,
                    case.expectedSettings,
                    DataStoreAppSettingsRepository.decodePreferences(migrated),
                )
            }
        }

    @Test
    fun `targeted migration removes only invalid keys and records schema version`() {
        val invalidNoteType = stringPreferencesKey("note_type")
        val deckName = stringPreferencesKey("deck_name")
        val unknownFutureKey = stringPreferencesKey("future_key")
        val preferences =
            preferencesOf(
                deckName to "Japanese",
                invalidNoteType to " Lapis",
                unknownFutureKey to "preserve me",
            )

        val migrated = DataStoreAppSettingsRepository.migratePreferences(preferences)

        assertEquals("Japanese", migrated[deckName])
        assertFalse(migrated.contains(invalidNoteType))
        assertEquals("preserve me", migrated[unknownFutureKey])
        assertEquals(
            DataStoreAppSettingsRepository.CURRENT_SCHEMA_VERSION,
            migrated[intPreferencesKey("settings_schema_version")],
        )
    }

    @Test
    fun `migration drops the retired allow-duplicate-cards key`() {
        val retired = booleanPreferencesKey("allow_duplicate_cards")
        val preferences = preferencesOf(stringPreferencesKey("deck_name") to "Japanese", retired to true)

        assertTrue(DataStoreAppSettingsRepository.migrationRequired(preferences))

        val migrated = DataStoreAppSettingsRepository.migratePreferences(preferences)

        assertFalse(migrated.contains(retired))
        assertEquals("Japanese", migrated[stringPreferencesKey("deck_name")])
    }

    @Test
    fun `an upgrader's store without the v3_8 settings reads their defaults and needs no migration`() {
        // Schema 4: the v3.8 settings needed no schema step of their own.
        val upgraded =
            preferencesOf(
                intPreferencesKey("settings_schema_version") to 4,
                stringPreferencesKey("enabled_wordsets_v2") to "enabled-wordsets-v1\n",
                stringPreferencesKey("wordset_defaults_policy") to "preserved-existing-v1",
                booleanPreferencesKey("screenshot_animated_enabled") to true,
                intPreferencesKey("screenshot_animated_quality") to 40,
            )

        val settings = DataStoreAppSettingsRepository.decodePreferences(upgraded)

        assertTrue(settings.autoUpdateDictionaries)
        assertNull(settings.animatedScreenshotFps)
        assertNull(settings.animatedScreenshotHeight)
        assertNull(settings.animatedScreenshotFormat)
        assertEquals(40, settings.animatedScreenshotQuality)
        assertFalse(DataStoreAppSettingsRepository.migrationRequired(upgraded))
        assertEquals(upgraded.asMap(), DataStoreAppSettingsRepository.migratePreferences(upgraded).asMap())
    }

    @Test
    fun `the v3_8 settings round-trip through the store`() {
        val chosen =
            AppSettings(
                autoUpdateDictionaries = false,
                animatedScreenshotFps = 24,
                animatedScreenshotHeight = 1080,
                animatedScreenshotFormat = AnimatedScreenshotFormat.WEBP,
            )

        val encoded = DataStoreAppSettingsRepository.encodePreferences(chosen, preferencesOf())
        val decoded = DataStoreAppSettingsRepository.decodePreferences(encoded)

        assertEquals(false, encoded[booleanPreferencesKey("auto_update_dictionaries")])
        assertEquals(24, encoded[intPreferencesKey("screenshot_animated_fps")])
        assertEquals(1080, encoded[intPreferencesKey("screenshot_animated_height")])
        assertEquals("webp", encoded[stringPreferencesKey("screenshot_animated_format")])
        assertEquals(chosen, decoded)
    }

    @Test
    fun `a stored non-positive animated size is quarantined`() {
        val settings =
            DataStoreAppSettingsRepository.decodePreferences(
                preferencesOf(
                    intPreferencesKey("screenshot_animated_fps") to 0,
                    intPreferencesKey("screenshot_animated_height") to -1,
                    stringPreferencesKey("screenshot_animated_format") to "gif",
                ),
            )

        assertNull(settings.animatedScreenshotFps)
        assertNull(settings.animatedScreenshotHeight)
        assertNull(settings.animatedScreenshotFormat)
    }

    @Test
    fun `migration drops the retired jisho key and changes nothing else`() {
        // Desktop v3.8.0 removed Jisho. An upgrading ja user with it on keeps every other value
        // and the same schema marker; only the key goes.
        val retired = booleanPreferencesKey("jisho_enabled")
        val current = DataStoreAppSettingsRepository.migratePreferences(
            DataStoreAppSettingsRepository.encodePreferences(populatedSettings(), preferencesOf()),
        )
        val upgraded = current.toMutablePreferences().apply { this[retired] = true }.toPreferences()

        assertTrue(DataStoreAppSettingsRepository.migrationRequired(upgraded))
        val migrated = DataStoreAppSettingsRepository.migratePreferences(upgraded)

        assertFalse(migrated.contains(retired))
        assertEquals(current.asMap() - retired, migrated.asMap())
        assertEquals(
            DataStoreAppSettingsRepository.decodePreferences(upgraded),
            DataStoreAppSettingsRepository.decodePreferences(migrated),
        )
        assertFalse(DataStoreAppSettingsRepository.migrationRequired(migrated))
    }

    @Test
    fun `writing settings drops a stray jisho key`() {
        val stray = preferencesOf(booleanPreferencesKey("jisho_enabled") to true)

        val encoded = DataStoreAppSettingsRepository.encodePreferences(AppSettings(), stray)

        assertFalse(encoded.asMap().keys.any { it.name == "jisho_enabled" })
    }

    @Test
    fun `schema v3 migration zeroes the caps an absent length toggle kept inert`() {
        // Pin-era stores filtered only when the toggle was true AND a cap was above zero; the
        // engine now filters on the caps alone, so typed caps behind an absent toggle would start
        // dropping words.
        val migrated = DataStoreAppSettingsRepository.migratePreferences(pinEraStore(toggle = null))

        assertSentenceLengthFolded(migrated, expectedDuration = 0.0, expectedCharacters = 0)
    }

    @Test
    fun `schema v3 migration zeroes the caps a false length toggle kept inert`() {
        val migrated = DataStoreAppSettingsRepository.migratePreferences(pinEraStore(toggle = false))

        assertSentenceLengthFolded(migrated, expectedDuration = 0.0, expectedCharacters = 0)
    }

    @Test
    fun `schema v3 migration keeps the caps a true length toggle enforced`() {
        val migrated = DataStoreAppSettingsRepository.migratePreferences(pinEraStore(toggle = true))

        assertSentenceLengthFolded(migrated, expectedDuration = 8.0, expectedCharacters = 48)
    }

    @Test
    fun `schema v3 migration leaves unset caps unset`() {
        val migrated =
            DataStoreAppSettingsRepository.migratePreferences(
                preferencesOf(
                    intPreferencesKey("settings_schema_version") to 2,
                    booleanPreferencesKey("use_sentence_length") to false,
                ),
            )
        val settings = DataStoreAppSettingsRepository.decodePreferences(migrated)

        assertNull(settings.maxSentenceDurationSeconds)
        assertNull(settings.maxSentenceCharacters)
        assertFalse(migrated.asMap().keys.any { it.name == "use_sentence_length" })
    }

    @Test
    fun `a current store's caps stand without any toggle`() {
        val current =
            preferencesOf(
                intPreferencesKey("settings_schema_version") to 3,
                doublePreferencesKey("max_sentence_duration_seconds") to 8.0,
                intPreferencesKey("max_sentence_characters") to 48,
            )

        val migrated = DataStoreAppSettingsRepository.migratePreferences(current)

        assertEquals(8.0, migrated[doublePreferencesKey("max_sentence_duration_seconds")])
        assertEquals(48, migrated[intPreferencesKey("max_sentence_characters")])
    }

    @Test
    fun `a length toggle written back by an older build is folded again`() {
        // A downgrade keeps the schema marker at 3 (writes never lower it) but brings the toggle
        // back, so the marker alone cannot say whether the caps were gated.
        val downgraded =
            preferencesOf(
                intPreferencesKey("settings_schema_version") to 3,
                booleanPreferencesKey("use_sentence_length") to false,
                doublePreferencesKey("max_sentence_duration_seconds") to 8.0,
                intPreferencesKey("max_sentence_characters") to 48,
            )

        assertTrue(DataStoreAppSettingsRepository.migrationRequired(downgraded))
        val migrated = DataStoreAppSettingsRepository.migratePreferences(downgraded)

        assertSentenceLengthFolded(migrated, expectedDuration = 0.0, expectedCharacters = 0)
    }

    @Test
    fun `writing settings drops a stray length toggle`() {
        val stray = preferencesOf(booleanPreferencesKey("use_sentence_length") to true)

        val encoded = DataStoreAppSettingsRepository.encodePreferences(AppSettings(), stray)

        assertFalse(encoded.asMap().keys.any { it.name == "use_sentence_length" })
    }

    @Test
    fun `an upgraded store keeps desktop v3_8_0's defaults wherever it left them unset`() {
        // v1.0.0 wrote schema 2 with no language and nothing parked; v2.0.0 wrote schema 3.
        listOf(upgradedStore(schemaVersion = 2), upgradedStore(schemaVersion = 3, withStash = true)).forEach { store ->
            val migrated = DataStoreAppSettingsRepository.migratePreferences(store)
            val settings = DataStoreAppSettingsRepository.decodePreferences(migrated)

            assertEquals(192, settings.audioBitrateKbps)
            assertEquals(false, settings.boldTargetInSentence)
            assertEquals(false, settings.strictCardOrder)
            assertEquals(false, settings.pickBestSentence)
            assertEquals(false, settings.skipOpeningEnding)
            assertEquals(false, settings.normalizeAudioLoudness)
            assertEquals(false, settings.cropMangaToText)
            // Off on desktop too, so nothing to keep.
            assertNull(settings.knownFromReviewedCards)
            assertNull(settings.ignoreSuspendedCards)
            assertNull(settings.mineNumberCounters)
            assertNull(settings.mineGrammarPoints)
            assertNull(settings.mineInterjections)
            assertNull(settings.mineTeAuxiliaries)
            // Japanese had no built-in cleanup: the toggle goes off and the pattern stays unset, so
            // the draft's blank-to-null normalisation cannot turn it back on.
            assertEquals(false, settings.useSubtitleRegexFilter)
            assertNull(settings.subtitleRegexFilter)
            assertFalse(migrated.asMap().keys.any { it.name == "subtitle_regex_filter" })
            assertEquals("Lapis", settings.noteType)
            assertEquals(
                DataStoreAppSettingsRepository.CURRENT_SCHEMA_VERSION,
                migrated[intPreferencesKey("settings_schema_version")],
            )
            assertFalse(DataStoreAppSettingsRepository.migrationRequired(migrated))
            assertEquals(migrated.asMap(), DataStoreAppSettingsRepository.migratePreferences(migrated).asMap())
        }
    }

    @Test
    fun `an upgraded store pins cleanup off for a parked zh and leaves a parked de alone`() {
        val settings =
            DataStoreAppSettingsRepository.decodePreferences(
                DataStoreAppSettingsRepository.migratePreferences(upgradedStore(schemaVersion = 3, withStash = true)),
            )

        val chinese = settings.languageStash.getValue("zh")
        assertEquals(false, chinese["use_subtitle_regex_filter"])
        assertNull(chinese["subtitle_regex_filter"])
        assertEquals("Chinese", chinese["deck_name"])
        assertEquals(PARKED_GERMAN, settings.languageStash.getValue("de"))
        // Coming back to zh restores the pinned toggle, not zh's new built-in cleanup.
        assertEquals(false, settings.switchLanguage(CHINESE).useSubtitleRegexFilter)
    }

    @Test
    fun `an upgrader's never-visited zh starts with its new built-in cleanup`() {
        val settings =
            DataStoreAppSettingsRepository.decodePreferences(
                DataStoreAppSettingsRepository.migratePreferences(upgradedStore(schemaVersion = 3)),
            )

        val chinese = settings.switchLanguage(CHINESE)
        val snapshot = EngineSettingsSnapshotMapper.map(chinese, emptyList()).settings

        assertNull(chinese.useSubtitleRegexFilter)
        assertNull(chinese.subtitleRegexFilter)
        // Left out, so the bridge resolves both to zh's profile: the cleanup pattern, on.
        assertFalse("use_subtitle_regex_filter" in snapshot)
        assertFalse("subtitle_regex_filter" in snapshot)
        // Global settings stay the upgrader's.
        assertEquals(BridgeJsonValue.Integer(192), snapshot["audio_bitrate"])
        assertEquals(BridgeJsonValue.Bool(false), snapshot["pick_best_sentence"])
    }

    @Test
    fun `an upgrader's explicit choices survive the legacy-defaults migration`() {
        val chosen =
            upgradedStore(schemaVersion = 3).toMutablePreferences().apply {
                this[intPreferencesKey("audio_bitrate_kbps")] = 128
                this[booleanPreferencesKey("bold_target")] = true
                this[booleanPreferencesKey("strict_card_order")] = true
                this[booleanPreferencesKey("use_subtitle_regex_filter")] = true
                this[stringPreferencesKey("subtitle_regex_filter")] = """\(.*?\)"""
            }.toPreferences()

        val settings =
            DataStoreAppSettingsRepository.decodePreferences(DataStoreAppSettingsRepository.migratePreferences(chosen))

        assertEquals(128, settings.audioBitrateKbps)
        assertEquals(true, settings.boldTargetInSentence)
        assertEquals(true, settings.strictCardOrder)
        assertEquals(true, settings.useSubtitleRegexFilter)
        assertEquals("""\(.*?\)""", settings.subtitleRegexFilter)
    }

    @Test
    fun `a stored earlier cleanup default inherits the current one, an edited pattern is kept`() {
        // Desktop 14aaea729: an exact earlier default is the untouched default; anything else is the user's.
        fun decode(pattern: String): String? =
            DataStoreAppSettingsRepository.decodePreferences(
                DataStoreAppSettingsRepository.encodePreferences(AppSettings(), emptyPreferences())
                    .toMutablePreferences()
                    .apply { this[stringPreferencesKey("subtitle_regex_filter")] = pattern }
                    .toPreferences(),
            ).subtitleRegexFilter

        assertEquals(2, PREVIOUS_CLEANUP_DEFAULTS.size)
        PREVIOUS_CLEANUP_DEFAULTS.forEach { previous -> assertNull(previous, decode(previous)) }
        val edited = PREVIOUS_CLEANUP_DEFAULTS.first() + "|foo"
        assertEquals(edited, decode(edited))
        assertEquals(EngineDefaults.SUBTITLE_REGEX_FILTER, decode(EngineDefaults.SUBTITLE_REGEX_FILTER))
    }

    @Test
    fun `a parked earlier cleanup default comes back as the current one`() {
        val parked =
            mapOf(
                "ja" to mapOf<String, Any?>("subtitle_regex_filter" to PREVIOUS_CLEANUP_DEFAULTS.first()),
                "zh" to mapOf<String, Any?>("subtitle_regex_filter" to """\(.*?\)"""),
            )
        val hebrew = AppSettings(language = "he", languageStash = parked)

        assertNull(hebrew.switchLanguage(LanguageProfileFixtures.japanese).subtitleRegexFilter)
        assertEquals(
            listOf(null, """\(.*?\)"""),
            hebrew.parkedLanguages().map { it.subtitleRegexFilter },
        )
    }

    @Test
    fun `an upgrader's cleanup left on over an earlier default stays on`() {
        // v2.0's five presets ticked in order wrote exactly v3.10.0's default: a pattern, not an unset one.
        val ticked =
            upgradedStore(schemaVersion = 3).toMutablePreferences().apply {
                this[booleanPreferencesKey("use_subtitle_regex_filter")] = true
                this[stringPreferencesKey("subtitle_regex_filter")] = PREVIOUS_CLEANUP_DEFAULTS.first()
            }.toPreferences()

        val settings =
            DataStoreAppSettingsRepository.decodePreferences(DataStoreAppSettingsRepository.migratePreferences(ticked))

        assertEquals(true, settings.useSubtitleRegexFilter)
        assertNull(settings.subtitleRegexFilter)
    }

    @Test
    fun `a ja toggle left on over an unset pattern is pinned off`() {
        // Before the re-pin that pattern was ja's empty default, so the toggle filtered nothing.
        val toggleOnly =
            upgradedStore(schemaVersion = 3).toMutablePreferences().apply {
                this[booleanPreferencesKey("use_subtitle_regex_filter")] = true
            }.toPreferences()

        val settings =
            DataStoreAppSettingsRepository.decodePreferences(DataStoreAppSettingsRepository.migratePreferences(toggleOnly))

        assertEquals(false, settings.useSubtitleRegexFilter)
        assertNull(settings.subtitleRegexFilter)
    }

    @Test
    fun `an upgraded store whose language had its own cleanup keeps it`() {
        val german =
            upgradedStore(schemaVersion = 3).toMutablePreferences().apply {
                this[stringPreferencesKey("mining_language")] = "de"
            }.toPreferences()

        val settings =
            DataStoreAppSettingsRepository.decodePreferences(DataStoreAppSettingsRepository.migratePreferences(german))

        assertNull(settings.useSubtitleRegexFilter)
        assertNull(settings.subtitleRegexFilter)
        assertEquals(192, settings.audioBitrateKbps)
    }

    @Test
    fun `a fresh store keeps every flipped default unset`() {
        val settings =
            DataStoreAppSettingsRepository.decodePreferences(
                DataStoreAppSettingsRepository.migratePreferences(preferencesOf()),
            )

        assertEquals(AppSettings(theme = ThemeMode.DARK), settings)
    }

    @Test
    fun `the legacy-defaults migration runs once`() {
        // A schema-4 store with everything unset is a fresh install's or a deliberate reset.
        val current =
            upgradedStore(schemaVersion = DataStoreAppSettingsRepository.CURRENT_SCHEMA_VERSION, withStash = true)

        assertFalse(DataStoreAppSettingsRepository.migrationRequired(current))
        assertEquals(current.asMap(), DataStoreAppSettingsRepository.migratePreferences(current).asMap())
        val settings = DataStoreAppSettingsRepository.decodePreferences(current)
        assertNull(settings.audioBitrateKbps)
        assertNull(settings.useSubtitleRegexFilter)
        assertNull(settings.pickBestSentence)
    }

    /** A store an earlier release wrote: ja, a note type, every flipped setting left unset. */
    private fun upgradedStore(
        schemaVersion: Int,
        withStash: Boolean = false,
    ): Preferences =
        preferencesOf(
            intPreferencesKey("settings_schema_version") to schemaVersion,
            stringPreferencesKey("enabled_wordsets_v2") to "enabled-wordsets-v1\nsurnames\n",
            stringPreferencesKey("wordset_defaults_policy") to "preserved-existing-v1",
            booleanPreferencesKey("setup_wizard_seen") to true,
            stringPreferencesKey("note_type") to "Lapis",
        ).toMutablePreferences().apply {
            if (withStash) {
                this[stringPreferencesKey("language_stash_v1")] =
                    checkNotNull(
                        LanguageStashPreferenceCodec.encode(
                            mapOf(
                                "zh" to
                                    DataStoreAppSettingsRepository.parkScoped(
                                        AppSettings(language = "zh", deckName = "Chinese"),
                                    ),
                                "de" to PARKED_GERMAN,
                            ),
                        ),
                    )
            }
        }.toPreferences()

    private fun pinEraStore(toggle: Boolean?): Preferences =
        preferencesOf(
            intPreferencesKey("settings_schema_version") to 2,
            stringPreferencesKey("enabled_wordsets_v2") to "enabled-wordsets-v1\n",
            stringPreferencesKey("wordset_defaults_policy") to "preserved-existing-v1",
            doublePreferencesKey("max_sentence_duration_seconds") to 8.0,
            intPreferencesKey("max_sentence_characters") to 48,
        ).toMutablePreferences().apply {
            toggle?.let { this[booleanPreferencesKey("use_sentence_length")] = it }
        }.toPreferences()

    private fun assertSentenceLengthFolded(
        migrated: Preferences,
        expectedDuration: Double,
        expectedCharacters: Int,
    ) {
        val settings = DataStoreAppSettingsRepository.decodePreferences(migrated)
        assertEquals(expectedDuration, settings.maxSentenceDurationSeconds)
        assertEquals(expectedCharacters, settings.maxSentenceCharacters)
        assertFalse(migrated.asMap().keys.any { it.name == "use_sentence_length" })
        assertEquals(
            DataStoreAppSettingsRepository.CURRENT_SCHEMA_VERSION,
            migrated[intPreferencesKey("settings_schema_version")],
        )
        assertFalse(DataStoreAppSettingsRepository.migrationRequired(migrated))
        assertEquals(
            migrated.asMap(),
            DataStoreAppSettingsRepository.migratePreferences(migrated).asMap(),
        )
    }

    @Test
    fun `failed repository DataStore write preserves the complete prior store`() =
        runTest {
            val dataStore = createDataStore(backgroundScope, "failed-write")
            val original = populatedSettings()
            DataStoreAppSettingsRepository(dataStore).update(original)
            val priorPreferences = dataStore.data.first()
            val failingRepository =
                DataStoreAppSettingsRepository(AbortAfterTransformDataStore(dataStore))

            try {
                failingRepository.update(
                    original.copy(
                        deckName = "After",
                        noteType = null,
                        tags = "",
                        dictionarySources = emptyList(),
                    ),
                )
                fail("Expected simulated write failure")
            } catch (failure: SimulatedInterruption) {
                assertSame(SimulatedInterruption, failure)
            }

            assertEquals(priorPreferences.asMap(), dataStore.data.first().asMap())
            assertEquals(original, failingRepository.settings.first())
        }

    @Test
    fun `DataStore read IOException never emits persistable defaults`() =
        runTest {
            val repository = DataStoreAppSettingsRepository(unreadableDataStore())

            try {
                repository.settings.first()
                fail("Expected DataStore read failure")
            } catch (failure: IOException) {
                assertEquals("transient read failure", failure.message)
            }
        }

    @Test
    fun `DataStore read IOException degrades the nullable read to null`() =
        runTest {
            val repository = DataStoreAppSettingsRepository(unreadableDataStore())

            // The shell and startup collect this flow: it has to complete instead of throwing into
            // a scope with no exception handler, and null is the only value it may fall back to.
            assertNull(repository.settingsOrNull.first())
        }

    @Test
    fun `the nullable read carries persisted settings while the store is readable`() =
        runTest {
            val repository =
                DataStoreAppSettingsRepository(createDataStore(backgroundScope, "nullable-read"))
            val stored = populatedSettings()
            repository.update(stored)

            assertEquals(stored, repository.settingsOrNull.first())
        }

    @Test
    fun `restore mining defaults changes only mining settings`() {
        val original = populatedSettings()

        val restored = original.restoreMiningDefaults()

        assertEquals(
            original.copy(
                tags = EngineDefaults.TAGS,
                audioPaddingSeconds = null,
                screenshotOffsetSeconds = null,
                animatedScreenshotsEnabled = false,
                animatedScreenshotDurationSeconds = null,
                animatedScreenshotQuality = null,
                animatedScreenshotMatchAudio = false,
                animatedScreenshotFps = null,
                animatedScreenshotHeight = null,
                animatedScreenshotFormat = null,
                subtitleOffsetSeconds = null,
                audioFormat = null,
                audioBitrateKbps = null,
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
            ),
            restored,
        )
        assertTrue(restored.setupWizardSeen)
        assertEquals("Japanese", restored.deckName)
        assertEquals("Lapis", restored.noteType)
        assertEquals(original.fieldMap, restored.fieldMap)
        // Dictionary updates are a resource preference, not mining behaviour.
        assertFalse(restored.autoUpdateDictionaries)
    }

    @Test
    fun `cancelled restore leaves its callback and persisted store untouched`() =
        runTest {
            val dataStore = createDataStore(backgroundScope, "cancelled-reset")
            val repository = DataStoreAppSettingsRepository(dataStore)
            val original = populatedSettings()
            repository.update(original)

            var callbackCount = 0
            val requestedAction = SettingsResetAction.RESTORE_MINING_DEFAULTS
            val requested = SettingsResetConfirmationState().request(requestedAction)
            val finalState = requested.cancel()
            val confirmedAction = finalState.pendingAction

            dispatchConfirmedSettingsReset(
                action = confirmedAction,
                onRestoreMiningDefaults = {
                    callbackCount += 1
                    launch { repository.update(AppSettings::restoreMiningDefaults) }
                    true
                },
            )
            advanceUntilIdle()

            assertNull(finalState.pendingAction)
            assertNull(confirmedAction)
            assertEquals(0, callbackCount)
            assertEquals(original, repository.settings.first())
        }

    @Test
    fun `reset confirmation remains pending until the view model accepts it`() {
        val requested =
            SettingsResetConfirmationState().request(SettingsResetAction.RESTORE_MINING_DEFAULTS)

        assertEquals(
            SettingsResetAction.RESTORE_MINING_DEFAULTS,
            requested.confirmIfAccepted(accepted = false).pendingAction,
        )
        assertNull(requested.confirmIfAccepted(accepted = true).pendingAction)
    }

    @Test
    fun `a refused reset keeps its dialog up and a dispatched one closes it`() {
        // `save()` returns false when settings never loaded, so nothing was reset. Closing the
        // dialog anyway left the user with no reset and no reason.
        val action = SettingsResetAction.RESTORE_MINING_DEFAULTS
        var dispatched = 0
        val requested = SettingsResetConfirmationState().request(action)

        val refused =
            requested.confirmDispatching(
                onRestoreMiningDefaults = { dispatched += 1; false },
            )
        assertEquals(action, refused.pendingAction)

        val accepted =
            requested.confirmDispatching(
                onRestoreMiningDefaults = { dispatched += 1; true },
            )
        assertNull(accepted.pendingAction)
        assertEquals(2, dispatched)
    }

    @Test
    fun `unknown stored light palette is quarantined to the default`() {
        val preferences =
            preferencesOf(
                stringPreferencesKey("theme_light_palette") to "no-such-theme",
            )

        val settings = DataStoreAppSettingsRepository.decodePreferences(preferences)

        assertEquals("light", settings.lightThemeKey)
    }

    @Test
    fun `legacy duplicate raw field map is quarantined without erasing unrelated settings`() {
        val preferences =
            preferencesOf(
                booleanPreferencesKey("setup_wizard_seen") to true,
                stringPreferencesKey("theme_mode") to "light",
                stringPreferencesKey("deck_name") to "Japanese",
                stringPreferencesKey("note_type") to "Lapis",
                stringPreferencesKey("field_map_v1") to
                    "field-map-v1\nword=Expression\nsentence=Expression\n",
                stringPreferencesKey("tags") to "mined japanese",
                stringPreferencesKey("dictionary_sources_v1") to
                    "resource-selection-v1\n+jitendex\n-custom-dictionary\n",
                stringPreferencesKey("frequency_sources_v1") to
                    "resource-selection-v1\n+bccwj\n",
                stringPreferencesKey("pitch_sources_v1") to
                    "resource-selection-v1\n+kanjium\n",
                stringPreferencesKey("audio_packs_v1") to
                    "resource-selection-v1\n+local-audio\n",
                stringPreferencesKey("excluded_wordsets_v1") to
                    "resource-selection-v1\n+place-names\n",
                booleanPreferencesKey("reading_tts_enabled") to true,
                booleanPreferencesKey("jisho_enabled") to true,
            )

        val settings = DataStoreAppSettingsRepository.decodePreferences(preferences)

        assertTrue(settings.setupWizardSeen)
        assertEquals(ThemeMode.LIGHT, settings.theme)
        assertEquals("Japanese", settings.deckName)
        assertEquals("Lapis", settings.noteType)
        assertTrue(settings.fieldMap.isEmpty())
        assertEquals("mined japanese", settings.tags)
        assertEquals(
            listOf(
                ResourceChainSelection("jitendex"),
                ResourceChainSelection("custom-dictionary", enabled = false),
            ),
            settings.dictionarySources,
        )
        assertEquals(listOf(ResourceChainSelection("bccwj")), settings.frequencySources)
        assertEquals(listOf(ResourceChainSelection("local-audio")), settings.audioPacks)
        assertEquals(listOf("place-names"), settings.enabledWordsets)
        assertTrue(settings.readingTtsEnabled)

        val gateway = FakeAnkiProviderGateway()
        gateway.queryHandler = { query, _ ->
            when (query.endpoint) {
                ProviderEndpoint.MODELS ->
                    FakeProviderCursor(
                        query.projection,
                        listOf(modelRow(name = "Lapis", fields = "Expression\u001fMeaning")),
                    )
                ProviderEndpoint.MODEL_TEMPLATES ->
                    FakeProviderCursor(query.projection, listOf(templateRow()))
                else -> error("unexpected query $query")
            }
        }
        val status =
            AnkiProviderReadService(gateway, AnkiRunStateRegistry())
                .verifyUserNoteType(
                    requireNotNull(settings.noteType),
                    settings.fieldMap,
                    AnkiCancellation.NONE,
                )

        assertEquals(
            NoteTypeSetupStatus.FieldMapInvalid(
                destination = "Expression",
                logicalKeys = listOf(AnkiFieldKeys.WORD),
            ),
            status,
        )
        assertTrue(gateway.noteCommands.isEmpty())
    }

    private fun populatedSettings() =
        AppSettings(
            setupWizardSeen = true,
            theme = ThemeMode.LIGHT,
            lightThemeKey = "solarized-light",
            darkThemeKey = "catppuccin-mocha",
            dynamicColorEnabled = true,
            deckName = "Japanese",
            excludedDecks = listOf("Japanese::Known"),
            noteType = "Lapis",
            fieldMap =
                mapOf(
                    AnkiFieldKeys.WORD to "Expression",
                    "sentence" to "Sentence",
                ),
            cardType = CardType.CLICK,
            cardTypeMarkerField = "IsClickCard",
            tags = "mined japanese",
            audioPaddingSeconds = 0.1,
            screenshotOffsetSeconds = 0.2,
            animatedScreenshotsEnabled = true,
            animatedScreenshotDurationSeconds = 2.0,
            animatedScreenshotQuality = 30,
            // Non-default, or corrupting the key would quarantine to the value already stored.
            animatedScreenshotMatchAudio = true,
            animatedScreenshotFps = 12,
            animatedScreenshotHeight = 480,
            animatedScreenshotFormat = AnimatedScreenshotFormat.WEBP,
            subtitleOffsetSeconds = -0.3,
            audioFormat = AudioFormat.OPUS,
            audioBitrateKbps = 96,
            subtitleRegexFilter = """\[[^\]]*\]""",
            subtitleRegexReplacement = "",
            useSubtitleRegexFilter = true,
            useBlacklist = true,
            useWhitelist = true,
            useKnownWordsDatabase = true,
            excludeHiraganaOnly = true,
            excludeKatakanaOnly = true,
            boldTargetInSentence = true,
            deduplicateSentences = false,
            useIPlusOneFilter = true,
            sentenceRuleMaxUnknown = 2,
            maxSentenceDurationSeconds = 8.0,
            maxSentenceCharacters = 48,
            readingMinimumOccurrence = 2,
            maxFrequencyRank = 10_000,
            minFrequencyRank = 500,
            frequencyKeepUnranked = true,
            knownWordsMatchKanaVariants = false,
            scriptVariant = "simplified",
            readingToneColor = true,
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
            // Non-default, or corrupting the key would quarantine to the value already stored.
            secondarySubtitleEnabled = true,
            pitchCategoryFormat = PitchCategoryFormat.ROMAJI,
            maxParallelWorkers = 3,
            dictionarySources = listOf(ResourceChainSelection("jitendex")),
            frequencySources = listOf(ResourceChainSelection("bccwj")),
            pitchSources = listOf(ResourceChainSelection("kanjium")),
            audioPacks = listOf(ResourceChainSelection("local-audio")),
            enabledWordsets = listOf("place-names"),
            readingTtsEnabled = true,
            // Non-default, or corrupting the key would quarantine to the value already stored.
            autoUpdateDictionaries = false,
            // Non-default, or corrupting the key would quarantine to the value already stored.
            language = "he",
            languageStash = mapOf("ja" to mapOf("deck_name" to "Japanese", "max_sentence_characters" to 30)),
        )

    private fun unreadableDataStore(): DataStore<Preferences> =
        object : DataStore<Preferences> {
            override val data: Flow<Preferences> =
                kotlinx.coroutines.flow.flow {
                    throw IOException("transient read failure")
                }

            override suspend fun updateData(
                transform: suspend (Preferences) -> Preferences,
            ): Preferences = error("write not expected")
        }

    private fun createDataStore(
        scope: CoroutineScope,
        name: String,
    ): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(temporaryFolder.root, "$name.preferences_pb") },
        )

    private fun corruptionCases(original: AppSettings): List<CorruptionCase> {
        val defaults = AppSettings()
        return listOf(
            corruptInt("settings_schema_version", original),
            corruptBoolean("setup_wizard_seen", original.copy(setupWizardSeen = defaults.setupWizardSeen)),
            corruptString("theme_mode", original.copy(theme = defaults.theme)),
            corruptString(
                "theme_light_palette",
                original.copy(lightThemeKey = defaults.lightThemeKey),
            ),
            corruptString(
                "theme_dark_palette",
                original.copy(darkThemeKey = defaults.darkThemeKey),
            ),
            corruptBoolean(
                "theme_dynamic_color",
                original.copy(dynamicColorEnabled = defaults.dynamicColorEnabled),
            ),
            corruptString("deck_name", original.copy(deckName = defaults.deckName)),
            corruptString(
                "excluded_decks_v1",
                original.copy(excludedDecks = defaults.excludedDecks),
            ),
            corruptString("note_type", original.copy(noteType = defaults.noteType)),
            corruptString("field_map_v1", original.copy(fieldMap = defaults.fieldMap)),
            corruptString("card_type", original.copy(cardType = defaults.cardType)),
            corruptString(
                "card_type_marker_field",
                original.copy(cardTypeMarkerField = defaults.cardTypeMarkerField),
            ),
            corruptString("tags", original.copy(tags = defaults.tags)),
            corruptDouble(
                "audio_padding_seconds",
                original.copy(audioPaddingSeconds = defaults.audioPaddingSeconds),
            ),
            corruptDouble(
                "screenshot_offset_seconds",
                original.copy(screenshotOffsetSeconds = defaults.screenshotOffsetSeconds),
            ),
            corruptBoolean(
                "screenshot_animated_enabled",
                original.copy(animatedScreenshotsEnabled = defaults.animatedScreenshotsEnabled),
            ),
            corruptDouble(
                "screenshot_animated_duration_seconds",
                original.copy(
                    animatedScreenshotDurationSeconds = defaults.animatedScreenshotDurationSeconds,
                ),
            ),
            corruptInt(
                "screenshot_animated_quality",
                original.copy(animatedScreenshotQuality = defaults.animatedScreenshotQuality),
            ),
            corruptBoolean(
                "screenshot_animated_match_audio",
                original.copy(
                    animatedScreenshotMatchAudio = defaults.animatedScreenshotMatchAudio,
                ),
            ),
            corruptInt(
                "screenshot_animated_fps",
                original.copy(animatedScreenshotFps = defaults.animatedScreenshotFps),
            ),
            corruptInt(
                "screenshot_animated_height",
                original.copy(animatedScreenshotHeight = defaults.animatedScreenshotHeight),
            ),
            corruptString(
                "screenshot_animated_format",
                original.copy(animatedScreenshotFormat = defaults.animatedScreenshotFormat),
            ),
            corruptDouble(
                "subtitle_offset_seconds",
                original.copy(subtitleOffsetSeconds = defaults.subtitleOffsetSeconds),
            ),
            corruptString("audio_format", original.copy(audioFormat = defaults.audioFormat)),
            corruptInt(
                "audio_bitrate_kbps",
                original.copy(audioBitrateKbps = defaults.audioBitrateKbps),
            ),
            corruptString(
                "subtitle_regex_filter",
                original.copy(subtitleRegexFilter = defaults.subtitleRegexFilter),
            ),
            corruptString(
                "subtitle_regex_replacement",
                original.copy(subtitleRegexReplacement = defaults.subtitleRegexReplacement),
            ),
            corruptBoolean(
                "use_subtitle_regex_filter",
                original.copy(useSubtitleRegexFilter = defaults.useSubtitleRegexFilter),
            ),
            corruptBoolean("use_blacklist", original.copy(useBlacklist = defaults.useBlacklist)),
            corruptBoolean("use_whitelist", original.copy(useWhitelist = defaults.useWhitelist)),
            corruptBoolean(
                "use_known_words_database",
                original.copy(useKnownWordsDatabase = defaults.useKnownWordsDatabase),
            ),
            corruptBoolean(
                "exclude_hiragana_only",
                original.copy(excludeHiraganaOnly = defaults.excludeHiraganaOnly),
            ),
            corruptBoolean(
                "exclude_katakana_only",
                original.copy(excludeKatakanaOnly = defaults.excludeKatakanaOnly),
            ),
            corruptBoolean(
                "bold_target",
                original.copy(boldTargetInSentence = defaults.boldTargetInSentence),
            ),
            corruptBoolean(
                "deduplicate_sentences",
                original.copy(deduplicateSentences = defaults.deduplicateSentences),
            ),
            corruptBoolean(
                "use_i_plus_one",
                original.copy(useIPlusOneFilter = defaults.useIPlusOneFilter),
            ),
            corruptInt(
                "sentence_rule_max_unknown",
                original.copy(sentenceRuleMaxUnknown = defaults.sentenceRuleMaxUnknown),
            ),
            corruptDouble(
                "max_sentence_duration_seconds",
                original.copy(maxSentenceDurationSeconds = defaults.maxSentenceDurationSeconds),
            ),
            corruptInt(
                "max_sentence_characters",
                original.copy(maxSentenceCharacters = defaults.maxSentenceCharacters),
            ),
            corruptInt(
                "reading_minimum_occurrence",
                original.copy(readingMinimumOccurrence = defaults.readingMinimumOccurrence),
            ),
            corruptInt(
                "max_frequency_rank",
                original.copy(maxFrequencyRank = defaults.maxFrequencyRank),
            ),
            corruptInt(
                "min_frequency_rank",
                original.copy(minFrequencyRank = defaults.minFrequencyRank),
            ),
            corruptBoolean(
                "frequency_keep_unranked",
                original.copy(frequencyKeepUnranked = defaults.frequencyKeepUnranked),
            ),
            corruptBoolean(
                "known_words_match_kana_variants",
                original.copy(knownWordsMatchKanaVariants = defaults.knownWordsMatchKanaVariants),
            ),
            corruptString("script_variant", original.copy(scriptVariant = defaults.scriptVariant)),
            corruptBoolean("reading_tone_color", original.copy(readingToneColor = defaults.readingToneColor)),
            corruptBoolean(
                "strict_card_order",
                original.copy(strictCardOrder = defaults.strictCardOrder),
            ),
            corruptBoolean(
                "merge_incomplete_cues",
                original.copy(mergeIncompleteCues = defaults.mergeIncompleteCues),
            ),
            corruptBoolean("pick_best_sentence", original.copy(pickBestSentence = defaults.pickBestSentence)),
            corruptBoolean("skip_opening_ending", original.copy(skipOpeningEnding = defaults.skipOpeningEnding)),
            corruptBoolean(
                "normalize_audio_loudness",
                original.copy(normalizeAudioLoudness = defaults.normalizeAudioLoudness),
            ),
            corruptBoolean("crop_manga_to_text", original.copy(cropMangaToText = defaults.cropMangaToText)),
            corruptBoolean(
                "known_from_reviewed_cards",
                original.copy(knownFromReviewedCards = defaults.knownFromReviewedCards),
            ),
            corruptBoolean(
                "ignore_suspended_cards",
                original.copy(ignoreSuspendedCards = defaults.ignoreSuspendedCards),
            ),
            corruptBoolean("mine_number_counters", original.copy(mineNumberCounters = defaults.mineNumberCounters)),
            corruptBoolean("mine_grammar_points", original.copy(mineGrammarPoints = defaults.mineGrammarPoints)),
            corruptBoolean("mine_interjections", original.copy(mineInterjections = defaults.mineInterjections)),
            corruptBoolean("mine_te_auxiliaries", original.copy(mineTeAuxiliaries = defaults.mineTeAuxiliaries)),
            corruptBoolean(
                "secondary_subtitle_enabled",
                original.copy(secondarySubtitleEnabled = defaults.secondarySubtitleEnabled),
            ),
            corruptString(
                "pitch_category_format",
                original.copy(pitchCategoryFormat = defaults.pitchCategoryFormat),
            ),
            corruptInt(
                "max_parallel_workers",
                original.copy(maxParallelWorkers = defaults.maxParallelWorkers),
            ),
            corruptString(
                "dictionary_sources_v1",
                original.copy(dictionarySources = defaults.dictionarySources),
            ),
            corruptString(
                "frequency_sources_v1",
                original.copy(frequencySources = defaults.frequencySources),
            ),
            corruptString(
                "pitch_sources_v1",
                original.copy(pitchSources = defaults.pitchSources),
            ),
            corruptString("audio_packs_v1", original.copy(audioPacks = defaults.audioPacks)),
            corruptString(
                "enabled_wordsets_v2",
                original.copy(enabledWordsets = emptyList()),
            ),
            corruptString("wordset_defaults_policy", original),
            corruptBoolean(
                "reading_tts_enabled",
                original.copy(readingTtsEnabled = defaults.readingTtsEnabled),
            ),
            corruptBoolean(
                "auto_update_dictionaries",
                original.copy(autoUpdateDictionaries = defaults.autoUpdateDictionaries),
            ),
            corruptString("mining_language", original.copy(language = defaults.language)),
            corruptString("language_stash_v1", original.copy(languageStash = defaults.languageStash)),
        )
    }

    private fun corruptBoolean(
        keyName: String,
        expectedSettings: AppSettings,
    ) = CorruptionCase(keyName, expectedSettings) { it[stringPreferencesKey(keyName)] = "corrupt" }

    private fun corruptDouble(
        keyName: String,
        expectedSettings: AppSettings,
    ) = CorruptionCase(keyName, expectedSettings) { it[stringPreferencesKey(keyName)] = "corrupt" }

    private fun corruptInt(
        keyName: String,
        expectedSettings: AppSettings,
    ) = CorruptionCase(keyName, expectedSettings) { it[stringPreferencesKey(keyName)] = "corrupt" }

    private fun corruptString(
        keyName: String,
        expectedSettings: AppSettings,
    ) = CorruptionCase(keyName, expectedSettings) { it[intPreferencesKey(keyName)] = Int.MIN_VALUE }

    private fun MutablePreferences.removeByName(keyName: String) {
        asMap().keys.single { it.name == keyName }.let { this -= it }
    }

    private data class CorruptionCase(
        val keyName: String,
        val expectedSettings: AppSettings,
        val writeCorruptValue: (MutablePreferences) -> Unit,
    )

    private class AbortAfterTransformDataStore(
        private val delegate: DataStore<Preferences>,
    ) : DataStore<Preferences> {
        override val data: Flow<Preferences> = delegate.data

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            delegate.updateData { current ->
                transform(current)
                throw SimulatedInterruption
            }
    }

    @Test
    fun `a fresh store starts dark, an older store with no theme follows the device, a choice survives`() {
        fun themeAfterMigration(store: Preferences): ThemeMode {
            val migrated = DataStoreAppSettingsRepository.migratePreferences(store)
            // A second launch must not turn an unset theme dark.
            assertEquals(migrated.asMap(), DataStoreAppSettingsRepository.migratePreferences(migrated).asMap())
            return DataStoreAppSettingsRepository.decodePreferences(migrated).theme
        }
        val schema = intPreferencesKey("settings_schema_version")
        val theme = stringPreferencesKey("theme_mode")

        assertEquals(ThemeMode.DARK, themeAfterMigration(preferencesOf()))
        assertEquals(ThemeMode.SYSTEM, themeAfterMigration(preferencesOf(schema to 4)))
        assertEquals(ThemeMode.SYSTEM, themeAfterMigration(preferencesOf(schema to 1)))
        ThemeMode.entries.forEach { mode ->
            assertEquals(mode, themeAfterMigration(preferencesOf(schema to 4, theme to mode.wireValue)))
        }
    }

    private object SimulatedInterruption : RuntimeException()

    private companion object {
        /** German shipped its own cleanup before the re-pin, so its parked values stay as they are. */
        val PARKED_GERMAN: Map<String, Any?> =
            DataStoreAppSettingsRepository.parkScoped(AppSettings(language = "de", deckName = "German"))

        /** The fixture has no zh profile; only the code matters to a switch. */
        val CHINESE = LanguageProfileFixtures.arabic.copy(code = "zh")

        /** Desktop's PREVIOUS_SUBTITLE_CLEANUP_DEFAULTS, spelled out: v3.10.0's, then the 2026-11-12 interim one. */
        val PREVIOUS_CLEANUP_DEFAULTS =
            listOf(
                listOf(
                    """\([^)]*\)|（[^）]*）""",
                    """\[[^\]]*\]|［[^］]*］""",
                    """[♪♬♫#～〜]+""",
                    """^[^「『:：]+[:：]\s*""",
                    """(?:^|(?<=[.!?…]\s))[-–—]\s+""",
                ).joinToString("|"),
                listOf(
                    """\([^)]*\)|（[^）]*）""",
                    """\[[^\]]*\]|［[^］]*］""",
                    """[♪♬♫#]+|(?<!\d)[～〜]+|[～〜]+(?!\d)""",
                    """^[^「『:：\d]+[:：](?!\d)\s*""",
                    """(?:^|(?<=[.!?…]\s))[-–—]\s+""",
                ).joinToString("|"),
            )
    }
}
