package com.grayvines.roche.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.model.CoverAspectBucket
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.MAX_GRID_COLUMNS
import com.grayvines.roche.model.MIN_GRID_COLUMNS
import com.grayvines.roche.model.ViewModeChange
import com.grayvines.roche.model.ViewModeConfig
import com.grayvines.roche.model.resolveDefaultGridColumns
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheCornerRadius
import com.grayvines.roche.ui.theme.RocheShapes

@Composable
internal fun ViewModeIcon(
    config: ViewModeConfig,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 16.dp,
) {
    when {
        config.mode == DisplayViewMode.LIST ->
            ListViewIcon(tint = tint, modifier = modifier, size = size)
        config.showLabels -> GridViewIcon(tint = tint, modifier = modifier, size = size)
        else -> GalleryViewIcon(tint = tint, modifier = modifier, size = size)
    }
}

@Composable
private fun ViewModeOptionIcon(
    mode: DisplayViewMode,
    tint: Color,
    size: Dp = 16.dp,
) {
    when (mode) {
        DisplayViewMode.LIST -> ListViewIcon(tint = tint, size = size)
        DisplayViewMode.GRID -> GridViewIcon(tint = tint, size = size)
    }
}

/**
 * Compact filter-strip row pinning an optional trailing action (e.g., [ViewModeMenuButton]) at the
 * right edge while horizontally scrolling tabs in `weight(1f)` on the left.
 */
@Composable
internal fun RocheFilterStripRow(
    modifier: Modifier = Modifier,
    topPadding: Dp = 0.dp,
    bottomPadding: Dp = 0.dp,
    startPadding: Dp = 10.dp,
    endPadding: Dp? = null,
    scrollState: ScrollState = rememberScrollState(),
    trailingAction: (@Composable () -> Unit)? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val resolvedEndPadding = endPadding ?: if (trailingAction != null) 4.dp else 10.dp
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(
                    start = startPadding,
                    end = resolvedEndPadding,
                    top = topPadding,
                    bottom = bottomPadding,
                ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f).horizontalScroll(scrollState),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
        trailingAction?.invoke()
    }
}

private const val DROPDOWN_ACTIVE_BG_ALPHA = 0.14f
private const val DROPDOWN_ACTIVE_BORDER_ALPHA = 0.45f

private data class FilterDropdownChipPalette(
    val background: State<Color>,
    val border: State<Color>,
    val foreground: Color,
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun rememberFilterDropdownChipPalette(active: Boolean): FilterDropdownChipPalette {
    val colors = LocalRocheColors.current
    val motion = MaterialTheme.motionScheme
    val bgState =
        animateColorAsState(
            targetValue =
                if (active) {
                    colors.accentBlue.copy(alpha = DROPDOWN_ACTIVE_BG_ALPHA)
                } else {
                    colors.surfaceElevated
                },
            animationSpec = motion.fastEffectsSpec(),
            label = "filter_dropdown_bg",
        )
    val borderState =
        animateColorAsState(
            targetValue =
                if (active) {
                    colors.accentBlue.copy(alpha = DROPDOWN_ACTIVE_BORDER_ALPHA)
                } else {
                    colors.border
                },
            animationSpec = motion.fastEffectsSpec(),
            label = "filter_dropdown_border",
        )
    return FilterDropdownChipPalette(
        background = bgState,
        border = borderState,
        foreground = if (active) colors.accentBlue else colors.textSecondary,
    )
}

private fun Modifier.drawDropdownChipSurface(
    bgProvider: () -> Color,
    borderProvider: () -> Color,
): Modifier = drawBehind {
    val stroke = 0.75.dp.toPx()
    val half = stroke * 0.5f
    val radius = RocheCornerRadius.Small.toPx()
    drawRoundRect(color = bgProvider(), cornerRadius = CornerRadius(radius, radius))
    drawRoundRect(
        color = borderProvider(),
        topLeft = Offset(half, half),
        size = Size(size.width - stroke, size.height - stroke),
        cornerRadius = CornerRadius(radius, radius),
        style = Stroke(width = stroke),
    )
}

/**
 * Compact single-line dropdown trigger (`10.dp` corners, `48.dp` minimum touch target) used inside
 * forms and toolbars.
 */
@Composable
internal fun RocheFilterDropdownChip(
    label: String,
    active: Boolean,
    contentDescription: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val palette = rememberFilterDropdownChipPalette(active)
    val shape = RocheShapes.Small
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .minimumInteractiveComponentSize()
                .clip(shape)
                .clickable {
                    haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                    onExpandedChange(!expanded)
                }
                .semantics {
                    role = Role.DropdownList
                    this.contentDescription = contentDescription
                    stateDescription = if (expanded) "Expanded" else "Collapsed"
                },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier =
                Modifier.heightIn(min = 32.dp)
                    .clip(shape)
                    .drawDropdownChipSurface(
                        bgProvider = { palette.background.value },
                        borderProvider = { palette.border.value },
                    )
                    .padding(horizontal = 10.dp, vertical = 5.dp)
                    .clearAndSetSemantics {},
        ) {
            Text(
                text = label,
                color = palette.foreground,
                fontSize = 12.sp,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Text(
                text = "▾",
                color = palette.foreground,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
        RocheDropdownMenu(
            expanded = expanded,
            onDismissRequest = { onExpandedChange(false) },
            content = content,
        )
    }
}

@Composable
private fun ViewModeTriggerButton(
    config: ViewModeConfig,
    expanded: Boolean,
    buttonDescription: String,
    testTagPrefix: String,
    onToggle: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val haptic = LocalHapticFeedback.current
    val shape = RocheShapes.Small
    val bg = if (expanded) colors.accentBlue.copy(alpha = 0.16f) else Color.Transparent
    val iconTint = if (expanded) colors.accentBlue else colors.textSecondary
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .clip(shape)
                .clickable {
                    haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                    onToggle()
                }
                .semantics {
                    role = Role.Button
                    contentDescription = buttonDescription
                    stateDescription = if (expanded) "Expanded" else "Collapsed"
                }
                .testTag("${testTagPrefix}_btn"),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(36.dp).clip(shape).background(bg).clearAndSetSemantics {},
        ) {
            ViewModeIcon(config = config, tint = iconTint, size = 16.dp)
        }
    }
}

