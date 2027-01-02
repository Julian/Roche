package com.grayvines.roche.ui.reader

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import com.grayvines.roche.core.ResolvedFoundInLink
import com.grayvines.roche.core.cleanSearchSnippetText
import com.grayvines.roche.core.containsReaderHtmlMarkup
import com.grayvines.roche.core.extractEntryFetchError
import com.grayvines.roche.core.extractEpubPosition
import com.grayvines.roche.core.extractFoundInSources
import com.grayvines.roche.core.extractPlainTextFromHtml
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.isAbstractOnlyPaperHtml
import com.grayvines.roche.core.isLocalDocumentUrl
import com.grayvines.roche.core.sanitizeFoundInExternalUrl
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.REBROADCAST_SPARSE_PROSE_CHARS
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.media.OfflineDownloadProgress
import com.grayvines.roche.media.PdfRendererSession
import com.grayvines.roche.media.isFetchableFullReaderUrl
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ReaderRebroadcastBundle
import com.grayvines.roche.model.ReaderSimulcastBundle
import com.grayvines.roche.playback.PodcastPlayerState
import com.grayvines.roche.playback.extractPodcastTranscriptUrl
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.playback.smarttube.toSmartTubeVideoRequest
import com.grayvines.roche.reader.ArticleBlock
import com.grayvines.roche.ui.boards.visibleExternalDiscussions
import com.grayvines.roche.ui.components.CommentBubbleIcon
import com.grayvines.roche.ui.components.CompactStarAndArchiveButtons
import com.grayvines.roche.ui.components.DeArrowToggleButton
import com.grayvines.roche.ui.components.FilterChipPill
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.MoreDotsIcon
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheMetaPill
import com.grayvines.roche.ui.components.RocheTappablePill
import com.grayvines.roche.ui.components.SiteFaviconBadge
import com.grayvines.roche.ui.components.rememberInboxEntryDeArrow
import com.grayvines.roche.ui.shell.LinkEntrySheetMode
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalReaderFontScale
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import uniffi.roche_core.ArticleFetchError as CoreArticleFetchError
import uniffi.roche_core.EpubReadingPosition

private data class ReaderLayoutMetrics(
    val isLocalPdf: Boolean,
    val isEpubMode: Boolean = false,
    val showBookHeader: Boolean = true,
    val hasPdfPages: Boolean,
    val showUncachedPdfCard: Boolean,
    val sectionBlockOffset: Int,
    val pdfFirstItemIndex: Int,
)

private data class ReaderSimulcastPresentation(
    val bundle: ReaderSimulcastBundle?,
    val audioEntry: InboxEntry?,
    val videoEntry: InboxEntry?,
    val isStaticVideo: Boolean,
    val isAudioDownloadingOffline: Boolean,
    val audioDownloadProgress: OfflineDownloadProgress? = null,
)

private fun resolveReaderSimulcastPresentation(
    entry: InboxEntry,
    simulcastBundle: ReaderSimulcastBundle?,
    isAudioDownloadingOffline: Boolean,
    audioDownloadProgress: OfflineDownloadProgress?,
): ReaderSimulcastPresentation {
    val audioEntry = simulcastBundle?.audioEntry ?: entry.takeIf { it.isPlayableAudio }
    val videoEntry = simulcastBundle?.videoEntry ?: entry.takeIf { it.isVideo }
    val isStaticVideo = simulcastBundle?.isStaticVideo == true && videoEntry != null
    return ReaderSimulcastPresentation(
        bundle = simulcastBundle,
        audioEntry = audioEntry,
        videoEntry = videoEntry,
        isStaticVideo = isStaticVideo,
        isAudioDownloadingOffline = isAudioDownloadingOffline,
        audioDownloadProgress = audioDownloadProgress,
    )
}

private fun resolveReaderLayoutMetrics(
    entry: InboxEntry,
    simulcast: ReaderSimulcastPresentation,
    parsedState: ParsedArticleBlocksState,
    plainParagraphsCount: Int,
    pdfSession: PdfRendererSession?,
    awaitingBlankHydration: Boolean,
    epubController: ReaderEpubController? = null,
): ReaderLayoutMetrics {
    val isEpubMode = entry.contentType == ContentType.EPUB
    val isLocalDoc = isLocalDocumentUrl(entry.url)
    val showBookHeader = !isEpubMode || epubController?.shouldShowBookHeader != false
    val hasPdfPages = !isEpubMode && pdfSession != null && pdfSession.pageCount > 0
    val showUncachedPdfCard =
        shouldShowUncachedPdfCard(
            entry = entry,
            isEpubMode = isEpubMode,
            isLocalDoc = isLocalDoc,
            hasPdfPages = hasPdfPages,
            parsedState = parsedState,
            awaitingBlankHydration = awaitingBlankHydration,
        )
    val sectionBlockOffset =
        computeReaderSectionBlockOffset(
            showBookHeader = showBookHeader,
            showAudioBar = simulcast.audioEntry != null,
            showVideoHero = simulcast.videoEntry != null,
            showUncachedPdfCard = showUncachedPdfCard,
        )
    val bodyItemCount =
        computeReaderBodyItemCount(
            blocksCount = parsedState.blocks.size,
            plainCount = plainParagraphsCount,
            hasPdfPages = hasPdfPages,
            showUncachedPdfCard = showUncachedPdfCard,
            isAwaitingBody = parsedState.isParsing || awaitingBlankHydration,
        )
    return ReaderLayoutMetrics(
        isLocalPdf = isLocalDoc,
        isEpubMode = isEpubMode,
        showBookHeader = showBookHeader,
        hasPdfPages = hasPdfPages,
        showUncachedPdfCard = showUncachedPdfCard,
        sectionBlockOffset = sectionBlockOffset,
        pdfFirstItemIndex = sectionBlockOffset + bodyItemCount,
    )
}

private fun shouldShowUncachedPdfCard(
    entry: InboxEntry,
    isEpubMode: Boolean,
    isLocalDoc: Boolean,
    hasPdfPages: Boolean,
    parsedState: ParsedArticleBlocksState,
    awaitingBlankHydration: Boolean,
): Boolean {
    if (isEpubMode || hasPdfPages || isLocalDoc) return false
    val hasRenderedProse =
        parsedState.blocks.isNotEmpty() || parsedState.isParsing || awaitingBlankHydration
    return !hasRenderedProse && isPdfLikeEntry(entry)
}

private fun computeReaderSectionBlockOffset(
    showBookHeader: Boolean,
    showAudioBar: Boolean,
    showVideoHero: Boolean,
    showUncachedPdfCard: Boolean,
): Int {
    val headerCount = if (showBookHeader) HEADER_ITEM_COUNT else 0
    val preBodyFlags = listOf(showAudioBar, showVideoHero, showUncachedPdfCard)
    return headerCount + preBodyFlags.count { it }
}

private data class ReaderArticleCallbacks(
    val onSelectFeed: (String) -> Unit,
    val onSelectTag: (String) -> Unit,
    val onToggleArchive: () -> Unit,
    val onMarkFinished: () -> Unit,
    val onFinishAndRank: () -> Unit,
    val onRankFinished: () -> Unit,
    val onUnfinish: () -> Unit,
    val onDownloadPdf: () -> Unit,
    val onCancelDownloadPdf: () -> Unit,
    val onToggleAudio: () -> Unit,
    val onOpenAudioPlayer: () -> Unit,
    val onToggleOfflineAudio: () -> Unit,
    val onCancelOfflineAudio: () -> Unit,
    val isInAudioUpNext: Boolean,
    val onPlayNextAudio: () -> Unit,
    val onToggleAudioUpNext: () -> Unit,
    val onShare: () -> Unit,
    val onEditDetails: () -> Unit,
    val onFetchFullArticle: () -> Unit,
    val onOpenExternalUrl: (String) -> Unit,
    val onWatchVideo: (String) -> Unit,
    val isSmartTubeConnected: Boolean,
    val onQueueOnSmartTube: () -> Unit,
    val onJumpToAnchor: (String) -> Unit,
    val onZoomPdfPage: (Int) -> Unit,
    val onZoomInlineImage: (ImageBitmap, ArticleBlock.ImageBlock) -> Unit,
    val onOpenRebroadcastEditions: () -> Unit = {},
    val onOpenLatestRebroadcast: (String) -> Unit = {},
    val onUnlinkRebroadcast: (String) -> Unit = {},
    val onDismissRebroadcastCue: (String) -> Unit = {},
    val onLinkRebroadcast: (String) -> Unit = {},
    val onOpenFoundInSource: (ResolvedFoundInLink) -> Unit = {},
)

private data class ReaderContentBundle(
    val parsedState: ParsedArticleBlocksState,
    val effectiveBaseUrl: String,
    val plainParagraphs: List<String>,
    val pdfSession: PdfRendererSession?,
    val epubController: ReaderEpubController? = null,
    val fetchError: CoreArticleFetchError?,
    val awaitingBlankHydration: Boolean,
    val awaitingContent: Boolean,
    val simulcast: ReaderSimulcastPresentation,
    val rebroadcastBundle: ReaderRebroadcastBundle? = null,
    val metrics: ReaderLayoutMetrics,
)

