package com.grayvines.roche.ui.inbox

import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.theme.RocheColors
import kotlin.math.roundToInt

/** Prior pseudo-count preventing brand-new 1/1 or 2/2 feeds from lighting up immediately. */
internal const val AFFINITY_PRIOR_WEIGHT = 3f

/** Minimum smoothed score before any visual hint appears. */
internal const val AFFINITY_MIN_SCORE = 0.45f

/** Smoothed score where subtle visual intensity reaches its peak (1.0). */
internal const val AFFINITY_MAX_SCORE = 0.85f

/** Smoothed score threshold for crisper feed label typography (intensity 0.35). */
internal const val AFFINITY_WARM_SCORE = 0.59f

/** Smoothed score threshold for warm accent feed label and unread dot tinting (intensity 0.65). */
internal const val AFFINITY_HIGH_SCORE = 0.71f

private const val PERCENT_SCALE = 100f
private const val PERCENT_MAX = 100
private const val AFFINITY_WASH_BASE_ALPHA = 0.025f
private const val AFFINITY_WASH_RANGE_ALPHA = 0.035f
private const val AFFINITY_BAR_BASE_ALPHA = 0.24f
private const val AFFINITY_BAR_RANGE_ALPHA = 0.52f
private const val AFFINITY_BORDER_BASE_MIX = 0.22f
private const val AFFINITY_BORDER_RANGE_MIX = 0.40f
private const val AFFINITY_WASH_STOP_END = 0.56f
private const val AFFINITY_BAR_WIDTH_DP = 2

internal enum class FeedAffinityTier {
    NONE,
    SUBTLE,
    WARM,
    HIGH,
}

@Immutable
internal data class FeedAffinity(
    val score: Float = 0f,
    val intensity: Float = 0f,
    val tier: FeedAffinityTier = FeedAffinityTier.NONE,
    val denominator: Int = 0,
    val entryCount: Int = 0,
    val consumedCount: Int = 0,
    val summary: String? = null,
) {
    val hasVisualHint: Boolean
        get() = intensity > 0f

    companion object {
        val Empty = FeedAffinity()
    }
}

/**
 * Computes a smoothed feed reading-affinity signal from existing feed counts.
 *
 * Excludes up to 1 currently unread entry from the scoring denominator so a low-volume feed does
 * not drop from 100% to 67% the instant a new article arrives, while still letting a large ignored
 * unread backlog pull the rate down. Applies a Beta(0, k) shrinkage prior (`AFFINITY_PRIOR_WEIGHT`)
 * so brand-new feeds need several consumed items before earning a hint. The human-readable summary
 * always reports actual consumed/total counts so it matches the Feeds directory and headers.
 */
internal fun computeFeedAffinity(
    consumedCount: Int,
    unreadCount: Int,
    entryCount: Int,
): FeedAffinity {
    val entries = entryCount.coerceAtLeast(0)
    val consumed = consumedCount.coerceIn(0, entries)
    if (entries == 0 || consumed == 0) return FeedAffinity.Empty

    val unread = unreadCount.coerceIn(0, entries)
    val denominator = (entries - unread.coerceAtMost(1)).coerceAtLeast(consumed)
    val score = consumed.toFloat() / (denominator.toFloat() + AFFINITY_PRIOR_WEIGHT)
    val intensity =
        ((score - AFFINITY_MIN_SCORE) / (AFFINITY_MAX_SCORE - AFFINITY_MIN_SCORE)).coerceIn(0f, 1f)
    val tier =
        when {
            score >= AFFINITY_HIGH_SCORE -> FeedAffinityTier.HIGH
            score >= AFFINITY_WARM_SCORE -> FeedAffinityTier.WARM
            score > AFFINITY_MIN_SCORE -> FeedAffinityTier.SUBTLE
            else -> FeedAffinityTier.NONE
        }
    val pct =
        (consumed.toFloat() / entries.toFloat() * PERCENT_SCALE)
            .roundToInt()
            .coerceIn(0, PERCENT_MAX)
    val summary =
        "${formatIntegerCount(consumed)} of ${formatIntegerCount(entries)} consumed ($pct%)"

    return FeedAffinity(
        score = score,
        intensity = intensity,
        tier = tier,
        denominator = denominator,
        entryCount = entries,
        consumedCount = consumed,
        summary = summary,
    )
}

