@file:Suppress("TooManyFunctions", "MatchingDeclarationName", "MagicNumber")

package com.grayvines.roche.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.isLocalPdfUrl
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.media.PdfRendererSession
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.PodcastPlayerState
import com.grayvines.roche.reader.ArticleBlock
import com.grayvines.roche.reader.mapBlockHeadingIndices
import com.grayvines.roche.ui.components.CommentBubbleIcon
import com.grayvines.roche.ui.components.CompactStarAndArchiveButtons
import com.grayvines.roche.ui.components.FilterChipPill
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.MoreDotsIcon
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheMetaPill
import com.grayvines.roche.ui.components.SiteFaviconBadge
import com.grayvines.roche.ui.reader.ParsedArticleBlocksState
import com.grayvines.roche.ui.reader.READER_AUTO_FINISH_SCROLL_THRESHOLD
import com.grayvines.roche.ui.reader.ReaderEndCardShell
import com.grayvines.roche.ui.reader.ReaderPlainParagraph
import com.grayvines.roche.ui.reader.ReaderScaffoldFrame
import com.grayvines.roche.ui.reader.ReaderToolbarShell
import com.grayvines.roche.ui.reader.awaitReaderViewportDwell
import com.grayvines.roche.ui.reader.buildInlineImageLightboxTarget
import com.grayvines.roche.ui.reader.computeLazyListScrollFraction
import com.grayvines.roche.ui.reader.jumpToReaderAnchor
import com.grayvines.roche.ui.reader.readerHtmlBlockItems
import com.grayvines.roche.ui.reader.readerPlainParagraphItems
import com.grayvines.roche.ui.reader.rememberParsedArticleBlocks
import com.grayvines.roche.ui.reader.splitPlainTextParagraphs
import com.grayvines.roche.ui.theme.LocalReaderFontScale
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

private data class ReaderLayoutMetrics(
    val isLocalPdf: Boolean,
    val hasPdfPages: Boolean,
    val showAudioBar: Boolean,
    val showVideoHero: Boolean,
    val showUncachedPdfCard: Boolean,
    val sectionBlockOffset: Int,
    val pdfFirstItemIndex: Int,
)

private fun resolveReaderLayoutMetrics(
    entry: InboxEntry,
    parsedState: ParsedArticleBlocksState,
    plainParagraphsCount: Int,
    pdfSession: PdfRendererSession?,
    awaitingBlankHydration: Boolean,
): ReaderLayoutMetrics {
    val isLocalPdf = isLocalPdfUrl(entry.url)
    val hasPdfPages = pdfSession != null && pdfSession.pageCount > 0
    val showAudioBar = entry.isPlayableAudio
    val showVideoHero = entry.contentType == ContentType.VIDEO
    val showUncachedPdfCard = !hasPdfPages && isPdfLikeEntry(entry) && !isLocalPdf
    val preBodyCount =
        (if (showAudioBar) 1 else 0) +
            (if (showVideoHero) 1 else 0) +
            if (showUncachedPdfCard) 1 else 0
    val sectionBlockOffset = HEADER_ITEM_COUNT + preBodyCount
    val bodyItemCount =
        computeReaderBodyItemCount(
            blocksCount = parsedState.blocks.size,
            plainCount = plainParagraphsCount,
            hasPdfPages = hasPdfPages,
            showUncachedPdfCard = showUncachedPdfCard,
            isAwaitingBody = parsedState.isParsing || awaitingBlankHydration,
        )
    return ReaderLayoutMetrics(
        isLocalPdf = isLocalPdf,
        hasPdfPages = hasPdfPages,
        showAudioBar = showAudioBar,
        showVideoHero = showVideoHero,
        showUncachedPdfCard = showUncachedPdfCard,
        sectionBlockOffset = sectionBlockOffset,
        pdfFirstItemIndex = sectionBlockOffset + bodyItemCount,
    )
}

private data class ReaderArticleCallbacks(
    val onSelectFeed: (String) -> Unit,
    val onSelectTag: (String) -> Unit,
    val onToggleArchive: () -> Unit,
    val onMarkFinished: () -> Unit,
    val onUnfinish: () -> Unit,
    val onDownloadPdf: () -> Unit,
    val onToggleAudio: () -> Unit,
    val onOpenAudioPlayer: () -> Unit,
    val onToggleOfflineAudio: () -> Unit,
    val onShare: () -> Unit,
    val onEditDetails: () -> Unit,
    val onOpenExternalUrl: (String) -> Unit,
    val onJumpToAnchor: (String) -> Unit,
    val onZoomPdfPage: (Int) -> Unit,
    val onZoomInlineImage: (ImageBitmap, ArticleBlock.ImageBlock) -> Unit,
)

private data class ReaderContentBundle(
    val parsedState: ParsedArticleBlocksState,
    val plainParagraphs: List<String>,
    val pdfSession: PdfRendererSession?,
    val awaitingBlankHydration: Boolean,
    val awaitingContent: Boolean,
    val metrics: ReaderLayoutMetrics,
)

