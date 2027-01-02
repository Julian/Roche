@file:Suppress("MagicNumber")

package com.grayvines.roche.ui.boards

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.isArxivPaperUrl
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.CoverAspectBucket
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ViewModeConfig
import com.grayvines.roche.model.inferContentType
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.playback.smarttube.shouldCastVideoToSmartTube
import com.grayvines.roche.ui.components.ArchivalTypographicSleeve
import com.grayvines.roche.ui.components.AutoLoadMoreGridEffect
import com.grayvines.roche.ui.components.CoverArtworkFrame
import com.grayvines.roche.ui.components.CoverStatusDot
import com.grayvines.roche.ui.components.GALLERY_TILE_SHAPE
import com.grayvines.roche.ui.components.GridMonogramArtworkFallback
import com.grayvines.roche.ui.components.LoadedImageState
import com.grayvines.roche.ui.components.LocalGridTileMetrics
import com.grayvines.roche.ui.components.LocalOnOpenVideo
import com.grayvines.roche.ui.components.LocalSmartTubeConnected
import com.grayvines.roche.ui.components.RocheCoverLazyGrid
import com.grayvines.roche.ui.components.RocheLoadingMoreFooter
import com.grayvines.roche.ui.components.SINGLE_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.SiteFaviconBadge
import com.grayvines.roche.ui.components.StarIcon
import com.grayvines.roche.ui.components.coverTileInteraction
import com.grayvines.roche.ui.components.rememberBookplateCaptionTypography
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.components.rememberGridCoverState
import com.grayvines.roche.ui.components.replaceAccessibilityTitle
import com.grayvines.roche.ui.components.rocheAnimateItem
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

private val BOARD_RANK_SCRIM = Color(0xCC141413)
private const val BOARD_STORY_LONG_CLICK_LABEL = "More story actions"

private fun formatBoardRankLabel(rank: Int): String = "#$rank"

private fun inferBoardFallbackEntryKind(url: String): EntryKind =
    when (inferContentType(url)) {
        ContentType.VIDEO -> EntryKind.VIDEO
        ContentType.PDF -> EntryKind.PAPER
        ContentType.EPUB -> EntryKind.BOOK
        else -> if (isArxivPaperUrl(url)) EntryKind.PAPER else EntryKind.ARTICLE
    }

@Composable
internal fun BoardsStoryCoverGrid(
    state: BoardsUiState,
    activeBoard: BoardSummary,
    stream: VisibleBoardStream,
    config: ViewModeConfig,
    onAction: (MainAction) -> Unit,
    gridState: LazyGridState? = null,
) {
    val resolvedGridState =
        gridState ?: key(activeBoard.id, state.streamFilter) { rememberLazyGridState() }
    val isCoverWall = config.isCoverWall
    val isUnfilteredActive =
        state.filterQuery.isBlank() && state.streamFilter == BoardStreamFilter.ACTIVE
    val isInitialBoardLoad =
        stream.items.isEmpty() && isUnfilteredActive && activeBoard.id in state.refreshingBoardIds
    val canAutoLoadMore =
        isUnfilteredActive &&
            !isInitialBoardLoad &&
            (stream.hasMoreLocalBuffer || stream.canLoadMoreLive) &&
            stream.loadMoreError.isNullOrBlank()
    AutoLoadMoreGridEffect(
        gridState = resolvedGridState,
        loadedCount = stream.items.size,
        hasMore = canAutoLoadMore,
        isLoadingMore = stream.isLoadingMore,
        onLoadMore = { onAction(MainAction.LoadMoreBoardItems(activeBoard.id)) },
    )
    RocheCoverLazyGrid(
        config = config,
        aspectBucket = CoverAspectBucket.LANDSCAPE,
        gridState = resolvedGridState,
        bottomPadding = SINGLE_FAB_LIST_BOTTOM_PADDING,
        testTag = if (isCoverWall) "boards_gallery_grid" else "boards_cover_grid",
    ) {
        boardCoverGridBanners(activeBoard = activeBoard, onAction = onAction)
        boardCoverGridBody(
            state = state,
            activeBoard = activeBoard,
            stream = stream,
            isInitialBoardLoad = isInitialBoardLoad,
            isCoverWall = isCoverWall,
            onAction = onAction,
        )
        if (isUnfilteredActive && !isInitialBoardLoad) {
            boardCoverGridFooter(activeBoard = activeBoard, stream = stream, onAction = onAction)
        }
    }
}

