package com.ankiminer.android.ui.settings

import androidx.annotation.StringRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ankiminer.android.R
import com.ankiminer.android.anki.provider.AnkiProviderReadiness
import com.ankiminer.android.data.resources.AudioPackCandidate
import com.ankiminer.android.data.resources.ResourceOperationPhase
import com.ankiminer.android.data.resources.ResourceOperationProgress
import com.ankiminer.android.data.resources.ResourceProgressUnit
import com.ankiminer.android.data.resources.ResourceStartupReadiness
import com.ankiminer.android.engine.PythonRuntimeReadiness
import com.ankiminer.android.ui.theme.AdaptiveActionGroup
import com.ankiminer.android.ui.theme.AnkiMinerTokens
import com.ankiminer.android.ui.theme.ChevronGlyph
import com.ankiminer.android.ui.theme.CompactLayoutWidthDp
import com.ankiminer.android.ui.theme.CompactOutlinedTextField
import com.ankiminer.android.ui.theme.PrimaryActionButton
import com.ankiminer.android.ui.theme.SecondaryActionButton
import com.ankiminer.android.ui.theme.SupportingText
import com.ankiminer.android.ui.theme.accentTextButtonColors
import com.ankiminer.android.ui.theme.radioActionColors
import com.ankiminer.android.ui.theme.segmentedActionColors
import com.ankiminer.android.vm.PendingResourceDelete
import com.ankiminer.android.vm.PendingResourceReplace
import com.ankiminer.android.vm.ResourceReplaceKind
import com.ankiminer.android.vm.SettingsSaveState
import kotlinx.coroutines.launch

/**
 * A heading and its rows, with no border. Twelve of these wrapped an OutlinedCard inside an already
 * padded item, so every section — even a single status line — read as a boxed aside.
 */
@Composable
internal fun SettingsSection(title: String, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AnkiMinerTokens.Space.related),
    ) {
        Text(
            title,
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
        )
        content()
    }
}

/**
 * A sub-group of settings rows behind a disclosure, collapsed until asked.
 *
 * A user's deck list is as long as their collection, and every row of it composed inside one
 * settings card: the settings below it were a scroll away and a stray tap flipped a toggle
 * (issue #9). The header carries the selected/total counts so the group still says what it holds
 * while closed.
 *
 * The state lives here rather than in the caller unless [expanded] is passed: the resource panels
 * hoist it, because a failure deep link and a settings-search hit both have to open the card they
 * scroll to, and a group that owns its state cannot be told to open.
 * [forceOpen] is for the one case that must not hide — an empty or invalid list whose only
 * explanation is inside [content] — and it locks the header open, matching the field mapper.
 */
@Composable
internal fun CollapsibleSettingGroup(
    title: String,
    selectedCount: Int,
    totalCount: Int,
    forceOpen: Boolean = false,
    titleStyle: TextStyle = MaterialTheme.typography.titleSmall,
    expanded: Boolean? = null,
    onExpandedChange: (Boolean) -> Unit = {},
    content: @Composable () -> Unit,
) {
    SettingsDisclosure(
        title = stringResource(R.string.settings_disclosure_summary, title, selectedCount, totalCount),
        forceOpen = forceOpen,
        titleStyle = titleStyle,
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        content = content,
    )
}

/**
 * Rows behind a plain disclosure header, collapsed unless [initiallyExpanded]: desktop's
 * `make_disclosure`, which hides power-user options ("Edit the pattern (advanced)", "Customise
 * marker field names") until asked. [forceOpen] locks it open while what it hides is the only
 * account of a problem, such as a validation error in one of its fields.
 */
