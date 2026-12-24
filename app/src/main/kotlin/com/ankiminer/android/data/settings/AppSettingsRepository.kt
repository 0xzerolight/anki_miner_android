package com.ankiminer.android.data.settings

import android.content.Context
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.ankiminer.android.diagnostics.log.AppLog
import com.ankiminer.android.diagnostics.log.LogComponent
import com.ankiminer.android.engine.LanguageProfileInfo
import com.ankiminer.android.ui.theme.ThemePalettes
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.ankiMinerSettingsDataStore by
    preferencesDataStore(
        name = "anki_miner_settings_v1",
        produceMigrations = { listOf(AppSettingsPreferencesMigration) },
    )

interface AppSettingsRepository {
    val settings: Flow<AppSettings>

    /**
     * Degraded read for collectors which must outlive an unreadable store: an [IOException] ends
     * the flow with a single `null` instead of throwing into the collector's scope, where it would
     * reach Android's uncaught handler and take the process down at launch.
     *
     * Everything which writes stays on [settings], so a read that fell back can never come back as
     * a default-backed save over recovered preferences (AM-049), and nothing here decides that
     * mining may proceed: callers map `null` to their own blocked state.
     */
    val settingsOrNull: Flow<AppSettings?>
        get() =
            settings
                .map<AppSettings, AppSettings?> { it }
                .catch { failure ->
                    if (failure is CancellationException) throw failure
                    if (failure !is IOException) throw failure
                    AppLog.w(LogComponent.SETTINGS, "settings.read", failure, "outcome" to "fail")
                    emit(null)
                }

    suspend fun update(settings: AppSettings)

    suspend fun update(transform: (AppSettings) -> AppSettings)

    /** Make [target] the mining language in one transaction; see [AppSettings.switchLanguage]. */
    suspend fun switchLanguage(target: LanguageProfileInfo) = update { it.switchLanguage(target) }

    suspend fun snapshot(
        installedDictionaryIds: List<String>,
        installedFrequencyIds: List<String> = emptyList(),
        installedPitchIds: List<String> = emptyList(),
        installedAudioPackIds: List<String> = emptyList(),
        availableWordsetIds: List<String> = emptyList(),
        blacklistPath: String? = null,
        whitelistPath: String? = null,
        /** Measured once by the caller; see the mapper's own parameter for why it matters. */
        avifNameable: Boolean = false,
    ) =
        EngineSettingsSnapshotMapper.map(
            settings.first(),
            installedDictionaryIds,
            installedFrequencyIds,
            installedPitchIds,
            installedAudioPackIds,
            availableWordsetIds,
            blacklistPath,
            whitelistPath,
            avifNameable,
        )
}

