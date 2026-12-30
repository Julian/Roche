package com.grayvines.roche.ui.catalog

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.catalog.AlbumTrackItem
import com.grayvines.roche.data.catalog.ArtistLibraryAlbum
import com.grayvines.roche.data.catalog.CatalogEntryDetailResult
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListAppearance
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CatalogSearchEntryMatch
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.DiscographyAlbumItem
import com.grayvines.roche.data.catalog.extractArtistDiscography
import com.grayvines.roche.data.catalog.extractMetadataGenres
import com.grayvines.roche.data.catalog.extractReleaseType
import com.grayvines.roche.data.catalog.normalizeDiscographyTitleKey
import com.grayvines.roche.data.catalog.resolveAlbumTracks
import com.grayvines.roche.data.catalog.resolveWikipediaUrl
import com.grayvines.roche.data.catalog.toMusicLaunchSnapshot
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.shell.ModalUiState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

data class CatalogDetailParsedMetadata(
    val entryId: String,
    val kind: EntryKind = EntryKind.ARTICLE,
    val metadataJson: String?,
    val identifiers: List<EntryIdentifierDto> = emptyList(),
    val artistLibraryTitleKeys: Set<String> = emptySet(),
    val albumChildSongs: List<CatalogEntryItem> = emptyList(),
    val genres: List<String> = emptyList(),
    val tracks: List<AlbumTrackItem> = emptyList(),
    val externalDiscography: List<DiscographyAlbumItem> = emptyList(),
    val wikiUrl: String? = null,
)

data class CatalogEntryContextTarget(
    val entry: CatalogEntryItem,
    val sourceCollectionId: String? = null,
    val sourceCollectionTitle: String? = null,
    val canModifySourceList: Boolean = false,
    val canRankInSourceList: Boolean = false,
    val isWantQueueSource: Boolean = false,
    val sourceKindFilter: EntryKind? = null,
    val rank: Int? = null,
    val tier: Char? = null,
)

data class CatalogEntryContextMembership(
    val entryId: String,
    val collectionIds: Set<String> = emptySet(),
)

internal data class CatalogDetailLoadedState(
    val requestedEntryId: String? = null,
    val detail: CatalogEntryDetailResult? = null,
    val parsedMetadata: CatalogDetailParsedMetadata? = null,
    val isResolvedMissing: Boolean = false,
)

internal data class CatalogDetailModel(
    val entry: CatalogEntryItem,
    val appearances: List<CatalogListAppearance>,
    val primaryAppearance: CatalogListAppearance?,
    val matchingArtistId: String?,
    val diaryLogs: List<DiaryEntryItem>,
    val diaryLogsTotalCount: Int,
    val hasMoreDiaryLogs: Boolean,
    val isLoadingDiaryLogs: Boolean,
    val genres: List<String>,
    val tracks: List<AlbumTrackItem>,
    val wikiUrl: String?,
    val artistLibraryAlbums: List<ArtistLibraryAlbum>,
    val artistExternalDiscography: List<DiscographyAlbumItem>,
    val isStarred: Boolean,
    val isInWantQueue: Boolean,
    val isReadable: Boolean = false,
    val isSubscribedFeed: Boolean = false,
    val isResolvingMusic: Boolean = false,
    val addableManualLists: List<CatalogListSummary>,
    val removableManualListIds: Set<String> = emptySet(),
)

