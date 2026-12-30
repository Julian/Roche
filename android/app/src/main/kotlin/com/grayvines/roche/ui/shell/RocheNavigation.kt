package com.grayvines.roche.ui.shell

import androidx.navigation3.runtime.NavKey
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.ui.boards.BoardStreamFilter
import com.grayvines.roche.ui.boards.BoardsFeatureState
import com.grayvines.roche.ui.feeds.FeedsFilterState
import com.grayvines.roche.ui.search.SearchFeatureState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable

@Serializable
sealed interface RocheNavKey : NavKey {
    @Serializable data class Tab(val tab: AppTab) : RocheNavKey

    @Serializable
    data class ScopedInbox(
        val feedId: String?,
        val tag: String?,
    ) : RocheNavKey

    @Serializable data class SettingsPage(val page: SettingsNavKey) : RocheNavKey

    @Serializable data object Search : RocheNavKey

    @Serializable
    data class Reader(
        val entryId: String,
        val exactEdition: Boolean = false,
        val requestedEntryId: String = entryId,
    ) : RocheNavKey

    @Serializable data class BoardReader(val boardId: String, val externalId: String) : RocheNavKey

    @Serializable data class CatalogDetail(val entryId: String) : RocheNavKey

    @Serializable data class FullscreenPlayer(val entryId: String) : RocheNavKey
}

@Serializable
sealed interface SettingsNavKey {
    @Serializable data object Server : SettingsNavKey

    @Serializable data object Appearance : SettingsNavKey

    @Serializable data object Navigation : SettingsNavKey

    @Serializable data object Cast : SettingsNavKey

    @Serializable data object Data : SettingsNavKey
}

internal val List<RocheNavKey>.scopedInboxKey: RocheNavKey.ScopedInbox?
    get() = filterIsInstance<RocheNavKey.ScopedInbox>().lastOrNull()

internal val List<RocheNavKey>.selectedFeedId: String?
    get() = scopedInboxKey?.feedId

internal val List<RocheNavKey>.topScopedFeedId: String?
    get() = (lastOrNull() as? RocheNavKey.ScopedInbox)?.feedId

internal val List<RocheNavKey>.selectedTag: String?
    get() = scopedInboxKey?.tag

internal val List<RocheNavKey>.scopeOriginTab: AppTab?
    get() {
        val scopedIdx = indexOfLast { it is RocheNavKey.ScopedInbox }
        if (scopedIdx < 0) return null
        return subList(0, scopedIdx).filterIsInstance<RocheNavKey.Tab>().lastOrNull()?.tab
            ?: AppTab.HOME
    }

internal val List<RocheNavKey>.activeSettingsSubpage: SettingsNavKey?
    get() = filterIsInstance<RocheNavKey.SettingsPage>().lastOrNull()?.page

internal val List<RocheNavKey>.activeTab: AppTab
    get() =
        when {
            scopedInboxKey != null -> AppTab.INBOX
            activeSettingsSubpage != null -> AppTab.SETTINGS
            else -> filterIsInstance<RocheNavKey.Tab>().lastOrNull()?.tab ?: AppTab.HOME
        }

internal val List<RocheNavKey>.isSearchOpen: Boolean
    get() = any { it is RocheNavKey.Search }

internal val List<RocheNavKey>.selectedReaderEntryId: String?
    get() = filterIsInstance<RocheNavKey.Reader>().lastOrNull()?.entryId

internal val List<RocheNavKey>.selectedReaderRequestedEntryId: String?
    get() = filterIsInstance<RocheNavKey.Reader>().lastOrNull()?.requestedEntryId

internal val List<RocheNavKey>.selectedReaderExactEdition: Boolean
    get() = filterIsInstance<RocheNavKey.Reader>().lastOrNull()?.exactEdition == true

internal val List<RocheNavKey>.keyBelowTopReader: RocheNavKey?
    get() {
        val topIdx = indexOfLast { it is RocheNavKey.Reader }
        return if (topIdx > 0) this[topIdx - 1] else null
    }

internal val List<RocheNavKey>.previousReaderEntryId: String?
    get() = (keyBelowTopReader as? RocheNavKey.Reader)?.entryId

internal val List<RocheNavKey>.previousBoardReaderId: String?
    get() = (keyBelowTopReader as? RocheNavKey.BoardReader)?.boardId

