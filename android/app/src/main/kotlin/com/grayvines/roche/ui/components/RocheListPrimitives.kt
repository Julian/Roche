package com.grayvines.roche.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridItemScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first

private const val SWIPE_DISMISS_SAFETY_RESET_MS = 250L

@Composable
internal fun RocheSwipeToDismissRow(
    resetKey: Any?,
    onSwipeDismiss: () -> Unit,
    dismissLabel: String = "Dismiss",
    isDismissed: Boolean = false,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    if (!enabled) {
        content()
        return
    }
    val haptic = LocalHapticFeedback.current
    val dismissState = rememberSwipeToDismissBoxState()
    LaunchedEffect(dismissState) {
        snapshotFlow { dismissState.targetValue == SwipeToDismissBoxValue.EndToStart }
            .distinctUntilChanged()
            .drop(1)
            .collect { crossingThreshold ->
                if (crossingThreshold) {
                    haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                }
            }
    }
    LaunchedEffect(resetKey) {
        if (dismissState.currentValue != SwipeToDismissBoxValue.Settled) {
            dismissState.snapTo(SwipeToDismissBoxValue.Settled)
        }
    }
    LaunchedEffect(dismissState.currentValue) {
        if (dismissState.currentValue != SwipeToDismissBoxValue.Settled) {
            delay(SWIPE_DISMISS_SAFETY_RESET_MS)
            if (dismissState.currentValue != SwipeToDismissBoxValue.Settled) {
                dismissState.snapTo(SwipeToDismissBoxValue.Settled)
            }
        }
    }
    val isSwiping by
        remember(dismissState) {
            derivedStateOf { dismissState.dismissDirection != SwipeToDismissBoxValue.Settled }
        }
    val willDismiss by
        remember(dismissState) {
            derivedStateOf { dismissState.targetValue == SwipeToDismissBoxValue.EndToStart }
        }
    SwipeToDismissBox(
        state = dismissState,
        enableDismissFromStartToEnd = false,
        enableDismissFromEndToStart = true,
        onDismiss = { value ->
            if (value == SwipeToDismissBoxValue.EndToStart) {
                onSwipeDismiss()
            }
        },
        backgroundContent = {
            if (isSwiping) {
                RocheSwipeDismissBackground(
                    label = dismissLabel,
                    isDismissed = isDismissed,
                    willDismiss = willDismiss,
                )
            }
        },
        content = { content() },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun RocheSwipeDismissBackground(
    label: String,
    isDismissed: Boolean,
    willDismiss: Boolean,
) {
    val colors = LocalRocheColors.current
    val motion = MaterialTheme.motionScheme
    val bgColorState =
        animateColorAsState(
            targetValue =
                colors.accentVerdigris.copy(
                    alpha = if (willDismiss) SWIPE_ACTIVE_TINT_ALPHA else SWIPE_IDLE_TINT_ALPHA
                ),
            animationSpec = motion.fastEffectsSpec(),
            label = "swipe_dismiss_bg",
        )
    val iconScaleState =
        animateFloatAsState(
            targetValue = if (willDismiss) 1.16f else 0.88f,
            animationSpec = motion.fastSpatialSpec(),
            label = "swipe_dismiss_icon_scale",
        )
    Row(
        modifier =
            Modifier.fillMaxSize()
                .drawBehind { drawRect(bgColorState.value) }
                .padding(horizontal = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = colors.accentVerdigris,
            fontSize = 12.5.sp,
            fontWeight = if (willDismiss) FontWeight.SemiBold else FontWeight.Medium,
        )
        Box(
            modifier =
                Modifier.graphicsLayer {
                    val scale = iconScaleState.value
                    scaleX = scale
                    scaleY = scale
                }
        ) {
            DismissIcon(tint = colors.accentVerdigris, isDismissed = isDismissed)
        }
    }
}

internal const val SWIPE_ACTIVE_TINT_ALPHA = 0.20f
private const val SWIPE_IDLE_TINT_ALPHA = 0.10f

internal fun shouldAutoLoadMore(
    lastVisibleIndex: Int,
    totalItemsCount: Int,
    hasMore: Boolean,
    isLoadingMore: Boolean,
    prefetchThreshold: Int = DEFAULT_AUTO_LOAD_PREFETCH_THRESHOLD,
): Boolean {
    if (!hasMore || isLoadingMore) return false
    if (totalItemsCount <= 0 || lastVisibleIndex < 0) return false
    val triggerIndex = (totalItemsCount - 1 - prefetchThreshold.coerceAtLeast(0)).coerceAtLeast(0)
    return lastVisibleIndex >= triggerIndex
}

internal fun shouldAutoLoadMoreScroll(
    scrollValue: Int,
    maxValue: Int,
    hasMore: Boolean,
    isLoadingMore: Boolean,
    prefetchThresholdPx: Int = DEFAULT_SCROLL_PREFETCH_PX,
): Boolean {
    if (!hasMore || isLoadingMore) return false
    if (maxValue == Int.MAX_VALUE || maxValue < 0) return false
    val triggerValue = (maxValue - prefetchThresholdPx.coerceAtLeast(0)).coerceAtLeast(0)
    return scrollValue >= triggerValue
}

@Composable
internal fun AutoLoadMoreEffect(
    listState: LazyListState,
    loadedCount: Int,
    hasMore: Boolean,
    isLoadingMore: Boolean,
    onLoadMore: () -> Unit,
    prefetchThreshold: Int = DEFAULT_AUTO_LOAD_PREFETCH_THRESHOLD,
) {
    val currentOnLoadMore by rememberUpdatedState(onLoadMore)
    val currentIsLoadingMore by rememberUpdatedState(isLoadingMore)
    LaunchedEffect(listState, loadedCount, hasMore, prefetchThreshold) {
        if (hasMore && !currentIsLoadingMore) {
            snapshotFlow {
                val layout = listState.layoutInfo
                val lastVisible = layout.visibleItemsInfo.lastOrNull()?.index ?: -1
                shouldAutoLoadMore(
                    lastVisibleIndex = lastVisible,
                    totalItemsCount = layout.totalItemsCount,
                    hasMore = hasMore,
                    isLoadingMore = currentIsLoadingMore,
                    prefetchThreshold = prefetchThreshold,
                )
            }
                .distinctUntilChanged()
                .first { it }
            currentOnLoadMore()
        }
    }
}

@Composable
internal fun ScrollStateAutoLoadMoreEffect(
    scrollState: ScrollState,
    loadedCount: Int,
    hasMore: Boolean,
    isLoadingMore: Boolean,
    onLoadMore: () -> Unit,
    prefetchThresholdPx: Int = DEFAULT_SCROLL_PREFETCH_PX,
) {
    val currentOnLoadMore by rememberUpdatedState(onLoadMore)
    val currentIsLoadingMore by rememberUpdatedState(isLoadingMore)
    LaunchedEffect(scrollState, loadedCount, hasMore, prefetchThresholdPx) {
        if (hasMore && !currentIsLoadingMore) {
            snapshotFlow {
                shouldAutoLoadMoreScroll(
                    scrollValue = scrollState.value,
                    maxValue = scrollState.maxValue,
                    hasMore = hasMore,
                    isLoadingMore = currentIsLoadingMore,
                    prefetchThresholdPx = prefetchThresholdPx,
                )
            }
                .distinctUntilChanged()
                .first { it }
            currentOnLoadMore()
        }
    }
}

@Composable
internal fun RocheLoadingMoreFooter(
    isLoadingMore: Boolean,
    modifier: Modifier = Modifier,
    showTopDivider: Boolean = false,
    topSpacerHeight: Dp = 12.dp,
) {
    if (!isLoadingMore) return
    val colors = LocalRocheColors.current
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (showTopDivider) {
            RocheHairlineDivider()
        } else if (topSpacerHeight > 0.dp) {
            Spacer(modifier = Modifier.height(topSpacerHeight))
        }
        Box(
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = colors.accentBlue,
            )
        }
    }
}