@Composable
private fun rememberReaderContentBundle(
    entry: InboxEntry,
    isHydrating: Boolean,
    isDownloadingOffline: Boolean,
): ReaderContentBundle {
    val parsedState =
        rememberParsedArticleBlocks(
            htmlBody = resolveReaderHtmlBody(entry),
            baseUrl = entry.url,
            articleTitle = entry.title,
        )
    val pdfSession =
        rememberCachedPdfSession(
            entryId = entry.id,
            isCachedOffline = entry.isCachedOffline,
            url = entry.url,
            isDownloadingOffline = isDownloadingOffline,
        )
    val plainParagraphs = rememberReaderPlainParagraphs(entry)
    val awaitingBlankHydration = isHydrating && entry.contentHtml.isNullOrBlank()
    val awaitingContent = isHydrating || parsedState.isParsing
    val metrics =
        resolveReaderLayoutMetrics(
            entry = entry,
            parsedState = parsedState,
            plainParagraphsCount = plainParagraphs.size,
            pdfSession = pdfSession,
            awaitingBlankHydration = awaitingBlankHydration,
        )
    return ReaderContentBundle(
        parsedState = parsedState,
        plainParagraphs = plainParagraphs,
        pdfSession = pdfSession,
        awaitingBlankHydration = awaitingBlankHydration,
        awaitingContent = awaitingContent,
        metrics = metrics,
    )
}

@Composable
@Suppress("LongParameterList")
fun ReaderView(
    entry: InboxEntry,
    onAction: (MainAction) -> Unit,
    onShareEntry: (InboxEntry) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    backLabel: String = "← Inbox",
    settings: Settings = Settings(),
    isHydrating: Boolean = false,
    isDownloadingOffline: Boolean = false,
    catalogReleaseYear: Int? = null,
    playerStateFlow: StateFlow<PodcastPlayerState>? = null,
) {
    var showTypographyDrawer by rememberSaveable(entry.id) { mutableStateOf(false) }
    var activeLightboxTarget by remember(entry.id) { mutableStateOf<ReaderLightboxTarget?>(null) }
    var suppressAutoFinish by remember(entry.id) { mutableStateOf(false) }
    val coroutineScope = rememberCoroutineScope()
    val listState = key(entry.id) { rememberLazyListState() }
    val content =
        rememberReaderContentBundle(
            entry = entry,
            isHydrating = isHydrating,
            isDownloadingOffline = isDownloadingOffline,
        )

    val callbacks =
        buildReaderArticleCallbacks(
            entry = entry,
            listState = listState,
            content = content,
            coroutineScope = coroutineScope,
            onUnfinishEntry = {
                suppressAutoFinish = true
                onAction(MainAction.UnfinishFeedEntry(entry.id))
            },
            onAction = onAction,
            onShareEntry = onShareEntry,
            onOpenExternalUrl = onOpenExternalUrl,
            onOpenLightbox = { activeLightboxTarget = it },
        )

    ReaderScrollProgressEffect(
        entry = entry,
        listState = listState,
        isAwaitingContent = content.awaitingContent,
        pdfPageCount = content.pdfSession?.pageCount ?: 0,
        suppressAutoFinish = suppressAutoFinish,
        onAction = onAction,
    )

    ReaderViewScaffold(
        entry = entry,
        backLabel = backLabel,
        settings = settings,
        content = content,
        callbacks = callbacks,
        isDownloadingOffline = isDownloadingOffline,
        catalogReleaseYear = catalogReleaseYear,
        playerStateFlow = playerStateFlow,
        showTypographyDrawer = showTypographyDrawer,
        listState = listState,
        onToggleTypography = { showTypographyDrawer = !showTypographyDrawer },
        onDismissTypography = { showTypographyDrawer = false },
        onAction = onAction,
    )

    ReaderActiveLightbox(
        target = activeLightboxTarget,
        content = content,
        listState = listState,
        coroutineScope = coroutineScope,
        onDismiss = { activeLightboxTarget = null },
    )
}

@Composable
private fun ReaderActiveLightbox(
    target: ReaderLightboxTarget?,
    content: ReaderContentBundle,
    listState: LazyListState,
    coroutineScope: CoroutineScope,
    onDismiss: () -> Unit,
) {
    target?.let { activeTarget ->
        ReaderMediaLightboxDialog(
            target = activeTarget,
            onDismiss = onDismiss,
            onPdfPageChanged = { pageIdx ->
                if (content.pdfSession != null) {
                    coroutineScope.launch {
                        listState.scrollToItem(content.metrics.pdfFirstItemIndex + pageIdx)
                    }
                }
            },
        )
    }
}

@Suppress("LongParameterList")
private fun buildReaderArticleCallbacks(
    entry: InboxEntry,
    listState: LazyListState,
    content: ReaderContentBundle,
    coroutineScope: CoroutineScope,
    onUnfinishEntry: () -> Unit,
    onAction: (MainAction) -> Unit,
    onShareEntry: (InboxEntry) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onOpenLightbox: (ReaderLightboxTarget) -> Unit,
): ReaderArticleCallbacks =
    ReaderArticleCallbacks(
        onSelectFeed = { fid ->
            onAction(MainAction.CloseReader)
            onAction(MainAction.FilterByFeed(fid))
        },
        onSelectTag = { onAction(MainAction.FilterByTag(it)) },
        onToggleArchive = { onAction(MainAction.ToggleArchive(entry = entry)) },
        onMarkFinished = { onAction(MainAction.MarkFeedEntryFinished(entry.id, false)) },
        onUnfinish = onUnfinishEntry,
        onDownloadPdf = { onAction(MainAction.CacheEntryOffline(entry.id)) },
        onToggleAudio = { onAction(MainAction.PlayAudioEntry(entry.id, openFullscreen = false)) },
        onOpenAudioPlayer = {
            onAction(MainAction.PlayAudioEntry(entry.id, openFullscreen = true))
        },
        onToggleOfflineAudio = { onAction(MainAction.ToggleOfflineCache(entry.id)) },
        onShare = { onShareEntry(entry) },
        onEditDetails = { onAction(MainAction.OpenEditEntrySheet(entry.id)) },
        onOpenExternalUrl = onOpenExternalUrl,
        onJumpToAnchor = { anchorId ->
            jumpToReaderAnchor(
                anchorId = anchorId,
                parsedState = content.parsedState,
                sectionBlockOffset = content.metrics.sectionBlockOffset,
                listState = listState,
                coroutineScope = coroutineScope,
            )
        },
        onZoomPdfPage = { pageIdx ->
            content.pdfSession?.let { onOpenLightbox(ReaderLightboxTarget.PdfPage(it, pageIdx)) }
        },
        onZoomInlineImage = { bitmap, block ->
            onOpenLightbox(buildInlineImageLightboxTarget(bitmap, block))
        },
    )