internal val List<RocheNavKey>.catalogDetailBelowTopReaderId: String?
    get() = (keyBelowTopReader as? RocheNavKey.CatalogDetail)?.entryId

internal val List<RocheNavKey>.selectedBoardReader: RocheNavKey.BoardReader?
    get() = filterIsInstance<RocheNavKey.BoardReader>().lastOrNull()

internal val List<RocheNavKey>.catalogDetailStack: List<String>
    get() = filterIsInstance<RocheNavKey.CatalogDetail>().map { it.entryId }

internal val List<RocheNavKey>.selectedCatalogDetailEntryId: String?
    get() = filterIsInstance<RocheNavKey.CatalogDetail>().lastOrNull()?.entryId

internal val List<RocheNavKey>.isPlayerFullscreenOpen: Boolean
    get() = any { it is RocheNavKey.FullscreenPlayer }

internal fun normalizeRocheBackStack(raw: List<RocheNavKey>): List<RocheNavKey> {
    val home = RocheNavKey.Tab(AppTab.HOME)
    val seen = LinkedHashSet<RocheNavKey>(raw.size + 1)
    seen.add(home)
    raw.forEach { key ->
        if (key != home) {
            seen.add(key)
        }
    }
    return seen.toList()
}

internal fun tabBaseBackStack(tab: AppTab): List<RocheNavKey> =
    if (tab == AppTab.HOME) {
        listOf(RocheNavKey.Tab(AppTab.HOME))
    } else {
        listOf(RocheNavKey.Tab(AppTab.HOME), RocheNavKey.Tab(tab))
    }

internal fun resolveNextScopeOrigin(stack: List<RocheNavKey>, hasNewScope: Boolean): AppTab? =
    when {
        !hasNewScope -> null
        stack.scopedInboxKey != null -> stack.scopeOriginTab ?: AppTab.INBOX
        else -> stack.activeTab
    }

internal fun buildScopedInboxBackStack(
    current: List<RocheNavKey>,
    feedId: String?,
    tag: String?,
): List<RocheNavKey> {
    val hasScope = feedId != null || tag != null
    if (!hasScope) return tabBaseBackStack(AppTab.INBOX)
    val origin = resolveNextScopeOrigin(current, hasNewScope = true) ?: AppTab.INBOX
    return tabBaseBackStack(origin) + RocheNavKey.ScopedInbox(feedId = feedId, tag = tag)
}

internal fun popActionForTopKey(topKey: RocheNavKey): MainAction? =
    when (topKey) {
        is RocheNavKey.FullscreenPlayer -> MainAction.CloseFullscreenPlayer
        is RocheNavKey.CatalogDetail -> MainAction.PopCatalogDetail
        is RocheNavKey.BoardReader -> MainAction.CloseBoardReader
        is RocheNavKey.Reader -> MainAction.CloseReader
        RocheNavKey.Search -> MainAction.CloseSearch
        is RocheNavKey.SettingsPage -> MainAction.CloseSettingsSubpage
        is RocheNavKey.ScopedInbox -> MainAction.NavigateBackFromScope
        is RocheNavKey.Tab ->
            if (topKey.tab != AppTab.HOME) {
                MainAction.SelectTab(AppTab.HOME)
            } else {
                null
            }
    }