private data class ReaderBodyMediaSources(
    val effectiveHtml: String?,
    val effectiveBaseUrl: String,
    val parsedState: ParsedArticleBlocksState,
    val pdfSession: PdfRendererSession?,
    val plainParagraphs: List<String>,
)

@Composable
private fun rememberReaderBodyMediaSources(
    entry: InboxEntry,
    simulcastBundle: ReaderSimulcastBundle?,
    rebroadcastBundle: ReaderRebroadcastBundle?,
    epubController: ReaderEpubController?,
    isDownloadingOffline: Boolean,
): ReaderBodyMediaSources {
    val isEpubMode = entry.contentType == ContentType.EPUB
    if (isEpubMode) {
        return ReaderBodyMediaSources(
            effectiveHtml = null,
            effectiveBaseUrl = entry.url,
            parsedState =
                epubController?.currentChapterParsedState
                    ?: ParsedArticleBlocksState(emptyList(), isParsing = false),
            pdfSession = null,
            plainParagraphs = emptyList(),
        )
    }
    val resolvedProse =
        remember(entry, simulcastBundle, rebroadcastBundle) {
            resolveEffectiveReaderProse(entry, simulcastBundle, rebroadcastBundle)
        }
    val parsedState =
        rememberParsedArticleBlocks(
            htmlBody = resolvedProse.html,
            baseUrl = resolvedProse.baseUrl,
            articleTitle = entry.title,
        )
    val pdfSession =
        rememberCachedPdfSession(
            entryId = entry.id,
            isCachedOffline = entry.isCachedOffline,
            url = entry.url,
            isDownloadingOffline = isDownloadingOffline,
        )
    val plainParagraphs = rememberReaderPlainParagraphs(entry, resolvedProse.plainTextOverride)
    return ReaderBodyMediaSources(
        effectiveHtml = resolvedProse.html,
        effectiveBaseUrl = resolvedProse.baseUrl,
        parsedState = parsedState,
        pdfSession = pdfSession,
        plainParagraphs = plainParagraphs,
    )
}

@Composable
private fun rememberReaderContentBundle(
    entry: InboxEntry,
    simulcastBundle: ReaderSimulcastBundle?,
    rebroadcastBundle: ReaderRebroadcastBundle?,
    epubController: ReaderEpubController?,
    isHydrating: Boolean,
    isDownloadingOffline: Boolean,
    isAudioDownloadingOffline: Boolean,
    audioDownloadProgress: OfflineDownloadProgress?,
): ReaderContentBundle {
    val isEpubMode = entry.contentType == ContentType.EPUB
    val simulcast =
        remember(entry, simulcastBundle, isAudioDownloadingOffline, audioDownloadProgress) {
            resolveReaderSimulcastPresentation(
                entry = entry,
                simulcastBundle = simulcastBundle,
                isAudioDownloadingOffline = isAudioDownloadingOffline,
                audioDownloadProgress = audioDownloadProgress,
            )
        }
    val sources =
        rememberReaderBodyMediaSources(
            entry = entry,
            simulcastBundle = simulcastBundle,
            rebroadcastBundle = rebroadcastBundle,
            epubController = epubController,
            isDownloadingOffline = isDownloadingOffline,
        )
    val fetchError =
        remember(entry.isVideo, isEpubMode, entry.metadataJson) {
            if (entry.isVideo || isEpubMode) null else extractEntryFetchError(entry.metadataJson)
        }
    val awaitingBlankHydration = !isEpubMode && isHydrating && sources.effectiveHtml.isNullOrBlank()
    val awaitingContent = !isEpubMode && (isHydrating || sources.parsedState.isParsing)
    val metrics =
        resolveReaderLayoutMetrics(
            entry = entry,
            simulcast = simulcast,
            parsedState = sources.parsedState,
            plainParagraphsCount = sources.plainParagraphs.size,
            pdfSession = sources.pdfSession,
            awaitingBlankHydration = awaitingBlankHydration,
            epubController = epubController,
        )
    return ReaderContentBundle(
        parsedState = sources.parsedState,
        effectiveBaseUrl = sources.effectiveBaseUrl,
        plainParagraphs = sources.plainParagraphs,
        pdfSession = sources.pdfSession,
        epubController = epubController,
        fetchError = fetchError,
        awaitingBlankHydration = awaitingBlankHydration,
        awaitingContent = awaitingContent,
        simulcast = simulcast,
        rebroadcastBundle = rebroadcastBundle,
        metrics = metrics,
    )
}

@Composable
private fun rememberAutoFinishSuppression(
    entryId: String,
    isFinished: Boolean,
    contentResetSeq: Long,
): MutableState<Boolean> {
    val suppress = remember(entryId) { mutableStateOf(false) }
    var lastResetSeq by remember(entryId) { mutableLongStateOf(contentResetSeq) }
    var lastIsFinished by remember(entryId) { mutableStateOf(isFinished) }
    LaunchedEffect(entryId, isFinished, contentResetSeq) {
        if (contentResetSeq != lastResetSeq) {
            lastResetSeq = contentResetSeq
            suppress.value = false
        }
        if (lastIsFinished && !isFinished) {
            suppress.value = true
        }
        lastIsFinished = isFinished
    }
    return suppress
}

private class ReaderOverlayState(
    initialShowTypography: Boolean = false,
    initialShowLinkedSources: Boolean = false,
) {
    var showTypographyDrawer by mutableStateOf(initialShowTypography)
    var showLinkedSourcesSheet by mutableStateOf(initialShowLinkedSources)
    var showRebroadcastEditionsSheet by mutableStateOf(false)
    var showEpubTocSheet by mutableStateOf(false)
    var showEpubSearchSheet by mutableStateOf(false)
    var activeLightboxTarget by mutableStateOf<ReaderLightboxTarget?>(null)
    var activeTappedLink by mutableStateOf<TappedReaderLink?>(null)
}

@Composable
private fun rememberEffectiveFoundInLinks(
    entry: InboxEntry,
    foundInLinks: List<ResolvedFoundInLink>?,
): List<ResolvedFoundInLink> =
    foundInLinks
        ?: remember(entry.metadataJson) {
            extractFoundInSources(entry.metadataJson).map { source ->
                ResolvedFoundInLink(
                    source = source.copy(url = sanitizeFoundInExternalUrl(source.url)),
                    targetEntryId = source.entryId,
                )
            }
        }

@Composable
private fun rememberReaderLinkOrigin(
    entry: InboxEntry,
    simulcastBundle: ReaderSimulcastBundle?,
    rebroadcastBundle: ReaderRebroadcastBundle?,
): ReaderLinkOrigin =
    remember(
        entry.id,
        entry.title,
        entry.url,
        entry.feedTitle,
        simulcastBundle,
        rebroadcastBundle,
    ) {
        buildReaderLinkOrigin(
            entry = entry,
            simulcastBundle = simulcastBundle,
            rebroadcastBundle = rebroadcastBundle,
        )
    }

@Composable
private fun rememberOptionalReaderEpubController(
    entry: InboxEntry,
    savedEpubPosition: EpubReadingPosition?,
    isDownloadingOffline: Boolean,
    onAction: (MainAction) -> Unit,
    onUpdateEpubProgress: EpubProgressUpdater,
): ReaderEpubController? {
    if (entry.contentType != ContentType.EPUB) return null
    val effectiveSaved =
        savedEpubPosition
            ?: remember(entry.metadataJson) { extractEpubPosition(entry.metadataJson) }
    return rememberReaderEpubController(
        entry = entry,
        savedPosition = effectiveSaved,
        isDownloadingOffline = isDownloadingOffline,
        onCacheOffline = { onAction(MainAction.CacheEntryOffline(entry.id)) },
        onUpdateEpubProgress = onUpdateEpubProgress,
    )
}

private fun defaultEpubProgressUpdater(
    onAction: (MainAction) -> Unit
): (String, Double, EpubReadingPosition, Boolean) -> Unit =
    { id, progress, position, markFinished ->
        onAction(
            MainAction.UpdateEpubProgress(
                entryId = id,
                overallProgress = progress,
                epubPosition = position,
                markFinished = markFinished,
            )
        )
    }

@Composable
private fun rememberReaderContentWithEpub(
    entry: InboxEntry,
    simulcastBundle: ReaderSimulcastBundle?,
    rebroadcastBundle: ReaderRebroadcastBundle?,
    savedEpubPosition: EpubReadingPosition?,
    isHydrating: Boolean,
    isDownloadingOffline: Boolean,
    isAudioDownloadingOffline: Boolean,
    audioDownloadProgress: OfflineDownloadProgress?,
    onAction: (MainAction) -> Unit,
    onUpdateEpubProgress: ((String, Double, EpubReadingPosition, Boolean) -> Unit)?,
): ReaderContentBundle {
    val resolvedEpubProgressSaver =
        onUpdateEpubProgress ?: remember(onAction) { defaultEpubProgressUpdater(onAction) }
    val epubController =
        rememberOptionalReaderEpubController(
            entry = entry,
            savedEpubPosition = savedEpubPosition,
            isDownloadingOffline = isDownloadingOffline,
            onAction = onAction,
            onUpdateEpubProgress = resolvedEpubProgressSaver,
        )
    return rememberReaderContentBundle(
        entry = entry,
        simulcastBundle = simulcastBundle,
        rebroadcastBundle = rebroadcastBundle,
        epubController = epubController,
        isHydrating = isHydrating,
        isDownloadingOffline = isDownloadingOffline,
        isAudioDownloadingOffline = isAudioDownloadingOffline,
        audioDownloadProgress = audioDownloadProgress,
    )
}

