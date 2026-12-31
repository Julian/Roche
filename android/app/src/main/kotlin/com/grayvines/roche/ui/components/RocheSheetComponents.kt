package com.grayvines.roche.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetDefaults
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.normalizeTagName
import com.grayvines.roche.data.settings.PLAYBACK_SPEED_PRESETS
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.playback.formatPlaybackSpeedLabel
import com.grayvines.roche.ui.shell.FeedSheetFeedback
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import kotlin.math.abs

private const val SPEED_MATCH_EPSILON = 0.02f
private const val INLINE_FEEDBACK_MAX_LINES = 4
private const val INLINE_FEEDBACK_BORDER_ALPHA = 0.5f

@OptIn(ExperimentalMaterial3Api::class)
private val EXPANDED_ONLY_SHEET_VALUES = setOf(SheetValue.Hidden, SheetValue.Expanded)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RocheModalBottomSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    sheetState: SheetState =
        rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = EXPANDED_ONLY_SHEET_VALUES,
        ),
    sheetGesturesEnabled: Boolean = true,
    dragHandle: (@Composable () -> Unit)? = { BottomSheetDefaults.DragHandle() },
    properties: ModalBottomSheetProperties = ModalBottomSheetDefaults.properties,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = LocalRocheColors.current
    val sheetContainerColor =
        if (colors.isDark) MaterialTheme.colorScheme.surfaceContainerLow else colors.background
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        modifier = modifier.statusBarsPadding().padding(top = 24.dp),
        sheetState = sheetState,
        sheetGesturesEnabled = sheetGesturesEnabled,
        shape = RocheShapes.SheetTop,
        dragHandle = dragHandle,
        containerColor = sheetContainerColor,
        contentColor = colors.textPrimary,
        properties = properties,
        content = content,
    )
}

@Composable
internal fun RocheSheetActionRow(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    textColor: Color = LocalRocheColors.current.textPrimary,
    isLoading: Boolean = false,
    allowClickWhenLoading: Boolean = false,
    enabled: Boolean = true,
    content: (@Composable () -> Unit)? = null,
) {
    val isClickable = enabled && (!isLoading || allowClickWhenLoading)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(enabled = isClickable, onClick = onClick)
                .semantics {
                    role = Role.Button
                    if (!isClickable) {
                        disabled()
                    }
                }
                .padding(horizontal = 16.dp, vertical = 13.dp),
    ) {
        if (content != null) {
            content()
        } else if (isLoading) {
            CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                strokeWidth = 2.dp,
                color = textColor,
            )
        }
        Text(text = label, color = textColor, fontSize = 14.sp)
    }
}

internal data class RocheSheetActionSpec(
    val label: String,
    val onClick: () -> Unit,
    val textColor: Color? = null,
    val isLoading: Boolean = false,
    val allowClickWhenLoading: Boolean = false,
    val enabled: Boolean = true,
    val leadingContent: (@Composable () -> Unit)? = null,
    val modifier: Modifier = Modifier,
)

@Composable
internal fun RocheSheetActionCardGroup(actions: List<RocheSheetActionSpec>) {
    if (actions.isEmpty()) return
    val colors = LocalRocheColors.current
    RocheSurfaceCard {
        actions.forEachIndexed { idx, spec ->
            if (idx > 0) {
                RocheHairlineDivider()
            }
            RocheSheetActionRow(
                label = spec.label,
                textColor = spec.textColor ?: colors.textPrimary,
                isLoading = spec.isLoading,
                allowClickWhenLoading = spec.allowClickWhenLoading,
                enabled = spec.enabled,
                content = spec.leadingContent,
                onClick = spec.onClick,
                modifier = spec.modifier,
            )
        }
    }
}

@Composable
internal fun TagChipsEditor(
    headerLabel: String,
    availableTags: List<String>,
    inputPlaceholder: String,
    submitButtonLabel: String,
    onChipClick: (String) -> Unit,
    onSubmitCustomTag: (String) -> Unit,
    modifier: Modifier = Modifier,
    draftKey: Any = Unit,
    chipLabel: (String) -> String = { "#$it" },
    isChipSelected: (String) -> Boolean = { false },
    inputTestTag: String? = null,
    submitTestTag: String? = null,
) {
    val colors = LocalRocheColors.current
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = headerLabel,
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
        )
        if (availableTags.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                availableTags.forEach { tag ->
                    FilterChipPill(
                        label = chipLabel(tag),
                        selected = isChipSelected(tag),
                        onClick = { onChipClick(tag) },
                        role = Role.Checkbox,
                    )
                }
            }
        }
        CustomTagInputRow(
            draftKey = draftKey,
            inputPlaceholder = inputPlaceholder,
            submitButtonLabel = submitButtonLabel,
            inputTestTag = inputTestTag,
            submitTestTag = submitTestTag,
            onSubmitCustomTag = onSubmitCustomTag,
        )
    }
}

