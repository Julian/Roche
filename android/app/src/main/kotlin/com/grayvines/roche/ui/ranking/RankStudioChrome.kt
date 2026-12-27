package com.grayvines.roche.ui.ranking

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.ProvisionalFocusRank
import com.grayvines.roche.ranking.EpRankingEngine
import com.grayvines.roche.ranking.RankBoardState
import com.grayvines.roche.ranking.RankClusterCandidate
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.TierBadgePill
import com.grayvines.roche.ui.components.dashedRoundBorder
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheColors
import com.grayvines.roche.ui.theme.RocheCornerRadius
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

internal val RANK_STUDIO_MAX_CONTENT_WIDTH = 680.dp

@Composable
internal fun RankStudioBackdrop(
    isPriorityScope: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val colors = LocalRocheColors.current
    val baseTop = if (colors.isDark) DARK_BACKDROP_TOP else LIGHT_BACKDROP_TOP
    val baseMid = if (colors.isDark) DARK_BACKDROP_MID else LIGHT_BACKDROP_MID
    val baseBottom = if (colors.isDark) DARK_BACKDROP_BOTTOM else LIGHT_BACKDROP_BOTTOM
    val accentGlow =
        when {
            !colors.isDark -> LIGHT_CENTER_GLOW
            isPriorityScope -> colors.accentVerdigris.copy(alpha = DARK_GLOW_ALPHA)
            else -> colors.accentBlue.copy(alpha = DARK_GLOW_ALPHA)
        }
    val secondaryGlow =
        if (colors.isDark) {
            colors.accentEcru.copy(alpha = DARK_SECONDARY_GLOW_ALPHA)
        } else {
            colors.accentBlue.copy(alpha = LIGHT_SECONDARY_GLOW_ALPHA)
        }
    Box(
        modifier =
            modifier.fillMaxSize().drawBehind {
                drawRect(
                    brush = Brush.verticalGradient(colors = listOf(baseTop, baseMid, baseBottom))
                )
                drawRect(
                    brush =
                        Brush.radialGradient(
                            colors = listOf(accentGlow, Color.Transparent),
                            center = Offset(size.width * 0.5f, size.height * 0.24f),
                            radius = size.maxDimension * 0.62f,
                        )
                )
                drawRect(
                    brush =
                        Brush.radialGradient(
                            colors = listOf(secondaryGlow, Color.Transparent),
                            center = Offset(size.width * 0.85f, size.height * 0.78f),
                            radius = size.maxDimension * 0.55f,
                        )
                )
            },
        content = content,
    )
}

internal fun rankHeaderActionLabel(session: ActiveRankSessionUiState): String =
    if (session.focusEntryId != null && session.roundIndex > 0) "Stop Placing" else "Done"

internal fun rankRoundKickerLabel(session: ActiveRankSessionUiState): String =
    "Round ${session.roundIndex + 1}"

internal fun provisionalRankSummaryText(provisional: ProvisionalFocusRank): String =
    if (provisional.comparedCount < provisional.totalCount) {
        "~#${provisional.rank} of ${provisional.comparedCount} ranked"
    } else {
        "~#${provisional.rank} of ${provisional.totalCount}"
    }

internal fun provisionalRankAccessibilityText(provisional: ProvisionalFocusRank): String {
    val scopePart =
        if (provisional.comparedCount < provisional.totalCount) {
            "${provisional.comparedCount} ranked"
        } else {
            "${provisional.totalCount}"
        }
    val tierPart = provisional.tier?.let { ", Tier $it" }.orEmpty()
    return "Provisional rank about ${provisional.rank} of $scopePart$tierPart"
}

internal fun clusterSizeCountNote(
    comparingCount: Int,
    totalLoadedCount: Int,
    activeSize: Int,
    manualExcludedCount: Int,
): String {
    val denominator =
        maxOf(comparingCount + manualExcludedCount, minOf(activeSize, totalLoadedCount))
    return when {
        comparingCount >= totalLoadedCount -> "$comparingCount items"
        manualExcludedCount > 0 -> "$comparingCount of $denominator ($manualExcludedCount excluded)"
        else -> "$comparingCount of $totalLoadedCount shown"
    }
}