@Composable
internal fun SettingsDisclosure(
    title: String,
    modifier: Modifier = Modifier,
    forceOpen: Boolean = false,
    initiallyExpanded: Boolean = false,
    titleStyle: TextStyle = MaterialTheme.typography.titleSmall,
    expanded: Boolean? = null,
    onExpandedChange: (Boolean) -> Unit = {},
    content: @Composable () -> Unit,
) {
    val expandedLabel = stringResource(R.string.disclosure_expanded)
    val collapsedLabel = stringResource(R.string.disclosure_collapsed)
    var ownExpanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    val isExpanded = expanded ?: ownExpanded
    val showContent = isExpanded || forceOpen
    TextButton(
        onClick = {
            val next = !isExpanded
            if (expanded == null) ownExpanded = next else onExpandedChange(next)
        },
        enabled = !forceOpen,
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = AnkiMinerTokens.Layout.minTouchTarget)
                .semantics {
                    heading()
                    stateDescription = if (showContent) expandedLabel else collapsedLabel
                },
        // The title starts at the edge, in line with the rows around it, so the stock capsule's
        // rounded ends would clip it.
        shape = MaterialTheme.shapes.small,
        colors = accentTextButtonColors(),
        contentPadding = PaddingValues(vertical = AnkiMinerTokens.Space.related),
    ) {
        Text(
            title,
            style = titleStyle,
            textAlign = TextAlign.Start,
            modifier = Modifier.weight(1f),
        )
        ChevronGlyph(pointsUp = showContent)
    }
    if (showContent) {
        content()
    }
}

@Composable
internal fun SettingTextField(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    error: String? = null,
    singleLine: Boolean = true,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    placeholder: @Composable (() -> Unit)? = null,
) {
    // The floating label's upper half is drawn above the compact field's bounds; without this
    // height the label runs into the line above. Sized as text layout sizes the label's line, from
    // the scaled font size: above 1x font scale `lineHeight.toDp()` is shorter than the drawn line.
    val labelStyle = MaterialTheme.typography.bodySmall
    val labelOverhang =
        with(LocalDensity.current) {
            labelStyle.fontSize.toDp() * (labelStyle.lineHeight.value / labelStyle.fontSize.value) / 2
        }
    CompactOutlinedTextField(
        value = value,
        onValueChange = onChange,
        // One line: at 2x text a wrapped floating label was printed over the field above it. The
        // full text stays in semantics.
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        // Fields that inherit an engine default now arrive prefilled with it, so this line is the
        // fallback for the one case that still shows a blank: the user cleared the field. Material 3
        // draws the placeholder slot only while the field has focus, which is invisible on the
        // screen the user is actually reading, so draw it below the field instead — an emptied field
        // states what it will inherit without being tapped.
        // The value-based OutlinedTextField overload has no labelPosition to minimise the label
        // with; that parameter exists only on the TextFieldState overload.
        supportingText =
            when {
                // Only when the value is actually wrong. A permanent hint line under every field
                // cost a row each and said nothing the label did not.
                error != null -> { { Text(error) } }
                placeholder != null && value.isEmpty() -> placeholder
                else -> null
            },
        enabled = enabled,
        isError = error != null,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        singleLine = singleLine,
        maxLines = maxLines,
        modifier = modifier.fillMaxWidth().padding(top = labelOverhang),
    )
}

/**
 * The engine value an empty field inherits, drawn under the field by [SettingTextField].
 *
 * An unset field is not blank any more: `SettingsDraft.from` prefills the engine default as real
 * field text, and a value equal to that default normalizes back to null on save, so storage still
 * means inherit. This line is what remains for a field the user has cleared —
 * [com.ankiminer.android.data.settings.AppSettings] leaves unset processing fields null and the
 * snapshot mapper omits them, so the engine applies its own default, and an emptied box has to say
 * which value that is.
 *
 * Pass a [com.ankiminer.android.data.settings.EngineDefaults] constant, or for a language-scoped
 * setting the active language's [com.ankiminer.android.data.settings.LanguageDefaults] value, never a
 * re-typed literal — the mirror is the side CI checks against the engine.
 */
internal fun inheritedDefault(value: Any): @Composable () -> Unit = { Text(value.toString()) }

