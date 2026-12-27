package com.grayvines.roche.ui.ranking

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.RankSettlementSummary
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ranking.EpRankingEngine
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheVerticalRevealVisibility
import com.grayvines.roche.ui.components.TierBadgePill
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.components.rememberLastNonNull
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

@Composable
internal fun RankSettlementSheetBody(
    session: ActiveRankSessionUiState,
    settlement: RankSettlementSummary,
    onAction: (RankSessionAction) -> Unit,
) {
    val cleanCollectionTitle =
        remember(settlement.collectionTitle) {
            stripInlineMathDelimiters(settlement.collectionTitle)
        }
    Column(modifier = Modifier.fillMaxSize().testTag("rank_settlement_card")) {
        SettlementScrollStage(
            session = session,
            settlement = settlement,
            cleanCollectionTitle = cleanCollectionTitle,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
        SettlementInlineNoticeSlot(
            session = session,
            onDismiss = { onAction(RankSessionAction.DismissInlineNotice) },
        )
        SettlementBottomDock(
            canUndoLast = session.history.isNotEmpty(),
            canKeepRefining =
                settlement.totalCount >= 2 &&
                    session.roundIndex < EpRankingEngine.MAX_FOCUSED_CUSTOM_ROUNDS,
            onUndoLast = { onAction(RankSessionAction.UndoLastRound) },
            onKeepRefining = {
                if (session.focusEntryId != null) {
                    onAction(RankSessionAction.KeepRefining)
                } else {
                    onAction(RankSessionAction.StartSession(session.collectionIdOrSlug, null))
                }
            },
            onDone = { onAction(RankSessionAction.Close) },
        )
    }
}

@Composable
private fun SettlementInlineNoticeSlot(
    session: ActiveRankSessionUiState,
    onDismiss: () -> Unit,
) {
    val visibleNotice = session.inlineNotice?.takeIf { it.isNotBlank() }
    val retainedNotice = rememberLastNonNull(visibleNotice)
    RocheVerticalRevealVisibility(visible = visibleNotice != null, edge = Alignment.Bottom) {
        val message = visibleNotice ?: retainedNotice
        if (message != null) {
            key(session.inlineNoticeSequence) {
                RankInlineNoticeBanner(
                    message = message,
                    horizontalPad = 20.dp,
                    onDismiss = onDismiss,
                )
            }
        }
    }
}

@Composable
private fun SettlementScrollStage(
    session: ActiveRankSessionUiState,
    settlement: RankSettlementSummary,
    cleanCollectionTitle: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val neighbors = settlement.neighbors
    BoxWithConstraints(modifier = modifier) {
        val minStageHeight = maxHeight
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier =
                Modifier.fillMaxSize()
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
                    )
                    .verticalScroll(rememberScrollState()),
        ) {
            Column(
                modifier =
                    Modifier.widthIn(max = RANK_STUDIO_MAX_CONTENT_WIDTH)
                        .fillMaxWidth()
                        .heightIn(min = minStageHeight)
                        .statusBarsPadding()
                        .padding(horizontal = 20.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
            ) {
                Text(
                    text = "PLACEMENT SETTLED · ${cleanCollectionTitle.uppercase()}",
                    color = colors.accentVerdigris,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.9.sp,
                    modifier = Modifier.semantics { heading() },
                )
                SettlementHeroRow(
                    url = settlement.url,
                    title = settlement.title,
                    subtitle = settlement.subtitle,
                    thumbnailUrl = settlement.thumbnailUrl,
                    kind = settlement.kind,
                    isEnriching = settlement.entryId in session.enrichingEntryIds,
                )
                SettlementSummaryCard(
                    settlement = settlement,
                    cleanCollectionTitle = cleanCollectionTitle,
                    roundCount = session.roundIndex,
                )
                if (settlement.isCompared && neighbors.isNotEmpty()) {
                    SettlementNeighborsSection(
                        collectionTitle = cleanCollectionTitle,
                        focusEntryId = settlement.entryId,
                        neighbors = neighbors,
                        enrichingEntryIds = session.enrichingEntryIds,
                    )
                }
            }
        }
    }
}

