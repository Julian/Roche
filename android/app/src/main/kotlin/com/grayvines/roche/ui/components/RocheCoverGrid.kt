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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImagePainter
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.CoverAspectBucket
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.resolveGridColumnCount
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first

private const val DEFAULT_GRID_AUTO_LOAD_PREFETCH_THRESHOLD = 8
private const val MAX_UNREAD_BADGE_COUNT = 99
private val COVER_DURATION_SCRIM = Color(0xD9000000)
private val COVER_PROGRESS_TRACK = Color(0x66000000)
private val BOOKPLATE_GRID_H_PADDING = 14.dp
internal val BOOKPLATE_GRID_TOP_PADDING = 12.dp
internal val GALLERY_SECTION_H_PADDING = 10.dp
internal val GALLERY_GRID_SPACING = 2.5.dp
internal val BOOKPLATE_GRID_H_SPACING = 12.dp
internal val BOOKPLATE_GRID_V_SPACING = 14.dp
internal val GALLERY_TILE_SHAPE: Shape = RectangleShape
internal val PORTRAIT_FOCAL_ALIGNMENT = BiasAlignment(0f, -0.55f)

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
                val lastVisible = layout.visibleItemsInfo.lastOrNull()?.index ?: -1
                shouldAutoLoadMoreGrid(
                    lastVisibleIndex = lastVisible,
                    totalItemsCount = layout.totalItemsCount,
                    hasMore = hasMore,
                    isLoadingMore = isLoadingMore,
                    prefetchThreshold = prefetchThreshold,
                )
            }
                .distinctUntilChanged()
                .first { it }
            currentOnLoadMore()
        }
    }
}

/**
 * Responsive cover grid shared across Catalog Lists, Feeds Directory, and Inbox streams, computing
 * column count, content padding, and hairline vs. bookplate gutters from [viewMode] and
 * [aspectBucket].
 */
@Composable
internal fun RocheCoverLazyGrid(
    viewMode: DisplayViewMode,
    aspectBucket: CoverAspectBucket,
    gridState: LazyGridState,
    bottomPadding: Dp,
    testTag: String,
    modifier: Modifier = Modifier,
    gridTopPadding: Dp = 12.dp,
    content: LazyGridScope.() -> Unit,
) {
    val isGallery = viewMode == DisplayViewMode.GALLERY
    val hSpacing = if (isGallery) GALLERY_GRID_SPACING else BOOKPLATE_GRID_H_SPACING
    val vSpacing = if (isGallery) GALLERY_GRID_SPACING else BOOKPLATE_GRID_V_SPACING
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val columns =
            resolveGridColumnCount(
                availableWidthDp = maxWidth.value.toInt(),
                mode = viewMode,
                aspectBucket = aspectBucket,
            )
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            state = gridState,
            contentPadding = coverGridContentPadding(isGallery, bottomPadding, gridTopPadding),
            horizontalArrangement = Arrangement.spacedBy(hSpacing),
            verticalArrangement = Arrangement.spacedBy(vSpacing),
            modifier = Modifier.fillMaxSize().testTag(testTag),
            content = content,
        )
    }
}

@Composable
internal fun CoverArtworkFrame(
    aspectRatio: Float,
    painter: AsyncImagePainter?,
    fallbackContent: @Composable BoxScope.() -> Unit,
    modifier: Modifier = Modifier,
    shape: Shape = RocheShapes.Card,
    contentScale: ContentScale = ContentScale.Crop,
    alignment: Alignment = Alignment.Center,
    showBorderWhenLoaded: Boolean = true,
    showBorderWhenFallback: Boolean = true,
    artworkAlpha: Float = 1f,
    overlayContent: (@Composable BoxScope.() -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    val isPainterLoaded =
        if (painter != null) {
            painter.state.collectAsState().value is AsyncImagePainter.State.Success
        } else {
            false
        }
    val shouldDrawBorder = if (isPainterLoaded) showBorderWhenLoaded else showBorderWhenFallback
    val borderMod = if (shouldDrawBorder) Modifier.border(1.dp, colors.border, shape) else Modifier
    val contentAlphaMod = if (artworkAlpha < 1f) Modifier.alpha(artworkAlpha) else Modifier
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .fillMaxWidth()
                .aspectRatio(aspectRatio)
                .clip(shape)
                .background(colors.surfaceElevated)
                .then(borderMod),
    ) {
        if (painter != null && isPainterLoaded) {
            Image(
                painter = painter,
                contentDescription = null,
                contentScale = contentScale,
                alignment = alignment,
                modifier = Modifier.fillMaxSize().then(contentAlphaMod),
            )
        } else if (artworkAlpha < 1f) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.fillMaxSize().alpha(artworkAlpha),
                content = fallbackContent,
            )
        } else {
            fallbackContent()
        }
        overlayContent?.invoke(this)
    }
}

