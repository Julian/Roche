@file:Suppress("MagicNumber")

package com.grayvines.roche.ui.boards

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.isArxivPaperUrl
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardReaderContent
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.media.TARGET_INLINE_IMAGE_PX
import com.grayvines.roche.media.buildPublicImageModels
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.inferContentType
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.playback.smarttube.shouldCastVideoToSmartTube
import com.grayvines.roche.reader.ArticleBlock
import com.grayvines.roche.ui.components.CommentBubbleIcon
import com.grayvines.roche.ui.components.DeArrowToggleButton
import com.grayvines.roche.ui.components.DeArrowUiResult
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.MoreDotsIcon
import com.grayvines.roche.ui.components.PlayPauseIcon
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheFallbackPreviewImage
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheMetaPill
import com.grayvines.roche.ui.components.RocheStarActionButton
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.RocheTappablePill
import com.grayvines.roche.ui.components.SiteFaviconBadge
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.components.rememberFallbackImagePainter
import com.grayvines.roche.ui.reader.LocalOnReaderLinkTap
import com.grayvines.roche.ui.reader.ParsedArticleBlocksState
import com.grayvines.roche.ui.reader.READER_AUTO_FINISH_SCROLL_THRESHOLD
import com.grayvines.roche.ui.reader.ReaderEndCardShell
import com.grayvines.roche.ui.reader.ReaderLightboxTarget
import com.grayvines.roche.ui.reader.ReaderLinkActionSheet
import com.grayvines.roche.ui.reader.ReaderLinkOrigin
import com.grayvines.roche.ui.reader.ReaderMediaLightboxDialog
import com.grayvines.roche.ui.reader.ReaderScaffoldFrame
import com.grayvines.roche.ui.reader.ReaderToolbarShell
import com.grayvines.roche.ui.reader.TappedReaderLink
import com.grayvines.roche.ui.reader.awaitReaderViewportDwell
import com.grayvines.roche.ui.reader.buildInlineImageLightboxTarget
import com.grayvines.roche.ui.reader.computeLazyListScrollFraction
import com.grayvines.roche.ui.reader.jumpToReaderAnchor
import com.grayvines.roche.ui.reader.readerHtmlBlockItems
import com.grayvines.roche.ui.reader.readerPlainParagraphItems
import com.grayvines.roche.ui.reader.rememberParsedArticleBlocks
import com.grayvines.roche.ui.reader.splitPlainTextParagraphs
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalReaderFontScale
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import kotlinx.coroutines.CoroutineScope

private data class BoardReaderBundle(
    val boardId: String,
    val externalId: String,
    val itemKey: String,
    val content: BoardReaderContent?,
    val htmlBody: String?,
    val parsedState: ParsedArticleBlocksState,
    val plainParagraphs: List<String>,
    val isLoading: Boolean,
    val isPromoting: Boolean,
    val hasReadableBody: Boolean,
    val errorMessage: String?,
)

private data class BoardReaderCallbacks(
    val onJumpToAnchor: (String) -> Unit,
    val onZoomImage: (ImageBitmap, ArticleBlock.ImageBlock) -> Unit,
    val onAutoFinish: () -> Unit,
    val onMarkFinished: () -> Unit,
    val onFinishAndRank: () -> Unit,
    val onUnfinish: () -> Unit,
    val onToggleQueue: () -> Unit,
    val onToggleStar: () -> Unit,
    val onOpenMore: () -> Unit,
    val onDismiss: () -> Unit,
    val onRetry: () -> Unit,
    val onShare: () -> Unit,
    val onOpenExternalUrl: (String) -> Unit,
    val isSmartTubeConnected: Boolean = false,
    val onWatchVideo: () -> Unit = {},
    val onQueueOnSmartTube: () -> Unit = {},
)

@Composable
private fun rememberBoardReaderBundle(
    board: BoardSummary?,
    item: BoardItemView?,
    readerState: BoardReaderUiState?,
): BoardReaderBundle {
    val boardId = readerState?.boardId ?: item?.boardId ?: board?.id.orEmpty()
    val externalId = readerState?.externalId ?: item?.externalId.orEmpty()
    val content = readerState?.content
    val isLoading = readerState?.isLoading == true
    val htmlBody =
        content?.contentHtml?.takeIf { it.isNotBlank() }
            ?: item?.selfTextHtml?.takeIf { it.isNotBlank() }
    val parsedState =
        rememberParsedArticleBlocks(
            htmlBody = htmlBody,
            baseUrl = item?.url,
            articleTitle = item?.title,
        )
    val plainParagraphs =
        remember(content?.contentText) { splitPlainTextParagraphs(content?.contentText) }
    val effectiveFetchError =
        readerState?.errorMessage?.takeIf { it.isNotBlank() }
            ?: content?.fetchError?.takeIf { it.isNotBlank() }
    val hasReadable =
        hasReadableBoardReaderBody(
            isLoading = isLoading,
            isParsing = parsedState.isParsing,
            extractionFailed = content?.extractionFailed == true,
            blocksCount = parsedState.blocks.size,
            plainParagraphsCount = plainParagraphs.size,
            errorMessage = effectiveFetchError,
        )
    return BoardReaderBundle(
        boardId = boardId,
        externalId = externalId,
        itemKey = "$boardId:$externalId",
        content = content,
        htmlBody = htmlBody,
        parsedState = parsedState,
        plainParagraphs = plainParagraphs,
        isLoading = isLoading,
        isPromoting = readerState?.isPromoting == true,
        hasReadableBody = hasReadable,
        errorMessage = effectiveFetchError,
    )
}