internal class RocheNavController(
    initialBackStack: List<RocheNavKey> = listOf(RocheNavKey.Tab(AppTab.HOME))
) {
    private val _backStack = MutableStateFlow(normalizeRocheBackStack(initialBackStack))
    internal val backStack: StateFlow<List<RocheNavKey>> = _backStack.asStateFlow()

    internal fun current(): List<RocheNavKey> = _backStack.value

    internal fun selectTab(tab: AppTab) {
        _backStack.value = tabBaseBackStack(tab)
    }

    internal fun openSettingsSubpage(page: SettingsNavKey) {
        _backStack.value = tabBaseBackStack(AppTab.SETTINGS) + RocheNavKey.SettingsPage(page)
    }

    internal fun closeSettingsSubpage() {
        _backStack.update { current ->
            val withoutPage = current.filterNot { it is RocheNavKey.SettingsPage }
            normalizeRocheBackStack(withoutPage)
        }
    }

    internal fun resetSettingsToHub() {
        _backStack.update { current ->
            if (current.activeSettingsSubpage != null) {
                normalizeRocheBackStack(current.filterNot { it is RocheNavKey.SettingsPage })
            } else {
                current
            }
        }
    }

    internal fun filterByTag(tagName: String?) {
        _backStack.update { current ->
            buildScopedInboxBackStack(current = current, feedId = null, tag = tagName)
        }
    }

    internal fun filterByFeed(feedId: String?) {
        _backStack.update { current ->
            buildScopedInboxBackStack(current = current, feedId = feedId, tag = null)
        }
    }

    internal fun navigateBackFromScope() {
        _backStack.update { current ->
            tabBaseBackStack(current.scopeOriginTab ?: AppTab.HOME)
        }
    }

    internal fun clearDeletedFeedScope(feedId: String) {
        _backStack.update { current ->
            if (current.selectedFeedId == feedId) {
                normalizeRocheBackStack(
                    current.filterNot { it is RocheNavKey.ScopedInbox && it.feedId == feedId }
                )
            } else {
                current
            }
        }
    }

    internal fun openSearch() {
        _backStack.update { current ->
            val base = current.filterNot { it.isOverlayKey() }
            normalizeRocheBackStack(base + RocheNavKey.Search)
        }
    }

    internal fun closeSearch() {
        _backStack.update { current ->
            normalizeRocheBackStack(current.filterNot { it is RocheNavKey.Search })
        }
    }

    internal fun openReader(
        entryId: String,
        exactEdition: Boolean = false,
        requestedEntryId: String = entryId,
        push: Boolean = false,
    ) {
        _backStack.update { current ->
            val target = RocheNavKey.Reader(entryId, exactEdition, requestedEntryId)
            val next =
                if (!push) {
                    val stripped = current.filterNot { key ->
                        key is RocheNavKey.Reader ||
                            key is RocheNavKey.BoardReader ||
                            key is RocheNavKey.FullscreenPlayer
                    }
                    stripped + target
                } else {
                    pushReaderOntoStack(current, target)
                }
            normalizeRocheBackStack(next)
        }
    }

    internal fun redirectReaderToCanonicalEdition(
        requestedEntryId: String,
        resolvedEntryId: String,
    ): Boolean {
        var redirected = false
        _backStack.update { current ->
            val topReaderIdx = current.indexOfLast { it is RocheNavKey.Reader }
            val topReader = current.getOrNull(topReaderIdx) as? RocheNavKey.Reader
            if (
                topReader != null &&
                    topReader.entryId == requestedEntryId &&
                    !topReader.exactEdition
            ) {
                redirected = true
                val replacement =
                    RocheNavKey.Reader(
                        entryId = resolvedEntryId,
                        exactEdition = false,
                        requestedEntryId = topReader.requestedEntryId,
                    )
                val updated = ArrayList<RocheNavKey>(current.size)
                current.forEachIndexed { idx, key ->
                    when {
                        idx == topReaderIdx -> updated.add(replacement)
                        key is RocheNavKey.Reader && key.entryId == resolvedEntryId -> Unit
                        else -> updated.add(key)
                    }
                }
                normalizeRocheBackStack(updated)
            } else {
                current
            }
        }
        return redirected
    }

    internal fun closeReader() {
        _backStack.update { current ->
            val topIdx = current.indexOfLast { it is RocheNavKey.Reader }
            if (topIdx < 0) {
                current
            } else {
                val popped = current.toMutableList().apply { removeAt(topIdx) }
                normalizeRocheBackStack(popped)
            }
        }
    }

    internal fun closeAllReaders() {
        _backStack.update { current ->
            normalizeRocheBackStack(current.filterNot { it is RocheNavKey.Reader })
        }
    }

    internal fun closeReaderIfMatches(entryId: String) {
        _backStack.update { current ->
            if (current.selectedReaderEntryId == entryId) {
                val topIdx = current.indexOfLast {
                    it is RocheNavKey.Reader && it.entryId == entryId
                }
                if (topIdx >= 0) {
                    val popped = current.toMutableList().apply { removeAt(topIdx) }
                    normalizeRocheBackStack(popped)
                } else {
                    current
                }
            } else {
                current
            }
        }
    }

    internal fun openBoardReader(boardId: String, externalId: String) {
        _backStack.update { current ->
            val stripped = current.filterNot {
                it is RocheNavKey.Reader ||
                    it is RocheNavKey.BoardReader ||
                    it is RocheNavKey.FullscreenPlayer
            }
            normalizeRocheBackStack(stripped + RocheNavKey.BoardReader(boardId, externalId))
        }
    }

    internal fun closeBoardReader() {
        _backStack.update { current ->
            normalizeRocheBackStack(current.filterNot { it is RocheNavKey.BoardReader })
        }
    }

    internal fun closeBoardReaderIfMatches(boardId: String) {
        _backStack.update { current ->
            if (current.selectedBoardReader?.boardId == boardId) {
                normalizeRocheBackStack(current.filterNot { it is RocheNavKey.BoardReader })
            } else {
                current
            }
        }
    }

    internal fun openCatalogDetail(entryId: String) {
        val cleanId = entryId.trim()
        if (cleanId.isEmpty()) return
        _backStack.update { current ->
            normalizeRocheBackStack(pushCatalogDetailOntoStack(current, cleanId))
        }
    }

    internal fun popCatalogDetail() {
        _backStack.update { current ->
            val topIdx = current.indexOfLast { it is RocheNavKey.CatalogDetail }
            if (topIdx < 0) {
                current
            } else {
                val popped = current.toMutableList().apply { removeAt(topIdx) }
                normalizeRocheBackStack(popped)
            }
        }
    }

    internal fun popCatalogDetailIfMatches(entryId: String) {
        _backStack.update { current ->
            if (current.selectedCatalogDetailEntryId == entryId) {
                val topIdx = current.indexOfLast {
                    it is RocheNavKey.CatalogDetail && it.entryId == entryId
                }
                if (topIdx >= 0) {
                    val popped = current.toMutableList().apply { removeAt(topIdx) }
                    normalizeRocheBackStack(popped)
                } else {
                    current
                }
            } else {
                current
            }
        }
    }

    internal fun redirectCatalogDetailToCanonical(
        requestedEntryId: String,
        canonicalEntryId: String,
    ): Boolean {
        if (requestedEntryId == canonicalEntryId || canonicalEntryId.isBlank()) return false
        var redirected = false
        _backStack.update { current ->
            val topIdx = current.indexOfLast {
                it is RocheNavKey.CatalogDetail && it.entryId == requestedEntryId
            }
            if (topIdx < 0) {
                current
            } else {
                redirected = true
                val replacement = RocheNavKey.CatalogDetail(canonicalEntryId)
                val updated = ArrayList<RocheNavKey>(current.size)
                current.forEachIndexed { idx, key ->
                    when {
                        idx == topIdx -> updated.add(replacement)
                        key is RocheNavKey.CatalogDetail && key.entryId == canonicalEntryId -> Unit
                        else -> updated.add(key)
                    }
                }
                normalizeRocheBackStack(updated)
            }
        }
        return redirected
    }

    internal fun closeCatalogDetail() {
        _backStack.update { current ->
            if (current.none { it is RocheNavKey.CatalogDetail }) {
                current
            } else {
                normalizeRocheBackStack(current.filterNot { it is RocheNavKey.CatalogDetail })
            }
        }
    }

    internal fun openFullscreenPlayer(entryId: String, closeReader: Boolean = false) {
        _backStack.update { current ->
            val stripped = current.filterNot { key ->
                key is RocheNavKey.FullscreenPlayer ||
                    closeReader && (key is RocheNavKey.Reader || key is RocheNavKey.BoardReader)
            }
            normalizeRocheBackStack(stripped + RocheNavKey.FullscreenPlayer(entryId))
        }
    }

    internal fun syncFullscreenPlayerEntry(entryId: String) {
        _backStack.update { current ->
            if (!current.isPlayerFullscreenOpen) {
                current
            } else {
                val updated = current.map { key ->
                    if (key is RocheNavKey.FullscreenPlayer) {
                        RocheNavKey.FullscreenPlayer(entryId)
                    } else {
                        key
                    }
                }
                normalizeRocheBackStack(updated)
            }
        }
    }

    internal fun closeFullscreenPlayer() {
        _backStack.update { current ->
            normalizeRocheBackStack(current.filterNot { it is RocheNavKey.FullscreenPlayer })
        }
    }

    internal fun clearRemovedEntries(
        removedIds: Set<String>,
        clearingActivePlayer: Boolean,
        pruneCatalogDetail: Boolean = false,
    ) {
        if (removedIds.isEmpty() && !clearingActivePlayer) return
        _backStack.update { current ->
            val pruned = current.filterNot { key ->
                key is RocheNavKey.Reader && key.entryId in removedIds ||
                    pruneCatalogDetail &&
                        key is RocheNavKey.CatalogDetail &&
                        key.entryId in removedIds ||
                    clearingActivePlayer && key is RocheNavKey.FullscreenPlayer
            }
            normalizeRocheBackStack(pruned)
        }
    }

    internal fun pruneMissing(
        readerId: String? = null,
        feedId: String? = null,
        boardReaderId: String? = null,
        missingReaderIds: Set<String> = setOfNotNull(readerId),
        missingCatalogDetailIds: Set<String> = emptySet(),
        catalogDetailRedirects: Map<String, String> = emptyMap(),
    ) {
        val spec =
            PruneNavSpec(
                feedId = feedId,
                boardReaderId = boardReaderId,
                missingReaderIds = missingReaderIds,
                missingCatalogDetailIds = missingCatalogDetailIds,
                catalogDetailRedirects = catalogDetailRedirects,
            )
        if (spec.isNoOp) return
        _backStack.update { current ->
            normalizeRocheBackStack(current.mapNotNull { key -> key.reconcileForPrune(spec) })
        }
    }
}

