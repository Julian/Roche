@file:Suppress("MatchingDeclarationName")

package com.grayvines.roche.ui.reader

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.grayvines.roche.ui.theme.LocalRocheColors
import kotlinx.coroutines.delay

internal data class ScrollbarThumbGeometry(
    val topPx: Float,
    val heightPx: Float,
)

@Suppress("LongParameterList")
internal fun computeScrollbarThumbGeometry(
    trackHeightPx: Float,
    viewportHeightPx: Float,
    estimatedContentHeightPx: Float,
    scrollFraction: Float,
    minThumbHeightPx: Float,
    verticalInsetPx: Float,
): ScrollbarThumbGeometry? {
    if (
        trackHeightPx <= 0f ||
            viewportHeightPx <= 0f ||
            estimatedContentHeightPx <= viewportHeightPx
    ) {
        return null
    }
    val usableTrackPx = (trackHeightPx - 2f * verticalInsetPx).coerceAtLeast(1f)
    val rawThumbPx = usableTrackPx * (viewportHeightPx / estimatedContentHeightPx)
    val boundedMinPx = minThumbHeightPx.coerceAtMost(usableTrackPx)
    val thumbHeightPx = rawThumbPx.coerceIn(boundedMinPx, usableTrackPx)
    val clampedFraction = scrollFraction.coerceIn(0f, 1f)
    val topPx = verticalInsetPx + (usableTrackPx - thumbHeightPx) * clampedFraction
    return ScrollbarThumbGeometry(topPx = topPx, heightPx = thumbHeightPx)
}

@Composable
internal fun ReaderVerticalScrollbarHint(
    listState: LazyListState,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val isScrolling = listState.isScrollInProgress
    val canScroll by
        remember(listState) {
            derivedStateOf { listState.canScrollForward || listState.canScrollBackward }
        }
    var isVisible by remember(listState) { mutableStateOf(false) }

    LaunchedEffect(listState, isScrolling, canScroll) {
        when {
            !canScroll -> {
                isVisible = false
            }
            isScrolling -> {
                isVisible = true
            }
            isVisible -> {
                delay(SCROLLBAR_HIDE_DELAY_MS)
                isVisible = false
            }
        }
    }

    val alpha by
        animateFloatAsState(
            targetValue = if (isVisible) 1f else 0f,
            animationSpec =
                tween(
                    durationMillis = if (isVisible) SCROLLBAR_FADE_IN_MS else SCROLLBAR_FADE_OUT_MS
                ),
            label = "reader_scrollbar_alpha",
        )

    Canvas(modifier = modifier.fillMaxSize().clearAndSetSemantics {}) {
        if (alpha > MIN_VISIBLE_ALPHA) {
            drawScrollbarPill(
                listState = listState,
                tint = colors.textMuted.copy(alpha = SCROLLBAR_MAX_ALPHA * alpha),
            )
        }
    }
}

private fun DrawScope.drawScrollbarPill(
    listState: LazyListState,
    tint: Color,
) {
    val geometry = resolveScrollbarGeometry(listState, size.height, density) ?: return
    val widthPx = SCROLLBAR_WIDTH.toPx()
    val endInsetPx = SCROLLBAR_END_INSET.toPx()
    val leftPx =
        if (layoutDirection == LayoutDirection.Rtl) {
            endInsetPx
        } else {
            size.width - endInsetPx - widthPx
        }
    val radiusPx = widthPx / 2f
    drawRoundRect(
        color = tint,
        topLeft = Offset(x = leftPx, y = geometry.topPx),
        size = Size(width = widthPx, height = geometry.heightPx),
        cornerRadius = CornerRadius(x = radiusPx, y = radiusPx),
    )
}

private fun resolveScrollbarGeometry(
    listState: LazyListState,
    trackHeightPx: Float,
    density: Float,
): ScrollbarThumbGeometry? {
    val layout = listState.layoutInfo
    val total = layout.totalItemsCount
    val visible = layout.visibleItemsInfo
    if (total <= 0 || visible.isEmpty()) return null
    val scrollFraction = computeLazyListScrollFraction(listState)?.toFloat() ?: return null
    val viewportPx = (layout.viewportEndOffset - layout.viewportStartOffset).toFloat()
    val avgItemPx = visible.sumOf { it.size }.toFloat() / visible.size
    val totalSpacingPx = (total - 1).coerceAtLeast(0) * layout.mainAxisItemSpacing
    val estimatedContentPx =
        (total * avgItemPx +
                totalSpacingPx +
                layout.beforeContentPadding +
                layout.afterContentPadding)
            .coerceAtLeast(viewportPx + 1f)
    return computeScrollbarThumbGeometry(
        trackHeightPx = trackHeightPx,
        viewportHeightPx = viewportPx,
        estimatedContentHeightPx = estimatedContentPx,
        scrollFraction = scrollFraction,
        minThumbHeightPx = SCROLLBAR_MIN_THUMB_DP * density,
        verticalInsetPx = SCROLLBAR_VERTICAL_INSET_DP * density,
    )
}

private const val SCROLLBAR_HIDE_DELAY_MS = 1_300L
private const val SCROLLBAR_FADE_IN_MS = 120
private const val SCROLLBAR_FADE_OUT_MS = 300
private const val SCROLLBAR_MAX_ALPHA = 0.55f
private const val MIN_VISIBLE_ALPHA = 0.001f
private const val SCROLLBAR_MIN_THUMB_DP = 28f
private const val SCROLLBAR_VERTICAL_INSET_DP = 8f
private val SCROLLBAR_WIDTH = 3.5.dp
private val SCROLLBAR_END_INSET = 3.dp
