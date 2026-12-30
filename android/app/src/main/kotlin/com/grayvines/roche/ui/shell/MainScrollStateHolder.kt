package com.grayvines.roche.ui.shell

import android.os.Bundle
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.savedstate.serialization.decodeFromSavedState
import androidx.savedstate.serialization.encodeToSavedState
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.boards.BoardsUiState
import com.grayvines.roche.ui.boards.boardScrollKey
import com.grayvines.roche.ui.feeds.FeedTypeFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

internal const val SEARCH_SCROLL_STATE_KEY = "search"
private const val FEEDS_SCROLL_KEY = "feeds"
private const val FEEDS_GRID_KEY_PREFIX = "feeds:"
private const val QUEUE_SCROLL_KEY = "queue"
private const val QUEUE_GRID_KEY_PREFIX = "queue:"
private const val STARRED_SCROLL_KEY = "starred"
private const val STARRED_GRID_KEY_PREFIX = "starred:"
private const val DIARY_SCROLL_KEY = "diary"
private const val DIARY_GRID_KEY_PREFIX = "diary:"

@Composable
internal fun rememberMainScrollStates(): MainScrollStateHolder =
    rememberSaveable(saver = MainScrollStateHolder.Saver) { MainScrollStateHolder() }

internal fun scopedInboxScrollKey(key: RocheNavKey.ScopedInbox): String =
    when {
        key.feedId != null -> "inbox:feed:${key.feedId}"
        key.tag != null -> "inbox:tag:${key.tag}"
        else -> "inbox:scoped"
    }

internal fun listsDetailScrollKey(
    selectedCatalogCollectionId: String?,
    selectedKind: EntryKind? = null,
): String {
    val base = "lists:${selectedCatalogCollectionId ?: "default"}"
    return if (selectedKind != null) "$base:${selectedKind.wireValue}" else base
}

internal fun listsDetailScrollKey(state: ListsUiState): String {
    val activeKind =
        state.activeCollection
            .takeIf { it.collectionId == state.selectedCatalogCollectionId }
            ?.selectedKind
    return listsDetailScrollKey(state.selectedCatalogCollectionId, activeKind)
}

internal fun feedsGridScrollKey(typeFilter: FeedTypeFilter): String =
    "$FEEDS_GRID_KEY_PREFIX${typeFilter.name}"

internal fun wantQueueGridScrollKey(filterKey: String?): String =
    "$QUEUE_GRID_KEY_PREFIX${filterKey?.trim()?.ifEmpty { "all" } ?: "all"}"

internal fun starredGridScrollKey(filterKey: String?): String =
    "$STARRED_GRID_KEY_PREFIX${filterKey?.trim()?.ifEmpty { "all" } ?: "all"}"

internal fun diaryGridScrollKey(scopeKey: String?): String {
    val clean = scopeKey?.trim().orEmpty()
    return when {
        clean.startsWith(DIARY_GRID_KEY_PREFIX) -> clean
        clean.isNotEmpty() -> "$DIARY_GRID_KEY_PREFIX$clean"
        else -> "${DIARY_GRID_KEY_PREFIX}default"
    }
}

@Serializable
internal data class SavedLazyListPosition(
    val firstVisibleItemIndex: Int = 0,
    val firstVisibleItemScrollOffset: Int = 0,
)

@Serializable
internal data class SavedScrollStateSnapshot(
    val lazyPositions: Map<String, SavedLazyListPosition> = emptyMap(),
    val gridPositions: Map<String, SavedLazyListPosition> = emptyMap(),
    val scrollOffsets: Map<String, Int> = emptyMap(),
)

