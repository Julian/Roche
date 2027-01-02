package com.grayvines.roche.ui.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes

@Composable
internal fun ReaderScaffoldFrame(
    listState: LazyListState,
    listTestTag: String,
    fallbackProgress: Double,
    settings: Settings,
    parsedState: ParsedArticleBlocksState,
    sectionBlockOffset: Int,
    showTypographyDrawer: Boolean,
    onDismissTypography: () -> Unit,
    onAction: (MainAction) -> Unit,
    onJumpToAnchor: (String) -> Unit,
    toolbar: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    isPdf: Boolean = false,
    progressOverrideProvider: (() -> Double?)? = null,
    subToolbar: (@Composable () -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null,
    content: LazyListScope.(maxWidth: Dp, linkStyles: TextLinkStyles) -> Unit,
) {
    val colors = LocalRocheColors.current
    val linkStyles = rememberReaderLinkStyles()
    Column(modifier = modifier.fillMaxSize().background(colors.background)) {
        Column(modifier = Modifier.fillMaxWidth().zIndex(1f)) {
            toolbar()
            ReaderScrollProgressBar(
                listState = listState,
                fallbackProgress = fallbackProgress,
                progressOverrideProvider = progressOverrideProvider,
            )
            subToolbar?.invoke()
            ReaderTypographySection(
                visible = showTypographyDrawer,
                isPdf = isPdf,
                onDismiss = onDismissTypography,
                parsedState = parsedState,
                sectionBlockOffset = sectionBlockOffset,
                settings = settings,
                listState = listState,
                onAction = onAction,
            )
        }
        CompositionLocalProvider(LocalReaderAnchorNavigator provides onJumpToAnchor) {
            BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxSize()) {
                val horizontalPadding =
                    resolveReaderHorizontalPadding(maxWidth = maxWidth, isPdf = isPdf)
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().testTag(listTestTag),
                    contentPadding =
                        PaddingValues(horizontal = horizontalPadding, vertical = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    content(maxWidth, linkStyles)
                }
                ReaderVerticalScrollbarHint(listState = listState)
            }
        }
        footer?.invoke()
    }
}

@Composable
internal fun ReaderToolbarShell(
    backLabel: String,
    backTestTag: String,
    showTypographyDrawer: Boolean,
    typographyTestTag: String,
    onBack: () -> Unit,
    onToggleTypography: () -> Unit,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Box(
            contentAlignment = Alignment.CenterStart,
            modifier =
                Modifier.weight(1f, fill = false)
                    .minimumInteractiveComponentSize()
                    .clip(RocheShapes.Control)
                    .clickable(onClick = onBack)
                    .semantics { role = Role.Button }
                    .padding(horizontal = 8.dp, vertical = 6.dp)
                    .testTag(backTestTag),
        ) {
            Text(
                text = backLabel,
                color = colors.textSecondary,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            ReaderTypographyToggleButton(
                active = showTypographyDrawer,
                testTag = typographyTestTag,
                onClick = onToggleTypography,
            )
            content()
        }
    }
}

@Composable
private fun ReaderTypographyToggleButton(
    active: Boolean,
    testTag: String,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Control
    val bg = if (active) colors.accentBlue.copy(alpha = 0.16f) else Color.Transparent
    val fg = if (active) colors.accentBlue else colors.textSecondary
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .clip(shape)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    contentDescription = "Typography settings"
                }
                .testTag(testTag),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.heightIn(min = 34.dp).widthIn(min = 34.dp).clip(shape).background(bg),
        ) {
            Text(
                text = "Aa",
                color = fg,
                fontFamily = FontFamily.Serif,
                fontSize = 14.sp,
                fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
            )
        }
    }
}

@Composable
private fun ReaderScrollProgressBar(
    listState: LazyListState,
    fallbackProgress: Double,
    progressOverrideProvider: (() -> Double?)? = null,
) {
    val colors = LocalRocheColors.current
    val scrollFraction by
        remember(listState, fallbackProgress, progressOverrideProvider) {
            derivedStateOf {
                val effective =
                    progressOverrideProvider?.invoke()
                        ?: computeLazyListScrollFraction(listState)
                        ?: fallbackProgress
                effective.toFloat().coerceIn(MIN_PROGRESS, 1f)
            }
        }

    Box(modifier = Modifier.fillMaxWidth().height(2.dp).background(colors.border)) {
        Box(
            modifier =
                Modifier.fillMaxWidth(scrollFraction).height(2.dp).background(colors.accentBlue)
        )
    }
}

internal fun computeLazyListScrollFraction(listState: LazyListState): Double? {
    val layout = listState.layoutInfo
    val total = layout.totalItemsCount
    val visible = layout.visibleItemsInfo
    if (total <= 0 || visible.isEmpty()) return null
    val canScroll = listState.canScrollForward || listState.canScrollBackward
    if (!canScroll) return null
    if (!listState.canScrollForward) return 1.0
    if (!listState.canScrollBackward) return 0.0
    val avgItemPx = visible.sumOf { it.size }.toDouble() / visible.size.toDouble()
    val scrolledPx =
        listState.firstVisibleItemIndex * avgItemPx + listState.firstVisibleItemScrollOffset
    val viewportPx = (layout.viewportEndOffset - layout.viewportStartOffset).toDouble()
    val maxScrollPx = (total * avgItemPx - viewportPx).coerceAtLeast(1.0)
    return (scrolledPx / maxScrollPx).coerceIn(0.0, MAX_IN_FLIGHT_SCROLL_FRACTION)
}

@Suppress("MagicNumber")
internal fun resolveReaderHorizontalPadding(maxWidth: Dp, isPdf: Boolean): Dp =
    if (isPdf) {
        when {
            maxWidth > MAX_READER_PDF_WIDTH ->
                ((maxWidth - MAX_READER_PDF_WIDTH) / 2f).coerceAtLeast(24.dp)
            maxWidth >= 500.dp -> 16.dp
            else -> 8.dp
        }
    } else {
        when {
            maxWidth > MAX_READER_PROSE_WIDTH ->
                ((maxWidth - MAX_READER_PROSE_WIDTH) / 2f).coerceAtLeast(24.dp)
            maxWidth >= 500.dp -> 28.dp
            else -> 18.dp
        }
    }

private val MAX_READER_PROSE_WIDTH = 520.dp
private val MAX_READER_PDF_WIDTH = 720.dp
private const val MIN_PROGRESS = 0.08f
private const val MAX_IN_FLIGHT_SCROLL_FRACTION = 0.999