class DataStoreAppSettingsRepository internal constructor(
    private val store: DataStore<Preferences>,
) : AppSettingsRepository {
    constructor(context: Context) : this(context.applicationContext.ankiMinerSettingsDataStore)

    override val settings: Flow<AppSettings> =
        store.data
            .map(::decodePreferences)

    override suspend fun update(settings: AppSettings) {
        val validated = AppSettingsValidator.validate(settings)
        store.updateData { preferences -> encodePreferences(validated, preferences) }
    }

    override suspend fun update(transform: (AppSettings) -> AppSettings) {
        store.updateData { preferences ->
            encodePreferences(
                AppSettingsValidator.validate(transform(decodePreferences(preferences))),
                preferences,
            )
        }
    }

    internal companion object {
        const val CURRENT_SCHEMA_VERSION = 4

        /** The first schema whose sentence-length caps stand alone, without a toggle. */
        private const val CAPS_ONLY_SENTENCE_LENGTH_SCHEMA = 3

        /**
         * The first schema whose unset settings follow the engine defaults desktop `6ca809fe`
         * introduced. An older store keeps desktop v3.8.0's; see [LegacyEngineDefaults].
         */
        const val NEW_ENGINE_DEFAULTS_SCHEMA = 4

        private const val FRESH_WORDSET_POLICY = "fresh-defaults-v1"
        private const val PRESERVED_WORDSET_POLICY = "preserved-existing-v1"

        internal val persistedPreferenceKeyNames: Set<String>
            get() = Keys.all.mapTo(linkedSetOf()) { it.name }

        fun decodePreferences(preferences: Preferences): AppSettings {
            return decodeWithReport(preferences).settings
        }

        internal fun migratePreferences(preferences: Preferences): Preferences {
            val decoded = decodeWithReport(preferences)
            val freshStore = preferences.asMap().isEmpty()
            val needsWordsetMigration =
                decoded.schemaVersion == null ||
                    decoded.schemaVersion < 2 ||
                    !preferences.contains(Keys.enabledWordsets) ||
                    !preferences.contains(Keys.wordsetDefaultsPolicy) ||
                    Keys.enabledWordsets in decoded.invalidKeys ||
                    Keys.wordsetDefaultsPolicy in decoded.invalidKeys
            val migratedWordsets =
                if (freshStore) {
                    AppSettings.DEFAULT_ENABLED_WORDSETS
                } else if (
                    preferences.contains(Keys.enabledWordsets) &&
                    Keys.enabledWordsets !in decoded.invalidKeys
                ) {
                    decoded.settings.enabledWordsets
                } else {
                    try {
                        ResourceSelectionPreferenceCodec
                            .decode(preferences[Keys.legacyExcludedWordsets])
                            .filter(ResourceChainSelection::enabled)
                            .map(ResourceChainSelection::resourceId)
                    } catch (_: RuntimeException) {
                        emptyList()
                    }
                }
            // A corrupt schema marker says nothing about the era, so only a readable pre-v3 marker
            // (or none at all) or the toggle itself triggers the fold.
            val foldSentenceLength =
                preferences.contains(Keys.legacyUseSentenceLength) ||
                    (
                        Keys.schemaVersion !in decoded.invalidKeys &&
                            (decoded.schemaVersion ?: 0) < CAPS_ONLY_SENTENCE_LENGTH_SCHEMA
                    )
            // The same era rule. An empty store is a fresh install, which takes the new defaults.
            val keepLegacyDefaults =
                !freshStore &&
                    Keys.schemaVersion !in decoded.invalidKeys &&
                    (decoded.schemaVersion ?: 0) < NEW_ENGINE_DEFAULTS_SCHEMA
            return stagePreferenceWrite(preferences) { candidate ->
                decoded.invalidKeys.forEach { candidate -= it }
                candidate -= Keys.legacyAllowDuplicateCards
                candidate -= Keys.legacyJishoEnabled
                if (needsWordsetMigration) {
                    candidate[Keys.enabledWordsets] =
                        EnabledWordsetPreferenceCodec.encode(migratedWordsets)
                    candidate[Keys.wordsetDefaultsPolicy] =
                        if (freshStore) FRESH_WORDSET_POLICY else PRESERVED_WORDSET_POLICY
                    candidate -= Keys.legacyExcludedWordsets
                }
                // A new install opens dark. An older store with no choice keeps following the device,
                // which is how the decoder reads an absent key.
                if (freshStore) candidate[Keys.themeMode] = ThemeMode.DARK.wireValue
                if (foldSentenceLength) foldSentenceLengthToggle(preferences, candidate)
                if (keepLegacyDefaults) keepLegacyEngineDefaults(decoded.settings, preferences, candidate)
                if (decoded.schemaVersion == null || decoded.schemaVersion < CURRENT_SCHEMA_VERSION) {
                    candidate[Keys.schemaVersion] = CURRENT_SCHEMA_VERSION
                }
            }
        }

        /**
         * Schema 2 and earlier filtered sentence length only when the toggle was true AND a cap was
         * above zero; an absent toggle meant no filtering even with caps typed in. The engine now
         * filters on the caps alone, so caps the toggle kept inert become zero and the toggle goes.
         */
        private fun foldSentenceLengthToggle(
            preferences: Preferences,
            candidate: MutablePreferences,
        ) {
            val toggleOn =
                try {
                    preferences[Keys.legacyUseSentenceLength] == true
                    // instrumentation: silent — a mistyped toggle was never true, so it reads as off.
                } catch (_: ClassCastException) {
                    false
                }
            if (!toggleOn) {
                if (Keys.maxSentenceDuration in candidate) candidate[Keys.maxSentenceDuration] = 0.0
                if (Keys.maxSentenceCharacters in candidate) candidate[Keys.maxSentenceCharacters] = 0
            }
            candidate -= Keys.legacyUseSentenceLength
        }

        /**
         * Write [LegacyEngineDefaults] wherever [settings] leaves them unset, in the active language
         * and in every parked one, so an upgrade changes no mining output until the user opts in.
         * An earlier cleanup default in [preferences] decodes as unset, but it is a pattern the user
         * stored, so it keeps their cleanup switch as it is.
         */
        private fun keepLegacyEngineDefaults(
            settings: AppSettings,
            preferences: Preferences,
            candidate: MutablePreferences,
        ) {
            val stored = encodePreferences(settings, emptyPreferences()).asMap().mapKeys { it.key.name }
            LegacyEngineDefaults.GLOBAL.forEach { (name, legacy) ->
                if (stored[name] == null) candidate.setByName(name, legacy)
            }
            val earlierCleanupDefault =
                preferences.asMap()[Keys.subtitleRegexFilter] in EngineDefaults.PREVIOUS_SUBTITLE_REGEX_FILTERS
            val unset = { name: String ->
                stored[name] == null && !(name == Keys.subtitleRegexFilter.name && earlierCleanupDefault)
            }
            if (LegacyEngineDefaults.pinsCleanupOff(settings.language, unset)) {
                candidate.setByName(
                    LegacyEngineDefaults.USE_SUBTITLE_REGEX_FILTER_KEY,
                    LegacyEngineDefaults.USE_SUBTITLE_REGEX_FILTER,
                )
            }
            val stash =
                settings.languageStash.mapValues { (code, parked) ->
                    if (LegacyEngineDefaults.pinsCleanupOff(code) { parked[it] == null }) {
                        parked +
                            (LegacyEngineDefaults.USE_SUBTITLE_REGEX_FILTER_KEY to LegacyEngineDefaults.USE_SUBTITLE_REGEX_FILTER)
                    } else {
                        parked
                    }
                }
            if (stash != settings.languageStash) {
                candidate[Keys.languageStash] = checkNotNull(LanguageStashPreferenceCodec.encode(stash))
            }
        }

        internal fun migrationRequired(preferences: Preferences): Boolean {
            val decoded = decodeWithReport(preferences)
            return decoded.invalidKeys.isNotEmpty() ||
                decoded.schemaVersion == null ||
                decoded.schemaVersion < CURRENT_SCHEMA_VERSION ||
                !preferences.contains(Keys.enabledWordsets) ||
                !preferences.contains(Keys.wordsetDefaultsPolicy) ||
                preferences.contains(Keys.legacyAllowDuplicateCards) ||
                preferences.contains(Keys.legacyJishoEnabled) ||
                preferences.contains(Keys.legacyUseSentenceLength)
        }

        internal inline fun stagePreferenceWrite(
            preferences: Preferences,
            mutate: (MutablePreferences) -> Unit,
        ): Preferences {
            val candidate = preferences.toMutablePreferences()
            mutate(candidate)
            return candidate.toPreferences()
        }

        internal fun encodePreferences(
            value: AppSettings,
            preferences: Preferences,
        ): Preferences =
            stagePreferenceWrite(preferences) { candidate ->
                candidate[Keys.schemaVersion] =
                    maxOf(readSchemaVersion(preferences) ?: 0, CURRENT_SCHEMA_VERSION)
                candidate[Keys.setupWizardSeen] = value.setupWizardSeen
                candidate[Keys.themeMode] = value.theme.wireValue
                candidate[Keys.themeLightPalette] = value.lightThemeKey
                candidate[Keys.themeDarkPalette] = value.darkThemeKey
                candidate[Keys.themeDynamicColor] = value.dynamicColorEnabled
                candidate.setOrRemove(Keys.deckName, value.deckName)
                candidate.setOrRemove(Keys.excludedDecks, DeckListPreferenceCodec.encode(value.excludedDecks))
                candidate.setOrRemove(Keys.noteType, value.noteType)
                candidate.setOrRemove(Keys.fieldMap, FieldMapPreferenceCodec.encode(value.fieldMap))
                candidate.setOrRemove(Keys.cardType, value.cardType?.wireValue)
                candidate.setOrRemove(Keys.cardTypeMarkerField, value.cardTypeMarkerField)
                candidate[Keys.tags] = value.tags
                candidate.setOrRemove(Keys.audioPadding, value.audioPaddingSeconds)
                candidate.setOrRemove(Keys.screenshotOffset, value.screenshotOffsetSeconds)
                candidate[Keys.animatedScreenshots] = value.animatedScreenshotsEnabled
                candidate.setOrRemove(
                    Keys.animatedScreenshotDuration,
                    value.animatedScreenshotDurationSeconds,
                )
                candidate.setOrRemove(Keys.animatedScreenshotQuality, value.animatedScreenshotQuality)
                candidate[Keys.animatedScreenshotMatchAudio] = value.animatedScreenshotMatchAudio
                candidate.setOrRemove(Keys.animatedScreenshotFps, value.animatedScreenshotFps)
                candidate.setOrRemove(Keys.animatedScreenshotHeight, value.animatedScreenshotHeight)
                candidate.setOrRemove(
                    Keys.animatedScreenshotFormat,
                    value.animatedScreenshotFormat?.wireValue,
                )
                candidate.setOrRemove(Keys.subtitleOffset, value.subtitleOffsetSeconds)
                candidate.setOrRemove(Keys.audioFormat, value.audioFormat?.wireValue)
                candidate.setOrRemove(Keys.audioBitrate, value.audioBitrateKbps)
                candidate.setOrRemove(Keys.subtitleRegexFilter, value.subtitleRegexFilter)
                candidate.setOrRemove(
                    Keys.subtitleRegexReplacement,
                    value.subtitleRegexReplacement,
                )
                candidate.setOrRemove(Keys.useSubtitleRegexFilter, value.useSubtitleRegexFilter)
                candidate.setOrRemove(Keys.useBlacklist, value.useBlacklist)
                candidate.setOrRemove(Keys.useWhitelist, value.useWhitelist)
                candidate.setOrRemove(Keys.useKnownWordsDatabase, value.useKnownWordsDatabase)
                candidate.setOrRemove(Keys.excludeHiraganaOnly, value.excludeHiraganaOnly)
                candidate.setOrRemove(Keys.excludeKatakanaOnly, value.excludeKatakanaOnly)
                candidate.setOrRemove(Keys.boldTarget, value.boldTargetInSentence)
                candidate.setOrRemove(Keys.deduplicateSentences, value.deduplicateSentences)
                candidate.setOrRemove(Keys.useIPlusOne, value.useIPlusOneFilter)
                candidate.setOrRemove(Keys.sentenceRuleMaxUnknown, value.sentenceRuleMaxUnknown)
                candidate.setOrRemove(Keys.maxSentenceDuration, value.maxSentenceDurationSeconds)
                candidate.setOrRemove(Keys.maxSentenceCharacters, value.maxSentenceCharacters)
                candidate.setOrRemove(Keys.readingMinimumOccurrence, value.readingMinimumOccurrence)
                candidate.setOrRemove(Keys.maxFrequencyRank, value.maxFrequencyRank)
                candidate.setOrRemove(Keys.minFrequencyRank, value.minFrequencyRank)
                candidate.setOrRemove(Keys.frequencyKeepUnranked, value.frequencyKeepUnranked)
                candidate.setOrRemove(
                    Keys.knownWordsMatchKanaVariants,
                    value.knownWordsMatchKanaVariants,
                )
                candidate.setOrRemove(Keys.scriptVariant, value.scriptVariant)
                candidate.setOrRemove(Keys.readingToneColor, value.readingToneColor)
                candidate.setOrRemove(Keys.strictCardOrder, value.strictCardOrder)
                candidate.setOrRemove(Keys.mergeIncompleteCues, value.mergeIncompleteCues)
                candidate.setOrRemove(Keys.pickBestSentence, value.pickBestSentence)
                candidate.setOrRemove(Keys.skipOpeningEnding, value.skipOpeningEnding)
                candidate.setOrRemove(Keys.normalizeAudioLoudness, value.normalizeAudioLoudness)
                candidate.setOrRemove(Keys.cropMangaToText, value.cropMangaToText)
                candidate.setOrRemove(Keys.knownFromReviewedCards, value.knownFromReviewedCards)
                candidate.setOrRemove(Keys.ignoreSuspendedCards, value.ignoreSuspendedCards)
                candidate.setOrRemove(Keys.mineNumberCounters, value.mineNumberCounters)
                candidate.setOrRemove(Keys.mineGrammarPoints, value.mineGrammarPoints)
                candidate.setOrRemove(Keys.mineInterjections, value.mineInterjections)
                candidate.setOrRemove(Keys.mineTeAuxiliaries, value.mineTeAuxiliaries)
                candidate[Keys.secondarySubtitleEnabled] = value.secondarySubtitleEnabled
                candidate.setOrRemove(Keys.pitchCategoryFormat, value.pitchCategoryFormat?.wireValue)
                candidate.setOrRemove(Keys.maxParallelWorkers, value.maxParallelWorkers)
                candidate.setOrRemove(
                    Keys.dictionarySources,
                    ResourceSelectionPreferenceCodec.encode(value.dictionarySources),
                )
                candidate.setOrRemove(
                    Keys.frequencySources,
                    ResourceSelectionPreferenceCodec.encode(value.frequencySources),
                )
                candidate.setOrRemove(
                    Keys.pitchSources,
                    ResourceSelectionPreferenceCodec.encode(value.pitchSources),
                )
                candidate.setOrRemove(
                    Keys.audioPacks,
                    ResourceSelectionPreferenceCodec.encode(value.audioPacks),
                )
                candidate.setOrRemove(
                    Keys.enabledWordsets,
                    EnabledWordsetPreferenceCodec.encode(value.enabledWordsets),
                )
                candidate[Keys.wordsetDefaultsPolicy] =
                    readWordsetPolicy(preferences) ?: PRESERVED_WORDSET_POLICY
                candidate -= Keys.legacyExcludedWordsets
                candidate -= Keys.legacyAllowDuplicateCards
                candidate -= Keys.legacyUseSentenceLength
                candidate -= Keys.legacyJishoEnabled
                candidate[Keys.readingTtsEnabled] = value.readingTtsEnabled
                candidate[Keys.autoUpdateDictionaries] = value.autoUpdateDictionaries
                candidate[Keys.miningLanguage] = value.language
                candidate.setOrRemove(
                    Keys.languageStash,
                    LanguageStashPreferenceCodec.encode(value.languageStash),
                )
            }

        /** [settings]' stored value for every language-scoped preference, `null` where unset. */
        internal fun parkScoped(settings: AppSettings): Map<String, Any?> {
            val stored = encodePreferences(settings, emptyPreferences()).asMap().mapKeys { it.key.name }
            return LanguageScope.PREFERENCE_NAMES.associateWith { stored[it] }
        }

        /**
         * [settings] with [parked] written over its language-scoped preferences and decoded back,
         * so a parked value passes the same validation a stored one does. Other names are ignored.
         */
        internal fun overlayScoped(
            settings: AppSettings,
            parked: Map<String, Any?>,
        ): AppSettings {
            val preferences =
                stagePreferenceWrite(encodePreferences(settings, emptyPreferences())) { candidate ->
                    parked.forEach { (name, value) ->
                        if (name !in LanguageScope.PREFERENCE_NAMES) return@forEach
                        @Suppress("UNCHECKED_CAST")
                        val key = Keys.byName.getValue(name) as Preferences.Key<Any>
                        if (value == null) candidate -= key else candidate[key] = value
                    }
                }
            return decodeWithReport(preferences).settings
        }

        internal fun decodeWithReport(preferences: Preferences): DecodedPreferences {
            val decoder = IndependentPreferenceDecoder(preferences)
            val schemaVersion =
                decoder.read(Keys.schemaVersion, null, { it }) { version ->
                    if (version != null && version < 1) invalidStoredPreference()
                }
            decoder.read(Keys.wordsetDefaultsPolicy, null, { stored ->
                stored.takeIf { it == FRESH_WORDSET_POLICY || it == PRESERVED_WORDSET_POLICY }
                    ?: invalidStoredPreference()
            })
            // Read ahead of the constructor: the replacement's group references are only meaningful
            // against a pattern, so the pair is validated together under the replacement's own key.
            // A corrupt combination is then quarantined like any other key instead of throwing out
            // of the read path.
            // Read ahead for the same reason: the marker's conflict rule is only meaningful against
            // the field map it must not collide with, and the keys that map may hold depend on the
            // mining language.
            val storedLanguage =
                decoder.read(Keys.miningLanguage, LanguageScope.JAPANESE, { stored ->
                    stored.takeIf(LanguageScope.LANGUAGE_CODE::matches) ?: invalidStoredPreference()
                })
            val storedFieldMap =
                decoder.read(Keys.fieldMap, emptyMap(), FieldMapPreferenceCodec::decode) {
                    AppSettingsValidator.validate(AppSettings(language = storedLanguage, fieldMap = it))
                }
            // An earlier built-in default reads as unset (desktop 14aaea729), here and so for every
            // parked language too: a stash entry is restored through this decode.
            val storedSubtitleRegex =
                decoder.read(Keys.subtitleRegexFilter, null, { it }) { value ->
                    value?.let {
                        AppSettingsValidator.validate(AppSettings(subtitleRegexFilter = it))
                    }
                }?.takeUnless { it in EngineDefaults.PREVIOUS_SUBTITLE_REGEX_FILTERS }
            val settings =
                AppSettings(
                    setupWizardSeen = decoder.read(Keys.setupWizardSeen, false, { it }),
                    theme =
                        decoder.read(Keys.themeMode, ThemeMode.SYSTEM, { stored ->
                            ThemeMode.entries.singleOrNull { it.wireValue == stored }
                                ?: invalidStoredPreference()
                        }),
                    lightThemeKey =
                        decoder.read(Keys.themeLightPalette, "light", { stored ->
                            stored.takeIf(ThemePalettes.byKey::containsKey) ?: invalidStoredPreference()
                        }),
                    darkThemeKey =
                        decoder.read(Keys.themeDarkPalette, "dark", { stored ->
                            stored.takeIf(ThemePalettes.byKey::containsKey) ?: invalidStoredPreference()
                        }),
                    dynamicColorEnabled = decoder.read(Keys.themeDynamicColor, false, { it }),
                    deckName =
                        decoder.read(Keys.deckName, null, { it }) { value ->
                            value?.let { AppSettingsValidator.validate(AppSettings(deckName = it)) }
                        },
                    excludedDecks =
                        decoder.read(Keys.excludedDecks, emptyList(), DeckListPreferenceCodec::decode) {
                            AppSettingsValidator.validate(AppSettings(excludedDecks = it))
                        },
                    noteType =
                        decoder.read(Keys.noteType, null, { it }) { value ->
                            value?.let { AppSettingsValidator.validate(AppSettings(noteType = it)) }
                        },
                    fieldMap = storedFieldMap,
                    cardType =
                        decoder.read(Keys.cardType, null, { stored ->
                            CardType.fromWire(stored) ?: invalidStoredPreference()
                        }),
                    cardTypeMarkerField =
                        decoder.read(Keys.cardTypeMarkerField, null, { it }) { value ->
                            value?.let {
                                AppSettingsValidator.validate(
                                    AppSettings(
                                        language = storedLanguage,
                                        fieldMap = storedFieldMap,
                                        cardTypeMarkerField = it,
                                    ),
                                )
                            }
                        },
                    tags =
                        decoder.read(Keys.tags, EngineDefaults.TAGS, { it }) { value ->
                            AppSettingsValidator.validate(AppSettings(tags = value))
                        },
                    audioPaddingSeconds =
                        decoder.validated(Keys.audioPadding) { AppSettings(audioPaddingSeconds = it) },
                    screenshotOffsetSeconds =
                        decoder.validated(Keys.screenshotOffset) {
                            AppSettings(screenshotOffsetSeconds = it)
                        },
                    animatedScreenshotsEnabled =
                        decoder.read(Keys.animatedScreenshots, false, { it }),
                    animatedScreenshotDurationSeconds =
                        decoder.validated(Keys.animatedScreenshotDuration) {
                            AppSettings(animatedScreenshotDurationSeconds = it)
                        },
                    animatedScreenshotQuality =
                        decoder.validated(Keys.animatedScreenshotQuality) {
                            AppSettings(animatedScreenshotQuality = it)
                        },
                    animatedScreenshotMatchAudio =
                        decoder.read(Keys.animatedScreenshotMatchAudio, false, { it }),
                    animatedScreenshotFps =
                        decoder.validated(Keys.animatedScreenshotFps) {
                            AppSettings(animatedScreenshotFps = it)
                        },
                    animatedScreenshotHeight =
                        decoder.validated(Keys.animatedScreenshotHeight) {
                            AppSettings(animatedScreenshotHeight = it)
                        },
                    animatedScreenshotFormat =
                        decoder.read(Keys.animatedScreenshotFormat, null, { stored ->
                            AnimatedScreenshotFormat.entries.singleOrNull { it.wireValue == stored }
                                ?: invalidStoredPreference()
                        }),
                    subtitleOffsetSeconds =
                        decoder.validated(Keys.subtitleOffset) {
                            AppSettings(subtitleOffsetSeconds = it)
                        },
                    audioFormat =
                        decoder.read(Keys.audioFormat, null, { stored ->
                            AudioFormat.entries.singleOrNull { it.wireValue == stored }
                                ?: invalidStoredPreference()
                        }),
                    audioBitrateKbps =
                        decoder.validated(Keys.audioBitrate) { AppSettings(audioBitrateKbps = it) },
                    subtitleRegexFilter = storedSubtitleRegex,
                    subtitleRegexReplacement =
                        decoder.read(Keys.subtitleRegexReplacement, null, { it }) { value ->
                            value?.let {
                                AppSettingsValidator.validate(
                                    AppSettings(
                                        subtitleRegexFilter = storedSubtitleRegex,
                                        subtitleRegexReplacement = it,
                                    ),
                                )
                            }
                        },
                    useSubtitleRegexFilter =
                        decoder.read(Keys.useSubtitleRegexFilter, null, { it }),
                    useBlacklist = decoder.read(Keys.useBlacklist, null, { it }),
                    useWhitelist = decoder.read(Keys.useWhitelist, null, { it }),
                    useKnownWordsDatabase = decoder.read(Keys.useKnownWordsDatabase, null, { it }),
                    excludeHiraganaOnly = decoder.read(Keys.excludeHiraganaOnly, null, { it }),
                    excludeKatakanaOnly = decoder.read(Keys.excludeKatakanaOnly, null, { it }),
                    boldTargetInSentence = decoder.read(Keys.boldTarget, null, { it }),
                    // Explicit, never null; keep in sync with AppSettings.deduplicateSentences.
                    // The literal here is what a fresh install actually gets — the data-class
                    // default is never consulted on this path.
                    deduplicateSentences = decoder.read(Keys.deduplicateSentences, false, { it }),
                    useIPlusOneFilter = decoder.read(Keys.useIPlusOne, null, { it }),
                    sentenceRuleMaxUnknown =
                        decoder.validated(Keys.sentenceRuleMaxUnknown) {
                            AppSettings(sentenceRuleMaxUnknown = it)
                        },
                    maxSentenceDurationSeconds =
                        decoder.validated(Keys.maxSentenceDuration) {
                            AppSettings(maxSentenceDurationSeconds = it)
                        },
                    maxSentenceCharacters =
                        decoder.validated(Keys.maxSentenceCharacters) {
                            AppSettings(maxSentenceCharacters = it)
                        },
                    readingMinimumOccurrence =
                        decoder.validated(Keys.readingMinimumOccurrence) {
                            AppSettings(readingMinimumOccurrence = it)
                        },
                    maxFrequencyRank =
                        decoder.validated(Keys.maxFrequencyRank) { AppSettings(maxFrequencyRank = it) },
                    minFrequencyRank =
                        decoder.validated(Keys.minFrequencyRank) { AppSettings(minFrequencyRank = it) },
                    frequencyKeepUnranked = decoder.read(Keys.frequencyKeepUnranked, null, { it }),
                    knownWordsMatchKanaVariants =
                        decoder.read(Keys.knownWordsMatchKanaVariants, null, { it }),
                    scriptVariant =
                        decoder.read(Keys.scriptVariant, null, { it }) { value ->
                            value?.let { AppSettingsValidator.validate(AppSettings(scriptVariant = it)) }
                        },
                    readingToneColor = decoder.read(Keys.readingToneColor, null, { it }),
                    strictCardOrder = decoder.read(Keys.strictCardOrder, null, { it }),
                    mergeIncompleteCues = decoder.read(Keys.mergeIncompleteCues, null, { it }),
                    pickBestSentence = decoder.read(Keys.pickBestSentence, null, { it }),
                    skipOpeningEnding = decoder.read(Keys.skipOpeningEnding, null, { it }),
                    normalizeAudioLoudness = decoder.read(Keys.normalizeAudioLoudness, null, { it }),
                    cropMangaToText = decoder.read(Keys.cropMangaToText, null, { it }),
                    knownFromReviewedCards = decoder.read(Keys.knownFromReviewedCards, null, { it }),
                    ignoreSuspendedCards = decoder.read(Keys.ignoreSuspendedCards, null, { it }),
                    mineNumberCounters = decoder.read(Keys.mineNumberCounters, null, { it }),
                    mineGrammarPoints = decoder.read(Keys.mineGrammarPoints, null, { it }),
                    mineInterjections = decoder.read(Keys.mineInterjections, null, { it }),
                    mineTeAuxiliaries = decoder.read(Keys.mineTeAuxiliaries, null, { it }),
                    secondarySubtitleEnabled =
                        decoder.read(Keys.secondarySubtitleEnabled, false, { it }),
                    pitchCategoryFormat =
                        decoder.read(Keys.pitchCategoryFormat, null, { stored ->
                            PitchCategoryFormat.entries.singleOrNull { it.wireValue == stored }
                                ?: invalidStoredPreference()
                        }),
                    maxParallelWorkers =
                        decoder.validated(Keys.maxParallelWorkers) {
                            AppSettings(maxParallelWorkers = it)
                        },
                    dictionarySources =
                        decoder.read(
                            Keys.dictionarySources,
                            emptyList(),
                            ResourceSelectionPreferenceCodec::decode,
                        ) { AppSettingsValidator.validate(AppSettings(dictionarySources = it)) },
                    frequencySources =
                        decoder.read(
                            Keys.frequencySources,
                            emptyList(),
                            ResourceSelectionPreferenceCodec::decode,
                        ) { AppSettingsValidator.validate(AppSettings(frequencySources = it)) },
                    pitchSources =
                        decoder.read(
                            Keys.pitchSources,
                            emptyList(),
                            ResourceSelectionPreferenceCodec::decode,
                        ) { AppSettingsValidator.validate(AppSettings(pitchSources = it)) },
                    audioPacks =
                        decoder.read(
                            Keys.audioPacks,
                            emptyList(),
                            ResourceSelectionPreferenceCodec::decode,
                        ) { AppSettingsValidator.validate(AppSettings(audioPacks = it)) },
                    enabledWordsets = decodeEnabledWordsets(preferences, decoder),
                    readingTtsEnabled = decoder.read(Keys.readingTtsEnabled, false, { it }),
                    // Desktop's default, so an upgrader is opted in as a desktop user is.
                    autoUpdateDictionaries = decoder.read(Keys.autoUpdateDictionaries, true, { it }),
                    language = storedLanguage,
                    languageStash =
                        decoder.read(
                            Keys.languageStash,
                            emptyMap(),
                            LanguageStashPreferenceCodec::decode,
                        ),
                )
            return DecodedPreferences(
                settings = AppSettingsValidator.validate(settings),
                invalidKeys = decoder.invalidKeys,
                schemaVersion = schemaVersion,
            )
        }

        private fun readSchemaVersion(preferences: Preferences): Int? =
            try {
                preferences[Keys.schemaVersion]
            } catch (_: ClassCastException) {
                null
            }

        private fun readWordsetPolicy(preferences: Preferences): String? =
            try {
                preferences[Keys.wordsetDefaultsPolicy]?.takeIf {
                    it == FRESH_WORDSET_POLICY || it == PRESERVED_WORDSET_POLICY
                }
            } catch (_: ClassCastException) {
                null
            }

        private fun decodeEnabledWordsets(
            preferences: Preferences,
            decoder: IndependentPreferenceDecoder,
        ): List<String> {
            val decoded =
                when {
                    preferences.contains(Keys.enabledWordsets) ->
                        decoder.read(
                            Keys.enabledWordsets,
                            emptyList(),
                            EnabledWordsetPreferenceCodec::decode,
                        )
                    preferences.contains(Keys.legacyExcludedWordsets) ->
                        decoder.read(
                            Keys.legacyExcludedWordsets,
                            emptyList(),
                            { raw ->
                                ResourceSelectionPreferenceCodec
                                    .decode(raw)
                                    .filter(ResourceChainSelection::enabled)
                                    .map(ResourceChainSelection::resourceId)
                            },
                        )
                    preferences.asMap().isEmpty() -> AppSettings.DEFAULT_ENABLED_WORDSETS
                    else -> emptyList()
                }
            AppSettingsValidator.validate(AppSettings(enabledWordsets = decoded))
            return decoded
        }

        private fun MutablePreferences.setByName(
            name: String,
            value: Any,
        ) {
            @Suppress("UNCHECKED_CAST")
            this[Keys.byName.getValue(name) as Preferences.Key<Any>] = value
        }

        private fun <T : Any> MutablePreferences.setOrRemove(
            key: Preferences.Key<T>,
            value: T?,
        ) {
            if (value == null) remove(key) else this[key] = value
        }

        private class IndependentPreferenceDecoder(private val preferences: Preferences) {
            private val mutableInvalidKeys = linkedSetOf<Preferences.Key<*>>()
            val invalidKeys: Set<Preferences.Key<*>>
                get() = mutableInvalidKeys

            fun <T : Any, R> read(
                key: Preferences.Key<T>,
                default: R,
                decode: (T) -> R,
                validate: (R) -> Unit = {},
            ): R {
                return try {
                    val stored = preferences[key] ?: return default
                    decode(stored).also(validate)
                } catch (_: ClassCastException) {
                    mutableInvalidKeys += key
                    default
                } catch (_: InvalidAppSettingException) {
                    mutableInvalidKeys += key
                    default
                }
            }

            fun <T : Any> validated(
                key: Preferences.Key<T>,
                setting: (T) -> AppSettings,
            ): T? =
                read(key, null, { it }) { value ->
                    value?.let { AppSettingsValidator.validate(setting(it)) }
                }
        }

        internal data class DecodedPreferences(
            val settings: AppSettings,
            val invalidKeys: Set<Preferences.Key<*>>,
            val schemaVersion: Int?,
        )

        private fun invalidStoredPreference(): Nothing =
            throw InvalidAppSettingException("Saved setting is invalid")

        private object Keys {
            private val registered = linkedSetOf<Preferences.Key<*>>()

            private fun <T : Any> register(key: Preferences.Key<T>): Preferences.Key<T> =
                key.also { registered += it }

            val schemaVersion = register(intPreferencesKey("settings_schema_version"))
            val setupWizardSeen = register(booleanPreferencesKey("setup_wizard_seen"))
            val themeMode = register(stringPreferencesKey("theme_mode"))
            val themeLightPalette = register(stringPreferencesKey("theme_light_palette"))
            val themeDarkPalette = register(stringPreferencesKey("theme_dark_palette"))
            val themeDynamicColor = register(booleanPreferencesKey("theme_dynamic_color"))
            val deckName = register(stringPreferencesKey("deck_name"))
            val excludedDecks = register(stringPreferencesKey("excluded_decks_v1"))
            val noteType = register(stringPreferencesKey("note_type"))
            val fieldMap = register(stringPreferencesKey("field_map_v1"))
            val cardType = register(stringPreferencesKey("card_type"))
            val cardTypeMarkerField = register(stringPreferencesKey("card_type_marker_field"))
            val tags = register(stringPreferencesKey("tags"))
            val audioPadding = register(doublePreferencesKey("audio_padding_seconds"))
            val screenshotOffset = register(doublePreferencesKey("screenshot_offset_seconds"))
            val animatedScreenshots = register(booleanPreferencesKey("screenshot_animated_enabled"))
            val animatedScreenshotDuration =
                register(doublePreferencesKey("screenshot_animated_duration_seconds"))
            val animatedScreenshotQuality = register(intPreferencesKey("screenshot_animated_quality"))
            val animatedScreenshotMatchAudio =
                register(booleanPreferencesKey("screenshot_animated_match_audio"))
            val animatedScreenshotFps = register(intPreferencesKey("screenshot_animated_fps"))
            val animatedScreenshotHeight = register(intPreferencesKey("screenshot_animated_height"))
            val animatedScreenshotFormat = register(stringPreferencesKey("screenshot_animated_format"))
            val subtitleOffset = register(doublePreferencesKey("subtitle_offset_seconds"))
            val audioFormat = register(stringPreferencesKey("audio_format"))
            val audioBitrate = register(intPreferencesKey("audio_bitrate_kbps"))
            val subtitleRegexFilter = register(stringPreferencesKey("subtitle_regex_filter"))
            val subtitleRegexReplacement =
                register(stringPreferencesKey("subtitle_regex_replacement"))
            val useSubtitleRegexFilter =
                register(booleanPreferencesKey("use_subtitle_regex_filter"))
            val useBlacklist = register(booleanPreferencesKey("use_blacklist"))
            val useWhitelist = register(booleanPreferencesKey("use_whitelist"))
            val useKnownWordsDatabase = register(booleanPreferencesKey("use_known_words_database"))
            val excludeHiraganaOnly = register(booleanPreferencesKey("exclude_hiragana_only"))
            val excludeKatakanaOnly = register(booleanPreferencesKey("exclude_katakana_only"))
            val boldTarget = register(booleanPreferencesKey("bold_target"))
            val deduplicateSentences = register(booleanPreferencesKey("deduplicate_sentences"))
            val useIPlusOne = register(booleanPreferencesKey("use_i_plus_one"))
            val sentenceRuleMaxUnknown = register(intPreferencesKey("sentence_rule_max_unknown"))
            // Folded into the two caps by the schema 3 migration; never written again.
            val legacyUseSentenceLength = booleanPreferencesKey("use_sentence_length")
            val maxSentenceDuration = register(doublePreferencesKey("max_sentence_duration_seconds"))
            val maxSentenceCharacters = register(intPreferencesKey("max_sentence_characters"))
            val readingMinimumOccurrence = register(intPreferencesKey("reading_minimum_occurrence"))
            val maxFrequencyRank = register(intPreferencesKey("max_frequency_rank"))
            val minFrequencyRank = register(intPreferencesKey("min_frequency_rank"))
            val frequencyKeepUnranked = register(booleanPreferencesKey("frequency_keep_unranked"))
            val knownWordsMatchKanaVariants =
                register(booleanPreferencesKey("known_words_match_kana_variants"))
            val scriptVariant = register(stringPreferencesKey("script_variant"))
            val readingToneColor = register(booleanPreferencesKey("reading_tone_color"))
            val strictCardOrder = register(booleanPreferencesKey("strict_card_order"))
            val mergeIncompleteCues = register(booleanPreferencesKey("merge_incomplete_cues"))
            val pickBestSentence = register(booleanPreferencesKey("pick_best_sentence"))
            val skipOpeningEnding = register(booleanPreferencesKey("skip_opening_ending"))
            val normalizeAudioLoudness = register(booleanPreferencesKey("normalize_audio_loudness"))
            val cropMangaToText = register(booleanPreferencesKey("crop_manga_to_text"))
            val knownFromReviewedCards = register(booleanPreferencesKey("known_from_reviewed_cards"))
            val ignoreSuspendedCards = register(booleanPreferencesKey("ignore_suspended_cards"))
            val mineNumberCounters = register(booleanPreferencesKey("mine_number_counters"))
            val mineGrammarPoints = register(booleanPreferencesKey("mine_grammar_points"))
            val mineInterjections = register(booleanPreferencesKey("mine_interjections"))
            val mineTeAuxiliaries = register(booleanPreferencesKey("mine_te_auxiliaries"))
            val secondarySubtitleEnabled =
                register(booleanPreferencesKey("secondary_subtitle_enabled"))
            val pitchCategoryFormat = register(stringPreferencesKey("pitch_category_format"))
            val maxParallelWorkers = register(intPreferencesKey("max_parallel_workers"))
            val dictionarySources = register(stringPreferencesKey("dictionary_sources_v1"))
            val frequencySources = register(stringPreferencesKey("frequency_sources_v1"))
            val pitchSources = register(stringPreferencesKey("pitch_sources_v1"))
            val audioPacks = register(stringPreferencesKey("audio_packs_v1"))
            val enabledWordsets = register(stringPreferencesKey("enabled_wordsets_v2"))
            val wordsetDefaultsPolicy = register(stringPreferencesKey("wordset_defaults_policy"))
            val legacyExcludedWordsets = stringPreferencesKey("excluded_wordsets_v1")
            val legacyAllowDuplicateCards = booleanPreferencesKey("allow_duplicate_cards")

            // Desktop v3.8.0 removed the online Jisho fallback; dropped by presence, never read.
            val legacyJishoEnabled = booleanPreferencesKey("jisho_enabled")

            val readingTtsEnabled = register(booleanPreferencesKey("reading_tts_enabled"))
            val autoUpdateDictionaries = register(booleanPreferencesKey("auto_update_dictionaries"))
            val miningLanguage = register(stringPreferencesKey("mining_language"))
            val languageStash = register(stringPreferencesKey("language_stash_v1"))

            val all: Set<Preferences.Key<*>>
                get() = registered

            val byName: Map<String, Preferences.Key<*>> by lazy { registered.associateBy { it.name } }
        }
    }
}

