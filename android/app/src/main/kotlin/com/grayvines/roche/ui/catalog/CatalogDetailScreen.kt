package com.grayvines.roche.ui.catalog

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.deriveYoutubeFeedExternalUrl
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.isLocalDocumentUrl
import com.grayvines.roche.core.isYoutubeFeedUrl
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListAppearance
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.toMusicLaunchSnapshot
import com.grayvines.roche.data.catalog.toMusicTrackLaunchRequest
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.playback.smarttube.shouldCastVideoToSmartTube
import com.grayvines.roche.playback.smarttube.toSmartTubeVideoRequest
import com.grayvines.roche.ui.components.DeArrowUiResult
import com.grayvines.roche.ui.components.FilterChipPill
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.LocalOnOpenVideo
import com.grayvines.roche.ui.components.LocalSmartTubeConnected
import com.grayvines.roche.ui.components.MoreDotsIcon
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheDropdownMenu
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheStarActionButton
import com.grayvines.roche.ui.components.ScrollStateAutoLoadMoreEffect
import com.grayvines.roche.ui.components.TierBadgePill
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.diary.DiaryEditLogSheetHost
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import java.util.Locale

internal data class CatalogMetaRefreshState(
    val canRefreshOnline: Boolean,
    val isEnriching: Boolean,
    val isManualRefresh: Boolean = false,
)

@Immutable
internal data class CatalogDetailCallbacks(
    val onAction: (MainAction) -> Unit,
    val onEditDiaryLog: (DiaryEntryItem) -> Unit,
    val onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    val onOpenExternalUrl: (String) -> Unit,
)

