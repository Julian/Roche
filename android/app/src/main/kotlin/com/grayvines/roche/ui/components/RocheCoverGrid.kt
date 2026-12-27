package com.grayvines.roche.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.CoverAspectBucket
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ViewModeConfig
import com.grayvines.roche.model.resolveGridColumnCount
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first

private const val DEFAULT_GRID_AUTO_LOAD_PREFETCH_THRESHOLD = 8
private const val PREFETCH_ROW_MULTIPLIER = 2
private const val MAX_UNREAD_BADGE_COUNT = 99
private const val DEFAULT_TILE_WIDTH_DP = 180f
private const val COMPACT_TILE_THRESHOLD_DP = 120f
private const val MICRO_TILE_WIDTH_THRESHOLD_DP = 88f
private const val MICRO_TILE_HEIGHT_THRESHOLD_DP = 64f
private const val MICRO_SLEEVE_TOP_FRACTION = 0.16f
private const val MICRO_SLEEVE_BOTTOM_FRACTION = 0.20f
private val COVER_DURATION_SCRIM = Color(0xD9000000)
private val COVER_PROGRESS_TRACK = Color(0x66000000)
internal val BOOKPLATE_GRID_H_PADDING = 14.dp
private val BOOKPLATE_COMPACT_H_PADDING = 10.dp
private val BOOKPLATE_MICRO_H_PADDING = 6.dp
internal val BOOKPLATE_GRID_TOP_PADDING = 12.dp
internal val GALLERY_SECTION_H_PADDING = 10.dp
internal val GALLERY_GRID_SPACING = 2.5.dp
internal val BOOKPLATE_GRID_H_SPACING = 12.dp
internal val BOOKPLATE_GRID_V_SPACING = 14.dp
private val BOOKPLATE_COMPACT_H_SPACING = 8.dp
private val BOOKPLATE_COMPACT_V_SPACING = 10.dp
private val BOOKPLATE_MICRO_H_SPACING = 5.dp
private val BOOKPLATE_MICRO_V_SPACING = 8.dp
internal val GALLERY_TILE_SHAPE: Shape = RectangleShape
internal val PORTRAIT_FOCAL_ALIGNMENT = BiasAlignment(0f, -0.55f)

/**
 * Post-inset content-pane width in dp provided by [MainScaffoldContentBody], shared between
 * [ViewModeMenuButton] and [RocheCoverLazyGrid] so stepper defaults always match actual columns.
 */
internal val LocalContentPaneWidthDp = compositionLocalOf<Int?> { null }

internal data class GridTileLayoutMetrics(
    val tileWidthDp: Float = DEFAULT_TILE_WIDTH_DP,
    val tileHeightDp: Float = DEFAULT_TILE_WIDTH_DP,
    val horizontalPadding: Dp = BOOKPLATE_GRID_H_PADDING,
) {
    val isCompactWidth: Boolean
        get() = tileWidthDp < COMPACT_TILE_THRESHOLD_DP

    val isMicroWidth: Boolean
        get() = tileWidthDp < MICRO_TILE_WIDTH_THRESHOLD_DP

    val isMicroHeight: Boolean
        get() = tileHeightDp < MICRO_TILE_HEIGHT_THRESHOLD_DP

    val isMicro: Boolean
        get() = isMicroWidth || isMicroHeight

    /**
     * Extra horizontal inset needed by full-width spanning chrome cards/headers inside
     * [LazyVerticalGrid] so they remain anchored at [BOOKPLATE_GRID_H_PADDING] even when tile
     * gutters tighten at dense column counts.
     */
    val fullWidthChromeExtraPadding: Dp
        get() = (BOOKPLATE_GRID_H_PADDING - horizontalPadding).coerceAtLeast(0.dp)
}

internal val LocalGridTileMetrics = compositionLocalOf { GridTileLayoutMetrics() }

internal data class BookplateCaptionTypography(
    val titleFontSize: TextUnit,
    val titleLineHeight: TextUnit,
    val metaFontSize: TextUnit,
    val isMicroWidth: Boolean,
)

