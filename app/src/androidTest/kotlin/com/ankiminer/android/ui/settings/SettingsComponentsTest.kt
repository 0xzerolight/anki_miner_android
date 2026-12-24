package com.ankiminer.android.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ankiminer.android.anki.provider.AnkiPendingRemediation
import com.ankiminer.android.anki.provider.AnkiProviderReadiness
import com.ankiminer.android.anki.provider.AnkiRecoveryReadiness
import com.ankiminer.android.anki.provider.AnkiRemediationInventory
import com.ankiminer.android.anki.provider.AnkiRemediationType
import com.ankiminer.android.anki.provider.ModelSummary
import com.ankiminer.android.anki.provider.NoteTypeSetupStatus
import com.ankiminer.android.data.RuntimeWorkCoordinator
import com.ankiminer.android.data.anki.AnkiRecoveryInventoryStatus
import com.ankiminer.android.data.resources.InstalledResourceKind
import com.ankiminer.android.data.resources.InstalledWordList
import com.ankiminer.android.data.resources.ResourceOperationPhase
import com.ankiminer.android.data.resources.ResourceOperationProgress
import com.ankiminer.android.data.resources.ResourceManagerState
import com.ankiminer.android.data.resources.ResourceProgressUnit
import com.ankiminer.android.data.resources.ResourceStartupReadiness
import com.ankiminer.android.data.resources.WordListKind
import com.ankiminer.android.data.settings.AppSettings
import com.ankiminer.android.data.settings.CardType
import com.ankiminer.android.data.settings.EngineDefaults
import com.ankiminer.android.ui.theme.AnkiMinerTheme
import com.ankiminer.android.ui.theme.SupportingText
import com.ankiminer.android.ui.theme.ThemePalettes
import com.ankiminer.android.vm.PendingResourceDelete
import com.ankiminer.android.vm.SettingsDraft
import com.ankiminer.android.vm.SettingsSaveState
import com.ankiminer.android.vm.SetupUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SettingsComponentsTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun nextMovesToFollowingNumericFieldAndDoneClearsFocus() {
        var first by mutableStateOf("")
        var second by mutableStateOf("")
        composeRule.setContent {
            AnkiMinerTheme {
                Column {
                    NumericField(
                        value = first,
                        onChange = { first = it },
                        label = "First value",
                        imeAction = ImeAction.Next,
                    )
                    NumericField(
                        value = second,
                        onChange = { second = it },
                        label = "Final value",
                        imeAction = ImeAction.Done,
                    )
                }
            }
        }

        val firstField = composeRule.onNode(hasText("First value") and hasSetTextAction())
        val finalField = composeRule.onNode(hasText("Final value") and hasSetTextAction())
        firstField.performClick().assertIsFocused()
        firstField.performImeAction()
        finalField.assertIsFocused()
        finalField.performImeAction()
        finalField.assertIsNotFocused()
    }

    @Test
    fun fieldsCarryASupportingLineOnlyWhileInvalid() {
        var error by mutableStateOf<String?>("Complete or clear this number")
        composeRule.setContent {
            AnkiMinerTheme {
                NumericField(
                    value = ".",
                    onChange = {},
                    label = "Audio padding",
                    error = error,
                )
            }
        }

        composeRule.onNodeWithText("Complete or clear this number").assertIsDisplayed()

        // A valid field is one line: no permanent hint underneath it.
        error = null
        composeRule.onNodeWithText("Complete or clear this number").assertDoesNotExist()
    }

    @Test
    fun malformedPastedNumberRemainsVisibleForFieldValidation() {
        var value by mutableStateOf("")
        composeRule.setContent {
            AnkiMinerTheme {
                NumericField(
                    value = value,
                    onChange = { value = it },
                    label = "Workers",
                    integer = true,
                    error =
                        value
                            .takeIf { it.isNotEmpty() && it.toIntOrNull() == null }
                            ?.let { "Enter a whole number" },
                )
            }
        }

        composeRule
            .onNode(hasText("Workers") and hasSetTextAction())
            .performTextReplacement("33 workers")

        composeRule.onNodeWithText("33 workers").assertIsDisplayed()
        composeRule.onNodeWithText("Enter a whole number").assertIsDisplayed()
    }

    @Test
    fun adaptiveChoiceSelectorUsesVerticalRadioRowsBelowCompactBreakpoint() {
        setChoiceSelector(width = 359.dp, fontScale = 1f)

        composeRule
            .onAllNodes(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup),
                useUnmergedTree = true,
            ).assertCountEquals(1)
        composeRule
            .onAllNodes(
                SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton),
            ).assertCountEquals(3)
        val tops =
            OPTIONS.map { label ->
                composeRule
                    .onNodeWithText(label)
                    .assertHeightIsAtLeast(48.dp)
                    .fetchSemanticsNode()
                    .boundsInRoot
                    .top
            }
        assertTrue(tops.zipWithNext().all { (first, second) -> second > first })
    }

    @Test
    fun adaptiveChoiceSelectorKeepsWideNormalTextInOneSegmentedRow() {
        setChoiceSelector(width = 480.dp, fontScale = 1f)

        val tops =
            OPTIONS.map { label ->
                composeRule
                    .onNodeWithText(label)
                    .assertHeightIsAtLeast(48.dp)
                    .fetchSemanticsNode()
                    .boundsInRoot
                    .top
            }
        tops.drop(1).forEach { top -> assertEquals(tops.first(), top, 0.5f) }
    }

    @Test
    fun adaptiveChoiceSelectorStacksAtLargeFontEvenWhenWide() {
        setChoiceSelector(width = 600.dp, fontScale = 1.3f)

        val tops =
            OPTIONS.map { label ->
                composeRule.onNodeWithText(label).fetchSemanticsNode().boundsInRoot.top
            }
        assertTrue(tops.zipWithNext().all { (first, second) -> second > first })
    }

    private fun setChoiceSelector(
        width: Dp,
        fontScale: Float,
    ) {
        composeRule.setContent {
            val baseDensity = LocalDensity.current.density
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity, fontScale),
            ) {
                AnkiMinerTheme {
                    Box(Modifier.requiredWidth(width)) {
                        AdaptiveChoiceSelector(
                            values = OPTIONS,
                            selected = OPTIONS.first(),
                            label = { it },
                            onSelect = {},
                        )
                    }
                }
            }
        }
    }

    @Test
    fun resourceDeleteDialogNamesTheSlotAndConfirms() {
        var confirmed = false
        composeRule.setContent {
            AnkiMinerTheme {
                ResourceDeleteDialog(
                    pending =
                        PendingResourceDelete(
                            kind = InstalledResourceKind.PITCH,
                            identity = "kanjium",
                            installedLabel = "Kanjium",
                        ),
                    busy = false,
                    onConfirm = { confirmed = true },
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("Remove Kanjium?").assertIsDisplayed()
        composeRule.onNodeWithText("Remove").performClick()

        assertTrue(confirmed)
    }

    @Test
    fun resourceDeleteDialogDismissDeletesNothing() {
        var confirmed = false
        var dismissed = false
        composeRule.setContent {
            AnkiMinerTheme {
                ResourceDeleteDialog(
                    pending =
                        PendingResourceDelete(
                            kind = InstalledResourceKind.PITCH,
                            identity = "kanjium",
                            installedLabel = "Kanjium",
                        ),
                    busy = false,
                    onConfirm = { confirmed = true },
                    onDismiss = { dismissed = true },
                )
            }
        }

        composeRule.onNodeWithText("Cancel").performClick()

        assertTrue(dismissed)
        assertEquals(false, confirmed)
    }

    @Test
    fun prefilledDefaultIsRealFieldTextAndClearingRevealsTheInheritLine() {
        var padding by mutableStateOf(EngineDefaults.AUDIO_PADDING_SECONDS.toString())
        composeRule.setContent {
            AnkiMinerTheme {
                NumericField(
                    value = padding,
                    onChange = { padding = it },
                    label = "Audio padding",
                    placeholder = inheritedDefault(EngineDefaults.AUDIO_PADDING_SECONDS),
                )
            }
        }

        // The default is editable field text, not a hint: the field arrives prefilled with it.
        composeRule
            .onNode(hasSetTextAction())
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.EditableText,
                    AnnotatedString("0.3"),
                ),
            )

        composeRule.onNode(hasSetTextAction()).performTextReplacement("0.8")

        // Once the user owns the value the inherited one must not linger beside it.
        composeRule.onNodeWithText("0.8").assertIsDisplayed()
        composeRule.onAllNodesWithText("0.3").assertCountEquals(0)

        composeRule.onNode(hasSetTextAction()).performTextClearance()

        // Cleared back to blank, the inherited value returns as the supporting line under the field.
        composeRule.onNodeWithText("0.3").assertIsDisplayed()
    }

    @Test
    fun busyAnkiNoteTypeOptionsAreDisabled() {
        setBusyAnkiTarget()

        dropdown("Note type", "First").performClick()

        composeRule.onNodeWithText("Second").assertIsNotEnabled()
    }

    @Test
    fun busyAnkiFieldMappingOptionsAreDisabled() {
        setBusyAnkiTarget(
            noteTypeStatus = NoteTypeSetupStatus.FieldsMissing(listOf("word")),
            fieldMap = mapOf("word" to "Expression", "sentence" to "Marker"),
        )

        // Not the Word dropdown: by the first-field rule it offers only the note type's first
        // field, so it has no second option to assert against.
        dropdown("Sentence", "Marker").performClick()

        composeRule.onNodeWithText("Reading").assertIsNotEnabled()
    }

    @Test
    fun busyAnkiCardTypeOptionsAreDisabled() {
        setBusyAnkiTarget()

        dropdown("Default card type", "Not mapped").performClick()

        composeRule.onNodeWithText("Word and sentence").assertIsNotEnabled()
    }

    @Test
    fun busyAnkiCardTypeMarkerOptionsAreDisabled() {
        setBusyAnkiTarget(
            fieldMap = mapOf("word" to "Expression"),
            cardType = CardType.WORD_AND_SENTENCE,
            markerField = "Marker",
        )

        // A chosen marker sits behind desktop's "Customize marker field names" disclosure.
        composeRule.onNodeWithText("Customise marker field names").performClick()
        dropdown("Marker field", "Marker").performClick()

        composeRule.onNodeWithText("Reading").assertIsNotEnabled()
    }

    @Test
    fun themePickerRowsExposeRadioButtonSemantics() {
        val palette = ThemePalettes.all.first()
        composeRule.setContent {
            AnkiMinerTheme {
                ThemePickerDialog(
                    title = "Choose theme",
                    selectedKey = palette.key,
                    onSelect = {},
                    onDismiss = {},
                )
            }
        }

        composeRule
            .onNodeWithTag(ThemePickerTestTags.row(palette.key))
            .assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
    }

    @Test
    fun determinateItemsProgressShowsPhaseLabelAndCount() {
        composeRule.setContent {
            AnkiMinerTheme {
                ResourceOperationCard(
                    operation =
                        ResourceOperationProgress(
                            operationId = "op-1",
                            label = "JMdict",
                            phase = ResourceOperationPhase.IMPORTING,
                            completed = 3,
                            total = 30,
                            unit = ResourceProgressUnit.ITEMS,
                        ),
                    onCancel = {},
                )
            }
        }

        composeRule.onNodeWithText("Importing…").assertIsDisplayed()
        composeRule.onNodeWithText("3 of 30").assertIsDisplayed()
    }

    @Test
    fun determinateBytesProgressShowsMebibyteCount() {
        composeRule.setContent {
            AnkiMinerTheme {
                ResourceOperationCard(
                    operation =
                        ResourceOperationProgress(
                            operationId = "op-2",
                            label = "Audio pack",
                            phase = ResourceOperationPhase.DOWNLOADING,
                            completed = 5L * BYTES_PER_MEBIBYTE,
                            total = 10L * BYTES_PER_MEBIBYTE,
                            unit = ResourceProgressUnit.BYTES,
                        ),
                    onCancel = {},
                )
            }
        }

        composeRule.onNodeWithText("Downloading…").assertIsDisplayed()
        composeRule.onNodeWithText("5.0 of 10.0 MiB").assertIsDisplayed()
    }

    @Test
    fun zeroTotalProgressRendersIndeterminateWithNoCountText() {
        composeRule.setContent {
            AnkiMinerTheme {
                ResourceOperationCard(
                    operation =
                        ResourceOperationProgress(
                            operationId = "op-3",
                            label = "Frequency list",
                            phase = ResourceOperationPhase.FINALIZING,
                            completed = 0,
                            total = 0,
                            unit = ResourceProgressUnit.ITEMS,
                        ),
                    onCancel = {},
                )
            }
        }

        composeRule.onNodeWithText("Finishing…").assertIsDisplayed()
        composeRule.onNodeWithText("0 of 0").assertDoesNotExist()
    }

    @Test
    fun wordListOffersRemoveOnlyOnceAFileIsImported() {
        var state by mutableStateOf(SetupUiState(resourceStartup = ResourceStartupReadiness.READY))
        composeRule.setContent {
            AnkiMinerTheme {
                WordListImportCard(
                    state = state,
                    blacklistEnabled = null,
                    whitelistEnabled = null,
                    onImport = {},
                    onRemove = {},
                    onBlacklistEnabledChange = {},
                    onWhitelistEnabledChange = {},
                )
            }
        }

        composeRule.onAllNodesWithText("Remove").assertCountEquals(0)
        composeRule.runOnIdle {
            state =
                state.copy(
                    wordLists = listOf(InstalledWordList(WordListKind.BLACKLIST, entryCount = 12, sizeBytes = 64)),
                )
        }
        composeRule.onAllNodesWithText("Remove").assertCountEquals(1)
    }

    @Test
    fun settingFieldLabelStaysOnOneLineAtDoubleFontScale() {
        composeRule.setContent {
            val baseDensity = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(baseDensity, 2f)) {
                AnkiMinerTheme {
                    Box(Modifier.requiredWidth(320.dp)) {
                        SettingTextField(
                            value = "0.3",
                            onChange = {},
                            label = "Screenshot offset in seconds",
                        )
                    }
                }
            }
        }

        val layouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithText("Screenshot offset in seconds", useUnmergedTree = true)
            .fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult]
            .action
            ?.invoke(layouts)
        assertEquals(1, layouts.single().lineCount)
    }

    /** Spanish for "Default card type", which wrapped and printed over the line above. */
    @Test
    fun dropdownLabelStaysOnOneLineAtDoubleFontScale() {
        val label = "Tipo de tarjeta predeterminado"
        composeRule.setContent {
            val baseDensity = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(baseDensity, 2f)) {
                AnkiMinerTheme {
                    Box(Modifier.requiredWidth(320.dp)) {
                        SettingsDropdown(
                            label = label,
                            options = listOf("" to "No asignado"),
                            selected = "",
                            onSelect = {},
                        )
                    }
                }
            }
        }

        assertEquals(1, textLayout(label).lineCount)
    }

    @Test
    fun aDisabledChoiceGreysItsLabel() {
        var disabledLabel = Color.Unspecified
        composeRule.setContent {
            AnkiMinerTheme {
                disabledLabel = MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
                NullableChoice(
                    label = "Animated format",
                    value = null,
                    engineDefault = OPTIONS.first(),
                    values = OPTIONS,
                    optionLabel = { it },
                    onChange = {},
                    enabled = false,
                )
            }
        }

        assertEquals(disabledLabel, textLayout("Animated format").layoutInput.style.color)
    }

    @Test
    fun aFloatingFieldLabelStaysBelowTheLineAboveIt() {
        composeRule.setContent {
            val baseDensity = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(baseDensity, 2f)) {
                AnkiMinerTheme {
                    Column(Modifier.requiredWidth(320.dp)) {
                        SupportingText("96 kbps is plenty for speech.")
                        SettingTextField(value = "0.3", onChange = {}, label = "Audio padding")
                    }
                }
            }
        }

        fun boundsOf(text: String) =
            composeRule.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(boundsOf("Audio padding").top >= boundsOf("96 kbps is plenty for speech.").bottom)
    }

    /** A validation error wraps to several lines; Retry keeps its own width and the error palette. */
    @Test
    fun aLongSaveFailureLeavesRetryItsWidthAndAReadableLabel() {
        var onErrorContainer = Color.Unspecified
        composeRule.setContent {
            AnkiMinerTheme {
                onErrorContainer = MaterialTheme.colorScheme.onErrorContainer
                Box(Modifier.requiredWidth(320.dp)) {
                    SettingsSaveStatus(
                        state = SettingsSaveState.Failed(1L),
                        error = "Deck name must be non-empty, NFC text without surrounding whitespace",
                        onRetry = {},
                    )
                }
            }
        }

        composeRule.onNodeWithText("Retry").assertWidthIsAtLeast(48.dp)
        assertEquals(onErrorContainer, textLayout("Retry").layoutInput.style.color)
    }

    /** The detail once shared the label's line and, at large text, took all of it. */
    @Test
    fun aCheckboxRowKeepsItsWholeLabelBesideADetailAtDoubleFontScale() {
        val label = "Japanese::Mining::Sentences from anime"
        composeRule.setContent {
            val baseDensity = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(baseDensity, 2f)) {
                AnkiMinerTheme {
                    Box(Modifier.requiredWidth(320.dp)) {
                        BooleanSetting(
                            label = label,
                            checked = true,
                            onCheckedChange = {},
                            detail = "Saved choice; not currently discovered",
                        )
                    }
                }
            }
        }

        composeRule.onNodeWithText(label, useUnmergedTree = true).assertWidthIsAtLeast(100.dp)
        val layout = textLayout(label)
        assertFalse(layout.isLineEllipsized(layout.lineCount - 1))
    }

    @Test
    fun aHoistedOpenMappingShowsTheFieldRows() {
        composeRule.setContent {
            AnkiMinerTheme {
                AnkiTargetCard(
                    state =
                        SetupUiState(
                            resourceStartup = ResourceStartupReadiness.READY,
                            anki = AnkiProviderReadiness.Ready(apiSpecVersion = 7, versionCode = 1L),
                            availableNoteTypes = listOf(ModelSummary(id = 1L, name = "Basic", fieldNames = listOf("Front", "Back"))),
                            noteType = "Basic",
                            fieldMap = mapOf("word" to "Front", "definition" to "Back"),
                        ),
                    onSelectNoteType = {},
                    onSetFieldMapping = { _, _ -> },
                    onSelectCardType = {},
                    onSelectCardTypeMarker = {},
                    onFillFieldsAutomatically = {},
                    mappingExpanded = true,
                )
            }
        }

        composeRule.onNodeWithText("Definition").assertExists()
    }

    /** The mapping's own copy of the header sat 12dp right of the controls around it. */
    @Test
    fun theFieldMappingHeaderLinesUpWithItsSiblingsAndOpensTheRows() {
        composeRule.setContent {
            AnkiMinerTheme {
                AnkiTargetCard(
                    state =
                        SetupUiState(
                            resourceStartup = ResourceStartupReadiness.READY,
                            anki = AnkiProviderReadiness.Ready(apiSpecVersion = 7, versionCode = 1L),
                            availableNoteTypes = listOf(ModelSummary(id = 1L, name = "Basic", fieldNames = listOf("Front", "Back"))),
                            noteType = "Basic",
                            fieldMap = mapOf("word" to "Front"),
                            noteTypeStatus = NoteTypeSetupStatus.Verified(1L),
                        ),
                    onSelectNoteType = {},
                    onSetFieldMapping = { _, _ -> },
                    onSelectCardType = {},
                    onSelectCardTypeMarker = {},
                    onFillFieldsAutomatically = {},
                )
            }
        }

        fun left(matcher: SemanticsMatcher) =
            composeRule.onNode(matcher, useUnmergedTree = true).fetchSemanticsNode().positionInRoot.x
        val header = hasText("Field mapping (", substring = true)
        assertEquals(left(hasText("Anki note type")), left(header), 1f)

        composeRule.onNodeWithText("Definition").assertDoesNotExist()
        composeRule.onNode(header).performClick()
        composeRule.onNodeWithText("Definition").assertExists()
    }

    /** Desktop moved "Colour the reading by tone" beside the reading rows it colours. */
    @Test
    fun theToneColourToggleFollowsTheReadingRowsOnlyForATonalLanguage() {
        var tonal by mutableStateOf(false)
        composeRule.setContent {
            AnkiMinerTheme {
                AnkiTargetCard(
                    state =
                        SetupUiState(
                            resourceStartup = ResourceStartupReadiness.READY,
                            anki = AnkiProviderReadiness.Ready(apiSpecVersion = 7, versionCode = 1L),
                            availableNoteTypes = listOf(ModelSummary(id = 1L, name = "Basic", fieldNames = listOf("Front", "Back"))),
                            noteType = "Basic",
                            fieldMap = mapOf("word" to "Front"),
                        ),
                    onSelectNoteType = {},
                    onSetFieldMapping = { _, _ -> },
                    onSelectCardType = {},
                    onSelectCardTypeMarker = {},
                    onFillFieldsAutomatically = {},
                    mappingExpanded = true,
                    fieldRowExtras = { key ->
                        AnkiFieldRowSettings(
                            key = key,
                            draft = SettingsDraft.from(AppSettings(), ResourceManagerState()),
                            onDraftChange = {},
                            showsToneColor = tonal,
                            showsPitch = false,
                        )
                    },
                )
            }
        }

        composeRule.onNodeWithTag(SettingsCategoryTestTags.TONE_COLOR).assertDoesNotExist()
        composeRule.runOnIdle { tonal = true }
        composeRule.onNodeWithTag(SettingsCategoryTestTags.TONE_COLOR).assertExists()
        composeRule.onNodeWithTag(SettingsCategoryTestTags.PITCH_FORMAT).assertDoesNotExist()
    }

    private fun textLayout(text: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithText(text, useUnmergedTree = true)
            .fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult]
            .action
            ?.invoke(layouts)
        return layouts.single()
    }

    private fun setBusyAnkiTarget(
        noteTypeStatus: NoteTypeSetupStatus = NoteTypeSetupStatus.Verified(1L),
        fieldMap: Map<String, String> = emptyMap(),
        cardType: CardType? = null,
        markerField: String? = null,
    ) {
        composeRule.setContent {
            AnkiMinerTheme {
                AnkiTargetCard(
                    state =
                        SetupUiState(
                            resourceStartup = ResourceStartupReadiness.READY,
                            anki = AnkiProviderReadiness.Ready(2, null),
                            runtimeWorkKind = RuntimeWorkCoordinator.Kind.MINING,
                            noteTypeStatus = noteTypeStatus,
                            availableNoteTypes =
                                listOf(
                                    ModelSummary(
                                        id = 1L,
                                        name = "First",
                                        fieldNames = listOf("Expression", "Reading", "Marker"),
                                    ),
                                    ModelSummary(
                                        id = 2L,
                                        name = "Second",
                                        fieldNames = listOf("Expression", "Reading", "Marker"),
                                    ),
                                ),
                            noteType = "First",
                            fieldMap = fieldMap,
                            cardType = cardType,
                            cardTypeMarkerField = markerField,
                        ),
                    onSelectNoteType = {},
                    onSetFieldMapping = { _, _ -> },
                    onSelectCardType = {},
                    onSelectCardTypeMarker = {},
                    onFillFieldsAutomatically = {},
                )
            }
        }
    }

    private fun dropdown(
        label: String,
        value: String,
    ) = composeRule.onNode(
        hasText(label) and
            SemanticsMatcher.expectValue(
                SemanticsProperties.EditableText,
                AnnotatedString(value),
            ),
    )

    private companion object {
        val OPTIONS = listOf("First", "Second", "Third")
        const val BYTES_PER_MEBIBYTE = 1024L * 1024L
    }
}