@Composable
@Suppress("LongParameterList")
private fun ReaderViewScaffold(
    entry: InboxEntry,
    backLabel: String,
    settings: Settings,
    content: ReaderContentBundle,
    callbacks: ReaderArticleCallbacks,
    isDownloadingOffline: Boolean,
    catalogReleaseYear: Int?,
    playerStateFlow: StateFlow<PodcastPlayerState>?,
    showTypographyDrawer: Boolean,
    listState: LazyListState,
    onToggleTypography: () -> Unit,
    onDismissTypography: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val pdfSession = content.pdfSession
    ReaderScaffoldFrame(
        listState = listState,
        listTestTag = "reader_article_list",
        fallbackProgress = entry.readProgress,
        settings = settings,
        parsedState = content.parsedState,
        sectionBlockOffset = content.metrics.sectionBlockOffset,
        showTypographyDrawer = showTypographyDrawer,
        onDismissTypography = onDismissTypography,
        onAction = onAction,
        onJumpToAnchor = callbacks.onJumpToAnchor,
        isPdf = content.metrics.hasPdfPages,
        toolbar = {
            ReaderViewToolbar(entry, backLabel, showTypographyDrawer, onToggleTypography, onAction)
        },
        footer =
            pdfSession
                ?.takeIf { it.pageCount > 1 }
                ?.let { session ->
                    {
                        ReaderPdfJumpFooter(
                            pdfSession = session,
                            listState = listState,
                            pdfFirstItemIndex = content.metrics.pdfFirstItemIndex,
                            onZoomCurrentPage = callbacks.onZoomPdfPage,
                        )
                    }
                },
    ) { maxWidth, linkStyles ->
        readerViewBodyItems(
            entry = entry,
            content = content,
            isDownloadingOffline = isDownloadingOffline,
            catalogReleaseYear = catalogReleaseYear,
            playerStateFlow = playerStateFlow,
            dividerColor = colors.border,
            mutedColor = colors.textMuted,
            proseModifier = Modifier.readerProsePadding(content.metrics.hasPdfPages, maxWidth),
            linkStyles = linkStyles,
            callbacks = callbacks,
        )
    }
}

@Composable
private fun ReaderViewToolbar(
    entry: InboxEntry,
    backLabel: String,
    showTypographyDrawer: Boolean,
    onToggleTypography: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    ReaderToolbarShell(
        backLabel = backLabel,
        backTestTag = "reader_back_btn",
        showTypographyDrawer = showTypographyDrawer,
        typographyTestTag = "reader_typography_btn",
        onBack = { onAction(MainAction.CloseReader) },
        onToggleTypography = onToggleTypography,
    ) {
        CompactStarAndArchiveButtons(
            entry = entry,
            tagPrefix = "reader",
            outlined = false,
            onToggleStar = { onAction(MainAction.ToggleStar(entry.id)) },
            onToggleArchive = { onAction(MainAction.ToggleArchive(entry = entry)) },
        )
        RocheIconActionButton(
            contentDescription = "More entry actions",
            outlined = false,
            onClick = { onAction(MainAction.OpenContextSheet(entry.id)) },
            modifier = Modifier.testTag("reader_more_btn"),
        ) {
            MoreDotsIcon(tint = colors.textSecondary, size = 17.dp)
        }
    }
}

@Suppress("LongParameterList")
private fun LazyListScope.readerViewBodyItems(
    entry: InboxEntry,
    content: ReaderContentBundle,
    isDownloadingOffline: Boolean,
    catalogReleaseYear: Int?,
    playerStateFlow: StateFlow<PodcastPlayerState>?,
    dividerColor: Color,
    mutedColor: Color,
    proseModifier: Modifier,
    linkStyles: TextLinkStyles,
    callbacks: ReaderArticleCallbacks,
) {
    readerPreBodyItems(
        entry = entry,
        isLocalPdf = content.metrics.isLocalPdf,
        catalogReleaseYear = catalogReleaseYear,
        showUncachedPdfCard = content.metrics.showUncachedPdfCard,
        isDownloadingOffline = isDownloadingOffline,
        playerStateFlow = playerStateFlow,
        dividerColor = dividerColor,
        proseModifier = proseModifier,
        callbacks = callbacks,
    )
    readerArticleBodyContentItems(
        entry = entry,
        parsedState = content.parsedState,
        hasPdfPages = content.metrics.hasPdfPages,
        isHydrating = content.awaitingBlankHydration,
        showUncachedPdfCard = content.metrics.showUncachedPdfCard,
        plainParagraphs = content.plainParagraphs,
        proseModifier = proseModifier,
        mutedColor = mutedColor,
        linkStyles = linkStyles,
        callbacks = callbacks,
    )
    readerPdfPageItems(
        pdfSession = content.pdfSession,
        entry = entry,
        isLocalPdf = content.metrics.isLocalPdf,
        proseModifier = proseModifier,
        callbacks = callbacks,
    )
    readerFooterItem(
        entry = entry,
        isLocalPdf = content.metrics.isLocalPdf,
        proseModifier = proseModifier,
        callbacks = callbacks,
    )
}