@Composable
fun ReaderView(
    entry: InboxEntry,
    onAction: (MainAction) -> Unit,
    onShareEntry: (InboxEntry) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    backLabel: String = "← Inbox",
    settings: Settings = Settings(),
    isHydrating: Boolean = false,
    contentResetSeq: Long = 0L,
    isDownloadingOffline: Boolean = false,
    offlineDownloadProgress: OfflineDownloadProgress? = null,
    isAudioDownloadingOffline: Boolean = isDownloadingOffline,
    audioDownloadProgress: OfflineDownloadProgress? = offlineDownloadProgress,
    isInAudioUpNext: Boolean = false,
    catalogReleaseYear: Int? = null,
    simulcastBundle: ReaderSimulcastBundle? = null,
    rebroadcastBundle: ReaderRebroadcastBundle? = null,
    foundInLinks: List<ResolvedFoundInLink>? = null,
    playerStateFlow: StateFlow<PodcastPlayerState>? = null,
    isSmartTubeConnected: Boolean = false,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit = { req -> onOpenExternalUrl(req.url) },
    savedEpubPosition: EpubReadingPosition? = null,
    onUpdateEpubProgress: ((String, Double, EpubReadingPosition, Boolean) -> Unit)? = null,
) {
    val overlay = remember(entry.id) { ReaderOverlayState() }
    val effectiveFoundInLinks = rememberEffectiveFoundInLinks(entry, foundInLinks)
    val suppressAutoFinishState =
        rememberAutoFinishSuppression(entry.id, entry.isFinished, contentResetSeq)
    val coroutineScope = rememberCoroutineScope()
    val listState = key(entry.id) { rememberLazyListState() }
    val content =
        rememberReaderContentWithEpub(
            entry = entry,
            simulcastBundle = simulcastBundle,
            rebroadcastBundle = rebroadcastBundle,
            savedEpubPosition = savedEpubPosition,
            isHydrating = isHydrating,
            isDownloadingOffline = isDownloadingOffline,
            isAudioDownloadingOffline = isAudioDownloadingOffline,
            audioDownloadProgress = audioDownloadProgress,
            onAction = onAction,
            onUpdateEpubProgress = onUpdateEpubProgress,
        )
    ReaderViewHost(
        entry = entry,
        backLabel = backLabel,
        settings = settings,
        content = content,
        overlay = overlay,
        suppressAutoFinishState = suppressAutoFinishState,
        contentResetSeq = contentResetSeq,
        isDownloadingOffline = isDownloadingOffline,
        offlineDownloadProgress = offlineDownloadProgress,
        isInAudioUpNext = isInAudioUpNext,
        catalogReleaseYear = catalogReleaseYear,
        simulcastBundle = simulcastBundle,
        foundInLinks = effectiveFoundInLinks,
        playerStateFlow = playerStateFlow,
        isSmartTubeConnected = isSmartTubeConnected,
        onShareEntry = onShareEntry,
        onOpenVideo = onOpenVideo,
        listState = listState,
        coroutineScope = coroutineScope,
        onAction = onAction,
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

@Composable
private fun ReaderViewHost(
    entry: InboxEntry,
    backLabel: String,
    settings: Settings,
    content: ReaderContentBundle,
    overlay: ReaderOverlayState,
    suppressAutoFinishState: androidx.compose.runtime.MutableState<Boolean>,
    contentResetSeq: Long,
    isDownloadingOffline: Boolean,
    offlineDownloadProgress: OfflineDownloadProgress?,
    isInAudioUpNext: Boolean,
    catalogReleaseYear: Int?,
    simulcastBundle: ReaderSimulcastBundle?,
    foundInLinks: List<ResolvedFoundInLink>,
    playerStateFlow: StateFlow<PodcastPlayerState>?,
    isSmartTubeConnected: Boolean,
    onShareEntry: (InboxEntry) -> Unit,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit,
    listState: LazyListState,
    coroutineScope: CoroutineScope,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val callbacks =
        buildReaderArticleCallbacks(
            entry = entry,
            listState = listState,
            content = content,
            coroutineScope = coroutineScope,
            onUnfinishEntry = {
                suppressAutoFinishState.value = true
                onAction(MainAction.UnfinishFeedEntry(entry.id))
            },
            onAction = onAction,
            onShareEntry = onShareEntry,
            onOpenExternalUrl = onOpenExternalUrl,
            isSmartTubeConnected = isSmartTubeConnected,
            isInAudioUpNext = isInAudioUpNext,
            onOpenVideo = onOpenVideo,
            onOpenLightbox = { overlay.activeLightboxTarget = it },
            onOpenRebroadcastEditions = { overlay.showRebroadcastEditionsSheet = true },
        )
    ReaderViewBodyAndOverlays(
        entry = entry,
        backLabel = backLabel,
        settings = settings,
        content = content,
        callbacks = callbacks,
        overlay = overlay,
        suppressAutoFinish = suppressAutoFinishState.value,
        contentResetSeq = contentResetSeq,
        isDownloadingOffline = isDownloadingOffline,
        offlineDownloadProgress = offlineDownloadProgress,
        catalogReleaseYear = catalogReleaseYear,
        simulcastBundle = simulcastBundle,
        foundInLinks = foundInLinks,
        playerStateFlow = playerStateFlow,
        isSmartTubeConnected = isSmartTubeConnected,
        onOpenVideo = onOpenVideo,
        listState = listState,
        coroutineScope = coroutineScope,
        onAction = onAction,
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

@Composable
private fun ReaderActiveScrollTrackingEffect(
    entry: InboxEntry,
    content: ReaderContentBundle,
    listState: LazyListState,
    suppressAutoFinish: Boolean,
    contentResetSeq: Long,
    onAction: (MainAction) -> Unit,
) {
    val epubController = content.epubController
    if (epubController != null) {
        ReaderEpubScrollSyncEffect(
            entry = entry,
            controller = epubController,
            listState = listState,
            sectionBlockOffset = content.metrics.sectionBlockOffset,
            suppressAutoFinish = suppressAutoFinish,
        )
    } else {
        ReaderScrollProgressEffect(
            entry = entry,
            listState = listState,
            isAwaitingContent = content.awaitingContent,
            pdfPageCount = content.pdfSession?.pageCount ?: 0,
            suppressAutoFinish = suppressAutoFinish,
            contentResetSeq = contentResetSeq,
            onAction = onAction,
        )
    }
}

@Composable
private fun ReaderViewBodyAndOverlays(
    entry: InboxEntry,
    backLabel: String,
    settings: Settings,
    content: ReaderContentBundle,
    callbacks: ReaderArticleCallbacks,
    overlay: ReaderOverlayState,
    suppressAutoFinish: Boolean,
    contentResetSeq: Long,
    isDownloadingOffline: Boolean,
    offlineDownloadProgress: OfflineDownloadProgress?,
    catalogReleaseYear: Int?,
    simulcastBundle: ReaderSimulcastBundle?,
    foundInLinks: List<ResolvedFoundInLink>,
    playerStateFlow: StateFlow<PodcastPlayerState>?,
    isSmartTubeConnected: Boolean,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit,
    listState: LazyListState,
    coroutineScope: CoroutineScope,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    ReaderActiveScrollTrackingEffect(
        entry = entry,
        content = content,
        listState = listState,
        suppressAutoFinish = suppressAutoFinish,
        contentResetSeq = contentResetSeq,
        onAction = onAction,
    )
    val offlineProseEntryId =
        simulcastBundle?.richerProseEntryId
            ?: content.rebroadcastBundle?.richerProseEntryId
            ?: entry.id
    CompositionLocalProvider(
        LocalOfflineEntryId provides offlineProseEntryId,
        LocalReaderEpubAssetSource provides content.epubController?.assetSource,
        LocalOnReaderLinkTap provides { tapped -> overlay.activeTappedLink = tapped },
    ) {
        ReaderViewScaffold(
            entry = entry,
            backLabel = backLabel,
            settings = settings,
            content = content,
            callbacks = callbacks,
            isDownloadingOffline = isDownloadingOffline,
            offlineDownloadProgress = offlineDownloadProgress,
            catalogReleaseYear = catalogReleaseYear,
            foundInLinks = foundInLinks,
            playerStateFlow = playerStateFlow,
            showTypographyDrawer = overlay.showTypographyDrawer,
            listState = listState,
            onToggleTypography = { overlay.showTypographyDrawer = !overlay.showTypographyDrawer },
            onDismissTypography = { overlay.showTypographyDrawer = false },
            onOpenLinkedSheet = { overlay.showLinkedSourcesSheet = true },
            onOpenEpubToc = { overlay.showEpubTocSheet = true },
            onOpenEpubSearch = { overlay.showEpubSearchSheet = true },
            onAction = onAction,
        )
    }
    ReaderViewOverlaySheets(
        entry = entry,
        content = content,
        overlay = overlay,
        simulcastBundle = simulcastBundle,
        isSmartTubeConnected = isSmartTubeConnected,
        onOpenVideo = onOpenVideo,
        listState = listState,
        coroutineScope = coroutineScope,
        onAction = onAction,
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

@Composable
private fun ReaderViewOverlaySheets(
    entry: InboxEntry,
    content: ReaderContentBundle,
    overlay: ReaderOverlayState,
    simulcastBundle: ReaderSimulcastBundle?,
    isSmartTubeConnected: Boolean,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit,
    listState: LazyListState,
    coroutineScope: CoroutineScope,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val linkOrigin = rememberReaderLinkOrigin(entry, simulcastBundle, content.rebroadcastBundle)
    ReaderSimulcastOverlaySheet(
        entryId = entry.id,
        showLinkedSourcesSheet = overlay.showLinkedSourcesSheet,
        simulcastBundle = simulcastBundle,
        onDismiss = { overlay.showLinkedSourcesSheet = false },
        onAction = onAction,
        onOpenExternalUrl = onOpenExternalUrl,
    )
    ReaderRebroadcastOverlaySheet(
        showRebroadcastEditionsSheet = overlay.showRebroadcastEditionsSheet,
        rebroadcastBundle = content.rebroadcastBundle,
        onDismiss = { overlay.showRebroadcastEditionsSheet = false },
        onAction = onAction,
    )
    ReaderEpubOverlaySheets(
        epubController = content.epubController,
        showTocSheet = overlay.showEpubTocSheet,
        showSearchSheet = overlay.showEpubSearchSheet,
        onDismissToc = { overlay.showEpubTocSheet = false },
        onDismissSearch = { overlay.showEpubSearchSheet = false },
    )
    ReaderActiveLightbox(
        target = overlay.activeLightboxTarget,
        content = content,
        listState = listState,
        coroutineScope = coroutineScope,
        onDismiss = { overlay.activeLightboxTarget = null },
    )
    overlay.activeTappedLink?.let { tappedLink ->
        ReaderLinkActionSheet(
            tappedLink = tappedLink,
            origin = linkOrigin,
            onDismiss = { overlay.activeTappedLink = null },
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
            isSmartTubeConnected = isSmartTubeConnected,
            onOpenVideo = onOpenVideo,
        )
    }
}

@Composable
private fun ReaderEpubOverlaySheets(
    epubController: ReaderEpubController?,
    showTocSheet: Boolean,
    showSearchSheet: Boolean,
    onDismissToc: () -> Unit,
    onDismissSearch: () -> Unit,
) {
    if (epubController == null) return
    val pkg = epubController.epubPackage
    if (showTocSheet && pkg != null) {
        ReaderEpubTocSheet(
            epubPackage = pkg,
            activeTocIndex = epubController.activeTocIndex,
            currentSpineIndex = epubController.currentSpineIndex,
            onSelectTarget = { targetSpine, targetFragment ->
                epubController.navigateToChapter(
                    spineIndex = targetSpine,
                    targetProgress = 0.0,
                    targetFragment = targetFragment,
                    pushHistory = true,
                )
            },
            onDismiss = onDismissToc,
        )
    }
    if (showSearchSheet) {
        ReaderEpubSearchSheet(
            query = epubController.searchQuery,
            results = epubController.searchResults,
            isSearching = epubController.isSearching,
            hasSearchedQuery = epubController.hasSearchedQuery,
            onQueryChange = epubController::updateSearchQuery,
            onSubmitSearch = epubController::submitSearchNow,
            onClearQuery = epubController::clearSearch,
            onSelectMatch = epubController::jumpToSearchMatch,
            onDismiss = onDismissSearch,
        )
    }
}

@Composable
private fun ReaderRebroadcastOverlaySheet(
    showRebroadcastEditionsSheet: Boolean,
    rebroadcastBundle: ReaderRebroadcastBundle?,
    onDismiss: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    if (
        !showRebroadcastEditionsSheet ||
            rebroadcastBundle == null ||
            !rebroadcastBundle.hasEditionChain
    ) {
        return
    }
    ReaderRebroadcastEditionsBottomSheet(
        bundle = rebroadcastBundle,
        onDismiss = onDismiss,
        onSelectEdition = { editionEntryId, exactEdition ->
            onAction(
                MainAction.OpenReader(
                    entryId = editionEntryId,
                    forceArticleView = true,
                    exactEdition = exactEdition,
                )
            )
        },
        onUnlinkEntry = { targetId ->
            onAction(MainAction.UnlinkRebroadcastEntry(targetId))
        },
        onLinkAnotherEdition = { targetId ->
            onAction(
                MainAction.OpenLinkEntrySheet(
                    entryId = targetId,
                    mode = LinkEntrySheetMode.REBROADCAST,
                )
            )
        },
    )
}

@Composable
private fun ReaderSimulcastOverlaySheet(
    entryId: String,
    showLinkedSourcesSheet: Boolean,
    simulcastBundle: ReaderSimulcastBundle?,
    onDismiss: () -> Unit,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    if (!showLinkedSourcesSheet || simulcastBundle == null || !simulcastBundle.hasLinkedSiblings) {
        return
    }
    ReaderLinkedSourcesBottomSheet(
        currentEntryId = entryId,
        bundle = simulcastBundle,
        onDismiss = onDismiss,
        onUnlinkPair = { aId, bId -> onAction(MainAction.UnlinkEntryPair(aId, bId)) },
        onSplitGroup = { onAction(MainAction.SplitEntryFromGroup(entryId)) },
        onOpenLinkCounterpart = { onAction(MainAction.OpenLinkEntrySheet(entryId)) },
        onOpenExternalUrl = onOpenExternalUrl,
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

private fun buildReaderVideoRequest(
    entry: InboxEntry,
    simulcast: ReaderSimulcastPresentation,
): SmartTubeVideoRequest {
    val targetVideo = simulcast.videoEntry ?: entry
    val baseReq = targetVideo.toSmartTubeVideoRequest()
    val mergedProgress = simulcast.bundle?.groupProgress ?: baseReq.readProgress
    return baseReq.copy(readProgress = mergedProgress)
}

private fun buildReaderQueueVideoAction(videoTarget: InboxEntry): MainAction.QueueVideoOnSmartTube =
    MainAction.QueueVideoOnSmartTube(
        url = videoTarget.url,
        title = videoTarget.title,
        entryId = videoTarget.id,
        channel = videoTarget.feedTitle.ifBlank { videoTarget.author },
    )

private fun buildReaderArticleCallbacks(
    entry: InboxEntry,
    listState: LazyListState,
    content: ReaderContentBundle,
    coroutineScope: CoroutineScope,
    onUnfinishEntry: () -> Unit,
    onAction: (MainAction) -> Unit,
    onShareEntry: (InboxEntry) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    isSmartTubeConnected: Boolean,
    isInAudioUpNext: Boolean,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit,
    onOpenLightbox: (ReaderLightboxTarget) -> Unit,
    onOpenRebroadcastEditions: () -> Unit = {},
): ReaderArticleCallbacks {
    val audioId = content.simulcast.audioEntry?.id ?: entry.id
    val videoTarget = content.simulcast.videoEntry ?: entry
    return ReaderArticleCallbacks(
        onSelectFeed = { fid ->
            onAction(MainAction.CloseReader)
            onAction(MainAction.FilterByFeed(fid))
        },
        onSelectTag = { onAction(MainAction.FilterByTag(it)) },
        onToggleArchive = { onAction(MainAction.ToggleArchive(entry = entry)) },
        onMarkFinished = { onAction(MainAction.MarkFeedEntryFinished(entry.id, false)) },
        onFinishAndRank = { onAction(MainAction.MarkFeedEntryFinished(entry.id, true)) },
        onRankFinished = { onAction(buildRankFinishedAction(entry)) },
        onUnfinish = onUnfinishEntry,
        onDownloadPdf = { onAction(MainAction.CacheEntryOffline(entry.id)) },
        onCancelDownloadPdf = { onAction(MainAction.CancelOfflineDownload(entry.id)) },
        onToggleAudio = { onAction(MainAction.PlayAudioEntry(audioId, openFullscreen = false)) },
        onOpenAudioPlayer = { onAction(MainAction.PlayAudioEntry(audioId, openFullscreen = true)) },
        onToggleOfflineAudio = { onAction(MainAction.ToggleOfflineCache(audioId)) },
        onCancelOfflineAudio = { onAction(MainAction.CancelOfflineDownload(audioId)) },
        isInAudioUpNext = isInAudioUpNext,
        onPlayNextAudio = { onAction(MainAction.AddToQueue(audioId, playNext = true)) },
        onToggleAudioUpNext = { onAction(MainAction.ToggleQueueMembership(audioId)) },
        onShare = { onShareEntry(entry) },
        onEditDetails = { onAction(MainAction.OpenEditEntrySheet(entry.id)) },
        onFetchFullArticle = { onAction(MainAction.FetchFullArticle(entry.id)) },
        onOpenExternalUrl = onOpenExternalUrl,
        onWatchVideo = { onOpenVideo(buildReaderVideoRequest(entry, content.simulcast)) },
        isSmartTubeConnected = isSmartTubeConnected,
        onQueueOnSmartTube = { onAction(buildReaderQueueVideoAction(videoTarget)) },
        onJumpToAnchor = { id -> jumpToContentAnchor(id, content, listState, coroutineScope) },
        onZoomPdfPage = { idx ->
            content.pdfSession?.let { onOpenLightbox(ReaderLightboxTarget.PdfPage(it, idx)) }
        },
        onZoomInlineImage = { bmp, blk ->
            onOpenLightbox(buildInlineImageLightboxTarget(bmp, blk))
        },
        onOpenRebroadcastEditions = onOpenRebroadcastEditions,
        onOpenLatestRebroadcast = { onAction(MainAction.OpenReader(it, forceArticleView = true)) },
        onUnlinkRebroadcast = { onAction(MainAction.UnlinkRebroadcastEntry(it)) },
        onDismissRebroadcastCue = { onAction(MainAction.DismissRebroadcastCue(it)) },
        onLinkRebroadcast = {
            onAction(MainAction.OpenLinkEntrySheet(it, LinkEntrySheetMode.REBROADCAST))
        },
        onOpenFoundInSource = { link ->
            openResolvedFoundInSource(link, onAction, onOpenExternalUrl)
        },
    )
}

private fun buildRankFinishedAction(entry: InboxEntry): MainAction.StartRankingSession =
    MainAction.StartRankingSession(
        collectionIdOrSlug = entry.entryKind.systemListSlug,
        focusEntryId = entry.id,
    )

private fun jumpToContentAnchor(
    anchorId: String,
    content: ReaderContentBundle,
    listState: LazyListState,
    coroutineScope: CoroutineScope,
) {
    val epub = content.epubController
    if (epub != null) {
        epub.handleAnchorNavigation(anchorId)
        return
    }
    jumpToReaderAnchor(
        anchorId = anchorId,
        parsedState = content.parsedState,
        sectionBlockOffset = content.metrics.sectionBlockOffset,
        listState = listState,
        coroutineScope = coroutineScope,
    )
}

private fun openResolvedFoundInSource(
    link: ResolvedFoundInLink,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val targetId = link.targetEntryId
    val fallbackUrl = sanitizeFoundInExternalUrl(link.source.url)
    when {
        targetId != null -> onAction(MainAction.OpenReader(targetId, push = true))
        fallbackUrl != null -> onOpenExternalUrl(fallbackUrl)
    }
}

@Composable
private fun ReaderEpubSubToolbarSlot(
    epub: ReaderEpubController,
    onOpenEpubToc: () -> Unit,
    onOpenEpubSearch: () -> Unit,
) {
    ReaderEpubHeaderBar(
        chapterTitle = epub.currentChapterTitle,
        currentSpineIndex = epub.currentSpineIndex,
        spineCount = epub.spineCount,
        progressPercent = epub.roundedProgressPercent,
        remainingMinutes = epub.remainingMinutes,
        canGoBack = epub.canGoBack,
        onGoBack = epub::goBack,
        onOpenToc = onOpenEpubToc,
        onOpenSearch = onOpenEpubSearch,
    )
}

@Composable
private fun ReaderViewScaffold(
    entry: InboxEntry,
    backLabel: String,
    settings: Settings,
    content: ReaderContentBundle,
    callbacks: ReaderArticleCallbacks,
    isDownloadingOffline: Boolean,
    offlineDownloadProgress: OfflineDownloadProgress?,
    catalogReleaseYear: Int?,
    foundInLinks: List<ResolvedFoundInLink>,
    playerStateFlow: StateFlow<PodcastPlayerState>?,
    showTypographyDrawer: Boolean,
    listState: LazyListState,
    onToggleTypography: () -> Unit,
    onDismissTypography: () -> Unit,
    onOpenLinkedSheet: () -> Unit,
    onOpenEpubToc: () -> Unit,
    onOpenEpubSearch: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val pdfSession = content.pdfSession
    val readyEpub =
        content.epubController?.takeIf { it.phase == EpubReaderPhase.Ready && it.spineCount > 0 }
    val progressOverrideProvider =
        remember(readyEpub) { readyEpub?.let { ctrl -> { ctrl.weightedOverallProgress } } }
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
        progressOverrideProvider = progressOverrideProvider,
        toolbar = {
            ReaderViewToolbar(entry, backLabel, showTypographyDrawer, onToggleTypography, onAction)
        },
        subToolbar =
            readyEpub?.let { epub ->
                { ReaderEpubSubToolbarSlot(epub, onOpenEpubToc, onOpenEpubSearch) }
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
            offlineDownloadProgress = offlineDownloadProgress,
            catalogReleaseYear = catalogReleaseYear,
            foundInLinks = foundInLinks,
            playerStateFlow = playerStateFlow,
            dividerColor = colors.border,
            mutedColor = colors.textMuted,
            proseModifier = Modifier.readerProsePadding(content.metrics.hasPdfPages, maxWidth),
            linkStyles = linkStyles,
            callbacks = callbacks,
            onOpenLinkedSheet = onOpenLinkedSheet,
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

private fun LazyListScope.readerViewBodyItems(
    entry: InboxEntry,
    content: ReaderContentBundle,
    isDownloadingOffline: Boolean,
    offlineDownloadProgress: OfflineDownloadProgress?,
    catalogReleaseYear: Int?,
    foundInLinks: List<ResolvedFoundInLink>,
    playerStateFlow: StateFlow<PodcastPlayerState>?,
    dividerColor: Color,
    mutedColor: Color,
    proseModifier: Modifier,
    linkStyles: TextLinkStyles,
    callbacks: ReaderArticleCallbacks,
    onOpenLinkedSheet: () -> Unit = {},
) {
    readerPreBodyItems(
        entry = entry,
        content = content,
        catalogReleaseYear = catalogReleaseYear,
        foundInLinks = foundInLinks,
        isDownloadingOffline = isDownloadingOffline,
        offlineDownloadProgress = offlineDownloadProgress,
        playerStateFlow = playerStateFlow,
        dividerColor = dividerColor,
        proseModifier = proseModifier,
        callbacks = callbacks,
        onOpenLinkedSheet = onOpenLinkedSheet,
    )
    val epubController = content.epubController
    if (epubController != null) {
        readerEpubBodyContentItems(
            entry = entry,
            epubController = epubController,
            offlineDownloadProgress = offlineDownloadProgress,
            proseModifier = proseModifier,
            mutedColor = mutedColor,
            linkStyles = linkStyles,
            callbacks = callbacks,
        )
    } else {
        readerArticleBodyContentItems(
            entry = entry,
            content = content,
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
    }
    readerFooterItem(
        entry = entry,
        isLocalPdf = content.metrics.isLocalPdf,
        proseModifier = proseModifier,
        callbacks = callbacks,
        subdueFinishCta = epubController != null && !epubController.isLastLinearChapter,
    )
}

@Composable
private fun rememberReaderPlainParagraphs(
    entry: InboxEntry,
    plainTextOverride: String? = null,
): List<String> =
    remember(entry.contentText, entry.summary, plainTextOverride) {
        splitPlainTextParagraphs(
            plainTextOverride?.takeIf { it.isNotBlank() }
                ?: entry.contentText?.takeIf { it.isNotBlank() }
                ?: entry.summary
        )
    }

internal data class ResolvedReaderProse(
    val html: String?,
    val baseUrl: String,
    val plainTextOverride: String?,
)

private fun resolveOwnPaperProse(entry: InboxEntry): Pair<String?, String?> {
    val rawEntryHtml = resolveReaderHtmlBody(entry) ?: return null to null
    if (!isPaperOrPdfEntry(entry) || !isAbstractOnlyPaperHtml(rawEntryHtml, entry.summary)) {
        return rawEntryHtml to null
    }
    val demoted =
        extractPlainTextFromHtml(rawEntryHtml).takeIf {
            it.isNotBlank() && it.length > entry.summary.orEmpty().length
        }
    return null to demoted
}

internal fun resolveEffectiveReaderProse(
    entry: InboxEntry,
    simulcastBundle: ReaderSimulcastBundle?,
    rebroadcastBundle: ReaderRebroadcastBundle?,
): ResolvedReaderProse {
    val siblingHtml = simulcastBundle?.richerProseHtml?.takeIf { it.isNotBlank() }
    val (entryHtml, demotedAbstractText) = resolveOwnPaperProse(entry)
    val rebHtml =
        rebroadcastBundle
            ?.takeIf { it.richerProseEntryId != null }
            ?.richerProseHtml
            ?.takeIf { it.isNotBlank() }
    val rebText =
        rebroadcastBundle
            ?.takeIf { it.richerProseEntryId != null }
            ?.richerProseText
            ?.takeIf { it.isNotBlank() }
    val freshRichHtml = entryHtml?.takeIf {
        cleanSearchSnippetText(it).length >= REBROADCAST_SPARSE_PROSE_CHARS
    }
    return when {
        siblingHtml != null ->
            ResolvedReaderProse(siblingHtml, simulcastBundle.richerProseBaseUrl ?: entry.url, null)
        rebHtml != null ->
            ResolvedReaderProse(rebHtml, rebroadcastBundle.richerProseBaseUrl ?: entry.url, null)
        rebText != null && freshRichHtml != null ->
            ResolvedReaderProse(freshRichHtml, entry.url, null)
        rebText != null ->
            ResolvedReaderProse(null, rebroadcastBundle.richerProseBaseUrl ?: entry.url, rebText)
        else -> ResolvedReaderProse(entryHtml, entry.url, demotedAbstractText)
    }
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

private fun LazyListScope.readerEpubBodyContentItems(
    entry: InboxEntry,
    epubController: ReaderEpubController,
    offlineDownloadProgress: OfflineDownloadProgress?,
    proseModifier: Modifier,
    mutedColor: Color,
    linkStyles: TextLinkStyles,
    callbacks: ReaderArticleCallbacks,
) {
    val externalUrl = entry.url.takeIf { !isLocalDocumentUrl(it) && it.isNotBlank() }
    if (epubController.phase != EpubReaderPhase.Ready) {
        item(key = "reader_epub_status") {
            ReaderEpubStatusCard(
                phase = epubController.phase,
                downloadProgress = offlineDownloadProgress,
                externalUrl = externalUrl,
                onDownloadEpub = epubController::retryDownload,
                onCancelDownload = callbacks.onCancelDownloadPdf,
                onOpenExternalUrl = callbacks.onOpenExternalUrl,
                modifier = proseModifier,
            )
        }
        return
    }
    readerEpubReadyChapterItems(
        epubController = epubController,
        proseModifier = proseModifier,
        mutedColor = mutedColor,
        linkStyles = linkStyles,
        callbacks = callbacks,
    )
}

private fun LazyListScope.readerEpubReadyChapterItems(
    epubController: ReaderEpubController,
    proseModifier: Modifier,
    mutedColor: Color,
    linkStyles: TextLinkStyles,
    callbacks: ReaderArticleCallbacks,
) {
    val renderedChapter = epubController.currentChapter
    val blocks = epubController.currentChapterParsedState.blocks
    when {
        epubController.chapterLoadError -> {
            item(key = "reader_epub_chapter_error") {
                ReaderEpubChapterErrorCard(
                    onRetry = epubController::retryCurrentChapter,
                    modifier = proseModifier,
                )
            }
        }
        epubController.isChapterLoading ||
            renderedChapter == null ||
            renderedChapter.spineIndex != epubController.currentSpineIndex -> {
            item(key = "reader_epub_chapter_loading") {
                Text(
                    text = "Loading chapter…",
                    color = mutedColor,
                    fontSize = 14.sp,
                    modifier = proseModifier,
                )
            }
        }
        blocks.isEmpty() -> {
            item(key = "reader_epub_chapter_empty") {
                Text(
                    text = "This section has no readable text.",
                    color = mutedColor,
                    fontSize = 14.sp,
                    modifier = proseModifier.testTag("reader_epub_chapter_empty"),
                )
            }
        }
        else -> {
            readerHtmlBlockItems(
                blocks = blocks,
                keyPrefix = "epub_${renderedChapter.spineIndex}_block",
                linkStyles = linkStyles,
                baseUrl = null,
                onOpenUrl = callbacks.onOpenExternalUrl,
                onZoomImage = callbacks.onZoomInlineImage,
                itemModifier = proseModifier,
            )
        }
    }
    readerEpubChapterNavItem(epubController = epubController, proseModifier = proseModifier)
}

private fun LazyListScope.readerEpubChapterNavItem(
    epubController: ReaderEpubController,
    proseModifier: Modifier,
) {
    val (prevIdx, nextIdx) = epubController.linearNeighbors
    if (prevIdx != null || nextIdx != null) {
        item(key = "reader_epub_chapter_nav") {
            ReaderEpubChapterNavBar(
                prevSpineIndex = prevIdx,
                prevChapterTitle = prevIdx?.let(epubController::chapterTitleForSpine),
                nextSpineIndex = nextIdx,
                nextChapterTitle = nextIdx?.let(epubController::chapterTitleForSpine),
                onSelectSpineIndex = { targetIdx ->
                    epubController.navigateToChapter(spineIndex = targetIdx, pushHistory = false)
                },
                modifier = proseModifier,
            )
        }
    }
}

private fun LazyListScope.readerFooterItem(
    entry: InboxEntry,
    isLocalPdf: Boolean,
    proseModifier: Modifier,
    callbacks: ReaderArticleCallbacks,
    subdueFinishCta: Boolean = false,
) {
    item(key = "reader_footer") {
        Box(modifier = proseModifier) {
            ReaderEndCard(
                entry = entry,
                isLocalPdf = isLocalPdf,
                subdueFinishCta = subdueFinishCta,
                onToggleArchive = callbacks.onToggleArchive,
                onMarkFinished = callbacks.onMarkFinished,
                onFinishAndRank = callbacks.onFinishAndRank,
                onRankFinished = callbacks.onRankFinished,
                onUnfinish = callbacks.onUnfinish,
                onShare = callbacks.onShare,
                onEditDetails = callbacks.onEditDetails,
                onOpenExternalUrl = callbacks.onOpenExternalUrl,
            )
        }
    }
}

private fun LazyListScope.readerPreBodyItems(
    entry: InboxEntry,
    content: ReaderContentBundle,
    catalogReleaseYear: Int?,
    foundInLinks: List<ResolvedFoundInLink>,
    isDownloadingOffline: Boolean,
    offlineDownloadProgress: OfflineDownloadProgress?,
    playerStateFlow: StateFlow<PodcastPlayerState>?,
    dividerColor: Color,
    proseModifier: Modifier,
    callbacks: ReaderArticleCallbacks,
    onOpenLinkedSheet: () -> Unit = {},
) {
    val videoEntry = content.simulcast.videoEntry
    val videoHeroHandlesPrimaryDeArrow =
        videoEntry != null &&
            !content.simulcast.isStaticVideo &&
            hasMatchingDeArrowVideoId(entry.url, videoEntry.url)
    if (content.metrics.showBookHeader) {
        item(key = "reader_header") {
            Box(modifier = proseModifier) {
                ReaderHeaderItem(
                    entry = entry,
                    isLocalPdf = content.metrics.isLocalPdf,
                    catalogReleaseYear = catalogReleaseYear,
                    simulcastBundle = content.simulcast.bundle,
                    rebroadcastBundle = content.rebroadcastBundle,
                    foundInLinks = foundInLinks,
                    showDeArrowTitleToggle = !videoHeroHandlesPrimaryDeArrow,
                    dividerColor = dividerColor,
                    callbacks = callbacks,
                    onOpenLinkedSheet = onOpenLinkedSheet,
                )
            }
        }
    }
    readerAudioBarItem(
        entry = entry,
        content = content,
        playerStateFlow = playerStateFlow,
        proseModifier = proseModifier,
        callbacks = callbacks,
    )
    content.simulcast.videoEntry?.let { videoEntry ->
        item(key = "reader_video_hero") {
            ReaderVideoMediaSlot(
                openedEntry = entry,
                videoEntry = videoEntry,
                isStaticVideo = content.simulcast.isStaticVideo,
                callbacks = callbacks,
                modifier = proseModifier,
            )
        }
    }
    if (content.metrics.showUncachedPdfCard) {
        val canFetchFullPaper = isFetchableFullReaderUrl(entry.url, entry.contentType.wireValue)
        item(key = "reader_uncached_pdf") {
            ReaderUncachedPdfCard(
                externalUrl = entry.url.takeIf { it.isNotBlank() },
                isDownloading = isDownloadingOffline,
                downloadProgress = offlineDownloadProgress,
                onDownloadPdf = callbacks.onDownloadPdf,
                onCancelDownloadPdf = callbacks.onCancelDownloadPdf,
                onOpenExternalUrl = callbacks.onOpenExternalUrl,
                canFetchFullPaper = canFetchFullPaper,
                onFetchFullPaper = callbacks.onFetchFullArticle,
                modifier = proseModifier,
            )
        }
    }
}

private fun LazyListScope.readerAudioBarItem(
    entry: InboxEntry,
    content: ReaderContentBundle,
    playerStateFlow: StateFlow<PodcastPlayerState>?,
    proseModifier: Modifier,
    callbacks: ReaderArticleCallbacks,
) {
    val audioEntry = content.simulcast.audioEntry ?: return
    val transcriptUrl =
        extractPodcastTranscriptUrl(audioEntry.metadataJson)
            ?: extractPodcastTranscriptUrl(entry.metadataJson)
    item(key = "reader_audio_bar") {
        ReaderAudioBarSlot(
            entry = audioEntry,
            playerStateFlow = playerStateFlow,
            isDownloadingOffline = content.simulcast.isAudioDownloadingOffline,
            downloadProgress = content.simulcast.audioDownloadProgress,
            transcriptUrl = transcriptUrl,
            callbacks = callbacks,
            modifier = proseModifier,
        )
    }
}

private fun hasMatchingDeArrowVideoId(primaryUrl: String, videoUrl: String): Boolean {
    if (
        !primaryUrl.contains("youtu", ignoreCase = true) ||
            !videoUrl.contains("youtu", ignoreCase = true)
    ) {
        return false
    }
    val primaryId = uniffi.roche_core_ffi.dearrowExtractVideoId(primaryUrl) ?: return false
    return primaryId == uniffi.roche_core_ffi.dearrowExtractVideoId(videoUrl)
}

@Composable
private fun ReaderVideoMediaSlot(
    openedEntry: InboxEntry,
    videoEntry: InboxEntry,
    isStaticVideo: Boolean,
    callbacks: ReaderArticleCallbacks,
    modifier: Modifier = Modifier,
) {
    val isPrimaryTitleYouTube =
        remember(openedEntry.url, videoEntry.url) {
            hasMatchingDeArrowVideoId(openedEntry.url, videoEntry.url)
        }
    if (isStaticVideo) {
        ReaderStaticVideoStrip(
            videoEntry = videoEntry,
            isSmartTubeConnected = callbacks.isSmartTubeConnected,
            onWatchExternal = callbacks.onWatchVideo,
            onQueueOnSmartTube = callbacks.onQueueOnSmartTube,
            modifier = modifier,
        )
    } else {
        val syncedVideoEntry =
            videoEntry.copy(isFinished = openedEntry.isFinished, status = openedEntry.status)
        ReaderVideoHeroCard(
            entry = syncedVideoEntry,
            isPrimaryTitleYouTube = isPrimaryTitleYouTube,
            onWatchExternal = callbacks.onWatchVideo,
            onMarkFinished = callbacks.onMarkFinished,
            onUnfinish = callbacks.onUnfinish,
            isSmartTubeConnected = callbacks.isSmartTubeConnected,
            onQueueOnSmartTube = callbacks.onQueueOnSmartTube,
            modifier = modifier,
        )
    }
}

@Composable
private fun ReaderAudioBarSlot(
    entry: InboxEntry,
    playerStateFlow: StateFlow<PodcastPlayerState>?,
    isDownloadingOffline: Boolean,
    downloadProgress: OfflineDownloadProgress?,
    transcriptUrl: String?,
    callbacks: ReaderArticleCallbacks,
    modifier: Modifier = Modifier,
) {
    val playerState = playerStateFlow?.collectAsStateWithLifecycle()?.value
    ReaderAudioPlayerCard(
        entry = entry,
        playerState = playerState,
        isDownloadingOffline = isDownloadingOffline,
        downloadProgress = downloadProgress,
        isInAudioUpNext = callbacks.isInAudioUpNext,
        transcriptUrl = transcriptUrl,
        onTogglePlay = callbacks.onToggleAudio,
        onOpenPlayer = callbacks.onOpenAudioPlayer,
        onToggleOffline = callbacks.onToggleOfflineAudio,
        onCancelOffline = callbacks.onCancelOfflineAudio,
        onPlayNext = callbacks.onPlayNextAudio,
        onToggleAudioUpNext = callbacks.onToggleAudioUpNext,
        onOpenExternalUrl = callbacks.onOpenExternalUrl,
        modifier = modifier,
    )
}

private fun Modifier.readerProsePadding(hasPdfPages: Boolean, maxWidth: Dp): Modifier =
    if (hasPdfPages && maxWidth < 500.dp) this.padding(horizontal = 10.dp) else this

private fun LazyListScope.readerArticleBodyContentItems(
    entry: InboxEntry,
    content: ReaderContentBundle,
    proseModifier: Modifier,
    mutedColor: Color,
    linkStyles: TextLinkStyles,
    callbacks: ReaderArticleCallbacks,
) {
    val parsedState = content.parsedState
    val hasPdfPages = content.metrics.hasPdfPages
    if (parsedState.blocks.isNotEmpty()) {
        readerHtmlBlockItems(
            blocks = parsedState.blocks,
            keyPrefix = "block",
            linkStyles = linkStyles,
            baseUrl = content.effectiveBaseUrl,
            onOpenUrl = callbacks.onOpenExternalUrl,
            onZoomImage = callbacks.onZoomInlineImage,
            itemModifier = proseModifier,
        )
    } else if (content.plainParagraphs.isNotEmpty()) {
        readerPlainParagraphItems(
            paragraphs = content.plainParagraphs,
            keyPrefix = "plain",
            itemModifier = proseModifier,
        )
    } else if (!hasPdfPages && (parsedState.isParsing || content.awaitingBlankHydration)) {
        item(key = "reader_loading") {
            Text(
                text = "Loading full article…",
                color = mutedColor,
                fontSize = 14.sp,
                modifier = proseModifier,
            )
        }
    } else if (!hasPdfPages && !content.metrics.showUncachedPdfCard) {
        readerEmptyBodyItem(
            entry = entry,
            fetchError = content.fetchError,
            proseModifier = proseModifier,
            mutedColor = mutedColor,
            callbacks = callbacks,
        )
    }
}

private fun LazyListScope.readerEmptyBodyItem(
    entry: InboxEntry,
    fetchError: CoreArticleFetchError?,
    proseModifier: Modifier,
    mutedColor: Color,
    callbacks: ReaderArticleCallbacks,
) {
    if (fetchError != null) {
        val externalUrl = entry.url.takeIf { !isLocalDocumentUrl(it) && it.isNotBlank() }
        val canRetryFetch = isFetchableFullReaderUrl(entry.url, entry.contentType.wireValue)
        item(key = "reader_fetch_error") {
            ReaderFetchErrorCard(
                error = fetchError,
                externalUrl = externalUrl,
                canRetryFetch = canRetryFetch,
                onOpenExternalUrl = callbacks.onOpenExternalUrl,
                onRetryFetch = callbacks.onFetchFullArticle,
                modifier = proseModifier,
                entry = entry,
            )
        }
    } else {
        val emptyMsg =
            when {
                entry.isVideo -> "No video description available."
                entry.isPodcastEpisode || entry.isPlayableAudio ->
                    "Show notes are not cached locally for this episode."
                entry.entryKind == EntryKind.PAPER ->
                    "Full paper text is not cached locally for this item."
                else -> "Full article text is not cached locally for this item."
            }
        val externalUrl = entry.url.takeIf { !isLocalDocumentUrl(it) && it.isNotBlank() }
        item(key = "reader_empty") {
            Column(modifier = proseModifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!entry.isVideo) {
                    ReaderFallbackPreviewImage(
                        entry = entry,
                        testTag = "reader_empty_preview_img",
                        onClick = externalUrl?.let { url -> { callbacks.onOpenExternalUrl(url) } },
                    )
                }
                Text(text = emptyMsg, color = mutedColor, fontSize = 14.sp)
            }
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
    simulcastBundle: ReaderSimulcastBundle?,
    rebroadcastBundle: ReaderRebroadcastBundle?,
    foundInLinks: List<ResolvedFoundInLink>,
    showDeArrowTitleToggle: Boolean,
    dividerColor: Color,
    callbacks: ReaderArticleCallbacks,
    onOpenLinkedSheet: () -> Unit,
) {
    Column {
        ReaderArticleHeader(
            entry = entry,
            isLocalPdf = isLocalPdf,
            catalogReleaseYear = catalogReleaseYear,
            showDeArrowTitleToggle = showDeArrowTitleToggle,
            onSelectFeed = callbacks.onSelectFeed,
            onOpenExternalUrl = callbacks.onOpenExternalUrl,
        )
        if (simulcastBundle?.hasLinkedSiblings == true) {
            Spacer(modifier = Modifier.height(10.dp))
            ReaderLinkedSourcesStrip(
                bundle = simulcastBundle,
                onOpenLinkedSheet = onOpenLinkedSheet,
                onOpenExternalUrl = callbacks.onOpenExternalUrl,
            )
        }
        if (
            rebroadcastBundle != null &&
                (rebroadcastBundle.hasEditionChain || rebroadcastBundle.standalone != null)
        ) {
            Spacer(modifier = Modifier.height(10.dp))
            ReaderRebroadcastBanner(
                bundle = rebroadcastBundle,
                onOpenEditionsSheet = callbacks.onOpenRebroadcastEditions,
                onOpenLatestEdition = callbacks.onOpenLatestRebroadcast,
                onUnlinkEntry = callbacks.onUnlinkRebroadcast,
                onDismissCue = callbacks.onDismissRebroadcastCue,
                onLinkRebroadcast = callbacks.onLinkRebroadcast,
            )
        }
        if (foundInLinks.isNotEmpty()) {
            Spacer(modifier = Modifier.height(10.dp))
            ReaderFoundInStrip(
                links = foundInLinks,
                onOpenSource = callbacks.onOpenFoundInSource,
            )
        }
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
                        onClick = { callbacks.onSelectTag(tag) },
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(14.dp))
        HorizontalDivider(color = dividerColor, thickness = 1.dp)
        Spacer(modifier = Modifier.height(2.dp))
    }
}

internal data class ReaderEndCardPresentation(
    val showFinishCta: Boolean,
    val showUnfinishCta: Boolean,
    val subdueFinishCta: Boolean = false,
    val showShareCta: Boolean = true,
    val headingText: String,
    val dismissLabel: String?,
    val externalUrl: String?,
    val discussions: List<com.grayvines.roche.core.DiscussionLink> = emptyList(),
)

internal fun resolveReaderEndCardModel(
    entry: InboxEntry,
    isLocalPdf: Boolean,
    subdueFinishCta: Boolean = false,
): ReaderEndCardPresentation {
    val isWantEntry = !entry.inFeedInbox
    val effectiveSubdue = subdueFinishCta && !entry.isFinished && !entry.isDismissed
    val hasShareableUrl = !isLocalPdf && entry.url.isNotBlank()
    return ReaderEndCardPresentation(
        showFinishCta = !entry.isFinished,
        showUnfinishCta = entry.isFinished,
        subdueFinishCta = effectiveSubdue,
        showShareCta = hasShareableUrl,
        headingText = resolveReaderEndCardHeading(entry, effectiveSubdue),
        dismissLabel = resolveReaderEndCardDismissLabel(entry, isWantEntry),
        externalUrl = entry.url.takeIf { hasShareableUrl },
        discussions = visibleExternalDiscussions(entry),
    )
}

private fun resolveReaderEndCardHeading(
    entry: InboxEntry,
    subdueFinishCta: Boolean = false,
): String =
    when {
        entry.isFinished -> LABEL_FINISHED
        entry.isDismissed -> "Dismissed"
        subdueFinishCta -> "Book options"
        entry.isVideo -> "Finished watching?"
        entry.isPodcastEpisode || entry.isPlayableAudio -> "Finished listening?"
        else -> "Finished reading?"
    }

private fun resolveReaderEndCardDismissLabel(entry: InboxEntry, isWantEntry: Boolean): String? =
    when {
        entry.isDismissed && isWantEntry -> "Restore to Queue"
        entry.isDismissed -> "Mark New"
        entry.isFinished && isWantEntry -> null
        isWantEntry -> "Remove from Queue"
        else -> "Dismiss"
    }

@Composable
private fun ReaderEndCard(
    entry: InboxEntry,
    isLocalPdf: Boolean,
    subdueFinishCta: Boolean = false,
    onToggleArchive: () -> Unit,
    onMarkFinished: () -> Unit,
    onFinishAndRank: () -> Unit,
    onRankFinished: () -> Unit,
    onUnfinish: () -> Unit,
    onShare: () -> Unit,
    onEditDetails: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val presentation =
        resolveReaderEndCardModel(
            entry = entry,
            isLocalPdf = isLocalPdf,
            subdueFinishCta = subdueFinishCta,
        )
    ReaderEndCardShell(
        headingText = presentation.headingText,
        isFinished = entry.isFinished,
        bottomPadding = 20.dp,
    ) {
        ReaderEndCardActionsRow(
            presentation = presentation,
            onToggleArchive = onToggleArchive,
            onMarkFinished = onMarkFinished,
            onFinishAndRank = onFinishAndRank,
            onRankFinished = onRankFinished,
            onUnfinish = onUnfinish,
            onShare = onShare,
            onEditDetails = onEditDetails,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReaderEndCardActionsRow(
    presentation: ReaderEndCardPresentation,
    onToggleArchive: () -> Unit,
    onMarkFinished: () -> Unit,
    onFinishAndRank: () -> Unit,
    onRankFinished: () -> Unit,
    onUnfinish: () -> Unit,
    onShare: () -> Unit,
    onEditDetails: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ReaderEndCardFinishButtons(
            presentation = presentation,
            onMarkFinished = onMarkFinished,
            onFinishAndRank = onFinishAndRank,
            onRankFinished = onRankFinished,
            onUnfinish = onUnfinish,
        )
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
        if (presentation.showShareCta) {
            HeaderActionButton(label = "Share", onClick = onShare)
        }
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

@Composable
private fun ReaderEndCardFinishButtons(
    presentation: ReaderEndCardPresentation,
    onMarkFinished: () -> Unit,
    onFinishAndRank: () -> Unit,
    onRankFinished: () -> Unit,
    onUnfinish: () -> Unit,
) {
    if (presentation.showFinishCta) {
        HeaderActionButton(
            label = if (presentation.subdueFinishCta) "Mark Book Finished" else LABEL_FINISHED,
            style =
                if (presentation.subdueFinishCta) {
                    RocheButtonStyle.SECONDARY
                } else {
                    RocheButtonStyle.PRIMARY
                },
            onClick = onMarkFinished,
            modifier = Modifier.testTag("reader_end_finished_btn"),
        )
        if (!presentation.subdueFinishCta) {
            HeaderActionButton(
                label = "Finish & Rank",
                style = RocheButtonStyle.SECONDARY,
                onClick = onFinishAndRank,
                modifier = Modifier.testTag("reader_end_finish_rank_btn"),
            )
        }
    }
    if (presentation.showUnfinishCta) {
        HeaderActionButton(
            label = "Rank",
            style = RocheButtonStyle.PRIMARY,
            onClick = onRankFinished,
            modifier = Modifier.testTag("reader_end_rank_btn"),
        )
        HeaderActionButton(
            label = "Undo Finished",
            style = RocheButtonStyle.SECONDARY,
            onClick = onUnfinish,
            modifier = Modifier.testTag("reader_end_unfinish_btn"),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReaderArticleHeader(
    entry: InboxEntry,
    isLocalPdf: Boolean = isLocalDocumentUrl(entry.url),
    catalogReleaseYear: Int? = null,
    showDeArrowTitleToggle: Boolean = true,
    onSelectFeed: (String) -> Unit = {},
    onOpenExternalUrl: (String) -> Unit = {},
) {
    val colors = LocalRocheColors.current
    val scale = LocalReaderFontScale.current
    val headlineFamily = currentHeadlineFontFamily()
    val deArrow = rememberInboxEntryDeArrow(entry)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SelectionContainer {
            Text(
                text =
                    remember(deArrow.displayTitle) {
                        formatInlineMathAnnotated(deArrow.displayTitle)
                    },
                color = colors.textPrimary,
                fontFamily = headlineFamily,
                fontSize = (23f * scale).sp,
                lineHeight = (29.5f * scale).sp,
                fontWeight = FontWeight.Medium,
            )
        }
        val onToggleDeArrow = deArrow.onToggleShowOriginal
        if (showDeArrowTitleToggle && deArrow.hasTitleOverride && onToggleDeArrow != null) {
            DeArrowToggleButton(
                isShowingOriginal = deArrow.isShowingOriginal,
                onToggle = onToggleDeArrow,
                testTag = "reader_header_dearrow_toggle_btn",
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
                ReaderOriginalExternalButton(onClick = { onOpenExternalUrl(entry.url) })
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
private fun ReaderOriginalExternalButton(onClick: () -> Unit) {
    val colors = LocalRocheColors.current
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.minimumInteractiveComponentSize()
                .clip(RocheShapes.Small)
                .clickable(onClick = onClick)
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

@Composable
private fun ReaderDiscussionLinkPill(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    RocheTappablePill(
        onClick = onClick,
        backgroundColor = colors.surfaceElevated,
        borderColor = colors.border,
        minHeight = 0.dp,
        contentPadding = PaddingValues(horizontal = 7.dp, vertical = 3.dp),
        modifier = modifier,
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
                .clip(RocheShapes.Small)
                .clickable { onSelectFeed(feedId) }
                .semantics { role = Role.Button }
                .padding(end = 4.dp, top = 2.dp, bottom = 2.dp)
        } else {
            Modifier
        }
    val cleanFeedTitle = remember(entry.feedTitle) { stripInlineMathDelimiters(entry.feedTitle) }
    Row(
        modifier = baseMod,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        SiteFaviconBadge(
            faviconCandidates = entry.faviconCandidates,
            domain = entry.displayDomain,
            title = cleanFeedTitle,
            size = 15.dp,
        )
        Text(
            text = cleanFeedTitle,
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
    onLinkTap: ((TappedReaderLink) -> Unit)? = null,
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
    val effectiveOnLinkTap = onLinkTap ?: LocalOnReaderLinkTap.current
    CompositionLocalProvider(
        LocalOfflineEntryId provides entry.id,
        LocalOnReaderLinkTap provides effectiveOnLinkTap,
    ) {
        SelectionContainer {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (parsedState.blocks.isNotEmpty()) {
                    StructuredHtmlArticleContent(
                        blocks = parsedState.blocks,
                        baseUrl = entry.url,
                        onOpenUrl = onOpenExternalUrl,
                        onLinkTap = effectiveOnLinkTap,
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
    }
    if (!isLocalDocumentUrl(entry.url) && entry.url.isNotBlank()) {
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
        ?: entry.summary?.takeIf(::containsReaderHtmlMarkup)

private fun formatReaderByline(entry: InboxEntry, catalogReleaseYear: Int? = null): String =
    buildList {
        entry.author?.let(::stripInlineMathDelimiters)?.takeIf { it.isNotBlank() }?.let { add(it) }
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
private const val LABEL_FINISHED = "✓ Finished"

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