internal data class PruneNavSpec(
    val feedId: String?,
    val boardReaderId: String?,
    val missingReaderIds: Set<String>,
    val missingCatalogDetailIds: Set<String>,
    val catalogDetailRedirects: Map<String, String>,
) {
    val isNoOp: Boolean
        get() =
            missingReaderIds.isEmpty() &&
                missingCatalogDetailIds.isEmpty() &&
                catalogDetailRedirects.isEmpty() &&
                feedId == null &&
                boardReaderId == null
}

internal fun RocheNavKey.reconcileForPrune(spec: PruneNavSpec): RocheNavKey? =
    when (this) {
        is RocheNavKey.Reader -> takeUnless { entryId in spec.missingReaderIds }
        is RocheNavKey.CatalogDetail ->
            when {
                entryId in spec.missingCatalogDetailIds -> null
                entryId in spec.catalogDetailRedirects ->
                    RocheNavKey.CatalogDetail(requireNotNull(spec.catalogDetailRedirects[entryId]))
                else -> this
            }
        is RocheNavKey.ScopedInbox -> takeIf { spec.feedId == null || feedId != spec.feedId }
        is RocheNavKey.BoardReader ->
            takeIf { spec.boardReaderId == null || boardId != spec.boardReaderId }
        else -> this
    }