@Composable
fun BoardReaderScreen(
    board: BoardSummary?,
    item: BoardItemView?,
    readerState: BoardReaderUiState?,
    settings: Settings,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    isSmartTubeConnected: Boolean = false,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit = { req -> onOpenExternalUrl(req.url) },
) {
    val bundle = rememberBoardReaderBundle(board, item, readerState)
    var showTypographyDrawer by rememberSaveable(bundle.itemKey) { mutableStateOf(false) }
    var activeLightboxTarget by
        remember(bundle.itemKey) { mutableStateOf<ReaderLightboxTarget?>(null) }
    var activeTappedLink by remember(bundle.itemKey) { mutableStateOf<TappedReaderLink?>(null) }
    var suppressAutoFinish by remember(bundle.itemKey) { mutableStateOf(false) }
    val listState = key(bundle.itemKey) { rememberLazyListState() }
    val callbacks =
        buildBoardReaderCallbacks(
            bundle = bundle,
            item = item,
            listState = listState,
            coroutineScope = rememberCoroutineScope(),
            onSuppressAutoFinish = { suppressAutoFinish = true },
            onOpenLightbox = { activeLightboxTarget = it },
            onAction = onAction,
            onShareLink = onShareLink,
            onOpenExternalUrl = onOpenExternalUrl,
            isSmartTubeConnected = isSmartTubeConnected,
            onOpenVideo = onOpenVideo,
        )

    BoardReaderBodyAndOverlays(
        board = board,
        item = item,
        bundle = bundle,
        settings = settings,
        showTypographyDrawer = showTypographyDrawer,
        activeLightboxTarget = activeLightboxTarget,
        activeTappedLink = activeTappedLink,
        suppressAutoFinish = suppressAutoFinish,
        listState = listState,
        callbacks = callbacks,
        isSmartTubeConnected = isSmartTubeConnected,
        onToggleTypography = { showTypographyDrawer = !showTypographyDrawer },
        onDismissTypography = { showTypographyDrawer = false },
        onTapLink = { activeTappedLink = it },
        onDismissLightbox = { activeLightboxTarget = null },
        onDismissLinkSheet = { activeTappedLink = null },
        onAction = onAction,
        onShareLink = onShareLink,
        onOpenExternalUrl = onOpenExternalUrl,
        onOpenVideo = onOpenVideo,
    )
}

@Composable
private fun BoardReaderBodyAndOverlays(
    board: BoardSummary?,
    item: BoardItemView?,
    bundle: BoardReaderBundle,
    settings: Settings,
    showTypographyDrawer: Boolean,
    activeLightboxTarget: ReaderLightboxTarget?,
    activeTappedLink: TappedReaderLink?,
    suppressAutoFinish: Boolean,
    listState: LazyListState,
    callbacks: BoardReaderCallbacks,
    isSmartTubeConnected: Boolean,
    onToggleTypography: () -> Unit,
    onDismissTypography: () -> Unit,
    onTapLink: (TappedReaderLink) -> Unit,
    onDismissLightbox: () -> Unit,
    onDismissLinkSheet: () -> Unit,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit,
) {
    BoardReaderAutoFinishEffect(
        itemKey = bundle.itemKey,
        canAutoFinish =
            canAutoFinishBoardReader(
                item,
                bundle.hasReadableBody,
                suppressAutoFinish,
                bundle.isPromoting,
            ),
        listState = listState,
        onAutoFinish = callbacks.onAutoFinish,
    )

    CompositionLocalProvider(LocalOnReaderLinkTap provides onTapLink) {
        BoardReaderScaffold(
            board = board,
            item = item,
            bundle = bundle,
            settings = settings,
            showTypographyDrawer = showTypographyDrawer,
            listState = listState,
            callbacks = callbacks,
            onToggleTypography = onToggleTypography,
            onDismissTypography = onDismissTypography,
            onAction = onAction,
        )
    }

    BoardReaderOverlays(
        board = board,
        item = item,
        bundle = bundle,
        activeLightboxTarget = activeLightboxTarget,
        activeTappedLink = activeTappedLink,
        isSmartTubeConnected = isSmartTubeConnected,
        onDismissLightbox = onDismissLightbox,
        onDismissLinkSheet = onDismissLinkSheet,
        onAction = onAction,
        onShareLink = onShareLink,
        onOpenExternalUrl = onOpenExternalUrl,
        onOpenVideo = onOpenVideo,
    )
}

@Composable
private fun BoardReaderOverlays(
    board: BoardSummary?,
    item: BoardItemView?,
    bundle: BoardReaderBundle,
    activeLightboxTarget: ReaderLightboxTarget?,
    activeTappedLink: TappedReaderLink?,
    isSmartTubeConnected: Boolean,
    onDismissLightbox: () -> Unit,
    onDismissLinkSheet: () -> Unit,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit,
) {
    activeLightboxTarget?.let { target ->
        ReaderMediaLightboxDialog(target = target, onDismiss = onDismissLightbox)
    }
    activeTappedLink?.let { tappedLink ->
        val origin =
            remember(board?.title, item, bundle.content?.linkedEntryId, bundle.content?.isPaper) {
                item?.let { story ->
                    val originNoun =
                        when {
                            inferContentType(story.url) == ContentType.VIDEO -> "video"
                            bundle.content?.isPaper == true || isArxivPaperUrl(story.url) -> "paper"
                            else -> "article"
                        }
                    ReaderLinkOrigin(
                        entryId = story.linkedEntryId ?: bundle.content?.linkedEntryId,
                        title = story.title,
                        url = story.url.takeIf { it.isNotBlank() } ?: story.discussionUrl,
                        sourceName = board?.title?.takeIf { it.isNotBlank() },
                        originNoun = originNoun,
                    )
                }
            }
        ReaderLinkActionSheet(
            tappedLink = tappedLink,
            origin = origin,
            onDismiss = onDismissLinkSheet,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
            onShareLink = onShareLink,
            isSmartTubeConnected = isSmartTubeConnected,
            onOpenVideo = onOpenVideo,
        )
    }
}

