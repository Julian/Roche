package com.grayvines.roche.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Crisp circular refresh arrow icon for feed rows and sync actions. */
@Composable
fun RefreshIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
    isSpinning: Boolean = false,
) {
    val arrowHead = remember { Path() }
    val spinModifier =
        if (isSpinning) {
            val transition = rememberInfiniteTransition(label = "refresh_spin")
            val angle by
                transition.animateFloat(
                    initialValue = 0f,
                    targetValue = FULL_ROTATION_DEG,
                    animationSpec =
                        infiniteRepeatable(
                            animation =
                                tween(durationMillis = SPIN_DURATION_MS, easing = LinearEasing),
                            repeatMode = RepeatMode.Restart,
                        ),
                    label = "refresh_angle",
                )
            Modifier.graphicsLayer { rotationZ = angle }
        } else {
            Modifier
        }
    Canvas(modifier = modifier.size(size).then(spinModifier)) {
        val strokeWidth = this.size.minDimension * REFRESH_STROKE_FRACTION
        val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val w = this.size.width
        val h = this.size.height
        val arcPadding = w * REFRESH_ARC_PADDING
        val arcDiameter = w - arcPadding * 2f
        drawArc(
            color = tint,
            startAngle = REFRESH_START_ANGLE_DEG,
            sweepAngle = REFRESH_SWEEP_ANGLE_DEG,
            useCenter = false,
            topLeft = Offset(arcPadding, arcPadding),
            size = Size(arcDiameter, arcDiameter),
            style = stroke,
        )
        arrowHead.rewind()
        arrowHead.moveTo(w * REFRESH_ARROW_TIP_X, h * REFRESH_ARROW_TIP_Y)
        arrowHead.lineTo(w * REFRESH_ARROW_LEFT_X, h * REFRESH_ARROW_TIP_Y)
        arrowHead.moveTo(w * REFRESH_ARROW_TIP_X, h * REFRESH_ARROW_TIP_Y)
        arrowHead.lineTo(w * REFRESH_ARROW_TIP_X, h * REFRESH_ARROW_TOP_Y)
        drawPath(path = arrowHead, color = tint, style = stroke)
    }
}

private const val SPIN_DURATION_MS = 900
private const val FULL_ROTATION_DEG = 360f

private const val REFRESH_STROKE_FRACTION = 0.085f
private const val REFRESH_ARC_PADDING = 0.18f
private const val REFRESH_START_ANGLE_DEG = 35f
private const val REFRESH_SWEEP_ANGLE_DEG = 290f
private const val REFRESH_ARROW_TIP_X = 0.80f
private const val REFRESH_ARROW_TIP_Y = 0.36f
private const val REFRESH_ARROW_LEFT_X = 0.56f
private const val REFRESH_ARROW_TOP_Y = 0.14f

@Composable
fun RocheBottomBar(
    activeTab: AppTab,
    onSelectTab: (AppTab) -> Unit,
    sideTabs: List<AppTab> = AppTab.defaultBottomTabs,
    inboxUnreadCount: Int = 0,
) {
    val colors = LocalRocheColors.current
    val tabs = remember(sideTabs) { AppTab.normalizeBottomTabs(sideTabs) }
    val inboxBadgeText = formatBottomBarBadgeCount(inboxUnreadCount)

    Surface(
        color = colors.surface,
        contentColor = colors.textPrimary,
        shadowElevation = if (colors.isDark) 0.dp else 3.dp,
        modifier = Modifier.fillMaxWidth().testTag("bottom_nav_bar"),
    ) {
        Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding()) {
            RocheHairlineDivider()
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                tabs.forEach { tab ->
                    val isInbox = tab == AppTab.INBOX
                    val badgeDesc =
                        if (isInbox && inboxUnreadCount > 0) {
                            "$inboxUnreadCount unread"
                        } else {
                            null
                        }
                    BottomBarTabItem(
                        tab = tab,
                        isSelected = tab == activeTab,
                        badgeText = if (isInbox) inboxBadgeText else null,
                        badgeStateDescription = badgeDesc,
                        onClick = { onSelectTab(tab) },
                    )
                }
            }
        }
    }
}

private fun formatBottomBarBadgeCount(count: Int): String? =
    when {
        count <= 0 -> null
        count > MAX_BADGE_COUNT -> "$MAX_BADGE_COUNT+"
        else -> count.toString()
    }