@Composable
internal fun rememberBookplateCaptionTypography(): BookplateCaptionTypography {
    val metrics = LocalGridTileMetrics.current
    return remember(metrics.isMicroWidth, metrics.isCompactWidth) {
        when {
            metrics.isMicroWidth ->
                BookplateCaptionTypography(
                    titleFontSize = 10.5.sp,
                    titleLineHeight = 13.5.sp,
                    metaFontSize = 9.5.sp,
                    isMicroWidth = true,
                )
            metrics.isCompactWidth ->
                BookplateCaptionTypography(
                    titleFontSize = 12.sp,
                    titleLineHeight = 15.5.sp,
                    metaFontSize = 10.sp,
                    isMicroWidth = false,
                )
            else ->
                BookplateCaptionTypography(
                    titleFontSize = 13.5.sp,
                    titleLineHeight = 17.5.sp,
                    metaFontSize = 11.sp,
                    isMicroWidth = false,
                )
        }
    }
}

private data class CoverGridSpacingMetrics(
    val horizontalPadding: Dp,
    val horizontalSpacing: Dp,
    val verticalSpacing: Dp,
)

private fun spacingMetricsForTileWidth(
    isCoverWall: Boolean,
    tileWidthDp: Float,
): CoverGridSpacingMetrics =
    when {
        isCoverWall ->
            CoverGridSpacingMetrics(
                horizontalPadding = GALLERY_GRID_SPACING,
                horizontalSpacing = GALLERY_GRID_SPACING,
                verticalSpacing = GALLERY_GRID_SPACING,
            )
        tileWidthDp < MICRO_TILE_WIDTH_THRESHOLD_DP ->
            CoverGridSpacingMetrics(
                horizontalPadding = BOOKPLATE_MICRO_H_PADDING,
                horizontalSpacing = BOOKPLATE_MICRO_H_SPACING,
                verticalSpacing = BOOKPLATE_MICRO_V_SPACING,
            )
        tileWidthDp < COMPACT_TILE_THRESHOLD_DP ->
            CoverGridSpacingMetrics(
                horizontalPadding = BOOKPLATE_COMPACT_H_PADDING,
                horizontalSpacing = BOOKPLATE_COMPACT_H_SPACING,
                verticalSpacing = BOOKPLATE_COMPACT_V_SPACING,
            )
        else ->
            CoverGridSpacingMetrics(
                horizontalPadding = BOOKPLATE_GRID_H_PADDING,
                horizontalSpacing = BOOKPLATE_GRID_H_SPACING,
                verticalSpacing = BOOKPLATE_GRID_V_SPACING,
            )
    }

private fun computePostGutterTileWidthDp(
    containerWidthDp: Float,
    columns: Int,
    spacing: CoverGridSpacingMetrics,
): Float {
    val safeCols = columns.coerceAtLeast(1)
    val totalInsets =
        spacing.horizontalPadding.value * 2f + spacing.horizontalSpacing.value * (safeCols - 1)
    return ((containerWidthDp - totalInsets) / safeCols).coerceAtLeast(1f)
}

private fun resolveGridSpacingAndTileMetrics(
    containerWidthDp: Float,
    columns: Int,
    aspectBucket: CoverAspectBucket,
    isCoverWall: Boolean,
): Pair<CoverGridSpacingMetrics, GridTileLayoutMetrics> {
    val safeCols = columns.coerceAtLeast(1)
    val grossTileWidth = containerWidthDp / safeCols
    val initialSpacing = spacingMetricsForTileWidth(isCoverWall, grossTileWidth)
    val firstPassWidth = computePostGutterTileWidthDp(containerWidthDp, safeCols, initialSpacing)
    val finalSpacing = spacingMetricsForTileWidth(isCoverWall, firstPassWidth)
    val actualTileWidth = computePostGutterTileWidthDp(containerWidthDp, safeCols, finalSpacing)
    val actualTileHeight = (actualTileWidth / aspectBucket.ratio).coerceAtLeast(1f)
    return finalSpacing to
        GridTileLayoutMetrics(
            tileWidthDp = actualTileWidth,
            tileHeightDp = actualTileHeight,
            horizontalPadding = finalSpacing.horizontalPadding,
        )
}

internal fun shouldAutoLoadMoreGrid(
    lastVisibleIndex: Int,
    totalItemsCount: Int,
    hasMore: Boolean,
    isLoadingMore: Boolean,
    prefetchThreshold: Int = DEFAULT_GRID_AUTO_LOAD_PREFETCH_THRESHOLD,
): Boolean {
    if (!hasMore || isLoadingMore) return false
    if (totalItemsCount <= 0 || lastVisibleIndex < 0) return false
    val triggerIndex = (totalItemsCount - 1 - prefetchThreshold.coerceAtLeast(0)).coerceAtLeast(0)
    return lastVisibleIndex >= triggerIndex
}

