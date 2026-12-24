package com.grayvines.roche.ui.ranking

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.TierBadgePill
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

@Composable
internal fun RankSettlementSheetBody(
    session: ActiveRankSessionUiState,
    settlement: RankSettlementSummary,
    onAction: (RankSessionAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val neighbors = settlement.neighbors
    val cleanCollectionTitle =
        remember(settlement.collectionTitle) {
            stripInlineMathDelimiters(settlement.collectionTitle)
        }
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 10.dp)
                .testTag("rank_settlement_card"),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Text(
            text = "PLACEMENT SETTLED · ${cleanCollectionTitle.uppercase()}",
            color = colors.accentVerdigris,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            letterSpacing = 0.8.sp,
        )
        SettlementHeroRow(
            url = settlement.url,
            title = settlement.title,
            subtitle = settlement.subtitle,
            thumbnailUrl = settlement.thumbnailUrl,
        )
        SettlementSummaryCard(
            settlement = settlement,
            cleanCollectionTitle = cleanCollectionTitle,
            roundCount = session.roundIndex,
        )
        if (neighbors.isNotEmpty()) {
            SettlementNeighborsSection(
                collectionTitle = cleanCollectionTitle,
                focusEntryId = settlement.entryId,
                neighbors = neighbors,
            )
        }
        SettlementFooterRow(
            canUndoLast = session.history.isNotEmpty(),
            canKeepRefining = settlement.totalCount >= 2,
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
        Spacer(modifier = Modifier.height(14.dp))
    }
}

@Composable
private fun SettlementHeroRow(
    url: String?,
    title: String,
    subtitle: String,
    thumbnailUrl: String?,
) {
    val colors = LocalRocheColors.current
    val deArrow = rememberDeArrowUi(url, title, thumbnailUrl)
    val cleanTitle =
        remember(deArrow.displayTitle) { stripInlineMathDelimiters(deArrow.displayTitle) }
    val formattedTitle =
        remember(deArrow.displayTitle) { formatInlineMathAnnotated(deArrow.displayTitle) }
    val cleanSubtitle = remember(subtitle) { stripInlineMathDelimiters(subtitle) }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RankCoverThumb(
            thumbnailUrl = deArrow.primaryThumbnailUrl,
            fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
            preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
            fallbackLabel = cleanTitle,
            size = 64.dp,
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = formattedTitle,
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 21.sp,
                lineHeight = 25.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (cleanSubtitle.isNotBlank()) {
                Text(
                    text = cleanSubtitle,
                    color = colors.textSecondary,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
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
        remember(settlement.rank, settlement.totalCount, colors) {
            buildAnnotatedString {
                withStyle(
                    SpanStyle(
                        color = colors.textPrimary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Normal,
                    )
                ) {
                    append("#${settlement.rank}")
                }
                withStyle(
                    SpanStyle(
                        color = colors.textMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                    )
                ) {
                    append(" of ${settlement.totalCount}")
                }
            }
        }
    val subText =
        if (roundCount > 0) {
            val noun = if (roundCount == 1) "round" else "rounds"
            "Settled after $roundCount comparison $noun"
        } else {
            "Placed in $cleanCollectionTitle"
        }
    RocheSurfaceCard {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(text = rankLine)
                Text(text = subText, color = colors.textSecondary, fontSize = 12.5.sp)
            }
            if (settlement.tier != null) {
                TierBadgePill(tier = settlement.tier)
            }
        }
    }
}

@Composable
private fun SettlementNeighborsSection(
    collectionTitle: String,
    focusEntryId: String,
    neighbors: List<RankedCatalogEntry>,
) {
    val colors = LocalRocheColors.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "NEIGHBORS IN ${collectionTitle.uppercase()}",
            color = colors.textMuted,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.8.sp,
            modifier = Modifier.padding(horizontal = 2.dp).semantics { heading() },
        )
        RocheSurfaceCard {
            neighbors.forEachIndexed { idx, row ->
                if (idx > 0) {
                    HorizontalDivider(color = colors.border, thickness = 1.dp)
                }
                SettlementNeighborRow(row = row, isFocus = row.entry.id == focusEntryId)
            }
        }
    }
}

@Composable
private fun SettlementNeighborRow(row: RankedCatalogEntry, isFocus: Boolean) {
    val colors = LocalRocheColors.current
    val deArrow = rememberDeArrowUi(row.entry.url, row.entry.title, row.entry.thumbnailUrl)
    val bg = if (isFocus) colors.accentBlue.copy(alpha = 0.11f) else Color.Transparent
    Row(
        modifier =
            Modifier.fillMaxWidth().background(bg).padding(horizontal = 14.dp, vertical = 11.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "#${row.rank}",
            color = if (isFocus) colors.accentBlue else colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            modifier = Modifier.width(30.dp),
        )
        RankCoverThumb(
            thumbnailUrl = deArrow.primaryThumbnailUrl,
            fallbackLabel = deArrow.displayTitle,
            size = 28.dp,
            fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
            preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
        )
        val formattedRowTitle =
            remember(deArrow.displayTitle) { formatInlineMathAnnotated(deArrow.displayTitle) }
        Text(
            text = formattedRowTitle,
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 13.5.sp,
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
private fun SettlementFooterRow(
    canUndoLast: Boolean,
    canKeepRefining: Boolean,
    onUndoLast: () -> Unit,
    onKeepRefining: () -> Unit,
    onDone: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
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
            onClick = onDone,
            modifier = Modifier.testTag("rank_settlement_done_btn"),
        )
    }
}