private const val MAX_BADGE_COUNT = 99

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun RowScope.BottomBarTabItem(
    tab: AppTab,
    isSelected: Boolean,
    badgeText: String?,
    badgeStateDescription: String?,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val haptic = LocalHapticFeedback.current
    val labelColor by
        animateColorAsState(
            targetValue = if (isSelected) colors.textPrimary else colors.textSecondary,
            animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
            label = "bottom_tab_label_color",
        )

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier =
            Modifier.weight(1f)
                .clip(RocheShapes.Control)
                .clickable {
                    haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                    onClick()
                }
                .semantics {
                    role = Role.Tab
                    selected = isSelected
                    if (badgeStateDescription != null) {
                        stateDescription = badgeStateDescription
                    }
                }
                .padding(vertical = 5.dp)
                .testTag("bottom_tab_${tab.name.lowercase()}"),
    ) {
        BottomBarTabIconPill(tab = tab, isSelected = isSelected, badgeText = badgeText)
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = tab.label,
            color = labelColor,
            fontSize = 11.sp,
            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BottomBarTabIconPill(
    tab: AppTab,
    isSelected: Boolean,
    badgeText: String?,
) {
    val colors = LocalRocheColors.current
    val motion = MaterialTheme.motionScheme
    val pillBgState =
        animateColorAsState(
            targetValue =
                if (isSelected) colors.accentBlue.copy(alpha = 0.16f) else Color.Transparent,
            animationSpec = motion.fastEffectsSpec(),
            label = "bottom_tab_pill_bg",
        )
    val pillWidthState =
        animateDpAsState(
            targetValue = if (isSelected) 56.dp else 36.dp,
            animationSpec = motion.fastSpatialSpec(),
            label = "bottom_tab_pill_width",
        )
    val iconTint by
        animateColorAsState(
            targetValue = if (isSelected) colors.accentBlue else colors.textSecondary,
            animationSpec = motion.fastEffectsSpec(),
            label = "bottom_tab_icon_tint",
        )
    Box(
        modifier = Modifier.fillMaxWidth().widthIn(max = 64.dp).height(30.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier =
                Modifier.fillMaxWidth().height(30.dp).drawBehind {
                    val bg = pillBgState.value
                    if (bg.alpha > 0f) {
                        val pillW = pillWidthState.value.toPx().coerceAtMost(size.width)
                        val left = (size.width - pillW) * 0.5f
                        val radius = size.height * 0.5f
                        drawRoundRect(
                            color = bg,
                            topLeft = Offset(left, 0f),
                            size = Size(pillW, size.height),
                            cornerRadius = CornerRadius(radius, radius),
                        )
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            BottomTabIcon(tab = tab, tint = iconTint, size = 19.dp)
        }
        if (badgeText != null) {
            BottomBarTabBadge(
                badgeText = badgeText,
                testTag = "bottom_tab_${tab.name.lowercase()}_badge",
                modifier = Modifier.align(Alignment.TopEnd).offset(x = (-1).dp, y = (-2).dp),
            )
        }
    }
}

@Composable
internal fun BottomBarTabBadge(
    badgeText: String,
    testTag: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .widthIn(min = 18.dp)
                .clip(RocheShapes.Pill)
                .background(colors.accentBlueFilled)
                .padding(horizontal = 4.dp, vertical = 1.dp)
                .testTag(testTag),
    ) {
        Text(
            text = badgeText,
            color = Color.White,
            fontFamily = FontFamily.Monospace,
            fontSize = 9.5.sp,
            lineHeight = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

@Immutable
data class RocheHeaderTitleSwitcher(
    val contentDescription: String,
    val testTag: String,
    val expanded: Boolean,
    val onExpandedChange: (Boolean) -> Unit,
    val menuContent: @Composable ColumnScope.() -> Unit,
)

private class LastNonNullHolder<T>(var value: T? = null)

/** Retains the last non-null value across exit animations so animated slots don't blank out. */
@Composable
internal fun <T> rememberLastNonNull(value: T?): T? {
    val holder = remember { LastNonNullHolder<T>() }
    SideEffect {
        if (value != null) {
            holder.value = value
        }
    }
    return value ?: holder.value
}

@Composable
fun RocheTopHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    badgeText: String? = null,
    navigationAction: (@Composable () -> Unit)? = null,
    titleLeadingContent: (@Composable () -> Unit)? = null,
    titleTrailingAction: (@Composable () -> Unit)? = null,
    titleSwitcher: RocheHeaderTitleSwitcher? = null,
    content: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.weight(1f, fill = false),
        ) {
            navigationAction?.invoke()
            TopHeaderTitleSlot(
                title = title,
                subtitle = subtitle,
                badgeText = badgeText,
                titleSwitcher = titleSwitcher,
                modifier = Modifier.weight(1f, fill = false),
                content = titleLeadingContent,
            )
            titleTrailingAction?.invoke()
        }
        if (content != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(0.dp),
                content = content,
            )
        }
    }
}

@Composable
private fun TopHeaderTitleSlot(
    title: String,
    subtitle: String?,
    badgeText: String?,
    titleSwitcher: RocheHeaderTitleSwitcher?,
    modifier: Modifier = Modifier,
    content: (@Composable () -> Unit)? = null,
) {
    if (titleSwitcher == null) {
        TopHeaderTitleCluster(
            title = title,
            subtitle = subtitle,
            badgeText = badgeText,
            showSwitcherCaret = false,
            clearTitleSemantics = false,
            modifier = modifier.heightIn(min = 48.dp),
            content = content,
        )
        return
    }
    val haptic = LocalHapticFeedback.current
    Box(modifier = modifier) {
        TopHeaderTitleCluster(
            title = title,
            subtitle = subtitle,
            badgeText = badgeText,
            showSwitcherCaret = true,
            clearTitleSemantics = true,
            modifier =
                Modifier.minimumInteractiveComponentSize()
                    .clip(RocheShapes.Small)
                    .clickable {
                        haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                        titleSwitcher.onExpandedChange(!titleSwitcher.expanded)
                    }
                    .semantics {
                        heading()
                        role = Role.DropdownList
                        contentDescription = titleSwitcher.contentDescription
                        stateDescription = if (titleSwitcher.expanded) "Expanded" else "Collapsed"
                    }
                    .padding(horizontal = 4.dp, vertical = 2.dp)
                    .testTag(titleSwitcher.testTag),
            content = content,
        )
        RocheDropdownMenu(
            expanded = titleSwitcher.expanded,
            onDismissRequest = { titleSwitcher.onExpandedChange(false) },
            content = titleSwitcher.menuContent,
        )
    }
}

@Composable
private fun TopHeaderSubtitleText(subtitle: String?) {
    if (subtitle.isNullOrBlank()) return
    val colors = LocalRocheColors.current
    Text(
        text = subtitle,
        color = colors.textMuted,
        fontFamily = FontFamily.Monospace,
        fontSize = 10.5.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun TopHeaderTitleCluster(
    title: String,
    subtitle: String?,
    badgeText: String?,
    showSwitcherCaret: Boolean,
    clearTitleSemantics: Boolean,
    modifier: Modifier = Modifier,
    content: (@Composable () -> Unit)? = null,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.Center) {
        TopHeaderTitleRow(
            title = title,
            badgeText = badgeText,
            showSwitcherCaret = showSwitcherCaret,
            clearTitleSemantics = clearTitleSemantics,
            content = content,
        )
        TopHeaderSubtitleText(subtitle = subtitle)
    }
}

@Composable
private fun TopHeaderTitleRow(
    title: String,
    badgeText: String?,
    showSwitcherCaret: Boolean,
    clearTitleSemantics: Boolean,
    content: (@Composable () -> Unit)?,
) {
    val colors = LocalRocheColors.current
    val titleSemModifier =
        if (clearTitleSemantics) {
            Modifier.clearAndSetSemantics {}
        } else {
            Modifier.semantics { heading() }
        }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        content?.invoke()
        Text(
            text = title,
            color = colors.textPrimary,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false).then(titleSemModifier),
        )
        if (showSwitcherCaret) {
            Text(
                text = "▾",
                color = colors.textSecondary,
                fontSize = 15.sp,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
        if (!badgeText.isNullOrBlank()) {
            TopHeaderCountPill(text = badgeText, clearSemantics = clearTitleSemantics)
        }
    }
}

@Composable
internal fun TopHeaderCountPill(text: String, clearSemantics: Boolean = false) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Pill
    val formattedText = text.toIntOrNull()?.let(::formatIntegerCount) ?: text
    val semMod = if (clearSemantics) Modifier.clearAndSetSemantics {} else Modifier
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            semMod
                .clip(shape)
                .background(colors.surfaceElevated)
                .border(1.dp, colors.border, shape)
                .padding(horizontal = 7.dp, vertical = 1.dp),
    ) {
        Text(
            text = formattedText,
            color = colors.textSecondary,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Normal,
            maxLines = 1,
        )
    }
}