private fun hasVisibleEnrichingEntry(session: ActiveRankSessionUiState): Boolean {
    if (session.enrichingEntryIds.isEmpty()) return false
    if (session.cluster.any { it.entryId in session.enrichingEntryIds }) return true
    val settlement = session.settlement ?: return false
    return settlement.entryId in session.enrichingEntryIds ||
        settlement.neighbors.any { it.entry.id in session.enrichingEntryIds }
}

@Composable
internal fun RankStudioHeader(
    session: ActiveRankSessionUiState,
    provisionalRank: ProvisionalFocusRank?,
    horizontalPad: Dp,
    compactHeader: Boolean,
    applyStatusBarInset: Boolean,
    onDonePlacing: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val insetMod = if (applyStatusBarInset) Modifier.statusBarsPadding() else Modifier
    Surface(
        color = colors.surface.copy(alpha = if (colors.isDark) 0.90f else 0.94f),
        shadowElevation = if (colors.isDark) 2.dp else 3.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .then(insetMod)
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
                    )
        ) {
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                RankStudioHeaderRow(
                    session = session,
                    provisionalRank = provisionalRank,
                    horizontalPad = horizontalPad,
                    compactHeader = compactHeader,
                    onDonePlacing = onDonePlacing,
                )
            }
            HorizontalDivider(color = colors.border.copy(alpha = 0.85f), thickness = 1.dp)
        }
    }
}

@Composable
private fun RankStudioHeaderRow(
    session: ActiveRankSessionUiState,
    provisionalRank: ProvisionalFocusRank?,
    horizontalPad: Dp,
    compactHeader: Boolean,
    onDonePlacing: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val topPad = if (compactHeader) 10.dp else 14.dp
    val bottomPad = if (compactHeader) 8.dp else 12.dp
    Row(
        modifier =
            Modifier.widthIn(max = RANK_STUDIO_MAX_CONTENT_WIDTH)
                .fillMaxWidth()
                .padding(
                    start = horizontalPad,
                    end = horizontalPad,
                    top = topPad,
                    bottom = bottomPad,
                ),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        RankHeaderHeadingColumn(
            session = session,
            provisionalRank = provisionalRank,
            compactHeader = compactHeader,
            modifier = Modifier.weight(1f),
        )
        RankDoneActionPill(
            label = rankHeaderActionLabel(session),
            emphasized = session.focusEntryId != null && session.roundIndex > 0,
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                onDonePlacing()
            },
        )
    }
}

@Composable
private fun RankHeaderHeadingColumn(
    session: ActiveRankSessionUiState,
    provisionalRank: ProvisionalFocusRank?,
    compactHeader: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val heading =
        if (session.scopeCollectionId != null) {
            "Order next up to later"
        } else {
            "Order best to worst"
        }
    val isVisibleEnriching =
        remember(session.cluster, session.settlement, session.enrichingEntryIds) {
            hasVisibleEnrichingEntry(session)
        }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ClusterRankKickerRow(session = session, isEnriching = isVisibleEnriching)
        Text(
            text = heading,
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = if (compactHeader) 19.sp else 22.sp,
            lineHeight = if (compactHeader) 24.sp else 27.sp,
            fontWeight = FontWeight.Normal,
            modifier = Modifier.semantics { heading() },
        )
        if (provisionalRank != null) {
            ProvisionalRankBadgeRow(provisional = provisionalRank)
        }
    }
}