/**
 * Compact icon button (`48.dp` touch target) displaying the active view mode icon and opening a
 * crisp [RocheDropdownMenu] with `List` / `Grid` choices plus live per-view `Columns` stepper (`−`
 * / `+`) and `Show labels` toggle when `Grid` is active.
 */
@Composable
internal fun ViewModeMenuButton(
    config: ViewModeConfig,
    defaultConfig: ViewModeConfig,
    aspectBucket: CoverAspectBucket,
    onViewModeChange: (ViewModeChange) -> Unit,
    modifier: Modifier = Modifier,
    testTagPrefix: String = "view_mode",
    expandedOverride: Boolean? = null,
    onExpandedOverrideChange: ((Boolean) -> Unit)? = null,
) {
    val density = LocalDensity.current
    val paneWidthDp =
        LocalContentPaneWidthDp.current
            ?: with(density) { LocalWindowInfo.current.containerSize.width.toDp().value.toInt() }
    val defaultColumns =
        resolveDefaultGridColumns(
            availableWidthDp = paneWidthDp,
            aspectBucket = aspectBucket,
            showLabels = config.showLabels,
        )
    val effectiveColumns = config.columns ?: defaultColumns
    var localExpanded by rememberSaveable(testTagPrefix) { mutableStateOf(false) }
    val expanded = expandedOverride ?: localExpanded
    val setExpanded: (Boolean) -> Unit = onExpandedOverrideChange ?: { localExpanded = it }
    val buttonDescription =
        buildViewModeButtonDescription(config = config, effectiveColumns = effectiveColumns)

    Box(modifier = modifier) {
        ViewModeTriggerButton(
            config = config,
            expanded = expanded,
            buttonDescription = buttonDescription,
            testTagPrefix = testTagPrefix,
            onToggle = { setExpanded(!expanded) },
        )
        RocheDropdownMenu(
            expanded = expanded,
            onDismissRequest = { setExpanded(false) },
        ) {
            ViewModeDropdownContent(
                config = config,
                defaultConfig = defaultConfig,
                defaultColumns = defaultColumns,
                effectiveColumns = effectiveColumns,
                testTagPrefix = testTagPrefix,
                onDismiss = { setExpanded(false) },
                onViewModeChange = onViewModeChange,
            )
        }
    }
}

@Composable
private fun ViewModeDropdownContent(
    config: ViewModeConfig,
    defaultConfig: ViewModeConfig,
    defaultColumns: Int,
    effectiveColumns: Int,
    testTagPrefix: String,
    onDismiss: () -> Unit,
    onViewModeChange: (ViewModeChange) -> Unit,
) {
    val colors = LocalRocheColors.current
    DisplayViewMode.entries.forEach { option ->
        ViewModeDropdownOption(
            option = option,
            isSelected = option == config.mode,
            onClick = {
                val switchingListToGrid =
                    config.mode == DisplayViewMode.LIST && option == DisplayViewMode.GRID
                if (!switchingListToGrid) {
                    onDismiss()
                }
                if (option != config.mode) {
                    onViewModeChange(
                        ViewModeChange.SetMode(mode = option, defaultConfig = defaultConfig)
                    )
                }
            },
            modifier = Modifier.testTag("${testTagPrefix}_option_${option.wireValue}"),
        )
    }
    if (config.mode == DisplayViewMode.GRID) {
        RocheHairlineDivider(modifier = Modifier.padding(vertical = 4.dp))
        GridColumnsStepperRow(
            effectiveColumns = effectiveColumns,
            testTagPrefix = testTagPrefix,
            onStep = { delta ->
                onViewModeChange(
                    ViewModeChange.StepColumns(
                        delta = delta,
                        defaultConfig = defaultConfig,
                        defaultColumns = defaultColumns,
                    )
                )
            },
        )
        GridShowLabelsToggleRow(
            showLabels = config.showLabels,
            testTagPrefix = testTagPrefix,
            onToggle = { nextShowLabels ->
                onViewModeChange(
                    ViewModeChange.SetShowLabels(
                        showLabels = nextShowLabels,
                        defaultConfig = defaultConfig,
                    )
                )
            },
        )
    }
}

