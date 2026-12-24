package com.grayvines.roche.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes

private val MAX_UNIFIED_FILTER_DRAWER_HEIGHT = 340.dp
private const val FILTER_FUNNEL_ACTIVE_BG_ALPHA = 0.16f
private const val ACTIVE_SUMMARY_CHIP_BG_ALPHA = 0.14f
private const val ACTIVE_SUMMARY_CHIP_BORDER_ALPHA = 0.45f

@Immutable
internal data class ActiveFilterChipSpec(
    val label: String,
    val testTag: String,
    val onRemove: () -> Unit,
    val contentDescription: String = "Remove $label filter",
)

/**
 * Unified top-bar filter button (`48.dp` touch target) used across all filterable tabs. Highlights
 * and renders a subtle corner dot whenever one or more non-default filters are active.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun RocheFilterFunnelButton(
    expanded: Boolean,
    activeCount: Int,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val haptic = LocalHapticFeedback.current
    val motion = MaterialTheme.motionScheme
    val isActive = expanded || activeCount > 0
    val bgState =
        animateColorAsState(
            targetValue =
                if (isActive) {
                    colors.accentBlue.copy(alpha = FILTER_FUNNEL_ACTIVE_BG_ALPHA)
                } else {
                    Color.Transparent
                },
            animationSpec = motion.fastEffectsSpec(),
            label = "filter_funnel_bg",
        )
    val iconTint = if (isActive) colors.accentBlue else colors.textSecondary
    val resolvedDescription =
        if (activeCount > 0) "$contentDescription ($activeCount active)" else contentDescription

    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .minimumInteractiveComponentSize()
                .clip(RocheShapes.Small)
                .clickable {
                    haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                    onClick()
                }
                .semantics {
                    role = Role.Button
                    this.contentDescription = resolvedDescription
                    stateDescription = if (expanded) "Expanded" else "Collapsed"
                },
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.size(36.dp)
                    .clip(RocheShapes.Small)
                    .drawBehind { drawRect(bgState.value) }
                    .clearAndSetSemantics {},
        ) {
            FilterFunnelIcon(tint = iconTint, size = 16.dp)
            if (activeCount > 0 && !expanded) {
                Box(
                    modifier =
                        Modifier.align(Alignment.TopEnd)
                            .padding(top = 6.dp, end = 6.dp)
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(colors.accentBlue)
                )
            }
        }
    }
}

/**
 * Unified slide-down filter drawer mounted in [RocheRefreshableTabScaffold]'s `drawer` slot so
 * every filterable tab exposes all filter dimensions through one consistent control.
 */
@Composable
internal fun RocheFilterDrawerPanel(
    visible: Boolean,
    hasActiveFilters: Boolean,
    onResetFilters: () -> Unit,
    onDismiss: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = LocalRocheColors.current
    PredictiveBackDrawerContainer(visible = visible, onDismiss = onDismiss) {
        Column(modifier = modifier.fillMaxWidth().background(colors.surface).testTag(testTag)) {
            Column(
                modifier =
                    Modifier.fillMaxWidth()
                        .heightIn(max = MAX_UNIFIED_FILTER_DRAWER_HEIGHT)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                content()
                if (hasActiveFilters) {
                    FilterDrawerResetRow(onReset = onResetFilters)
                }
            }
            RocheHairlineDivider()
        }
    }
}

@Composable
private fun FilterDrawerResetRow(onReset: () -> Unit) {
    val colors = LocalRocheColors.current
    val haptic = LocalHapticFeedback.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.minimumInteractiveComponentSize()
                    .clip(RocheShapes.Small)
                    .clickable {
                        haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                        onReset()
                    }
                    .semantics { role = Role.Button }
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .testTag("filter_drawer_reset_btn"),
        ) {
            Text(
                text = "Reset filters",
                color = colors.accentBlue,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

/** Labeled section inside [RocheFilterDrawerPanel] laying out filter chips in a wrapping flow. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RocheFilterSection(
    title: String,
    modifier: Modifier = Modifier,
    trailingAction: (@Composable () -> Unit)? = null,
    content: @Composable FlowRowScope.() -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title.uppercase(),
                color = colors.textMuted,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.8.sp,
            )
            trailingAction?.invoke()
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            content = content,
        )
    }
}

/**
 * Compact active-filter summary strip shown in [RocheRefreshableTabScaffold]'s `subHeader` slot
 * **only** when the filter drawer is collapsed and at least one non-default filter is active.
 */
@Composable
internal fun RocheActiveFiltersBar(
    chips: List<ActiveFilterChipSpec>,
    modifier: Modifier = Modifier,
    onResetAll: (() -> Unit)? = null,
) {
    if (chips.isEmpty()) return
    val colors = LocalRocheColors.current
    val haptic = LocalHapticFeedback.current
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 6.dp, top = 2.dp, bottom = 2.dp)
                .testTag("active_filters_bar"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            chips.forEach { spec -> ActiveFilterSummaryChip(spec = spec) }
        }
        if (onResetAll != null && chips.size > 1) {
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier.minimumInteractiveComponentSize()
                        .clip(RocheShapes.Small)
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                            onResetAll()
                        }
                        .semantics { role = Role.Button }
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                        .testTag("active_filters_reset_btn"),
            ) {
                Text(
                    text = "Reset",
                    color = colors.accentBlue,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
private fun ActiveFilterSummaryChip(spec: ActiveFilterChipSpec) {
    val colors = LocalRocheColors.current
    val haptic = LocalHapticFeedback.current
    val shape = RocheShapes.Small
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.minimumInteractiveComponentSize()
                .clip(shape)
                .clickable {
                    haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                    spec.onRemove()
                }
                .semantics {
                    role = Role.Button
                    contentDescription = spec.contentDescription
                }
                .testTag(spec.testTag),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            modifier =
                Modifier.heightIn(min = 28.dp)
                    .clip(shape)
                    .background(colors.accentBlue.copy(alpha = ACTIVE_SUMMARY_CHIP_BG_ALPHA))
                    .border(
                        0.75.dp,
                        colors.accentBlue.copy(alpha = ACTIVE_SUMMARY_CHIP_BORDER_ALPHA),
                        shape,
                    )
                    .padding(horizontal = 9.dp, vertical = 4.dp)
                    .clearAndSetSemantics {},
        ) {
            Text(
                text = spec.label,
                color = colors.accentBlue,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "✕",
                color = colors.accentBlue,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}