private object AppSettingsPreferencesMigration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        DataStoreAppSettingsRepository.migrationRequired(currentData)

    override suspend fun migrate(currentData: Preferences): Preferences =
        DataStoreAppSettingsRepository.migratePreferences(currentData)

    override suspend fun cleanUp() = Unit
}

/** Canonical storage for Anki deck names. Newlines/control characters are rejected upstream. */
internal object DeckListPreferenceCodec {
    private const val HEADER = "deck-list-v1"
    private const val MAX_ENTRIES = 256
    private const val MAX_BYTES = 65_805

    fun encode(values: List<String>): String? {
        if (values.isEmpty()) return null
        AppSettingsValidator.validate(AppSettings(excludedDecks = values))
        val encoded = HEADER + "\n" + values.joinToString(separator = "\n", postfix = "\n")
        if (values.size > MAX_ENTRIES || encoded.toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
            throw InvalidAppSettingException("Saved excluded decks are invalid")
        }
        return encoded
    }

    fun decode(raw: String?): List<String> {
        if (raw == null) return emptyList()
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_BYTES || !raw.endsWith('\n')) {
            throw InvalidAppSettingException("Saved excluded decks are invalid")
        }
        val lines = raw.split('\n')
        if (lines.firstOrNull() != HEADER || lines.lastOrNull() != "") {
            throw InvalidAppSettingException("Saved excluded decks are invalid")
        }
        return lines.drop(1).dropLast(1).also { values ->
            if (values.size !in 1..MAX_ENTRIES) {
                throw InvalidAppSettingException("Saved excluded decks are invalid")
            }
            AppSettingsValidator.validate(AppSettings(excludedDecks = values))
        }
    }
}

