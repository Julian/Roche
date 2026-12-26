package com.grayvines.roche.ui.boards

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.ui.components.RocheMetaPill
import com.grayvines.roche.ui.components.RocheMetaPillLabel
import com.grayvines.roche.ui.components.RocheTappablePill
import com.grayvines.roche.ui.components.SiteFaviconBadge
import com.grayvines.roche.ui.theme.LocalRocheColors

@Composable
internal fun BoardFeedBadgePill(
    item: BoardItemView,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val feedLabel =
        item.linkedFeedTitle?.let(::stripInlineMathDelimiters)?.trim()?.takeIf { it.isNotEmpty() }
            ?: "In Feed"
    RocheMetaPill(
        textColor = colors.accentBlue,
        modifier = modifier,
    ) {
        SiteFaviconBadge(
            faviconCandidates = item.linkedFeedFaviconCandidates,
            domain = item.displayDomain,
            title = feedLabel,
            feedType = item.linkedFeedType,
            size = 13.dp,
        )
        RocheMetaPillLabel(text = feedLabel, textColor = colors.accentBlue)
    }
}

@Composable
internal fun BoardFinishedBadgePill(modifier: Modifier = Modifier) {
    RocheMetaPill(
        text = "✓ Finished",
        textColor = LocalRocheColors.current.accentVerdigris,
        modifier = modifier,
    )
}

@Composable
internal fun BoardQueueTogglePill(
    isInQueue: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = LocalRocheColors.current
    val alpha = if (enabled) 1f else 0.45f
    val bg = if (isInQueue) colors.accentBlue.copy(alpha = 0.16f * alpha) else Color.Transparent
    val rawBorder = if (isInQueue) colors.accentBlue.copy(alpha = 0.5f) else colors.border
    val border = if (enabled) rawBorder else rawBorder.copy(alpha = rawBorder.alpha * alpha)
    val fg = (if (isInQueue) colors.accentBlue else colors.textSecondary).copy(alpha = alpha)
    RocheTappablePill(
        onClick = onClick,
        backgroundColor = bg,
        borderColor = border,
        enabled = enabled,
        contentDescription = if (isInQueue) "Remove from Queue" else "Add to Queue",
        modifier = modifier,
    ) {
        Text(
            text = if (isInQueue) "✓ Queue" else "+ Queue",
            color = fg,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}