private fun LazyGridScope.boardCoverGridBanners(
    activeBoard: BoardSummary,
    onAction: (MainAction) -> Unit,
) {
    if (activeBoard.isPaused) {
        item(key = "board_grid_paused", span = { GridItemSpan(maxLineSpan) }) {
            BoardPausedBanner(
                board = activeBoard,
                onResume = { onAction(MainAction.UpdateBoard(activeBoard.id, isActive = true)) },
            )
        }
    }
    val err = activeBoard.lastError?.trim()?.takeIf { it.isNotEmpty() }
    if (err != null) {
        item(key = "board_grid_error", span = { GridItemSpan(maxLineSpan) }) {
            BoardErrorBanner(
                errorMessage = err,
                onRetry = { onAction(MainAction.RefreshBoard(activeBoard.id)) },
            )
        }
    }
}

private fun LazyGridScope.boardCoverGridBody(
    state: BoardsUiState,
    activeBoard: BoardSummary,
    stream: VisibleBoardStream,
    isInitialBoardLoad: Boolean,
    isCoverWall: Boolean,
    onAction: (MainAction) -> Unit,
) {
    when {
        isInitialBoardLoad -> {
            item(key = "board_grid_initial_loading", span = { GridItemSpan(maxLineSpan) }) {
                BoardInitialLoadingCard(boardTitle = activeBoard.title)
            }
        }
        stream.items.isEmpty() -> {
            item(key = "board_grid_empty", span = { GridItemSpan(maxLineSpan) }) {
                BoardStreamEmptyCard(
                    board = activeBoard,
                    streamFilter = state.streamFilter,
                    filterQuery = state.filterQuery,
                    dismissedCount = stream.dismissedCount,
                    onAction = onAction,
                )
            }
        }
        else -> {
            items(
                items = stream.items,
                key = { item -> "${item.boardId}:${item.externalId}" },
            ) { item ->
                Box(modifier = Modifier.rocheAnimateItem(this)) {
                    BoardCoverGridTileHost(
                        boardId = activeBoard.id,
                        item = item,
                        isCoverWall = isCoverWall,
                        onAction = onAction,
                    )
                }
            }
        }
    }
}

private fun LazyGridScope.boardCoverGridFooter(
    activeBoard: BoardSummary,
    stream: VisibleBoardStream,
    onAction: (MainAction) -> Unit,
) {
    val loadErr = stream.loadMoreError
    when {
        stream.isLoadingMore -> {
            item(key = "board_grid_loading_more", span = { GridItemSpan(maxLineSpan) }) {
                RocheLoadingMoreFooter(isLoadingMore = true)
            }
        }
        !loadErr.isNullOrBlank() -> {
            item(key = "board_grid_load_more_error", span = { GridItemSpan(maxLineSpan) }) {
                BoardLoadMoreErrorFooter(
                    errorMessage = loadErr,
                    onRetry = { onAction(MainAction.LoadMoreBoardItems(activeBoard.id)) },
                )
            }
        }
    }
}

@Composable
private fun BoardCoverGridTileHost(
    boardId: String,
    item: BoardItemView,
    isCoverWall: Boolean,
    onAction: (MainAction) -> Unit,
) {
    val previewThumb = rememberBoardPreviewThumbnail(item.url, item.thumbnailUrl)
    val deArrow = rememberDeArrowUi(item.url, item.title, previewThumb)
    val imageState =
        rememberGridCoverState(
            thumbnailUrl = deArrow.primaryThumbnailUrl,
            fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
            preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
            contentScale = ContentScale.Crop,
        )
    val baseAccessibility = remember(item) { buildBoardTileContentDescription(item) }
    val accessibilityLabel =
        replaceAccessibilityTitle(baseAccessibility, item.title, deArrow.displayTitle)
    val isSmartTubeConnected = LocalSmartTubeConnected.current
    val onOpenVideo = LocalOnOpenVideo.current
    val onOpen = {
        openBoardStoryItem(
            boardId = boardId,
            item = item,
            onAction = onAction,
            isSmartTubeConnected = isSmartTubeConnected,
            onOpenVideo = onOpenVideo,
        )
    }
    val onLongPress = {
        onAction(MainAction.OpenBoardStoryContextSheet(boardId, item.externalId, item))
    }
    val testTag = "board_story_tile_${item.externalId}"

    if (isCoverWall) {
        BoardCoverGalleryTile(
            item = item,
            displayTitle = deArrow.displayTitle,
            imageState = imageState,
            testTag = testTag,
            accessibilityLabel = accessibilityLabel,
            onClick = onOpen,
            onLongClick = onLongPress,
        )
    } else {
        BoardCoverBookplateTile(
            item = item,
            displayTitle = deArrow.displayTitle,
            imageState = imageState,
            testTag = testTag,
            accessibilityLabel = accessibilityLabel,
            onClick = onOpen,
            onLongClick = onLongPress,
        )
    }
}