@Composable
internal fun NumericField(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    allowNegative: Boolean = false,
    integer: Boolean = false,
    enabled: Boolean = true,
    error: String? = null,
    imeAction: ImeAction = ImeAction.Done,
    modifier: Modifier = Modifier,
    placeholder: @Composable (() -> Unit)? = null,
) {
    val focusManager = LocalFocusManager.current
    val bringIntoViewRequester = remember { BringIntoViewRequester() }
    val coroutineScope = rememberCoroutineScope()
    SettingTextField(
        value = value,
        // The numeric keyboard is a hint, not validation. Paste and hardware keyboards can still
        // enter malformed text; keep it visible so field-keyed validation can explain the problem.
        onChange = onChange,
        label = label,
        enabled = enabled,
        error = error,
        placeholder = placeholder,
        keyboardOptions =
            KeyboardOptions(
                keyboardType = numericKeyboardType(integer, allowNegative),
                imeAction = imeAction,
            ),
        keyboardActions =
            KeyboardActions(
                onNext = { focusManager.moveFocus(FocusDirection.Next) },
                onDone = { focusManager.clearFocus() },
            ),
        modifier =
            modifier
                .bringIntoViewRequester(bringIntoViewRequester)
                .onFocusChanged { state ->
                    if (state.isFocused) {
                        coroutineScope.launch { bringIntoViewRequester.bringIntoView() }
                    }
                },
    )
}

/**
 * Compose has no signed numeric [KeyboardType]: `Number` maps to `TYPE_CLASS_NUMBER` and
 * `Decimal` adds only `TYPE_NUMBER_FLAG_DECIMAL`, so neither offers a minus key and a negative
 * value cannot be typed at all. `Phone` (`TYPE_CLASS_PHONE`) is the only built-in numeric layout
 * that carries `-`, so signed fields use it and rely on field validation to reject the other
 * symbols the phone pad exposes.
 */
internal fun numericKeyboardType(
    integer: Boolean,
    allowNegative: Boolean,
): KeyboardType =
    when {
        allowNegative -> KeyboardType.Phone
        integer -> KeyboardType.Number
        else -> KeyboardType.Decimal
    }

/**
 * One line. The checkbox already shows the resolved value, so the "Resolved value: On" caption is
 * gone; an override is marked on the label instead of costing a second row and a reset button.
 * Returning to the default is the category's Restore defaults action.
 */
@Composable
internal fun NullableToggle(
    label: String,
    value: Boolean?,
    desktopDefault: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean?) -> Unit,
) {
    val resolved = value ?: desktopDefault
    val overridden = value != null
    val overrideState = stringResource(R.string.b3_settings_android_override_state)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = AnkiMinerTokens.Layout.minTouchTarget)
            .toggleable(
                value = resolved,
                enabled = enabled,
                role = Role.Checkbox,
                onValueChange = { onChange(it) },
            ).padding(vertical = AnkiMinerTokens.Space.line)
            .semantics { if (overridden) stateDescription = overrideState },
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            fontWeight = if (overridden) FontWeight.Medium else null,
            // Same disabled treatment as BooleanSetting's label.
            color =
                if (enabled) {
                    Color.Unspecified
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
                },
        )
        Checkbox(checked = resolved, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
internal fun SettingsSaveStatus(
    state: SettingsSaveState,
    error: String?,
    onRetry: () -> Unit,
) {
    val label =
        when (state) {
            is SettingsSaveState.Pending -> stringResource(R.string.b3_settings_save_pending)
            is SettingsSaveState.Saving -> stringResource(R.string.b3_settings_save_saving)
            is SettingsSaveState.Saved -> stringResource(R.string.b3_settings_save_saved)
            is SettingsSaveState.Failed ->
                error ?: stringResource(R.string.b3_settings_save_failed)
        }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color =
            if (state is SettingsSaveState.Failed) {
                MaterialTheme.colorScheme.errorContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
        shape = MaterialTheme.shapes.small,
    ) {
        Row(
            Modifier.padding(horizontal = AnkiMinerTokens.Space.group, vertical = AnkiMinerTokens.Space.related),
            horizontalArrangement = Arrangement.spacedBy(AnkiMinerTokens.Space.related),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Weighted, so a wrapped validation message never takes Retry's width.
            Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            if (state is SettingsSaveState.Failed) {
                TextButton(
                    onClick = onRetry,
                    // On errorContainer, where the accent label measured 3.65:1.
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onErrorContainer),
                ) {
                    Text(stringResource(R.string.b3_retry))
                }
            }
        }
    }
}

