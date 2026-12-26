package com.grayvines.roche.ui.catalog

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.SORT_TITLE_COMPARATOR
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.deriveYoutubeFeedExternalUrl
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.isLocalPdfUrl
import com.grayvines.roche.core.isYoutubeFeedUrl
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.resolveWikipediaUrl
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.playback.smarttube.shouldCastVideoToSmartTube
import com.grayvines.roche.playback.smarttube.toSmartTubeVideoRequest
import com.grayvines.roche.ui.components.CatalogCoverThumbnail
import com.grayvines.roche.ui.components.LocalSmartTubeConnected
import com.grayvines.roche.ui.components.RocheFormModalBottomSheet
import com.grayvines.roche.ui.components.RocheSheetActionCardGroup
import com.grayvines.roche.ui.components.RocheSheetActionSpec
import com.grayvines.roche.ui.components.TierBadgePill
import com.grayvines.roche.ui.components.addSmartTubeSheetActions
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.components.resolveVideoOpenCallback
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.ModalUiState
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

internal enum class CatalogListPickerMode {
    MOVE,
    ADD,
}

internal data class CatalogEntryContextState(
    val entry: CatalogEntryItem,
    val sourceCollectionId: String?,
    val sourceCollectionTitle: String?,
    val canModifySourceList: Boolean,
    val canRankInSourceList: Boolean,
    val isWantQueueSource: Boolean = false,
    val rank: Int?,
    val tier: Char?,
    val isReadable: Boolean,
    val readableEntry: InboxEntry? = null,
    val isSubscribedFeed: Boolean = false,
    val isStarred: Boolean,
    val isInWantQueue: Boolean,
    val isEnriching: Boolean,
    val canRefreshMetadata: Boolean,
    val wikiUrl: String?,
    val memberCollectionIds: Set<String>,
    val moveTargetLists: List<CatalogListSummary>,
    val addTargetLists: List<CatalogListSummary>,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CatalogEntryContextBottomSheet(
    target: CatalogEntryContextTarget,
    state: ModalUiState,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    isSmartTubeConnected: Boolean = LocalSmartTubeConnected.current,
) {
    val presentation = rememberEntryContextState(target, state)
    var pickerMode by
        rememberSaveable(target.entry.id, target.sourceCollectionId) {
            mutableStateOf<CatalogListPickerMode?>(null)
        }
    val effectivePicker = pickerMode?.takeIf {
        it != CatalogListPickerMode.MOVE || presentation.canModifySourceList
    }

    RocheFormModalBottomSheet(
        hasUnsavedChanges = false,
        guardKey = listOf(target.entry.id, target.sourceCollectionId),
        onDismiss = { onAction(MainAction.CloseCatalogEntryContextSheet) },
        additionalBackHandlerEnabled = effectivePicker != null,
        onAdditionalBack = { guard ->
            guard.confirmDiscardBefore(closesSheet = false) { pickerMode = null }
        },
    ) { guard ->
        if (effectivePicker != null) {
            CatalogContextListPickerBody(
                mode = effectivePicker,
                presentation = presentation,
                allLists = state.catalog.lists,
                onBack = {
                    guard.confirmDiscardBefore(closesSheet = false) { pickerMode = null }
                },
                onAction = onAction,
            )
        } else {
            CatalogEntryContextMainBody(
                presentation = presentation,
                isSmartTubeConnected = isSmartTubeConnected,
                onOpenPicker = { pickerMode = it },
                onAction = onAction,
                onShareLink = onShareLink,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        }
    }
}

@Composable
private fun rememberEntryContextState(
    target: CatalogEntryContextTarget,
    state: ModalUiState,
): CatalogEntryContextState =
    remember(
        target,
        state.catalog,
        state.entryById,
        state.readableEntryIds,
        state.subscribedFeedIds,
        state.enrichingCatalogEntryIds,
        state.hasBearerToken,
        state.catalogEntryContextMembership,
        state.activeCollection,
        state.starredCollection,
        state.activeWantQueue.entries,
        state.catalogDetail,
        state.searchCatalogMatches,
        state.browseCatalogMatches,
        state.diaryEntries,
    ) {
        buildEntryContextState(target, state)
    }

internal fun buildEntryContextState(
    target: CatalogEntryContextTarget,
    state: ModalUiState,
): CatalogEntryContextState {
    val entry = resolveCatalogEntryById(target.entry.id, state) ?: target.entry
    val sourceId = target.sourceCollectionId
    val sourceList = sourceId?.let { id ->
        state.catalog.lists.firstOrNull { it.collectionId == id }
    }
    val loadedMemberIds =
        state.catalogEntryContextMembership?.takeIf { it.entryId == entry.id }?.collectionIds
    val memberIds = loadedMemberIds ?: setOfNotNull(sourceId)
    val mutableLists =
        state.catalog.lists
            .filter(::isManualMutableUserList)
            .sortedWith(
                compareByDescending<CatalogListSummary> { it.entryCount }
                    .thenBy(SORT_TITLE_COMPARATOR) { it.title }
            )
    val moveTargets = mutableLists.filter { it.collectionId != sourceId }
    val addTargets = moveTargets.filter { it.collectionId !in memberIds }
    val readableEntry = state.entryById[entry.id]
    val (liveRank, liveTier) = resolveLiveRankAndTier(target, entry.id, state)
    return CatalogEntryContextState(
        entry = entry,
        sourceCollectionId = sourceId,
        sourceCollectionTitle = sourceList?.title ?: target.sourceCollectionTitle,
        canModifySourceList =
            sourceList?.let(::isManualMutableUserList) ?: target.canModifySourceList,
        canRankInSourceList = resolveLiveCanRank(target, sourceList, state),
        isWantQueueSource = target.isWantQueueSource,
        rank = liveRank,
        tier = liveTier,
        isReadable = entry.id in state.readableEntryIds,
        readableEntry = readableEntry,
        isSubscribedFeed = entry.id in state.subscribedFeedIds,
        isStarred = readableEntry?.isFavorite ?: (entry.id in state.catalog.starredEntryIds),
        isInWantQueue = entry.id in state.catalog.wantEntryIds,
        isEnriching = entry.id in state.enrichingCatalogEntryIds,
        canRefreshMetadata = canRefreshCatalogMetadata(entry, state.hasBearerToken),
        wikiUrl = entry.resolveWikipediaUrl(),
        memberCollectionIds = memberIds,
        moveTargetLists = moveTargets,
        addTargetLists = addTargets,
    )
}

private fun resolveLiveCanRank(
    target: CatalogEntryContextTarget,
    sourceList: CatalogListSummary?,
    state: ModalUiState,
): Boolean =
    when {
        target.isWantQueueSource -> resolveWantQueueCanRank(target, state)
        sourceList != null -> resolveSourceListCount(sourceList, state) >= 2
        target.sourceCollectionId == STARRED_COLLECTION_ID ->
            resolveStarredRankCount(target, state) >= 2
        else -> target.canRankInSourceList
    }

private fun resolveWantQueueCanRank(
    target: CatalogEntryContextTarget,
    state: ModalUiState,
): Boolean {
    val activeWant = state.activeWantQueue
    val isActiveLoaded =
        target.sourceCollectionId != null &&
            activeWant.collectionId == target.sourceCollectionId &&
            activeWant.isLoaded
    return if (isActiveLoaded) {
        activeWant.totalCount >= 2 || activeWant.entries.size >= 2
    } else {
        target.canRankInSourceList
    }
}

private fun resolveSourceListCount(
    sourceList: CatalogListSummary,
    state: ModalUiState,
): Int {
    val active = state.activeCollection
    val isActiveLoaded = active.collectionId == sourceList.collectionId && active.isLoaded
    return if (isActiveLoaded) active.totalCount else sourceList.entryCount
}

private fun resolveStarredRankCount(
    target: CatalogEntryContextTarget,
    state: ModalUiState,
): Int =
    when {
        state.starredCollection.isLoaded -> state.starredCollection.totalCount
        state.catalog.starredEntryIds.isNotEmpty() -> state.catalog.starredEntryIds.size
        target.canRankInSourceList -> 2
        else -> 0
    }

private fun resolveLiveRankAndTier(
    target: CatalogEntryContextTarget,
    entryId: String,
    state: ModalUiState,
): Pair<Int?, Char?> {
    val sourceId = target.sourceCollectionId
    val liveRow =
        when {
            sourceId != null && state.activeCollection.collectionId == sourceId ->
                state.activeCollection.entries.firstOrNull { it.entry.id == entryId }
            sourceId == STARRED_COLLECTION_ID ->
                state.starredCollection.entries.firstOrNull { it.entry.id == entryId }
            else -> null
        }
    return if (liveRow != null) {
        val rank = if (sourceId == STARRED_COLLECTION_ID) target.rank else liveRow.rank
        rank to liveRow.tier
    } else {
        target.rank to target.tier
    }
}

@Composable
private fun CatalogEntryContextMainBody(
    presentation: CatalogEntryContextState,
    isSmartTubeConnected: Boolean,
    onOpenPicker: (CatalogListPickerMode) -> Unit,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val onOpenVideo = resolveVideoOpenCallback(onOpenExternalUrl)
    val primaryGroup =
        buildPrimaryContextActions(
            presentation = presentation,
            accentBlue = colors.accentBlue,
            onAction = onAction,
            isSmartTubeConnected = isSmartTubeConnected,
            onOpenVideo = onOpenVideo,
        )
    val libraryGroup = buildLibraryContextActions(presentation, colors.accentBlue, onAction)
    val listGroup = buildListContextActions(presentation, onOpenPicker)
    val externalGroup =
        buildExternalContextActions(
            presentation = presentation,
            onAction = onAction,
            onShareLink = onShareLink,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    val removeGroup = buildRemoveContextActions(presentation, colors.accentIndianRed, onAction)

    Column(
        modifier =
            Modifier.fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .testTag("catalog_entry_context_sheet"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CatalogEntryContextHeader(
            entry = presentation.entry,
            rank = presentation.rank,
            tier = presentation.tier,
        )
        RocheSheetActionCardGroup(primaryGroup)
        RocheSheetActionCardGroup(libraryGroup)
        RocheSheetActionCardGroup(listGroup)
        RocheSheetActionCardGroup(externalGroup)
        RocheSheetActionCardGroup(removeGroup)
        Spacer(modifier = Modifier.height(14.dp))
    }
}

@Composable
private fun CatalogEntryContextHeader(
    entry: CatalogEntryItem,
    rank: Int?,
    tier: Char?,
) {
    val colors = LocalRocheColors.current
    val deArrow = rememberDeArrowUi(entry.url, entry.title, entry.thumbnailUrl)
    val metaLine =
        remember(entry.kind, entry.subtitleLine) {
            listOf(entry.kind.displayLabel, entry.subtitleLine)
                .filter { it.isNotBlank() }
                .joinToString(" · ")
        }
    Row(
        modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CatalogCoverThumbnail(
            thumbnailUrl = deArrow.primaryThumbnailUrl,
            fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
            preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
            kind = entry.kind,
            size = 44.dp,
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text =
                    remember(deArrow.displayTitle) {
                        formatInlineMathAnnotated(deArrow.displayTitle)
                    },
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 17.5.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            if (metaLine.isNotBlank()) {
                Text(
                    text = metaLine,
                    color = colors.textMuted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        CatalogEntryContextRankBadge(rank = rank, tier = tier)
    }
}

@Composable
private fun CatalogEntryContextRankBadge(rank: Int?, tier: Char?) {
    if (rank == null && tier == null) return
    val colors = LocalRocheColors.current
    Column(
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (tier != null) {
            TierBadgePill(tier = tier)
        }
        if (rank != null) {
            Text(
                text = "#$rank",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
        }
    }
}

internal fun buildPrimaryContextActions(
    presentation: CatalogEntryContextState,
    accentBlue: Color,
    isSmartTubeConnected: Boolean = false,
    onOpenVideo: ((SmartTubeVideoRequest) -> Unit)? = null,
    onAction: (MainAction) -> Unit,
): List<RocheSheetActionSpec> = buildList {
    val entry = presentation.entry
    val playMusicAction = resolveEntryMusicLaunchAction(entry)
    val castRequest = resolveCatalogCastRequest(presentation, isSmartTubeConnected)
    val hasPrimaryBeforeReader =
        presentation.isSubscribedFeed ||
            playMusicAction != null ||
            castRequest != null && onOpenVideo != null
    if (castRequest != null && onOpenVideo != null) {
        addSmartTubeSheetActions(
            request = castRequest,
            accentBlue = accentBlue,
            castTestTag = "catalog_ctx_cast_tv_btn",
            queueTestTag = "catalog_ctx_queue_tv_btn",
            onBeforeAction = { onAction(MainAction.CloseCatalogEntryContextSheet) },
            onOpenVideo = onOpenVideo,
            onAction = onAction,
        )
    }
    addPrimaryLaunchActions(presentation, playMusicAction, accentBlue, onAction)
    if (presentation.isReadable) {
        add(
            RocheSheetActionSpec(
                label = "Open in Reader",
                textColor = if (hasPrimaryBeforeReader) null else accentBlue,
                onClick = { onAction(MainAction.OpenReader(entry.id)) },
                modifier = Modifier.testTag("catalog_ctx_open_reader_btn"),
            )
        )
    }
    add(
        RocheSheetActionSpec(
            label = "View Details",
            textColor = if (presentation.isReadable || hasPrimaryBeforeReader) null else accentBlue,
            onClick = { onAction(MainAction.OpenCatalogDetailSheet(entry.id)) },
            modifier = Modifier.testTag("catalog_ctx_view_details_btn"),
        )
    )
    addWantQueueCompletionActions(presentation, onAction)
    addPrimaryRankAction(presentation, onAction)
}

private fun resolveCatalogCleanExternalUrl(entry: CatalogEntryItem): String? =
    entry.url
        ?.trim()
        ?.takeIf { it.isNotEmpty() && !isLocalPdfUrl(it) }
        ?.let { raw ->
            if (isYoutubeFeedUrl(raw)) deriveYoutubeFeedExternalUrl(raw) ?: raw else raw
        }

private fun resolveCatalogCastRequest(
    presentation: CatalogEntryContextState,
    isSmartTubeConnected: Boolean,
): SmartTubeVideoRequest? {
    val entry = presentation.entry
    val cleanUrl = resolveCatalogCleanExternalUrl(entry)
    if (!shouldCastVideoToSmartTube(isSmartTubeConnected, cleanUrl, entry.kind)) return null
    val videoUrl = requireNotNull(cleanUrl)
    val readable = presentation.readableEntry
    return if (presentation.isReadable && readable != null) {
        readable.toSmartTubeVideoRequest().copy(url = videoUrl)
    } else {
        SmartTubeVideoRequest(
            entryId = entry.id.takeIf { presentation.isReadable },
            url = videoUrl,
            title = entry.title,
            channel = entry.creators.firstOrNull(),
        )
    }
}

private fun MutableList<RocheSheetActionSpec>.addWantQueueCompletionActions(
    presentation: CatalogEntryContextState,
    onAction: (MainAction) -> Unit,
) {
    if (!presentation.isWantQueueSource) return
    val entryId = presentation.entry.id
    add(
        RocheSheetActionSpec(
            label = "✓ Mark Finished",
            onClick = {
                onAction(MainAction.CloseCatalogEntryContextSheet)
                onAction(MainAction.CompleteWantEntry(entryId, rankImmediately = false))
            },
            modifier = Modifier.testTag("catalog_ctx_want_finish_btn"),
        )
    )
    add(
        RocheSheetActionSpec(
            label = "Finish & Rank",
            onClick = {
                onAction(MainAction.CloseCatalogEntryContextSheet)
                onAction(MainAction.CompleteWantEntry(entryId, rankImmediately = true))
            },
            modifier = Modifier.testTag("catalog_ctx_want_finish_rank_btn"),
        )
    )
}

private fun MutableList<RocheSheetActionSpec>.addPrimaryLaunchActions(
    presentation: CatalogEntryContextState,
    playMusicAction: MainAction?,
    accentBlue: Color,
    onAction: (MainAction) -> Unit,
) {
    val entry = presentation.entry
    if (presentation.isSubscribedFeed) {
        add(
            RocheSheetActionSpec(
                label = if (entry.kind == EntryKind.PODCAST) "Open Episodes" else "Open Feed",
                textColor = accentBlue,
                onClick = { onAction(MainAction.FilterByFeed(entry.id)) },
                modifier = Modifier.testTag("catalog_ctx_open_episodes_btn"),
            )
        )
    }
    if (playMusicAction != null) {
        add(
            RocheSheetActionSpec(
                label = "▶ Play in Music App",
                textColor = if (presentation.isSubscribedFeed) null else accentBlue,
                onClick = {
                    onAction(MainAction.CloseCatalogEntryContextSheet)
                    onAction(playMusicAction)
                },
                modifier = Modifier.testTag("catalog_ctx_play_music_btn"),
            )
        )
    }
}

private fun MutableList<RocheSheetActionSpec>.addPrimaryRankAction(
    presentation: CatalogEntryContextState,
    onAction: (MainAction) -> Unit,
) {
    val sourceId = presentation.sourceCollectionId
    if (presentation.canRankInSourceList && sourceId != null) {
        val listLabel = presentation.sourceCollectionTitle?.takeIf { it.isNotBlank() } ?: "List"
        add(
            RocheSheetActionSpec(
                label = "Rank in $listLabel",
                onClick = {
                    onAction(MainAction.CloseCatalogEntryContextSheet)
                    onAction(MainAction.StartRankingSession(sourceId, presentation.entry.id))
                },
                modifier = Modifier.testTag("catalog_ctx_rank_btn"),
            )
        )
    }
}

internal fun buildLibraryContextActions(
    presentation: CatalogEntryContextState,
    accentBlue: Color,
    onAction: (MainAction) -> Unit,
): List<RocheSheetActionSpec> = buildList {
    addLibraryToggleActions(presentation, onAction)
    addLibraryEditAndLogActions(presentation.entry, onAction)
    addLibraryMetaAndReaderActions(presentation, accentBlue, onAction)
}

private fun MutableList<RocheSheetActionSpec>.addLibraryToggleActions(
    presentation: CatalogEntryContextState,
    onAction: (MainAction) -> Unit,
) {
    val entry = presentation.entry
    if (presentation.sourceCollectionId != STARRED_COLLECTION_ID) {
        add(
            RocheSheetActionSpec(
                label = if (presentation.isStarred) "Remove Star" else "Star Entry",
                onClick = { onAction(MainAction.ToggleCatalogStar(entry.id)) },
                modifier = Modifier.testTag("catalog_ctx_star_btn"),
            )
        )
    }
    if (
        !presentation.isWantQueueSource &&
            entry.kind != EntryKind.ARTIST &&
            entry.kind != EntryKind.COLLECTION
    ) {
        add(
            RocheSheetActionSpec(
                label = if (presentation.isInWantQueue) "Remove from Queue" else "Add to Queue",
                onClick = { onAction(MainAction.ToggleCatalogWant(entry.id)) },
                modifier = Modifier.testTag("catalog_ctx_queue_btn"),
            )
        )
    }
}

private fun MutableList<RocheSheetActionSpec>.addLibraryEditAndLogActions(
    entry: CatalogEntryItem,
    onAction: (MainAction) -> Unit,
) {
    if (entry.kind != EntryKind.ARTIST && entry.kind != EntryKind.COLLECTION) {
        add(
            RocheSheetActionSpec(
                label = "Log to Diary…",
                onClick = {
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
                },
                modifier = Modifier.testTag("catalog_ctx_log_diary_btn"),
            )
        )
    }
    if (entry.kind != EntryKind.COLLECTION) {
        add(
            RocheSheetActionSpec(
                label = "Edit Details…",
                onClick = { onAction(MainAction.OpenEditEntrySheet(entry.id)) },
                modifier = Modifier.testTag("catalog_ctx_edit_btn"),
            )
        )
    }
}

private fun MutableList<RocheSheetActionSpec>.addLibraryMetaAndReaderActions(
    presentation: CatalogEntryContextState,
    accentBlue: Color,
    onAction: (MainAction) -> Unit,
) {
    val entry = presentation.entry
    if (presentation.canRefreshMetadata) {
        add(
            RocheSheetActionSpec(
                label = if (presentation.isEnriching) "Refreshing…" else "↻ Refresh Metadata",
                textColor = if (presentation.isEnriching) accentBlue else null,
                isLoading = presentation.isEnriching,
                onClick = {
                    if (!presentation.isEnriching) {
                        onAction(MainAction.CloseCatalogEntryContextSheet)
                        onAction(MainAction.RefreshCatalogEntryMetadata(entry.id))
                    }
                },
                modifier = Modifier.testTag("catalog_ctx_refresh_meta_btn"),
            )
        )
    }
    if (presentation.isReadable) {
        add(
            RocheSheetActionSpec(
                label = "Tags & Reader Options…",
                onClick = { onAction(MainAction.OpenContextSheet(entry.id)) },
                modifier = Modifier.testTag("catalog_ctx_reader_options_btn"),
            )
        )
    }
}

internal fun buildListContextActions(
    presentation: CatalogEntryContextState,
    onOpenPicker: (CatalogListPickerMode) -> Unit,
): List<RocheSheetActionSpec> {
    if (presentation.entry.kind == EntryKind.COLLECTION) return emptyList()
    return buildList {
        if (
            presentation.canModifySourceList &&
                !presentation.isWantQueueSource &&
                presentation.sourceCollectionId != null
        ) {
            add(
                RocheSheetActionSpec(
                    label = "Move to List…",
                    onClick = { onOpenPicker(CatalogListPickerMode.MOVE) },
                    modifier = Modifier.testTag("catalog_ctx_move_to_list_btn"),
                )
            )
        }
        add(
            RocheSheetActionSpec(
                label = "Add to List…",
                onClick = { onOpenPicker(CatalogListPickerMode.ADD) },
                modifier = Modifier.testTag("catalog_ctx_add_to_list_btn"),
            )
        )
    }
}

internal fun buildExternalContextActions(
    presentation: CatalogEntryContextState,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
): List<RocheSheetActionSpec> = buildList {
    val entry = presentation.entry
    val cleanUrl = resolveCatalogCleanExternalUrl(entry)
    val wikiUrl = presentation.wikiUrl
    val shareUrl = cleanUrl ?: wikiUrl
    if (shareUrl != null) {
        add(
            RocheSheetActionSpec(
                label = "Share…",
                onClick = {
                    onAction(MainAction.CloseCatalogEntryContextSheet)
                    onShareLink(stripInlineMathDelimiters(entry.title), shareUrl)
                },
                modifier = Modifier.testTag("catalog_ctx_share_btn"),
            )
        )
    }
    if (cleanUrl != null) {
        add(
            RocheSheetActionSpec(
                label = "Open Original URL ↗",
                onClick = {
                    onAction(MainAction.CloseCatalogEntryContextSheet)
                    onOpenExternalUrl(cleanUrl)
                },
                modifier = Modifier.testTag("catalog_ctx_open_url_btn"),
            )
        )
    }
    if (wikiUrl != null && wikiUrl != cleanUrl) {
        add(
            RocheSheetActionSpec(
                label = "Open Wikipedia ↗",
                onClick = {
                    onAction(MainAction.CloseCatalogEntryContextSheet)
                    onOpenExternalUrl(wikiUrl)
                },
                modifier = Modifier.testTag("catalog_ctx_open_wiki_btn"),
            )
        )
    }
}

private fun resolveRemoveFromSourceLabel(
    presentation: CatalogEntryContextState,
    sourceId: String,
): String? =
    when {
        presentation.isWantQueueSource ->
            "Remove from ${presentation.sourceCollectionTitle?.takeIf { it.isNotBlank() } ?: "Queue"}"
        presentation.canModifySourceList ->
            "Remove from ${presentation.sourceCollectionTitle?.takeIf { it.isNotBlank() } ?: "List"}"
        sourceId == STARRED_COLLECTION_ID && presentation.isStarred -> "Remove from Starred"
        else -> null
    }

internal fun buildRemoveContextActions(
    presentation: CatalogEntryContextState,
    accentRed: Color,
    onAction: (MainAction) -> Unit,
): List<RocheSheetActionSpec> {
    val sourceId = presentation.sourceCollectionId ?: return emptyList()
    val removeLabel = resolveRemoveFromSourceLabel(presentation, sourceId) ?: return emptyList()
    val removeAction =
        if (sourceId == STARRED_COLLECTION_ID && presentation.isReadable) {
            MainAction.ToggleCatalogStar(presentation.entry.id)
        } else {
            MainAction.RemoveWantEntry(sourceId, presentation.entry.id)
        }
    return listOf(
        RocheSheetActionSpec(
            label = removeLabel,
            textColor = accentRed,
            onClick = { onAction(removeAction) },
            modifier = Modifier.testTag("catalog_ctx_remove_from_list_btn"),
        )
    )
}