private fun Modifier.drawPillOutlineSurface(
    bgProvider: () -> Color,
    borderProvider: () -> Color,
): Modifier = drawBehind {
    val stroke = 1.dp.toPx()
    val half = stroke * 0.5f
    val radius = size.height * 0.5f
    drawRoundRect(color = bgProvider(), cornerRadius = CornerRadius(radius, radius))
    drawRoundRect(
        color = borderProvider(),
        topLeft = Offset(half, half),
        size = Size(size.width - stroke, size.height - stroke),
        cornerRadius = CornerRadius(radius, radius),
        style = Stroke(width = stroke),
    )
}

private fun Modifier.filterChipSemantics(role: Role, selected: Boolean): Modifier = semantics {
    this.role = role
    when (role) {
        Role.Checkbox -> toggleableState = ToggleableState(selected)
        Role.Tab,
        Role.RadioButton -> this.selected = selected
        else -> Unit
    }
}

private fun resolveFilterChipTextColor(
    colors: RocheColors,
    selected: Boolean,
    enabled: Boolean,
): Color =
    when {
        !enabled -> colors.textMuted
        selected -> colors.textPrimary
        else -> colors.textSecondary
    }

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun FilterChipPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    role: Role = Role.Tab,
    enabled: Boolean = true,
) {
    val colors = LocalRocheColors.current
    val haptic = LocalHapticFeedback.current
    val motion = MaterialTheme.motionScheme
    val bgState =
        animateColorAsState(
            targetValue = if (selected) colors.accentBlue.copy(alpha = 0.16f) else colors.surface,
            animationSpec = motion.fastEffectsSpec(),
            label = "filter_chip_bg",
        )
    val borderState =
        animateColorAsState(
            targetValue = if (selected) colors.accentBlue else colors.border,
            animationSpec = motion.fastEffectsSpec(),
            label = "filter_chip_border",
        )
    val shape = RocheShapes.Pill

    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .minimumInteractiveComponentSize()
                .clip(shape)
                .clickable(enabled = enabled) {
                    if (role == Role.Checkbox || !selected) {
                        haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                    }
                    onClick()
                }
                .semantics { if (!enabled) disabled() }
                .filterChipSemantics(role = role, selected = selected),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.heightIn(min = 32.dp)
                    .clip(shape)
                    .drawPillOutlineSurface(
                        bgProvider = { bgState.value },
                        borderProvider = { borderState.value },
                    )
                    .padding(horizontal = 13.dp, vertical = 6.dp),
        ) {
            Text(
                text = label,
                color = resolveFilterChipTextColor(colors, selected, enabled),
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

enum class RocheButtonStyle {
    PRIMARY,
    SECONDARY,
    DANGER,
}

private const val DISABLED_SECONDARY_BG_ALPHA = 0.5f

private data class HeaderActionColors(
    val background: Color,
    val border: Color,
    val text: Color,
)

private fun resolveHeaderActionColors(
    colors: RocheColors,
    style: RocheButtonStyle,
    enabled: Boolean,
): HeaderActionColors =
    when (style) {
        RocheButtonStyle.PRIMARY ->
            if (enabled) {
                HeaderActionColors(
                    background = colors.accentBlueFilled,
                    border = colors.accentBlueFilled,
                    text = Color.White,
                )
            } else {
                HeaderActionColors(
                    background = colors.surfaceElevated,
                    border = colors.border,
                    text = colors.textMuted,
                )
            }
        RocheButtonStyle.SECONDARY ->
            HeaderActionColors(
                background =
                    if (enabled) {
                        colors.surfaceElevated
                    } else {
                        colors.surfaceElevated.copy(alpha = DISABLED_SECONDARY_BG_ALPHA)
                    },
                border = colors.controlOutline,
                text = if (enabled) colors.textPrimary else colors.textMuted,
            )
        RocheButtonStyle.DANGER ->
            if (enabled) {
                HeaderActionColors(
                    background = colors.accentIndianRed,
                    border = colors.accentIndianRed,
                    text = Color.White,
                )
            } else {
                HeaderActionColors(
                    background = colors.surfaceElevated,
                    border = colors.border,
                    text = colors.textMuted,
                )
            }
    }

@Composable
internal fun RocheActionPillVisual(
    label: String,
    modifier: Modifier = Modifier,
    style: RocheButtonStyle = RocheButtonStyle.SECONDARY,
    horizontalPadding: Dp = 14.dp,
    enabled: Boolean = true,
    fillWidth: Boolean = false,
    clearSemantics: Boolean = false,
) {
    val palette = resolveHeaderActionColors(LocalRocheColors.current, style, enabled)
    val shape = RocheShapes.Control
    val labelModifier = if (clearSemantics) Modifier.clearAndSetSemantics {} else Modifier
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .then(if (fillWidth) Modifier.fillMaxWidth() else Modifier)
                .heightIn(min = 36.dp)
                .clip(shape)
                .background(palette.background)
                .border(1.dp, palette.border, shape)
                .padding(horizontal = horizontalPadding, vertical = 8.dp),
    ) {
        Text(
            text = label,
            color = palette.text,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = labelModifier,
        )
    }
}

@Composable
internal fun RocheInlineActionCue(
    label: String,
    modifier: Modifier = Modifier,
    color: Color = LocalRocheColors.current.accentBlue,
    clearSemantics: Boolean = false,
) {
    val semMod = if (clearSemantics) Modifier.clearAndSetSemantics {} else Modifier
    Text(
        text = label,
        color = color,
        fontSize = 12.5.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.then(semMod),
    )
}

@Composable
fun HeaderActionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: RocheButtonStyle = RocheButtonStyle.SECONDARY,
    horizontalPadding: Dp = 14.dp,
    contentDescription: String? = null,
    enabled: Boolean = true,
    fillWidth: Boolean = false,
) {
    val shape = RocheShapes.Control
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .minimumInteractiveComponentSize()
                .clip(shape)
                .clickable(enabled = enabled, onClick = onClick)
                .semantics {
                    role = Role.Button
                    if (!enabled) {
                        disabled()
                    }
                    if (contentDescription != null) {
                        this.contentDescription = contentDescription
                    }
                },
    ) {
        RocheActionPillVisual(
            label = label,
            style = style,
            horizontalPadding = horizontalPadding,
            enabled = enabled,
            fillWidth = fillWidth,
            clearSemantics = contentDescription != null,
        )
    }
}