@Composable
private fun CustomTagInputRow(
    draftKey: Any,
    inputPlaceholder: String,
    submitButtonLabel: String,
    inputTestTag: String?,
    submitTestTag: String?,
    onSubmitCustomTag: (String) -> Unit,
) {
    var customTag by rememberSaveable(draftKey) { mutableStateOf("") }
    val normalizedCustomTag = normalizeTagName(customTag)
    TrackUnsavedChanges(key = "tag_draft_$draftKey", isDirty = normalizedCustomTag.isNotBlank())
    val submitTag: () -> Unit = {
        if (normalizedCustomTag.isNotBlank()) {
            onSubmitCustomTag(normalizedCustomTag)
            customTag = ""
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val fieldMod =
            Modifier.weight(1f).let { base ->
                if (inputTestTag != null) base.testTag(inputTestTag) else base
            }
        val buttonMod = if (submitTestTag != null) Modifier.testTag(submitTestTag) else Modifier
        RocheOutlinedTextField(
            value = customTag,
            onValueChange = { customTag = it },
            placeholder = { Text(inputPlaceholder, fontSize = 12.sp) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            onKeyboardAction = submitTag,
            modifier = fieldMod,
        )
        HeaderActionButton(
            label = submitButtonLabel,
            enabled = normalizedCustomTag.isNotBlank(),
            onClick = submitTag,
            modifier = buttonMod,
        )
    }
}

@Composable
internal fun PodcastSpeedStrip(
    selectedSpeed: Float?,
    onSelectSpeed: (Float) -> Unit,
    modifier: Modifier = Modifier,
    includeDefaultChip: Boolean = false,
    onSelectDefault: (() -> Unit)? = null,
    chipTestTagPrefix: String? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (includeDefaultChip && onSelectDefault != null) {
            FilterChipPill(
                label = "Default",
                selected = selectedSpeed == null,
                onClick = onSelectDefault,
                role = Role.RadioButton,
            )
        }
        PLAYBACK_SPEED_PRESETS.forEach { preset ->
            val label = formatPlaybackSpeedLabel(preset)
            val isSelected =
                selectedSpeed != null && abs(selectedSpeed - preset) < SPEED_MATCH_EPSILON
            val chipMod =
                if (chipTestTagPrefix != null) {
                    Modifier.testTag("$chipTestTagPrefix$label")
                } else {
                    Modifier
                }
            FilterChipPill(
                label = label,
                selected = isSelected,
                onClick = { onSelectSpeed(preset) },
                modifier = chipMod,
                role = Role.RadioButton,
            )
        }
    }
}

@Composable
internal fun VolumeBoostStrip(
    selectedBoost: VolumeBoost?,
    onSelectBoost: (VolumeBoost) -> Unit,
    modifier: Modifier = Modifier,
    defaultChipLabel: String? = null,
    onSelectDefault: (() -> Unit)? = null,
    chipTestTagPrefix: String? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (defaultChipLabel != null && onSelectDefault != null) {
            val defaultMod =
                if (chipTestTagPrefix != null) {
                    Modifier.testTag("${chipTestTagPrefix}default")
                } else {
                    Modifier
                }
            FilterChipPill(
                label = defaultChipLabel,
                selected = selectedBoost == null,
                onClick = onSelectDefault,
                modifier = defaultMod,
                role = Role.RadioButton,
            )
        }
        VolumeBoost.entries.forEach { preset ->
            val chipMod =
                if (chipTestTagPrefix != null) {
                    Modifier.testTag("$chipTestTagPrefix${preset.wireValue}")
                } else {
                    Modifier
                }
            FilterChipPill(
                label = preset.label,
                selected = selectedBoost == preset,
                onClick = { onSelectBoost(preset) },
                modifier = chipMod,
                role = Role.RadioButton,
            )
        }
    }
}

@Composable
internal fun SheetActionFooter(
    confirmLabel: String,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
    modifier: Modifier = Modifier,
    cancelLabel: String = "Cancel",
    cancelEnabled: Boolean = true,
    cancelTestTag: String? = null,
    confirmEnabled: Boolean = true,
    confirmTestTag: String? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val cancelMod = if (cancelTestTag != null) Modifier.testTag(cancelTestTag) else Modifier
        HeaderActionButton(
            label = cancelLabel,
            enabled = cancelEnabled,
            onClick = {
                if (cancelEnabled) {
                    onCancel()
                }
            },
            modifier = cancelMod,
        )
        Spacer(modifier = Modifier.size(8.dp))
        val confirmMod = if (confirmTestTag != null) Modifier.testTag(confirmTestTag) else Modifier
        HeaderActionButton(
            label = confirmLabel,
            style = RocheButtonStyle.PRIMARY,
            enabled = confirmEnabled,
            onClick = {
                if (confirmEnabled) {
                    onConfirm()
                }
            },
            modifier = confirmMod,
        )
    }
}

@Composable
internal fun SheetInlineFeedbackBanner(
    feedback: FeedSheetFeedback,
    onDismiss: () -> Unit,
    bannerTestTag: String,
    textTestTag: String,
    dismissTestTag: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val accent = if (feedback.isError) colors.accentIndianRed else colors.accentVerdigris
    val textColor = if (feedback.isError) colors.accentIndianRed else colors.textPrimary
    val shape = RocheShapes.Control
    key(feedback.sequence) {
        Row(
            modifier =
                modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(colors.surfaceElevated)
                    .border(1.dp, accent.copy(alpha = INLINE_FEEDBACK_BORDER_ALPHA), shape)
                    .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
                    .testTag(bannerTestTag),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = feedback.message,
                color = textColor,
                fontSize = 12.5.sp,
                lineHeight = 17.sp,
                maxLines = INLINE_FEEDBACK_MAX_LINES,
                overflow = TextOverflow.Ellipsis,
                modifier =
                    Modifier.weight(1f)
                        .padding(vertical = 4.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite }
                        .testTag(textTestTag),
            )
            RocheIconActionButton(
                contentDescription = "Dismiss message",
                outlined = false,
                onClick = onDismiss,
                modifier = Modifier.testTag(dismissTestTag),
            ) {
                DismissIcon(tint = accent, size = 16.dp)
            }
        }
    }
}