internal const val MAX_READER_BACK_STACK_DEPTH = 8
internal const val MAX_CATALOG_DETAIL_STACK_DEPTH = 12

internal fun pushCatalogDetailOntoStack(
    current: List<RocheNavKey>,
    entryId: String,
): List<RocheNavKey> {
    val cleanId = entryId.trim()
    if (cleanId.isEmpty()) return current
    val withoutPlayer = current.filterNot { it is RocheNavKey.FullscreenPlayer }
    val target = RocheNavKey.CatalogDetail(cleanId)
    if (withoutPlayer.lastOrNull() == target) return withoutPlayer
    val existingIdx = withoutPlayer.indexOfFirst { it == target }
    if (existingIdx >= 0) {
        return withoutPlayer.subList(0, existingIdx + 1)
    }
    return capStackedCatalogDetails(withoutPlayer + target, MAX_CATALOG_DETAIL_STACK_DEPTH)
}

private fun capStackedCatalogDetails(
    keys: List<RocheNavKey>,
    maxDetails: Int,
): List<RocheNavKey> {
    val detailCount = keys.count { it is RocheNavKey.CatalogDetail }
    if (detailCount <= maxDetails) return keys
    var toDrop = detailCount - maxDetails
    return keys.filter { key ->
        if (key is RocheNavKey.CatalogDetail && toDrop > 0) {
            toDrop--
            false
        } else {
            true
        }
    }
}