@Composable
fun RocheIconActionButton(
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    outlined: Boolean = true,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Small
    val visualModifier =
        if (outlined) {
            Modifier.size(36.dp)
                .clip(shape)
                .background(colors.surfaceElevated)
                .border(1.dp, colors.border, shape)
        } else {
            Modifier.size(36.dp).clip(shape)
        }

    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .clip(shape)
                .clickable(enabled = enabled, onClick = onClick)
                .semantics {
                    role = Role.Button
                    this.contentDescription = contentDescription
                    if (!enabled) {
                        disabled()
                    }
                },
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = visualModifier.clearAndSetSemantics {},
        ) {
            content()
        }
    }
}

@Composable
fun RocheStarActionButton(
    isStarred: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    noun: String = "entry",
    outlined: Boolean = false,
    enabled: Boolean = true,
    iconSize: Dp = 18.dp,
) {
    val colors = LocalRocheColors.current
    val baseTint = if (isStarred) colors.accentEcru else colors.textSecondary
    val effectiveTint = if (enabled) baseTint else baseTint.copy(alpha = 0.45f)
    RocheIconActionButton(
        contentDescription = if (isStarred) "Remove star" else "Star $noun",
        outlined = outlined,
        enabled = enabled,
        onClick = onClick,
        modifier = modifier,
    ) {
        StarIcon(tint = effectiveTint, isStarred = isStarred, size = iconSize)
    }
}