@Composable
internal fun AutoLoadMoreGridEffect(
    gridState: LazyGridState,
    loadedCount: Int,
    hasMore: Boolean,
    isLoadingMore: Boolean,
    onLoadMore: () -> Unit,
    prefetchThreshold: Int = DEFAULT_GRID_AUTO_LOAD_PREFETCH_THRESHOLD,
) {
    val currentOnLoadMore by rememberUpdatedState(onLoadMore)
    LaunchedEffect(gridState, loadedCount, hasMore, isLoadingMore, prefetchThreshold) {
        if (hasMore && !isLoadingMore && loadedCount > 0) {
            snapshotFlow {
                val layout = gridState.layoutInfo
                val visible = layout.visibleItemsInfo
                val lastVisible = visible.lastOrNull()?.index ?: -1
                val distinctCols = visible.map { it.column }.distinct().size.coerceAtLeast(1)
                val dynamicThreshold =
                    maxOf(prefetchThreshold, distinctCols * PREFETCH_ROW_MULTIPLIER)
                shouldAutoLoadMoreGrid(
                    lastVisibleIndex = lastVisible,
                    totalItemsCount = layout.totalItemsCount,
                    hasMore = hasMore,
                    isLoadingMore = isLoadingMore,
                    prefetchThreshold = dynamicThreshold,
                )
            }
                .distinctUntilChanged()
                .first { it }
            currentOnLoadMore()
        }
    }
}

/**
 * Responsive cover grid shared across Catalog Lists, Feeds Directory, Inbox, Queue, Starred, and
 * Diary, computing column count, content padding, and hairline vs. bookplate gutters from [config]
 * and [aspectBucket].
 */
@Composable
internal fun RocheCoverLazyGrid(
    config: ViewModeConfig,
    aspectBucket: CoverAspectBucket,
    gridState: LazyGridState,
    bottomPadding: Dp,
    testTag: String,
    modifier: Modifier = Modifier,
    gridTopPadding: Dp = 12.dp,
    content: LazyGridScope.() -> Unit,
) {
    val isCoverWall = config.isCoverWall
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val availableWidthDp = maxWidth.value.toInt()
        val columns =
            resolveGridColumnCount(
                availableWidthDp = availableWidthDp,
                config = config,
                aspectBucket = aspectBucket,
            )
        val (spacing, tileMetrics) =
            resolveGridSpacingAndTileMetrics(
                containerWidthDp = maxWidth.value,
                columns = columns,
                aspectBucket = aspectBucket,
                isCoverWall = isCoverWall,
            )
        CompositionLocalProvider(LocalGridTileMetrics provides tileMetrics) {
            LazyVerticalGrid(
                columns = GridCells.Fixed(columns),
                state = gridState,
                contentPadding =
                    coverGridContentPadding(
                        isCoverWall = isCoverWall,
                        bottomPadding = bottomPadding,
                        gridTopPadding = gridTopPadding,
                        horizontalPadding = spacing.horizontalPadding,
                    ),
                horizontalArrangement = Arrangement.spacedBy(spacing.horizontalSpacing),
                verticalArrangement = Arrangement.spacedBy(spacing.verticalSpacing),
                modifier = Modifier.fillMaxSize().testTag(testTag),
                content = content,
            )
        }
    }
}

private data class CoverArtworkBorders(
    val shared: Modifier,
    val fallbackOnly: Modifier,
    val loadedOnly: Modifier,
)

private fun resolveCoverArtworkBorders(
    showBorderWhenLoaded: Boolean,
    showBorderWhenFallback: Boolean,
    borderStroke: Color,
    shape: Shape,
): CoverArtworkBorders {
    val borderMod = Modifier.border(0.75.dp, borderStroke, shape)
    return CoverArtworkBorders(
        shared = if (showBorderWhenLoaded && showBorderWhenFallback) borderMod else Modifier,
        fallbackOnly = if (!showBorderWhenLoaded && showBorderWhenFallback) borderMod else Modifier,
        loadedOnly = if (showBorderWhenLoaded && !showBorderWhenFallback) borderMod else Modifier,
    )
}