@Composable
private fun rememberReaderPlainParagraphs(entry: InboxEntry): List<String> =
    remember(entry.contentText, entry.summary) {
        splitPlainTextParagraphs(entry.contentText?.takeIf { it.isNotBlank() } ?: entry.summary)
    }

@Composable
private fun ReaderPdfJumpFooter(
    pdfSession: PdfRendererSession,
    listState: LazyListState,
    pdfFirstItemIndex: Int,
    onZoomCurrentPage: (Int) -> Unit,
) {
    val coroutineScope = rememberCoroutineScope()
    val currentVisiblePdfPage by
        remember(listState, pdfFirstItemIndex, pdfSession.pageCount) {
            derivedStateOf {
                (listState.firstVisibleItemIndex - pdfFirstItemIndex).coerceIn(
                    0,
                    pdfSession.pageCount - 1,
                )
            }
        }
    PdfPageJumpBar(
        currentPageIndex = currentVisiblePdfPage,
        pageCount = pdfSession.pageCount,
        onJumpToPage = { pageIdx ->
            coroutineScope.launch { listState.scrollToItem(pdfFirstItemIndex + pageIdx) }
        },
        onZoomCurrentPage = onZoomCurrentPage,
    )
}

internal fun computeReaderBodyItemCount(
    blocksCount: Int,
    plainCount: Int,
    hasPdfPages: Boolean,
    showUncachedPdfCard: Boolean,
    isAwaitingBody: Boolean,
): Int =
    when {
        blocksCount > 0 -> blocksCount
        plainCount > 0 -> plainCount
        !hasPdfPages && isAwaitingBody -> 1
        !hasPdfPages && !showUncachedPdfCard -> 1
        else -> 0
    }

internal fun orderedHeadingBlockIndices(blocks: List<ArticleBlock>): List<Int> =
    mapBlockHeadingIndices(blocks).entries.sortedBy { it.value }.map { it.key }

@Composable
@Suppress("LongParameterList")
internal fun ReaderScrollProgressEffect(
    entry: InboxEntry,
    listState: LazyListState,
    isAwaitingContent: Boolean,
    pdfPageCount: Int = 0,
    suppressAutoFinish: Boolean = false,
    onAction: (MainAction) -> Unit,
) {
    val bodyLengthBucket = readerBodyCharCount(entry) + pdfPageCount
    var restoredBodyBucket by remember(entry.id) { mutableIntStateOf(-1) }
    var hasUserScrolled by remember(entry.id) { mutableStateOf(false) }
    val totalItems by
        remember(listState) { derivedStateOf { listState.layoutInfo.totalItemsCount } }
    val canScroll by
        remember(listState) {
            derivedStateOf { listState.canScrollForward || listState.canScrollBackward }
        }

    LaunchedEffect(
        entry.id,
        entry.status,
        entry.isFinished,
        bodyLengthBucket,
        totalItems,
        canScroll,
        isAwaitingContent,
        suppressAutoFinish,
    ) {
        if (!isAwaitingContent && totalItems > 0) {
            restoredBodyBucket =
                syncReaderInitialOrFitScroll(
                    entry = entry,
                    listState = listState,
                    bodyLengthBucket = bodyLengthBucket,
                    restoredBodyBucket = restoredBodyBucket,
                    totalItems = totalItems,
                    canScroll = canScroll,
                    hasUserScrolled = hasUserScrolled,
                    suppressAutoFinish = suppressAutoFinish,
                    onAction = onAction,
                )
        }
    }

    LaunchedEffect(entry.id, listState.isScrollInProgress, canScroll, suppressAutoFinish) {
        if (listState.isScrollInProgress) {
            hasUserScrolled = true
        } else if (hasUserScrolled && canScroll) {
            maybeCommitScrolledProgress(entry, listState, suppressAutoFinish, onAction)
        }
    }
}

internal fun shouldRestoreReaderScroll(entry: InboxEntry): Boolean =
    !entry.isArchived &&
        entry.readProgress in READER_RESTORE_MIN_PROGRESS..READER_RESTORE_MAX_PROGRESS

@Suppress("LongParameterList")
private suspend fun syncReaderInitialOrFitScroll(
    entry: InboxEntry,
    listState: LazyListState,
    bodyLengthBucket: Int,
    restoredBodyBucket: Int,
    totalItems: Int,
    canScroll: Boolean,
    hasUserScrolled: Boolean,
    suppressAutoFinish: Boolean,
    onAction: (MainAction) -> Unit,
): Int {
    if (canScroll && !hasUserScrolled && restoredBodyBucket != bodyLengthBucket) {
        if (shouldRestoreReaderScroll(entry)) {
            val targetIndex =
                (entry.readProgress.coerceIn(0.0, 1.0) * (totalItems - 1))
                    .roundToInt()
                    .coerceIn(0, totalItems - 1)
            listState.scrollToItem(targetIndex)
        }
        return bodyLengthBucket
    }
    if (
        shouldAutoCompleteViewportFit(entry, bodyLengthBucket, canScroll, suppressAutoFinish) &&
            awaitReaderViewportDwell(listState)
    ) {
        onAction(MainAction.UpdateReadProgress(entry.id, 1.0))
    }
    return restoredBodyBucket
}