@Composable
fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(vertical = 4.dp),
    clipShape: Shape? = RocheShapes.Control,
) {
    val colors = LocalRocheColors.current
    val clipMod = if (clipShape != null) Modifier.clip(clipShape) else Modifier
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .then(clipMod)
                .toggleable(
                    value = checked,
                    enabled = enabled,
                    role = Role.Switch,
                    onValueChange = onCheckedChange,
                )
                .padding(contentPadding),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = title,
                color = if (enabled) colors.textPrimary else colors.textMuted,
                fontSize = 14.sp,
            )
            Text(text = subtitle, color = colors.textMuted, fontSize = 11.5.sp)
        }
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
fun UndoOrStatusSnackbar(
    message: String,
    showUndo: Boolean,
    onUndo: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    resetKey: Any = message,
    isInteractive: Boolean = true,
) {
    val colors = LocalRocheColors.current
    val density = LocalDensity.current
    val dismissThresholdPx = with(density) { SNACKBAR_DISMISS_THRESHOLD_DP.toPx() }
    val dismissFadePx = with(density) { SNACKBAR_DISMISS_FADE_DP.toPx() }
    Surface(
        shape = RocheShapes.Card,
        color = colors.surfaceElevated,
        contentColor = colors.textPrimary,
        shadowElevation = 6.dp,
        border = BorderStroke(0.75.dp, colors.controlOutline),
        modifier =
            modifier
                .fillMaxWidth()
                .horizontalSwipeToDismiss(
                    resetKey = resetKey,
                    isInteractive = isInteractive,
                    canDismiss = isInteractive,
                    dismissThresholdPx = dismissThresholdPx,
                    dismissFadePx = dismissFadePx,
                    minAlpha = 0.25f,
                    onDismiss = onDismiss,
                )
                .semantics { liveRegion = LiveRegionMode.Polite }
                .testTag("status_snackbar"),
    ) {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = message,
                color = colors.textPrimary,
                style = MaterialTheme.typography.bodyMedium,
                fontSize = 13.sp,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(vertical = 8.dp),
            )
            SnackbarActionButtons(
                showUndo = showUndo,
                enabled = isInteractive,
                onUndo = onUndo,
                onDismiss = onDismiss,
            )
        }
    }
}

