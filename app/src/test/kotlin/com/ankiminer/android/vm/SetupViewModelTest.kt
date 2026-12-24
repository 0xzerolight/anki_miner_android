package com.ankiminer.android.vm

import androidx.lifecycle.SavedStateHandle
import com.ankiminer.android.MainDispatcherRule
import com.ankiminer.android.R
import com.ankiminer.android.anki.provider.AnkiProviderReadiness
import com.ankiminer.android.anki.provider.AnkiRecoveryReadiness
import com.ankiminer.android.anki.provider.ModelSummary
import com.ankiminer.android.anki.provider.NoteTypeFill
import com.ankiminer.android.anki.provider.NoteTypeFillSource
import com.ankiminer.android.anki.provider.NoteTypePreset
import com.ankiminer.android.data.RuntimeWorkCoordinator
import com.ankiminer.android.data.anki.AnkiSetupManager
import com.ankiminer.android.data.anki.AnkiSetupManagerState
import com.ankiminer.android.data.resources.AudioPackCandidate
import com.ankiminer.android.data.resources.FrequencySourceFormat
import com.ankiminer.android.data.resources.InstalledAudioPack
import com.ankiminer.android.data.resources.InstalledDictionary
import com.ankiminer.android.data.resources.InstalledFrequencySource
import com.ankiminer.android.data.resources.InstalledPitchSource
import com.ankiminer.android.data.resources.InstalledResourceKind
import com.ankiminer.android.data.resources.InstalledUniDic
import com.ankiminer.android.data.resources.ResourceDeleteTarget
import com.ankiminer.android.data.resources.KnownWordsResetScope
import com.ankiminer.android.data.resources.KnownWordsSourceFormat
import com.ankiminer.android.data.resources.WordListKind
import com.ankiminer.android.data.resources.PitchAccentSourceFormat
import com.ankiminer.android.data.resources.KnownWordsFailureOperation
import com.ankiminer.android.data.resources.ResourceFailure
import com.ankiminer.android.data.resources.ResourceFailureAction
import com.ankiminer.android.data.resources.ResourceFailureOrigin
import com.ankiminer.android.data.resources.ResourceFailureRetry
import com.ankiminer.android.data.resources.ResourceManager
import com.ankiminer.android.data.resources.ResourceManagerState
import com.ankiminer.android.data.resources.ResourceImportFileKind
import com.ankiminer.android.data.resources.ResourceStartupReadiness
import com.ankiminer.android.data.resources.RetainedResourceImport
import com.ankiminer.android.data.resources.detectResourceImportFileKind
import com.ankiminer.android.data.settings.AppSettings
import com.ankiminer.android.data.settings.AppSettingsRepository
import com.ankiminer.android.data.settings.AppSettingsValidator
import com.ankiminer.android.data.settings.CardType
import com.ankiminer.android.data.settings.LanguageProfileFixtures
import com.ankiminer.android.data.settings.LanguageProfileSource
import com.ankiminer.android.data.settings.PitchCategoryFormat
import com.ankiminer.android.engine.PythonRuntimeReadiness
import com.ankiminer.android.mining.AnkiMiningTargetReadiness
import com.ankiminer.android.mining.MiningRunAdmissionState
import com.ankiminer.android.mining.NotificationPermissionReadiness
import com.ankiminer.android.localization.testStringResourceResolver
import com.ankiminer.android.media.SafAccessException
import com.ankiminer.android.media.SafAccessFailureKind
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SetupViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun `new custom dictionary import derives its slot and advances to the next free suffix`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources =
                FakeResourceManager().apply {
                    customDictionaryDerivedSlot = "fixture-dictionary-2026-08"
                    setInstalledDictionaries(
                        listOf(
                            installedDictionary("fixture-dictionary-2026-08", "First"),
                            installedDictionary("fixture-dictionary-2026-08-2", "Second"),
                        ),
                    )
                }
            val model =
                viewModel(
                    repository = FakeSettingsRepository(AppSettings()),
                    setup = FakeAnkiSetupManager(emptyList()),
                    resources = resources,
                )
            advanceUntilIdle()

            assertTrue(model.beginCustomDictionaryPicker())
            model.onCustomDictionaryPicked("content://test/fixture.zip")
            advanceUntilIdle()

            assertEquals(listOf("content://test/fixture.zip"), resources.customDictionaryPreflights)
            assertEquals(
                listOf(Triple("content://test/fixture.zip", "fixture-dictionary-2026-08-3", false)),
                resources.customDictionaryImports,
            )
            assertNull(model.uiState.value.pendingReplace)
        }

    @Test
    fun `new custom dictionary skips a slot another language holds`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources =
                FakeResourceManager().apply {
                    customDictionaryDerivedSlot = "fixture-dictionary-2026-08"
                    setInstalledDictionaries(
                        listOf(installedDictionary("fixture-dictionary-2026-08", "Japanese copy")),
                    )
                }
            val model =
                viewModel(
                    repository = FakeSettingsRepository(AppSettings(language = "he")),
                    setup = FakeAnkiSetupManager(emptyList()),
                    resources = resources,
                )
            advanceUntilIdle()

            assertTrue(model.beginCustomDictionaryPicker())
            model.onCustomDictionaryPicked("content://test/fixture.zip")
            advanceUntilIdle()

            assertEquals(
                listOf(Triple("content://test/fixture.zip", "fixture-dictionary-2026-08-2", false)),
                resources.customDictionaryImports,
            )
        }

    @Test
    fun `per-row custom dictionary replacement pins the installed slot`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources =
                FakeResourceManager().apply {
                    setInstalledDictionaries(
                        listOf(installedDictionary("legacy-slot", "Legacy dictionary", valid = false)),
                    )
                }
            val model =
                viewModel(
                    repository = FakeSettingsRepository(AppSettings()),
                    setup = FakeAnkiSetupManager(emptyList()),
                    resources = resources,
                )
            advanceUntilIdle()

            assertTrue(model.beginCustomDictionaryReplacementPicker("legacy-slot"))
            model.onCustomDictionaryPicked("content://test/replacement.zip")
            advanceUntilIdle()

            assertEquals(emptyList<String>(), resources.customDictionaryPreflights)
            val pending = requireNotNull(model.uiState.value.pendingReplace)
            assertEquals(ResourceReplaceKind.CUSTOM_DICTIONARY, pending.kind)
            assertEquals("legacy-slot", pending.identity)
            assertEquals("Legacy dictionary", pending.installedLabel)

            model.confirmPendingReplace()
            advanceUntilIdle()

            assertEquals(
                listOf(Triple("content://test/replacement.zip", "legacy-slot", true)),
                resources.customDictionaryImports,
            )
        }

    @Test
    fun `per-row custom dictionary replacement dispatches while startup recovery has failed`() =
        runTest(mainDispatcherRule.dispatcher) {
            // Issue #13: a schema-stale custom slot leaves startup FAILED; replacing
            // that slot is the repair, so the picker flow must not park on READY.
            val resources =
                FakeResourceManager().apply {
                    setInstalledDictionaries(
                        listOf(installedDictionary("legacy-slot", "Legacy dictionary", valid = false)),
                    )
                    setStartupReadiness(ResourceStartupReadiness.FAILED)
                }
            val model =
                viewModel(
                    repository = FakeSettingsRepository(AppSettings()),
                    setup = FakeAnkiSetupManager(emptyList()),
                    resources = resources,
                )
            advanceUntilIdle()

            assertTrue(model.beginCustomDictionaryReplacementPicker("legacy-slot"))
            model.onCustomDictionaryPicked("content://test/replacement.zip")
            advanceUntilIdle()

            val pending = requireNotNull(model.uiState.value.pendingReplace)
            assertEquals(ResourceReplaceKind.CUSTOM_DICTIONARY, pending.kind)
            assertEquals("legacy-slot", pending.identity)

            model.confirmPendingReplace()
            advanceUntilIdle()

            assertEquals(
                listOf(Triple("content://test/replacement.zip", "legacy-slot", true)),
                resources.customDictionaryImports,
            )
            // The pending picker slot must not leak: a later replacement attempt
            // still gets the picker.
            assertTrue(model.beginCustomDictionaryReplacementPicker("legacy-slot"))
        }

    @Test
    fun `plain custom dictionary add stays parked while startup recovery has failed`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources =
                FakeResourceManager().apply {
                    setStartupReadiness(ResourceStartupReadiness.FAILED)
                }
            val model =
                viewModel(
                    repository = FakeSettingsRepository(AppSettings()),
                    setup = FakeAnkiSetupManager(emptyList()),
                    resources = resources,
                )
            advanceUntilIdle()

            assertTrue(model.beginCustomDictionaryPicker())
            model.onCustomDictionaryPicked("content://test/fixture.zip")
            advanceUntilIdle()

            // Preflight is deliberately readiness-free, but the import itself must
            // stay parked until startup recovery succeeds.
            assertEquals(listOf("content://test/fixture.zip"), resources.customDictionaryPreflights)
            assertTrue(resources.customDictionaryImports.isEmpty())
        }

    @Test
    fun `any picked pitch file replaces the unreadable source while startup recovery has failed`() =
        runTest(mainDispatcherRule.dispatcher) {
            // An unreadable slot is listed under its id, so the file name need not match it.
            val resources =
                FakeResourceManager().apply {
                    setInstalledPitchSources(
                        listOf(
                            installedPitch("nhk", "NHK"),
                            installedPitch("kanjium", "kanjium").copy(schemaOk = false),
                        ),
                    )
                    setStartupReadiness(ResourceStartupReadiness.FAILED)
                    setImportDocument("content://test/pitch.csv", "Accents 2026.csv")
                }
            val model =
                viewModel(
                    repository = FakeSettingsRepository(AppSettings()),
                    setup = FakeAnkiSetupManager(emptyList()),
                    resources = resources,
                )
            advanceUntilIdle()

            assertTrue(model.beginPitchPicker())
            model.onPitchPicked("content://test/pitch.csv")
            advanceUntilIdle()

            val pending = requireNotNull(model.uiState.value.pendingReplace)
            assertEquals(ResourceReplaceKind.PITCH, pending.kind)
            assertEquals("kanjium", pending.identity)

            model.confirmPendingReplace()
            advanceUntilIdle()

            assertEquals(listOf("content://test/pitch.csv" to true), resources.pitchImports)
            assertEquals(listOf("Accents 2026"), resources.pitchSourceNames)
            assertTrue(model.beginPitchPicker())
        }

    @Test
    fun `first pitch import stays parked while startup recovery has failed`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources =
                FakeResourceManager().apply {
                    setStartupReadiness(ResourceStartupReadiness.FAILED)
                }
            val model =
                viewModel(
                    repository = FakeSettingsRepository(AppSettings()),
                    setup = FakeAnkiSetupManager(emptyList()),
                    resources = resources,
                )
            advanceUntilIdle()

            assertTrue(model.beginPitchPicker())
            model.onPitchPicked("content://test/pitch.csv")
            advanceUntilIdle()

            assertTrue(resources.pitchImports.isEmpty())
            assertNull(model.uiState.value.pendingReplace)
        }

    @Test
    fun `picker result after recreation keeps the launched frequency import metadata`() =
        runTest(mainDispatcherRule.dispatcher) {
            val savedState = SavedStateHandle()
            val resources = FakeResourceManager()
            val repository = FakeSettingsRepository(AppSettings())
            val original =
                viewModel(
                    repository = repository,
                    setup = FakeAnkiSetupManager(emptyList()),
                    resources = resources,
                    savedStateHandle = savedState,
                )
            advanceUntilIdle()
            assertTrue(original.beginFrequencyPicker())

            val restored =
                viewModel(
                    repository = repository,
                    setup = FakeAnkiSetupManager(emptyList()),
                    resources = resources,
                    savedStateHandle = savedState,
                )
            advanceUntilIdle()
            restored.onFrequencyPicked("content://test/frequency.tsv")
            advanceUntilIdle()

            assertEquals(
                listOf(Triple("content://test/frequency.tsv", "frequency", false)),
                resources.frequencyImports,
            )
            assertEquals(listOf("frequency"), resources.frequencySourceNames)
            assertEquals(listOf(FrequencySourceFormat.TSV), resources.frequencyFormats)
        }

    @Test
    fun `resource picker retention failures publish actionable failures for every picker`() =
        runTest(mainDispatcherRule.dispatcher) {
            val pickers =
                listOf<Pair<ResourceFailureOrigin, (SetupViewModel, String) -> Unit>>(
                    ResourceFailureOrigin.CUSTOM_DICTIONARY to
                        { model, uri -> model.onCustomDictionaryPicked(uri) },
                    ResourceFailureOrigin.FREQUENCY to
                        { model, uri -> model.onFrequencyPicked(uri) },
                    ResourceFailureOrigin.PITCH to
                        { model, uri -> model.onPitchPicked(uri) },
                    ResourceFailureOrigin.KNOWN_WORDS to
                        { model, uri -> model.onKnownWordsPicked(uri) },
                )
            val failures =
                listOf(
                    Triple(
                        SafAccessFailureKind.PERMISSION_REVOKED,
                        "saf_permission_not_granted",
                        R.string.resource_failure_saf_permission,
                    ),
                    Triple(
                        SafAccessFailureKind.PROVIDER_UNAVAILABLE,
                        "saf_provider_unavailable",
                        R.string.resource_failure_saf_provider,
                    ),
                    Triple(
                        SafAccessFailureKind.INVALID_URI,
                        "saf_uri_invalid",
                        R.string.resource_failure_saf_uri,
                    ),
                )

            pickers.forEachIndexed { pickerIndex, (origin, pick) ->
                failures.forEachIndexed { failureIndex, (kind, code, messageResource) ->
                    val resources =
                        FakeResourceManager().apply {
                            retainFailure = SafAccessException(kind, "injected")
                        }
                    val model =
                        viewModel(
                            FakeSettingsRepository(AppSettings()),
                            FakeAnkiSetupManager(emptyList()),
                            resources,
                        )
                    advanceUntilIdle()

                    pick(model, "content://failure-$pickerIndex-$failureIndex")
                    advanceUntilIdle()

                    val failure = requireNotNull(model.uiState.value.failure)
                    assertEquals(code, failure.code)
                    assertEquals("resource:$messageResource", failure.message)
                    assertEquals(origin, failure.origin)
                    assertEquals(ResourceFailureAction.CHOOSE_ANOTHER, failure.retry.action)
                    assertEquals(
                        if (origin == ResourceFailureOrigin.KNOWN_WORDS) {
                            KnownWordsFailureOperation.PREVIEW
                        } else {
                            null
                        },
                        failure.knownWordsOperation,
                    )
                }
            }
        }

    @Test
    fun `a picker retention in flight owns the shared pending slot`() =
        runTest(mainDispatcherRule.dispatcher) {
            val frequencyRetentionStarted = CompletableDeferred<Unit>()
            val allowFrequencyRetention = CompletableDeferred<Unit>()
            val resources =
                FakeResourceManager().apply {
                    retainGate = { uri ->
                        if (uri == "content://frequency.csv") {
                            frequencyRetentionStarted.complete(Unit)
                            allowFrequencyRetention.await()
                        }
                    }
                    setImportDocument("content://frequency.csv", "Frequency.csv")
                    setImportDocument("content://pitch.csv", "Pitch.csv")
                }
            val model =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    resources,
                )
            advanceUntilIdle()

            assertTrue(model.beginFrequencyPicker())
            model.onFrequencyPicked("content://frequency.csv")
            runCurrent()
            assertTrue(frequencyRetentionStarted.isCompleted)

            assertFalse(model.beginPitchPicker())
            model.onPitchPicked("content://pitch.csv")
            runCurrent()

            assertEquals(listOf("content://frequency.csv"), resources.retainedResourceImports)
            allowFrequencyRetention.complete(Unit)
            advanceUntilIdle()

            assertEquals(
                listOf(Triple("content://frequency.csv", "frequency", false)),
                resources.frequencyImports,
            )
            assertTrue(resources.pitchImports.isEmpty())
            assertTrue(resources.releasedResourceImports.isEmpty())
        }

    @Test
    fun `requesting a delete stages the confirmation and deletes nothing`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources = FakeResourceManager()
            resources.setInstalledPitchSources(listOf(installedPitch("kanjium", "Kanjium")))
            val model =
                viewModel(
                    repository = FakeSettingsRepository(AppSettings()),
                    setup = FakeAnkiSetupManager(emptyList()),
                    resources = resources,
                )
            advanceUntilIdle()

            model.requestResourceDelete(InstalledResourceKind.PITCH, "kanjium")
            advanceUntilIdle()

            val pending = requireNotNull(model.uiState.value.pendingDelete)
            assertEquals(InstalledResourceKind.PITCH, pending.kind)
            assertEquals("kanjium", pending.identity)
            assertEquals("Kanjium", pending.installedLabel)
            assertEquals(emptyList<Pair<InstalledResourceKind, String>>(), resources.deletedResources)
        }

    @Test
    fun `confirming a pending delete dispatches exactly one delete`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources = FakeResourceManager()
            resources.setInstalledPitchSources(listOf(installedPitch("kanjium", "Kanjium")))
            val model =
                viewModel(
                    repository = FakeSettingsRepository(AppSettings()),
                    setup = FakeAnkiSetupManager(emptyList()),
                    resources = resources,
                )
            advanceUntilIdle()
            model.requestResourceDelete(InstalledResourceKind.PITCH, "kanjium")
            advanceUntilIdle()

            model.confirmPendingDelete()
            advanceUntilIdle()

            assertEquals(listOf(InstalledResourceKind.PITCH to "kanjium"), resources.deletedResources)
            assertNull(model.uiState.value.pendingDelete)
        }

    @Test
    fun `dismissing a pending delete deletes nothing`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources = FakeResourceManager()
            resources.setInstalledPitchSources(listOf(installedPitch("kanjium", "Kanjium")))
            val model =
                viewModel(
                    repository = FakeSettingsRepository(AppSettings()),
                    setup = FakeAnkiSetupManager(emptyList()),
                    resources = resources,
                )
            advanceUntilIdle()
            model.requestResourceDelete(InstalledResourceKind.PITCH, "kanjium")
            advanceUntilIdle()

            model.dismissPendingDelete()
            advanceUntilIdle()

            assertNull(model.uiState.value.pendingDelete)
            assertEquals(emptyList<Pair<InstalledResourceKind, String>>(), resources.deletedResources)
        }

    @Test
    fun `pending delete restores from a distinct saved state handle snapshot`() =
        runTest(mainDispatcherRule.dispatcher) {
            val savedState = SavedStateHandle()
            val resources = FakeResourceManager()
            resources.setInstalledPitchSources(listOf(installedPitch("kanjium", "Kanjium")))
            val repository = FakeSettingsRepository(AppSettings())
            val original =
                viewModel(
                    repository = repository,
                    setup = FakeAnkiSetupManager(emptyList()),
                    resources = resources,
                    savedStateHandle = savedState,
                )
            advanceUntilIdle()
            original.requestResourceDelete(InstalledResourceKind.PITCH, "kanjium")
            advanceUntilIdle()

            val restoredState =
                SavedStateHandle(
                    savedState.keys().associateWith { key -> savedState.get<Any?>(key) },
                )

            val restored =
                viewModel(
                    repository = repository,
                    setup = FakeAnkiSetupManager(emptyList()),
                    resources = resources,
                    savedStateHandle = restoredState,
                )
            advanceUntilIdle()

            assertEquals("kanjium", restored.uiState.value.pendingDelete?.identity)
        }

    @Test
    fun `requesting a delete for an uninstalled id is ignored`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources = FakeResourceManager()
            val model =
                viewModel(
                    repository = FakeSettingsRepository(AppSettings()),
                    setup = FakeAnkiSetupManager(emptyList()),
                    resources = resources,
                )
            advanceUntilIdle()

            model.requestResourceDelete(InstalledResourceKind.PITCH, "ghost")
            advanceUntilIdle()

            assertNull(model.uiState.value.pendingDelete)
            assertEquals(emptyList<Pair<InstalledResourceKind, String>>(), resources.deletedResources)
        }

    @Test
    fun `retry after a failed delete redispatches the same delete`() =
        runTest(mainDispatcherRule.dispatcher) {
            // A failed delete and a failed import share ResourceFailureOrigin.PITCH, whose retry
            // branch can only re-open a file picker; only the delete target can route this.
            val resources = FakeResourceManager()
            resources.setFailure(
                ResourceFailure(
                    code = "resource_cleanup_failed",
                    message = "resource:delete",
                    retryable = true,
                    origin = ResourceFailureOrigin.PITCH,
                    retry = ResourceFailureRetry(ResourceFailureAction.RETRY, targetId = "kanjium"),
                    deleteTarget = ResourceDeleteTarget(InstalledResourceKind.PITCH, "kanjium"),
                ),
            )
            val model =
                viewModel(
                    repository = FakeSettingsRepository(AppSettings()),
                    setup = FakeAnkiSetupManager(emptyList()),
                    resources = resources,
                )
            advanceUntilIdle()

            model.retryResourceFailure()
            advanceUntilIdle()

            assertEquals(listOf(InstalledResourceKind.PITCH to "kanjium"), resources.deletedResources)
        }

    @Test
    fun `a hebrew note type maps the profile's own card fields by name`() =
        runTest(mainDispatcherRule.dispatcher) {
            val repository = FakeSettingsRepository(AppSettings(language = "he"))
            val setup =
                FakeAnkiSetupManager(
                    listOf(model("Hebrew", "Expression", "Sentence", "Transliteration")),
                )
            val viewModel =
                viewModel(
                    repository,
                    setup,
                    languageProfileSource = { Result.success(LanguageProfileFixtures.all) },
                )
            advanceUntilIdle()
            assertEquals(
                LanguageProfileFixtures.hebrew.extraCardFields.map { it.key },
                viewModel.uiState.value.extraFieldKeys,
            )

            viewModel.selectNoteType("Hebrew")
            advanceUntilIdle()

            assertEquals("Transliteration", repository.current.fieldMap["transliteration"])
            assertEquals("Expression", repository.current.fieldMap["word"])
        }

    @Test
    fun `japanese never asks the bridge for its profile and needs UniDic`() =
        runTest(mainDispatcherRule.dispatcher) {
            var asked = 0
            val viewModel =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    languageProfileSource = {
                        asked += 1
                        Result.success(LanguageProfileFixtures.all)
                    },
                )
            advanceUntilIdle()

            assertEquals(0, asked)
            assertTrue(viewModel.uiState.value.uniDicRequired)
            assertTrue(viewModel.uiState.value.extraCardFields.isEmpty())
        }

    @Test
    fun `a hebrew user is not asked for UniDic`() =
        runTest(mainDispatcherRule.dispatcher) {
            val viewModel =
                viewModel(
                    FakeSettingsRepository(AppSettings(language = "he")),
                    FakeAnkiSetupManager(emptyList()),
                )
            advanceUntilIdle()

            assertFalse(viewModel.uiState.value.uniDicRequired)
            assertTrue(viewModel.uiState.value.tokenizerReady)
        }

    @Test
    fun `the field map offers pitch and furigana rows only to a language that fills them`() =
        runTest(mainDispatcherRule.dispatcher) {
            val gated =
                listOf(
                    "expression_furigana",
                    "sentence_furigana",
                    "pitch_position",
                    "pitch_category",
                    "pitch_graph",
                    "pitch_text",
                )
            val japanese =
                viewModel(FakeSettingsRepository(AppSettings()), FakeAnkiSetupManager(emptyList()))
            val hebrew =
                viewModel(
                    FakeSettingsRepository(AppSettings(language = "he")),
                    FakeAnkiSetupManager(emptyList()),
                    languageProfileSource = { Result.success(LanguageProfileFixtures.all) },
                )
            advanceUntilIdle()

            assertTrue(japanese.uiState.value.fieldKeys.containsAll(gated))
            val hebrewKeys = hebrew.uiState.value.fieldKeys
            assertTrue(gated.none(hebrewKeys::contains))
            assertTrue("expression_reading" in hebrewKeys)
            assertTrue("transliteration" in hebrewKeys)
        }

    @Test
    fun `a hebrew note type pick and fill leave the hidden furigana and pitch rows unmapped`() =
        runTest(mainDispatcherRule.dispatcher) {
            val repository = FakeSettingsRepository(AppSettings(language = "he"))
            val setup =
                FakeAnkiSetupManager(
                    listOf(model("Lapis-like", "Expression", "Sentence", "ExpressionFurigana", "PitchPosition")),
                )
            val viewModel =
                viewModel(
                    repository,
                    setup,
                    languageProfileSource = { Result.success(LanguageProfileFixtures.all) },
                )
            advanceUntilIdle()

            viewModel.selectNoteType("Lapis-like")
            advanceUntilIdle()
            assertEquals("", repository.current.fieldMap["expression_furigana"])
            assertEquals("", repository.current.fieldMap["pitch_position"])

            viewModel.fillFieldsAutomatically()
            advanceUntilIdle()
            assertEquals("", repository.current.fieldMap["expression_furigana"])
            assertEquals("", repository.current.fieldMap["pitch_position"])
            assertEquals("Sentence", repository.current.fieldMap["sentence"])
        }

    @Test
    fun `setup lists only the slots stamped for the mining language`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources = FakeResourceManager()
            resources.setInstalledDictionaries(
                listOf(
                    installedDictionary("jmdict", "JMdict"),
                    installedDictionary("wty-he-en", "wty-he-en").copy(language = "he"),
                ),
            )
            resources.setInstalledAudioPacks(emptyList())
            val viewModel =
                viewModel(
                    FakeSettingsRepository(AppSettings(language = "he")),
                    FakeAnkiSetupManager(emptyList()),
                    resources = resources,
                )
            advanceUntilIdle()

            assertEquals(listOf("wty-he-en"), viewModel.uiState.value.dictionaries.map { it.slotId })
            assertEquals("wty-he-en", viewModel.uiState.value.lookupSlotId)
            assertEquals(2, viewModel.inventory.value.dictionaries.size)
        }

    @Test
    fun `a failed recommended set retries the language it was installing`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources = FakeResourceManager()
            resources.setFailure(
                ResourceFailure(
                    code = "recommended_set_incomplete",
                    message = "incomplete",
                    retryable = true,
                    origin = ResourceFailureOrigin.RECOMMENDED_SET,
                    retry = ResourceFailureRetry(ResourceFailureAction.RETRY, targetId = "ar"),
                ),
            )
            val model =
                viewModel(
                    FakeSettingsRepository(AppSettings(language = "he")),
                    FakeAnkiSetupManager(emptyList()),
                    resources = resources,
                )
            advanceUntilIdle()

            model.retryResourceFailure()
            advanceUntilIdle()

            assertEquals(listOf<String?>("ar"), resources.recommendedInstalls)
        }

    @Test
    fun `refresh skips recovery while a dictionary update check runs, and recovers after it`() =
        runTest {
            val resources = FakeResourceManager()
            val model = viewModel(FakeSettingsRepository(AppSettings()), FakeAnkiSetupManager(emptyList()), resources = resources)
            advanceUntilIdle()
            resources.updateCheckRunning = true

            // resource.cleanup refuses while a check holds its Python operation: Settings opening
            // mid-check must leave READY published, not start a recovery that would wait or fail.
            model.refresh()
            advanceUntilIdle()

            assertEquals(0, resources.recoveries)
            assertEquals(ResourceStartupReadiness.READY, resources.state.value.startupReadiness)

            resources.updateCheckRunning = false
            model.refresh()
            advanceUntilIdle()

            assertEquals(1, resources.recoveries)
        }

    @Test
    fun `same note type reselection performs no settings write or refresh`() =
        runTest(mainDispatcherRule.dispatcher) {
            val original = linkedMapOf("word" to "Expression", "sentence" to "Custom Sentence")
            val repository =
                FakeSettingsRepository(AppSettings(noteType = "Lapis", fieldMap = original))
            val setup = FakeAnkiSetupManager(listOf(model("Lapis", "Expression", "Custom Sentence")))
            val viewModel = viewModel(repository, setup)
            advanceUntilIdle()

            viewModel.selectNoteType("Lapis")
            advanceUntilIdle()

            assertEquals(0, repository.writeCount)
            assertEquals(0, setup.refreshCount)
            assertEquals(original, repository.current.fieldMap)
        }

    @Test
    fun `changed note type preserves compatible manual mapping`() =
        runTest(mainDispatcherRule.dispatcher) {
            val repository =
                FakeSettingsRepository(
                    AppSettings(
                        noteType = "Old",
                        fieldMap =
                            linkedMapOf(
                                "word" to "Expression",
                                "sentence" to "Custom Sentence",
                                "definition" to "Meaning",
                            ),
                    ),
                )
            val setup =
                FakeAnkiSetupManager(
                    listOf(
                        model("Old", "Expression"),
                        model(
                            "New",
                            "Expression",
                            "Sentence",
                            "Custom Sentence",
                            "Meaning",
                        ),
                    ),
                )
            val viewModel = viewModel(repository, setup)
            advanceUntilIdle()

            viewModel.selectNoteType("New")
            advanceUntilIdle()

            assertEquals("New", repository.current.noteType)
            assertEquals("Custom Sentence", repository.current.fieldMap["sentence"])
            assertEquals("Meaning", repository.current.fieldMap["definition"])
            assertEquals(1, repository.writeCount)
            assertEquals(1, setup.refreshCount)
        }

    @Test
    fun `manual duplicate assignment is blocked before persistence`() =
        runTest(mainDispatcherRule.dispatcher) {
            val original = linkedMapOf("word" to "Expression", "sentence" to "Sentence")
            val repository =
                FakeSettingsRepository(AppSettings(noteType = "Lapis", fieldMap = original))
            val setup =
                FakeAnkiSetupManager(
                    listOf(model("Lapis", "Expression", "Sentence", "Meaning")),
                )
            val viewModel = viewModel(repository, setup)
            advanceUntilIdle()

            viewModel.setFieldMapping("definition", "Sentence")
            advanceUntilIdle()

            assertEquals(0, repository.writeCount)
            assertEquals(0, setup.refreshCount)
            assertEquals(original, repository.current.fieldMap)
        }

    @Test
    fun `blank word assignment is blocked without a settings write or removal`() =
        runTest(mainDispatcherRule.dispatcher) {
            val original = linkedMapOf("word" to "Expression", "sentence" to "Sentence")
            val repository =
                FakeSettingsRepository(AppSettings(noteType = "Lapis", fieldMap = original))
            val setup =
                FakeAnkiSetupManager(
                    listOf(model("Lapis", "Expression", "Sentence", "Meaning")),
                )
            val viewModel = viewModel(repository, setup)
            advanceUntilIdle()

            viewModel.setFieldMapping("word", "")
            advanceUntilIdle()

            assertEquals(0, repository.writeCount)
            assertEquals(0, setup.refreshCount)
            assertEquals(original, repository.current.fieldMap)
        }

    @Test
    fun `discarded mappings are published for a clear UI explanation`() =
        runTest(mainDispatcherRule.dispatcher) {
            val repository =
                FakeSettingsRepository(
                    AppSettings(
                        noteType = "Old",
                        fieldMap = linkedMapOf("word" to "Old Front", "source" to "Old Source"),
                    ),
                )
            val setup = FakeAnkiSetupManager(listOf(model("New", "Expression", "Sentence")))
            val viewModel = viewModel(repository, setup)
            advanceUntilIdle()

            viewModel.selectNoteType("New")
            advanceUntilIdle()

            assertEquals(
                listOf("word", "source"),
                viewModel.uiState.value.fieldMapChanges.map { it.logicalKey },
            )
            assertEquals("Expression", repository.current.fieldMap["word"])
            assertEquals("", repository.current.fieldMap["source"])
        }

    @Test
    fun `remapping the selected note type fills the gaps a stale keyword table left`() =
        runTest(mainDispatcherRule.dispatcher) {
            // What a Senren user's saved map looked like before the plural pitch names were known:
            // the pitch keys resolved to nothing and stayed that way, because re-selecting the same
            // note type returns the map untouched.
            val repository =
                FakeSettingsRepository(
                    AppSettings(
                        noteType = "Senren",
                        fieldMap = linkedMapOf("word" to "word", "sentence" to "sentence"),
                    ),
                )
            val setup =
                FakeAnkiSetupManager(
                    listOf(model("Senren", "word", "sentence", "pitchPositions", "pitchAccents")),
                )
            val viewModel = viewModel(repository, setup)
            advanceUntilIdle()

            viewModel.selectNoteType("Senren")
            advanceUntilIdle()
            assertEquals(0, repository.writeCount)

            viewModel.fillFieldsAutomatically()
            advanceUntilIdle()

            assertEquals("pitchPositions", repository.current.fieldMap["pitch_position"])
            assertEquals("pitchAccents", repository.current.fieldMap["pitch_text"])
            assertEquals("word", repository.current.fieldMap["word"])
            assertEquals(
                listOf("pitch_position", "pitch_text"),
                viewModel.uiState.value.fieldMapChanges.map { it.logicalKey },
            )
        }

    @Test
    fun `fill in automatically writes a recognised note type's whole preset`() =
        runTest(mainDispatcherRule.dispatcher) {
            val repository =
                FakeSettingsRepository(
                    AppSettings(
                        noteType = "Lapis",
                        fieldMap = linkedMapOf("word" to "Expression", "sentence_reading" to "Hint"),
                        cardType = CardType.CLICK,
                    ),
                )
            val setup = FakeAnkiSetupManager(listOf(model("Lapis", *LAPIS_FIELDS.toTypedArray())))
            val requests = mutableListOf<Pair<List<String>, String>>()
            val viewModel =
                viewModel(
                    repository,
                    setup,
                    noteTypeFillSource = { fields, language ->
                        requests += fields to language
                        Result.success(lapisFill(boldTarget = true))
                    },
                )
            advanceUntilIdle()

            viewModel.fillFieldsAutomatically()
            advanceUntilIdle()

            assertEquals(listOf(LAPIS_FIELDS to "ja"), requests)
            val saved = repository.current
            assertEquals("PitchCategories", saved.fieldMap["pitch_category"])
            assertEquals("MiscInfo", saved.fieldMap["source"])
            assertEquals("", saved.fieldMap["sentence_reading"])
            assertEquals(PitchCategoryFormat.ROMAJI, saved.pitchCategoryFormat)
            assertEquals(true, saved.boldTargetInSentence)
            assertEquals(CardType.CLICK, saved.cardType)
            assertEquals("IsClickCard", saved.cardTypeMarkerField)
            assertEquals(LAPIS_MAP.count { (_, field) -> field.isNotEmpty() }, viewModel.uiState.value.fieldFillCount)
            assertEquals(1, setup.refreshCount)
        }

    @Test
    fun `fill in automatically falls back to the keyword pass when the bridge fails`() =
        runTest(mainDispatcherRule.dispatcher) {
            val repository =
                FakeSettingsRepository(
                    AppSettings(noteType = "Senren", fieldMap = linkedMapOf("word" to "word")),
                )
            val setup =
                FakeAnkiSetupManager(listOf(model("Senren", "word", "sentence", "pitchPositions")))
            val viewModel =
                viewModel(
                    repository,
                    setup,
                    noteTypeFillSource = { _, _ -> Result.failure(IllegalStateException("bridge down")) },
                )
            advanceUntilIdle()

            viewModel.fillFieldsAutomatically()
            advanceUntilIdle()

            assertEquals("sentence", repository.current.fieldMap["sentence"])
            assertEquals("pitchPositions", repository.current.fieldMap["pitch_position"])
            assertEquals(null, repository.current.pitchCategoryFormat)
            assertEquals(3, viewModel.uiState.value.fieldFillCount)
        }

    @Test
    fun `fill in automatically without a recognised note type runs the keyword pass`() =
        runTest(mainDispatcherRule.dispatcher) {
            val repository = FakeSettingsRepository(AppSettings(noteType = "Basic", fieldMap = mapOf("word" to "Front")))
            val viewModel =
                viewModel(
                    repository,
                    FakeAnkiSetupManager(listOf(model("Basic", "Front", "Picture"))),
                    noteTypeFillSource = { _, _ ->
                        Result.success(lapisFill().copy(preset = null))
                    },
                )
            advanceUntilIdle()

            viewModel.fillFieldsAutomatically()
            advanceUntilIdle()

            assertEquals("Picture", repository.current.fieldMap["picture"])
            assertEquals("", repository.current.fieldMap["sentence"])
            assertEquals(null, repository.current.pitchCategoryFormat)
        }

    @Test
    fun `a settings note type pick drops a pending fill so its late answer cannot clobber the pick`() =
        runTest(mainDispatcherRule.dispatcher) {
            val repository =
                FakeSettingsRepository(
                    AppSettings(
                        noteType = "Old",
                        fieldMap = linkedMapOf("word" to "Old Front", "source" to "Old Source"),
                    ),
                )
            val setup =
                FakeAnkiSetupManager(
                    listOf(model("Old", "Old Front", "Old Source"), model("New", "Expression", "Sentence")),
                )
            val pending = CompletableDeferred<Result<NoteTypeFill>>()
            val viewModel = viewModel(repository, setup, noteTypeFillSource = { _, _ -> pending.await() })
            advanceUntilIdle()

            viewModel.fillFieldsAutomatically()
            advanceUntilIdle()
            viewModel.selectNoteType("New")
            advanceUntilIdle()
            pending.complete(Result.success(lapisFill().copy(preset = null)))
            advanceUntilIdle()

            assertEquals("New", repository.current.noteType)
            assertEquals("Expression", repository.current.fieldMap["word"])
            assertEquals(1, repository.writeCount)
            assertEquals(
                listOf("word", "source"),
                viewModel.uiState.value.fieldMapChanges.map { it.logicalKey },
            )
            // A count of 0 is what shows "No fields could be filled automatically".
            assertNull(viewModel.uiState.value.fieldFillCount)
        }

    @Test
    fun `the wizard's note type pick takes a recognised preset while a settings pick stays keyword only`() =
        runTest(mainDispatcherRule.dispatcher) {
            var asked = 0
            val source = NoteTypeFillSource { _, _ ->
                asked += 1
                Result.success(lapisFill())
            }
            val settingsRepository = FakeSettingsRepository(AppSettings())
            val settingsPick =
                viewModel(
                    settingsRepository,
                    FakeAnkiSetupManager(listOf(model("Lapis", *LAPIS_FIELDS.toTypedArray()))),
                    noteTypeFillSource = source,
                )
            advanceUntilIdle()
            settingsPick.selectNoteType("Lapis")
            advanceUntilIdle()

            assertEquals(0, asked)
            assertEquals("Lapis", settingsRepository.current.noteType)
            assertEquals(null, settingsRepository.current.pitchCategoryFormat)

            val wizardRepository = FakeSettingsRepository(AppSettings())
            val wizardPick =
                viewModel(
                    wizardRepository,
                    FakeAnkiSetupManager(listOf(model("Lapis", *LAPIS_FIELDS.toTypedArray()))),
                    noteTypeFillSource = source,
                )
            advanceUntilIdle()
            wizardPick.selectNoteType("Lapis", fillAutomatically = true)
            advanceUntilIdle()

            assertEquals(1, asked)
            assertEquals("Lapis", wizardRepository.current.noteType)
            assertEquals(PitchCategoryFormat.ROMAJI, wizardRepository.current.pitchCategoryFormat)
            assertEquals("PitchCategories", wizardRepository.current.fieldMap["pitch_category"])
            assertEquals("", wizardRepository.current.fieldMap["sentence_reading"])
        }

    @Test
    fun `card type preselects the conventional marker only when the note type has it`() =
        runTest(mainDispatcherRule.dispatcher) {
            val repository =
                FakeSettingsRepository(
                    AppSettings(noteType = "JPMN", fieldMap = mapOf("word" to "Word")),
                )
            val viewModel =
                viewModel(
                    repository,
                    FakeAnkiSetupManager(listOf(model("JPMN", "Word", "IsClickCard"))),
                )
            advanceUntilIdle()

            viewModel.selectCardType(CardType.CLICK)
            advanceUntilIdle()

            assertEquals(CardType.CLICK, repository.current.cardType)
            assertEquals("IsClickCard", repository.current.cardTypeMarkerField)

            // No IsAudioCard on this note type: the mode is stored with no marker, which the
            // snapshot mapper emits as off until the user picks a field.
            viewModel.selectCardType(CardType.AUDIO)
            advanceUntilIdle()

            assertEquals(CardType.AUDIO, repository.current.cardType)
            assertEquals(null, repository.current.cardTypeMarkerField)
        }

    @Test
    fun `a marker field already taken by the field map is not persisted`() =
        runTest(mainDispatcherRule.dispatcher) {
            val repository =
                FakeSettingsRepository(
                    AppSettings(
                        noteType = "JPMN",
                        fieldMap = mapOf("word" to "Word", "sentence" to "IsClickCard"),
                        cardType = CardType.CLICK,
                    ),
                )
            val viewModel =
                viewModel(
                    repository,
                    FakeAnkiSetupManager(listOf(model("JPMN", "Word", "IsClickCard"))),
                )
            advanceUntilIdle()

            viewModel.setCardTypeMarkerField("IsClickCard")
            advanceUntilIdle()

            assertEquals(0, repository.writeCount)
            assertEquals(null, repository.current.cardTypeMarkerField)
        }

    @Test
    fun `an active marker destination cannot be assigned to a logical field`() =
        runTest(mainDispatcherRule.dispatcher) {
            val original = mapOf("word" to "Word")
            val repository =
                FakeSettingsRepository(
                    AppSettings(
                        noteType = "JPMN",
                        fieldMap = original,
                        cardType = CardType.CLICK,
                        cardTypeMarkerField = "IsClickCard",
                    ),
                )
            val viewModel =
                viewModel(
                    repository,
                    FakeAnkiSetupManager(listOf(model("JPMN", "Word", "IsClickCard", "Meaning"))),
                )
            advanceUntilIdle()

            viewModel.setFieldMapping("definition", "IsClickCard")
            advanceUntilIdle()

            assertEquals(original, repository.current.fieldMap)
            assertEquals("IsClickCard", repository.current.cardTypeMarkerField)
            assertEquals(0, repository.writeCount)
        }

    @Test
    fun `note type switch clears a marker absent from the selected model`() =
        runTest(mainDispatcherRule.dispatcher) {
            val repository =
                FakeSettingsRepository(
                    AppSettings(
                        noteType = "Old",
                        fieldMap = mapOf("word" to "Word"),
                        cardType = CardType.CLICK,
                        cardTypeMarkerField = "IsClickCard",
                    ),
                )
            val setup =
                FakeAnkiSetupManager(
                    listOf(
                        model("Old", "Word", "IsClickCard"),
                        model("New", "Expression", "Meaning"),
                    ),
                )
            val viewModel = viewModel(repository, setup)
            advanceUntilIdle()

            viewModel.selectNoteType("New")
            advanceUntilIdle()

            assertEquals("New", repository.current.noteType)
            assertEquals(null, repository.current.cardTypeMarkerField)
            assertEquals(null, setup.lastCardTypeMarkerField)
        }

    @Test
    fun `rapid field mapping edits compose against the persisted map`() =
        runTest(mainDispatcherRule.dispatcher) {
            val repository =
                FakeSettingsRepository(
                    AppSettings(noteType = "Lapis", fieldMap = mapOf("word" to "Expression")),
                )
            val setup =
                FakeAnkiSetupManager(
                    listOf(model("Lapis", "Expression", "Meaning", "Audio")),
                )
            val viewModel = viewModel(repository, setup)
            advanceUntilIdle()

            viewModel.setFieldMapping("definition", "Meaning")
            viewModel.setFieldMapping("audio", "Audio")
            advanceUntilIdle()

            assertEquals("Meaning", repository.current.fieldMap["definition"])
            assertEquals("Audio", repository.current.fieldMap["audio"])
            assertEquals(2, repository.writeCount)
            assertEquals(repository.current.fieldMap, setup.lastFieldMap)
        }

    @Test
    fun `Anki target write failures stay contained and the same action can retry`() =
        runTest(mainDispatcherRule.dispatcher) {
            val repository =
                FakeSettingsRepository(
                    AppSettings(noteType = "Lapis", fieldMap = mapOf("word" to "Expression")),
                ).apply { failWrites = true }
            val setup =
                FakeAnkiSetupManager(
                    listOf(model("Lapis", "Expression", "Meaning", "IsClickCard")),
                )
            val viewModel = viewModel(repository, setup)
            advanceUntilIdle()

            viewModel.setFieldMapping("definition", "Meaning")
            advanceUntilIdle()
            assertEquals(null, repository.current.fieldMap["definition"])
            assertEquals(0, setup.refreshCount)

            repository.failWrites = false
            viewModel.setFieldMapping("definition", "Meaning")
            advanceUntilIdle()

            assertEquals("Meaning", repository.current.fieldMap["definition"])
            assertEquals(2, repository.writeAttempts)
            assertEquals(1, setup.refreshCount)
        }

    @Test
    fun `setup state says when AnkiDroid holds decks the pickers leave out`() =
        runTest(mainDispatcherRule.dispatcher) {
            val setup =
                FakeAnkiSetupManager(emptyList(), deckNames = listOf("Japanese"), unusableDecksHidden = true)
            val viewModel = viewModel(FakeSettingsRepository(AppSettings()), setup)
            advanceUntilIdle()

            assertEquals(listOf("Japanese"), viewModel.uiState.value.availableDeckNames)
            assertTrue(viewModel.uiState.value.unusableDecksHidden)
        }

    @Test
    fun `deck selection persists explicit existing and create-or-use choices`() =
        runTest(mainDispatcherRule.dispatcher) {
            val repository = FakeSettingsRepository(AppSettings())
            val setup = FakeAnkiSetupManager(emptyList(), deckNames = listOf("Japanese"))
            val viewModel = viewModel(repository, setup)
            advanceUntilIdle()

            viewModel.selectDeck("Japanese")
            advanceUntilIdle()
            assertEquals("Japanese", repository.current.deckName)

            viewModel.selectDeck("Anki Miner")
            advanceUntilIdle()
            assertEquals("Anki Miner", repository.current.deckName)
            assertEquals(2, repository.writeCount)
        }

    @Test
    fun `deck persistence failure is visible and retry eventually persists`() =
        runTest(mainDispatcherRule.dispatcher) {
            val repository = FakeSettingsRepository(AppSettings()).apply { failWrites = true }
            val viewModel =
                viewModel(
                    repository,
                    FakeAnkiSetupManager(emptyList(), deckNames = listOf("Japanese")),
                )
            advanceUntilIdle()

            viewModel.selectDeck("Japanese")
            advanceUntilIdle()

            assertEquals(DeckPersistenceStatus.FAILED, viewModel.uiState.value.deckPersistence)
            assertEquals("Japanese", viewModel.uiState.value.failedDeckName)
            assertEquals(null, repository.current.deckName)

            repository.failWrites = false
            viewModel.retryDeckSelection()
            advanceUntilIdle()

            assertEquals(DeckPersistenceStatus.IDLE, viewModel.uiState.value.deckPersistence)
            assertEquals(null, viewModel.uiState.value.failedDeckName)
            assertEquals("Japanese", repository.current.deckName)
            assertEquals(2, repository.writeAttempts)
        }

    @Test
    fun `wizard persistence failure stays visible and retry eventually persists`() =
        runTest(mainDispatcherRule.dispatcher) {
            val repository = FakeSettingsRepository(AppSettings()).apply { failWrites = true }
            val viewModel = viewModel(repository, FakeAnkiSetupManager(emptyList()))
            advanceUntilIdle()

            viewModel.markWizardSeen()
            advanceUntilIdle()

            assertEquals(WizardCompletionStatus.FAILED, viewModel.uiState.value.wizardCompletion)
            assertEquals(false, viewModel.uiState.value.wizardSeen)

            repository.failWrites = false
            viewModel.retryWizardCompletion()
            advanceUntilIdle()

            assertEquals(WizardCompletionStatus.PERSISTED, viewModel.uiState.value.wizardCompletion)
            assertEquals(true, viewModel.uiState.value.wizardSeen)
            assertEquals(2, repository.writeAttempts)
        }

    @Test
    fun `known-word actions use preview and scoped management operations`() =
        runTest(mainDispatcherRule.dispatcher) {
            val repository = FakeSettingsRepository(AppSettings())
            val setup = FakeAnkiSetupManager(emptyList())
            val resources = FakeResourceManager()
            resources.setImportDocument(
                uri = "content://known",
                displayName = "known-words.json",
                mimeType = "application/json",
            )
            val viewModel = viewModel(repository, setup, resources)
            advanceUntilIdle()

            viewModel.importKnownWords("content://known")
            viewModel.confirmKnownWordsImport()
            viewModel.setKnownWordsSearch("猫")
            advanceUntilIdle()
            viewModel.searchKnownWords()
            viewModel.loadMoreKnownWords()
            viewModel.removeKnownWords(listOf("犬"))
            viewModel.resetKnownWords(KnownWordsResetScope.USER)
            viewModel.exportKnownWords("content://export")
            viewModel.dismissKnownWordsImportPreview()
            advanceUntilIdle()

            assertEquals(listOf("content://known"), resources.retainedResourceImports)
            assertEquals(
                listOf("content://known" to ResourceImportFileKind.JSON),
                resources.previewCalls,
            )
            assertEquals(emptyList<Pair<String, KnownWordsSourceFormat>>(), resources.importCalls)
            assertEquals(1, resources.confirmCount)
            assertEquals(listOf("猫" to false, "猫" to true), resources.searchCalls)
            assertEquals(listOf(listOf("犬")), resources.removeCalls)
            assertEquals(listOf(KnownWordsResetScope.USER), resources.resetCalls)
            assertEquals(listOf("content://export"), resources.exportCalls)
            assertEquals(1, resources.dismissCount)
        }

    @Test
    fun `known-word retry delegates to repository mutation contract instead of search`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources = FakeResourceManager()
            resources.setFailure(
                ResourceFailure(
                    code = "known_words_remove_failed",
                    message = "failed",
                    retryable = true,
                    origin = ResourceFailureOrigin.KNOWN_WORDS,
                    retry = ResourceFailureRetry(ResourceFailureAction.RETRY),
                    knownWordsOperation = null,
                ),
            )
            val model =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    resources,
                )
            advanceUntilIdle()

            model.retryResourceFailure()
            advanceUntilIdle()

            assertEquals(1, resources.knownWordsRetryCount)
            assertEquals(emptyList<Pair<String, Boolean>>(), resources.searchCalls)
        }

    @Test
    fun `known-word import retry delegates to the retained import mutation`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources = FakeResourceManager()
            resources.setFailure(
                ResourceFailure(
                    code = "known_words_import_failed",
                    message = "failed",
                    retryable = true,
                    origin = ResourceFailureOrigin.KNOWN_WORDS,
                    retry = ResourceFailureRetry(ResourceFailureAction.RETRY),
                    knownWordsOperation = KnownWordsFailureOperation.IMPORT,
                ),
            )
            val model =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    resources,
                )
            advanceUntilIdle()

            model.retryResourceFailure()
            advanceUntilIdle()

            assertEquals(1, resources.knownWordsRetryCount)
            assertEquals(emptyList<Pair<String, Boolean>>(), resources.searchCalls)
        }

    @Test
    fun `a fresh frequency name imports immediately under its derived id`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources = FakeResourceManager()
            val model = viewModel(FakeSettingsRepository(AppSettings()), FakeAnkiSetupManager(emptyList()), resources)
            advanceUntilIdle()

            resources.setImportDocument(
                uri = "content://import",
                displayName = "JPDB v2.1",
                mimeType = "application/octet-stream",
                leadingBytes = byteArrayOf(0x50, 0x4b, 0x03, 0x04),
            )
            model.importFrequencySource("content://import")
            advanceUntilIdle()

            assertEquals(listOf(Triple("content://import", "jpdb-v2-1", false)), resources.frequencyImports)
            assertEquals(listOf("JPDB v2.1"), resources.frequencySourceNames)
            assertEquals(listOf(FrequencySourceFormat.YOMITAN_ZIP), resources.frequencyFormats)
            assertEquals(null, model.uiState.value.pendingReplace)
        }

    @Test
    fun `frequency import dispatches pinned NFC display name`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources = FakeResourceManager()
            val model =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    resources,
                )
            advanceUntilIdle()

            resources.setImportDocument(
                uri = "content://import.csv",
                displayName = "\u306F\u3099.csv",
                mimeType = "text/csv",
            )
            model.importFrequencySource("content://import.csv")
            advanceUntilIdle()

            assertEquals(listOf("\u3070"), resources.frequencySourceNames)
            assertEquals(listOf(FrequencySourceFormat.CSV), resources.frequencyFormats)
        }

    @Test
    fun `a colliding frequency name asks before importing and dispatches nothing`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources = FakeResourceManager()
            resources.setInstalledFrequencySources(listOf(installedFrequency("jpdb-v2-1", "JPDB v2.1")))
            val model = viewModel(FakeSettingsRepository(AppSettings()), FakeAnkiSetupManager(emptyList()), resources)
            advanceUntilIdle()

            resources.setImportDocument("content://import.zip", "JPDB v2.1.zip")
            model.importFrequencySource("content://import.zip")
            advanceUntilIdle()

            assertEquals(emptyList<Triple<String, String, Boolean>>(), resources.frequencyImports)
            val pending = requireNotNull(model.uiState.value.pendingReplace)
            assertEquals(ResourceReplaceKind.FREQUENCY, pending.kind)
            assertEquals("JPDB v2.1", pending.installedLabel)
        }

    /**
     * The migration case. A source installed before ids were derived lives under a fixed id the
     * current derivation would never produce, so confirming must write under *its* id - otherwise
     * the old directory is orphaned and its priority-chain entry is dropped.
     */
    @Test
    fun `confirming a name-matched frequency replace writes under the existing id`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources = FakeResourceManager()
            resources.setInstalledFrequencySources(
                listOf(installedFrequency("frequency", "Imported frequency")),
            )
            val model = viewModel(FakeSettingsRepository(AppSettings()), FakeAnkiSetupManager(emptyList()), resources)
            advanceUntilIdle()

            resources.setImportDocument("content://import.zip", "Imported frequency.zip")
            model.importFrequencySource("content://import.zip")
            advanceUntilIdle()
            model.confirmPendingReplace()
            advanceUntilIdle()

            assertEquals(listOf(Triple("content://import.zip", "frequency", true)), resources.frequencyImports)
            assertEquals(null, model.uiState.value.pendingReplace)
        }

    @Test
    fun `dismissing a pending replace imports nothing and clears the prompt`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources = FakeResourceManager()
            resources.setInstalledFrequencySources(listOf(installedFrequency("jpdb-v2-1", "JPDB v2.1")))
            val model = viewModel(FakeSettingsRepository(AppSettings()), FakeAnkiSetupManager(emptyList()), resources)
            advanceUntilIdle()

            resources.setImportDocument("content://import.zip", "JPDB v2.1.zip")
            model.importFrequencySource("content://import.zip")
            advanceUntilIdle()
            model.dismissPendingReplace()
            advanceUntilIdle()

            assertEquals(emptyList<Triple<String, String, Boolean>>(), resources.frequencyImports)
            assertEquals(null, model.uiState.value.pendingReplace)
            assertEquals(listOf("content://import.zip"), resources.releasedResourceImports)
        }

    @Test
    fun `pitch imports directly and asks only when the name lands on an installed slot`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources = FakeResourceManager()
            val model = viewModel(FakeSettingsRepository(AppSettings()), FakeAnkiSetupManager(emptyList()), resources)
            advanceUntilIdle()

            resources.setImportDocument("content://first.csv", "Kanjium.csv")
            model.importPitchAccent("content://first.csv")
            advanceUntilIdle()
            assertEquals(listOf("content://first.csv" to false), resources.pitchImports)

            // Pitch is a chain of named slots now: only a name that derives onto an
            // installed slot collides.
            resources.setInstalledPitchSources(listOf(installedPitch("kanjium", "Kanjium")))
            resources.setImportDocument("content://second.csv", "Kanjium.tsv")
            advanceUntilIdle()
            model.importPitchAccent("content://second.csv")
            advanceUntilIdle()
            assertEquals(listOf("content://first.csv" to false), resources.pitchImports)
            assertEquals("Kanjium", model.uiState.value.pendingReplace?.installedLabel)

            // A different name is a new slot, so it imports without asking.
            model.confirmPendingReplace()
            advanceUntilIdle()
            resources.setImportDocument("content://third.csv", "NHK 2016.txt", "text/plain")
            model.importPitchAccent("content://third.csv")
            advanceUntilIdle()
            assertEquals(
                listOf(
                    "content://first.csv" to false,
                    "content://second.csv" to true,
                    "content://third.csv" to false,
                ),
                resources.pitchImports,
            )
            assertEquals(
                listOf(
                    PitchAccentSourceFormat.CSV,
                    PitchAccentSourceFormat.TSV,
                    PitchAccentSourceFormat.CSV,
                ),
                resources.pitchFormats,
            )
        }

    @Test
    fun `display names are trimmed and stripped of control characters for the bridge`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources = FakeResourceManager()
            val model =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    resources,
                )
            advanceUntilIdle()

            resources.setImportDocument(
                uri = "content://controlled.csv",
                displayName = "  JPDB\tv2  .csv",
                mimeType = "text/csv",
            )
            model.importFrequencySource("content://controlled.csv")
            advanceUntilIdle()
            resources.setImportDocument(
                uri = "content://blank.csv",
                displayName = "\t.csv",
                mimeType = "text/csv",
            )
            model.importFrequencySource("content://blank.csv")
            advanceUntilIdle()
            resources.setImportDocument(
                uri = "content://extensionless",
                displayName = "plain text",
                mimeType = "application/octet-stream",
                leadingBytes = "word".encodeToByteArray(),
            )
            model.importFrequencySource("content://extensionless")
            advanceUntilIdle()

            assertEquals(
                listOf("JPDBv2", "Imported frequency", "plain text"),
                resources.frequencySourceNames,
            )
            assertEquals(
                listOf(
                    FrequencySourceFormat.CSV,
                    FrequencySourceFormat.CSV,
                    FrequencySourceFormat.TEXT,
                ),
                resources.frequencyFormats,
            )
        }

    @Test
    fun `display name UTF-8 truncation never splits an astral scalar`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources = FakeResourceManager()
            val model =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    resources,
                )
            advanceUntilIdle()

            resources.setImportDocument(
                "content://frequency.csv",
                "${"a".repeat(509)}😀.csv",
            )
            model.importFrequencySource("content://frequency.csv")
            advanceUntilIdle()
            assertEquals(listOf("a".repeat(509)), resources.frequencySourceNames)

            resources.setImportDocument(
                "content://pitch",
                "${"a".repeat(508)}😀",
                mimeType = "application/octet-stream",
                leadingBytes = "text".encodeToByteArray(),
            )
            model.importPitchAccent("content://pitch")
            advanceUntilIdle()
            assertEquals(listOf("a".repeat(508) + "😀"), resources.pitchSourceNames)
            assertEquals(listOf(PitchAccentSourceFormat.CSV), resources.pitchFormats)
        }

    @Test
    fun `picker context survives ViewModel recreation and waits for startup recovery`() =
        runTest(mainDispatcherRule.dispatcher) {
            val savedState = SavedStateHandle()
            val firstResources = FakeResourceManager()
            val first =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    firstResources,
                    savedState,
                )
            advanceUntilIdle()
            assertEquals(true, first.beginPitchPicker())

            val restoredResources = FakeResourceManager()
            restoredResources.setStartupReadiness(ResourceStartupReadiness.RECOVERING)
            val restored =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    restoredResources,
                    savedState,
                )
            restoredResources.setImportDocument("content://pitch.csv", "Kanjium CSV.csv")
            restored.onPitchPicked("content://pitch.csv")
            advanceUntilIdle()
            assertEquals(emptyList<Pair<String, Boolean>>(), restoredResources.pitchImports)

            restoredResources.setStartupReadiness(ResourceStartupReadiness.READY)
            advanceUntilIdle()

            assertEquals(listOf("content://pitch.csv" to false), restoredResources.pitchImports)
            assertEquals(listOf("Kanjium CSV"), restoredResources.pitchSourceNames)
            assertEquals(listOf(PitchAccentSourceFormat.CSV), restoredResources.pitchFormats)
        }

    @Test
    fun `pending picker collision survives recreation with immutable replace context`() =
        runTest(mainDispatcherRule.dispatcher) {
            val savedState = SavedStateHandle()
            val firstResources =
                FakeResourceManager().apply {
                    setInstalledPitchSources(listOf(installedPitch("kanjium", "Kanjium")))
                }
            val first =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    firstResources,
                    savedState,
                )
            advanceUntilIdle()
            assertEquals(true, first.beginPitchPicker())
            firstResources.setImportDocument("content://kanjium.csv", "Kanjium.csv")
            first.onPitchPicked("content://kanjium.csv")
            advanceUntilIdle()
            assertEquals(ResourceReplaceKind.PITCH, first.uiState.value.pendingReplace?.kind)

            val restoredResources = FakeResourceManager()
            val restored =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    restoredResources,
                    savedState,
                )
            advanceUntilIdle()
            restored.confirmPendingReplace()
            advanceUntilIdle()

            assertEquals(listOf("content://kanjium.csv" to true), restoredResources.pitchImports)
            assertEquals(listOf("Kanjium"), restoredResources.pitchSourceNames)
            assertEquals(listOf(PitchAccentSourceFormat.CSV), restoredResources.pitchFormats)
            assertEquals(null, restored.uiState.value.pendingReplace)
        }

    @Test
    fun `audio pack preflight target survives recreation without deriving again`() =
        runTest(mainDispatcherRule.dispatcher) {
            val savedState = SavedStateHandle()
            val firstResources =
                FakeResourceManager().apply {
                    setInstalledAudioPacks(
                        listOf(InstalledAudioPack("jpod", "JPod", "jpod_legacy", 12, true)),
                    )
                }
            val first =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    firstResources,
                    savedState,
                )
            advanceUntilIdle()

            assertTrue(first.beginAudioPackPicker())
            first.onAudioPackPicked("content://jpod.zip")
            advanceUntilIdle()

            assertEquals(listOf("content://jpod.zip"), firstResources.audioPreflights)
            assertEquals("jpod", first.uiState.value.pendingReplace?.identity)

            val restoredResources = FakeResourceManager()
            val restored =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    restoredResources,
                    savedState,
                )
            advanceUntilIdle()
            restored.confirmPendingReplace()
            advanceUntilIdle()

            assertEquals(emptyList<String>(), restoredResources.audioPreflights)
            assertEquals(
                listOf(Triple("content://jpod.zip", "jpod", true)),
                restoredResources.audioImports,
            )
        }

    @Test
    fun `an archive holding several packs asks which one before importing any of them`() =
        runTest {
            val resources =
                FakeResourceManager().apply {
                    audioPacksInArchive =
                        listOf(
                            AudioPackCandidate("jpod", "user_files/jpod_files", "ajt"),
                            AudioPackCandidate("nhk16", "user_files/nhk16_files", "nhk16"),
                        )
                }
            val model =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    resources,
                )
            advanceUntilIdle()

            assertTrue(model.beginAudioPackPicker())
            model.onAudioPackPicked("content://collection.tar.xz")
            advanceUntilIdle()

            // Nothing is extracted until the user names a pack: the upstream
            // collection is four packs and tens of gigabytes in one file.
            assertEquals(
                listOf("jpod", "nhk16"),
                model.uiState.value.audioPackChoices.map { it.packId },
            )
            assertTrue(resources.audioImports.isEmpty())

            model.chooseAudioPack("nhk16")
            advanceUntilIdle()

            assertTrue(model.uiState.value.audioPackChoices.isEmpty())
            assertEquals(
                listOf(Triple("content://collection.tar.xz", "nhk16", false)),
                resources.audioImports,
            )
            // Only the chosen subtree is extracted, so jpod's bytes are never touched.
            assertEquals(listOf("user_files/nhk16_files"), resources.audioImportPaths)
        }

    @Test
    fun `multi-pack choice survives recreation without discarding or restaging the archive`() =
        runTest(mainDispatcherRule.dispatcher) {
            val savedState = SavedStateHandle()
            val choices =
                listOf(
                    AudioPackCandidate("jpod", "user_files/jpod_files", "ajt"),
                    AudioPackCandidate("nhk16", "user_files/nhk16_files", "nhk16"),
                )
            val firstResources = FakeResourceManager().apply { audioPacksInArchive = choices }
            val first =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    firstResources,
                    savedState,
                )
            advanceUntilIdle()

            assertTrue(first.beginAudioPackPicker())
            first.onAudioPackPicked("content://collection.tar.xz")
            advanceUntilIdle()
            assertEquals(choices, first.uiState.value.audioPackChoices)

            val restoredResources = FakeResourceManager().apply { audioPacksInArchive = emptyList() }
            val restored =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    restoredResources,
                    savedState,
                )
            advanceUntilIdle()

            assertEquals(choices, restored.uiState.value.audioPackChoices)
            assertTrue(restoredResources.audioPreflights.isEmpty())
            assertEquals(0, restoredResources.audioPreflightDiscardCount)

            restored.chooseAudioPack("nhk16")
            advanceUntilIdle()

            assertEquals(
                listOf(Triple("content://collection.tar.xz", "nhk16", false)),
                restoredResources.audioImports,
            )
            assertEquals(listOf("nhk16"), restoredResources.audioImportFormats)
            assertTrue(restoredResources.audioPreflights.isEmpty())
        }

    @Test
    fun `dismissing the pack choice imports nothing and drops the retained archive`() =
        runTest {
            val resources =
                FakeResourceManager().apply {
                    audioPacksInArchive =
                        listOf(
                            AudioPackCandidate("jpod", "user_files/jpod_files", "ajt"),
                            AudioPackCandidate("forvo", "user_files/forvo_files", "forvo"),
                        )
                }
            val model =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    resources,
                )
            advanceUntilIdle()

            assertTrue(model.beginAudioPackPicker())
            model.onAudioPackPicked("content://collection.tar.xz")
            advanceUntilIdle()
            model.dismissAudioPackChoice()
            advanceUntilIdle()

            assertTrue(model.uiState.value.audioPackChoices.isEmpty())
            assertTrue(resources.audioImports.isEmpty())
        }

    @Test
    fun `an archive holding one pack imports it without asking`() =
        runTest {
            val resources =
                FakeResourceManager().apply {
                    audioPacksInArchive = listOf(AudioPackCandidate("nhk16", "", "nhk16"))
                }
            val model =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    resources,
                )
            advanceUntilIdle()

            assertTrue(model.beginAudioPackPicker())
            model.onAudioPackPicked("content://nhk16.zip")
            advanceUntilIdle()

            assertTrue(model.uiState.value.audioPackChoices.isEmpty())
            assertEquals(
                listOf(Triple("content://nhk16.zip", "nhk16", false)),
                resources.audioImports,
            )
            // An archive that is itself the pack has no sub-path.
            assertEquals(listOf(""), resources.audioImportPaths)
        }

    @Test
    fun `a word list pick delivered to a recreated ViewModel lands on the list it was made for`() =
        runTest(mainDispatcherRule.dispatcher) {
            listOf(WordListKind.BLACKLIST, WordListKind.WHITELIST).forEach { kind ->
                // Process death between launching the picker and the result: the recreated
                // ViewModel is still recovering, which used to drop the pick on the busy guard.
                val resources = FakeResourceManager()
                resources.setStartupReadiness(ResourceStartupReadiness.RECOVERING)
                val restored =
                    viewModel(
                        FakeSettingsRepository(AppSettings()),
                        FakeAnkiSetupManager(emptyList()),
                        resources,
                        SavedStateHandle(),
                    )
                advanceUntilIdle()

                restored.importWordList("content://$kind.txt", kind)
                advanceUntilIdle()
                assertEquals(emptyList<Pair<String, WordListKind>>(), resources.wordListImports)

                resources.setStartupReadiness(ResourceStartupReadiness.READY)
                advanceUntilIdle()

                assertEquals(listOf("content://$kind.txt" to kind), resources.wordListImports)
                assertEquals(kind, restored.uiState.value.wordListTarget)
            }
        }

    @Test
    fun `a word list pick never displaces another import already queued for dispatch`() =
        runTest(mainDispatcherRule.dispatcher) {
            // One pending slot: the pitch pick is confirmed work waiting on startup, and this
            // word-list result arrives without a reservation of its own.
            val resources = FakeResourceManager()
            val model =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    resources,
                    SavedStateHandle(),
                )
            advanceUntilIdle()
            assertTrue(model.beginPitchPicker())
            // Recovery starts while the picker is up, so the pitch result queues instead of running.
            resources.setStartupReadiness(ResourceStartupReadiness.RECOVERING)
            resources.setImportDocument("content://pitch.csv", "Kanjium CSV.csv")
            model.onPitchPicked("content://pitch.csv")
            advanceUntilIdle()
            assertEquals(emptyList<Pair<String, Boolean>>(), resources.pitchImports)

            model.importWordList("content://blacklist.txt", WordListKind.BLACKLIST)
            resources.setStartupReadiness(ResourceStartupReadiness.READY)
            advanceUntilIdle()

            assertEquals(listOf("content://pitch.csv" to false), resources.pitchImports)
            assertEquals(emptyList<Pair<String, WordListKind>>(), resources.wordListImports)
        }

    @Test
    fun `a word list pick never displaces a queued pick for the other list`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources = FakeResourceManager()
            resources.setStartupReadiness(ResourceStartupReadiness.RECOVERING)
            val model =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    resources,
                    SavedStateHandle(),
                )
            advanceUntilIdle()

            model.importWordList("content://blacklist.txt", WordListKind.BLACKLIST)
            advanceUntilIdle()
            assertEquals(emptyList<Pair<String, WordListKind>>(), resources.wordListImports)

            // A result without a reservation: the launch itself is refused while a pick is queued.
            model.importWordList("content://whitelist.txt", WordListKind.WHITELIST)
            resources.setStartupReadiness(ResourceStartupReadiness.READY)
            advanceUntilIdle()

            assertEquals(
                listOf("content://blacklist.txt" to WordListKind.BLACKLIST),
                resources.wordListImports,
            )
        }

    @Test
    fun `a repeated pick for the same word list replaces the queued one`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources = FakeResourceManager()
            resources.setStartupReadiness(ResourceStartupReadiness.RECOVERING)
            val model =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    resources,
                    SavedStateHandle(),
                )
            advanceUntilIdle()

            model.importWordList("content://blacklist-old.txt", WordListKind.BLACKLIST)
            advanceUntilIdle()
            model.importWordList("content://blacklist-new.txt", WordListKind.BLACKLIST)
            resources.setStartupReadiness(ResourceStartupReadiness.READY)
            advanceUntilIdle()

            // The slot being answered is its own, so the newer file is what imports.
            assertEquals(
                listOf("content://blacklist-new.txt" to WordListKind.BLACKLIST),
                resources.wordListImports,
            )
        }

    @Test
    fun `an interrupted whitelist import still offers the whitelist picker after recreation`() =
        runTest(mainDispatcherRule.dispatcher) {
            val savedState = SavedStateHandle()
            val first =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    FakeResourceManager(),
                    savedState,
                )
            advanceUntilIdle()
            first.importWordList("content://whitelist.txt", WordListKind.WHITELIST)
            advanceUntilIdle()

            val restored =
                viewModel(
                    FakeSettingsRepository(AppSettings()),
                    FakeAnkiSetupManager(emptyList()),
                    FakeResourceManager(),
                    savedState,
                )
            advanceUntilIdle()

            // Retry for a WORD_LIST failure opens the picker for this target, not the default one.
            assertEquals(WordListKind.WHITELIST, restored.uiState.value.wordListTarget)
        }

    @Test
    fun `a permanent permission denial holds only while AnkiDroid still refuses`() =
        runTest(mainDispatcherRule.dispatcher) {
            val admission =
                MutableStateFlow(
                    MiningRunAdmissionState(
                        anki = AnkiProviderReadiness.PermissionDenied,
                        ankiRecovery = AnkiRecoveryReadiness.NotChecked,
                        notifications = NotificationPermissionReadiness.READY,
                        target = AnkiMiningTargetReadiness.NotChecked,
                    ),
                )
            val model =
                viewModel(FakeSettingsRepository(AppSettings()), FakeAnkiSetupManager(emptyList()), admission = admission)
            advanceUntilIdle()

            model.permissionBlocked()
            advanceUntilIdle()
            assertEquals(AnkiDroidSetupAction.OPEN_APP_SETTINGS, model.uiState.value.ankiDroidAction)

            // Granted in Android settings, revoked later: the first ask is offered again.
            admission.value = admission.value.copy(anki = AnkiProviderReadiness.Ready(apiSpecVersion = 7, versionCode = 1L))
            advanceUntilIdle()
            admission.value = admission.value.copy(anki = AnkiProviderReadiness.PermissionDenied)
            advanceUntilIdle()
            assertEquals(AnkiDroidSetupAction.REQUEST_PERMISSION, model.uiState.value.ankiDroidAction)
        }

    @Test
    fun `an unreadable settings store still renders setup`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources = FakeResourceManager()

            // uiState is combine(...).stateIn(viewModelScope): a settings read which throws would
            // reach Android's uncaught handler instead of rendering. Setup shows defaults, and
            // every write here stays a read-modify-write, so nothing on screen can be persisted.
            val viewModel =
                viewModel(
                    repository = UnreadableSettingsRepository(),
                    setup = FakeAnkiSetupManager(emptyList()),
                    resources = resources,
                )
            advanceUntilIdle()

            assertEquals(ResourceStartupReadiness.READY, viewModel.uiState.value.resourceStartup)
            assertNull(viewModel.uiState.value.noteType)
        }

    private fun installedFrequency(sourceId: String, sourceName: String) =
        InstalledFrequencySource(
            sourceId = sourceId,
            sourceName = sourceName,
            format = "zip",
            entryCount = 100,
            schemaOk = true,
            schemaVersion = 1,
            isCategorical = false,
            rebuildSourcePath = null,
        )

    private fun installedDictionary(
        slotId: String,
        sourceName: String,
        valid: Boolean = true,
    ) = InstalledDictionary(
        slotId = slotId,
        occupied = true,
        valid = valid,
        sourceName = sourceName,
        sourceRevision = "1",
        format = "yomitan",
        entryCount = if (valid) 1 else 0,
        schemaOk = valid,
        embeddedAttribution = emptyMap(),
        catalogResourceId = null,
        attribution = emptyList(),
        rebuildSourcePath = null,
    )

    private fun installedPitch(
        sourceId: String,
        sourceName: String,
    ) = InstalledPitchSource(
        sourceId = sourceId,
        sourceName = sourceName,
        sourceRevision = "2026-07-17",
        format = "csv",
        entryCount = 1000,
        schemaOk = true,
        schemaVersion = 1,
        rebuildSourcePath = null,
    )

    @Test
    fun `one tap installs UniDic and then the recommended set`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources = FakeResourceManager()
            val model = viewModel(FakeSettingsRepository(AppSettings()), FakeAnkiSetupManager(emptyList()), resources = resources)
            advanceUntilIdle()

            model.installRequiredResources()
            advanceUntilIdle()

            assertEquals(1, resources.uniDicInstalls)
            assertEquals(listOf<String?>(null), resources.recommendedInstalls)
        }

    @Test
    fun `a failed UniDic install stops the chain before the recommended set`() =
        runTest(mainDispatcherRule.dispatcher) {
            val resources = FakeResourceManager().apply { uniDicInstallSucceeds = false }
            val model = viewModel(FakeSettingsRepository(AppSettings()), FakeAnkiSetupManager(emptyList()), resources = resources)
            advanceUntilIdle()

            model.installRequiredResources()
            advanceUntilIdle()

            assertEquals(1, resources.uniDicInstalls)
            assertEquals(emptyList<String?>(), resources.recommendedInstalls)
        }

    private fun viewModel(
        repository: AppSettingsRepository,
        setup: FakeAnkiSetupManager,
        resources: FakeResourceManager = FakeResourceManager(),
        savedStateHandle: SavedStateHandle = SavedStateHandle(),
        languageProfileSource: LanguageProfileSource? = null,
        noteTypeFillSource: NoteTypeFillSource? = null,
        admission: MutableStateFlow<MiningRunAdmissionState> =
            MutableStateFlow(
                MiningRunAdmissionState(
                    anki = AnkiProviderReadiness.NotChecked,
                    ankiRecovery = AnkiRecoveryReadiness.NotChecked,
                    notifications = NotificationPermissionReadiness.READY,
                    target = AnkiMiningTargetReadiness.NotChecked,
                ),
            ),
    ): SetupViewModel =
        SetupViewModel(
            resources = resources,
            settingsRepository = repository,
            ankiSetup = setup,
            pythonReadiness = MutableStateFlow(PythonRuntimeReadiness.Pending),
            miningAdmission = admission,
            runtimeWorkState = MutableStateFlow<RuntimeWorkCoordinator.Kind?>(null),
            refreshExternalReadiness = {},
            strings = testStringResourceResolver,
            savedStateHandle = savedStateHandle,
            languageProfileSource = languageProfileSource,
            noteTypeFillSource = noteTypeFillSource,
        )

    private fun lapisFill(boldTarget: Boolean = false) =
        NoteTypeFill(
            preset =
                NoteTypePreset(
                    id = "lapis",
                    name = "Lapis",
                    pitchCategoryFormat = PitchCategoryFormat.ROMAJI,
                    cardTypeMarkerFields =
                        mapOf(
                            CardType.WORD_AND_SENTENCE to "IsWordAndSentenceCard",
                            CardType.CLICK to "IsClickCard",
                            CardType.SENTENCE to "IsSentenceCard",
                            CardType.AUDIO to "IsAudioCard",
                        ),
                    supportedCardTypes = CardType.entries.toSet(),
                    boldTargetInSentence = boldTarget,
                ),
            fields = LAPIS_MAP,
            extraFields = emptyMap(),
        )

    private fun model(name: String, vararg fields: String) =
        ModelSummary(id = name.hashCode().toLong(), name = name, fieldNames = fields.toList())

    private class UnreadableSettingsRepository : AppSettingsRepository {
        override val settings: Flow<AppSettings> =
            flow { throw IOException("transient read failure") }

        override suspend fun update(settings: AppSettings) = error("write not expected")

        override suspend fun update(transform: (AppSettings) -> AppSettings) =
            error("write not expected")
    }

    private class FakeSettingsRepository(initial: AppSettings) : AppSettingsRepository {
        private val mutableSettings = MutableStateFlow(AppSettingsValidator.validate(initial))
        override val settings: Flow<AppSettings> = mutableSettings.asStateFlow()
        var writeCount = 0
            private set
        var writeAttempts = 0
            private set
        var failWrites = false
        val current: AppSettings
            get() = mutableSettings.value

        override suspend fun update(settings: AppSettings) {
            writeAttempts += 1
            if (failWrites) error("settings unavailable")
            mutableSettings.value = AppSettingsValidator.validate(settings)
            writeCount += 1
        }

        override suspend fun update(transform: (AppSettings) -> AppSettings) {
            writeAttempts += 1
            if (failWrites) error("settings unavailable")
            mutableSettings.value = AppSettingsValidator.validate(transform(mutableSettings.value))
            writeCount += 1
        }
    }

    private class FakeAnkiSetupManager(
        models: List<ModelSummary>,
        deckNames: List<String> = emptyList(),
        unusableDecksHidden: Boolean = false,
    ) : AnkiSetupManager {
        private val mutableState =
            MutableStateFlow(
                AnkiSetupManagerState(
                    availableNoteTypes = models,
                    availableDeckNames = deckNames,
                    unusableDecksHidden = unusableDecksHidden,
                ),
            )
        override val state: StateFlow<AnkiSetupManagerState> = mutableState.asStateFlow()
        var refreshCount = 0
            private set
        var lastFieldMap: Map<String, String> = emptyMap()
            private set
        var lastCardTypeMarkerField: String? = null
            private set

        override fun refresh(
            noteType: String?,
            fieldMap: Map<String, String>,
            cardTypeMarkerField: String?,
        ) {
            refreshCount += 1
            lastFieldMap = fieldMap
            lastCardTypeMarkerField = cardTypeMarkerField
        }

        override fun dismissFailure() = Unit
    }

    private class FakeResourceManager : ResourceManager {
        private data class ImportDocument(
            val displayName: String,
            val mimeType: String?,
            val leadingBytes: ByteArray,
        )

        val previewCalls = mutableListOf<Pair<String, ResourceImportFileKind>>()
        val importCalls = mutableListOf<Pair<String, KnownWordsSourceFormat>>()
        var confirmCount = 0
        var dismissCount = 0
        var knownWordsRetryCount = 0
        val searchCalls = mutableListOf<Pair<String, Boolean>>()
        val removeCalls = mutableListOf<List<String>>()
        val resetCalls = mutableListOf<KnownWordsResetScope>()
        val exportCalls = mutableListOf<String>()

        val frequencyImports = mutableListOf<Triple<String, String, Boolean>>()
        val frequencySourceNames = mutableListOf<String>()
        val frequencyFormats = mutableListOf<FrequencySourceFormat>()
        val customDictionaryPreflights = mutableListOf<String>()
        val customDictionaryImports = mutableListOf<Triple<String, String, Boolean>>()
        var customDictionaryDerivedSlot = "fixture-dictionary"
        val pitchImports = mutableListOf<Pair<String, Boolean>>()
        val pitchSourceNames = mutableListOf<String>()
        val pitchFormats = mutableListOf<PitchAccentSourceFormat>()
        val audioPreflights = mutableListOf<String>()
        val audioImports = mutableListOf<Triple<String, String, Boolean>>()
        val audioImportPaths = mutableListOf<String>()
        val audioImportFormats = mutableListOf<String>()
        var audioPacksInArchive = listOf(AudioPackCandidate("jpod", "jpod_files", "ajt"))
        var audioPreflightDiscardCount = 0
            private set
        val retainedResourceImports = mutableListOf<String>()
        val releasedResourceImports = mutableListOf<String>()
        var retainFailure: SafAccessException? = null
        var retainGate: suspend (String) -> Unit = {}
        val deletedResources = mutableListOf<Pair<InstalledResourceKind, String>>()
        private val importDocuments = mutableMapOf<String, ImportDocument>()
        private val mutableState =
            MutableStateFlow(
                ResourceManagerState(startupReadiness = ResourceStartupReadiness.READY),
            )

        override val state: StateFlow<ResourceManagerState> = mutableState.asStateFlow()

        fun setInstalledFrequencySources(sources: List<InstalledFrequencySource>) {
            mutableState.value = mutableState.value.copy(frequencySources = sources)
        }

        fun setInstalledDictionaries(dictionaries: List<InstalledDictionary>) {
            mutableState.value = mutableState.value.copy(dictionaries = dictionaries)
        }

        fun setInstalledPitchSources(sources: List<InstalledPitchSource>) {
            mutableState.value = mutableState.value.copy(pitchSources = sources)
        }

        fun setInstalledAudioPacks(packs: List<InstalledAudioPack>) {
            mutableState.value = mutableState.value.copy(audioPacks = packs)
        }

        val recommendedInstalls = mutableListOf<String?>()

        override suspend fun installRecommendedResources() {
            recommendedInstalls += null
        }

        override suspend fun installRecommendedResources(language: String): Boolean {
            recommendedInstalls += language
            return true
        }

        fun setFailure(failure: ResourceFailure) {
            mutableState.value = mutableState.value.copy(failure = failure)
        }

        fun setStartupReadiness(readiness: ResourceStartupReadiness) {
            mutableState.value = mutableState.value.copy(startupReadiness = readiness)
        }

        fun setImportDocument(
            uri: String,
            displayName: String,
            mimeType: String? = null,
            leadingBytes: ByteArray = byteArrayOf(),
        ) {
            importDocuments[uri] = ImportDocument(displayName, mimeType, leadingBytes)
        }

        var recoveries = 0
            private set
        var updateCheckRunning = false

        override fun isUpdateCheckRunning(): Boolean = updateCheckRunning

        override suspend fun recoverAndRefresh() {
            recoveries += 1
        }

        var uniDicInstalls = 0
        var uniDicInstallSucceeds = true

        override suspend fun installUniDic() {
            uniDicInstalls += 1
            if (uniDicInstallSucceeds) {
                mutableState.value =
                    mutableState.value.copy(
                        installedUniDic =
                            InstalledUniDic(
                                resourceId = "unidic-lite-1.0.8",
                                dicDir = "/dic",
                                treeSha256 = "0".repeat(64),
                                fileCount = 1,
                                sizeBytes = 1,
                                alreadyInstalled = false,
                                attribution = emptyList(),
                            ),
                    )
            }
        }

        override suspend fun installCatalogDictionary(resourceId: String, replace: Boolean) = Unit

        override suspend fun preflightCustomDictionary(uri: String): String {
            customDictionaryPreflights += uri
            return customDictionaryDerivedSlot
        }

        override suspend fun importCustomDictionary(uri: String, slotId: String, replace: Boolean) {
            customDictionaryImports += Triple(uri, slotId, replace)
        }

        override suspend fun retainResourceImport(uri: String): RetainedResourceImport {
            retainedResourceImports += uri
            retainGate(uri)
            retainFailure?.let { throw it }
            val document =
                importDocuments[uri]
                    ?: ImportDocument(
                        displayName = uri.substringAfterLast('/'),
                        mimeType = null,
                        leadingBytes = byteArrayOf(),
                    )
            return RetainedResourceImport(
                uri = uri,
                displayName = document.displayName,
                fileKind =
                    detectResourceImportFileKind(
                        displayName = document.displayName,
                        mimeType = document.mimeType,
                        readLeadingBytes = { document.leadingBytes },
                    ),
            )
        }

        override suspend fun releaseResourceImport(uri: String) {
            releasedResourceImports += uri
        }

        override suspend fun deleteInstalledResource(
            kind: InstalledResourceKind,
            id: String,
        ) {
            deletedResources += kind to id
        }

        override suspend fun importFrequencySource(
            uri: String,
            sourceId: String,
            sourceName: String,
            format: FrequencySourceFormat,
            replace: Boolean,
        ) {
            frequencyImports += Triple(uri, sourceId, replace)
            frequencySourceNames += sourceName
            frequencyFormats += format
        }

        override suspend fun importPitchAccent(
            uri: String,
            sourceId: String,
            sourceName: String,
            format: PitchAccentSourceFormat,
            replace: Boolean,
        ) {
            pitchImports += uri to replace
            pitchSourceNames += sourceName
            pitchFormats += format
        }

        override suspend fun preflightAudioPack(uri: String): List<AudioPackCandidate> {
            audioPreflights += uri
            return audioPacksInArchive
        }

        override suspend fun importAudioPack(uri: String, pack: AudioPackCandidate, replace: Boolean) {
            audioImports += Triple(uri, pack.packId, replace)
            audioImportPaths += pack.packPath
            audioImportFormats += pack.format
        }

        override suspend fun discardAudioPackPreflight() {
            audioPreflightDiscardCount += 1
        }

        override suspend fun importKnownWords(uri: String, format: KnownWordsSourceFormat) {
            importCalls += uri to format
        }

        override suspend fun previewKnownWords(uri: String, fileKind: ResourceImportFileKind) {
            previewCalls += uri to fileKind
        }

        val wordListImports = mutableListOf<Pair<String, WordListKind>>()
        val wordListRemovals = mutableListOf<WordListKind>()

        override suspend fun importWordList(uri: String, kind: WordListKind) {
            wordListImports += uri to kind
        }

        override suspend fun removeWordList(kind: WordListKind) {
            wordListRemovals += kind
        }

        override suspend fun removeWordList(kind: WordListKind, language: String) {
            wordListRemovals += kind
        }

        override fun wordListPath(kind: WordListKind, language: String): String? = null

        override suspend fun confirmKnownWordsImport() {
            confirmCount += 1
        }

        override fun dismissKnownWordsImportPreview() {
            dismissCount += 1
        }

        override suspend fun retryKnownWordsFailure() {
            knownWordsRetryCount += 1
        }

        override suspend fun searchKnownWords(query: String, loadMore: Boolean) {
            searchCalls += query to loadMore
        }

        override suspend fun removeKnownWords(words: List<String>) {
            removeCalls += words
        }

        override suspend fun resetKnownWords(scope: KnownWordsResetScope) {
            resetCalls += scope
        }

        override suspend fun removeMinedWords(words: List<String>, language: String) = false

        override suspend fun exportKnownWords(uri: String) {
            exportCalls += uri
        }

        override suspend fun lookup(slotId: String, term: String) = Unit

        override fun cancelActive() = Unit

        override fun dismissFailure() = Unit
    }

    private companion object {
        val LAPIS_FIELDS =
            listOf(
                "Expression", "ExpressionFurigana", "ExpressionReading", "ExpressionAudio", "SelectionText",
                "MainDefinition", "DefinitionPicture", "Sentence", "SentenceFurigana", "SentenceAudio", "Picture",
                "Glossary", "Hint", "IsWordAndSentenceCard", "IsClickCard", "IsSentenceCard", "IsAudioCard",
                "PitchPosition", "PitchCategories", "Frequency", "FreqSort", "MiscInfo",
            )

        val LAPIS_MAP =
            mapOf(
                "word" to "Expression",
                "sentence" to "Sentence",
                "definition" to "MainDefinition",
                "glossary" to "Glossary",
                "picture" to "Picture",
                "audio" to "SentenceAudio",
                "expression_audio" to "ExpressionAudio",
                "expression_furigana" to "ExpressionFurigana",
                "expression_reading" to "ExpressionReading",
                "sentence_furigana" to "SentenceFurigana",
                "sentence_reading" to "",
                "pitch_position" to "PitchPosition",
                "pitch_category" to "PitchCategories",
                "pitch_graph" to "",
                "pitch_text" to "",
                "frequency" to "Frequency",
                "frequency_sort" to "FreqSort",
                "source" to "MiscInfo",
                "sentence_translation" to "",
                "language" to "",
            )
    }
}