@Composable
private fun SettlementHeroRow(
    url: String?,
    title: String,
    subtitle: String,
    thumbnailUrl: String?,
    kind: EntryKind,
    isEnriching: Boolean,
) {
    val deArrow = rememberDeArrowUi(url, title, thumbnailUrl)
    val cleanTitle =
        remember(deArrow.displayTitle) { stripInlineMathDelimiters(deArrow.displayTitle) }
    val cleanSubtitle = remember(subtitle) { stripInlineMathDelimiters(subtitle) }
    val artDims =
        remember(kind) {
            resolveRankArtworkDimensions(
                kind = kind,
                density = RankCardDensity.SHOWCASE,
                isCompactTied = false,
            )
        }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RankCoverArtwork(
            thumbnailUrl = deArrow.primaryThumbnailUrl,
            fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
            preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
            kind = kind,
            fallbackLabel = cleanTitle,
            width = artDims.width,
            height = artDims.height,
            shape = artDims.shape,
            alignment = artDims.alignment,
            isEnriching = isEnriching,
        )
        SettlementHeroCopy(
            kind = kind,
            displayTitle = deArrow.displayTitle,
            cleanSubtitle = cleanSubtitle,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun SettlementHeroCopy(
    kind: EntryKind,
    displayTitle: String,
    cleanSubtitle: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val formattedTitle = remember(displayTitle) { formatInlineMathAnnotated(displayTitle) }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = kind.displayLabel.uppercase(),
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            letterSpacing = 0.8.sp,
        )
        Text(
            text = formattedTitle,
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 23.sp,
            lineHeight = 28.sp,
            fontWeight = FontWeight.Normal,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (cleanSubtitle.isNotBlank()) {
            Text(
                text = cleanSubtitle,
                color = colors.textSecondary,
                fontSize = 13.5.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SettlementSummaryCard(
    settlement: RankSettlementSummary,
    cleanCollectionTitle: String,
    roundCount: Int,
) {
    val colors = LocalRocheColors.current
    val rankLine =
        remember(
            settlement.isCompared,
            settlement.rank,
            settlement.comparedCount,
            settlement.totalCount,
            colors,
        ) {
            buildSettlementRankLine(
                settlement = settlement,
                primaryColor = colors.textPrimary,
                mutedColor = colors.textMuted,
            )
        }
    val subText =
        if (!settlement.isCompared || roundCount <= 0) {
            "Placed in $cleanCollectionTitle"
        } else {
            val noun = if (roundCount == 1) "round" else "rounds"
            "Settled after $roundCount comparison $noun"
        }
    val shape = RocheShapes.Card
    Box(
        modifier =
            Modifier.fillMaxWidth()
                .shadow(
                    elevation = 5.dp,
                    shape = shape,
                    ambientColor = Color.Black.copy(alpha = if (colors.isDark) 0.4f else 0.14f),
                    spotColor = Color.Black.copy(alpha = if (colors.isDark) 0.5f else 0.18f),
                )
                .clip(shape)
                .background(elevatedCardSurfaceBrush(colors, isFocused = false))
                .border(1.dp, colors.border, shape)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(18.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(text = rankLine)
                Text(text = subText, color = colors.textSecondary, fontSize = 13.sp)
            }
            if (settlement.isCompared && settlement.tier != null) {
                TierBadgePill(tier = settlement.tier)
            }
        }
    }
}

private fun buildSettlementRankLine(
    settlement: RankSettlementSummary,
    primaryColor: Color,
    mutedColor: Color,
) = buildAnnotatedString {
    val primaryStyle =
        SpanStyle(
            color = primaryColor,
            fontFamily = FontFamily.Monospace,
            fontSize = SETTLEMENT_RANK_FONT_SIZE,
            fontWeight = FontWeight.Medium,
        )
    if (!settlement.isCompared) {
        withStyle(primaryStyle) { append("Unranked") }
    } else {
        withStyle(primaryStyle) { append("#${settlement.rank}") }
        withStyle(
            SpanStyle(
                color = mutedColor,
                fontFamily = FontFamily.Monospace,
                fontSize = SETTLEMENT_TOTAL_FONT_SIZE,
            )
        ) {
            val scopeSuffix =
                if (settlement.comparedCount < settlement.totalCount) {
                    " of ${settlement.comparedCount} ranked"
                } else {
                    " of ${settlement.totalCount}"
                }
            append(scopeSuffix)
        }
    }
}

@Composable
private fun SettlementNeighborsSection(
    collectionTitle: String,
    focusEntryId: String,
    neighbors: List<RankedCatalogEntry>,
    enrichingEntryIds: Set<String>,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Card
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "NEIGHBORS IN ${collectionTitle.uppercase()}",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.85.sp,
            modifier = Modifier.padding(horizontal = 2.dp).semantics { heading() },
        )
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .shadow(
                        elevation = 4.dp,
                        shape = shape,
                        ambientColor = Color.Black.copy(alpha = if (colors.isDark) 0.4f else 0.14f),
                        spotColor = Color.Black.copy(alpha = if (colors.isDark) 0.5f else 0.18f),
                    )
                    .clip(shape)
                    .background(elevatedCardSurfaceBrush(colors, isFocused = false))
                    .border(1.dp, colors.border, shape)
        ) {
            neighbors.forEachIndexed { idx, row ->
                if (idx > 0) {
                    HorizontalDivider(color = colors.border, thickness = 1.dp)
                }
                SettlementNeighborRow(
                    row = row,
                    isFocus = row.entry.id == focusEntryId,
                    isEnriching = row.entry.id in enrichingEntryIds,
                )
            }
        }
    }
}

@Composable
private fun SettlementNeighborRow(
    row: RankedCatalogEntry,
    isFocus: Boolean,
    isEnriching: Boolean,
) {
    val colors = LocalRocheColors.current
    val deArrow = rememberDeArrowUi(row.entry.url, row.entry.title, row.entry.thumbnailUrl)
    val bg = if (isFocus) colors.accentBlue.copy(alpha = 0.12f) else Color.Transparent
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .background(bg)
                .semantics(mergeDescendants = true) {}
                .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "#${row.rank}",
            color = if (isFocus) colors.accentBlue else colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            fontWeight = if (isFocus) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.widthIn(min = 32.dp),
        )
        RankCoverThumb(
            thumbnailUrl = deArrow.primaryThumbnailUrl,
            fallbackLabel = deArrow.displayTitle,
            size = 34.dp,
            kind = row.entry.kind,
            isEnriching = isEnriching,
            fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
            preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
        )
        val formattedRowTitle =
            remember(deArrow.displayTitle) { formatInlineMathAnnotated(deArrow.displayTitle) }
        Text(
            text = formattedRowTitle,
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 14.sp,
            fontWeight = FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (row.tier != null) {
            TierBadgePill(tier = row.tier)
        }
    }
}