@Composable
internal fun InlineFailureContainer(
    message: String,
    actionLabel: String,
    onAction: () -> Unit,
    onDismiss: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(
            Modifier.padding(AnkiMinerTokens.Space.group),
            verticalArrangement = Arrangement.spacedBy(AnkiMinerTokens.Space.line),
        ) {
            Text(message)
            AdaptiveActionGroup(
                primary = { actionModifier ->
                    // On errorContainer: the stock primary label was purple on red and unreadable.
                    TextButton(
                        onClick = onAction,
                        modifier = actionModifier,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onErrorContainer),
                    ) { Text(actionLabel) }
                },
                secondary = { actionModifier ->
                    TextButton(
                        onClick = onDismiss,
                        modifier = actionModifier,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onErrorContainer),
                    ) {
                        Text(stringResource(R.string.b3_dismiss))
                    }
                },
            )
        }
    }
}

/**
 * [detail] is for per-item facts the label cannot carry on its own — an entry count, a deck that is
 * no longer discoverable. It sits under the label, so it never takes the width of the name it
 * describes. It is not a slot for explanatory copy.
 */
@Composable
internal fun BooleanSetting(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    detail: String? = null,
    enabled: Boolean = true,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = AnkiMinerTokens.Layout.minTouchTarget)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Checkbox,
                onValueChange = onCheckedChange,
            ).padding(vertical = AnkiMinerTokens.Space.line),
        horizontalArrangement = Arrangement.spacedBy(AnkiMinerTokens.Space.related),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(AnkiMinerTokens.Space.micro),
        ) {
            Text(
                text = label,
                // Match the checkbox's own disabled treatment; a full-strength label beside a greyed
                // checkbox reads as an enabled row that simply refuses taps.
                color =
                    if (enabled) {
                        Color.Unspecified
                    } else {
                        MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
                    },
            )
            detail?.takeIf(String::isNotBlank)?.let { SupportingText(it) }
        }
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

/**
 * A three-state checkbox row: desktop's tristate boxes, whose partly checked state shows a stored
 * mix the box cannot make itself (a subset of the name lists, a user's own cleanup pattern). The
 * caller decides what a click writes; nothing here stores the third state.
 */
@Composable
internal fun TriStateSetting(
    label: String,
    state: ToggleableState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = AnkiMinerTokens.Layout.minTouchTarget)
            .triStateToggleable(
                state = state,
                enabled = enabled,
                role = Role.Checkbox,
                onClick = onClick,
            ).padding(vertical = AnkiMinerTokens.Space.line),
        horizontalArrangement = Arrangement.spacedBy(AnkiMinerTokens.Space.related),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            color =
                if (enabled) {
                    Color.Unspecified
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
                },
        )
        TriStateCheckbox(state = state, onClick = null, enabled = enabled)
    }
}

/** Material 3's disabled content opacity; `Checkbox` applies the same value internally. */
internal const val DISABLED_CONTENT_ALPHA = 0.38f