private fun readerBodyCharCount(entry: InboxEntry): Int =
    (entry.contentHtml?.length ?: 0) +
        (entry.contentText?.length ?: 0) +
        (entry.summary?.length ?: 0)

private fun shouldAutoCompleteViewportFit(
    entry: InboxEntry,
    bodyLengthBucket: Int,
    canScroll: Boolean,
    suppressAutoFinish: Boolean,
): Boolean {
    val isReadableText =
        entry.contentType != ContentType.VIDEO &&
            entry.contentType != ContentType.AUDIO &&
            !entry.isPodcastEpisode
    return entry.isNew &&
        !suppressAutoFinish &&
        isReadableText &&
        bodyLengthBucket > 0 &&
        !canScroll &&
        entry.readProgress < READER_AUTO_FINISH_SCROLL_THRESHOLD
}

private fun maybeCommitScrolledProgress(
    entry: InboxEntry,
    listState: LazyListState,
    suppressAutoFinish: Boolean,
    onAction: (MainAction) -> Unit,
) {
    if (
        entry.contentType == ContentType.VIDEO ||
            entry.contentType == ContentType.AUDIO ||
            entry.isPodcastEpisode
    ) {
        return
    }
    val rawProgress = computeLazyListScrollFraction(listState) ?: return
    val effectiveProgress =
        if (suppressAutoFinish && rawProgress >= READER_AUTO_FINISH_SCROLL_THRESHOLD) {
            SUPPRESSED_MAX_PROGRESS
        } else {
            rawProgress
        }
    val crossedCompletion =
        effectiveProgress >= READER_AUTO_FINISH_SCROLL_THRESHOLD &&
            entry.readProgress < READER_AUTO_FINISH_SCROLL_THRESHOLD
    if (
        crossedCompletion || abs(effectiveProgress - entry.readProgress) >= READ_PROGRESS_MIN_DELTA
    ) {
        onAction(MainAction.UpdateReadProgress(entry.id, effectiveProgress))
    }
}

internal fun computeLiveReaderProgress(
    entry: InboxEntry,
    listState: LazyListState,
    isAwaitingContent: Boolean,
): Double? {
    if (entry.contentType == ContentType.VIDEO || entry.contentType == ContentType.AUDIO) {
        return null
    }
    val scrollFraction = computeLazyListScrollFraction(listState)
    return when {
        scrollFraction != null -> scrollFraction
        !entry.isPlayableAudio &&
            !isAwaitingContent &&
            listState.layoutInfo.totalItemsCount > 0 &&
            readerBodyCharCount(entry) > 0 -> 1.0
        else -> null
    }
}

private fun LazyListScope.readerFooterItem(
    entry: InboxEntry,
    isLocalPdf: Boolean,
    proseModifier: Modifier,
    callbacks: ReaderArticleCallbacks,
) {
    item(key = "reader_footer") {
        Box(modifier = proseModifier) {
            ReaderEndCard(
                entry = entry,
                isLocalPdf = isLocalPdf,
                onToggleArchive = callbacks.onToggleArchive,
                onMarkFinished = callbacks.onMarkFinished,
                onUnfinish = callbacks.onUnfinish,
                onShare = callbacks.onShare,
                onEditDetails = callbacks.onEditDetails,
                onOpenExternalUrl = callbacks.onOpenExternalUrl,
            )
        }
    }
}

@Suppress("LongParameterList")
private fun LazyListScope.readerPreBodyItems(
    entry: InboxEntry,
    isLocalPdf: Boolean,
    catalogReleaseYear: Int?,
    showUncachedPdfCard: Boolean,
    isDownloadingOffline: Boolean,
    playerStateFlow: StateFlow<PodcastPlayerState>?,
    dividerColor: Color,
    proseModifier: Modifier,
    callbacks: ReaderArticleCallbacks,
) {
    item(key = "reader_header") {
        Box(modifier = proseModifier) {
            ReaderHeaderItem(
                entry = entry,
                isLocalPdf = isLocalPdf,
                catalogReleaseYear = catalogReleaseYear,
                dividerColor = dividerColor,
                onSelectFeed = callbacks.onSelectFeed,
                onSelectTag = callbacks.onSelectTag,
                onOpenExternalUrl = callbacks.onOpenExternalUrl,
            )
        }
    }
    if (entry.isPlayableAudio) {
        item(key = "reader_audio_bar") {
            ReaderAudioBarSlot(
                entry = entry,
                playerStateFlow = playerStateFlow,
                isDownloadingOffline = isDownloadingOffline,
                callbacks = callbacks,
                modifier = proseModifier,
            )
        }
    }
    if (entry.contentType == ContentType.VIDEO) {
        item(key = "reader_video_hero") {
            ReaderVideoHeroCard(
                entry = entry,
                onWatchExternal = callbacks.onOpenExternalUrl,
                onMarkFinished = callbacks.onMarkFinished,
                onUnfinish = callbacks.onUnfinish,
                onToggleDismiss = callbacks.onToggleArchive,
                modifier = proseModifier,
            )
        }
    }
    if (showUncachedPdfCard) {
        item(key = "reader_uncached_pdf") {
            ReaderUncachedPdfCard(
                externalUrl = entry.url.takeIf { it.isNotBlank() },
                isDownloading = isDownloadingOffline,
                onDownloadPdf = callbacks.onDownloadPdf,
                onOpenExternalUrl = callbacks.onOpenExternalUrl,
                modifier = proseModifier,
            )
        }
    }
}