@Composable
internal fun CatalogDetailScreen(
    entryId: String,
    state: CatalogDetailUiState,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val isTopEntry = state.topEntryId == entryId
    val model = rememberRetainedCatalogDetailModel(entryId, state, isTopEntry)
    if (model == null) {
        CatalogDetailPlaceholderScaffold(isMissing = state.missingEntryId == entryId)
        return
    }
    CatalogDetailActiveScreen(
        entryId = entryId,
        isTopEntry = isTopEntry,
        model = model,
        state = state,
        onAction = onAction,
        onShareLink = onShareLink,
        onOpenCollectionDraw = onOpenCollectionDraw,
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

private class RetainedCatalogDetailHolder(var value: CatalogDetailModel? = null)

@Composable
private fun rememberRetainedCatalogDetailModel(
    entryId: String,
    state: CatalogDetailUiState,
    isTopEntry: Boolean,
): CatalogDetailModel? {
    val liveModel = rememberCatalogDetailModel(entryId, state)
    val retained = remember(entryId) { RetainedCatalogDetailHolder() }
    if (liveModel != null && (isTopEntry || retained.value == null)) {
        retained.value = liveModel
    }
    return if (isTopEntry) liveModel ?: retained.value else retained.value ?: liveModel
}

@Suppress("LongParameterList")
@Composable
private fun CatalogDetailActiveScreen(
    entryId: String,
    isTopEntry: Boolean,
    model: CatalogDetailModel,
    state: CatalogDetailUiState,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val scrollState = rememberScrollState()
    val refreshState = resolveCatalogMetaRefreshState(entryId, model.entry.id, state)
    var editingLogId by rememberSaveable(entryId) { mutableStateOf<String?>(null) }
    val editingLog =
        remember(editingLogId, model.diaryLogs) {
            editingLogId?.let { id -> model.diaryLogs.firstOrNull { it.id == id } }
        }
    val callbacks =
        rememberCatalogDetailCallbacks(
            isTopEntry = isTopEntry,
            onAction = onAction,
            onEditDiaryLog = { editingLogId = it.id },
            onOpenCollectionDraw = onOpenCollectionDraw,
            onOpenExternalUrl = onOpenExternalUrl,
        )

    if (isTopEntry) {
        val loadedDetailEntry =
            state.catalogDetail?.entry?.takeIf {
                it.id == entryId || state.catalogDetailRequestedEntryId == entryId
            }
        CatalogDetailSideEffects(
            loadedDetailEntry = loadedDetailEntry,
            model = model,
            hasBearerToken = state.hasBearerToken,
            isEnriching = refreshState.isEnriching,
            scrollState = scrollState,
            onAction = onAction,
        )
    }
    CatalogDetailFrame(
        model = model,
        refreshState = refreshState,
        scrollState = scrollState,
        callbacks = callbacks,
        onShareLink = { title, url -> if (isTopEntry) onShareLink(title, url) },
    )
    if (isTopEntry && editingLog != null) {
        DiaryEditLogSheetHost(
            log = editingLog,
            onDismiss = { editingLogId = null },
            onAction = onAction,
        )
    }
}

private fun resolveCatalogMetaRefreshState(
    entryId: String,
    canonicalId: String,
    state: CatalogDetailUiState,
): CatalogMetaRefreshState =
    CatalogMetaRefreshState(
        canRefreshOnline = state.hasBearerToken,
        isEnriching =
            entryId in state.enrichingCatalogEntryIds ||
                canonicalId in state.enrichingCatalogEntryIds,
        isManualRefresh =
            entryId in state.manualRefreshingCatalogEntryIds ||
                canonicalId in state.manualRefreshingCatalogEntryIds,
    )

@Composable
private fun rememberCatalogDetailCallbacks(
    isTopEntry: Boolean,
    onAction: (MainAction) -> Unit,
    onEditDiaryLog: (DiaryEntryItem) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
): CatalogDetailCallbacks =
    remember(isTopEntry, onAction, onEditDiaryLog, onOpenCollectionDraw, onOpenExternalUrl) {
        CatalogDetailCallbacks(
            onAction = { if (isTopEntry) onAction(it) },
            onEditDiaryLog = { if (isTopEntry) onEditDiaryLog(it) },
            onOpenCollectionDraw = { if (isTopEntry) onOpenCollectionDraw(it) },
            onOpenExternalUrl = { if (isTopEntry) onOpenExternalUrl(it) },
        )
    }

@Composable
private fun CatalogDetailPlaceholderScaffold(isMissing: Boolean) {
    val colors = LocalRocheColors.current
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.fillMaxSize()
                .background(colors.background)
                .testTag(if (isMissing) "catalog_detail_missing" else "catalog_detail_loading"),
    ) {
        if (isMissing) {
            Text(
                text = "Entry no longer available.",
                color = colors.textMuted,
                fontSize = 14.sp,
            )
        } else {
            CircularProgressIndicator(
                color = colors.accentBlue,
                strokeWidth = 2.dp,
                modifier = Modifier.size(28.dp),
            )
        }
    }
}

@Composable
private fun CatalogDetailSideEffects(
    loadedDetailEntry: CatalogEntryItem?,
    model: CatalogDetailModel,
    hasBearerToken: Boolean,
    isEnriching: Boolean,
    scrollState: androidx.compose.foundation.ScrollState,
    onAction: (MainAction) -> Unit,
) {
    CatalogDetailAutoEnrichEffect(
        loadedDetailEntry = loadedDetailEntry,
        hasBearerToken = hasBearerToken,
        isEnriching = isEnriching,
        onAction = onAction,
    )
    ScrollStateAutoLoadMoreEffect(
        scrollState = scrollState,
        loadedCount = model.diaryLogs.size,
        hasMore = model.hasMoreDiaryLogs,
        isLoadingMore = model.isLoadingDiaryLogs,
        onLoadMore = { onAction(MainAction.LoadMoreCatalogDetailLogs) },
    )
}

@Composable
private fun CatalogDetailFrame(
    model: CatalogDetailModel,
    refreshState: CatalogMetaRefreshState,
    scrollState: androidx.compose.foundation.ScrollState,
    callbacks: CatalogDetailCallbacks,
    onShareLink: (title: String, url: String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val deArrow =
        rememberDeArrowUi(
            url = model.entry.url,
            originalTitle = model.entry.title,
            originalThumbnailUrl = model.entry.thumbnailUrl,
        )
    val fallbackThresholdPx = with(LocalDensity.current) { STICKY_TITLE_FALLBACK_THRESHOLD.toPx() }
    var viewportTopPx by remember(model.entry.id) { mutableFloatStateOf(Float.NaN) }
    var heroTitleBottomPx by remember(model.entry.id) { mutableFloatStateOf(Float.NaN) }
    val showStickyTitle by
        remember(model.entry.id, scrollState, fallbackThresholdPx) {
            derivedStateOf {
                if (scrollState.value <= 0) {
                    false
                } else if (!viewportTopPx.isNaN() && !heroTitleBottomPx.isNaN()) {
                    heroTitleBottomPx <= viewportTopPx
                } else {
                    scrollState.value > fallbackThresholdPx
                }
            }
        }
    val showTopDivider by remember(scrollState) { derivedStateOf { scrollState.value > 0 } }
    Column(
        modifier =
            Modifier.fillMaxSize().background(colors.background).testTag("catalog_detail_screen")
    ) {
        CatalogDetailTopBar(
            model = model,
            displayTitle = deArrow.displayTitle,
            refreshState = refreshState,
            showStickyTitle = showStickyTitle,
            showDivider = showTopDivider,
            onAction = callbacks.onAction,
            onShareLink = onShareLink,
            onOpenExternalUrl = callbacks.onOpenExternalUrl,
        )
        CatalogDetailScrollBody(
            model = model,
            deArrow = deArrow,
            refreshState = refreshState,
            scrollState = scrollState,
            callbacks = callbacks,
            onViewportTopChanged = { viewportTopPx = it },
            onHeroTitleBottomChanged = { heroTitleBottomPx = it },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun CatalogDetailScrollBody(
    model: CatalogDetailModel,
    deArrow: DeArrowUiResult,
    refreshState: CatalogMetaRefreshState,
    scrollState: androidx.compose.foundation.ScrollState,
    callbacks: CatalogDetailCallbacks,
    onViewportTopChanged: (Float) -> Unit,
    onHeroTitleBottomChanged: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(
        modifier = modifier.onGloballyPositioned { onViewportTopChanged(it.positionInWindow().y) },
        contentAlignment = Alignment.TopCenter,
    ) {
        val isWide = maxWidth >= CATALOG_DETAIL_WIDE_BREAKPOINT
        val horizontalPad = if (isWide) WIDE_HORIZONTAL_PADDING else COMPACT_HORIZONTAL_PADDING
        val maxContentWidth = maxWidth.coerceAtMost(CATALOG_DETAIL_MAX_WIDTH)
        Column(
            modifier =
                Modifier.widthIn(max = CATALOG_DETAIL_MAX_WIDTH)
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(horizontal = horizontalPad, vertical = BODY_VERTICAL_PADDING)
                    .testTag("catalog_detail_body"),
            verticalArrangement = Arrangement.spacedBy(SECTION_SPACING),
        ) {
            if (refreshState.isEnriching) {
                CatalogEnrichingStatusBanner(
                    kind = model.entry.kind,
                    isManualRefresh = refreshState.isManualRefresh,
                )
            }
            CatalogDetailKindContent(
                model = model,
                deArrow = deArrow,
                isWide = isWide,
                availableWidth = maxContentWidth - horizontalPad * 2,
                refreshState = refreshState,
                callbacks = callbacks,
                onHeroTitleBottomChanged = onHeroTitleBottomChanged,
            )
            Spacer(modifier = Modifier.height(BOTTOM_CONTENT_SPACER))
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun CatalogDetailKindContent(
    model: CatalogDetailModel,
    deArrow: DeArrowUiResult,
    isWide: Boolean,
    availableWidth: Dp,
    refreshState: CatalogMetaRefreshState,
    callbacks: CatalogDetailCallbacks,
    onHeroTitleBottomChanged: (Float) -> Unit,
) {
    when (model.entry.kind) {
        EntryKind.ALBUM ->
            AlbumDetailBody(
                model = model,
                isWide = isWide,
                availableWidth = availableWidth,
                refreshState = refreshState,
                callbacks = callbacks,
                onHeroTitleBottomChanged = onHeroTitleBottomChanged,
            )
        EntryKind.ARTIST ->
            ArtistDetailBody(
                model = model,
                isWide = isWide,
                callbacks = callbacks,
                onHeroTitleBottomChanged = onHeroTitleBottomChanged,
            )
        else ->
            GenericCatalogDetailBody(
                model = model,
                deArrow = deArrow,
                isWide = isWide,
                availableWidth = availableWidth,
                callbacks = callbacks,
                onHeroTitleBottomChanged = onHeroTitleBottomChanged,
            )
    }
}

@Suppress("LongParameterList")
@Composable
private fun CatalogDetailTopBar(
    model: CatalogDetailModel,
    displayTitle: String,
    refreshState: CatalogMetaRefreshState,
    showStickyTitle: Boolean,
    showDivider: Boolean,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val titleAlpha by
        animateFloatAsState(
            targetValue = if (showStickyTitle) 1f else 0f,
            animationSpec = tween(durationMillis = TOP_BAR_FADE_MS),
            label = "catalog_detail_sticky_title_alpha",
        )
    val dividerAlpha by
        animateFloatAsState(
            targetValue = if (showDivider) 1f else 0f,
            animationSpec = tween(durationMillis = TOP_BAR_FADE_MS),
            label = "catalog_detail_top_divider_alpha",
        )
    val formattedTitle = remember(displayTitle) { formatInlineMathAnnotated(displayTitle) }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = formattedTitle,
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 16.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier =
                    Modifier.weight(1f)
                        .padding(end = 8.dp)
                        .graphicsLayer { alpha = titleAlpha }
                        .semantics {
                            if (!showStickyTitle) {
                                hideFromAccessibility()
                            }
                        }
                        .testTag("catalog_detail_sticky_title"),
            )
            CatalogDetailTopBarActions(
                model = model,
                refreshState = refreshState,
                onAction = onAction,
                onShareLink = onShareLink,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        }
        HorizontalDivider(
            color = colors.border,
            thickness = 1.dp,
            modifier = Modifier.graphicsLayer { alpha = dividerAlpha },
        )
    }
}

@Composable
private fun CatalogDetailTopBarActions(
    model: CatalogDetailModel,
    refreshState: CatalogMetaRefreshState,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        RocheStarActionButton(
            isStarred = model.isStarred,
            noun = "entry",
            onClick = { onAction(MainAction.ToggleCatalogStar(model.entry.id)) },
            modifier = Modifier.testTag("catalog_detail_star_btn"),
        )
        CatalogDetailOverflowButton(
            model = model,
            refreshState = refreshState,
            onAction = onAction,
            onShareLink = onShareLink,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
}

@Composable
private fun CatalogDetailOverflowButton(
    model: CatalogDetailModel,
    refreshState: CatalogMetaRefreshState,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val entry = model.entry
    val externalUrl = remember(entry.url) { resolveCatalogExternalUrl(entry.url) }
    val shareUrl = externalUrl ?: model.wikiUrl
    val canEdit = entry.kind != EntryKind.COLLECTION
    val canRefresh =
        remember(entry, refreshState.canRefreshOnline) {
            canRefreshCatalogMetadata(entry, hasBearerToken = refreshState.canRefreshOnline)
        }
    val hasMenuItems =
        canEdit || canRefresh || shareUrl != null || model.wikiUrl != null || externalUrl != null
    if (!hasMenuItems) return

    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
    Box {
        RocheIconActionButton(
            contentDescription = "More entry actions",
            outlined = false,
            onClick = { expanded = true },
            modifier = Modifier.testTag("catalog_detail_more_btn"),
        ) {
            MoreDotsIcon(tint = colors.textSecondary, size = 18.dp)
        }
        RocheDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            CatalogDetailOverflowItems(
                entry = entry,
                canEdit = canEdit,
                canRefresh = canRefresh,
                isEnriching = refreshState.isEnriching,
                wikiUrl = model.wikiUrl,
                externalUrl = externalUrl,
                shareUrl = shareUrl,
                onDismiss = { expanded = false },
                onAction = onAction,
                onShareLink = onShareLink,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun CatalogDetailOverflowItems(
    entry: CatalogEntryItem,
    canEdit: Boolean,
    canRefresh: Boolean,
    isEnriching: Boolean,
    wikiUrl: String?,
    externalUrl: String?,
    shareUrl: String?,
    onDismiss: () -> Unit,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    if (canEdit) {
        DropdownMenuItem(
            text = { Text("Edit Details…", color = colors.textPrimary) },
            onClick = {
                onDismiss()
                onAction(MainAction.OpenEditEntrySheet(entry.id))
            },
            modifier = Modifier.testTag("catalog_detail_edit_btn"),
        )
    }
    if (canRefresh) {
        DropdownMenuItem(
            text = {
                Text(
                    text = if (isEnriching) "Refreshing Metadata…" else "Refresh Metadata",
                    color = if (isEnriching) colors.textMuted else colors.textPrimary,
                )
            },
            enabled = !isEnriching,
            onClick = {
                onDismiss()
                onAction(MainAction.RefreshCatalogEntryMetadata(entry.id))
            },
            modifier = Modifier.testTag("catalog_detail_refresh_meta_btn"),
        )
    }
    if (shareUrl != null) {
        DropdownMenuItem(
            text = { Text("Share…", color = colors.textPrimary) },
            onClick = {
                onDismiss()
                onShareLink(stripInlineMathDelimiters(entry.title), shareUrl)
            },
            modifier = Modifier.testTag("catalog_detail_share_btn"),
        )
    }
    if (wikiUrl != null) {
        DropdownMenuItem(
            text = { Text("Open Wikipedia ↗", color = colors.textPrimary) },
            onClick = {
                onDismiss()
                onOpenExternalUrl(wikiUrl)
            },
            modifier = Modifier.testTag("catalog_detail_wiki_btn"),
        )
    }
    if (externalUrl != null && externalUrl != wikiUrl) {
        DropdownMenuItem(
            text = { Text("Open Original URL ↗", color = colors.textPrimary) },
            onClick = {
                onDismiss()
                onOpenExternalUrl(externalUrl)
            },
            modifier = Modifier.testTag("catalog_detail_open_url_btn"),
        )
    }
}

@Composable
private fun CatalogDetailAutoEnrichEffect(
    loadedDetailEntry: CatalogEntryItem?,
    hasBearerToken: Boolean,
    isEnriching: Boolean,
    onAction: (MainAction) -> Unit,
) {
    LaunchedEffect(loadedDetailEntry?.id, hasBearerToken) {
        if (
            loadedDetailEntry != null &&
                !isEnriching &&
                shouldAutoEnrichCatalogEntry(loadedDetailEntry, hasBearerToken = hasBearerToken)
        ) {
            onAction(
                MainAction.RefreshCatalogEntryMetadata(
                    entryId = loadedDetailEntry.id,
                    forceRefresh = false,
                )
            )
        }
    }
}

@Composable
private fun rememberCatalogDetailModel(
    entryId: String,
    state: CatalogDetailUiState,
): CatalogDetailModel? =
    remember(
        entryId,
        state.catalog,
        state.catalogDetail,
        state.catalogDetailRequestedEntryId,
        state.catalogDetailParsedMetadata,
        state.catalogDetailLogs,
        state.diaryEntries,
        state.activeCollection.entries,
        state.activeWantQueue.entries,
        state.starredCollection.entries,
        state.searchCatalogMatches,
        state.browseCatalogMatches,
        state.targetFlagsEntryId,
        state.isReadable,
        state.isSubscribedFeed,
        state.resolvingMusicEntryId,
        state.entryStack,
    ) {
        buildCatalogDetailModel(entryId, state)
    }

@Composable
internal fun CatalogDetailHeroLayout(
    isWide: Boolean,
    artwork: @Composable () -> Unit,
    meta: @Composable (Modifier) -> Unit,
) {
    if (isWide) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(WIDE_HERO_SPACING),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            artwork()
            meta(Modifier.weight(1f))
        }
    } else {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(PORTRAIT_HERO_SPACING),
        ) {
            artwork()
            meta(Modifier.fillMaxWidth())
        }
    }
}

internal fun resolveCatalogEntryCastVideoRequest(
    entry: CatalogEntryItem,
    isReadable: Boolean,
    isSmartTubeConnected: Boolean,
    readableEntry: InboxEntry? = null,
): SmartTubeVideoRequest? {
    val cleanUrl = resolveCatalogExternalUrl(entry.url)
    if (!shouldCastVideoToSmartTube(isSmartTubeConnected, cleanUrl, entry.kind)) return null
    val videoUrl = requireNotNull(cleanUrl)
    return if (isReadable && readableEntry != null) {
        readableEntry.toSmartTubeVideoRequest().copy(url = videoUrl)
    } else {
        SmartTubeVideoRequest(
            entryId = entry.id.takeIf { isReadable },
            url = videoUrl,
            title = entry.title,
            channel = entry.creators.firstOrNull(),
        )
    }
}

private fun supportsDetailDiaryLog(model: CatalogDetailModel): Boolean =
    model.entry.kind.isDiaryVisibleKind || model.diaryLogsTotalCount > 0

private fun supportsDetailQueue(entry: CatalogEntryItem): Boolean =
    entry.kind != EntryKind.ARTIST && entry.kind != EntryKind.COLLECTION

private fun resolveFallbackVideoWatchUrl(
    model: CatalogDetailModel,
    hasCastAction: Boolean,
): String? {
    if (model.entry.kind != EntryKind.VIDEO || hasCastAction || model.isReadable) return null
    return resolveCatalogExternalUrl(model.entry.url)
}

private fun hasVisibleDetailActions(
    model: CatalogDetailModel,
    hasCastAction: Boolean,
    watchVideoUrl: String?,
): Boolean {
    val primaryApp = model.primaryAppearance
    val hasUnrankedRank =
        primaryApp != null && primaryApp.rank == null && canRankAppearance(primaryApp)
    return hasCastAction ||
        watchVideoUrl != null ||
        model.isSubscribedFeed ||
        model.isReadable ||
        supportsDetailDiaryLog(model) ||
        supportsDetailQueue(model.entry) ||
        hasUnrankedRank ||
        model.addableManualLists.isNotEmpty()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CatalogDetailActionBar(
    model: CatalogDetailModel,
    centered: Boolean,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit = {},
) {
    val isSmartTubeConnected = LocalSmartTubeConnected.current
    val onOpenVideo = LocalOnOpenVideo.current
    val castVideoRequest =
        remember(model.entry, model.isReadable, isSmartTubeConnected) {
            resolveCatalogEntryCastVideoRequest(
                entry = model.entry,
                isReadable = model.isReadable,
                isSmartTubeConnected = isSmartTubeConnected,
            )
        }
    val hasCastAction = castVideoRequest != null && onOpenVideo != null
    val watchVideoUrl =
        remember(model.entry.kind, model.entry.url, model.isReadable, hasCastAction) {
            resolveFallbackVideoWatchUrl(model, hasCastAction)
        }
    if (!hasVisibleDetailActions(model, hasCastAction, watchVideoUrl)) {
        return
    }
    FlowRow(
        modifier = Modifier.fillMaxWidth().testTag("catalog_detail_action_bar"),
        horizontalArrangement =
            Arrangement.spacedBy(
                ACTION_BAR_SPACING,
                if (centered) Alignment.CenterHorizontally else Alignment.Start,
            ),
        verticalArrangement = Arrangement.spacedBy(ACTION_BAR_VERTICAL_SPACING),
    ) {
        DetailContextualLaunchChips(
            model = model,
            castVideoRequest = castVideoRequest,
            watchVideoUrl = watchVideoUrl,
            onOpenVideo = onOpenVideo,
            onOpenExternalUrl = onOpenExternalUrl,
            onAction = onAction,
        )
        DetailLibraryActionChips(model = model, onAction = onAction)
    }
}

@Composable
private fun DetailLibraryActionChips(
    model: CatalogDetailModel,
    onAction: (MainAction) -> Unit,
) {
    val entry = model.entry
    if (supportsDetailDiaryLog(model)) {
        FilterChipPill(
            label = "+ Log",
            selected = false,
            role = Role.Button,
            onClick = {
                onAction(
                    buildLogExistingEntryAction(
                        entry = entry,
                        defaultRankAfterLog = model.primaryAppearance?.rank == null,
                    )
                )
            },
            modifier = Modifier.testTag("catalog_detail_log_btn"),
        )
    }
    if (supportsDetailQueue(entry)) {
        FilterChipPill(
            label = if (model.isInWantQueue) "✓ In Queue" else "+ Queue",
            selected = model.isInWantQueue,
            role = Role.Checkbox,
            onClick = { onAction(MainAction.ToggleCatalogWant(entry.id)) },
            modifier = Modifier.testTag("catalog_detail_queue_btn"),
        )
    }
    val primaryApp = model.primaryAppearance
    if (primaryApp != null && primaryApp.rank == null && canRankAppearance(primaryApp)) {
        FilterChipPill(
            label = "Rank",
            selected = false,
            role = Role.Button,
            onClick = { startFocusedRank(primaryApp, entry.id, onAction) },
            modifier = Modifier.testTag("catalog_detail_rank_btn"),
        )
    }
    if (model.addableManualLists.isNotEmpty()) {
        AddToManualListChip(
            entryId = entry.id,
            lists = model.addableManualLists,
            onSelectList = { colId ->
                onAction(MainAction.AddCatalogEntryToList(colId, entry.id))
            },
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun DetailContextualLaunchChips(
    model: CatalogDetailModel,
    castVideoRequest: SmartTubeVideoRequest?,
    watchVideoUrl: String?,
    onOpenVideo: ((SmartTubeVideoRequest) -> Unit)?,
    onOpenExternalUrl: (String) -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val entry = model.entry
    val hasCast = castVideoRequest != null && onOpenVideo != null
    if (hasCast) {
        DetailCastLaunchActions(
            castVideoRequest = castVideoRequest,
            onOpenVideo = onOpenVideo,
            onAction = onAction,
        )
    } else if (watchVideoUrl != null) {
        HeaderActionButton(
            label = "Watch Video ↗",
            style = RocheButtonStyle.PRIMARY,
            onClick = { onOpenExternalUrl(watchVideoUrl) },
            modifier = Modifier.testTag("catalog_detail_watch_video_btn"),
        )
    }
    if (model.isSubscribedFeed) {
        DetailLaunchActionControl(
            label = if (entry.kind == EntryKind.PODCAST) "Open Episodes" else "Open Feed",
            isPrimary = !hasCast && watchVideoUrl == null,
            onClick = { onAction(MainAction.FilterByFeed(entry.id)) },
            testTag = "catalog_detail_open_episodes_btn",
        )
    }
    if (model.isReadable) {
        DetailLaunchActionControl(
            label = "Open in Reader",
            isPrimary = !hasCast && watchVideoUrl == null && !model.isSubscribedFeed,
            onClick = { onAction(MainAction.OpenReader(entry.id, push = true)) },
            testTag = "catalog_detail_open_reader_btn",
        )
    }
}

@Composable
private fun DetailCastLaunchActions(
    castVideoRequest: SmartTubeVideoRequest,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit,
    onAction: (MainAction) -> Unit,
) {
    HeaderActionButton(
        label = LABEL_CAST_TO_TV,
        style = RocheButtonStyle.PRIMARY,
        onClick = { onOpenVideo(castVideoRequest) },
        modifier = Modifier.testTag("catalog_detail_cast_tv_btn"),
    )
    FilterChipPill(
        label = "Queue on TV",
        selected = false,
        onClick = {
            onAction(
                MainAction.QueueVideoOnSmartTube(
                    url = castVideoRequest.url,
                    title = castVideoRequest.title,
                    entryId = castVideoRequest.entryId,
                    channel = castVideoRequest.channel,
                )
            )
        },
        role = Role.Button,
        modifier = Modifier.testTag("catalog_detail_queue_tv_btn"),
    )
}

@Composable
private fun DetailLaunchActionControl(
    label: String,
    isPrimary: Boolean,
    onClick: () -> Unit,
    testTag: String,
) {
    if (isPrimary) {
        HeaderActionButton(
            label = label,
            style = RocheButtonStyle.PRIMARY,
            onClick = onClick,
            modifier = Modifier.testTag(testTag),
        )
    } else {
        FilterChipPill(
            label = label,
            selected = false,
            role = Role.Button,
            onClick = onClick,
            modifier = Modifier.testTag(testTag),
        )
    }
}

@Composable
private fun AddToManualListChip(
    entryId: String,
    lists: List<CatalogListSummary>,
    onSelectList: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    var expanded by rememberSaveable(entryId) { mutableStateOf(false) }
    Box {
        FilterChipPill(
            label = "+ List",
            selected = expanded,
            role = Role.DropdownList,
            onClick = { expanded = true },
            modifier = Modifier.testTag("catalog_detail_add_list_btn"),
        )
        RocheDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            lists.forEach { list ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = remember(list.title) { stripInlineMathDelimiters(list.title) },
                            color = colors.textPrimary,
                        )
                    },
                    onClick = {
                        expanded = false
                        onSelectList(list.collectionId)
                    },
                    modifier = Modifier.testTag("catalog_add_to_list_${list.collectionId}"),
                )
            }
        }
    }
}

@Composable
internal fun CatalogHeroTitle(
    title: String,
    centered: Boolean,
    modifier: Modifier = Modifier,
    onBottomChanged: ((Float) -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    val formatted = remember(title) { formatInlineMathAnnotated(title) }
    val posMod =
        if (onBottomChanged != null) {
            Modifier.onGloballyPositioned { coords ->
                onBottomChanged(coords.positionInWindow().y + coords.size.height)
            }
        } else {
            Modifier
        }
    Text(
        text = formatted,
        color = colors.textPrimary,
        fontFamily = currentHeadlineFontFamily(),
        fontSize = HERO_TITLE_FONT_SIZE,
        lineHeight = HERO_TITLE_LINE_HEIGHT,
        fontWeight = FontWeight.Normal,
        textAlign = if (centered) TextAlign.Center else TextAlign.Start,
        modifier = modifier.then(posMod).semantics { heading() },
    )
}

@Composable
internal fun CatalogHeroArtistLine(
    artistName: String,
    centered: Boolean,
    onOpenArtist: (() -> Unit)?,
) {
    val colors = LocalRocheColors.current
    val textAlign = if (centered) TextAlign.Center else TextAlign.Start
    if (onOpenArtist != null) {
        Box(
            contentAlignment = if (centered) Alignment.Center else Alignment.CenterStart,
            modifier =
                Modifier.minimumInteractiveComponentSize()
                    .clip(RocheShapes.Small)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = "Open artist",
                        onClick = onOpenArtist,
                    )
                    .padding(horizontal = 8.dp, vertical = 2.dp)
                    .testTag("catalog_detail_artist_link"),
        ) {
            Text(
                text = artistName,
                color = colors.accentBlue,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                textAlign = textAlign,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    } else {
        Text(
            text = artistName,
            color = colors.textSecondary,
            fontSize = 15.sp,
            textAlign = textAlign,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

@Composable
internal fun CatalogStandingPill(
    appearance: CatalogListAppearance?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (appearance == null || appearance.rank == null) return
    val canRank = canRankAppearance(appearance)
    val cleanListTitle = remember(appearance.title) { stripInlineMathDelimiters(appearance.title) }
    val rankLabel =
        if (appearance.totalCount > 0) {
            "#${appearance.rank} of ${appearance.totalCount}"
        } else {
            "#${appearance.rank}"
        }
    val shape = RocheShapes.Pill
    val interactionMod =
        if (canRank) {
            Modifier.minimumInteractiveComponentSize()
                .clip(shape)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    contentDescription = "Ranked $rankLabel in $cleanListTitle. Tap to rank."
                }
                .testTag("catalog_detail_rank_btn")
        } else {
            Modifier.testTag("catalog_detail_standing_pill")
        }
    Box(contentAlignment = Alignment.Center, modifier = modifier.then(interactionMod)) {
        CatalogStandingPillBadge(
            appearance = appearance,
            rankLabel = rankLabel,
            canRank = canRank,
        )
    }
}

@Composable
private fun CatalogStandingPillBadge(
    appearance: CatalogListAppearance,
    rankLabel: String,
    canRank: Boolean,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Pill
    val scoreLabel =
        appearance.scoreOutOfTen?.let { score -> String.format(Locale.US, "%.1f", score) }
    val pillBorder = if (canRank) colors.accentBlue.copy(alpha = 0.45f) else colors.border
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier =
            Modifier.clip(shape)
                .background(colors.surfaceElevated)
                .border(1.dp, pillBorder, shape)
                .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        appearance.tier?.let { TierBadgePill(tier = it) }
        Text(
            text = rankLabel,
            color = colors.textPrimary,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
        )
        if (scoreLabel != null) {
            Text(
                text = "· $scoreLabel",
                color = colors.textSecondary,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
            )
        }
        if (canRank) {
            Text(
                text = "›",
                color = colors.accentBlue,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

internal fun formatCatalogCreatorsLabel(creators: List<String>): String =
    creators.map(::stripInlineMathDelimiters).filter { it.isNotEmpty() }.joinToString(", ")

internal fun formatReleaseTypeLabel(releaseType: String): String =
    when (releaseType.lowercase(Locale.ROOT)) {
        "ep" -> "EP"
        "single" -> "Single"
        "live" -> "Live"
        "compilation" -> "Compilation"
        else -> "Album"
    }

internal fun resolveCatalogExternalUrl(externalUrl: String?): String? =
    externalUrl
        ?.trim()
        ?.takeIf { it.isNotEmpty() && !isLocalDocumentUrl(it) }
        ?.let { raw ->
            if (isYoutubeFeedUrl(raw)) deriveYoutubeFeedExternalUrl(raw) ?: raw else raw
        }

internal fun resolveMusicLaunchAction(snapshot: CollectionDrawSnapshot): MainAction? =
    when (snapshot.kind) {
        EntryKind.ALBUM -> MainAction.LaunchCollectionDraw(snapshot)
        EntryKind.SONG -> MainAction.PlayMusicTrack(snapshot.toMusicTrackLaunchRequest())
        else -> null
    }

internal fun resolveEntryMusicLaunchAction(entry: CatalogEntryItem): MainAction? =
    when (entry.kind) {
        EntryKind.ALBUM,
        EntryKind.SONG -> resolveMusicLaunchAction(entry.toMusicLaunchSnapshot())
        else -> null
    }

internal fun buildLogExistingEntryAction(
    entry: CatalogEntryItem,
    defaultRankAfterLog: Boolean = true,
): MainAction.OpenQuickLogSheet =
    MainAction.OpenQuickLogSheet(
        defaultToWant = false,
        prefillKind = entry.kind,
        prefillTitle = entry.title,
        prefillCreators = entry.creators.joinToString(", "),
        prefillReleaseYear = entry.releaseYear,
        existingEntryId = entry.id,
        prefillThumbnailUrl = entry.thumbnailUrl,
        defaultRankAfterLog = defaultRankAfterLog,
    )

internal fun canRankAppearance(appearance: CatalogListAppearance): Boolean =
    if (appearance.collectionId == STARRED_COLLECTION_ID) {
        false
    } else if (appearance.rank != null) {
        appearance.totalCount >= 2
    } else {
        appearance.totalCount >= 1
    }

internal fun startFocusedRank(
    appearance: CatalogListAppearance?,
    entryId: String,
    onAction: (MainAction) -> Unit,
) {
    if (appearance == null || !canRankAppearance(appearance)) return
    onAction(MainAction.StartRankingSession(appearance.collectionId, entryId))
}

private const val LABEL_CAST_TO_TV = "Cast to TV"
private const val TOP_BAR_FADE_MS = 160
private val STICKY_TITLE_FALLBACK_THRESHOLD = 180.dp
private val CATALOG_DETAIL_WIDE_BREAKPOINT = 520.dp
private val CATALOG_DETAIL_MAX_WIDTH = 880.dp
private val COMPACT_HORIZONTAL_PADDING = 18.dp
private val WIDE_HORIZONTAL_PADDING = 24.dp
private val BODY_VERTICAL_PADDING = 12.dp
private val SECTION_SPACING = 20.dp
private val BOTTOM_CONTENT_SPACER = 28.dp
private val PORTRAIT_HERO_SPACING = 14.dp
private val WIDE_HERO_SPACING = 22.dp
private val ACTION_BAR_SPACING = 8.dp
private val ACTION_BAR_VERTICAL_SPACING = 4.dp
private val HERO_TITLE_FONT_SIZE = 23.sp
private val HERO_TITLE_LINE_HEIGHT = 28.sp