internal class CatalogDetailFeatureModel(
    private val catalog: CatalogStore,
    private val computationDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val _loadedState = MutableStateFlow(CatalogDetailLoadedState())
    val loadedState: StateFlow<CatalogDetailLoadedState> = _loadedState.asStateFlow()

    private val _editingEntryState = MutableStateFlow<CatalogEntryItem?>(null)
    val editingEntryState: StateFlow<CatalogEntryItem?> = _editingEntryState.asStateFlow()

    private val _contextMembershipState = MutableStateFlow<CatalogEntryContextMembership?>(null)
    val contextMembershipState: StateFlow<CatalogEntryContextMembership?> =
        _contextMembershipState.asStateFlow()

    fun clearDetailState() {
        _loadedState.value = CatalogDetailLoadedState()
    }

    fun clearEditingEntryState() {
        _editingEntryState.value = null
    }

    fun clearContextMembershipState() {
        _contextMembershipState.value = null
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeDetailSheet(
        catalogRevisionFlow: Flow<String>,
        epWarmupRevisionFlow: Flow<Long>,
        detailStackFlow: Flow<List<String>>,
    ): Flow<CatalogDetailLoadedState> {
        val topEntryIdFlow =
            detailStackFlow
                .map { stack -> stack.lastOrNull()?.trim()?.takeIf { it.isNotEmpty() } }
                .distinctUntilChanged()
        return topEntryIdFlow
            .flatMapLatest { entryId ->
                if (entryId == null) {
                    _loadedState.value = CatalogDetailLoadedState()
                    flowOf(CatalogDetailLoadedState())
                } else {
                    combine(catalogRevisionFlow, epWarmupRevisionFlow) { rev, ep -> rev to ep }
                        .distinctUntilChanged()
                        .conflate()
                        .map {
                            refreshDetailSheet(entryId)
                            _loadedState.value
                        }
                }
            }
            .flowOn(computationDispatcher)
    }

    private suspend fun refreshDetailSheet(entryId: String) {
        val tiers = catalog.loadGlobalTiersFast()
        val result = runSuspendCatching {
            catalog.loadEntryDetail(
                entryId = entryId,
                previousEntryId = null,
                globalTiers = tiers,
            )
        }
        result
            .onSuccess { loaded ->
                if (loaded != null) {
                    val parsed =
                        withContext(computationDispatcher) {
                            parseCatalogDetailMetadata(
                                loaded.entry,
                                loaded.artistLibraryAlbums,
                                loaded.albumChildSongs,
                            )
                        }
                    _loadedState.value =
                        CatalogDetailLoadedState(
                            requestedEntryId = entryId,
                            detail = loaded,
                            parsedMetadata = parsed,
                            isResolvedMissing = false,
                        )
                } else {
                    _loadedState.value =
                        CatalogDetailLoadedState(
                            requestedEntryId = entryId,
                            isResolvedMissing = true,
                        )
                }
            }
            .onFailure {
                val existing = _loadedState.value
                val matchesCurrent =
                    existing.requestedEntryId == entryId || existing.detail?.entry?.id == entryId
                if (!matchesCurrent) {
                    _loadedState.value = CatalogDetailLoadedState()
                }
            }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeEditingEntry(
        catalogRevisionFlow: Flow<String>,
        editingEntryIdFlow: Flow<String?>,
    ): Flow<CatalogEntryItem?> =
        editingEntryIdFlow
            .map { it?.trim()?.takeIf { s -> s.isNotEmpty() } }
            .distinctUntilChanged()
            .flatMapLatest { entryId ->
                if (entryId == null) {
                    _editingEntryState.value = null
                    flowOf(null)
                } else {
                    catalogRevisionFlow.conflate().map {
                        val loaded = runSuspendCatching {
                            catalog.loadCatalogEntry(entryId)
                        }
                            .getOrNull()
                        _editingEntryState.value = loaded
                        loaded
                    }
                }
            }
            .flowOn(computationDispatcher)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeContextMembership(
        catalogRevisionFlow: Flow<String>,
        contextEntryIdFlow: Flow<String?>,
    ): Flow<CatalogEntryContextMembership?> =
        contextEntryIdFlow
            .map { it?.trim()?.takeIf { s -> s.isNotEmpty() } }
            .distinctUntilChanged()
            .flatMapLatest { entryId ->
                if (entryId == null) {
                    _contextMembershipState.value = null
                    flowOf(null)
                } else {
                    catalogRevisionFlow.conflate().map {
                        val memberIds = runSuspendCatching {
                            catalog.findMemberCollectionIds(entryId)
                        }
                            .getOrDefault(emptySet())
                        val next =
                            CatalogEntryContextMembership(
                                entryId = entryId,
                                collectionIds = memberIds,
                            )
                        _contextMembershipState.value = next
                        next
                    }
                }
            }
            .flowOn(computationDispatcher)
}

internal fun parseCatalogDetailMetadata(
    entry: CatalogEntryItem,
    artistLibraryAlbums: List<ArtistLibraryAlbum>,
    albumChildSongs: List<CatalogEntryItem> = emptyList(),
): CatalogDetailParsedMetadata {
    val inLibKeys = buildOwnedDiscographyKeys(artistLibraryAlbums)
    val externalDiscog =
        if (entry.kind == EntryKind.ARTIST) {
            extractArtistDiscography(entry.metadataJson).filter { ext ->
                val amKey = ext.appleMusicId?.trim()?.takeIf { it.isNotEmpty() }?.let { "am:$it" }
                val typedKey = "${normalizeDiscographyTitleKey(ext.title)}|${ext.releaseType}"
                (amKey == null || amKey !in inLibKeys) && typedKey !in inLibKeys
            }
        } else {
            emptyList()
        }
    val tracks =
        if (entry.kind == EntryKind.ALBUM) {
            resolveAlbumTracks(entry.metadataJson, albumChildSongs)
        } else {
            emptyList()
        }
    return CatalogDetailParsedMetadata(
        entryId = entry.id,
        kind = entry.kind,
        metadataJson = entry.metadataJson,
        identifiers = entry.identifiers,
        artistLibraryTitleKeys = inLibKeys,
        albumChildSongs = if (entry.kind == EntryKind.ALBUM) albumChildSongs else emptyList(),
        genres = extractMetadataGenres(entry.metadataJson),
        tracks = tracks,
        externalDiscography = externalDiscog,
        wikiUrl = entry.resolveWikipediaUrl(),
    )
}

internal fun CatalogDetailParsedMetadata.matches(
    entry: CatalogEntryItem,
    artistLibraryAlbums: List<ArtistLibraryAlbum>,
    albumChildSongs: List<CatalogEntryItem> = emptyList(),
): Boolean {
    if (entryId != entry.id || kind != entry.kind || metadataJson != entry.metadataJson) {
        return false
    }
    if (identifiers != entry.identifiers) return false
    return when (entry.kind) {
        EntryKind.ARTIST -> artistLibraryTitleKeys == buildOwnedDiscographyKeys(artistLibraryAlbums)
        EntryKind.ALBUM -> this.albumChildSongs == albumChildSongs
        else -> true
    }
}

private fun buildOwnedDiscographyKeys(artistLibraryAlbums: List<ArtistLibraryAlbum>): Set<String> =
    buildSet {
        for (alb in artistLibraryAlbums) {
            val norm = normalizeDiscographyTitleKey(alb.entry.title)
            val rt = extractReleaseType(alb.entry.metadataJson, alb.entry.title)
            if (norm.isNotEmpty()) {
                add("$norm|$rt")
            }
            alb.entry.identifiers
                .firstOrNull { it.scheme.equals("apple_music", ignoreCase = true) }
                ?.value
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { add("am:$it") }
        }
    }

internal fun buildCatalogDetailModel(
    entryId: String,
    state: CatalogDetailUiState,
): CatalogDetailModel? {
    val catalog = state.catalog
    val loadedDetail =
        state.catalogDetail?.takeIf {
            it.entry.id == entryId || state.catalogDetailRequestedEntryId == entryId
        }
    val entry = loadedDetail?.entry ?: resolveCatalogEntryById(entryId, state) ?: return null
    val appearances = loadedDetail?.appearances.orEmpty()
    val artistAlbums = loadedDetail?.artistLibraryAlbums.orEmpty()
    val parsedMeta =
        resolveDetailParsedMetadata(
            entry = entry,
            artistAlbums = artistAlbums,
            albumChildSongs = loadedDetail?.albumChildSongs.orEmpty(),
            cached = state.catalogDetailParsedMetadata,
        )
    val (addableLists, removableIds) = resolveDetailManualLists(catalog, appearances)
    val logsSlice = resolveDetailLogsSlice(state, catalog, entry, entryId)
    val isTopEntry = state.topEntryId == entryId || state.topEntryId == entry.id
    val flagsMatch = resolveDetailTargetFlagsMatch(state, entryId, entry.id, isTopEntry)
    return CatalogDetailModel(
        entry = entry,
        appearances = appearances,
        primaryAppearance = pickPrimaryAppearance(appearances),
        matchingArtistId = loadedDetail?.matchingArtistId,
        diaryLogs = logsSlice.logs,
        diaryLogsTotalCount = logsSlice.totalCount,
        hasMoreDiaryLogs = logsSlice.hasMore,
        isLoadingDiaryLogs = logsSlice.isLoading && isTopEntry,
        genres = parsedMeta.genres,
        tracks = parsedMeta.tracks,
        wikiUrl = parsedMeta.wikiUrl,
        artistLibraryAlbums = artistAlbums,
        artistExternalDiscography = parsedMeta.externalDiscography,
        isStarred = loadedDetail?.isStarred ?: (entry.id in catalog.starredEntryIds),
        isInWantQueue = loadedDetail?.isInWantQueue ?: (entry.id in catalog.wantEntryIds),
        isReadable = flagsMatch && state.isReadable,
        isSubscribedFeed = flagsMatch && state.isSubscribedFeed,
        isResolvingMusic = isDetailMusicResolving(entry, state.resolvingMusicEntryId),
        addableManualLists = addableLists,
        removableManualListIds = removableIds,
    )
}

private data class DetailLogsSlice(
    val logs: List<DiaryEntryItem>,
    val totalCount: Int,
    val hasMore: Boolean,
    val isLoading: Boolean,
)

private fun resolveDetailLogsSlice(
    state: CatalogDetailUiState,
    catalog: CatalogSnapshot,
    entry: CatalogEntryItem,
    requestedEntryId: String,
): DetailLogsSlice {
    val loaded =
        state.catalogDetailLogs?.takeIf { it.entryId == entry.id || it.entryId == requestedEntryId }
    val logs = loaded?.logs ?: catalog.recentDiaryEntries.filter { it.entryId == entry.id }
    val isLoading = loaded == null && (entry.kind == EntryKind.SONG || catalog.totalDiaryCount > 0)
    return DetailLogsSlice(
        logs = logs,
        totalCount = loaded?.totalCount ?: logs.size,
        hasMore = loaded?.hasMore == true,
        isLoading = isLoading,
    )
}

private fun resolveDetailParsedMetadata(
    entry: CatalogEntryItem,
    artistAlbums: List<ArtistLibraryAlbum>,
    albumChildSongs: List<CatalogEntryItem>,
    cached: CatalogDetailParsedMetadata?,
): CatalogDetailParsedMetadata =
    cached?.takeIf { it.matches(entry, artistAlbums, albumChildSongs) }
        ?: parseCatalogDetailMetadata(entry, artistAlbums, albumChildSongs)

private fun resolveDetailManualLists(
    catalog: CatalogSnapshot,
    appearances: List<CatalogListAppearance>,
): Pair<List<CatalogListSummary>, Set<String>> {
    val appearanceIds = appearances.mapTo(HashSet()) { it.collectionId }
    val editableManualLists =
        catalog.lists.filter { list ->
            isEditableManualUserList(list) && list.collectionId != STARRED_COLLECTION_ID
        }
    return editableManualLists.filter { it.collectionId !in appearanceIds } to
        editableManualLists.mapTo(HashSet()) { it.collectionId }
}

private fun resolveDetailTargetFlagsMatch(
    state: CatalogDetailUiState,
    requestedEntryId: String,
    canonicalEntryId: String,
    isTopEntry: Boolean,
): Boolean =
    if (state.targetFlagsEntryId != null) {
        state.targetFlagsEntryId == requestedEntryId || state.targetFlagsEntryId == canonicalEntryId
    } else {
        isTopEntry
    }

private fun isDetailMusicResolving(
    entry: CatalogEntryItem,
    resolvingMusicEntryId: String?,
): Boolean =
    (entry.kind == EntryKind.ALBUM || entry.kind == EntryKind.SONG) &&
        entry.toMusicLaunchSnapshot().isResolvingMusic(resolvingMusicEntryId)

private fun pickPrimaryAppearance(
    appearances: List<CatalogListAppearance>
): CatalogListAppearance? {
    val nonStarred = appearances.filter { it.collectionId != STARRED_COLLECTION_ID }
    val preferred = nonStarred.ifEmpty { appearances }
    return preferred.firstOrNull { it.rank != null }
        ?: preferred.firstOrNull { it.totalCount >= 1 }
        ?: preferred.firstOrNull()
}

internal fun resolveCatalogEntryById(
    entryId: String,
    state: CatalogDetailUiState,
): CatalogEntryItem? =
    state.catalogDetail?.entry?.takeIf { it.id == entryId }
        ?: resolveCatalogEntryFromFallbacks(
            entryId = entryId,
            catalog = state.catalog,
            activeCollection = state.activeCollection,
            activeWantQueue = state.activeWantQueue,
            starredCollection = state.starredCollection,
            diaryEntries = state.diaryEntries,
            searchCatalogMatches = state.searchCatalogMatches,
            browseCatalogMatches = state.browseCatalogMatches,
        )

internal fun resolveCatalogEntryById(entryId: String, state: ModalUiState): CatalogEntryItem? =
    state.editingCatalogEntry?.takeIf { it.id == entryId }
        ?: resolveCatalogEntryFromFallbacks(
            entryId = entryId,
            catalog = state.catalog,
            activeCollection = state.activeCollection,
            activeWantQueue = state.activeWantQueue,
            starredCollection = state.starredCollection,
            diaryEntries = state.diaryEntries,
            searchCatalogMatches = state.searchCatalogMatches,
            browseCatalogMatches = state.browseCatalogMatches,
        )

@Suppress("LongParameterList")
private fun resolveCatalogEntryFromFallbacks(
    entryId: String,
    catalog: CatalogSnapshot,
    activeCollection: CatalogCollectionUiState,
    activeWantQueue: CatalogCollectionUiState,
    starredCollection: CatalogCollectionUiState,
    diaryEntries: List<DiaryEntryItem>,
    searchCatalogMatches: List<CatalogSearchEntryMatch>,
    browseCatalogMatches: List<CatalogSearchEntryMatch>,
): CatalogEntryItem? =
    activeCollection.entries.firstOrNull { it.entry.id == entryId }?.entry
        ?: activeWantQueue.entries.firstOrNull { it.entry.id == entryId }?.entry
        ?: starredCollection.entries.firstOrNull { it.entry.id == entryId }?.entry
        ?: catalog.wantToReadPreview.firstOrNull { it.entry.id == entryId }?.entry
        ?: searchCatalogMatches.firstOrNull { it.entry.id == entryId }?.entry
        ?: browseCatalogMatches.firstOrNull { it.entry.id == entryId }?.entry
        ?: (catalog.recentDiaryEntries + diaryEntries)
            .firstOrNull { it.entryId == entryId }
            ?.let { diary ->
                CatalogEntryItem(
                    id = diary.entryId,
                    kind = diary.kind,
                    title = diary.title,
                    creators = diary.creators,
                    url = diary.url,
                    publishedAt = null,
                    releaseYear = diary.releaseYear,
                    summary = null,
                    thumbnailUrl = diary.thumbnailUrl,
                    identifiers = emptyList(),
                )
            }