@Composable
private fun RankDoneActionPill(
    label: String,
    emphasized: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Pill
    val bg = if (emphasized) colors.accentBlue.copy(alpha = 0.14f) else colors.surfaceElevated
    val border = if (emphasized) colors.accentBlue.copy(alpha = 0.5f) else colors.border
    val textColor = if (emphasized) colors.accentBlue else colors.textPrimary
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.minimumInteractiveComponentSize()
                .clip(shape)
                .clickable(role = Role.Button, onClick = onClick)
                .testTag("rank_done_placing_btn"),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.clip(shape)
                    .background(bg)
                    .border(1.dp, border, shape)
                    .padding(horizontal = 13.dp, vertical = 7.dp),
        ) {
            Text(
                text = label,
                color = textColor,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun RankEnrichingPill() {
    val colors = LocalRocheColors.current
    Row(
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier =
            Modifier.clip(RocheShapes.Pill)
                .background(colors.accentBlue.copy(alpha = 0.12f))
                .border(1.dp, colors.accentBlue.copy(alpha = 0.35f), RocheShapes.Pill)
                .padding(horizontal = 7.dp, vertical = 2.dp)
                .semantics(mergeDescendants = true) {}
                .testTag("rank_enriching_pill"),
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(9.dp),
            strokeWidth = 1.4.dp,
            color = colors.accentBlue,
        )
        Text(
            text = "Fetching details…",
            color = colors.accentBlue,
            fontFamily = FontFamily.Monospace,
            fontSize = 9.5.sp,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun ProvisionalRankBadgeRow(provisional: ProvisionalFocusRank) {
    val colors = LocalRocheColors.current
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.semantics(mergeDescendants = true) {}.testTag("rank_provisional_badge"),
    ) {
        Text(
            text = provisionalRankSummaryText(provisional),
            color = colors.textSecondary,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
        )
        if (provisional.tier != null) {
            TierBadgePill(tier = provisional.tier)
        }
    }
}

@Composable
private fun ClusterRankKickerRow(
    session: ActiveRankSessionUiState,
    isEnriching: Boolean,
) {
    val colors = LocalRocheColors.current
    val cleanTitle =
        remember(session.collectionTitle) { stripInlineMathDelimiters(session.collectionTitle) }
    val kicker =
        if (session.scopeCollectionId != null) {
            "PRIORITIZE · ${cleanTitle.uppercase()}"
        } else {
            cleanTitle.uppercase()
        }
    val roundLabel = rankRoundKickerLabel(session)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = kicker,
            color = colors.accentVerdigris,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.85.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Box(
            modifier =
                Modifier.clip(RocheShapes.Pill)
                    .background(colors.surfaceElevated)
                    .border(1.dp, colors.border.copy(alpha = 0.8f), RocheShapes.Pill)
                    .padding(horizontal = 7.dp, vertical = 2.dp)
        ) {
            Text(
                text = roundLabel,
                color = colors.textSecondary,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
            )
        }
        if (isEnriching) {
            RankEnrichingPill()
        }
    }
}

@Composable
internal fun ClusterSizeSelectorRow(
    activeSize: Int,
    maxSelectableK: Int,
    board: RankBoardState,
    onSelectSize: (Int) -> Unit,
) {
    val colors = LocalRocheColors.current
    val haptic = LocalHapticFeedback.current
    val countNote =
        clusterSizeCountNote(
            comparingCount = board.size,
            totalLoadedCount = board.totalCandidateCount,
            activeSize = activeSize,
            manualExcludedCount = board.manuallyExcludedIds.size,
        )
    FlowRow(
        modifier = Modifier.fillMaxWidth().testTag("rank_size_selector"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "COMPARE",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.8.sp,
            )
            ClusterSizeTrackRow(
                maxSelectableK = maxSelectableK,
                activeSize = activeSize,
                onSelectSize = { k ->
                    haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                    onSelectSize(k)
                },
            )
        }
        Text(
            text = countNote,
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ClusterSizeTrackRow(
    maxSelectableK: Int,
    activeSize: Int,
    onSelectSize: (Int) -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        modifier =
            Modifier.drawBehind {
                    val trackHeightPx = SIZE_TRACK_VISUAL_HEIGHT_DP.toPx()
                    val topY = (size.height - trackHeightPx) / 2f
                    val radiusPx = RocheCornerRadius.Control.toPx()
                    val corner = CornerRadius(radiusPx, radiusPx)
                    drawRoundRect(
                        color = colors.background,
                        topLeft = Offset(0f, topY),
                        size = Size(size.width, trackHeightPx),
                        cornerRadius = corner,
                    )
                    drawRoundRect(
                        color = colors.border,
                        topLeft = Offset(0f, topY),
                        size = Size(size.width, trackHeightPx),
                        cornerRadius = corner,
                        style = Stroke(width = 0.75.dp.toPx()),
                    )
                }
                .padding(horizontal = 3.dp),
    ) {
        for (k in EpRankingEngine.MIN_K..maxSelectableK) {
            ClusterSizeOptionPill(
                sizeOption = k,
                isActive = k == activeSize,
                onClick = { onSelectSize(k) },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ClusterSizeOptionPill(
    sizeOption: Int,
    isActive: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Small
    val bg by
        animateColorAsState(
            targetValue = if (isActive) colors.accentBlueFilled else Color.Transparent,
            animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
            label = "rank_size_pill_bg",
        )
    val fg = if (isActive) Color.White else colors.textSecondary
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.widthIn(min = SIZE_PILL_TOUCH_WIDTH_DP)
                .heightIn(min = SIZE_PILL_TOUCH_HEIGHT_DP)
                .clickable(role = Role.RadioButton, onClick = onClick)
                .semantics {
                    selected = isActive
                    contentDescription = "Compare $sizeOption items"
                }
                .testTag("rank_size_$sizeOption"),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.widthIn(min = SIZE_PILL_VISUAL_WIDTH_DP)
                    .heightIn(min = SIZE_PILL_VISUAL_HEIGHT_DP)
                    .clip(shape)
                    .background(bg)
                    .padding(horizontal = 8.dp, vertical = 5.dp),
        ) {
            Text(
                text = sizeOption.toString(),
                color = fg,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

@Composable
internal fun ClusterRankHint(
    canExclude: Boolean,
    isHeroDuel: Boolean,
    allowDirectCardDrag: Boolean = true,
) {
    val colors = LocalRocheColors.current
    val hintText =
        when {
            isHeroDuel -> "Tap a card to put it #1, drag to reorder, or tap = Tie."
            !allowDirectCardDrag && canExclude ->
                "Drag the grip handle or long-press a card to reorder, or tap × to exclude."
            !allowDirectCardDrag ->
                "Drag the grip handle or long-press a card to reorder — drop onto a card to tie."
            canExclude ->
                "Drag cards to reorder — drop onto another card to tie, or tap × to exclude."
            else -> "Drag cards to reorder — drop onto another card to tie."
        }
    Text(
        text = hintText,
        color = colors.textMuted,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    )
}

@Composable
internal fun RankInlineNoticeBanner(
    message: String,
    horizontalPad: Dp,
    onDismiss: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Box(
        modifier =
            Modifier.fillMaxWidth()
                .background(colors.accentEcru.copy(alpha = if (colors.isDark) 0.14f else 0.14f))
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .clickable(
                    role = Role.Button,
                    onClickLabel = "Dismiss notice",
                    onClick = onDismiss,
                )
                .semantics { liveRegion = LiveRegionMode.Polite }
                .testTag("rank_inline_notice"),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier =
                Modifier.widthIn(max = RANK_STUDIO_MAX_CONTENT_WIDTH)
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .padding(horizontal = horizontalPad, vertical = 9.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = message,
                color = colors.textPrimary,
                fontSize = 12.5.sp,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "OK",
                color = colors.accentBlue,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

@Composable
internal fun RankStudioBottomDock(
    board: RankBoardState,
    canUndo: Boolean,
    isSubmitting: Boolean,
    expectedRoundIndex: Int,
    horizontalPad: Dp,
    applyNavBarInset: Boolean,
    onToggleTieAll: () -> Unit,
    onAction: (RankSessionAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val haptic = LocalHapticFeedback.current
    val navMod = if (applyNavBarInset) Modifier.navigationBarsPadding() else Modifier
    Surface(
        color = colors.surface,
        shadowElevation = if (colors.isDark) 6.dp else 8.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .then(navMod)
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
                    )
        ) {
            HorizontalDivider(color = colors.border, thickness = 1.dp)
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                RankStudioBottomDockRow(
                    board = board,
                    canUndo = canUndo,
                    isSubmitting = isSubmitting,
                    expectedRoundIndex = expectedRoundIndex,
                    horizontalPad = horizontalPad,
                    onToggleTieAll = {
                        haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                        onToggleTieAll()
                    },
                    onAction = { action ->
                        haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                        onAction(action)
                    },
                )
            }
        }
    }
}

@Composable
private fun RankStudioBottomDockRow(
    board: RankBoardState,
    canUndo: Boolean,
    isSubmitting: Boolean,
    expectedRoundIndex: Int,
    horizontalPad: Dp,
    onToggleTieAll: () -> Unit,
    onAction: (RankSessionAction) -> Unit,
) {
    FlowRow(
        modifier =
            Modifier.widthIn(max = RANK_STUDIO_MAX_CONTENT_WIDTH)
                .fillMaxWidth()
                .padding(
                    start = horizontalPad,
                    end = horizontalPad,
                    top = 10.dp,
                    bottom = 12.dp,
                ),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        RankDockSecondaryActions(
            board = board,
            canUndo = canUndo,
            isSubmitting = isSubmitting,
            onToggleTieAll = onToggleTieAll,
            onAction = onAction,
        )
        HeaderActionButton(
            label = if (isSubmitting) "Saving…" else "Submit",
            style = RocheButtonStyle.PRIMARY,
            horizontalPadding = 20.dp,
            enabled = !isSubmitting,
            onClick = {
                onAction(
                    RankSessionAction.SubmitCluster(
                        ordering = board.toOrderingGroups(),
                        excludedEntryIds = board.manuallyExcludedIds,
                        expectedRoundIndex = expectedRoundIndex,
                    )
                )
            },
            modifier = Modifier.testTag("rank_submit_btn"),
        )
    }
}

@Composable
private fun RankDockSecondaryActions(
    board: RankBoardState,
    canUndo: Boolean,
    isSubmitting: Boolean,
    onToggleTieAll: () -> Unit,
    onAction: (RankSessionAction) -> Unit,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RankTieAllButton(active = board.isAllTied, onClick = onToggleTieAll)
        if (canUndo) {
            HeaderActionButton(
                label = "Undo",
                horizontalPadding = 11.dp,
                enabled = !isSubmitting,
                onClick = { onAction(RankSessionAction.UndoLastRound) },
                modifier = Modifier.testTag("rank_undo_btn"),
            )
        }
        HeaderActionButton(
            label = "Skip",
            horizontalPadding = 11.dp,
            enabled = !isSubmitting,
            onClick = {
                onAction(
                    RankSessionAction.SkipCluster(
                        activeEntryIds = board.rows().map { it.candidate.entryId },
                        manualExcludedIds = board.manuallyExcludedIds,
                    )
                )
            },
            modifier = Modifier.testTag("rank_skip_btn"),
        )
    }
}

private data class RankTieAllStyle(
    val bg: Color,
    val border: Color,
    val textColor: Color,
    val fontWeight: FontWeight,
    val contentDesc: String,
    val stateDesc: String,
)

private fun resolveRankTieAllStyle(colors: RocheColors, active: Boolean): RankTieAllStyle =
    if (active) {
        RankTieAllStyle(
            bg = colors.accentEcru.copy(alpha = TIE_ACTIVE_BG_ALPHA),
            border = colors.accentEcru.copy(alpha = TIE_ACTIVE_BORDER_ALPHA),
            textColor = colors.accentEcru,
            fontWeight = FontWeight.SemiBold,
            contentDesc = "Untie all items",
            stateDesc = "Active",
        )
    } else {
        RankTieAllStyle(
            bg = colors.surfaceElevated,
            border = colors.controlOutline,
            textColor = colors.textPrimary,
            fontWeight = FontWeight.Medium,
            contentDesc = "Tie all items",
            stateDesc = "Off",
        )
    }

@Composable
private fun RankTieAllButton(active: Boolean, onClick: () -> Unit) {
    val style = resolveRankTieAllStyle(LocalRocheColors.current, active)
    val shape = RocheShapes.Control
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.minimumInteractiveComponentSize()
                .clip(shape)
                .clickable(role = Role.Button, onClick = onClick)
                .semantics {
                    selected = active
                    contentDescription = style.contentDesc
                    stateDescription = style.stateDesc
                }
                .testTag("rank_tie_all_btn"),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.heightIn(min = 36.dp)
                    .clip(shape)
                    .background(style.bg)
                    .border(1.dp, style.border, shape)
                    .padding(horizontal = 11.dp, vertical = 8.dp),
        ) {
            Text(
                text = "= Tie",
                color = style.textColor,
                fontSize = 12.5.sp,
                fontWeight = style.fontWeight,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

@Composable
internal fun ExcludedCandidatesTray(
    excluded: List<RankClusterCandidate>,
    manualExcludedIds: Set<String>,
    onRestore: (String) -> Unit,
    onRestoreAll: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val haptic = LocalHapticFeedback.current
    val shape = RocheShapes.Card
    val manualCount = excluded.count { it.entryId in manualExcludedIds }
    val headingText =
        when {
            manualCount == 0 -> "SET ASIDE AT THIS SIZE (${excluded.size})"
            manualCount == excluded.size -> "EXCLUDED FROM COMPARISON (${excluded.size})"
            else -> "LEFT OUT OF COMPARISON (${excluded.size})"
        }
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .clip(shape)
                .background(colors.surface.copy(alpha = 0.72f))
                .dashedRoundBorder(colors.border, RocheCornerRadius.Card)
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .testTag("rank_excluded_tray"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ExcludedTrayHeader(
            headingText = headingText,
            showRestoreAll = excluded.size > 1,
            onRestoreAll = {
                haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                onRestoreAll()
            },
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            for (candidate in excluded) {
                ExcludedCandidateChip(
                    candidate = candidate,
                    isManualExcluded = candidate.entryId in manualExcludedIds,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                        onRestore(candidate.entryId)
                    },
                )
            }
        }
    }
}

@Composable
private fun ExcludedTrayHeader(
    headingText: String,
    showRestoreAll: Boolean,
    onRestoreAll: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = headingText,
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            letterSpacing = 0.7.sp,
        )
        if (showRestoreAll) {
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier.minimumInteractiveComponentSize()
                        .clip(RocheShapes.Small)
                        .clickable(role = Role.Button, onClick = onRestoreAll)
                        .testTag("rank_restore_all_btn"),
            ) {
                Text(
                    text = "Restore all",
                    color = colors.accentBlue,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun ExcludedCandidateChip(
    candidate: RankClusterCandidate,
    isManualExcluded: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val chipShape = RocheShapes.Control
    val borderMod =
        if (isManualExcluded) {
            Modifier.dashedRoundBorder(
                colors.accentEcru.copy(alpha = 0.65f),
                RocheCornerRadius.Control,
            )
        } else {
            Modifier.border(1.dp, colors.border, chipShape)
        }
    val deArrow = rememberDeArrowUi(candidate.url, candidate.title, null)
    val cleanTitle =
        remember(deArrow.displayTitle) { stripInlineMathDelimiters(deArrow.displayTitle) }
    val formattedTitle =
        remember(deArrow.displayTitle) { formatInlineMathAnnotated(deArrow.displayTitle) }
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.minimumInteractiveComponentSize()
                .clip(chipShape)
                .clickable(role = Role.Button, onClick = onClick)
                .semantics { contentDescription = "Restore $cleanTitle" }
                .testTag("rank_restore_${candidate.entryId}"),
    ) {
        Row(
            modifier =
                Modifier.heightIn(min = 34.dp)
                    .clip(chipShape)
                    .background(colors.surfaceElevated)
                    .then(borderMod)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "+",
                color = colors.accentBlue,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.clearAndSetSemantics {},
            )
            Text(
                text = formattedTitle,
                color = colors.textPrimary,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

internal fun elevatedCardSurfaceColor(colors: RocheColors, isFocused: Boolean): Color =
    when {
        isFocused && colors.isDark -> DARK_FOCUSED_CARD_SURFACE
        isFocused -> LIGHT_FOCUSED_CARD_SURFACE
        colors.isDark -> DARK_CARD_SURFACE
        else -> LIGHT_CARD_SURFACE
    }

internal fun elevatedCardSurfaceBrush(colors: RocheColors, isFocused: Boolean): Brush =
    when {
        isFocused && colors.isDark ->
            Brush.verticalGradient(listOf(DARK_FOCUSED_CARD_TOP, DARK_FOCUSED_CARD_SURFACE))
        isFocused ->
            Brush.verticalGradient(listOf(LIGHT_FOCUSED_CARD_SURFACE, LIGHT_FOCUSED_CARD_BOTTOM))
        colors.isDark -> Brush.verticalGradient(listOf(DARK_CARD_TOP, DARK_CARD_SURFACE))
        else -> Brush.verticalGradient(listOf(LIGHT_CARD_SURFACE, LIGHT_CARD_BOTTOM))
    }

private const val TIE_ACTIVE_BG_ALPHA = 0.18f
private const val TIE_ACTIVE_BORDER_ALPHA = 0.7f
private const val DARK_GLOW_ALPHA = 0.12f
private const val DARK_SECONDARY_GLOW_ALPHA = 0.055f
private const val LIGHT_SECONDARY_GLOW_ALPHA = 0.045f
private val DARK_BACKDROP_TOP = Color(0xFF0A0A09)
private val DARK_BACKDROP_MID = Color(0xFF131210)
private val DARK_BACKDROP_BOTTOM = Color(0xFF0D0C0B)
private val LIGHT_BACKDROP_TOP = Color(0xFFE5DDD0)
private val LIGHT_BACKDROP_MID = Color(0xFFECE5DA)
private val LIGHT_BACKDROP_BOTTOM = Color(0xFFE1D8CA)
private val LIGHT_CENTER_GLOW = Color(0xFFF6F1E9).copy(alpha = 0.42f)
private val DARK_FOCUSED_CARD_TOP = Color(0xFF252E37)
private val DARK_FOCUSED_CARD_SURFACE = Color(0xFF1E242B)
private val LIGHT_FOCUSED_CARD_SURFACE = Color(0xFFF7FAFC)
private val LIGHT_FOCUSED_CARD_BOTTOM = Color(0xFFF0F5F9)
private val DARK_CARD_TOP = Color(0xFF262521)
private val DARK_CARD_SURFACE = Color(0xFF1F1E1A)
private val LIGHT_CARD_SURFACE = Color(0xFFFCFBF8)
private val LIGHT_CARD_BOTTOM = Color(0xFFF7F4EE)
private val SIZE_TRACK_VISUAL_HEIGHT_DP = 38.dp
private val SIZE_PILL_TOUCH_WIDTH_DP = 44.dp
private val SIZE_PILL_TOUCH_HEIGHT_DP = 48.dp
private val SIZE_PILL_VISUAL_WIDTH_DP = 36.dp
private val SIZE_PILL_VISUAL_HEIGHT_DP = 32.dp