internal fun FeedItem.computeAffinity(): FeedAffinity =
    computeFeedAffinity(
        consumedCount = consumedCount,
        unreadCount = unreadCount,
        entryCount = entryCount,
    )

internal fun buildFeedAffinityMap(feeds: List<FeedItem>): Map<String, FeedAffinity> =
    buildMap(feeds.size) {
        for (feed in feeds) {
            val affinity = feed.computeAffinity()
            if (affinity.summary != null) {
                put(feed.id, affinity)
            }
        }
    }

internal val AFFINITY_LEFT_BAR_WIDTH: Dp = AFFINITY_BAR_WIDTH_DP.dp

internal fun resolveAffinityWashColor(colors: RocheColors, affinity: FeedAffinity): Color? {
    if (!affinity.hasVisualHint) return null
    val clamped = affinity.intensity.coerceIn(0f, 1f)
    val alpha = AFFINITY_WASH_BASE_ALPHA + AFFINITY_WASH_RANGE_ALPHA * clamped
    return colors.tierSGold.copy(alpha = alpha)
}

internal fun resolveAffinityBarColor(colors: RocheColors, affinity: FeedAffinity): Color? {
    if (!affinity.hasVisualHint) return null
    val clamped = affinity.intensity.coerceIn(0f, 1f)
    val alpha = AFFINITY_BAR_BASE_ALPHA + AFFINITY_BAR_RANGE_ALPHA * clamped
    return colors.tierSGold.copy(alpha = alpha)
}

internal fun resolveAffinityGridBorderColor(colors: RocheColors, affinity: FeedAffinity): Color? {
    if (!affinity.hasVisualHint) return null
    val clamped = affinity.intensity.coerceIn(0f, 1f)
    val mix = AFFINITY_BORDER_BASE_MIX + AFFINITY_BORDER_RANGE_MIX * clamped
    return lerp(colors.border, colors.tierSGold, mix)
}

internal fun resolveAffinityFeedLabelColor(colors: RocheColors, tier: FeedAffinityTier): Color? =
    when (tier) {
        FeedAffinityTier.WARM -> colors.textPrimary
        FeedAffinityTier.HIGH -> colors.tierSGold
        FeedAffinityTier.NONE,
        FeedAffinityTier.SUBTLE -> null
    }

internal fun resolveAffinityFeedLabelWeight(tier: FeedAffinityTier): FontWeight? =
    when (tier) {
        FeedAffinityTier.WARM,
        FeedAffinityTier.HIGH -> FontWeight.SemiBold
        FeedAffinityTier.NONE,
        FeedAffinityTier.SUBTLE -> null
    }

internal fun resolveAffinityUnreadDotColor(colors: RocheColors, tier: FeedAffinityTier): Color =
    if (tier == FeedAffinityTier.HIGH) colors.tierSGold else colors.accentBlue

internal fun Modifier.drawAffinityLeftWash(washColor: Color?): Modifier =
    if (washColor == null) {
        this
    } else {
        drawWithCache {
            val brush = buildAffinityWashBrush(washColor, size.width, layoutDirection)
            onDrawBehind { brush?.let { drawRect(brush = it) } }
        }
    }

private fun buildAffinityWashBrush(
    washColor: Color,
    width: Float,
    layoutDirection: LayoutDirection,
): Brush? {
    if (width <= 0f) return null
    val span = width * AFFINITY_WASH_STOP_END
    val isRtl = layoutDirection == LayoutDirection.Rtl
    return Brush.horizontalGradient(
        colors = listOf(washColor, Color.Transparent),
        startX = if (isRtl) width else 0f,
        endX = if (isRtl) width - span else span,
    )
}