private fun buildViewModeButtonDescription(
    config: ViewModeConfig,
    effectiveColumns: Int,
): String =
    when (config.mode) {
        DisplayViewMode.LIST -> "View mode (List)"
        DisplayViewMode.GRID -> formatGridModeButtonDescription(effectiveColumns, config.showLabels)
    }

private fun formatGridModeButtonDescription(
    effectiveColumns: Int,
    showLabels: Boolean,
): String {
    val colWord = if (effectiveColumns == 1) "column" else "columns"
    return if (showLabels) {
        "View mode (Grid, $effectiveColumns $colWord)"
    } else {
        "View mode (Grid, $effectiveColumns $colWord, no labels)"
    }
}

private fun formatColumnsPerRowDescription(columns: Int): String =
    if (columns == 1) "1 column per row" else "$columns columns per row"

@Composable
private fun GridColumnsStepperRow(
    effectiveColumns: Int,
    testTagPrefix: String,
    onStep: (Int) -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(horizontal = 12.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Columns",
            color = colors.textPrimary,
            fontSize = 13.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        GridColumnsStepperControl(
            effectiveColumns = effectiveColumns,
            testTagPrefix = testTagPrefix,
            onStep = onStep,
        )
    }
}

@Composable
private fun GridColumnsStepperControl(
    effectiveColumns: Int,
    testTagPrefix: String,
    onStep: (Int) -> Unit,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Control
    val readoutDescription = formatColumnsPerRowDescription(effectiveColumns)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        modifier =
            Modifier.clip(shape)
                .background(colors.background)
                .border(1.dp, colors.border, shape)
                .padding(horizontal = 2.dp),
    ) {
        GridColumnStepperButton(
            symbol = "−",
            contentDescription = "Fewer columns",
            testTag = "${testTagPrefix}_cols_dec",
            enabled = effectiveColumns > MIN_GRID_COLUMNS,
            onClick = { onStep(-1) },
        )
        Text(
            text = effectiveColumns.toString(),
            color = colors.textPrimary,
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            modifier =
                Modifier.widthIn(min = 24.dp)
                    .semantics {
                        contentDescription = readoutDescription
                        liveRegion = LiveRegionMode.Polite
                    }
                    .testTag("${testTagPrefix}_cols_value"),
        )
        GridColumnStepperButton(
            symbol = "+",
            contentDescription = "More columns",
            testTag = "${testTagPrefix}_cols_inc",
            enabled = effectiveColumns < MAX_GRID_COLUMNS,
            onClick = { onStep(1) },
        )
    }
}

@Composable
private fun GridColumnStepperButton(
    symbol: String,
    contentDescription: String,
    testTag: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val labelColor = if (enabled) colors.textPrimary else colors.textMuted.copy(alpha = 0.45f)
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .clip(RocheShapes.Small)
                .clickable(enabled = enabled, onClick = onClick)
                .semantics {
                    role = Role.Button
                    this.contentDescription = contentDescription
                }
                .testTag(testTag),
    ) {
        Text(
            text = symbol,
            color = labelColor,
            fontFamily = FontFamily.Monospace,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

@Composable
private fun GridShowLabelsToggleRow(
    showLabels: Boolean,
    testTagPrefix: String,
    onToggle: (Boolean) -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .toggleable(
                    value = showLabels,
                    role = Role.Switch,
                    onValueChange = onToggle,
                )
                .padding(horizontal = 12.dp, vertical = 2.dp)
                .testTag("${testTagPrefix}_toggle_labels"),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Show labels",
            color = colors.textPrimary,
            fontSize = 13.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = showLabels, onCheckedChange = null)
    }
}

@Composable
private fun ViewModeDropdownOption(
    option: DisplayViewMode,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val primaryColor = if (isSelected) colors.accentBlue else colors.textPrimary
    DropdownMenuItem(
        leadingIcon = {
            ViewModeOptionIcon(
                mode = option,
                tint = if (isSelected) colors.accentBlue else colors.textSecondary,
                size = 16.dp,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = option.label,
                    color = primaryColor,
                    fontSize = 13.5.sp,
                    fontWeight = if (isSelected) FontWeight.Medium else FontWeight.Normal,
                )
                Text(
                    text = option.menuSubtitle,
                    color = colors.textMuted,
                    fontSize = 11.sp,
                )
            }
        },
        trailingIcon =
            if (isSelected) {
                { ViewModeDropdownCheckmark() }
            } else {
                null
            },
        onClick = onClick,
        modifier =
            modifier.semantics {
                role = Role.RadioButton
                selected = isSelected
            },
    )
}

@Composable
private fun ViewModeDropdownCheckmark() {
    val colors = LocalRocheColors.current
    Row(
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(start = 8.dp),
    ) {
        Text(
            text = "✓",
            color = colors.accentBlue,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}
