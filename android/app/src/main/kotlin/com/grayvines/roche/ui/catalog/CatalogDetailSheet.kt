package com.grayvines.roche.ui.catalog

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.deriveYoutubeFeedExternalUrl
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.isYoutubeFeedUrl
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListAppearance
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.toMusicLaunchSnapshot
import com.grayvines.roche.data.catalog.toMusicTrackLaunchRequest
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.playback.smarttube.shouldCastVideoToSmartTube
import com.grayvines.roche.ui.components.FilterChipPill
import com.grayvines.roche.ui.components.LocalOnOpenVideo
import com.grayvines.roche.ui.components.LocalSmartTubeConnected
import com.grayvines.roche.ui.components.MoreDotsIcon
import com.grayvines.roche.ui.components.RocheDropdownMenu
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheLoadingMoreFooter
import com.grayvines.roche.ui.components.RocheModalBottomSheet
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.ScrollStateAutoLoadMoreEffect
import com.grayvines.roche.ui.components.TierBadgePill
import com.grayvines.roche.ui.components.WikipediaIcon
import com.grayvines.roche.ui.diary.DiaryEditLogSheetHost
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.ModalUiState
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CatalogDetailBottomSheet(
    entryId: String,
    state: ModalUiState,
    onAction: (MainAction) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val model = rememberCatalogDetailModel(entryId, state) ?: return
    val scrollState = rememberScrollState()
    val previousEntryId = state.catalogDetailStack.dropLast(1).lastOrNull()
    val previousTitle = rememberPreviousDetailTitle(entryId, previousEntryId, state)
    val isEnriching = entryId in state.enrichingCatalogEntryIds
    val refreshState =
        CatalogMetaRefreshState(
            canRefreshOnline = state.hasBearerToken,
            isEnriching = isEnriching,
            isManualRefresh = entryId in state.manualRefreshingCatalogEntryIds,
        )
    val loadedDetailEntry = state.catalogDetail?.entry?.takeIf { it.id == entryId }
    var editingLogId by rememberSaveable(entryId) { mutableStateOf<String?>(null) }
    val editingLog =
        remember(editingLogId, model.diaryLogs) {
            editingLogId?.let { id -> model.diaryLogs.firstOrNull { it.id == id } }
        }

    LaunchedEffect(entryId) { scrollState.scrollTo(0) }
    CatalogDetailAutoEnrichEffect(
        loadedDetailEntry = loadedDetailEntry,
        hasBearerToken = state.hasBearerToken,
        isEnriching = isEnriching,
        onAction = onAction,
    )

    RocheModalBottomSheet(
        onDismissRequest = { onAction(MainAction.CloseCatalogDetailSheet) },
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = false),
    ) {
        CatalogDetailModalBody(
            model = model,
            state = state,
            previousTitle = previousTitle,
            refreshState = refreshState,
            scrollState = scrollState,
            onAction = onAction,
            onEditDiaryLog = { editingLogId = it.id },
            onOpenCollectionDraw = onOpenCollectionDraw,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
    if (editingLog != null) {
        DiaryEditLogSheetHost(
            log = editingLog,
            onDismiss = { editingLogId = null },
            onAction = onAction,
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
private fun rememberCatalogDetailModel(entryId: String, state: ModalUiState): CatalogDetailModel? =
    remember(
        entryId,
        state.catalog,
        state.catalogDetail,
        state.catalogDetailParsedMetadata,
        state.catalogDetailLogs,
        state.diaryEntries,
        state.activeCollection.entries,
        state.activeWantQueue.entries,
        state.starredCollection.entries,
        state.searchCatalogMatches,
        state.browseCatalogMatches,
        state.subscribedFeedIds,
    ) {
        buildCatalogDetailModel(entryId, state)
    }

@Composable
private fun rememberPreviousDetailTitle(
    entryId: String,
    previousEntryId: String?,
    state: ModalUiState,
): String? =
    remember(
        previousEntryId,
        state.catalogDetail,
        state.activeCollection.entries,
        state.activeWantQueue.entries,
        state.starredCollection.entries,
        state.searchCatalogMatches,
        state.browseCatalogMatches,
    ) {
        previousEntryId?.let { prevId ->
            (state.catalogDetail?.takeIf { it.entry.id == entryId }?.previousEntryTitle
                    ?: resolveCatalogEntryById(prevId, state)?.title)
                ?.let(::stripInlineMathDelimiters)
                ?.takeIf { it.isNotBlank() }
        }
    }

@Composable
private fun CatalogDetailModalBody(
    model: CatalogDetailModel,
    state: ModalUiState,
    previousTitle: String?,
    refreshState: CatalogMetaRefreshState,
    scrollState: androidx.compose.foundation.ScrollState,
    onAction: (MainAction) -> Unit,
    onEditDiaryLog: (DiaryEntryItem) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    BackHandler(enabled = true) {
        if (state.catalogDetailStack.size > 1) {
            onAction(MainAction.PopCatalogDetailSheet)
        } else {
            onAction(MainAction.CloseCatalogDetailSheet)
        }
    }
    ScrollStateAutoLoadMoreEffect(
        scrollState = scrollState,
        loadedCount = model.diaryLogs.size,
        hasMore = model.hasMoreDiaryLogs,
        isLoadingMore = model.isLoadingDiaryLogs,
        onLoadMore = { onAction(MainAction.LoadMoreCatalogDetailLogs) },
    )
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val isWide = maxWidth >= CATALOG_DETAIL_WIDE_BREAKPOINT
        val horizontalPad = if (isWide) 20.dp else 16.dp
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(horizontal = horizontalPad, vertical = 6.dp)
                    .testTag("catalog_detail_sheet"),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            if (state.catalogDetailStack.size > 1) {
                CatalogDetailBackChip(
                    previousTitle = previousTitle,
                    onBack = { onAction(MainAction.PopCatalogDetailSheet) },
                )
            }
            CatalogDetailSheetContent(
                model = model,
                isWide = isWide,
                refreshState = refreshState,
                onAction = onAction,
                onEditDiaryLog = onEditDiaryLog,
                onOpenCollectionDraw = onOpenCollectionDraw,
                onOpenExternalUrl = onOpenExternalUrl,
            )
            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}

@Composable
private fun CatalogDetailBackChip(
    previousTitle: String?,
    onBack: () -> Unit,
) {
    val cleanPrev = previousTitle?.let(::stripInlineMathDelimiters)?.takeIf { it.isNotBlank() }
    val label = if (cleanPrev != null) "← $cleanPrev" else "← Back"
    FilterChipPill(
        label = label,
        selected = false,
        onClick = onBack,
        role = Role.Button,
        modifier = Modifier.testTag("catalog_detail_back_btn"),
    )
}

internal data class CatalogMetaRefreshState(
    val canRefreshOnline: Boolean,
    val isEnriching: Boolean,
    val isManualRefresh: Boolean = false,
)

@Composable
private fun CatalogDetailSheetContent(
    model: CatalogDetailModel,
    isWide: Boolean,
    refreshState: CatalogMetaRefreshState,
    onAction: (MainAction) -> Unit,
    onEditDiaryLog: (DiaryEntryItem) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    when (model.entry.kind) {
        EntryKind.ALBUM ->
            AlbumDetailSheetBody(
                model = model,
                isWide = isWide,
                refreshState = refreshState,
                onAction = onAction,
                onEditDiaryLog = onEditDiaryLog,
                onPlayAlbum = { onOpenCollectionDraw(model.entry.toMusicLaunchSnapshot()) },
                onOpenExternalUrl = onOpenExternalUrl,
            )
        EntryKind.ARTIST ->
            ArtistDetailSheetBody(
                model = model,
                isWide = isWide,
                refreshState = refreshState,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        else ->
            GenericCatalogDetailBody(
                model = model,
                isWide = isWide,
                refreshState = refreshState,
                onAction = onAction,
                onEditDiaryLog = onEditDiaryLog,
                onOpenExternalUrl = onOpenExternalUrl,
            )
    }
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

private const val LABEL_CAST_TO_TV = "Cast to TV"

@Composable
internal fun CatalogDetailActionStrip(
    model: CatalogDetailModel,
    refreshState: CatalogMetaRefreshState,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val entry = model.entry
    val playMusicAction = remember(entry) { resolveEntryMusicLaunchAction(entry) }
    val isSmartTubeConnected = LocalSmartTubeConnected.current
    val onOpenVideo = LocalOnOpenVideo.current
    val castVideoRequest =
        remember(entry, isSmartTubeConnected) {
            val cleanUrl = entry.url?.trim()?.takeIf { it.isNotEmpty() }
            if (shouldCastVideoToSmartTube(isSmartTubeConnected, cleanUrl, entry.kind)) {
                SmartTubeVideoRequest(
                    entryId = entry.id,
                    url = requireNotNull(cleanUrl),
                    title = entry.title,
                    channel = entry.creators.firstOrNull(),
                )
            } else {
                null
            }
        }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DetailPrimaryActionChips(
                entryId = entry.id,
                entryKind = entry.kind,
                isSubscribedFeed = model.isSubscribedFeed,
                playMusicAction = playMusicAction,
                castVideoRequest = castVideoRequest,
                onOpenVideo = onOpenVideo,
                onAction = onAction,
            )
            DetailLibraryActionChips(model = model, onAction = onAction)
            DetailEditAndRefreshChips(
                entry = entry,
                refreshState = refreshState,
                accentColor = colors.accentBlue,
                onAction = onAction,
            )
        }
        if (refreshState.isEnriching) {
            CatalogEnrichingStatusBanner(
                kind = entry.kind,
                isManualRefresh = refreshState.isManualRefresh,
            )
        }
    }
}

@Composable
private fun DetailLibraryActionChips(
    model: CatalogDetailModel,
    onAction: (MainAction) -> Unit,
) {
    val entry = model.entry
    FilterChipPill(
        label = if (model.isStarred) "★ Starred" else "☆ Star",
        selected = model.isStarred,
        onClick = { onAction(MainAction.ToggleCatalogStar(entry.id)) },
        modifier = Modifier.testTag("catalog_detail_star_btn"),
    )
    if (entry.kind != EntryKind.ARTIST) {
        FilterChipPill(
            label = if (model.isInWantQueue) "✓ In Queue" else "+ Queue",
            selected = model.isInWantQueue,
            onClick = { onAction(MainAction.ToggleCatalogWant(entry.id)) },
            modifier = Modifier.testTag("catalog_detail_queue_btn"),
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

@Composable
private fun DetailPrimaryActionChips(
    entryId: String,
    entryKind: EntryKind,
    isSubscribedFeed: Boolean,
    playMusicAction: MainAction?,
    castVideoRequest: SmartTubeVideoRequest?,
    onOpenVideo: ((SmartTubeVideoRequest) -> Unit)?,
    onAction: (MainAction) -> Unit,
) {
    if (castVideoRequest != null && onOpenVideo != null) {
        FilterChipPill(
            label = LABEL_CAST_TO_TV,
            selected = true,
            onClick = {
                onAction(MainAction.CloseCatalogDetailSheet)
                onOpenVideo(castVideoRequest)
            },
            role = Role.Button,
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
    if (isSubscribedFeed) {
        FilterChipPill(
            label = if (entryKind == EntryKind.PODCAST) "Open Episodes" else "Open Feed",
            selected = true,
            onClick = { onAction(MainAction.FilterByFeed(entryId)) },
            role = Role.Button,
            modifier = Modifier.testTag("catalog_detail_open_episodes_btn"),
        )
    }
    if (playMusicAction != null) {
        FilterChipPill(
            label = "▶ Play",
            selected = false,
            onClick = { onAction(playMusicAction) },
            role = Role.Button,
            modifier = Modifier.testTag("catalog_detail_play_music_btn"),
        )
    }
}

@Composable
private fun DetailEditAndRefreshChips(
    entry: CatalogEntryItem,
    refreshState: CatalogMetaRefreshState,
    accentColor: Color,
    onAction: (MainAction) -> Unit,
) {
    if (entry.kind != EntryKind.COLLECTION) {
        FilterChipPill(
            label = "✎ Edit",
            selected = false,
            onClick = { onAction(MainAction.OpenEditEntrySheet(entry.id)) },
            modifier = Modifier.testTag("catalog_detail_edit_btn"),
        )
    }
    if (canRefreshCatalogMetadata(entry, hasBearerToken = refreshState.canRefreshOnline)) {
        RefreshMetadataChip(
            isEnriching = refreshState.isEnriching,
            accentColor = accentColor,
            onClick = { onAction(MainAction.RefreshCatalogEntryMetadata(entry.id)) },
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
            onClick = { expanded = true },
            modifier = Modifier.testTag("catalog_detail_add_list_btn"),
        )
        RocheDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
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
private fun RefreshMetadataChip(
    isEnriching: Boolean,
    accentColor: Color,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Control
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier =
            Modifier.minimumInteractiveComponentSize()
                .clip(shape)
                .background(
                    if (isEnriching) accentColor.copy(alpha = 0.14f) else colors.surfaceElevated
                )
                .border(1.dp, if (isEnriching) accentColor else colors.border, shape)
                .clickable(enabled = !isEnriching, onClick = onClick)
                .semantics { role = Role.Button }
                .padding(horizontal = 12.dp, vertical = 7.dp)
                .testTag("catalog_detail_refresh_meta_btn"),
    ) {
        if (isEnriching) {
            CircularProgressIndicator(
                modifier = Modifier.size(12.dp),
                strokeWidth = 1.6.dp,
                color = accentColor,
            )
        }
        Text(
            text = if (isEnriching) "Refreshing…" else "↻ Refresh Metadata",
            color = if (isEnriching) accentColor else colors.textSecondary,
            fontSize = 12.sp,
        )
    }
}

@Composable
internal fun HeroTitleWithYear(
    title: String,
    releaseYear: Int?,
    onClick: (() -> Unit)? = null,
    onClickLabel: String? = null,
    contentAlignment: Alignment = Alignment.CenterStart,
    testTag: String? = null,
) {
    val annotated = rememberHeroTitleWithYear(title, releaseYear)
    val titleContent: @Composable (Modifier) -> Unit = { mod ->
        Text(
            text = annotated,
            lineHeight = 25.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = mod,
        )
    }
    if (onClick != null) {
        val boxMod =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(RocheShapes.Small)
                .clickable(role = Role.Button, onClickLabel = onClickLabel, onClick = onClick)
                .padding(horizontal = 4.dp, vertical = 2.dp)
                .let { base -> if (testTag != null) base.testTag(testTag) else base }
        Box(contentAlignment = contentAlignment, modifier = boxMod) { titleContent(Modifier) }
    } else {
        titleContent(if (testTag != null) Modifier.testTag(testTag) else Modifier)
    }
}

@Composable
private fun rememberHeroTitleWithYear(title: String, releaseYear: Int?) =
    LocalRocheColors.current.let { colors ->
        val headlineFamily = currentHeadlineFontFamily()
        remember(title, releaseYear, colors, headlineFamily) {
            buildAnnotatedString {
                withStyle(
                    SpanStyle(
                        color = colors.textPrimary,
                        fontFamily = headlineFamily,
                        fontSize = 21.sp,
                        fontWeight = FontWeight.Normal,
                    )
                ) {
                    append(formatInlineMathAnnotated(title))
                }
                if (releaseYear != null && releaseYear > 0) {
                    append("  ")
                    withStyle(
                        SpanStyle(
                            color = colors.textMuted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Normal,
                        )
                    ) {
                        append(releaseYear.toString())
                    }
                }
            }
        }
    }

@Composable
internal fun HeroCompactRankBadge(
    appearance: CatalogListAppearance?,
    onClick: () -> Unit,
) {
    if (appearance == null) return
    val colors = LocalRocheColors.current
    val canRank =
        if (appearance.rank != null) appearance.totalCount >= 2 else appearance.totalCount >= 1
    if (appearance.rank == null && !canRank) return
    val cleanTitle = remember(appearance.title) { stripInlineMathDelimiters(appearance.title) }
    val clickMod =
        if (canRank) {
            Modifier.minimumInteractiveComponentSize()
                .clip(RocheShapes.Control)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    contentDescription = "Rank in $cleanTitle"
                }
        } else {
            Modifier
        }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier =
            clickMod.padding(horizontal = 6.dp, vertical = 4.dp).testTag("catalog_detail_rank_btn"),
    ) {
        if (appearance.tier != null) {
            TierBadgePill(tier = appearance.tier)
        }
        Text(
            text = appearance.rank?.let { "#$it" } ?: "Rank",
            color =
                if (appearance.rank == null && canRank) colors.accentBlue else colors.textSecondary,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
        )
    }
}

@Composable
internal fun CatalogListsSection(
    appearances: List<CatalogListAppearance>,
    wikiUrl: String?,
    externalUrl: String?,
    onOpenList: (String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val resolvedExternalUrl = resolveCatalogListsExternalUrl(externalUrl)
    if (appearances.isEmpty() && wikiUrl == null && resolvedExternalUrl == null) return
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "LISTS",
                color = colors.textMuted,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.8.sp,
                modifier = Modifier.semantics { heading() },
            )
            CatalogListsHeaderAction(
                wikiUrl = wikiUrl,
                resolvedExternalUrl = resolvedExternalUrl,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            appearances.forEach { app ->
                CatalogListLinkButton(appearance = app, onClick = { onOpenList(app.collectionId) })
            }
        }
    }
}

private fun resolveCatalogListsExternalUrl(externalUrl: String?): String? =
    externalUrl
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let { raw ->
            if (isYoutubeFeedUrl(raw)) deriveYoutubeFeedExternalUrl(raw) ?: raw else raw
        }

@Composable
private fun CatalogListsHeaderAction(
    wikiUrl: String?,
    resolvedExternalUrl: String?,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    if (wikiUrl != null) {
        QuietWikiButton(onClick = { onOpenExternalUrl(wikiUrl) })
        return
    }
    if (resolvedExternalUrl == null) return
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        modifier =
            Modifier.minimumInteractiveComponentSize()
                .clip(RocheShapes.Small)
                .clickable(
                    role = Role.Button,
                    onClickLabel = "Open external link",
                ) {
                    onOpenExternalUrl(resolvedExternalUrl)
                }
                .padding(horizontal = 6.dp, vertical = 4.dp),
    ) {
        Text(
            text = "Open",
            color = colors.accentBlue,
            fontSize = 12.sp,
        )
        Text(
            text = "↗",
            color = colors.accentBlue,
            fontSize = 12.sp,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

@Composable
private fun CatalogListLinkButton(
    appearance: CatalogListAppearance,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val headlineFamily = currentHeadlineFontFamily()
    val shape = RocheShapes.Card
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 44.dp)
                .clip(shape)
                .background(colors.background)
                .border(1.dp, colors.border, shape)
                .clickable(onClick = onClick)
                .semantics { role = Role.Button }
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .testTag("catalog_detail_list_btn_${appearance.collectionId}"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val formattedTitle =
            remember(appearance.title) { formatInlineMathAnnotated(appearance.title) }
        Text(
            text = formattedTitle,
            color = colors.textPrimary,
            fontFamily = headlineFamily,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (appearance.tier != null) {
                TierBadgePill(tier = appearance.tier)
                appearance.scoreOutOfTen?.let { score ->
                    Text(
                        text = String.format(Locale.US, "%.1f", score),
                        color = colors.textSecondary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        softWrap = false,
                        modifier =
                            Modifier.testTag(
                                "catalog_detail_list_score_${appearance.collectionId}"
                            ),
                    )
                }
            }
            Text(
                text = appearance.rank?.let { "#$it" } ?: "Unranked",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
        }
    }
}

@Composable
internal fun QuietWikiButton(onClick: () -> Unit) {
    val colors = LocalRocheColors.current
    Row(
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier =
            Modifier.minimumInteractiveComponentSize()
                .clip(RocheShapes.Small)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    contentDescription = "Open Wikipedia"
                }
                .padding(horizontal = 6.dp, vertical = 4.dp)
                .testTag("catalog_detail_wiki_btn"),
    ) {
        WikipediaIcon(tint = colors.textSecondary, size = 14.dp)
        Text(text = "Wiki", color = colors.textSecondary, fontSize = 11.5.sp)
    }
}

@Composable
private fun CatalogDiaryAddLogButton(entry: CatalogEntryItem, onAction: (MainAction) -> Unit) {
    val colors = LocalRocheColors.current
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.minimumInteractiveComponentSize()
                .clip(RocheShapes.Small)
                .clickable {
                    onAction(
                        MainAction.OpenQuickLogSheet(
                            defaultToWant = false,
                            prefillKind = entry.kind,
                            prefillTitle = entry.title,
                            prefillCreators = entry.creators.joinToString(", "),
                            prefillReleaseYear = entry.releaseYear,
                            existingEntryId = entry.id,
                        )
                    )
                }
                .semantics { role = Role.Button }
                .padding(horizontal = 6.dp, vertical = 4.dp)
                .testTag("catalog_detail_log_btn"),
    ) {
        Text(text = "+ Log", color = colors.accentBlue, fontSize = 12.sp)
    }
}

@Composable
internal fun CatalogDiarySection(
    entry: CatalogEntryItem,
    logs: List<DiaryEntryItem>,
    totalCount: Int,
    isLoading: Boolean = false,
    onAction: (MainAction) -> Unit,
    onEditDiaryLog: (DiaryEntryItem) -> Unit,
) {
    val colors = LocalRocheColors.current
    val headerLabel = if (totalCount > logs.size) "DIARY ($totalCount)" else "DIARY"
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = headerLabel,
                color = colors.textMuted,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.8.sp,
                modifier = Modifier.semantics { heading() },
            )
            CatalogDiaryAddLogButton(entry = entry, onAction = onAction)
        }
        RocheSurfaceCard {
            CatalogDiaryCardBody(
                logs = logs,
                isLoading = isLoading,
                onEditDiaryLog = onEditDiaryLog,
            )
        }
    }
}

@Composable
private fun CatalogDiaryCardBody(
    logs: List<DiaryEntryItem>,
    isLoading: Boolean,
    onEditDiaryLog: (DiaryEntryItem) -> Unit,
) {
    val colors = LocalRocheColors.current
    if (logs.isEmpty()) {
        Text(
            text = if (isLoading) "Loading diary…" else "No plays logged yet.",
            color = colors.textMuted,
            fontSize = 12.sp,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
        )
        return
    }
    logs.forEachIndexed { idx, log ->
        if (idx > 0) {
            HorizontalDivider(color = colors.border, thickness = 1.dp)
        }
        CatalogDiaryHistoryRow(log = log, onEdit = { onEditDiaryLog(log) })
    }
    RocheLoadingMoreFooter(isLoadingMore = isLoading, showTopDivider = true)
}

@Composable
private fun CatalogDiaryHistoryRow(
    log: DiaryEntryItem,
    onEdit: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val dateText = remember(log.ts, log.dateLabel) { formatDiaryFullDate(log.ts, log.dateLabel) }
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .clickable(onClick = onEdit)
                .semantics { role = Role.Button }
                .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        CatalogDiaryHistoryHeader(log = log, dateText = dateText, onEdit = onEdit)
        if (!log.notes.isNullOrBlank()) {
            Text(
                text = log.notes,
                color = colors.accentEcru,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                modifier = Modifier.padding(end = 8.dp),
            )
        }
    }
}

@Composable
private fun CatalogDiaryHistoryHeader(
    log: DiaryEntryItem,
    dateText: String,
    onEdit: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val statusTint =
        when (log.status) {
            ConsumptionStatus.CONSUMED -> colors.accentVerdigris
            ConsumptionStatus.STARTED -> colors.accentBlue
            ConsumptionStatus.ABANDONED -> colors.accentIndianRed
        }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = dateText,
            color = colors.textSecondary,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(
                modifier =
                    Modifier.clip(RocheShapes.Pill)
                        .background(statusTint.copy(alpha = 0.14f))
                        .padding(horizontal = 8.dp, vertical = 2.dp)
            ) {
                Text(
                    text = log.status.displayLabel,
                    color = statusTint,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                )
            }
            RocheIconActionButton(
                contentDescription = "Edit diary log",
                outlined = false,
                onClick = onEdit,
                modifier = Modifier.testTag("catalog_diary_edit_${log.id}"),
            ) {
                MoreDotsIcon(tint = colors.textMuted, size = 15.dp)
            }
        }
    }
}

internal fun startFocusedRank(
    appearance: CatalogListAppearance?,
    entryId: String,
    onAction: (MainAction) -> Unit,
) {
    if (appearance == null) return
    val canRank =
        if (appearance.rank != null) appearance.totalCount >= 2 else appearance.totalCount >= 1
    if (!canRank) return
    onAction(MainAction.StartRankingSession(appearance.collectionId, entryId))
}

private fun formatDiaryFullDate(rawIso: String, fallback: String): String {
    val parsed = parseIsoInstant(rawIso) ?: return fallback
    return DIARY_FULL_DATE_FMT.format(parsed.atZone(ZoneOffset.UTC))
}

private val CATALOG_DETAIL_WIDE_BREAKPOINT = 480.dp
internal val DIARY_FULL_DATE_FMT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)