/** Explicit empty-capable v2 storage; absence is never overloaded as a user choice. */
internal object EnabledWordsetPreferenceCodec {
    private const val HEADER = "enabled-wordsets-v1"
    private const val MAX_ENTRIES = 32
    private val RESOURCE_ID = Regex("(?!.*(?:\\.\\.|--))[a-z0-9](?:[a-z0-9._-]{0,62}[a-z0-9])?")

    fun encode(values: List<String>): String {
        if (
            values.size > MAX_ENTRIES ||
                values.distinct().size != values.size ||
                values.any { !RESOURCE_ID.matches(it) }
        ) {
            throw InvalidAppSettingException("Saved enabled wordsets are invalid")
        }
        return HEADER + "\n" + values.joinToString(separator = "\n", postfix = if (values.isEmpty()) "" else "\n")
    }

    fun decode(raw: String): List<String> {
        if (raw.toByteArray(Charsets.US_ASCII).size > 4096 || !raw.startsWith("$HEADER\n")) {
            throw InvalidAppSettingException("Saved enabled wordsets are invalid")
        }
        val body = raw.removePrefix("$HEADER\n")
        val values = if (body.isEmpty()) emptyList() else body.removeSuffix("\n").split('\n')
        if (body.isNotEmpty() && !body.endsWith('\n')) {
            throw InvalidAppSettingException("Saved enabled wordsets are invalid")
        }
        AppSettingsValidator.validate(AppSettings(enabledWordsets = values))
        return values
    }
}

