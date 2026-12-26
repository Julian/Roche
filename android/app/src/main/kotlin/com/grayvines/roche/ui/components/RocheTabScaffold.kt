package com.grayvines.roche.ui.components

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshState
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.grayvines.roche.ui.theme.LocalRocheColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

internal val SINGLE_FAB_LIST_BOTTOM_PADDING = 88.dp
internal val STACKED_FAB_LIST_BOTTOM_PADDING = 148.dp

internal data class CastHeaderController(
    val isConnected: Boolean,
    val connectedSummary: String?,
    val onOpenCastPicker: () -> Unit,
    val isActivelyCasting: Boolean = false,
)

internal val LocalCastHeaderController = staticCompositionLocalOf<CastHeaderController?> { null }
internal val LocalHasLiveSyncProgressBanner = compositionLocalOf { false }

@Composable
internal fun RocheTabTopHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    badgeText: String? = null,
    showCastButton: Boolean = true,
    onBackToHome: (() -> Unit)? = null,
    navigationAction: (@Composable () -> Unit)? = null,
    titleLeadingContent: (@Composable () -> Unit)? = null,
    titleTrailingAction: (@Composable () -> Unit)? = null,
    titleSwitcher: RocheHeaderTitleSwitcher? = null,
    content: (@Composable RowScope.() -> Unit)? = null,
) {
    val castHeader = LocalCastHeaderController.current
    val resolvedCastHeader = castHeader?.takeIf { showCastButton || it.isConnected }
    val resolvedNavAction =
        navigationAction ?: onBackToHome?.let { back -> { UnpinnedTabBackButton(onBack = back) } }
    val combinedContent: (@Composable RowScope.() -> Unit)? =
        if (resolvedCastHeader == null && content == null) {
            null
        } else {
            {
                resolvedCastHeader?.let { TopHeaderCastActionButton(it) }
                content?.invoke(this)
            }
        }
    RocheTopHeader(
        title = title,
        modifier = modifier,
        subtitle = subtitle,
        badgeText = badgeText,
        navigationAction = resolvedNavAction,
        titleLeadingContent = titleLeadingContent,
        titleTrailingAction = titleTrailingAction,
        titleSwitcher = titleSwitcher,
        content = combinedContent,
    )
}