internal fun pushReaderOntoStack(
    current: List<RocheNavKey>,
    target: RocheNavKey.Reader,
): List<RocheNavKey> {
    val withoutPlayer = current.filterNot { it is RocheNavKey.FullscreenPlayer }
    val existingIdx = withoutPlayer.indexOfFirst {
        it is RocheNavKey.Reader && it.entryId == target.entryId
    }
    if (existingIdx >= 0) {
        return withoutPlayer.subList(0, existingIdx) + target
    }
    return capStackedReaders(withoutPlayer + target, MAX_READER_BACK_STACK_DEPTH)
}

private fun capStackedReaders(
    keys: List<RocheNavKey>,
    maxReaders: Int,
): List<RocheNavKey> {
    val readerCount = keys.count { it is RocheNavKey.Reader }
    if (readerCount <= maxReaders) return keys
    var toDrop = readerCount - maxReaders
    return keys.filter { key ->
        if (key is RocheNavKey.Reader && toDrop > 0) {
            toDrop--
            false
        } else {
            true
        }
    }
}

internal fun RocheNavKey.isOverlayKey(): Boolean =
    this is RocheNavKey.Search ||
        this is RocheNavKey.Reader ||
        this is RocheNavKey.BoardReader ||
        this is RocheNavKey.CatalogDetail ||
        this is RocheNavKey.FullscreenPlayer

internal data class MissingRestoredSelection(
    val missingReaderIds: Set<String> = emptySet(),
    val missingCatalogDetailIds: Set<String> = emptySet(),
    val catalogDetailRedirects: Map<String, String> = emptyMap(),
    val feedId: String?,
    val boardId: String?,
    val boardReaderId: String?,
) {
    val readerId: String?
        get() = missingReaderIds.firstOrNull()
}

@Serializable
internal data class SavedNavigationUiState(
    val backStack: List<RocheNavKey> = listOf(RocheNavKey.Tab(AppTab.HOME)),
    val activeFilter: InboxFilter = InboxFilter.UNREAD,
    val activeFormatFilter: InboxFormatFilter = InboxFormatFilter.ALL,
    val scopedFeedFilter: InboxFilter? = null,
    val scopedFeedFormatFilter: InboxFormatFilter? = null,
    val feedsFilter: FeedsFilterState = FeedsFilterState(),
    val searchQuery: String = "",
    val selectedCatalogCollectionId: String? = null,
    val selectedBoardId: String? = null,
    val boardStreamFilter: BoardStreamFilter = BoardStreamFilter.ACTIVE,
)

internal fun SavedNavigationUiState.resolveInitialBackStack(): List<RocheNavKey> =
    normalizeRocheBackStack(backStack.filterNot { it is RocheNavKey.FullscreenPlayer })

internal fun toSavedNavigationUiState(
    navBackStack: List<RocheNavKey>,
    local: TransientUiState,
    search: SearchFeatureState = SearchFeatureState(),
    boards: BoardsFeatureState = BoardsFeatureState(),
): SavedNavigationUiState =
    SavedNavigationUiState(
        backStack =
            normalizeRocheBackStack(navBackStack.filterNot { it is RocheNavKey.FullscreenPlayer }),
        activeFilter = local.activeFilter,
        activeFormatFilter = local.activeFormatFilter,
        scopedFeedFilter = local.scopedFeedFilter,
        scopedFeedFormatFilter = local.scopedFeedFormatFilter,
        feedsFilter = local.feedsFilter,
        searchQuery = search.searchQuery,
        selectedCatalogCollectionId = local.selectedCatalogCollectionId,
        selectedBoardId = boards.selectedBoardId,
        boardStreamFilter = boards.streamFilter,
    )

internal fun SavedNavigationUiState.toInitialTransientUiState(
    localNetworkTier: NetworkTier
): TransientUiState =
    TransientUiState(
        activeFilter = activeFilter,
        activeFormatFilter = activeFormatFilter,
        scopedFeedFilter = scopedFeedFilter,
        scopedFeedFormatFilter = scopedFeedFormatFilter,
        feedsFilter = feedsFilter,
        selectedCatalogCollectionId = selectedCatalogCollectionId,
        localNetworkTier = localNetworkTier,
    )