@Composable
internal fun CoverArtworkFrame(
    aspectRatio: Float,
    painter: Painter?,
    fallbackContent: @Composable BoxScope.() -> Unit,
    modifier: Modifier = Modifier,
    shape: Shape = RocheShapes.Control,
    contentScale: ContentScale = ContentScale.Crop,
    alignment: Alignment = Alignment.Center,
    showBorderWhenLoaded: Boolean = true,
    showBorderWhenFallback: Boolean = true,
    borderColorOverride: Color? = null,
    artworkAlpha: Float = 1f,
    skipFadeIn: Boolean = false,
    overlayContent: (@Composable BoxScope.() -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    val isPainterLoaded = painter != null
    val imageAlphaState =
        rememberImageFadeAlphaState(
            key = Unit,
            isLoaded = isPainterLoaded,
            skipFadeIn = skipFadeIn,
        )
    val showFallback =
        rememberShouldRenderImageFallback(
            imageAlphaState = imageAlphaState,
            isLoaded = isPainterLoaded,
            skipFadeIn = skipFadeIn,
        )
    val borders =
        resolveCoverArtworkBorders(
            showBorderWhenLoaded = showBorderWhenLoaded,
            showBorderWhenFallback = showBorderWhenFallback,
            borderStroke = borderColorOverride ?: colors.border.copy(alpha = 0.7f),
            shape = shape,
        )
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .fillMaxWidth()
                .aspectRatio(aspectRatio)
                .clip(shape)
                .background(colors.surfaceElevated)
                .then(borders.shared),
    ) {
        CoverArtworkLayers(
            painter = painter,
            showFallback = showFallback,
            imageAlphaState = imageAlphaState,
            artworkAlpha = artworkAlpha,
            contentScale = contentScale,
            alignment = alignment,
            borders = borders,
            content = fallbackContent,
        )
        overlayContent?.invoke(this)
    }
}

@Composable
private fun CoverArtworkLayers(
    painter: Painter?,
    showFallback: Boolean,
    imageAlphaState: State<Float>,
    artworkAlpha: Float,
    contentScale: ContentScale,
    alignment: Alignment,
    borders: CoverArtworkBorders,
    content: @Composable BoxScope.() -> Unit,
) {
    if (showFallback) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.fillMaxSize()
                    .graphicsLayer {
                        alpha = ((1f - imageAlphaState.value) * artworkAlpha).coerceIn(0f, 1f)
                    }
                    .then(borders.fallbackOnly),
            content = content,
        )
    }
    if (painter != null) {
        Image(
            painter = painter,
            contentDescription = null,
            contentScale = contentScale,
            alignment = alignment,
            modifier =
                Modifier.fillMaxSize()
                    .graphicsLayer {
                        alpha = (artworkAlpha * imageAlphaState.value).coerceIn(0f, 1f)
                    }
                    .then(borders.loadedOnly),
        )
    }
}

internal const val DEFAULT_COVER_LONG_CLICK_LABEL = "More entry actions"

@OptIn(ExperimentalFoundationApi::class)
internal fun Modifier.coverTileInteraction(
    testTag: String,
    accessibilityLabel: String,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onLongClickLabel: String = DEFAULT_COVER_LONG_CLICK_LABEL,
): Modifier =
    combinedClickable(
            onClick = onClick,
            onLongClick = onLongClick,
            onLongClickLabel = onLongClickLabel,
        )
        .semantics {
            role = Role.Button
            contentDescription = accessibilityLabel
        }
        .testTag(testTag)

private fun resolveSleeveVerticalPadding(
    requested: Dp,
    metrics: GridTileLayoutMetrics,
    microHeightFraction: Float,
): Dp =
    when {
        metrics.isMicroHeight -> minOf(requested, (metrics.tileHeightDp * microHeightFraction).dp)
        metrics.isMicro && requested == 8.dp -> 4.dp
        else -> requested
    }

/**
 * Archival typographic sleeve rendered inside cover-wall tiles (when labels are hidden) whenever
 * cover artwork is absent or fails to load, ensuring no tile ever collapses into a blank box.
 */
