package com.grayvines.roche.ui.catalog

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.catalog.AlbumTrackItem
import com.grayvines.roche.data.catalog.ArtistLibraryAlbum
import com.grayvines.roche.data.catalog.CatalogEntryDetailResult
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListAppearance
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.DiscographyAlbumItem
import com.grayvines.roche.data.catalog.extractAlbumTracks
import com.grayvines.roche.data.catalog.extractArtistDiscography
import com.grayvines.roche.data.catalog.extractMetadataGenres
import com.grayvines.roche.data.catalog.extractReleaseType
import com.grayvines.roche.data.catalog.normalizeDiscographyTitleKey
import com.grayvines.roche.data.catalog.resolveWikipediaUrl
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
    val rank: Int? = null,
    val tier: Char? = null,
)

data class CatalogEntryContextMembership(
    val entryId: String,
    val collectionIds: Set<String> = emptySet(),
)

internal data class CatalogDetailLoadedState(
    val detail: CatalogEntryDetailResult? = null,
    val parsedMetadata: CatalogDetailParsedMetadata? = null,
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
    val isSubscribedFeed: Boolean = false,
    val addableManualLists: List<CatalogListSummary>,
)

private data class DetailStackTarget(
    val entryId: String? = null,
    val previousEntryId: String? = null,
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

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeDetailSheet(
        catalogRevisionFlow: Flow<String>,
        epWarmupRevisionFlow: Flow<Long>,
        detailStackFlow: Flow<List<String>>,
    ): Flow<CatalogDetailLoadedState> {
        val detailTargetFlow =
            detailStackFlow
                .map { stack ->
                    DetailStackTarget(
                        entryId = stack.lastOrNull(),
                        previousEntryId = stack.dropLast(1).lastOrNull(),
                    )
                }
                .distinctUntilChanged()
        return detailTargetFlow
            .flatMapLatest { target ->
                val entryId = target.entryId?.trim()?.takeIf { it.isNotEmpty() }
                if (entryId == null) {
                    _loadedState.value = CatalogDetailLoadedState()
                    flowOf(CatalogDetailLoadedState())
                } else {
                    combine(catalogRevisionFlow, epWarmupRevisionFlow) { rev, ep -> rev to ep }
                        .distinctUntilChanged()
                        .conflate()
                        .map {
                            refreshDetailSheet(entryId, target.previousEntryId)
                            _loadedState.value
                        }
                }
            }
            .flowOn(computationDispatcher)
    }

    private suspend fun refreshDetailSheet(entryId: String, previousEntryId: String?) {
        val tiers = catalog.loadGlobalTiersFast()
        val loaded = runSuspendCatching {
            catalog.loadEntryDetail(
                entryId = entryId,
                previousEntryId = previousEntryId,
                globalTiers = tiers,
            )
        }
            .getOrNull()
        if (loaded != null) {
            val parsed =
                withContext(computationDispatcher) {
                    parseCatalogDetailMetadata(loaded.entry, loaded.artistLibraryAlbums)
                }
            _loadedState.value = CatalogDetailLoadedState(detail = loaded, parsedMetadata = parsed)
        } else if (_loadedState.value.detail?.entry?.id != entryId) {
            _loadedState.value = CatalogDetailLoadedState()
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
            extractAlbumTracks(entry.metadataJson)
        } else {
            emptyList()
        }
    return CatalogDetailParsedMetadata(
        entryId = entry.id,
        kind = entry.kind,
        metadataJson = entry.metadataJson,
        identifiers = entry.identifiers,
        artistLibraryTitleKeys = inLibKeys,
        genres = extractMetadataGenres(entry.metadataJson),
        tracks = tracks,
        externalDiscography = externalDiscog,
        wikiUrl = entry.resolveWikipediaUrl(),
    )
}

internal fun CatalogDetailParsedMetadata.matches(
    entry: CatalogEntryItem,
    artistLibraryAlbums: List<ArtistLibraryAlbum>,
): Boolean {
    if (entryId != entry.id || kind != entry.kind || metadataJson != entry.metadataJson) {
        return false
    }
    if (identifiers != entry.identifiers) return false
    if (entry.kind != EntryKind.ARTIST) return true
    return artistLibraryTitleKeys == buildOwnedDiscographyKeys(artistLibraryAlbums)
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

internal fun buildCatalogDetailModel(entryId: String, state: ModalUiState): CatalogDetailModel? {
    val catalog = state.catalog
    val loadedDetail = state.catalogDetail?.takeIf { it.entry.id == entryId }
    val entry = loadedDetail?.entry ?: resolveCatalogEntryById(entryId, state) ?: return null
    val appearances = loadedDetail?.appearances.orEmpty()
    val artistAlbums = loadedDetail?.artistLibraryAlbums.orEmpty()
    val parsedMeta =
        state.catalogDetailParsedMetadata?.takeIf { it.matches(entry, artistAlbums) }
            ?: parseCatalogDetailMetadata(entry, artistAlbums)
    val isStarred = loadedDetail?.isStarred ?: (entry.id in catalog.starredEntryIds)
    val isInWantQueue = loadedDetail?.isInWantQueue ?: (entry.id in catalog.wantEntryIds)
    val appearanceIds = appearances.mapTo(HashSet()) { it.collectionId }
    val addableManualLists =
        catalog.lists.filter { list ->
            isEditableManualUserList(list) &&
                list.collectionId != STARRED_COLLECTION_ID &&
                list.collectionId !in appearanceIds
        }
    val loadedDetailLogs = state.catalogDetailLogs?.takeIf { it.entryId == entry.id }
    val diaryLogs =
        loadedDetailLogs?.logs ?: catalog.recentDiaryEntries.filter { it.entryId == entry.id }
    val isLoadingDiaryLogs =
        loadedDetailLogs == null &&
            (entry.kind == EntryKind.SONG || catalog.totalDiaryCount > 0) &&
            state.catalogDetailStack.lastOrNull() == entry.id
    return CatalogDetailModel(
        entry = entry,
        appearances = appearances,
        primaryAppearance = pickPrimaryAppearance(appearances),
        matchingArtistId = loadedDetail?.matchingArtistId,
        diaryLogs = diaryLogs,
        diaryLogsTotalCount = loadedDetailLogs?.totalCount ?: diaryLogs.size,
        hasMoreDiaryLogs = loadedDetailLogs?.hasMore == true,
        isLoadingDiaryLogs = isLoadingDiaryLogs,
        genres = parsedMeta.genres,
        tracks = parsedMeta.tracks,
        wikiUrl = parsedMeta.wikiUrl,
        artistLibraryAlbums = artistAlbums,
        artistExternalDiscography = parsedMeta.externalDiscography,
        isStarred = isStarred,
        isInWantQueue = isInWantQueue,
        isSubscribedFeed = entry.id in state.subscribedFeedIds,
        addableManualLists = addableManualLists,
    )
}

private fun pickPrimaryAppearance(
    appearances: List<CatalogListAppearance>
): CatalogListAppearance? =
    appearances.firstOrNull { it.rank != null }
        ?: appearances.firstOrNull { it.totalCount >= 1 }
        ?: appearances.firstOrNull()

internal fun resolveCatalogEntryById(entryId: String, state: ModalUiState): CatalogEntryItem? =
    state.catalogDetail?.entry?.takeIf { it.id == entryId }
        ?: state.activeCollection.entries.firstOrNull { it.entry.id == entryId }?.entry
        ?: state.activeWantQueue.entries.firstOrNull { it.entry.id == entryId }?.entry
        ?: state.starredCollection.entries.firstOrNull { it.entry.id == entryId }?.entry
        ?: state.catalog.wantToReadPreview.firstOrNull { it.entry.id == entryId }?.entry
        ?: state.searchCatalogMatches.firstOrNull { it.entry.id == entryId }?.entry
        ?: state.browseCatalogMatches.firstOrNull { it.entry.id == entryId }?.entry
        ?: (state.catalog.recentDiaryEntries + state.diaryEntries)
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