/** Canonical, bounded ASCII encoding for ordered resource choices stored in Preferences DataStore. */
internal object ResourceSelectionPreferenceCodec {
    private const val HEADER = "resource-selection-v1"
    private const val MAX_ENTRIES = 128
    private const val MAX_BYTES = 16 * 1024
    private val RESOURCE_ID = Regex("(?!.*(?:\\.\\.|--))[a-z0-9](?:[a-z0-9._-]{0,62}[a-z0-9])?")

    fun encode(values: List<ResourceChainSelection>): String? {
        if (values.isEmpty()) return null
        if (
            values.size > MAX_ENTRIES ||
                values.map(ResourceChainSelection::resourceId).distinct().size != values.size ||
                values.any { !RESOURCE_ID.matches(it.resourceId) }
        ) {
            throw InvalidAppSettingException("Saved resource choices are invalid")
        }
        val encoded =
            buildString {
                append(HEADER)
                append('\n')
                values.forEach { selection ->
                    append(if (selection.enabled) '+' else '-')
                    append(selection.resourceId)
                    append('\n')
                }
            }
        if (encoded.toByteArray(Charsets.US_ASCII).size > MAX_BYTES) {
            throw InvalidAppSettingException("Saved resource choices are invalid")
        }
        return encoded
    }