@Composable
private fun SettlementBottomDock(
    canUndoLast: Boolean,
    canKeepRefining: Boolean,
    onUndoLast: () -> Unit,
    onKeepRefining: () -> Unit,
    onDone: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val haptic = LocalHapticFeedback.current
    Surface(
        color = colors.surface,
        shadowElevation = if (colors.isDark) 6.dp else 8.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .navigationBarsPadding()
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
                    )
        ) {
            HorizontalDivider(color = colors.border, thickness = 1.dp)
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                SettlementBottomDockActions(
                    canUndoLast = canUndoLast,
                    canKeepRefining = canKeepRefining,
                    onUndoLast = {
                        haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                        onUndoLast()
                    },
                    onKeepRefining = {
                        haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                        onKeepRefining()
                    },
                    onDone = {
                        haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                        onDone()
                    },
                )
            }
        }
    }
}

@Composable
private fun SettlementBottomDockActions(
    canUndoLast: Boolean,
    canKeepRefining: Boolean,
    onUndoLast: () -> Unit,
    onKeepRefining: () -> Unit,
    onDone: () -> Unit,
) {
    FlowRow(
        modifier =
            Modifier.widthIn(max = RANK_STUDIO_MAX_CONTENT_WIDTH)
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        if (canUndoLast) {
            HeaderActionButton(
                label = "Undo",
                onClick = onUndoLast,
                modifier = Modifier.testTag("rank_settlement_undo_btn"),
            )
        }
        if (canKeepRefining) {
            HeaderActionButton(
                label = "Keep Refining",
                onClick = onKeepRefining,
                modifier = Modifier.testTag("rank_keep_comparing_btn"),
            )
        }
        HeaderActionButton(
            label = "Done",
            style = RocheButtonStyle.PRIMARY,
            horizontalPadding = 20.dp,
            onClick = onDone,
            modifier = Modifier.testTag("rank_settlement_done_btn"),
        )
    }
}

private val SETTLEMENT_RANK_FONT_SIZE = 26.sp
private val SETTLEMENT_TOTAL_FONT_SIZE = 13.5.sp