internal class HorizontalSpringJobHolder(var job: Job? = null)

internal fun launchHorizontalSpringBack(
    scope: kotlinx.coroutines.CoroutineScope,
    holder: HorizontalSpringJobHolder,
    dragOffset: MutableFloatState,
) {
    holder.job?.cancel()
    holder.job = scope.launch {
        animate(
            initialValue = dragOffset.floatValue,
            targetValue = 0f,
            animationSpec =
                spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMedium,
                ),
        ) { value, _ ->
            dragOffset.floatValue = value
        }
    }
}

@Composable
internal fun Modifier.horizontalSwipeToDismiss(
    resetKey: Any,
    isInteractive: Boolean,
    canDismiss: Boolean,
    dismissThresholdPx: Float,
    dismissFadePx: Float,
    minAlpha: Float,
    onDismiss: () -> Unit,
): Modifier {
    val coroutineScope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val dragOffset = remember(resetKey) { mutableFloatStateOf(0f) }
    val springHolder = remember(resetKey) { HorizontalSpringJobHolder() }
    DisposableEffect(springHolder) { onDispose { springHolder.job?.cancel() } }
    LaunchedEffect(resetKey, isInteractive) {
        if (isInteractive) {
            springHolder.job?.cancel()
            dragOffset.floatValue = 0f
        }
    }
    LaunchedEffect(canDismiss) {
        if (isInteractive && !canDismiss && dragOffset.floatValue != 0f) {
            launchHorizontalSpringBack(coroutineScope, springHolder, dragOffset)
        }
    }
    val dragMod =
        if (canDismiss) {
            Modifier.horizontalSwipeDismissPointer(
                dragOffset = dragOffset,
                springHolder = springHolder,
                resetKey = resetKey,
                dismissThresholdPx = dismissThresholdPx,
                onThresholdCrossed = {
                    haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                },
                onDismiss = { currentOnDismiss() },
                onSpringBack = {
                    launchHorizontalSpringBack(coroutineScope, springHolder, dragOffset)
                },
            )
        } else {
            Modifier
        }
    return graphicsLayer {
            val currentOffset = dragOffset.floatValue
            translationX = currentOffset
            alpha =
                if (currentOffset != 0f) {
                    (1f - abs(currentOffset) / dismissFadePx).coerceIn(minAlpha, 1f)
                } else {
                    1f
                }
        }
        .then(dragMod)
}