@Composable
private fun BoardCoverBookplateTile(
    item: BoardItemView,
    displayTitle: String,
    imageState: LoadedImageState,
    testTag: String,
    accessibilityLabel: String,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(5.dp),
        modifier =
            Modifier.fillMaxWidth()
                .clip(RocheShapes.Control)
                .coverTileInteraction(
                    testTag = testTag,
                    accessibilityLabel = accessibilityLabel,
                    onClick = onClick,
                    onLongClick = onLongClick,
                    onLongClickLabel = BOARD_STORY_LONG_CLICK_LABEL,
                ),
    ) {
        CoverArtworkFrame(
            aspectRatio = CoverAspectBucket.LANDSCAPE.ratio,
            painter = imageState.painter,
            skipFadeIn = imageState.skipFadeIn,
            shape = RocheShapes.Control,
            contentScale = ContentScale.Crop,
            fallbackContent = {
                GridMonogramArtworkFallback(
                    title = displayTitle,
                    kind = inferBoardFallbackEntryKind(item.url),
                )
            },
            overlayContent = {
                BoardCoverOverlays(item = item, showUnseenCornerDot = false)
            },
        )
        BoardCoverCaptionBlock(item = item, displayTitle = displayTitle)
    }
}

@Composable
private fun BoardCoverGalleryTile(
    item: BoardItemView,
    displayTitle: String,
    imageState: LoadedImageState,
    testTag: String,
    accessibilityLabel: String,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val isUnseen = !item.isSeen && !item.isFinished
    val kicker =
        remember(item.rank, item.displayDomain, item.formattedPublishedLabel) {
            listOfNotNull(
                    formatBoardRankLabel(item.rank),
                    item.displayDomain.takeIf { it.isNotBlank() },
                    item.formattedPublishedLabel.takeIf { it.isNotBlank() },
                )
                .joinToString(" · ")
        }
    CoverArtworkFrame(
        aspectRatio = CoverAspectBucket.LANDSCAPE.ratio,
        painter = imageState.painter,
        skipFadeIn = imageState.skipFadeIn,
        shape = GALLERY_TILE_SHAPE,
        contentScale = ContentScale.Crop,
        showBorderWhenLoaded = false,
        showBorderWhenFallback = true,
        modifier =
            Modifier.coverTileInteraction(
                testTag = testTag,
                accessibilityLabel = accessibilityLabel,
                onClick = onClick,
                onLongClick = onLongClick,
                onLongClickLabel = BOARD_STORY_LONG_CLICK_LABEL,
            ),
        fallbackContent = {
            ArchivalTypographicSleeve(
                kicker = kicker,
                title = displayTitle,
                creator = item.author.orEmpty(),
                topEndPadding = if (isUnseen) 14.dp else 0.dp,
            )
        },
        overlayContent = {
            BoardCoverOverlays(item = item, showUnseenCornerDot = true)
        },
    )
}

@Composable
private fun BoxScope.BoardCoverOverlays(
    item: BoardItemView,
    showUnseenCornerDot: Boolean,
) {
    val colors = LocalRocheColors.current
    val isMicro = LocalGridTileMetrics.current.isMicro
    val isUnseen = !item.isSeen && !item.isFinished
    Text(
        text = formatBoardRankLabel(item.rank),
        color = Color.White,
        fontFamily = FontFamily.Monospace,
        fontSize = if (isMicro) 8.5.sp else 9.5.sp,
        lineHeight = if (isMicro) 10.sp else 11.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        modifier =
            Modifier.align(Alignment.TopStart)
                .padding(if (isMicro) 3.dp else 5.dp)
                .clip(RocheShapes.Pill)
                .background(BOARD_RANK_SCRIM)
                .padding(horizontal = if (isMicro) 4.dp else 5.dp, vertical = 1.5.dp)
                .clearAndSetSemantics {},
    )
    if (showUnseenCornerDot && isUnseen) {
        CoverStatusDot(color = colors.accentBlue, modifier = Modifier.align(Alignment.TopEnd))
    }
}