private const val DEFAULT_AUTO_LOAD_PREFETCH_THRESHOLD = 5
private const val DEFAULT_SCROLL_PREFETCH_PX = 240

@Composable
internal fun RocheEmptyStateCard(
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    scrollable: Boolean = false,
    outerPadding: Dp = 14.dp,
    content: (@Composable () -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    val containerModifier =
        if (scrollable) {
            modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(outerPadding)
        } else {
            modifier.fillMaxWidth().padding(outerPadding)
        }
    Box(modifier = containerModifier, contentAlignment = Alignment.TopCenter) {
        RocheSurfaceCard {
            Column(
                modifier = Modifier.fillMaxWidth().padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = title,
                    color = colors.textPrimary,
                    fontFamily = currentHeadlineFontFamily(),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = body,
                    color = colors.textSecondary,
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                )
                content?.invoke()
            }
        }
    }
}

@Composable
internal fun RocheEmptyStateCard(
    title: String,
    body: String,
    ctaLabel: String,
    onCta: () -> Unit,
    modifier: Modifier = Modifier,
    scrollable: Boolean = false,
) {
    RocheEmptyStateCard(
        title = title,
        body = body,
        modifier = modifier,
        scrollable = scrollable,
    ) {
        Spacer(modifier = Modifier.height(2.dp))
        HeaderActionButton(label = ctaLabel, style = RocheButtonStyle.PRIMARY, onClick = onCta)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun RocheCatalogEntryRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    onLongClickLabel: String? = null,
    subtitle: String? = null,
    formatTitleMath: Boolean = true,
    titleMaxLines: Int = 1,
    titleLineHeight: TextUnit = TextUnit.Unspecified,
    contentPadding: PaddingValues = PaddingValues(horizontal = 12.dp, vertical = 9.dp),
    horizontalSpacing: Dp = 10.dp,
    metaSpacing: Dp = 2.dp,
    leadingContent: (@Composable RowScope.() -> Unit)? = null,
    subtitleContent: (@Composable ColumnScope.() -> Unit)? = null,
    trailingContent: (@Composable RowScope.() -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    val clickModifier =
        if (onLongClick != null) {
            Modifier.combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
                onLongClickLabel = onLongClickLabel,
            )
        } else {
            Modifier.clickable(onClick = onClick)
        }
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .then(clickModifier)
                .semantics { role = Role.Button }
                .padding(contentPadding),
        horizontalArrangement = Arrangement.spacedBy(horizontalSpacing),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leadingContent?.invoke(this)
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(metaSpacing),
        ) {
            RocheCatalogEntryTitleText(
                title = title,
                formatTitleMath = formatTitleMath,
                maxLines = titleMaxLines,
                lineHeight = titleLineHeight,
            )
            if (subtitleContent != null) {
                subtitleContent()
            } else if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    color = colors.textSecondary,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        trailingContent?.invoke(this)
    }
}