    fun decode(raw: String?): List<ResourceChainSelection> {
        if (raw == null) return emptyList()
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_BYTES || !raw.endsWith('\n')) {
            throw InvalidAppSettingException("Saved resource choices are invalid")
        }
        val lines = raw.split('\n')
        if (lines.firstOrNull() != HEADER || lines.lastOrNull() != "") {
            throw InvalidAppSettingException("Saved resource choices are invalid")
        }
        val entries = lines.drop(1).dropLast(1)
        if (entries.size !in 1..MAX_ENTRIES) {
            throw InvalidAppSettingException("Saved resource choices are invalid")
        }
        val decoded =
            entries.map { line ->
                if (line.length < 2 || line[0] !in setOf('+', '-')) {
                    throw InvalidAppSettingException("Saved resource choices are invalid")
                }
                val id = line.substring(1)
                if (!RESOURCE_ID.matches(id)) {
                    throw InvalidAppSettingException("Saved resource choices are invalid")
                }
                ResourceChainSelection(id, enabled = line[0] == '+')
            }
        if (decoded.map(ResourceChainSelection::resourceId).distinct().size != decoded.size) {
            throw InvalidAppSettingException("Saved resource choices are invalid")
        }
        return decoded
    }
}

/**
 * Canonical, bounded encoding for the user field map stored in Preferences DataStore.
 *
 * One `key=value` line per entry after a version header. Logical keys never contain `=` or a
 * newline and validated field-name values never contain control characters, so splitting on the
 * first `=` round-trips every accepted map. Key/value semantics are enforced by the validator, not
 * here; this codec only owns the serialization.
 */