@Composable
private fun BoardCoverCaptionBlock(
    item: BoardItemView,
    displayTitle: String,
) {
    val captionType = rememberBookplateCaptionTypography()
    val metaLine =
        remember(item.displayDomain, item.score, item.commentCount, item.formattedPublishedLabel) {
            buildBoardCoverMetaLine(item)
        }
    Column(
        verticalArrangement = Arrangement.spacedBy(3.dp),
        modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
    ) {
        BoardCoverCaptionTitleRow(
            item = item,
            displayTitle = displayTitle,
            captionType = captionType,
        )
        BoardCoverCaptionMetaRow(
            item = item,
            metaLine = metaLine,
            captionType = captionType,
        )
    }
}

@Composable
private fun BoardCoverCaptionTitleRow(
    item: BoardItemView,
    displayTitle: String,
    captionType: com.grayvines.roche.ui.components.BookplateCaptionTypography,
) {
    val colors = LocalRocheColors.current
    val isUnseen = !item.isSeen && !item.isFinished
    val titleColor =
        if (item.isSeen || item.isFinished) colors.textSecondary else colors.textPrimary
    Row(
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.Top,
    ) {
        if (isUnseen) {
            Box(
                modifier =
                    Modifier.padding(top = if (captionType.isMicroWidth) 4.dp else 6.dp)
                        .size(5.5.dp)
                        .clip(CircleShape)
                        .background(colors.accentBlue)
            )
        }
        Text(
            text = remember(displayTitle) { formatInlineMathAnnotated(displayTitle) },
            color = titleColor,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = captionType.titleFontSize,
            lineHeight = captionType.titleLineHeight,
            fontWeight = FontWeight.Normal,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun BoardCoverCaptionMetaRow(
    item: BoardItemView,
    metaLine: String,
    captionType: com.grayvines.roche.ui.components.BookplateCaptionTypography,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!item.isSelfPost && item.displayDomain.isNotBlank()) {
            SiteFaviconBadge(
                faviconCandidates = item.linkedFeedFaviconCandidates,
                domain = item.displayDomain,
                title = item.displayDomain,
                feedType = item.linkedFeedType,
                size = 12.dp,
            )
        }
        Text(
            text = metaLine,
            color = colors.textMuted,
            fontSize = captionType.metaFontSize,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (item.isStarred) {
            StarIcon(tint = colors.accentEcru, isStarred = true, size = 11.dp)
        }
    }
}

private fun buildBoardCoverMetaLine(item: BoardItemView): String = buildList {
    if (!item.isSelfPost && item.displayDomain.isNotBlank()) {
        add(item.displayDomain)
    }
    item.score?.let { add("${it}pt") }
    item.commentCount?.takeIf { it > 0 }?.let { add("${it}c") }
    item.formattedPublishedLabel.takeIf { it.isNotBlank() }?.let(::add)
}
    .joinToString(" · ")

private fun buildBoardTileContentDescription(item: BoardItemView): String = buildList {
    add(formatBoardRankLabel(item.rank))
    add(stripInlineMathDelimiters(item.title))
    if (!item.isSelfPost && item.displayDomain.isNotBlank()) add(item.displayDomain)
    item.score?.let { add("$it points") }
    item.commentCount?.takeIf { it > 0 }?.let { add("$it comments") }
    if (item.isFinished) add("Finished")
    if (item.isStarred) add("Starred")
}
    .joinToString(", ")

internal fun openBoardStoryItem(
    boardId: String,
    item: BoardItemView,
    onAction: (MainAction) -> Unit,
    isSmartTubeConnected: Boolean = false,
    onOpenVideo: ((SmartTubeVideoRequest) -> Unit)? = null,
) {
    if (shouldCastVideoToSmartTube(isSmartTubeConnected, item.url) && onOpenVideo != null) {
        if (!item.isSeen) {
            onAction(MainAction.MarkBoardItemSeen(boardId, item.externalId))
        }
        onOpenVideo(item.toSmartTubeVideoRequest())
        return
    }
    val linkedEntryId = item.linkedEntryId
    if (item.isInFeed && !linkedEntryId.isNullOrBlank()) {
        if (!item.isSeen) {
            onAction(MainAction.MarkBoardItemSeen(boardId, item.externalId))
        }
        onAction(MainAction.OpenReader(linkedEntryId))
    } else {
        onAction(MainAction.OpenBoardReader(boardId, item.externalId, item))
    }
}