@Composable
private fun TopHeaderCastActionButton(castHeader: CastHeaderController) {
    val colors = LocalRocheColors.current
    val desc =
        if (castHeader.isConnected && !castHeader.connectedSummary.isNullOrBlank()) {
            if (castHeader.isActivelyCasting) {
                "Casting to ${castHeader.connectedSummary}"
            } else {
                "TV connected: ${castHeader.connectedSummary}"
            }
        } else {
            "Cast & TVs"
        }
    val tint = if (castHeader.isConnected) colors.accentBlue else colors.textSecondary
    RocheIconActionButton(
        contentDescription = desc,
        outlined = false,
        onClick = castHeader.onOpenCastPicker,
        modifier = Modifier.testTag("top_header_cast_btn"),
    ) {
        CastIcon(tint = tint, isConnected = castHeader.isConnected, size = 18.dp)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RocheRefreshableTabScaffold(
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    pullToRefreshTestTag: String,
    header: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    subHeader: (@Composable () -> Unit)? = null,
    drawer: (@Composable () -> Unit)? = null,
    hideRefreshingIndicatorWhenBannerActive: Boolean = LocalHasLiveSyncProgressBanner.current,
    content: @Composable () -> Unit,
) {
    val pullState = rememberPullToRefreshState()
    val suppressRefreshingSpinner =
        rememberSuppressRefreshingSpinner(
            isRefreshing = isRefreshing,
            hideWhenBannerActive = hideRefreshingIndicatorWhenBannerActive,
            pullState = pullState,
        )
    Column(modifier = modifier.fillMaxSize()) {
        // Keep header chrome above scrolled body content in z-order so partially scrolled-off
        // interactive rows cannot expand their 48dp touch bounds over top-bar buttons in
        // TalkBack/ATF.
        Column(modifier = Modifier.fillMaxWidth().zIndex(HEADER_Z_INDEX)) {
            header()
            subHeader?.invoke()
            RocheHairlineDivider()
            drawer?.invoke()
        }
        PullToRefreshBox(
            isRefreshing = isRefreshing,
            onRefresh = onRefresh,
            state = pullState,
            indicator = {
                if (!suppressRefreshingSpinner) {
                    PullToRefreshDefaults.Indicator(
                        modifier = Modifier.align(Alignment.TopCenter),
                        isRefreshing = isRefreshing,
                        state = pullState,
                    )
                }
            },
            modifier =
                Modifier.fillMaxWidth().weight(1f).clipToBounds().testTag(pullToRefreshTestTag),
        ) {
            content()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun rememberSuppressRefreshingSpinner(
    isRefreshing: Boolean,
    hideWhenBannerActive: Boolean,
    pullState: PullToRefreshState,
): Boolean {
    var hadLiveBannerForRefresh by remember { mutableStateOf(false) }
    LaunchedEffect(isRefreshing, hideWhenBannerActive, pullState) {
        if (isRefreshing && hideWhenBannerActive) {
            hadLiveBannerForRefresh = true
        } else if (!isRefreshing && hadLiveBannerForRefresh) {
            snapshotFlow { pullState.distanceFraction <= PULL_HIDDEN_EPSILON }.first { it }
            hadLiveBannerForRefresh = false
        }
    }
    return hadLiveBannerForRefresh || isRefreshing && hideWhenBannerActive
}

private fun Modifier.blockPointerInputWhen(blocked: Boolean): Modifier =
    if (!blocked) {
        this
    } else {
        pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                }
            }
        }
    }

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun PredictiveBackDrawerContainer(
    visible: Boolean,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    val backProgressState = remember { mutableFloatStateOf(0f) }
    var isBackGestureActive by remember { mutableStateOf(false) }
    LaunchedEffect(visible) {
        if (visible) {
            backProgressState.floatValue = 0f
        } else {
            isBackGestureActive = false
        }
    }
    PredictiveBackHandler(enabled = visible) { progress ->
        isBackGestureActive = true
        try {
            progress.collect { backEvent -> backProgressState.floatValue = backEvent.progress }
            onDismiss()
        } catch (cancelled: CancellationException) {
            isBackGestureActive = false
            backProgressState.floatValue = 0f
            throw cancelled
        }
    }
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(
        visible = visible,
        enter =
            expandVertically(
                animationSpec = motion.fastSpatialSpec(),
                expandFrom = Alignment.Top,
            ) + fadeIn(animationSpec = motion.fastEffectsSpec()),
        exit =
            shrinkVertically(
                animationSpec = motion.fastSpatialSpec(),
                shrinkTowards = Alignment.Top,
            ) + fadeOut(animationSpec = motion.fastEffectsSpec()),
    ) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .predictiveBackDrawerGraphics {
                        if (visible && !isBackGestureActive) 0f else backProgressState.floatValue
                    }
                    .blockPointerInputWhen(blocked = !visible)
        ) {
            content()
        }
    }
}

internal fun Modifier.predictiveBackDrawerGraphics(progressProvider: () -> Float): Modifier =
    graphicsLayer {
        val clamped = progressProvider().coerceIn(MIN_PROGRESS, FULL_SCALE)
        val scale = FULL_SCALE - clamped * DRAWER_BACK_MAX_SHRINK
        scaleX = scale
        scaleY = scale
        alpha = FULL_SCALE - clamped * DRAWER_BACK_MAX_FADE
        transformOrigin = TransformOrigin(DRAWER_ORIGIN_CENTER_X, MIN_PROGRESS)
    }

private const val HEADER_Z_INDEX = 1f
private const val PULL_HIDDEN_EPSILON = 0.01f
private const val MIN_PROGRESS = 0f
private const val FULL_SCALE = 1f
private const val DRAWER_ORIGIN_CENTER_X = 0.5f
private const val DRAWER_BACK_MAX_SHRINK = 0.08f
private const val DRAWER_BACK_MAX_FADE = 0.35f