internal object FieldMapPreferenceCodec {
    private const val HEADER = "field-map-v1"
    private const val MAX_ENTRIES = 128
    private const val MAX_BYTES = 16 * 1024

    fun encode(values: Map<String, String>): String? {
        if (values.isEmpty()) return null
        if (values.size > MAX_ENTRIES) {
            throw InvalidAppSettingException("Saved field map is invalid")
        }
        val encoded =
            buildString {
                append(HEADER)
                append('\n')
                values.forEach { (key, value) ->
                    append(key)
                    append('=')
                    append(value)
                    append('\n')
                }
            }
        if (encoded.toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
            throw InvalidAppSettingException("Saved field map is invalid")
        }
        return encoded
    }

    fun decode(raw: String?): Map<String, String> {
        if (raw == null) return emptyMap()
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_BYTES || !raw.endsWith('\n')) {
            throw InvalidAppSettingException("Saved field map is invalid")
        }
        val lines = raw.split('\n')
        if (lines.firstOrNull() != HEADER || lines.lastOrNull() != "") {
            throw InvalidAppSettingException("Saved field map is invalid")
        }
        val entries = lines.drop(1).dropLast(1)
        if (entries.size > MAX_ENTRIES) {
            throw InvalidAppSettingException("Saved field map is invalid")
        }
        val decoded = linkedMapOf<String, String>()
        entries.forEach { line ->
            val separator = line.indexOf('=')
            if (separator < 1) {
                throw InvalidAppSettingException("Saved field map is invalid")
            }
            val key = line.substring(0, separator)
            val value = line.substring(separator + 1)
            if (decoded.put(key, value) != null) {
                throw InvalidAppSettingException("Saved field map is invalid")
            }
        }
        return decoded
    }
}