private const val DEFAULT_COVER_LONG_CLICK_LABEL = "More entry actions"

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

/**
 * Archival typographic sleeve rendered inside `GALLERY` tiles when cover artwork is absent or fails
 * to load, ensuring no tile ever collapses into an anonymous blank box.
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
    Column(
        modifier =
            modifier
                .fillMaxSize()
                .padding(
                    start = 8.dp,
                    top = topPadding,
                    end = 8.dp + topEndPadding,
                    bottom = bottomPadding,
                )
                .clearAndSetSemantics {}
    ) {
        if (kicker.isNotBlank()) {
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
            modifier = Modifier.weight(1f).fillMaxWidth().padding(top = 4.dp),
            contentAlignment = Alignment.BottomStart,
        ) {
            ArchivalSleeveTitleBlock(title = title, creator = creator)
        }
    }
}

@Composable
private fun ArchivalSleeveTitleBlock(title: String, creator: String) {
    val colors = LocalRocheColors.current
    val formattedTitle = remember(title) { formatInlineMathAnnotated(title) }
    val cleanCreator = remember(creator) { stripInlineMathDelimiters(creator) }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = formattedTitle,
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 12.5.sp,
            lineHeight = 15.5.sp,
            fontWeight = FontWeight.Normal,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (cleanCreator.isNotBlank()) {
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
 * Quiet editorial monogram/emblem plate for missing artwork in `GRID` mode, where the title and
 * creator are already printed directly beneath the frame.
 */
@Composable
internal fun GridMonogramArtworkFallback(
    title: String,
    modifier: Modifier = Modifier,
    kind: EntryKind? = null,
) {
    val colors = LocalRocheColors.current
    val headlineFamily = currentHeadlineFontFamily()
    val monogram = remember(title, kind) { extractEditorialMonogram(title, kind) }
    Column(
        modifier = modifier.fillMaxSize().padding(10.dp).clearAndSetSemantics {},
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = monogram,
            color = colors.textMuted,
            fontFamily = headlineFamily,
            fontStyle = FontStyle.Italic,
            fontSize = 26.sp,
            maxLines = 1,
        )
        if (kind != null) {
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
        HorizontalDivider(
            color = colors.border,
            thickness = 1.dp,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
internal fun CoverDurationBadge(
    durationText: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = durationText,
        color = Color.White,
        fontFamily = FontFamily.Monospace,
        fontSize = 9.5.sp,
        lineHeight = 11.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        modifier =
            modifier
                .padding(4.dp)
                .clip(RocheShapes.Pill)
                .background(COVER_DURATION_SCRIM)
                .padding(horizontal = 5.dp, vertical = 1.5.dp)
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
                .padding(5.dp)
                .widthIn(min = 20.dp)
                .clip(RocheShapes.Pill)
                .background(colors.accentBlueFilled)
                .padding(horizontal = 5.dp, vertical = 1.5.dp)
                .clearAndSetSemantics {},
    ) {
        Text(
            text = label,
            color = Color.White,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            lineHeight = 12.sp,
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
    Box(
        modifier =
            modifier
                .padding(5.dp)
                .size(8.dp)
                .clip(CircleShape)
                .background(color)
                .border(1.dp, colors.background, CircleShape)
                .clearAndSetSemantics {}
    )
}

internal fun coverGridContentPadding(
    isGallery: Boolean,
    bottomPadding: Dp,
    gridTopPadding: Dp = BOOKPLATE_GRID_TOP_PADDING,
): PaddingValues =
    if (isGallery) {
        PaddingValues(
            start = GALLERY_GRID_SPACING,
            end = GALLERY_GRID_SPACING,
            top = GALLERY_GRID_SPACING,
            bottom = bottomPadding,
        )
    } else {
        PaddingValues(
            start = BOOKPLATE_GRID_H_PADDING,
            end = BOOKPLATE_GRID_H_PADDING,
            top = gridTopPadding,
            bottom = bottomPadding,
        )
    }