private fun Modifier.horizontalSwipeDismissPointer(
    dragOffset: MutableFloatState,
    springHolder: HorizontalSpringJobHolder,
    resetKey: Any,
    dismissThresholdPx: Float,
    onThresholdCrossed: () -> Unit,
    onDismiss: () -> Unit,
    onSpringBack: () -> Unit,
): Modifier =
    pointerInput(resetKey, dismissThresholdPx) {
        var crossedThreshold = false
        detectHorizontalDragGestures(
            onDragStart = {
                springHolder.job?.cancel()
                crossedThreshold = abs(dragOffset.floatValue) >= dismissThresholdPx
            },
            onDragEnd = {
                if (abs(dragOffset.floatValue) >= dismissThresholdPx) {
                    onDismiss()
                } else {
                    onSpringBack()
                }
            },
            onDragCancel = onSpringBack,
        ) { change, dragAmount ->
            change.consume()
            val next = dragOffset.floatValue + dragAmount
            dragOffset.floatValue = next
            val nowCrossed = abs(next) >= dismissThresholdPx
            if (nowCrossed && !crossedThreshold) {
                onThresholdCrossed()
            }
            crossedThreshold = nowCrossed
        }
    }

@Composable
private fun SnackbarActionButtons(
    showUndo: Boolean,
    enabled: Boolean,
    onUndo: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (showUndo) {
            TextButton(onClick = onUndo, enabled = enabled) {
                Text(
                    text = "UNDO",
                    color = colors.accentEcru,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp,
                )
            }
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    .clip(RocheShapes.Small)
                    .clickable(enabled = enabled, onClick = onDismiss)
                    .semantics {
                        role = Role.Button
                        contentDescription = "Dismiss message"
                    },
        ) {
            Text(
                text = "✕",
                color = colors.textMuted,
                fontSize = 13.sp,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

private val SNACKBAR_DISMISS_THRESHOLD_DP = 88.dp
private val SNACKBAR_DISMISS_FADE_DP = 220.dp

@Composable
internal fun RocheSectionHeader(
    label: String,
    modifier: Modifier = Modifier,
    badgeText: String? = null,
    actionLabel: String? = null,
    actionTestTag: String? = null,
    onActionClick: (() -> Unit)? = null,
    secondaryActionLabel: String? = null,
    secondaryActionTestTag: String? = null,
    onSecondaryActionClick: (() -> Unit)? = null,
) {
    when {
        onActionClick == null && onSecondaryActionClick == null ->
            Box(modifier = modifier.padding(horizontal = 2.dp)) {
                SectionHeaderLabelGroup(
                    label = label,
                    badgeText = badgeText,
                    singleLineLabel = false,
                )
            }
        onSecondaryActionClick == null && onActionClick != null ->
            SingleActionSectionHeaderRow(
                label = label,
                badgeText = badgeText,
                actionLabel = actionLabel,
                actionTestTag = actionTestTag,
                onActionClick = onActionClick,
                modifier = modifier,
            )
        else ->
            DualActionSectionHeaderRow(
                label = label,
                badgeText = badgeText,
                actionLabel = actionLabel,
                actionTestTag = actionTestTag,
                onActionClick = onActionClick,
                secondaryActionLabel = secondaryActionLabel,
                secondaryActionTestTag = secondaryActionTestTag,
                onSecondaryActionClick = onSecondaryActionClick,
                modifier = modifier,
            )
    }
}

@Composable
private fun SingleActionSectionHeaderRow(
    label: String,
    badgeText: String?,
    actionLabel: String?,
    actionTestTag: String?,
    onActionClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val rowMod =
        modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clip(RocheShapes.Small)
            .clickable(onClick = onActionClick)
            .semantics { role = Role.Button }
            .padding(horizontal = 4.dp, vertical = 4.dp)
            .let { base -> if (actionTestTag != null) base.testTag(actionTestTag) else base }
    Row(
        modifier = rowMod,
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SectionHeaderLabelGroup(
            label = label,
            badgeText = badgeText,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (!actionLabel.isNullOrBlank()) {
            Text(
                text = actionLabel,
                color = colors.accentBlue,
                fontWeight = FontWeight.Normal,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 6.dp),
            )
        }
    }
}

private fun resolveSectionHeaderOpenLabel(label: String, actionLabel: String?): String {
    val cleanAction = actionLabel?.replace("→", "")?.trim().orEmpty()
    return if (cleanAction.isNotEmpty()) "Open $label ($cleanAction)" else "Open $label"
}

@Composable
private fun DualActionSectionHeaderRow(
    label: String,
    badgeText: String?,
    actionLabel: String?,
    actionTestTag: String?,
    onActionClick: (() -> Unit)?,
    secondaryActionLabel: String?,
    secondaryActionTestTag: String?,
    onSecondaryActionClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val openLabel = resolveSectionHeaderOpenLabel(label, actionLabel)
    val labelClickMod =
        if (onActionClick != null) {
            Modifier.minimumInteractiveComponentSize()
                .clip(RocheShapes.Small)
                .clickable(role = Role.Button, onClickLabel = openLabel, onClick = onActionClick)
                .padding(horizontal = 4.dp, vertical = 4.dp)
        } else {
            Modifier.padding(start = 2.dp, end = 4.dp)
        }
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            contentAlignment = Alignment.CenterStart,
            modifier = Modifier.weight(1f, fill = false).then(labelClickMod),
        ) {
            SectionHeaderLabelGroup(label = label, badgeText = badgeText)
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (!secondaryActionLabel.isNullOrBlank() && onSecondaryActionClick != null) {
                SectionHeaderInlineAction(
                    label = secondaryActionLabel,
                    color = colors.textSecondary,
                    testTag = secondaryActionTestTag,
                    onClick = onSecondaryActionClick,
                )
            }
            if (!actionLabel.isNullOrBlank() && onActionClick != null) {
                SectionHeaderInlineAction(
                    label = actionLabel,
                    color = colors.accentBlue,
                    testTag = actionTestTag,
                    onClick = onActionClick,
                )
            }
        }
    }
}

@Composable
private fun SectionHeaderInlineAction(
    label: String,
    color: Color,
    testTag: String?,
    onClick: () -> Unit,
) {
    val mod =
        Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .clip(RocheShapes.Small)
            .clickable(onClick = onClick)
            .semantics { role = Role.Button }
            .padding(horizontal = 6.dp, vertical = 6.dp)
            .let { base -> if (testTag != null) base.testTag(testTag) else base }
    Box(contentAlignment = Alignment.Center, modifier = mod) {
        Text(
            text = label,
            color = color,
            fontWeight = FontWeight.Medium,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun SectionHeaderLabelGroup(
    label: String,
    badgeText: String?,
    modifier: Modifier = Modifier,
    singleLineLabel: Boolean = true,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = label.uppercase(),
            color = colors.textMuted,
            fontWeight = FontWeight.Medium,
            fontSize = 11.sp,
            letterSpacing = 0.8.sp,
            maxLines = if (singleLineLabel) 1 else Int.MAX_VALUE,
            overflow = if (singleLineLabel) TextOverflow.Ellipsis else TextOverflow.Clip,
            modifier = Modifier.weight(1f, fill = false).semantics { heading() },
        )
        if (!badgeText.isNullOrBlank()) {
            val badgeShape = RocheShapes.Pill
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier.widthIn(max = SECTION_HEADER_BADGE_MAX_WIDTH)
                        .clip(badgeShape)
                        .background(colors.surfaceElevated)
                        .border(1.dp, colors.border, badgeShape)
                        .padding(horizontal = 6.dp, vertical = 1.dp),
            ) {
                Text(
                    text = badgeText,
                    color = colors.textSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Normal,
                    fontSize = 10.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private val SECTION_HEADER_BADGE_MAX_WIDTH = 150.dp

@Composable
internal fun RocheHairlineDivider(
    modifier: Modifier = Modifier,
    inset: Dp = 0.dp,
) {
    val colors = LocalRocheColors.current
    val insetMod = if (inset > 0.dp) modifier.padding(horizontal = inset) else modifier
    HorizontalDivider(
        color = colors.border.copy(alpha = HAIRLINE_DIVIDER_ALPHA),
        thickness = 0.5.dp,
        modifier = insetMod,
    )
}

private const val HAIRLINE_DIVIDER_ALPHA = 0.65f

@Composable
internal fun RocheSurfaceCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Card
    val borderAlpha = if (colors.isDark) 0.72f else 0.55f
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = colors.surface,
        contentColor = colors.textPrimary,
        shadowElevation = if (colors.isDark) 0.dp else 1.5.dp,
        border = BorderStroke(0.75.dp, colors.border.copy(alpha = borderAlpha)),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) { content() }
    }
}