@Composable
private fun ReaderAudioBarSlot(
    entry: InboxEntry,
    playerStateFlow: StateFlow<PodcastPlayerState>?,
    isDownloadingOffline: Boolean,
    callbacks: ReaderArticleCallbacks,
    modifier: Modifier = Modifier,
) {
    val playerState = playerStateFlow?.collectAsStateWithLifecycle()?.value
    ReaderAudioPlayerCard(
        entry = entry,
        playerState = playerState,
        isDownloadingOffline = isDownloadingOffline,
        onTogglePlay = callbacks.onToggleAudio,
        onOpenPlayer = callbacks.onOpenAudioPlayer,
        onToggleOffline = callbacks.onToggleOfflineAudio,
        modifier = modifier,
    )
}

private fun Modifier.readerProsePadding(hasPdfPages: Boolean, maxWidth: Dp): Modifier =
    if (hasPdfPages && maxWidth < 500.dp) this.padding(horizontal = 10.dp) else this

@Suppress("LongParameterList")
private fun LazyListScope.readerArticleBodyContentItems(
    entry: InboxEntry,
    parsedState: ParsedArticleBlocksState,
    hasPdfPages: Boolean,
    isHydrating: Boolean,
    showUncachedPdfCard: Boolean,
    plainParagraphs: List<String>,
    proseModifier: Modifier,
    mutedColor: Color,
    linkStyles: TextLinkStyles,
    callbacks: ReaderArticleCallbacks,
) {
    if (parsedState.blocks.isNotEmpty()) {
        readerHtmlBlockItems(
            blocks = parsedState.blocks,
            keyPrefix = "block",
            linkStyles = linkStyles,
            baseUrl = entry.url,
            onOpenUrl = callbacks.onOpenExternalUrl,
            onZoomImage = callbacks.onZoomInlineImage,
            itemModifier = proseModifier,
        )
    } else if (plainParagraphs.isNotEmpty()) {
        readerPlainParagraphItems(
            paragraphs = plainParagraphs,
            keyPrefix = "plain",
            itemModifier = proseModifier,
        )
    } else if (!hasPdfPages && (parsedState.isParsing || isHydrating)) {
        item(key = "reader_loading") {
            Text(
                text = "Loading full article…",
                color = mutedColor,
                fontSize = 14.sp,
                modifier = proseModifier,
            )
        }
    } else if (!hasPdfPages && !showUncachedPdfCard) {
        item(key = "reader_empty") {
            Text(
                text = "Full article text is not cached locally for this item.",
                color = mutedColor,
                fontSize = 14.sp,
                modifier = proseModifier,
            )
        }
    }
}

private fun LazyListScope.readerPdfPageItems(
    pdfSession: PdfRendererSession?,
    entry: InboxEntry,
    isLocalPdf: Boolean,
    proseModifier: Modifier,
    callbacks: ReaderArticleCallbacks,
) {
    if (pdfSession == null || pdfSession.pageCount <= 0) return
    items(count = pdfSession.pageCount, key = { idx -> "pdf_page_$idx" }) { idx ->
        PdfPageCardItem(
            session = pdfSession,
            pageIndex = idx,
            onZoomPage = callbacks.onZoomPdfPage,
        )
    }
    if (pdfSession.isTruncated) {
        item(key = "reader_pdf_truncated") {
            Box(modifier = proseModifier) {
                PdfTruncationNoticeCard(
                    renderedPages = pdfSession.pageCount,
                    totalPages = pdfSession.totalPageCount,
                    externalUrl = entry.url.takeIf { !isLocalPdf && it.isNotBlank() },
                    onOpenExternalUrl = callbacks.onOpenExternalUrl,
                )
            }
        }
    }
}

