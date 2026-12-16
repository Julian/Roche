package com.grayvines.roche.ui.components

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.grayvines.roche.ui.theme.LocalRocheColors
import kotlinx.coroutines.CancellationException

internal val SINGLE_FAB_LIST_BOTTOM_PADDING = 88.dp
internal val STACKED_FAB_LIST_BOTTOM_PADDING = 148.dp

internal data class CastHeaderController(
    val isConnected: Boolean,
    val connectedSummary: String?,
    val onOpenCastPicker: () -> Unit,
)

internal val LocalCastHeaderController = staticCompositionLocalOf<CastHeaderController?> { null }

@Composable
internal fun RocheTabTopHeader(
    title: String,
    modifier: Modifier = Modifier,
    badgeText: String? = null,
    onBackToHome: (() -> Unit)? = null,
    navigationAction: (@Composable () -> Unit)? = null,
    titleLeadingContent: (@Composable () -> Unit)? = null,
    titleTrailingAction: (@Composable () -> Unit)? = null,
    content: (@Composable RowScope.() -> Unit)? = null,
) {
    val castHeader = LocalCastHeaderController.current
    val resolvedNavAction =
        navigationAction ?: onBackToHome?.let { back -> { UnpinnedTabBackButton(onBack = back) } }
    val combinedContent: (@Composable RowScope.() -> Unit)? =
        if (castHeader == null && content == null) {
            null
        } else {
            {
                castHeader?.let { TopHeaderCastActionButton(it) }
                content?.invoke(this)
            }
        }
    RocheTopHeader(
        title = title,
        modifier = modifier,
        badgeText = badgeText,
        navigationAction = resolvedNavAction,
        titleLeadingContent = titleLeadingContent,
        titleTrailingAction = titleTrailingAction,
        content = combinedContent,
    )
}

@Composable
private fun TopHeaderCastActionButton(castHeader: CastHeaderController) {
    val colors = LocalRocheColors.current
    val desc =
        if (castHeader.isConnected && !castHeader.connectedSummary.isNullOrBlank()) {
            "Casting to ${castHeader.connectedSummary}"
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
    content: @Composable () -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(modifier = modifier.fillMaxSize()) {
        // Keep header chrome above scrolled body content in z-order so partially scrolled-off
        // interactive rows cannot expand their 48dp touch bounds over top-bar buttons in
        // TalkBack/ATF.
        Column(modifier = Modifier.fillMaxWidth().zIndex(HEADER_Z_INDEX)) {
            header()
            subHeader?.invoke()
            HorizontalDivider(color = colors.border, thickness = 1.dp)
            drawer?.invoke()
        }
        PullToRefreshBox(
            isRefreshing = isRefreshing,
            onRefresh = onRefresh,
            modifier =
                Modifier.fillMaxWidth().weight(1f).clipToBounds().testTag(pullToRefreshTestTag),
        ) {
            content()
        }
    }
}

@Composable
internal fun PredictiveBackDrawerContainer(
    visible: Boolean,
    onDismiss: () -> Unit,
    content: @Composable (Modifier) -> Unit,
) {
    var backProgress by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(visible) {
        if (!visible) {
            backProgress = 0f
        }
    }
    PredictiveBackHandler(enabled = visible) { progress ->
        try {
            progress.collect { backEvent -> backProgress = backEvent.progress }
            backProgress = 0f
            onDismiss()
        } catch (cancelled: CancellationException) {
            backProgress = 0f
            throw cancelled
        }
    }
    if (!visible) return
    content(Modifier.predictiveBackDrawerGraphics(backProgress))
}

internal fun Modifier.predictiveBackDrawerGraphics(progress: Float): Modifier {
    val clamped = progress.coerceIn(MIN_PROGRESS, FULL_SCALE)
    if (clamped <= MIN_PROGRESS) return this
    return graphicsLayer {
        val scale = FULL_SCALE - clamped * DRAWER_BACK_MAX_SHRINK
        scaleX = scale
        scaleY = scale
        alpha = FULL_SCALE - clamped * DRAWER_BACK_MAX_FADE
        transformOrigin = TransformOrigin(DRAWER_ORIGIN_CENTER_X, MIN_PROGRESS)
    }
}

private const val HEADER_Z_INDEX = 1f
private const val MIN_PROGRESS = 0f
private const val FULL_SCALE = 1f
private const val DRAWER_ORIGIN_CENTER_X = 0.5f
private const val DRAWER_BACK_MAX_SHRINK = 0.08f
private const val DRAWER_BACK_MAX_FADE = 0.35f