private val RocheItemFadeSpec =
    spring<Float>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMedium,
    )

private val RocheItemPlacementSpec =
    spring<IntOffset>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMedium,
        visibilityThreshold = IntOffset.VisibilityThreshold,
    )

internal fun Modifier.rocheAnimateItem(scope: LazyItemScope): Modifier =
    with(scope) {
        animateItem(
            fadeInSpec = RocheItemFadeSpec,
            placementSpec = RocheItemPlacementSpec,
            fadeOutSpec = RocheItemFadeSpec,
        )
    }

internal fun Modifier.rocheAnimateItem(scope: LazyGridItemScope): Modifier =
    with(scope) {
        animateItem(
            fadeInSpec = RocheItemFadeSpec,
            placementSpec = RocheItemPlacementSpec,
            fadeOutSpec = RocheItemFadeSpec,
        )
    }

@Composable
private fun RocheCatalogEntryTitleText(
    title: String,
    formatTitleMath: Boolean,
    maxLines: Int,
    lineHeight: TextUnit,
) {
    val colors = LocalRocheColors.current
    val headlineFamily = currentHeadlineFontFamily()
    if (formatTitleMath) {
        Text(
            text = remember(title) { formatInlineMathAnnotated(title) },
            color = colors.textPrimary,
            fontFamily = headlineFamily,
            fontSize = 14.5.sp,
            lineHeight = lineHeight,
            fontWeight = FontWeight.Normal,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    } else {
        Text(
            text = title,
            color = colors.textPrimary,
            fontFamily = headlineFamily,
            fontSize = 14.5.sp,
            lineHeight = lineHeight,
            fontWeight = FontWeight.Normal,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