@Stable
internal class MainScrollStateHolder(
    initialLazyPositions: Map<String, Pair<Int, Int>> = emptyMap(),
    initialGridPositions: Map<String, Pair<Int, Int>> = emptyMap(),
    initialScrollOffsets: Map<String, Int> = emptyMap(),
) {
    internal val lazyStates =
        mutableMapOf<String, LazyListState>().apply {
            initialLazyPositions.forEach { (key, pos) ->
                put(key, LazyListState(pos.first, pos.second))
            }
        }
    internal val lazyGridStates =
        mutableMapOf<String, LazyGridState>().apply {
            initialGridPositions.forEach { (key, pos) ->
                put(key, LazyGridState(pos.first, pos.second))
            }
        }
    internal val scrollStates =
        mutableMapOf<String, ScrollState>().apply {
            initialScrollOffsets.forEach { (key, offset) -> put(key, ScrollState(offset)) }
        }

    fun lazyListState(key: String): LazyListState = lazyStates.getOrPut(key) { LazyListState() }

    fun lazyGridState(key: String): LazyGridState = lazyGridStates.getOrPut(key) { LazyGridState() }

    fun scrollState(key: String): ScrollState = scrollStates.getOrPut(key) { ScrollState(0) }

    suspend fun scrollToTop(
        tab: AppTab,
        shellState: ShellUiState,
        boardsStateProvider: () -> BoardsUiState = { BoardsUiState() },
    ) {
        when (tab) {
            AppTab.HOME -> scrollScrollStateToTopSafely(scrollStates["home"])
            AppTab.INBOX -> scrollInboxToTop(shellState)
            AppTab.QUEUE -> scrollQueueToTop()
            AppTab.STARRED -> scrollStarredToTop()
            AppTab.FEEDS -> scrollFeedsToTop()
            AppTab.BOARDS ->
                scrollLazyListToTopSafely(lazyStates[boardScrollKey(boardsStateProvider())])
            AppTab.OFFLINE -> scrollLazyListToTopSafely(lazyStates["offline"])
            AppTab.LISTS -> scrollListsToTop(shellState.selectedCatalogCollectionId)
            AppTab.DIARY -> scrollDiaryToTop()
            AppTab.SETTINGS -> Unit
        }
    }

    private suspend fun scrollInboxToTop(shellState: ShellUiState) {
        val key =
            "inbox:filter:${shellState.activeFilter.name}:${shellState.activeFormatFilter.name}"
        scrollLazyPairToTop(key)
    }

    private suspend fun scrollQueueToTop() {
        coroutineScope<Unit> {
            launch { scrollLazyListToTopSafely(lazyStates[QUEUE_SCROLL_KEY]) }
            scrollMatchingGridStatesToTop(
                prefix = QUEUE_GRID_KEY_PREFIX,
                legacyKey = QUEUE_SCROLL_KEY,
            )
        }
    }

    private suspend fun scrollStarredToTop() {
        coroutineScope<Unit> {
            launch { scrollLazyListToTopSafely(lazyStates[STARRED_SCROLL_KEY]) }
            scrollMatchingGridStatesToTop(
                prefix = STARRED_GRID_KEY_PREFIX,
                legacyKey = STARRED_SCROLL_KEY,
            )
        }
    }

    private suspend fun scrollFeedsToTop() {
        coroutineScope<Unit> {
            launch { scrollScrollStateToTopSafely(scrollStates[FEEDS_SCROLL_KEY]) }
            scrollMatchingGridStatesToTop(
                prefix = FEEDS_GRID_KEY_PREFIX,
                legacyKey = FEEDS_SCROLL_KEY,
            )
        }
    }

    private suspend fun scrollDiaryToTop() {
        coroutineScope<Unit> {
            launch { scrollLazyListToTopSafely(lazyStates[DIARY_SCROLL_KEY]) }
            scrollMatchingGridStatesToTop(
                prefix = DIARY_GRID_KEY_PREFIX,
                legacyKey = DIARY_SCROLL_KEY,
            )
        }
    }

    private fun CoroutineScope.scrollMatchingGridStatesToTop(
        prefix: String,
        legacyKey: String,
    ) {
        lazyGridStates.entries
            .toList()
            .filter { (key, _) -> key == legacyKey || key.startsWith(prefix) }
            .forEach { (_, state) ->
                if (state.layoutInfo.visibleItemsInfo.isNotEmpty()) {
                    launch { scrollLazyGridToTopSafely(state) }
                } else if (state.isScrolledFromTop()) {
                    state.requestScrollToItem(0)
                }
            }
    }

    private suspend fun scrollListsToTop(selectedCatalogCollectionId: String?) {
        if (selectedCatalogCollectionId == null) {
            scrollScrollStateToTopSafely(scrollStates["lists:overview"])
        } else {
            val baseKey = listsDetailScrollKey(selectedCatalogCollectionId)
            coroutineScope<Unit> {
                launch { scrollLazyListToTopSafely(lazyStates[baseKey]) }
                scrollMatchingGridStatesToTop(
                    prefix = "$baseKey:",
                    legacyKey = baseKey,
                )
            }
        }
    }

    private suspend fun scrollLazyPairToTop(key: String) {
        coroutineScope<Unit> {
            launch { scrollLazyListToTopSafely(lazyStates[key]) }
            launch { scrollLazyGridToTopSafely(lazyGridStates[key]) }
        }
    }

    private suspend fun scrollScrollStateToTopSafely(state: ScrollState?) {
        if (state == null || state.value <= 0) return
        if (state.maxValue != Int.MAX_VALUE) {
            state.animateScrollTo(0)
        }
    }

    private suspend fun scrollLazyListToTopSafely(state: LazyListState?) {
        if (state == null || !state.isScrolledFromTop()) return
        if (state.layoutInfo.visibleItemsInfo.isNotEmpty()) {
            state.animateScrollToItem(0)
        } else {
            state.requestScrollToItem(0)
        }
    }

    private suspend fun scrollLazyGridToTopSafely(state: LazyGridState?) {
        if (state == null || !state.isScrolledFromTop()) return
        if (state.layoutInfo.visibleItemsInfo.isNotEmpty()) {
            state.animateScrollToItem(0)
        } else {
            state.requestScrollToItem(0)
        }
    }

    private fun LazyListState.isScrolledFromTop(): Boolean =
        firstVisibleItemIndex > 0 || firstVisibleItemScrollOffset > 0

    private fun LazyGridState.isScrolledFromTop(): Boolean =
        firstVisibleItemIndex > 0 || firstVisibleItemScrollOffset > 0

    internal fun toSavedSnapshot(): SavedScrollStateSnapshot =
        SavedScrollStateSnapshot(
            lazyPositions =
                lazyStates
                    .filterKeys { key ->
                        key != SEARCH_SCROLL_STATE_KEY &&
                            !key.startsWith("$SEARCH_SCROLL_STATE_KEY:")
                    }
                    .mapValues { (_, state) ->
                        SavedLazyListPosition(
                            firstVisibleItemIndex = state.firstVisibleItemIndex,
                            firstVisibleItemScrollOffset = state.firstVisibleItemScrollOffset,
                        )
                    },
            gridPositions =
                lazyGridStates.mapValues { (_, state) ->
                    SavedLazyListPosition(
                        firstVisibleItemIndex = state.firstVisibleItemIndex,
                        firstVisibleItemScrollOffset = state.firstVisibleItemScrollOffset,
                    )
                },
            scrollOffsets = scrollStates.mapValues { (_, state) -> state.value },
        )

    companion object {
        val Saver: Saver<MainScrollStateHolder, Bundle> =
            Saver(
                save = { holder ->
                    encodeToSavedState(
                        SavedScrollStateSnapshot.serializer(),
                        holder.toSavedSnapshot(),
                    )
                },
                restore = { savedState ->
                    fromSavedSnapshot(
                        decodeFromSavedState(SavedScrollStateSnapshot.serializer(), savedState)
                    )
                },
            )

        internal fun fromSavedSnapshot(snapshot: SavedScrollStateSnapshot): MainScrollStateHolder =
            MainScrollStateHolder(
                initialLazyPositions =
                    snapshot.lazyPositions.mapValues { (_, pos) ->
                        pos.firstVisibleItemIndex to pos.firstVisibleItemScrollOffset
                    },
                initialGridPositions =
                    snapshot.gridPositions.mapValues { (_, pos) ->
                        pos.firstVisibleItemIndex to pos.firstVisibleItemScrollOffset
                    },
                initialScrollOffsets = snapshot.scrollOffsets,
            )
    }
}