private fun buildBoardReaderCallbacks(
    bundle: BoardReaderBundle,
    item: BoardItemView?,
    listState: LazyListState,
    coroutineScope: CoroutineScope,
    onSuppressAutoFinish: () -> Unit,
    onOpenLightbox: (ReaderLightboxTarget) -> Unit,
    onAction: (MainAction) -> Unit,
    onShareLink: (String, String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    isSmartTubeConnected: Boolean = false,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit = { req -> onOpenExternalUrl(req.url) },
): BoardReaderCallbacks =
    BoardReaderCallbacks(
        onJumpToAnchor = { anchorId ->
            jumpToReaderAnchor(
                anchorId = anchorId,
                parsedState = bundle.parsedState,
                sectionBlockOffset = boardReaderHeaderItemOffset(item, bundle),
                listState = listState,
                coroutineScope = coroutineScope,
            )
        },
        onZoomImage = { bmp, blk -> onOpenLightbox(buildInlineImageLightboxTarget(bmp, blk)) },
        onAutoFinish = {
            dispatchBoardReaderPromote(bundle, item, BoardPromoteKind.AUTO_FINISH, onAction)
        },
        onMarkFinished = {
            dispatchBoardReaderPromote(bundle, item, BoardPromoteKind.FINISH, onAction)
        },
        onFinishAndRank = {
            dispatchBoardReaderPromote(bundle, item, BoardPromoteKind.FINISH_AND_RANK, onAction)
        },
        onUnfinish = {
            val linkedId = item?.linkedEntryId ?: bundle.content?.linkedEntryId
            if (linkedId != null) {
                onSuppressAutoFinish()
                onAction(MainAction.UnfinishBoardItem(bundle.boardId, bundle.externalId, linkedId))
            }
        },
        onToggleQueue = {
            dispatchBoardReaderPromote(bundle, item, BoardPromoteKind.QUEUE, onAction)
        },
        onToggleStar = {
            dispatchBoardReaderPromote(bundle, item, BoardPromoteKind.STAR, onAction)
        },
        onOpenMore = { openBoardStoryContextSheet(bundle, item, onAction) },
        onDismiss = {
            dispatchBoardReaderPromote(bundle, item, BoardPromoteKind.DISMISS, onAction)
        },
        onRetry = {
            onAction(MainAction.RetryLoadBoardReader(bundle.boardId, bundle.externalId, item))
        },
        onShare = { shareBoardReaderItem(item, onShareLink) },
        onOpenExternalUrl = onOpenExternalUrl,
        isSmartTubeConnected = isSmartTubeConnected,
        onWatchVideo = { item?.let { onOpenVideo(it.toSmartTubeVideoRequest()) } },
        onQueueOnSmartTube = {
            item?.let {
                onAction(
                    MainAction.QueueVideoOnSmartTube(
                        url = it.url,
                        title = it.title,
                        entryId = it.linkedEntryId,
                        channel =
                            it.linkedFeedTitle?.takeIf(String::isNotBlank)
                                ?: it.author?.takeIf(String::isNotBlank),
                    )
                )
            }
        },
    )

private fun openBoardStoryContextSheet(
    bundle: BoardReaderBundle,
    item: BoardItemView?,
    onAction: (MainAction) -> Unit,
) {
    val target = item ?: return
    onAction(
        MainAction.OpenBoardStoryContextSheet(
            boardId = bundle.boardId,
            externalId = bundle.externalId,
            item = target,
            fromBoardReader = true,
        )
    )
}

private fun shareBoardReaderItem(
    item: BoardItemView?,
    onShareLink: (String, String) -> Unit,
) {
    val target = item ?: return
    val shareUrl = target.url.ifBlank { target.discussionUrl.orEmpty() }
    if (shareUrl.isNotBlank()) {
        onShareLink(stripInlineMathDelimiters(target.title), shareUrl)
    }
}

private enum class BoardPromoteKind {
    AUTO_FINISH,
    FINISH,
    FINISH_AND_RANK,
    QUEUE,
    STAR,
    DISMISS,
}

private fun dispatchBoardReaderPromote(
    bundle: BoardReaderBundle,
    item: BoardItemView?,
    kind: BoardPromoteKind,
    onAction: (MainAction) -> Unit,
) {
    val target = item ?: return
    val action =
        when (kind) {
            BoardPromoteKind.AUTO_FINISH ->
                buildBoardFinishAction(bundle, target, silent = true, rankImmediately = false)
            BoardPromoteKind.FINISH ->
                buildBoardFinishAction(bundle, target, silent = false, rankImmediately = false)
            BoardPromoteKind.FINISH_AND_RANK ->
                buildBoardFinishAction(bundle, target, silent = false, rankImmediately = true)
            BoardPromoteKind.QUEUE ->
                MainAction.ToggleBoardItemQueue(
                    bundle.boardId,
                    bundle.externalId,
                    target,
                    bundle.htmlBody,
                )
            BoardPromoteKind.STAR ->
                MainAction.ToggleBoardItemStar(
                    bundle.boardId,
                    bundle.externalId,
                    target,
                    bundle.htmlBody,
                )
            BoardPromoteKind.DISMISS ->
                if (target.isDismissed) {
                    MainAction.UndismissBoardItem(
                        bundle.boardId,
                        bundle.externalId,
                        itemUrl = target.url,
                    )
                } else {
                    MainAction.DismissBoardItem(
                        boardId = bundle.boardId,
                        externalId = bundle.externalId,
                        title = target.title,
                        itemUrl = target.url,
                        closeReaderIfOpen = true,
                    )
                }
        }
    onAction(action)
}

private fun buildBoardFinishAction(
    bundle: BoardReaderBundle,
    target: BoardItemView,
    silent: Boolean,
    rankImmediately: Boolean,
): MainAction.FinishBoardItem =
    MainAction.FinishBoardItem(
        boardId = bundle.boardId,
        externalId = bundle.externalId,
        item = target,
        extractedHtml = bundle.htmlBody,
        silent = silent,
        rankImmediately = rankImmediately,
    )

@Composable
private fun BoardReaderScaffold(
    board: BoardSummary?,
    item: BoardItemView?,
    bundle: BoardReaderBundle,
    settings: Settings,
    showTypographyDrawer: Boolean,
    listState: LazyListState,
    callbacks: BoardReaderCallbacks,
    onToggleTypography: () -> Unit,
    onDismissTypography: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val showVideoHero = shouldShowBoardReaderVideoHero(item, bundle)
    val showFallbackCard =
        !bundle.isLoading &&
            !bundle.parsedState.isParsing &&
            !showVideoHero &&
            !(bundle.hasReadableBody &&
                (bundle.parsedState.blocks.isNotEmpty() || bundle.plainParagraphs.isNotEmpty()))
    ReaderScaffoldFrame(
        listState = listState,
        listTestTag = "board_reader_list",
        fallbackProgress = if (item?.isFinished == true) 1.0 else 0.0,
        settings = settings,
        parsedState = bundle.parsedState,
        sectionBlockOffset = boardReaderHeaderItemOffset(item, bundle),
        showTypographyDrawer = showTypographyDrawer,
        onDismissTypography = onDismissTypography,
        onAction = onAction,
        onJumpToAnchor = callbacks.onJumpToAnchor,
        modifier = Modifier.testTag("board_reader_screen"),
        toolbar = {
            BoardReaderToolbar(
                board = board,
                item = item,
                isPromoting = bundle.isPromoting,
                showTypographyDrawer = showTypographyDrawer,
                callbacks = callbacks,
                onToggleTypography = onToggleTypography,
                onBack = { onAction(MainAction.CloseBoardReader) },
            )
        },
    ) { _, linkStyles ->
        if (item != null) {
            item(key = "board_reader_header_${bundle.itemKey}") {
                BoardReaderArticleHeader(
                    item = item,
                    content = bundle.content,
                    showDeArrowToggle = !showVideoHero,
                    suppressPrimaryExternalLinks = showVideoHero || showFallbackCard,
                    onOpenExternalUrl = callbacks.onOpenExternalUrl,
                )
            }
        }
        boardReaderMainBodyItems(
            item = item,
            bundle = bundle,
            showVideoHero = showVideoHero,
            linkStyles = linkStyles,
            callbacks = callbacks,
        )
    }
}

@Composable
private fun BoardReaderToolbar(
    board: BoardSummary?,
    item: BoardItemView?,
    isPromoting: Boolean,
    showTypographyDrawer: Boolean,
    callbacks: BoardReaderCallbacks,
    onToggleTypography: () -> Unit,
    onBack: () -> Unit,
) {
    ReaderToolbarShell(
        backLabel = "← ${board?.title ?: "Boards"}",
        backTestTag = "board_reader_back_btn",
        showTypographyDrawer = showTypographyDrawer,
        typographyTestTag = "board_reader_typography_btn",
        onBack = onBack,
        onToggleTypography = onToggleTypography,
    ) {
        if (item != null) {
            BoardReaderItemToolbarActions(
                item = item,
                isPromoting = isPromoting,
                onToggleQueue = callbacks.onToggleQueue,
                onToggleStar = callbacks.onToggleStar,
                onOpenMore = callbacks.onOpenMore,
            )
        }
    }
}

private fun boardReaderHeaderItemOffset(item: BoardItemView?, bundle: BoardReaderBundle): Int =
    if (shouldShowBoardReaderVideoHero(item, bundle)) {
        BOARD_READER_HEADER_ITEMS + 1
    } else {
        BOARD_READER_HEADER_ITEMS
    }

internal fun hasReadableBoardReaderBody(
    isLoading: Boolean,
    isParsing: Boolean,
    extractionFailed: Boolean,
    blocksCount: Int,
    plainParagraphsCount: Int,
    errorMessage: String?,
): Boolean =
    !isLoading &&
        !isParsing &&
        !extractionFailed &&
        errorMessage.isNullOrBlank() &&
        (blocksCount > 0 || plainParagraphsCount > 0)

internal fun canAutoFinishBoardReader(
    item: BoardItemView?,
    hasReadableBody: Boolean,
    suppressAutoFinish: Boolean,
    isPromoting: Boolean = false,
): Boolean =
    hasReadableBody && item != null && !item.isFinished && !suppressAutoFinish && !isPromoting

@Composable
private fun BoardReaderAutoFinishEffect(
    itemKey: String,
    canAutoFinish: Boolean,
    listState: LazyListState,
    onAutoFinish: () -> Unit,
) {
    var hasUserScrolled by remember(itemKey) { mutableStateOf(false) }
    var autoFinishFired by remember(itemKey) { mutableStateOf(false) }
    val canScroll by
        remember(listState) {
            derivedStateOf { listState.canScrollForward || listState.canScrollBackward }
        }
    val totalItems by
        remember(listState) { derivedStateOf { listState.layoutInfo.totalItemsCount } }

    BoardShortPostDwellEffect(
        itemKey = itemKey,
        eligible = canAutoFinish && !autoFinishFired && !canScroll && totalItems > 0,
        listState = listState,
        onDwellComplete = {
            autoFinishFired = true
            onAutoFinish()
        },
    )

    LaunchedEffect(itemKey, listState.isScrollInProgress, canScroll, canAutoFinish) {
        if (listState.isScrollInProgress) {
            hasUserScrolled = true
        } else {
            val scrollEligible = hasUserScrolled && canScroll
            if (scrollEligible && canAutoFinish && !autoFinishFired) {
                val fraction = computeLazyListScrollFraction(listState)
                if (fraction != null && fraction >= READER_AUTO_FINISH_SCROLL_THRESHOLD) {
                    autoFinishFired = true
                    onAutoFinish()
                }
            }
        }
    }
}

@Composable
private fun BoardShortPostDwellEffect(
    itemKey: String,
    eligible: Boolean,
    listState: LazyListState,
    onDwellComplete: () -> Unit,
) {
    LaunchedEffect(itemKey, eligible) {
        if (eligible && awaitReaderViewportDwell(listState)) {
            onDwellComplete()
        }
    }
}

@Composable
private fun BoardReaderItemToolbarActions(
    item: BoardItemView,
    isPromoting: Boolean,
    onToggleQueue: () -> Unit,
    onToggleStar: () -> Unit,
    onOpenMore: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val enabled = !isPromoting
    val iconAlpha = if (enabled) 1f else 0.45f
    BoardQueueTogglePill(
        isInQueue = item.isInQueue,
        enabled = enabled,
        onClick = onToggleQueue,
        modifier = Modifier.testTag("board_reader_top_queue_btn"),
    )
    RocheStarActionButton(
        isStarred = item.isStarred,
        noun = "story",
        enabled = enabled,
        iconSize = 16.dp,
        onClick = onToggleStar,
        modifier = Modifier.testTag("board_reader_star_btn"),
    )
    RocheIconActionButton(
        contentDescription = "More story actions",
        outlined = false,
        enabled = enabled,
        onClick = onOpenMore,
        modifier = Modifier.testTag("board_reader_more_btn"),
    ) {
        MoreDotsIcon(tint = colors.textSecondary.copy(alpha = iconAlpha), size = 17.dp)
    }
}

private fun shouldShowBoardReaderVideoHero(
    item: BoardItemView?,
    bundle: BoardReaderBundle,
): Boolean =
    item != null &&
        inferContentType(item.url) == ContentType.VIDEO &&
        !bundle.isLoading &&
        !bundle.parsedState.isParsing &&
        bundle.errorMessage.isNullOrBlank()

private fun LazyListScope.boardReaderMainBodyItems(
    item: BoardItemView?,
    bundle: BoardReaderBundle,
    showVideoHero: Boolean,
    linkStyles: TextLinkStyles,
    callbacks: BoardReaderCallbacks,
) {
    if (bundle.isLoading || bundle.parsedState.isParsing) {
        item(key = "board_reader_loading") { BoardReaderLoadingCard() }
        return
    }
    if (showVideoHero && item != null) {
        item(key = "board_reader_video_hero") {
            BoardReaderVideoHeroCard(
                item = item,
                content = bundle.content,
                isPromoting = bundle.isPromoting,
                showPromotionButtons = !bundle.hasReadableBody,
                callbacks = callbacks,
            )
        }
    }
    when {
        bundle.hasReadableBody && bundle.parsedState.blocks.isNotEmpty() -> {
            readerHtmlBlockItems(
                blocks = bundle.parsedState.blocks,
                keyPrefix = "board_block",
                linkStyles = linkStyles,
                baseUrl = item?.url,
                onOpenUrl = callbacks.onOpenExternalUrl,
                onZoomImage = callbacks.onZoomImage,
            )
            boardReaderEndCardItem(item, bundle.isPromoting, callbacks)
        }
        bundle.hasReadableBody && bundle.plainParagraphs.isNotEmpty() -> {
            readerPlainParagraphItems(
                paragraphs = bundle.plainParagraphs,
                keyPrefix = "board_plain",
            )
            boardReaderEndCardItem(item, bundle.isPromoting, callbacks)
        }
        !showVideoHero -> {
            item(key = "board_reader_fallback") {
                BoardReaderFallbackCard(
                    item = item,
                    content = bundle.content,
                    isPromoting = bundle.isPromoting,
                    errorMessage = bundle.errorMessage,
                    callbacks = callbacks,
                )
            }
        }
    }
}

private fun LazyListScope.boardReaderEndCardItem(
    item: BoardItemView?,
    isPromoting: Boolean,
    callbacks: BoardReaderCallbacks,
) {
    if (item != null) {
        item(key = "board_reader_end_card") {
            BoardReaderEndCard(item = item, isPromoting = isPromoting, callbacks = callbacks)
        }
    }
}

@Composable
private fun BoardReaderArticleHeader(
    item: BoardItemView,
    content: BoardReaderContent?,
    showDeArrowToggle: Boolean,
    suppressPrimaryExternalLinks: Boolean,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val scale = LocalReaderFontScale.current
    val deArrow =
        rememberDeArrowUi(
            url = item.url,
            originalTitle = item.title,
            originalThumbnailUrl = content?.extractedThumbnailUrl ?: item.thumbnailUrl,
        )
    val metadataText = remember(item) { formatBoardStoryMetadata(item) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SelectionContainer {
            Text(
                text =
                    remember(deArrow.displayTitle) {
                        formatInlineMathAnnotated(deArrow.displayTitle)
                    },
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = (22.5f * scale).sp,
                lineHeight = (29f * scale).sp,
                fontWeight = FontWeight.Medium,
            )
        }
        val onToggleDeArrow = deArrow.onToggleShowOriginal
        val hasDeArrowOverride = deArrow.hasTitleOverride || deArrow.hasThumbnailOverride
        if (showDeArrowToggle && hasDeArrowOverride && onToggleDeArrow != null) {
            DeArrowToggleButton(
                isShowingOriginal = deArrow.isShowingOriginal,
                onToggle = onToggleDeArrow,
                testTag = "board_reader_dearrow_toggle_btn",
            )
        }
        BoardReaderHeaderBadges(item = item)
        if (metadataText.isNotBlank()) {
            BoardReaderMetadataRow(item = item, metadataText = metadataText)
        }
        BoardReaderExternalLinksRow(
            item = item,
            content = content,
            suppressPrimaryLinks = suppressPrimaryExternalLinks,
            onOpenExternalUrl = onOpenExternalUrl,
        )
        Spacer(modifier = Modifier.height(4.dp))
        HorizontalDivider(color = colors.border, thickness = 1.dp)
    }
}

@Composable
private fun BoardReaderMetadataRow(item: BoardItemView, metadataText: String) {
    val colors = LocalRocheColors.current
    val showDomainFavicon =
        !item.isSelfPost &&
            !item.isInFeed &&
            (item.displayDomain.isNotBlank() || item.linkedFeedFaviconCandidates.isNotEmpty())
    if (showDomainFavicon) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SiteFaviconBadge(
                faviconCandidates = item.linkedFeedFaviconCandidates,
                domain = item.displayDomain,
                title = item.displayDomain,
                feedType = item.linkedFeedType,
                size = 15.dp,
            )
            Text(
                text = metadataText,
                color = colors.textMuted,
                fontSize = 12.5.sp,
                lineHeight = 17.sp,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
    } else {
        Text(
            text = metadataText,
            color = colors.textMuted,
            fontSize = 12.5.sp,
            lineHeight = 17.sp,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BoardReaderHeaderBadges(item: BoardItemView) {
    val colors = LocalRocheColors.current
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        RocheMetaPill(
            text = "#${item.rank}",
            textColor = colors.textSecondary,
            backgroundColor = colors.surfaceElevated,
            borderColor = colors.border,
        )
        if (item.isInFeed) {
            BoardFeedBadgePill(
                item = item,
                modifier = Modifier.testTag("board_reader_feed_badge"),
            )
        }
        if (item.isFinished) {
            BoardFinishedBadgePill(modifier = Modifier.testTag("board_reader_finished_badge"))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BoardReaderExternalLinksRow(
    item: BoardItemView,
    content: BoardReaderContent?,
    suppressPrimaryLinks: Boolean,
    onOpenExternalUrl: (String) -> Unit,
) {
    val discussionUrl = item.discussionUrl?.takeIf { it.isNotBlank() }
    val canonDiscussion = remember(discussionUrl) { discussionUrl?.let(::canonicalizeSyncUrl) }
    val extraDiscussions =
        remember(content?.discussions, canonDiscussion) {
            content?.discussions.orEmpty().filter {
                canonDiscussion == null || canonicalizeSyncUrl(it.url) != canonDiscussion
            }
        }
    val showOriginal = !suppressPrimaryLinks && !item.isSelfPost && item.url.isNotBlank()
    val showDiscussion = !suppressPrimaryLinks && discussionUrl != null
    if (!showOriginal && !showDiscussion && extraDiscussions.isEmpty()) return
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        if (showOriginal) {
            HeaderActionButton(
                label = "Original ↗",
                onClick = { onOpenExternalUrl(item.url) },
                modifier = Modifier.testTag("board_reader_original_btn"),
            )
        }
        if (showDiscussion) {
            BoardDiscussionLinkButton(
                label = formatBoardCommentsLabel(item.commentCount),
                onClick = { onOpenExternalUrl(discussionUrl) },
                modifier = Modifier.testTag("board_reader_comments_btn"),
            )
        }
        extraDiscussions.forEachIndexed { idx, link ->
            BoardDiscussionLinkButton(
                label = "${link.displayLabel} ↗",
                onClick = { onOpenExternalUrl(link.url) },
                modifier = Modifier.testTag("board_reader_extra_discussion_$idx"),
            )
        }
    }
}

@Composable
private fun BoardDiscussionLinkButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    RocheTappablePill(
        onClick = onClick,
        backgroundColor = colors.surfaceElevated,
        borderColor = colors.controlOutline,
        shape = RocheShapes.Control,
        minHeight = 36.dp,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        horizontalSpacing = 6.dp,
        modifier = modifier,
    ) {
        CommentBubbleIcon(
            tint = colors.accentEcru,
            size = 14.dp,
            modifier = Modifier.clearAndSetSemantics {},
        )
        Text(
            text = label,
            color = colors.textPrimary,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun BoardReaderLoadingCard() {
    val colors = LocalRocheColors.current
    RocheSurfaceCard(modifier = Modifier.testTag("board_reader_loading_card")) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = colors.accentBlue,
            )
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = "Loading article…",
                    color = colors.textPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = "You can open Original or Comments anytime above.",
                    color = colors.textMuted,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

internal enum class BoardFallbackKind {
    FETCH_ERROR,
    SELF_POST,
    PAPER_ABSTRACT,
    UNEXTRACTABLE,
}

internal data class BoardFallbackModel(
    val kind: BoardFallbackKind,
    val heading: String,
    val explanation: String,
    val showRetryPrimary: Boolean,
    val showOriginalLink: Boolean,
    val showDiscussionPrimary: Boolean,
)

internal fun resolveBoardFallbackModel(
    item: BoardItemView?,
    fetchError: String?,
    isPaper: Boolean = item != null && isArxivPaperUrl(item.url),
    hasAbstract: Boolean = true,
): BoardFallbackModel {
    val cleanError = fetchError?.trim()?.takeIf { it.isNotEmpty() }
    return when {
        cleanError != null ->
            BoardFallbackModel(
                kind = BoardFallbackKind.FETCH_ERROR,
                heading = "Couldn't load article",
                explanation = cleanError,
                showRetryPrimary = true,
                showOriginalLink = item != null && !item.isSelfPost && item.url.isNotBlank(),
                showDiscussionPrimary = false,
            )
        item?.isSelfPost == true ->
            BoardFallbackModel(
                kind = BoardFallbackKind.SELF_POST,
                heading = "Discussion post",
                explanation = "No body text — jump into the discussion on Hacker News.",
                showRetryPrimary = false,
                showOriginalLink = false,
                showDiscussionPrimary = true,
            )
        item != null && isPaper ->
            BoardFallbackModel(
                kind = BoardFallbackKind.PAPER_ABSTRACT,
                heading = "Research paper",
                explanation =
                    if (hasAbstract) {
                        "Official HTML is not available for this paper — showing abstract. Open the original paper or save to Queue to read the PDF."
                    } else {
                        "Official HTML is not available for this paper. Open the original paper or save to Queue to read the PDF."
                    },
                showRetryPrimary = false,
                showOriginalLink = item.url.isNotBlank(),
                showDiscussionPrimary = false,
            )
        else ->
            BoardFallbackModel(
                kind = BoardFallbackKind.UNEXTRACTABLE,
                heading = "Readable text unavailable",
                explanation =
                    "This page couldn't be rendered in reader view — it may be an interactive app, repository, PDF, or behind a paywall.",
                showRetryPrimary = false,
                showOriginalLink = item != null && item.url.isNotBlank(),
                showDiscussionPrimary = false,
            )
    }
}

@Composable
private fun BoardReaderVideoHeroCard(
    item: BoardItemView,
    content: BoardReaderContent?,
    isPromoting: Boolean,
    showPromotionButtons: Boolean,
    callbacks: BoardReaderCallbacks,
) {
    val colors = LocalRocheColors.current
    val deArrow =
        rememberDeArrowUi(
            url = item.url,
            originalTitle = item.title,
            originalThumbnailUrl = content?.extractedThumbnailUrl ?: item.thumbnailUrl,
        )
    val heroModels =
        remember(deArrow.primaryThumbnailUrl, deArrow.fallbackThumbnailUrl) {
            buildPublicImageModels(
                listOf(deArrow.primaryThumbnailUrl, deArrow.fallbackThumbnailUrl)
            )
        }
    val heroPainter =
        rememberFallbackImagePainter(models = heroModels, targetSizePx = TARGET_INLINE_IMAGE_PX)
    val discussionUrl = item.discussionUrl?.takeIf { it.isNotBlank() }
    val cleanTitle =
        remember(deArrow.displayTitle) { stripInlineMathDelimiters(deArrow.displayTitle) }
    val canCastYoutube = shouldCastVideoToSmartTube(callbacks.isSmartTubeConnected, item.url)

    RocheSurfaceCard(modifier = Modifier.testTag("board_reader_video_hero_card")) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BoardVideoHeroThumbnailBox(
                heroPainter = heroPainter,
                cleanTitle = cleanTitle,
                canCastYoutube = canCastYoutube,
                onClick = callbacks.onWatchVideo,
            )
            BoardVideoHeroActionRow(
                discussionUrl = discussionUrl,
                commentCount = item.commentCount,
                deArrow = deArrow,
                canCastYoutube = canCastYoutube,
                onWatchVideo = callbacks.onWatchVideo,
                onQueueOnSmartTube = callbacks.onQueueOnSmartTube,
                onOpenExternalUrl = callbacks.onOpenExternalUrl,
            )
            if (showPromotionButtons) {
                HorizontalDivider(color = colors.border, thickness = 1.dp)
                BoardReaderPromotionButtons(
                    item = item,
                    isPromoting = isPromoting,
                    callbacks = callbacks,
                )
            }
        }
    }
}

@Composable
private fun BoardVideoHeroThumbnailBox(
    heroPainter: androidx.compose.ui.graphics.painter.Painter?,
    cleanTitle: String,
    canCastYoutube: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Control
    val actionDesc =
        if (canCastYoutube) "Cast video to TV: $cleanTitle" else "Watch video: $cleanTitle"
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.fillMaxWidth()
                .aspectRatio(BOARD_PREVIEW_ASPECT_RATIO)
                .clip(shape)
                .background(BOARD_VIDEO_HERO_BG)
                .border(0.75.dp, colors.border.copy(alpha = 0.7f), shape)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    contentDescription = actionDesc
                },
    ) {
        if (heroPainter != null) {
            Image(
                painter = heroPainter,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.size(56.dp)
                    .clip(CircleShape)
                    .background(BOARD_VIDEO_PLAY_SCRIM)
                    .border(1.5.dp, BOARD_VIDEO_PLAY_RING, CircleShape),
        ) {
            PlayPauseIcon(isPlaying = false, tint = BOARD_VIDEO_LIGHT_INK, size = 24.dp)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BoardVideoHeroActionRow(
    discussionUrl: String?,
    commentCount: Int?,
    deArrow: DeArrowUiResult,
    canCastYoutube: Boolean,
    onWatchVideo: () -> Unit,
    onQueueOnSmartTube: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HeaderActionButton(
            label = if (canCastYoutube) LABEL_CAST_TO_TV else "Watch Video ↗",
            style = RocheButtonStyle.PRIMARY,
            onClick = onWatchVideo,
            modifier = Modifier.testTag("board_reader_watch_video_btn"),
        )
        if (canCastYoutube) {
            HeaderActionButton(
                label = "Queue on TV",
                style = RocheButtonStyle.SECONDARY,
                onClick = onQueueOnSmartTube,
                modifier = Modifier.testTag("board_reader_queue_smarttube_btn"),
            )
        }
        if (discussionUrl != null) {
            BoardFallbackDiscussionButton(
                commentCount = commentCount,
                discussionUrl = discussionUrl,
                isPrimary = false,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        }
        val onToggleDeArrow = deArrow.onToggleShowOriginal
        if (deArrow.hasOverride && onToggleDeArrow != null) {
            DeArrowToggleButton(
                isShowingOriginal = deArrow.isShowingOriginal,
                onToggle = onToggleDeArrow,
                testTag = "board_reader_video_dearrow_toggle_btn",
            )
        }
    }
}

@Composable
private fun rememberBoardFallbackModel(
    item: BoardItemView?,
    content: BoardReaderContent?,
    errorMessage: String?,
): BoardFallbackModel {
    val isPaperFallback = content?.isPaper == true || item != null && isArxivPaperUrl(item.url)
    val hasAbstractText =
        !content?.extractedSummary.isNullOrBlank() || !item?.summary.isNullOrBlank()
    return remember(item, errorMessage, isPaperFallback, hasAbstractText) {
        resolveBoardFallbackModel(
            item = item,
            fetchError = errorMessage,
            isPaper = isPaperFallback,
            hasAbstract = hasAbstractText,
        )
    }
}

@Composable
private fun BoardReaderFallbackCard(
    item: BoardItemView?,
    content: BoardReaderContent?,
    isPromoting: Boolean,
    errorMessage: String?,
    callbacks: BoardReaderCallbacks,
) {
    val colors = LocalRocheColors.current
    val fallback = rememberBoardFallbackModel(item, content, errorMessage)
    val previewPainter = rememberBoardFallbackPreviewPainter(item = item, content = content)
    val canCastFallbackYoutube =
        item != null && shouldCastVideoToSmartTube(callbacks.isSmartTubeConnected, item.url)

    RocheSurfaceCard(modifier = Modifier.testTag("board_reader_fallback_card")) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            previewPainter?.let {
                val openUrl = item?.url?.takeIf { url -> url.isNotBlank() }
                BoardFallbackPreviewImage(
                    painter = it,
                    onClick =
                        if (canCastFallbackYoutube) {
                            callbacks.onWatchVideo
                        } else {
                            openUrl?.let { url -> { callbacks.onOpenExternalUrl(url) } }
                        },
                    clickDescription =
                        if (canCastFallbackYoutube) LABEL_CAST_TO_TV else "Open original link",
                )
            }
            Text(
                text = fallback.heading,
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 17.5.sp,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = fallback.explanation,
                color = colors.textSecondary,
                fontSize = 13.5.sp,
                lineHeight = 19.5.sp,
            )
            BoardFallbackAbstractSection(fallback = fallback, item = item, content = content)
            BoardFallbackPrimaryActions(
                item = item,
                fallback = fallback,
                canCastYoutube = canCastFallbackYoutube,
                onRetry = callbacks.onRetry,
                onWatchVideo = callbacks.onWatchVideo,
                onOpenExternalUrl = callbacks.onOpenExternalUrl,
            )
            if (item != null) {
                HorizontalDivider(color = colors.border, thickness = 1.dp)
                BoardReaderPromotionButtons(
                    item = item,
                    isPromoting = isPromoting,
                    callbacks = callbacks,
                )
            }
        }
    }
}

@Composable
private fun BoardFallbackAbstractSection(
    fallback: BoardFallbackModel,
    item: BoardItemView?,
    content: BoardReaderContent?,
) {
    if (fallback.kind != BoardFallbackKind.PAPER_ABSTRACT) return
    val abstractText =
        content?.extractedSummary?.takeIf { it.isNotBlank() }
            ?: item?.summary?.takeIf { it.isNotBlank() }
            ?: return
    val colors = LocalRocheColors.current
    SelectionContainer {
        Text(
            text = formatInlineMathAnnotated(abstractText),
            color = colors.textPrimary,
            fontSize = 14.5.sp,
            lineHeight = 22.sp,
            modifier = Modifier.testTag("board_reader_paper_abstract"),
        )
    }
}

@Composable
private fun rememberBoardFallbackPreviewPainter(
    item: BoardItemView?,
    content: BoardReaderContent?,
): androidx.compose.ui.graphics.painter.Painter? {
    if (item == null || item.isSelfPost) return null
    val previewThumb =
        rememberBoardPreviewThumbnail(
            url = item.url,
            existingThumbnailUrl = content?.extractedThumbnailUrl ?: item.thumbnailUrl,
        )
    val deArrow = rememberDeArrowUi(item.url, item.title, previewThumb)
    val previewModels =
        remember(deArrow.primaryThumbnailUrl, deArrow.fallbackThumbnailUrl) {
            buildPublicImageModels(
                listOf(deArrow.primaryThumbnailUrl, deArrow.fallbackThumbnailUrl)
            )
        }
    return rememberFallbackImagePainter(
        models = previewModels,
        targetSizePx = TARGET_INLINE_IMAGE_PX,
    )
}

@Composable
private fun BoardFallbackPreviewImage(
    painter: Painter,
    onClick: (() -> Unit)? = null,
    clickDescription: String = "Open original link",
) {
    RocheFallbackPreviewImage(
        painter = painter,
        aspectRatio = BOARD_PREVIEW_ASPECT_RATIO,
        onClick = onClick,
        clickDescription = clickDescription,
        modifier = Modifier.testTag("board_reader_fallback_preview_img"),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BoardFallbackPrimaryActions(
    item: BoardItemView?,
    fallback: BoardFallbackModel,
    canCastYoutube: Boolean,
    onRetry: () -> Unit,
    onWatchVideo: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val discussionUrl = item?.discussionUrl?.takeIf { it.isNotBlank() }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (canCastYoutube) {
            HeaderActionButton(
                label = LABEL_CAST_TO_TV,
                style = RocheButtonStyle.PRIMARY,
                onClick = onWatchVideo,
                modifier = Modifier.testTag("board_reader_fallback_cast_btn"),
            )
        }
        if (fallback.showRetryPrimary) {
            HeaderActionButton(
                label = "Retry",
                style =
                    if (canCastYoutube) RocheButtonStyle.SECONDARY else RocheButtonStyle.PRIMARY,
                onClick = onRetry,
                modifier = Modifier.testTag("board_reader_retry_btn"),
            )
        }
        if (fallback.showOriginalLink && item != null) {
            BoardFallbackOriginalButton(
                url = item.url,
                isSecondary = fallback.showRetryPrimary || canCastYoutube,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        }
        if (discussionUrl != null) {
            BoardFallbackDiscussionButton(
                commentCount = item.commentCount,
                discussionUrl = discussionUrl,
                isPrimary = fallback.showDiscussionPrimary,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        }
    }
}

@Composable
private fun BoardFallbackOriginalButton(
    url: String,
    isSecondary: Boolean,
    onOpenExternalUrl: (String) -> Unit,
) {
    HeaderActionButton(
        label = "Open Original ↗",
        style = if (isSecondary) RocheButtonStyle.SECONDARY else RocheButtonStyle.PRIMARY,
        onClick = { onOpenExternalUrl(url) },
        modifier = Modifier.testTag("board_reader_fallback_original_btn"),
    )
}

@Composable
private fun BoardFallbackDiscussionButton(
    commentCount: Int?,
    discussionUrl: String,
    isPrimary: Boolean,
    onOpenExternalUrl: (String) -> Unit,
) {
    val label =
        if (commentCount != null && commentCount > 0) {
            "Read Discussion ($commentCount comments) ↗"
        } else {
            "Read Discussion ↗"
        }
    HeaderActionButton(
        label = label,
        style = if (isPrimary) RocheButtonStyle.PRIMARY else RocheButtonStyle.SECONDARY,
        onClick = { onOpenExternalUrl(discussionUrl) },
        modifier = Modifier.testTag("board_reader_fallback_comments_btn"),
    )
}

@Composable
private fun BoardReaderEndCard(
    item: BoardItemView,
    isPromoting: Boolean,
    callbacks: BoardReaderCallbacks,
) {
    val isVideo = remember(item.url) { inferContentType(item.url) == ContentType.VIDEO }
    val headingText =
        when {
            item.isFinished -> "✓ Finished · Saved to Diary"
            isVideo -> "Finished watching?"
            else -> "Finished reading?"
        }
    ReaderEndCardShell(
        headingText = headingText,
        isFinished = item.isFinished,
        bottomPadding = 24.dp,
    ) {
        BoardReaderPromotionButtons(
            item = item,
            isPromoting = isPromoting,
            callbacks = callbacks,
        ) {
            BoardEndCardTrailingLinks(item = item, onOpenExternalUrl = callbacks.onOpenExternalUrl)
        }
    }
}

@Composable
private fun BoardEndCardTrailingLinks(
    item: BoardItemView,
    onOpenExternalUrl: (String) -> Unit,
) {
    val discussionUrl = item.discussionUrl?.takeIf { it.isNotBlank() }
    if (!item.isSelfPost && item.url.isNotBlank()) {
        HeaderActionButton(
            label = "Original ↗",
            onClick = { onOpenExternalUrl(item.url) },
        )
    }
    if (discussionUrl != null) {
        HeaderActionButton(
            label = formatBoardCommentsLabel(item.commentCount),
            onClick = { onOpenExternalUrl(discussionUrl) },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BoardReaderPromotionButtons(
    item: BoardItemView,
    isPromoting: Boolean,
    callbacks: BoardReaderCallbacks,
    content: (@Composable () -> Unit)? = null,
) {
    val actionsEnabled = !isPromoting
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BoardReaderFinishButtons(
            item = item,
            enabled = actionsEnabled,
            callbacks = callbacks,
        )
        HeaderActionButton(
            label = if (item.isDismissed) "Restore" else "Dismiss",
            enabled = actionsEnabled,
            onClick = callbacks.onDismiss,
            modifier = Modifier.testTag("board_reader_end_dismiss_btn"),
        )
        HeaderActionButton(
            label = "Share",
            onClick = callbacks.onShare,
            modifier = Modifier.testTag("board_reader_share_btn"),
        )
        content?.invoke()
    }
}

@Composable
private fun BoardReaderFinishButtons(
    item: BoardItemView,
    enabled: Boolean,
    callbacks: BoardReaderCallbacks,
) {
    if (!item.isFinished) {
        HeaderActionButton(
            label = "✓ Mark Finished",
            style = RocheButtonStyle.PRIMARY,
            enabled = enabled,
            onClick = callbacks.onMarkFinished,
            modifier = Modifier.testTag("board_reader_finish_btn"),
        )
        HeaderActionButton(
            label = "Finish & Rank",
            style = RocheButtonStyle.SECONDARY,
            enabled = enabled,
            onClick = callbacks.onFinishAndRank,
            modifier = Modifier.testTag("board_reader_finish_rank_btn"),
        )
    } else if (item.linkedEntryId != null) {
        HeaderActionButton(
            label = "Rank",
            style = RocheButtonStyle.PRIMARY,
            enabled = enabled,
            onClick = callbacks.onFinishAndRank,
            modifier = Modifier.testTag("board_reader_rank_btn"),
        )
        HeaderActionButton(
            label = "Undo Finished",
            enabled = enabled,
            onClick = callbacks.onUnfinish,
            modifier = Modifier.testTag("board_reader_unfinish_btn"),
        )
    }
}

private const val BOARD_READER_HEADER_ITEMS = 1
private const val BOARD_PREVIEW_ASPECT_RATIO = 16f / 9f
private const val LABEL_CAST_TO_TV = "Cast to TV"
private val BOARD_VIDEO_HERO_BG = Color(0xFF1A2226)
private val BOARD_VIDEO_PLAY_SCRIM = Color(0xCC141413)
private val BOARD_VIDEO_PLAY_RING = Color(0xFFD6CEC6)
private val BOARD_VIDEO_LIGHT_INK = Color(0xFFE4DFDA)