@Composable
internal fun ArchivalTypographicSleeve(
    kicker: String,
    title: String,
    creator: String,
    modifier: Modifier = Modifier,
    topPadding: Dp = 8.dp,
    bottomPadding: Dp = 8.dp,
    topEndPadding: Dp = 0.dp,
) {
    val colors = LocalRocheColors.current
    val metrics = LocalGridTileMetrics.current
    val isMicro = metrics.isMicro
    val horizontalPad = if (isMicro) 4.dp else 8.dp
    val effectiveTop = resolveSleeveVerticalPadding(topPadding, metrics, MICRO_SLEEVE_TOP_FRACTION)
    val effectiveBottom =
        resolveSleeveVerticalPadding(bottomPadding, metrics, MICRO_SLEEVE_BOTTOM_FRACTION)
    val effectiveTopEnd = if (isMicro) 0.dp else topEndPadding
    Column(
        modifier =
            modifier
                .fillMaxSize()
                .padding(
                    start = horizontalPad,
                    top = effectiveTop,
                    end = horizontalPad + effectiveTopEnd,
                    bottom = effectiveBottom,
                )
                .clearAndSetSemantics {}
    ) {
        if (kicker.isNotBlank() && !isMicro) {
            Text(
                text = kicker.uppercase(),
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 8.5.sp,
                lineHeight = 11.sp,
                letterSpacing = 0.6.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else {
            Spacer(modifier = Modifier.height(1.dp))
        }
        Box(
            modifier =
                Modifier.weight(1f).fillMaxWidth().padding(top = if (isMicro) 1.dp else 4.dp),
            contentAlignment = Alignment.BottomStart,
        ) {
            ArchivalSleeveTitleBlock(title = title, creator = creator, isMicro = isMicro)
        }
    }
}

@Composable
private fun ArchivalSleeveTitleBlock(
    title: String,
    creator: String,
    isMicro: Boolean,
) {
    val colors = LocalRocheColors.current
    val formattedTitle = remember(title) { formatInlineMathAnnotated(title) }
    val cleanCreator = remember(creator) { stripInlineMathDelimiters(creator) }
    Column(verticalArrangement = Arrangement.spacedBy(if (isMicro) 1.dp else 2.dp)) {
        Text(
            text = formattedTitle,
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = if (isMicro) 9.5.sp else 12.5.sp,
            lineHeight = if (isMicro) 11.5.sp else 15.5.sp,
            fontWeight = FontWeight.Normal,
            maxLines = if (isMicro) 2 else 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (cleanCreator.isNotBlank() && !isMicro) {
            Text(
                text = cleanCreator,
                color = colors.textMuted,
                fontSize = 10.sp,
                lineHeight = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Quiet editorial monogram/emblem plate for missing artwork when labels are visible directly
 * beneath the frame.
 */
@Composable
internal fun GridMonogramArtworkFallback(
    title: String,
    modifier: Modifier = Modifier,
    kind: EntryKind? = null,
) {
    val colors = LocalRocheColors.current
    val headlineFamily = currentHeadlineFontFamily()
    val isMicro = LocalGridTileMetrics.current.isMicro
    val monogram = remember(title, kind) { extractEditorialMonogram(title, kind) }
    Column(
        modifier =
            modifier.fillMaxSize().padding(if (isMicro) 4.dp else 10.dp).clearAndSetSemantics {},
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = monogram,
            color = colors.textMuted,
            fontFamily = headlineFamily,
            fontStyle = FontStyle.Italic,
            fontSize = if (isMicro) 17.sp else 26.sp,
            maxLines = 1,
        )
        if (kind != null && !isMicro) {
            Text(
                text = kind.displayLabel.uppercase(),
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 8.5.sp,
                letterSpacing = 0.7.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun extractEditorialMonogram(title: String, kind: EntryKind?): String {
    val cleaned = stripInlineMathDelimiters(title).trim()
    val firstLetter = cleaned.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString()
    if (firstLetter != null) return firstLetter
    return when (kind) {
        EntryKind.ALBUM,
        EntryKind.SONG,
        EntryKind.ARTIST -> "♪"
        EntryKind.MOVIE,
        EntryKind.TV,
        EntryKind.VIDEO -> "▶"
        else -> "§"
    }
}

/**
 * Thin full-width editorial section header used inside `LazyVerticalGrid` (`GridItemSpan`) for Tier
 * groupings (`S`, `A`, `B`, `C`, `D`, `Unranked`) and archived feed sections.
 */
@Composable
internal fun GalleryEditorialSectionHeader(
    label: String,
    count: Int,
    modifier: Modifier = Modifier,
    tier: Char? = null,
    isFirst: Boolean = false,
    horizontalPadding: Dp = 10.dp,
) {
    val colors = LocalRocheColors.current
    val itemNoun = if (count == 1) "item" else "items"
    val sectionTitle = if (tier != null) "$tier tier" else label
    val headingDescription = "$sectionTitle, ${formatIntegerCount(count)} $itemNoun"

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(
                    start = horizontalPadding,
                    end = horizontalPadding,
                    top = if (isFirst) 6.dp else 12.dp,
                    bottom = 4.dp,
                )
                .semantics(mergeDescendants = true) {
                    heading()
                    contentDescription = headingDescription
                },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (tier != null) {
            TierBadgePill(tier = tier, modifier = Modifier.clearAndSetSemantics {})
        } else {
            Text(
                text = label.uppercase(),
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.8.sp,
                maxLines = 1,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
        Text(
            text = formatIntegerCount(count),
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            maxLines = 1,
            modifier = Modifier.clearAndSetSemantics {},
        )
        RocheHairlineDivider(modifier = Modifier.weight(1f))
    }
}

@Composable
internal fun CoverDurationBadge(
    durationText: String,
    modifier: Modifier = Modifier,
) {
    val isMicro = LocalGridTileMetrics.current.isMicro
    Text(
        text = durationText,
        color = Color.White,
        fontFamily = FontFamily.Monospace,
        fontSize = if (isMicro) 8.5.sp else 9.5.sp,
        lineHeight = if (isMicro) 10.sp else 11.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        modifier =
            modifier
                .padding(if (isMicro) 2.5.dp else 4.dp)
                .clip(RocheShapes.Pill)
                .background(COVER_DURATION_SCRIM)
                .padding(horizontal = if (isMicro) 4.dp else 5.dp, vertical = 1.5.dp)
                .clearAndSetSemantics {},
    )
}

@Composable
internal fun CoverProgressHairline(
    progressFraction: Float,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val clamped = progressFraction.coerceIn(0.03f, 1f)
    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .height(2.5.dp)
                .background(COVER_PROGRESS_TRACK)
                .clearAndSetSemantics {}
    ) {
        Box(modifier = Modifier.fillMaxWidth(clamped).height(2.5.dp).background(colors.accentBlue))
    }
}

@Composable
internal fun CoverUnreadCountPill(
    unreadCount: Int,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val isMicro = LocalGridTileMetrics.current.isMicroWidth
    val label =
        if (unreadCount > MAX_UNREAD_BADGE_COUNT) {
            "$MAX_UNREAD_BADGE_COUNT+"
        } else {
            unreadCount.toString()
        }
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .padding(if (isMicro) 3.dp else 5.dp)
                .widthIn(min = if (isMicro) 16.dp else 20.dp)
                .clip(RocheShapes.Pill)
                .background(colors.accentBlueFilled)
                .padding(horizontal = if (isMicro) 3.5.dp else 5.dp, vertical = 1.dp)
                .clearAndSetSemantics {},
    ) {
        Text(
            text = label,
            color = Color.White,
            fontFamily = FontFamily.Monospace,
            fontSize = if (isMicro) 8.5.sp else 10.sp,
            lineHeight = if (isMicro) 10.sp else 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
internal fun CoverStatusDot(
    color: Color,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val isMicro = LocalGridTileMetrics.current.isMicroWidth
    Box(
        modifier =
            modifier
                .padding(if (isMicro) 3.dp else 5.dp)
                .size(if (isMicro) 7.dp else 8.dp)
                .clip(CircleShape)
                .background(color)
                .border(1.dp, colors.background, CircleShape)
                .clearAndSetSemantics {}
    )
}

internal fun coverGridContentPadding(
    isCoverWall: Boolean,
    bottomPadding: Dp,
    gridTopPadding: Dp = BOOKPLATE_GRID_TOP_PADDING,
    horizontalPadding: Dp = BOOKPLATE_GRID_H_PADDING,
): PaddingValues =
    if (isCoverWall) {
        PaddingValues(
            start = GALLERY_GRID_SPACING,
            end = GALLERY_GRID_SPACING,
            top = GALLERY_GRID_SPACING,
            bottom = bottomPadding,
        )
    } else {
        PaddingValues(
            start = horizontalPadding,
            end = horizontalPadding,
            top = gridTopPadding,
            bottom = bottomPadding,
        )
    }