/** Segments when they fit; full-width radio rows at compact width or large text. */
@Composable
internal fun <T> AdaptiveChoiceSelector(
    values: List<T>,
    selected: T,
    label: @Composable (T) -> String,
    onSelect: (T) -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    optionEnabled: (T) -> Boolean = { true },
) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val useSegments =
            maxWidth >= CompactLayoutWidthDp.dp && LocalDensity.current.fontScale < 1.3f
        if (useSegments) {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                values.forEachIndexed { index, value ->
                    SegmentedButton(
                        selected = value == selected,
                        onClick = { onSelect(value) },
                        shape =
                            SegmentedButtonDefaults.itemShape(
                                index = index,
                                count = values.size,
                            ),
                        modifier = Modifier.heightIn(min = 48.dp),
                        enabled = enabled && optionEnabled(value),
                        colors = segmentedActionColors(),
                    ) { Text(label(value), maxLines = 2) }
                }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth().selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(AnkiMinerTokens.Space.line),
            ) {
                values.forEach { value ->
                    val isSelected = value == selected
                    val valueEnabled = enabled && optionEnabled(value)
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .selectable(
                                    selected = isSelected,
                                    enabled = valueEnabled,
                                    role = Role.RadioButton,
                                    onClick = { onSelect(value) },
                                ).padding(horizontal = AnkiMinerTokens.Space.group, vertical = AnkiMinerTokens.Space.line),
                        horizontalArrangement = Arrangement.spacedBy(AnkiMinerTokens.Space.related),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = isSelected,
                            onClick = null,
                            enabled = valueEnabled,
                            colors = radioActionColors(),
                        )
                        Text(label(value), modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

/**
 * Choice peer of [NullableToggle] for a setting whose null means "use the engine default".
 *
 * Renders the resolved value as the selection instead of offering a separate "use recommended
 * default" segment, which named an implementation detail and cost a third of the control's width.
 * As with [NullableToggle], an override is marked on the label and the way back is the category's
 * Restore defaults action.
 */
@Composable
internal fun <T> NullableChoice(
    label: String,
    value: T?,
    engineDefault: T,
    values: List<T>,
    optionLabel: @Composable (T) -> String,
    onChange: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    optionEnabled: (T) -> Boolean = { true },
) {
    val overridden = value != null
    val overrideState = stringResource(R.string.b3_settings_android_override_state)
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .semantics { if (overridden) stateDescription = overrideState },
        verticalArrangement = Arrangement.spacedBy(AnkiMinerTokens.Space.line),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = if (overridden) FontWeight.Medium else null,
            // Same disabled treatment as BooleanSetting's label.
            color =
                if (enabled) {
                    Color.Unspecified
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
                },
        )
        AdaptiveChoiceSelector(
            values = values,
            selected = value ?: engineDefault,
            label = optionLabel,
            onSelect = onChange,
            enabled = enabled,
            optionEnabled = optionEnabled,
        )
    }
}

@Composable
internal fun ResourceCard(
    title: String,
    description: String,
    installed: Boolean,
    busy: Boolean,
    action: () -> Unit,
    actionLabel: String,
    inlineFailure: (@Composable () -> Unit)? = null,
    actionEnabled: Boolean = true,
    statusOnly: Boolean = false,
    emphasized: Boolean = false,
) {
    // Install/Repair on the button already says which state the resource is in, so the state line
    // is announced rather than drawn. The description is what the download actually is.
    val state =
        stringResource(
            if (installed) R.string.resource_installed else R.string.resource_not_installed,
        )
    OutlinedCard(
        Modifier
            .fillMaxWidth()
            .semantics { stateDescription = state },
    ) {
        Column(Modifier.padding(AnkiMinerTokens.Space.content), verticalArrangement = Arrangement.spacedBy(AnkiMinerTokens.Space.related)) {
            Text(
                text = title,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleMedium,
            )
            if (!installed && description.isNotEmpty()) {
                Text(description)
            }
            inlineFailure?.invoke()
            // In the wizard an installed resource just says so: a Repair button read as broken.
            if (installed && statusOnly) {
                SupportingText(stringResource(R.string.resource_installed))
            } else if (emphasized) {
                PrimaryActionButton(
                    onClick = action,
                    enabled = !busy && actionEnabled,
                ) { Text(actionLabel) }
            } else {
                SecondaryActionButton(
                    onClick = action,
                    enabled = !busy && actionEnabled,
                ) { Text(actionLabel) }
            }
        }
    }
}

/**
 * Confirms removing an installed resource.
 *
 * Deliberately not [ResourceReplaceDialog] with a flag: that dialog's body promises the previous
 * install is restored if verification fails, which is the opposite of what a delete does. A delete
 * keeps no backup at all, so the wording and the destructive button colour have to differ.
 */