@Composable
private fun ReaderHeaderItem(
    entry: InboxEntry,
    isLocalPdf: Boolean,
    catalogReleaseYear: Int?,
    dividerColor: Color,
    onSelectFeed: (String) -> Unit,
    onSelectTag: (String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    Column {
        ReaderArticleHeader(
            entry = entry,
            isLocalPdf = isLocalPdf,
            catalogReleaseYear = catalogReleaseYear,
            onSelectFeed = onSelectFeed,
            onOpenExternalUrl = onOpenExternalUrl,
        )
        if (entry.tags.isNotEmpty()) {
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            ) {
                entry.tags.forEach { tag ->
                    FilterChipPill(
                        label = "#$tag",
                        selected = false,
                        onClick = { onSelectTag(tag) },
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(14.dp))
        HorizontalDivider(color = dividerColor, thickness = 1.dp)
        Spacer(modifier = Modifier.height(2.dp))
    }
}

private data class ReaderEndCardPresentation(
    val showFinishCta: Boolean,
    val showUnfinishCta: Boolean,
    val headingText: String,
    val dismissLabel: String?,
    val externalUrl: String?,
    val discussions: List<com.grayvines.roche.core.DiscussionLink> = emptyList(),
)

private fun resolveReaderEndCardModel(
    entry: InboxEntry,
    isLocalPdf: Boolean,
): ReaderEndCardPresentation {
    val isWantEntry = !entry.inFeedInbox
    val headingText =
        when {
            entry.isFinished -> LABEL_FINISHED
            entry.isDismissed -> "Dismissed"
            else -> "Finished reading?"
        }
    val dismissLabel =
        when {
            entry.isDismissed && isWantEntry -> "Restore to Queue"
            entry.isDismissed -> "Mark New"
            entry.isFinished && isWantEntry -> null
            isWantEntry -> "Remove from Queue"
            else -> "Dismiss"
        }
    return ReaderEndCardPresentation(
        showFinishCta = !entry.isFinished,
        showUnfinishCta = entry.isFinished,
        headingText = headingText,
        dismissLabel = dismissLabel,
        externalUrl = entry.url.takeIf { !isLocalPdf && it.isNotBlank() },
        discussions = visibleExternalDiscussions(entry),
    )
}

@Suppress("LongParameterList")
@Composable
private fun ReaderEndCard(
    entry: InboxEntry,
    isLocalPdf: Boolean,
    onToggleArchive: () -> Unit,
    onMarkFinished: () -> Unit,
    onUnfinish: () -> Unit,
    onShare: () -> Unit,
    onEditDetails: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val presentation = resolveReaderEndCardModel(entry = entry, isLocalPdf = isLocalPdf)
    ReaderEndCardShell(
        headingText = presentation.headingText,
        isFinished = entry.isFinished,
        bottomPadding = 20.dp,
    ) {
        ReaderEndCardActionsRow(
            presentation = presentation,
            onToggleArchive = onToggleArchive,
            onMarkFinished = onMarkFinished,
            onUnfinish = onUnfinish,
            onShare = onShare,
            onEditDetails = onEditDetails,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Suppress("LongParameterList")
@Composable
private fun ReaderEndCardActionsRow(
    presentation: ReaderEndCardPresentation,
    onToggleArchive: () -> Unit,
    onMarkFinished: () -> Unit,
    onUnfinish: () -> Unit,
    onShare: () -> Unit,
    onEditDetails: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (presentation.showFinishCta) {
            HeaderActionButton(
                label = LABEL_FINISHED,
                style = RocheButtonStyle.PRIMARY,
                onClick = onMarkFinished,
                modifier = Modifier.testTag("reader_end_finished_btn"),
            )
        }
        if (presentation.showUnfinishCta) {
            HeaderActionButton(
                label = "Undo Finished",
                style = RocheButtonStyle.SECONDARY,
                onClick = onUnfinish,
                modifier = Modifier.testTag("reader_end_unfinish_btn"),
            )
        }
        presentation.dismissLabel?.let { label ->
            HeaderActionButton(
                label = label,
                style = RocheButtonStyle.SECONDARY,
                onClick = onToggleArchive,
                modifier = Modifier.testTag("reader_end_archive_btn"),
            )
        }
        HeaderActionButton(
            label = "Edit Details",
            onClick = onEditDetails,
            modifier = Modifier.testTag("reader_end_edit_btn"),
        )
        HeaderActionButton(label = "Share", onClick = onShare)
        presentation.externalUrl?.let { url ->
            HeaderActionButton(
                label = "Original ↗",
                onClick = { onOpenExternalUrl(url) },
                modifier = Modifier.testTag("reader_end_original_btn"),
            )
        }
        presentation.discussions.forEachIndexed { idx, link ->
            HeaderActionButton(
                label = "${link.displayLabel} ↗",
                onClick = { onOpenExternalUrl(link.url) },
                modifier = Modifier.testTag("reader_end_discussion_btn_$idx"),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReaderArticleHeader(
    entry: InboxEntry,
    isLocalPdf: Boolean = isLocalPdfUrl(entry.url),
    catalogReleaseYear: Int? = null,
    onSelectFeed: (String) -> Unit = {},
    onOpenExternalUrl: (String) -> Unit = {},
) {
    val colors = LocalRocheColors.current
    val scale = LocalReaderFontScale.current
    val headlineFamily = currentHeadlineFontFamily()
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SelectionContainer {
            Text(
                text = remember(entry.title) { formatInlineMathAnnotated(entry.title) },
                color = colors.textPrimary,
                fontFamily = headlineFamily,
                fontSize = (23f * scale).sp,
                lineHeight = (29.5f * scale).sp,
                fontWeight = FontWeight.Medium,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            ReaderStateBadgePill(entry = entry)
            ReaderBylineFeedChip(entry = entry, onSelectFeed = onSelectFeed)
            Text(
                text = formatReaderByline(entry, catalogReleaseYear),
                color = colors.textMuted,
                fontSize = 12.sp,
                fontWeight = FontWeight.Normal,
            )
            if (!isLocalPdf && entry.url.isNotBlank()) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier =
                        Modifier.minimumInteractiveComponentSize()
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { onOpenExternalUrl(entry.url) }
                            .semantics { role = Role.Button }
                            .padding(horizontal = 4.dp, vertical = 2.dp)
                            .testTag("reader_byline_original_btn"),
                ) {
                    Text(
                        text = "Original ↗",
                        color = colors.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Normal,
                    )
                }
            }
            visibleExternalDiscussions(entry).forEachIndexed { idx, link ->
                ReaderDiscussionLinkPill(
                    label = link.displayLabel,
                    onClick = { onOpenExternalUrl(link.url) },
                    modifier = Modifier.testTag("reader_byline_discussion_$idx"),
                )
            }
        }
    }
}

@Composable
private fun ReaderDiscussionLinkPill(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val shape = RoundedCornerShape(6.dp)
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .minimumInteractiveComponentSize()
                .clip(shape)
                .clickable(onClick = onClick)
                .semantics { role = Role.Button },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier =
                Modifier.clip(shape)
                    .background(colors.surfaceElevated)
                    .border(1.dp, colors.border, shape)
                    .padding(horizontal = 7.dp, vertical = 3.dp),
        ) {
            CommentBubbleIcon(tint = colors.accentEcru, size = 12.dp)
            Text(
                text = "$label ↗",
                color = colors.accentEcru,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun ReaderStateBadgePill(entry: InboxEntry) {
    val colors = LocalRocheColors.current
    if (entry.isFinished) {
        RocheMetaPill(
            text = LABEL_FINISHED,
            textColor = colors.accentVerdigris,
            modifier = Modifier.testTag("reader_state_badge"),
        )
    } else if (entry.isDismissed) {
        RocheMetaPill(
            text = "✕ Dismissed",
            textColor = colors.textMuted,
            modifier = Modifier.testTag("reader_state_badge"),
        )
    }
}

@Composable
private fun ReaderBylineFeedChip(
    entry: InboxEntry,
    onSelectFeed: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val feedId = entry.feedId
    val baseMod =
        if (feedId != null) {
            Modifier.minimumInteractiveComponentSize()
                .clip(RoundedCornerShape(6.dp))
                .clickable { onSelectFeed(feedId) }
                .semantics { role = Role.Button }
                .padding(end = 4.dp, top = 2.dp, bottom = 2.dp)
        } else {
            Modifier
        }
    Row(
        modifier = baseMod,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        SiteFaviconBadge(
            primaryFaviconUrl = entry.faviconUrl,
            fallbackFaviconUrl = entry.fallbackFaviconUrl,
            domain = entry.displayDomain,
            title = entry.feedTitle,
            size = 15.dp,
        )
        Text(
            text = entry.feedTitle,
            color = colors.accentBlue,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun ReaderBodyContent(
    entry: InboxEntry,
    onOpenExternalUrl: (String) -> Unit = {},
) {
    val htmlBody = resolveReaderHtmlBody(entry)
    val parsedState =
        rememberParsedArticleBlocks(
            htmlBody = htmlBody,
            baseUrl = entry.url,
            articleTitle = entry.title,
        )
    var activeImageTarget by
        remember(entry.id) { mutableStateOf<ReaderLightboxTarget.InlineImage?>(null) }
    SelectionContainer {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (parsedState.blocks.isNotEmpty()) {
                StructuredHtmlArticleContent(
                    blocks = parsedState.blocks,
                    baseUrl = entry.url,
                    onOpenUrl = onOpenExternalUrl,
                    onZoomImage = { bitmap, block ->
                        activeImageTarget = buildInlineImageLightboxTarget(bitmap, block)
                    },
                )
            } else if (parsedState.isParsing) {
                Text(
                    text = "Loading notes…",
                    color = LocalRocheColors.current.textMuted,
                    fontSize = 14.sp,
                )
            } else {
                ReaderPlainTextParagraphs(entry = entry)
            }
        }
    }
    if (!isLocalPdfUrl(entry.url) && entry.url.isNotBlank()) {
        Spacer(modifier = Modifier.height(8.dp))
        HeaderActionButton(
            label = "Open Original Link ↗",
            onClick = { onOpenExternalUrl(entry.url) },
        )
    }
    activeImageTarget?.let { target ->
        ReaderMediaLightboxDialog(target = target, onDismiss = { activeImageTarget = null })
    }
}

@Composable
internal fun ReaderPlainTextParagraphs(entry: InboxEntry) {
    val colors = LocalRocheColors.current
    val bodyParagraphs = rememberReaderPlainParagraphs(entry)

    if (bodyParagraphs.isEmpty()) {
        Text(
            text = "Full article text is not cached locally for this item.",
            color = colors.textMuted,
            fontSize = 14.sp,
        )
        Spacer(modifier = Modifier.height(12.dp))
    } else {
        bodyParagraphs.forEach { paragraph ->
            ReaderPlainParagraph(paragraph = paragraph)
            Spacer(modifier = Modifier.height(14.dp))
        }
    }
}

internal fun resolveReaderHtmlBody(entry: InboxEntry): String? =
    entry.contentHtml?.takeIf { it.isNotBlank() }
        ?: entry.summary?.takeIf { "<" in it || "&" in it }

private fun formatReaderByline(entry: InboxEntry, catalogReleaseYear: Int? = null): String =
    buildList {
        entry.author?.takeIf { it.isNotBlank() }?.let { add(it) }
        val dateLabel =
            if (!entry.publishedAt.isNullOrBlank()) {
                entry.formattedPublishedLabel
            } else if (catalogReleaseYear != null && catalogReleaseYear > 0) {
                catalogReleaseYear.toString()
            } else {
                entry.formattedPublishedLabel
            }
        add(dateLabel)
        add(entry.readEstimateLabel)
        if (entry.isCachedOffline) {
            add("Offline")
        }
    }
    .joinToString(" · ", prefix = "· ")

private const val HEADER_ITEM_COUNT = 1
private const val READ_PROGRESS_MIN_DELTA = 0.05
private const val SUPPRESSED_MAX_PROGRESS = 0.95
private const val LABEL_FINISHED = "✓ Finished"
private const val READER_RESTORE_MIN_PROGRESS = 0.02
private const val READER_RESTORE_MAX_PROGRESS = 0.95
