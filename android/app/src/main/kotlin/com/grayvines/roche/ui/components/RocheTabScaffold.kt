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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.grayvines.roche.ui.theme.LocalRocheColors
import kotlinx.coroutines.CancellationException

@Composable
internal fun RocheTabTopHeader(
    title: String,
    modifier: Modifier = Modifier,
    badgeText: String? = null,
    onBackToHome: (() -> Unit)? = null,
    navigationAction: (@Composable () -> Unit)? = null,
    titleTrailingAction: (@Composable () -> Unit)? = null,
    onOpenSearch: (() -> Unit)? = null,
    searchButtonTestTag: String? = null,
    content: (@Composable RowScope.() -> Unit)? = null,
) {
    val resolvedNavAction =
        navigationAction ?: onBackToHome?.let { back -> { UnpinnedTabBackButton(onBack = back) } }
    val trailingContent: (@Composable RowScope.() -> Unit)? =
        if (content != null || onOpenSearch != null) {
            {
                content?.invoke(this)
                if (onOpenSearch != null) {
                    val colors = LocalRocheColors.current
                    val searchMod =
                        if (searchButtonTestTag != null) {
                            Modifier.testTag(searchButtonTestTag)
                        } else {
                            Modifier
                        }
                    RocheIconActionButton(
                        contentDescription = "Search",
                        outlined = true,
                        onClick = onOpenSearch,
                        modifier = searchMod,
                    ) {
                        SearchIcon(tint = colors.textSecondary, size = 17.dp)
                    }
                }
            }
        } else {
            null
        }
    RocheTopHeader(
        title = title,
        modifier = modifier,
        badgeText = badgeText,
        navigationAction = resolvedNavAction,
        titleTrailingAction = titleTrailingAction,
        content = trailingContent,
    )
}

@Composable
internal fun SyncHeaderActionButton(
    isSyncing: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentDescription: String = "Sync",
) {
    val colors = LocalRocheColors.current
    RocheIconActionButton(
        contentDescription = contentDescription,
        onClick = onClick,
        modifier = modifier,
    ) {
        RefreshIcon(
            tint = if (isSyncing) colors.accentBlue else colors.textSecondary,
            size = 17.dp,
            isSpinning = isSyncing,
        )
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