@Composable
internal fun ResourceDeleteDialog(
    pending: PendingResourceDelete?,
    busy: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (pending == null) return
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = {
            Text(
                stringResource(
                    R.string.resource_delete_confirm_title,
                    pending.installedLabel,
                ),
            )
        },
        text = {
            Text(
                stringResource(
                    R.string.resource_delete_confirm_message,
                    pending.installedLabel,
                ),
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = !busy,
                shape = MaterialTheme.shapes.small,
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
            ) { Text(stringResource(R.string.resource_remove)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy, colors = accentTextButtonColors()) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

/**
 * Confirms an import that would overwrite something already installed.
 *
 * Replaces the "Replace an existing resource with this ID" checkbox, which asked about a collision
 * the user could not see, described an ID the pitch card never had, and - left unticked - failed
 * only after the file had been staged, copied, validated and indexed, with no retry.
 */
@Composable
internal fun ResourceReplaceDialog(
    pending: PendingResourceReplace?,
    busy: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (pending == null) return
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = {
            Text(
                stringResource(
                    if (pending.repair) {
                        R.string.dictionary_repair_confirm_title
                    } else {
                        R.string.resource_replace_confirm_title
                    },
                    pending.installedLabel,
                ),
            )
        },
        text = {
            Text(
                stringResource(
                    // Pitch is promoted with a bare file replace and keeps no backup, unlike every
                    // other kind, so it must not promise a restore.
                    if (pending.kind == ResourceReplaceKind.PITCH) {
                        R.string.pitch_replace_confirm_message
                    } else {
                        R.string.resource_replace_confirm_message
                    },
                    pending.installedLabel,
                ),
            )
        },
        confirmButton = {
            PrimaryActionButton(onClick = onConfirm, enabled = !busy) {
                Text(
                    stringResource(
                        if (pending.repair) {
                            R.string.dictionary_repair_confirm
                        } else {
                            R.string.dictionary_replace_confirm
                        },
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy, colors = accentTextButtonColors()) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

/**
 * Names which pack to import when the picked archive holds several.
 *
 * The upstream local-audio collection is one download carrying jpod, nhk16,
 * shinmeikai8 and forvo. Importing all four would be tens of gigabytes and the
 * better part of an hour, and the old code simply refused the file, so the pack
 * is chosen here and only that subtree is extracted.
 */
@Composable
internal fun AudioPackChoiceDialog(
    choices: List<AudioPackCandidate>,
    busy: Boolean,
    onChoose: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    if (choices.isEmpty()) return
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.audio_pack_choice_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(AnkiMinerTokens.Space.related)) {
                Text(stringResource(R.string.audio_pack_choice_message, choices.size))
                choices.forEach { candidate ->
                    SecondaryActionButton(
                        onClick = { onChoose(candidate.packId) },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            stringResource(
                                R.string.audio_pack_choice_item,
                                candidate.packId,
                                candidate.format,
                            ),
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy, colors = accentTextButtonColors()) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
internal fun ResourceOperationCard(
    operation: ResourceOperationProgress,
    onCancel: () -> Unit,
) {
    OutlinedCard(
        Modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Column(Modifier.padding(AnkiMinerTokens.Space.content), verticalArrangement = Arrangement.spacedBy(AnkiMinerTokens.Space.related)) {
            Text(operation.label, style = MaterialTheme.typography.titleMedium)
            Text(stringResource(resourcePhaseLabel(operation.phase)))
            val animatedFraction by
                animateFloatAsState(
                    targetValue = operation.fraction ?: 0f,
                    animationSpec = ProgressIndicatorDefaults.ProgressAnimationSpec,
                    label = "resource progress",
                )
            operation.fraction?.let {
                LinearProgressIndicator(
                    progress = { animatedFraction },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    when (operation.unit) {
                        // Whole MiB floors to "14 of 14" well before the transfer ends, so the
                        // count has to keep a decimal.
                        ResourceProgressUnit.BYTES ->
                            stringResource(
                                R.string.progress_mebibytes,
                                operation.completed / MEBIBYTE_F,
                                operation.total / MEBIBYTE_F,
                            )
                        ResourceProgressUnit.ITEMS ->
                            stringResource(
                                R.string.progress_count,
                                operation.completed,
                                operation.total,
                            )
                    },
                )
            } ?: LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            SecondaryActionButton(
                onClick = onCancel,
            ) { Text(stringResource(R.string.cancel)) }
        }
    }
}

/**
 * Shows an optional linked summary without owning the persistent source failure. Callers decide
 * whether timeout/dismiss clears anything; origin-card failures pass the default no-op.
 */
@Composable
internal fun MessageSnackbarEffect(
    message: String?,
    hostState: SnackbarHostState,
    actionLabel: String? = null,
    onAction: () -> Unit = {},
    onDismiss: () -> Unit = {},
    /** The screen in front already shows [message]; it counts as seen and is not raised. */
    suppressed: Boolean = false,
) {
    val currentOnAction by rememberUpdatedState(onAction)
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    // Saved, so a recreation does not show the same summary twice: MainActivity handles no
    // configChanges, and the effect restarts with every recreation.
    var shownMessage by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(message, suppressed) {
        if (message == null) {
            shownMessage = null
            return@LaunchedEffect
        }
        if (message == shownMessage) return@LaunchedEffect
        // Seen in place counts as seen: leaving the failure's own tab must not raise it on the next.
        shownMessage = message
        if (suppressed) return@LaunchedEffect
        val result =
            hostState.showSnackbar(
                message = message,
                actionLabel = actionLabel,
                withDismissAction = true,
                duration = SnackbarDuration.Long,
            )
        if (result == SnackbarResult.ActionPerformed) {
            currentOnAction()
        } else {
            currentOnDismiss()
        }
    }
}

@Composable
internal fun pythonStatus(value: PythonRuntimeReadiness): String =
    when (value) {
        PythonRuntimeReadiness.Pending -> stringResource(R.string.status_queued)
        PythonRuntimeReadiness.Starting -> stringResource(R.string.status_starting)
        is PythonRuntimeReadiness.Ready -> stringResource(R.string.status_ready)
        is PythonRuntimeReadiness.Failed -> stringResource(R.string.status_failed_restart)
    }

@Composable
internal fun ankiStatus(value: AnkiProviderReadiness): String =
    when (value) {
        AnkiProviderReadiness.NotChecked -> stringResource(R.string.status_not_checked)
        AnkiProviderReadiness.NotInstalled -> stringResource(R.string.status_install_ankidroid)
        AnkiProviderReadiness.Uninitialized -> stringResource(R.string.status_initialize_ankidroid)
        is AnkiProviderReadiness.Incompatible -> stringResource(R.string.status_incompatible_api)
        AnkiProviderReadiness.PermissionDenied -> stringResource(R.string.status_database_permission)
        is AnkiProviderReadiness.Ready -> stringResource(R.string.status_ready_api, value.apiSpecVersion)
    }

@Composable
internal fun resourceStartupStatus(value: ResourceStartupReadiness): String =
    stringResource(
        when (value) {
            ResourceStartupReadiness.PENDING -> R.string.status_pending
            ResourceStartupReadiness.RECOVERING -> R.string.status_recovering
            ResourceStartupReadiness.READY -> R.string.status_ready
            ResourceStartupReadiness.FAILED -> R.string.status_failed
        },
    )

@StringRes
private fun resourcePhaseLabel(value: ResourceOperationPhase): Int =
    when (value) {
        ResourceOperationPhase.PREPARING -> R.string.resource_phase_preparing
        ResourceOperationPhase.DOWNLOADING -> R.string.resource_phase_downloading
        ResourceOperationPhase.VERIFYING -> R.string.resource_phase_verifying
        ResourceOperationPhase.INSTALLING -> R.string.resource_phase_installing
        ResourceOperationPhase.IMPORTING -> R.string.resource_phase_importing
        ResourceOperationPhase.FINALIZING -> R.string.resource_phase_finalizing
        ResourceOperationPhase.REFRESHING -> R.string.resource_phase_refreshing
        ResourceOperationPhase.CANCELLING -> R.string.resource_phase_cancelling
    }

private const val MEBIBYTE_F = 1024f * 1024f
