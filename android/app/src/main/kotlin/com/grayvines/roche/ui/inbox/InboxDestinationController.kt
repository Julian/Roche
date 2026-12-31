package com.grayvines.roche.ui.inbox

import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.rocheTrace
import com.grayvines.roche.data.ArchiveRevisionStamp
import com.grayvines.roche.data.BATCH_DISMISS_OLDER_THAN_30_DAYS
import com.grayvines.roche.data.BATCH_DISMISS_OLDER_THAN_7_DAYS
import com.grayvines.roche.data.DEFAULT_INBOX_PAGE_SIZE
import com.grayvines.roche.data.InboxBatchDismissScopeKey
import com.grayvines.roche.data.InboxBatchDismissSummary
import com.grayvines.roche.data.InboxFeedStatsEmission
import com.grayvines.roche.data.InboxInputStamp
import com.grayvines.roche.data.InboxWindowData
import com.grayvines.roche.data.InboxWindowEmission
import com.grayvines.roche.data.InboxWindowQuery
import com.grayvines.roche.data.SLICE_KEY_INBOX
import com.grayvines.roche.data.feeds.YoutubeBackfillCursor
import com.grayvines.roche.data.local.FeedStatsRow
import com.grayvines.roche.data.matchesInboxFilter
import com.grayvines.roche.data.matchesScope
import com.grayvines.roche.data.overlayFeedStats
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.toBatchDismissScopeKey
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.InboxUiState
import com.grayvines.roche.ui.shell.OptimisticEntryTriagePatch
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.TransientUiState
import com.grayvines.roche.ui.shell.applyOptimisticEntryOverlays
import com.grayvines.roche.ui.shell.applyOptimisticEntryOverlaysById
import com.grayvines.roche.ui.shell.filterOfflineDownloadProgress
import com.grayvines.roche.ui.shell.resolveEffectiveInboxFilter
import com.grayvines.roche.ui.shell.resolveEffectiveInboxFormatFilter
import com.grayvines.roche.ui.shell.scopeOriginTab
import com.grayvines.roche.ui.shell.selectedFeedId
import com.grayvines.roche.ui.shell.selectedTag
import com.grayvines.roche.ui.shell.sortInboxEntriesChronologically
import com.grayvines.roche.ui.shell.stateInTrackedDestination
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update

private data class InboxNavScopeKey(
    val selectedTag: String?,
    val selectedFeedId: String?,
    val scopeOriginTab: AppTab?,
)

private data class InboxTransientFlags(
    val filters: InboxFilterSelection,
    val optimisticFavorites: Map<String, Boolean>,
    val optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
    val refreshingFeedIds: Set<String>,
    val isSyncing: Boolean,
    val backfillingFeedId: String?,
    val feedBackfillCursors: Map<String, YoutubeBackfillCursor>,
)

internal data class InboxPaginationKey(
    val filter: InboxFilter,
    val formatFilter: InboxFormatFilter,
    val selectedFeedId: String?,
    val selectedTag: String?,
)

private data class InboxPaginationState(
    val key: InboxPaginationKey? = null,
    val limit: Int = DEFAULT_INBOX_PAGE_SIZE,
    val isLoadingMore: Boolean = false,
)

private data class InboxWindowSnapshot(
    val query: InboxWindowQuery,
    val data: InboxWindowData?,
    val isLoadingMore: Boolean,
    val inputStamp: InboxInputStamp? = null,
) {
    val archiveStamp: ArchiveRevisionStamp
        get() = inputStamp?.toArchiveRevisionStamp() ?: ArchiveRevisionStamp.ZERO
}

private data class InboxBatchSummarySnapshot(
    val scope: InboxBatchDismissScopeKey,
    val summary: InboxBatchDismissSummary? = null,
    val inputStamp: InboxInputStamp? = null,
) {
    fun matchesWindow(
        windowScope: InboxBatchDismissScopeKey,
        windowInputStamp: InboxInputStamp?,
    ): Boolean =
        summary != null &&
            scope == windowScope &&
            inputStamp != null &&
            windowInputStamp != null &&
            inputStamp.isAtLeast(windowInputStamp)
}

private data class InboxDomainSnapshot(
    val window: InboxWindowSnapshot,
    val summary: InboxBatchSummarySnapshot,
    val feedStats: InboxFeedStatsEmission = InboxFeedStatsEmission(),
)

private data class CachedInboxWindowEntry(
    val data: InboxWindowData,
    val inputStamp: InboxInputStamp,
)

private const val MAX_RETAINED_SCOPES = 4

private data class InboxFilterSelection(
    val activeFilter: InboxFilter,
    val activeFormatFilter: InboxFormatFilter,
    val scopedFeedFilter: InboxFilter?,
    val scopedFeedFormatFilter: InboxFormatFilter?,
) {
    fun effectiveFilter(selectedFeedId: String?): InboxFilter =
        resolveEffectiveInboxFilter(activeFilter, scopedFeedFilter, selectedFeedId)

    fun effectiveFormatFilter(selectedFeedId: String?): InboxFormatFilter =
        resolveEffectiveInboxFormatFilter(
            activeFormatFilter,
            scopedFeedFormatFilter,
            selectedFeedId,
        )
}

private data class InboxFilterKey(
    val filter: InboxFilter,
    val formatFilter: InboxFormatFilter,
)

private data class RetainedScopeSnapshot(
    val unscoped: List<InboxEntry>,
    val byFeed: Map<String, List<InboxEntry>>,
    val byTag: Map<String, List<InboxEntry>>,
    val unscopedSummary: InboxBatchDismissSummary?,
    val summaryByTag: Map<String, InboxBatchDismissSummary>,
) {
    fun summaryForScope(feedId: String?, tag: String?): InboxBatchDismissSummary? =
        when {
            feedId != null -> null
            tag != null -> summaryByTag[tag.lowercase(Locale.US)]
            else -> unscopedSummary
        }
}

/**
 * Bounded in-memory cache of the most recently hydrated unscoped and scoped Inbox slices for the
 * active `(filter, formatFilter)` pair. Stores unpatched persisted snapshots and applies active
 * optimistic overlays dynamically on read so predictive-back transitions stay consistent even if
 * optimistic mutations fail or settle in another scope.
 */
private class InboxRetainedScopeCache {
    private var activeFilterKey: InboxFilterKey? = null
    private var unscoped: List<InboxEntry> = emptyList()
    private var fallbackByFeed: Map<String, List<InboxEntry>> = emptyMap()
    private var fallbackByTag: Map<String, List<InboxEntry>> = emptyMap()
    private val scopedByFeed = LinkedHashMap<String, List<InboxEntry>>()
    private val scopedByTag = LinkedHashMap<String, List<InboxEntry>>()
    private var unscopedSummary: InboxBatchDismissSummary? = null
    private val scopedSummaryByTag = LinkedHashMap<String, InboxBatchDismissSummary>()
    private var latestSummaryInputStamp: InboxInputStamp? = null
    private var latestWindowInputStamp: InboxInputStamp? = null
    private val windowByScope = LinkedHashMap<InboxPaginationKey, CachedInboxWindowEntry>()

    @Synchronized
    fun recordWindowData(
        query: InboxWindowQuery,
        data: InboxWindowData,
        inputStamp: InboxInputStamp,
    ) {
        val currentInput = latestWindowInputStamp
        if (currentInput != null && !inputStamp.isAtLeast(currentInput)) {
            return
        }
        if (currentInput != null && inputStamp != currentInput) {
            windowByScope.clear()
        }
        latestWindowInputStamp = inputStamp
        val key = query.toPaginationKey()
        windowByScope.remove(key)
        windowByScope[key] = CachedInboxWindowEntry(data, inputStamp)
        if (windowByScope.size > MAX_RETAINED_SCOPES + 1) {
            val eldest = windowByScope.entries.iterator().next().key
            windowByScope.remove(eldest)
        }
    }

    @Synchronized
    fun lookupCachedEntry(
        query: InboxWindowQuery,
        currentInputStamp: InboxInputStamp?,
    ): CachedInboxWindowEntry? {
        val entry = windowByScope[query.toPaginationKey()] ?: return null
        return entry.takeIf { currentInputStamp == null || it.inputStamp == currentInputStamp }
    }

    fun patchEntries(
        entryIds: Set<String>,
        transform: (InboxEntry) -> InboxEntry,
    ) {
        if (entryIds.isEmpty()) return
        synchronized(this) {
            val activeFilter = activeFilterKey?.filter
            unscoped = patchAndFilterList(unscoped, entryIds, activeFilter, transform)
            fallbackByFeed = patchAndFilterMap(fallbackByFeed, entryIds, activeFilter, transform)
            fallbackByTag = patchAndFilterMap(fallbackByTag, entryIds, activeFilter, transform)
            patchMutableScopeMap(scopedByFeed, entryIds, activeFilter, transform)
            patchMutableScopeMap(scopedByTag, entryIds, activeFilter, transform)
            clearCachedSummariesAndWindows()
        }
    }

    fun removeEntries(entryIds: Set<String>) {
        if (entryIds.isEmpty()) return
        synchronized(this) {
            unscoped = unscoped.filterNot { it.id in entryIds }
            fallbackByFeed = fallbackByFeed.mapValues { (_, list) ->
                list.filterNot { it.id in entryIds }
            }
            fallbackByTag = fallbackByTag.mapValues { (_, list) ->
                list.filterNot { it.id in entryIds }
            }
            for (key in scopedByFeed.keys.toList()) {
                scopedByFeed[key] = scopedByFeed.getValue(key).filterNot { it.id in entryIds }
            }
            for (key in scopedByTag.keys.toList()) {
                scopedByTag[key] = scopedByTag.getValue(key).filterNot { it.id in entryIds }
            }
            clearCachedSummariesAndWindows()
        }
    }

    private fun clearCachedSummariesAndWindows() {
        unscopedSummary = null
        scopedSummaryByTag.clear()
        latestSummaryInputStamp = null
        windowByScope.clear()
        latestWindowInputStamp = null
    }

    private fun patchAndFilterList(
        entries: List<InboxEntry>,
        entryIds: Set<String>,
        filter: InboxFilter?,
        transform: (InboxEntry) -> InboxEntry,
    ): List<InboxEntry> {
        if (entries.none { it.id in entryIds }) return entries
        val patched = entries.map { if (it.id in entryIds) transform(it) else it }
        return if (filter != null) patched.filter { matchesInboxFilter(it, filter) } else patched
    }

    private fun patchAndFilterMap(
        source: Map<String, List<InboxEntry>>,
        entryIds: Set<String>,
        filter: InboxFilter?,
        transform: (InboxEntry) -> InboxEntry,
    ): Map<String, List<InboxEntry>> = source.mapValues { (_, list) ->
        patchAndFilterList(list, entryIds, filter, transform)
    }

    private fun patchMutableScopeMap(
        target: LinkedHashMap<String, List<InboxEntry>>,
        entryIds: Set<String>,
        filter: InboxFilter?,
        transform: (InboxEntry) -> InboxEntry,
    ) {
        for (key in target.keys.toList()) {
            target[key] = patchAndFilterList(target.getValue(key), entryIds, filter, transform)
        }
    }

    @Synchronized
    fun recordRawAndSnapshot(
        window: InboxWindowSnapshot,
        rawVisible: List<InboxEntry>,
        rawSummary: InboxBatchDismissSummary?,
        effectiveVisible: List<InboxEntry>,
        effectiveSummary: InboxBatchDismissSummary?,
        audioQueueEntryIds: List<String>,
        optimisticFavorites: Map<String, Boolean>,
        optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
        lookupRecentEntry: (String) -> InboxEntry?,
    ): RetainedScopeSnapshot {
        val query = window.query
        resetIfFilterChanged(InboxFilterKey(query.filter, query.formatFilter))
        resetSummariesIfStampAdvanced(window.inputStamp)
        recordRawScope(query, rawVisible, rawSummary)
        return buildRetainedSnapshot(
            query = query,
            effectiveVisible = effectiveVisible,
            effectiveSummary = effectiveSummary,
            audioQueueEntryIds = audioQueueEntryIds,
            optimisticFavorites = optimisticFavorites,
            optimisticArchives = optimisticArchives,
            lookupRecentEntry = lookupRecentEntry,
        )
    }

    private fun resetIfFilterChanged(filterKey: InboxFilterKey) {
        if (activeFilterKey == filterKey) return
        activeFilterKey = filterKey
        unscoped = emptyList()
        fallbackByFeed = emptyMap()
        fallbackByTag = emptyMap()
        scopedByFeed.clear()
        scopedByTag.clear()
        unscopedSummary = null
        scopedSummaryByTag.clear()
        latestSummaryInputStamp = null
    }

    private fun resetSummariesIfStampAdvanced(inputStamp: InboxInputStamp?) {
        if (inputStamp == null) return
        val current = latestSummaryInputStamp
        if (current != null && !inputStamp.isAtLeast(current)) return
        if (current != null && inputStamp != current) {
            unscopedSummary = null
            scopedSummaryByTag.clear()
        }
        latestSummaryInputStamp = inputStamp
    }

    private fun recordRawScope(
        query: InboxWindowQuery,
        rawVisible: List<InboxEntry>,
        rawSummary: InboxBatchDismissSummary?,
    ) {
        when {
            query.selectedTag != null -> {
                val normalizedTag = query.selectedTag.lowercase(Locale.US)
                putBounded(scopedByTag, normalizedTag, rawVisible)
                if (rawSummary != null) {
                    putBounded(scopedSummaryByTag, normalizedTag, rawSummary)
                }
            }
            query.selectedFeedId != null -> {
                putBounded(scopedByFeed, query.selectedFeedId, rawVisible)
            }
            else -> {
                unscoped = rawVisible
                if (rawSummary != null) {
                    unscopedSummary = rawSummary
                }
                val buckets = buildInboxScopeBuckets(rawVisible, query.filter, query.formatFilter)
                fallbackByFeed = buckets.entriesByFeedId
                fallbackByTag = buckets.entriesByTag
            }
        }
    }

    private fun buildRetainedSnapshot(
        query: InboxWindowQuery,
        effectiveVisible: List<InboxEntry>,
        effectiveSummary: InboxBatchDismissSummary?,
        audioQueueEntryIds: List<String>,
        optimisticFavorites: Map<String, Boolean>,
        optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
        lookupRecentEntry: (String) -> InboxEntry?,
    ): RetainedScopeSnapshot {
        val normalizedSelectedTag = query.selectedTag?.lowercase(Locale.US)
        val isUnscoped = query.selectedFeedId == null && normalizedSelectedTag == null
        val unscopedQuery = query.copy(selectedFeedId = null, selectedTag = null)
        val (unscopedEntries, byFeed, byTag) =
            resolveRetainedEntryBuckets(
                query = query,
                unscopedQuery = unscopedQuery,
                normalizedSelectedTag = normalizedSelectedTag,
                isUnscoped = isUnscoped,
                effectiveVisible = effectiveVisible,
                optimisticFavorites = optimisticFavorites,
                optimisticArchives = optimisticArchives,
                lookupRecentEntry = lookupRecentEntry,
            )
        return RetainedScopeSnapshot(
            unscoped = unscopedEntries,
            byFeed = byFeed,
            byTag = byTag,
            unscopedSummary =
                resolveRetainedUnscopedSummary(
                    isUnscoped,
                    effectiveSummary,
                    unscopedQuery,
                    audioQueueEntryIds,
                    optimisticFavorites,
                    optimisticArchives,
                    lookupRecentEntry,
                ),
            summaryByTag =
                resolveRetainedTagSummaries(
                    normalizedSelectedTag,
                    query,
                    effectiveSummary,
                    audioQueueEntryIds,
                    optimisticFavorites,
                    optimisticArchives,
                    lookupRecentEntry,
                ),
        )
    }

    private fun resolveRetainedEntryBuckets(
        query: InboxWindowQuery,
        unscopedQuery: InboxWindowQuery,
        normalizedSelectedTag: String?,
        isUnscoped: Boolean,
        effectiveVisible: List<InboxEntry>,
        optimisticFavorites: Map<String, Boolean>,
        optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
        lookupRecentEntry: (String) -> InboxEntry?,
    ): Triple<List<InboxEntry>, Map<String, List<InboxEntry>>, Map<String, List<InboxEntry>>> {
        val mergedByFeed =
            if (scopedByFeed.isEmpty()) fallbackByFeed else fallbackByFeed + scopedByFeed
        val mergedByTag = if (scopedByTag.isEmpty()) fallbackByTag else fallbackByTag + scopedByTag
        val unscopedEntries =
            if (isUnscoped) {
                effectiveVisible
            } else {
                overlayRetainedEntries(
                    unscoped,
                    unscopedQuery,
                    optimisticFavorites,
                    optimisticArchives,
                    lookupRecentEntry,
                )
            }
        val byFeed =
            overlayRetainedMap(
                source = mergedByFeed,
                activeKey = query.selectedFeedId,
                effectiveVisible = effectiveVisible,
                scopeQueryForKey = { query.copy(selectedFeedId = it, selectedTag = null) },
                optimisticFavorites = optimisticFavorites,
                optimisticArchives = optimisticArchives,
                lookupRecentEntry = lookupRecentEntry,
            )
        val byTag =
            overlayRetainedMap(
                source = mergedByTag,
                activeKey = normalizedSelectedTag,
                effectiveVisible = effectiveVisible,
                scopeQueryForKey = { query.copy(selectedFeedId = null, selectedTag = it) },
                optimisticFavorites = optimisticFavorites,
                optimisticArchives = optimisticArchives,
                lookupRecentEntry = lookupRecentEntry,
            )
        return Triple(unscopedEntries, byFeed, byTag)
    }

    private fun resolveRetainedUnscopedSummary(
        isUnscoped: Boolean,
        effectiveSummary: InboxBatchDismissSummary?,
        unscopedQuery: InboxWindowQuery,
        audioQueueEntryIds: List<String>,
        optimisticFavorites: Map<String, Boolean>,
        optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
        lookupRecentEntry: (String) -> InboxEntry?,
    ): InboxBatchDismissSummary? =
        if (isUnscoped) {
            effectiveSummary
        } else {
            unscopedSummary?.let { rawUnscoped ->
                adjustBatchDismissSummaryForOptimisticState(
                    base = rawUnscoped,
                    query = unscopedQuery,
                    loadedEntriesById = unscoped.associateBy { it.id },
                    hasMore = true,
                    audioQueueEntryIds = audioQueueEntryIds,
                    optimisticFavorites = optimisticFavorites,
                    optimisticArchives = optimisticArchives,
                    lookupRecentEntry = lookupRecentEntry,
                )
            }
        }

    private fun resolveRetainedTagSummaries(
        normalizedSelectedTag: String?,
        query: InboxWindowQuery,
        effectiveSummary: InboxBatchDismissSummary?,
        audioQueueEntryIds: List<String>,
        optimisticFavorites: Map<String, Boolean>,
        optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
        lookupRecentEntry: (String) -> InboxEntry?,
    ): Map<String, InboxBatchDismissSummary> {
        val result = LinkedHashMap<String, InboxBatchDismissSummary>(scopedSummaryByTag.size + 1)
        for ((tagKey, rawTagSummary) in scopedSummaryByTag) {
            if (tagKey == normalizedSelectedTag) continue
            result[tagKey] =
                adjustBatchDismissSummaryForOptimisticState(
                    base = rawTagSummary,
                    query = query.copy(selectedFeedId = null, selectedTag = tagKey),
                    loadedEntriesById = scopedByTag[tagKey].orEmpty().associateBy { it.id },
                    hasMore = true,
                    audioQueueEntryIds = audioQueueEntryIds,
                    optimisticFavorites = optimisticFavorites,
                    optimisticArchives = optimisticArchives,
                    lookupRecentEntry = lookupRecentEntry,
                )
        }
        if (normalizedSelectedTag != null && effectiveSummary != null) {
            result[normalizedSelectedTag] = effectiveSummary
        }
        return result
    }

    private fun overlayRetainedMap(
        source: Map<String, List<InboxEntry>>,
        activeKey: String?,
        effectiveVisible: List<InboxEntry>,
        scopeQueryForKey: (String) -> InboxWindowQuery,
        optimisticFavorites: Map<String, Boolean>,
        optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
        lookupRecentEntry: (String) -> InboxEntry?,
    ): Map<String, List<InboxEntry>> = source.mapValues { (key, entries) ->
        if (key == activeKey) {
            effectiveVisible
        } else {
            overlayRetainedEntries(
                entries = entries,
                scopeQuery = scopeQueryForKey(key),
                optimisticFavorites = optimisticFavorites,
                optimisticArchives = optimisticArchives,
                lookupRecentEntry = lookupRecentEntry,
            )
        }
    }

    private fun overlayRetainedEntries(
        entries: List<InboxEntry>,
        scopeQuery: InboxWindowQuery,
        optimisticFavorites: Map<String, Boolean>,
        optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
        lookupRecentEntry: (String) -> InboxEntry?,
    ): List<InboxEntry> {
        if (optimisticFavorites.isEmpty() && optimisticArchives.isEmpty()) {
            return entries
        }
        val retained =
            applyOptimisticEntryOverlays(entries, optimisticFavorites, optimisticArchives)
                .filter { entry -> matchesInboxFilter(entry, scopeQuery.filter) }
                .toMutableList()
        val inserted =
            appendOptimisticEntriesToRetained(
                retained = retained,
                scopeQuery = scopeQuery,
                optimisticFavorites = optimisticFavorites,
                optimisticArchives = optimisticArchives,
                lookupRecentEntry = lookupRecentEntry,
            )
        return if (inserted) sortInboxEntriesChronologically(retained) else retained
    }

    private fun appendOptimisticEntriesToRetained(
        retained: MutableList<InboxEntry>,
        scopeQuery: InboxWindowQuery,
        optimisticFavorites: Map<String, Boolean>,
        optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
        lookupRecentEntry: (String) -> InboxEntry?,
    ): Boolean {
        val presentIds = retained.mapTo(HashSet(retained.size)) { it.id }
        var inserted = false
        for ((id, patch) in optimisticArchives) {
            val candidate =
                buildRetainedOptimisticCandidate(
                    id = id,
                    patch = patch,
                    presentIds = presentIds,
                    optimisticFavorite = optimisticFavorites[id],
                    scopeQuery = scopeQuery,
                    lookupRecentEntry = lookupRecentEntry,
                )
            if (candidate != null) {
                retained.add(candidate)
                presentIds.add(id)
                inserted = true
            }
        }
        return inserted
    }

    private fun buildRetainedOptimisticCandidate(
        id: String,
        patch: OptimisticEntryTriagePatch,
        presentIds: Set<String>,
        optimisticFavorite: Boolean?,
        scopeQuery: InboxWindowQuery,
        lookupRecentEntry: (String) -> InboxEntry?,
    ): InboxEntry? {
        if (patch.isDeleted || id in presentIds) return null
        val base = patch.persistedBefore ?: lookupRecentEntry(id) ?: return null
        val patched =
            patch.applyTo(base).let { entry ->
                if (optimisticFavorite != null) {
                    entry.copy(isFavorite = optimisticFavorite)
                } else {
                    entry
                }
            }
        val visible =
            isVisibleInQueryScope(patched, scopeQuery) &&
                matchesScope(
                    entry = patched,
                    filter = scopeQuery.filter,
                    selectedTag = scopeQuery.selectedTag,
                    selectedFeedId = scopeQuery.selectedFeedId,
                    formatFilter = scopeQuery.formatFilter,
                )
        return patched.takeIf { visible }
    }

    private fun <V> putBounded(
        target: LinkedHashMap<String, V>,
        key: String,
        value: V,
    ) {
        target.remove(key)
        target[key] = value
        if (target.size > MAX_RETAINED_SCOPES) {
            val eldest = target.entries.iterator().next().key
            target.remove(eldest)
        }
    }
}

/**
 * Destination-scoped state holder for Inbox & ScopedInbox. Runs narrow SQL queries filtered by the
 * active scope, status, and format with windowed pagination instead of pulling 100k historical
 * dismissed entries into memory.
 */
internal class InboxDestinationController(private val env: DestinationUiEnv) {
    private val pagination = MutableStateFlow(InboxPaginationState())
    private val retainedScopes = InboxRetainedScopeCache()

    private val summaryScopeFlow =
        combine(
                env.transientState
                    .map {
                        InboxFilterSelection(
                            activeFilter = it.activeFilter,
                            activeFormatFilter = it.activeFormatFilter,
                            scopedFeedFilter = it.scopedFeedFilter,
                            scopedFeedFormatFilter = it.scopedFeedFormatFilter,
                        )
                    }
                    .distinctUntilChanged(),
                env.navBackStack.map { it.selectedFeedId to it.selectedTag }.distinctUntilChanged(),
            ) { filters, (feedId, tag) ->
                InboxBatchDismissScopeKey(
                    filter = filters.effectiveFilter(feedId),
                    formatFilter = filters.effectiveFormatFilter(feedId),
                    selectedFeedId = feedId,
                    selectedTag = tag,
                )
            }
            .distinctUntilChanged()

    private val queryFlow =
        combine(summaryScopeFlow, pagination) { scope, pag ->
                val key = scope.toPaginationKey()
                val effectiveLimit = if (pag.key == key) pag.limit else DEFAULT_INBOX_PAGE_SIZE
                InboxWindowQuery(
                    filter = scope.filter,
                    formatFilter = scope.formatFilter,
                    selectedFeedId = scope.selectedFeedId,
                    selectedTag = scope.selectedTag,
                    limit = effectiveLimit,
                )
            }
            .distinctUntilChanged()

    private val domainSnapshotFlow: Flow<InboxDomainSnapshot> = flow {
        val settledWindow =
            MutableStateFlow<Pair<InboxBatchDismissScopeKey, InboxInputStamp>?>(null)
        val windowFlow =
            env.domainStreams
                .inboxStamped(queryFlow)
                .map { emission ->
                    retainedScopes.recordWindowData(
                        emission.query,
                        emission.data,
                        emission.inputStamp,
                    )
                    clearLoadingMoreIfLoaded(emission.query, emission.data)
                    settledWindow.value =
                        emission.query.toBatchDismissScopeKey() to emission.inputStamp
                    InboxWindowSnapshot(
                        query = emission.query,
                        data = emission.data,
                        isLoadingMore = false,
                        inputStamp = emission.inputStamp,
                    )
                }
                .onStart { emit(currentWindowSnapshot(env.domainStreams.latestInboxEmission)) }
                .distinctUntilChanged()
        val summaryFlow =
            env.domainStreams
                .inboxBatchDismissSummaryForSettledWindow(settledWindow.filterNotNull())
                .map { emission ->
                    InboxBatchSummarySnapshot(
                        scope = emission.scope,
                        summary = emission.summary,
                        inputStamp = emission.inputStamp,
                    )
                }
                .onStart { emit(currentSummarySnapshot(env.domainStreams.latestInboxEmission)) }
                .distinctUntilChanged()
        val feedStatsFlow =
            env.domainStreams
                .inboxFeedStatsForSettledWindow(settledWindow.filterNotNull())
                .onStart { emit(currentFeedStatsSnapshot(env.domainStreams.latestInboxEmission)) }
                .distinctUntilChanged()
        emitAll(
            combine(windowFlow, summaryFlow, feedStatsFlow, ::InboxDomainSnapshot)
                .distinctUntilChanged()
        )
    }

    private val syncAndOfflineFlow =
        combine(
                env.inboxFeedsFeature.isManualRefreshing,
                combine(
                        env.inboxFeedsFeature.isSyncActive,
                        env.inboxFeedsFeature.syncProgress
                            .map { it.isActive }
                            .distinctUntilChanged(),
                    ) { active, progressActive ->
                        active || progressActive
                    }
                    .distinctUntilChanged(),
                env.inboxFeedsFeature.inFlightOfflineEntryIds,
                pagination.map { it.isLoadingMore }.distinctUntilChanged(),
                env.effectiveShellUnreadCountFlow,
            ) { manual, syncActive, inFlightOffline, loadingMore, unreadCount ->
                InboxFeatureFlags(
                    isManualRefreshing = manual,
                    isSyncActive = syncActive,
                    inFlightOfflineEntryIds = inFlightOffline,
                    isLoadingMore = loadingMore,
                    inboxUnreadCount = unreadCount,
                )
            }
            .distinctUntilChanged()

    private val baseStateFlow: Flow<Pair<InboxUiState, ArchiveRevisionStamp>> =
        combine(
                domainSnapshotFlow,
                env.redactedSettingsForUi,
                env.navBackStack.map { it.toNavScopeKey() }.distinctUntilChanged(),
                env.transientState.map { it.toTransientFlags() }.distinctUntilChanged(),
                syncAndOfflineFlow,
            ) { domain, settings, nav, local, flags ->
                assembleState(domain, settings, nav, local, flags) to domain.window.archiveStamp
            }
            .distinctUntilChanged()

    val state: StateFlow<InboxUiState> =
        combine(
                baseStateFlow,
                env.inboxFeedsFeature.offlineDownloadProgressByEntryId,
            ) { (baseState, stamp), progressByEntryId ->
                val relevantProgress =
                    filterOfflineDownloadProgress(progressByEntryId) { id ->
                        id in baseState.entryById
                    }
                baseState.copy(offlineDownloadProgressByEntryId = relevantProgress) to stamp
            }
            .distinctUntilChanged()
            .stateInTrackedDestination(
                env = env,
                sliceKey = SLICE_KEY_INBOX,
                snapshotNow = {
                    val domain = currentDomainSnapshot()
                    val base =
                        assembleState(
                            domain = domain,
                            settings = env.currentRedactedSettings(),
                            nav = env.navBackStack.value.toNavScopeKey(),
                            local = env.transientState.value.toTransientFlags(),
                            flags =
                                InboxFeatureFlags(
                                    isManualRefreshing =
                                        env.inboxFeedsFeature.isManualRefreshing.value,
                                    isSyncActive =
                                        env.inboxFeedsFeature.isSyncActive.value ||
                                            env.inboxFeedsFeature.syncProgress.value.isActive,
                                    inFlightOfflineEntryIds =
                                        env.inboxFeedsFeature.inFlightOfflineEntryIds.value,
                                    isLoadingMore = pagination.value.isLoadingMore,
                                    inboxUnreadCount = env.effectiveShellUnreadCountFlow.value,
                                ),
                        )
                    base.copy(
                        offlineDownloadProgressByEntryId =
                            filterOfflineDownloadProgress(
                                env.inboxFeedsFeature.offlineDownloadProgressByEntryId.value
                            ) { id ->
                                id in base.entryById
                            }
                    )
                },
                onCommitted = { stamp ->
                    env.domainStreams.recordArchiveSliceCommitted(SLICE_KEY_INBOX, stamp)
                },
            )

    fun loadMore() {
        val current = state.value
        if (!current.hasMore || current.isLoadingMore) return
        val key = currentPaginationKey()
        pagination.update { pag ->
            val baseLimit = if (pag.key == key) pag.limit else DEFAULT_INBOX_PAGE_SIZE
            InboxPaginationState(
                key = key,
                limit = baseLimit + DEFAULT_INBOX_PAGE_SIZE,
                isLoadingMore = true,
            )
        }
    }

    fun resetPagination() {
        pagination.value = InboxPaginationState()
    }

    fun patchRetainedEntry(entryId: String, transform: (InboxEntry) -> InboxEntry) {
        retainedScopes.patchEntries(setOf(entryId), transform)
    }

    fun patchRetainedEntries(entryIds: Set<String>, transform: (InboxEntry) -> InboxEntry) {
        retainedScopes.patchEntries(entryIds, transform)
    }

    fun removeRetainedEntries(entryIds: Set<String>) {
        retainedScopes.removeEntries(entryIds)
    }

    private fun clearLoadingMoreIfLoaded(query: InboxWindowQuery, data: InboxWindowData) {
        val loadedKey = query.toPaginationKey()
        pagination.update { pag ->
            val reachedTarget = !data.hasMore || query.limit >= pag.limit
            if (pag.isLoadingMore && pag.key == loadedKey && reachedTarget) {
                pag.copy(isLoadingMore = false)
            } else {
                pag
            }
        }
    }

    private fun currentPaginationKey(): InboxPaginationKey {
        val local = env.transientState.value
        val nav = env.navBackStack.value
        val feedId = nav.selectedFeedId
        return InboxBatchDismissScopeKey(
                filter = local.effectiveInboxFilter(feedId),
                formatFilter = local.effectiveInboxFormatFilter(feedId),
                selectedFeedId = feedId,
                selectedTag = nav.selectedTag,
            )
            .toPaginationKey()
    }

    private fun currentQuery(): InboxWindowQuery {
        val key = currentPaginationKey()
        val pag = pagination.value
        val effectiveLimit = if (pag.key == key) pag.limit else DEFAULT_INBOX_PAGE_SIZE
        return InboxWindowQuery(
            filter = key.filter,
            formatFilter = key.formatFilter,
            selectedFeedId = key.selectedFeedId,
            selectedTag = key.selectedTag,
            limit = effectiveLimit,
        )
    }

    private fun currentDomainSnapshot(): InboxDomainSnapshot {
        val latest = env.domainStreams.latestInboxEmission
        return InboxDomainSnapshot(
            window = currentWindowSnapshot(latest),
            summary = currentSummarySnapshot(latest),
            feedStats = currentFeedStatsSnapshot(latest),
        )
    }

    private fun currentFeedStatsSnapshot(latest: InboxWindowEmission?): InboxFeedStatsEmission {
        val stamp = latest?.inputStamp ?: return InboxFeedStatsEmission()
        val feedId = currentQuery().selectedFeedId
        return if (feedId != null) {
            env.domainStreams.lookupCachedSingleFeedStats(feedId, stamp.toFeedStatsStamp())
                ?: InboxFeedStatsEmission()
        } else {
            env.domainStreams.lookupCachedFeedAffinityStats(stamp.toFeedAffinityStamp())
                ?: InboxFeedStatsEmission()
        }
    }

    private fun currentWindowSnapshot(latest: InboxWindowEmission?): InboxWindowSnapshot {
        val query = currentQuery()
        if (latest != null && latest.query == query) {
            return InboxWindowSnapshot(
                query = query,
                data = latest.data,
                isLoadingMore = pagination.value.isLoadingMore,
                inputStamp = latest.inputStamp,
            )
        }
        val retainedMatch = retainedScopes.lookupCachedEntry(query, latest?.inputStamp)
        return InboxWindowSnapshot(
            query = query,
            data = retainedMatch?.data,
            isLoadingMore = pagination.value.isLoadingMore,
            inputStamp = retainedMatch?.inputStamp,
        )
    }

    private fun currentSummarySnapshot(latest: InboxWindowEmission?): InboxBatchSummarySnapshot {
        val scope = currentQuery().toBatchDismissScopeKey()
        val latestStamp = latest?.inputStamp
        if (!scope.supportsSummary) {
            return InboxBatchSummarySnapshot(
                scope = scope,
                summary = if (scope.selectedFeedId == null) InboxBatchDismissSummary() else null,
                inputStamp = latestStamp,
            )
        }
        val cached = latestStamp?.let { stamp ->
            env.domainStreams.lookupCachedInboxBatchDismissSummary(scope, stamp)
        }
        return InboxBatchSummarySnapshot(
            scope = scope,
            summary = cached?.summary,
            inputStamp = cached?.inputStamp,
        )
    }

    private fun resolveRawBatchDismissSummary(
        window: InboxWindowSnapshot,
        summary: InboxBatchSummarySnapshot,
    ): InboxBatchDismissSummary? {
        val data = window.data ?: return null
        val scope = window.query.toBatchDismissScopeKey()
        val windowStamp = window.inputStamp
        return when {
            data.isBatchDismissSummaryLoaded -> data.batchDismissSummary
            !scope.supportsSummary ->
                if (scope.selectedFeedId == null) InboxBatchDismissSummary() else null
            summary.matchesWindow(scope, windowStamp) -> summary.summary
            windowStamp != null ->
                env.domainStreams.lookupCachedInboxBatchDismissSummary(scope, windowStamp)?.summary
            else -> null
        }
    }

    private fun assembleState(
        domain: InboxDomainSnapshot,
        settings: Settings,
        nav: InboxNavScopeKey,
        local: InboxTransientFlags,
        flags: InboxFeatureFlags,
    ): InboxUiState =
        rocheTrace("roche.inbox.assembleState") {
            val window = domain.window
            val isSyncing = local.isSyncing || flags.isSyncActive
            val navScope = navScopeFor(nav, local.filters)
            val data = window.data
            if (data == null) {
                InboxStateAssembly.buildLoading(
                    window,
                    navScope,
                    settings,
                    nav,
                    local,
                    flags,
                    isSyncing,
                )
            } else {
                val projection =
                    buildLoadedProjection(
                        window = window,
                        data = data,
                        summary = domain.summary,
                        feedStats = domain.feedStats,
                        navScope = navScope,
                        local = local,
                    )
                InboxStateAssembly.buildLoaded(projection, settings, nav, local, flags)
            }
        }

    private fun buildLoadedProjection(
        window: InboxWindowSnapshot,
        data: InboxWindowData,
        summary: InboxBatchSummarySnapshot,
        feedStats: InboxFeedStatsEmission,
        navScope: InboxBatchDismissScopeKey,
        local: InboxTransientFlags,
    ): LoadedInboxProjection {
        val effectiveVisible =
            resolveEffectiveVisibleEntries(
                data.visibleEntries,
                data.entryById,
                local.optimisticFavorites,
                local.optimisticArchives,
                window.query,
            )
        val effectiveById =
            buildEffectiveEntryMap(
                data.entryById,
                effectiveVisible,
                local.optimisticFavorites,
                local.optimisticArchives,
            )
        val rawSummary = resolveRawBatchDismissSummary(window, summary)
        val effectiveSummary = resolveEffectiveBatchSummary(rawSummary, window, data, local)
        val retained =
            retainedScopes.recordRawAndSnapshot(
                window = window,
                rawVisible = data.visibleEntries,
                rawSummary = rawSummary,
                effectiveVisible = effectiveVisible,
                effectiveSummary = effectiveSummary,
                audioQueueEntryIds = data.audioQueueEntryIds,
                optimisticFavorites = local.optimisticFavorites,
                optimisticArchives = local.optimisticArchives,
                lookupRecentEntry = env.domainStreams.recentEntries::get,
            )
        val windowScope = window.query.toBatchDismissScopeKey()
        val windowMatchesNav = windowScope == navScope
        val isSummaryPending =
            resolveInboxSummaryPending(navScope, windowScope, windowMatchesNav, rawSummary)
        val effectiveFeedStats =
            resolveFeedStatsForInboxWindow(
                window.query.selectedFeedId,
                window.inputStamp,
                feedStats,
            )
        return LoadedInboxProjection(
            window = window,
            data = data,
            feedsWithStats = overlayFeedStats(data.feeds, effectiveFeedStats),
            effectiveVisible = effectiveVisible,
            effectiveById = effectiveById,
            retained = retained,
            isSummaryPending = isSummaryPending,
            windowMatchesNav = windowMatchesNav,
        )
    }

    private fun resolveEffectiveBatchSummary(
        rawSummary: InboxBatchDismissSummary?,
        window: InboxWindowSnapshot,
        data: InboxWindowData,
        local: InboxTransientFlags,
    ): InboxBatchDismissSummary? = rawSummary?.let { base ->
        adjustBatchDismissSummaryForOptimisticState(
            base = base,
            query = window.query,
            loadedEntriesById = data.entryById,
            hasMore = data.hasMore,
            audioQueueEntryIds = data.audioQueueEntryIds,
            optimisticFavorites = local.optimisticFavorites,
            optimisticArchives = local.optimisticArchives,
            lookupRecentEntry = env.domainStreams.recentEntries::get,
        )
    }

    private fun resolveInboxSummaryPending(
        navScope: InboxBatchDismissScopeKey,
        windowScope: InboxBatchDismissScopeKey,
        windowMatchesNav: Boolean,
        rawSummary: InboxBatchDismissSummary?,
    ): Boolean =
        if (windowMatchesNav) {
            navScope.supportsSummary && rawSummary == null
        } else {
            navScope.supportsSummary || windowScope.supportsSummary
        }

    private fun navScopeFor(
        nav: InboxNavScopeKey,
        filters: InboxFilterSelection,
    ): InboxBatchDismissScopeKey =
        InboxBatchDismissScopeKey(
            filter = filters.effectiveFilter(nav.selectedFeedId),
            formatFilter = filters.effectiveFormatFilter(nav.selectedFeedId),
            selectedFeedId = nav.selectedFeedId,
            selectedTag = nav.selectedTag,
        )

    private fun resolveEffectiveVisibleEntries(
        loaded: List<InboxEntry>,
        loadedById: Map<String, InboxEntry>,
        optimisticFavorites: Map<String, Boolean>,
        optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
        query: InboxWindowQuery,
    ): List<InboxEntry> {
        if (optimisticFavorites.isEmpty() && optimisticArchives.isEmpty()) return loaded
        val overlaid = applyOptimisticEntryOverlays(loaded, optimisticFavorites, optimisticArchives)
        val retained =
            overlaid.filter { entry -> matchesInboxFilter(entry, query.filter) }.toMutableList()
        val presentIds = retained.mapTo(HashSet(retained.size)) { it.id }
        appendOptimisticallyStarredEntries(
            retained = retained,
            presentIds = presentIds,
            loadedById = loadedById,
            optimisticFavorites = optimisticFavorites,
            optimisticArchives = optimisticArchives,
            query = query,
        )
        val insertedFromArchives =
            appendOptimisticallyTriagedEntries(
                retained = retained,
                presentIds = presentIds,
                loadedById = loadedById,
                optimisticFavorites = optimisticFavorites,
                optimisticArchives = optimisticArchives,
                query = query,
            )
        return if (insertedFromArchives) sortInboxEntriesChronologically(retained) else retained
    }

    private fun appendOptimisticallyStarredEntries(
        retained: MutableList<InboxEntry>,
        presentIds: MutableSet<String>,
        loadedById: Map<String, InboxEntry>,
        optimisticFavorites: Map<String, Boolean>,
        optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
        query: InboxWindowQuery,
    ) {
        if (query.filter != InboxFilter.STARRED) return
        for ((id, fav) in optimisticFavorites) {
            val archivePatch = optimisticArchives[id]
            val base =
                if (fav && id !in presentIds && archivePatch?.isDeleted != true) {
                    loadedById[id] ?: env.domainStreams.recentEntries.get(id)
                } else {
                    null
                }
            val candidate = base?.let { (archivePatch?.applyTo(it) ?: it).copy(isFavorite = true) }
            if (
                candidate != null &&
                    isVisibleInQueryScope(candidate, query) &&
                    matchesScope(
                        entry = candidate,
                        filter = query.filter,
                        selectedTag = query.selectedTag,
                        selectedFeedId = query.selectedFeedId,
                        formatFilter = query.formatFilter,
                    )
            ) {
                retained.add(0, candidate)
                presentIds.add(id)
            }
        }
    }

    private fun appendOptimisticallyTriagedEntries(
        retained: MutableList<InboxEntry>,
        presentIds: MutableSet<String>,
        loadedById: Map<String, InboxEntry>,
        optimisticFavorites: Map<String, Boolean>,
        optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
        query: InboxWindowQuery,
    ): Boolean {
        var inserted = false
        for ((id, patch) in optimisticArchives) {
            val base =
                if (!patch.isDeleted && id !in presentIds) {
                    loadedById[id] ?: env.domainStreams.recentEntries.get(id)
                } else {
                    null
                }
            val candidate = base?.let { raw ->
                val fav = optimisticFavorites[id]
                patch.applyTo(raw).let { patched ->
                    if (fav != null) patched.copy(isFavorite = fav) else patched
                }
            }
            if (
                candidate != null &&
                    isVisibleInQueryScope(candidate, query) &&
                    matchesScope(
                        entry = candidate,
                        filter = query.filter,
                        selectedTag = query.selectedTag,
                        selectedFeedId = query.selectedFeedId,
                        formatFilter = query.formatFilter,
                    )
            ) {
                retained.add(candidate)
                presentIds.add(id)
                inserted = true
            }
        }
        return inserted
    }

    private fun buildEffectiveEntryMap(
        loadedById: Map<String, InboxEntry>,
        effectiveVisible: List<InboxEntry>,
        optimisticFavorites: Map<String, Boolean>,
        optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
    ): Map<String, InboxEntry> {
        val overlaid =
            applyOptimisticEntryOverlaysById(loadedById, optimisticFavorites, optimisticArchives)
        val map = HashMap<String, InboxEntry>(overlaid.size + effectiveVisible.size)
        map.putAll(overlaid)
        for (entry in effectiveVisible) {
            map[entry.id] = entry
        }
        return map
    }

    private fun List<RocheNavKey>.toNavScopeKey(): InboxNavScopeKey =
        InboxNavScopeKey(selectedTag, selectedFeedId, scopeOriginTab)

    private fun TransientUiState.toTransientFlags(): InboxTransientFlags =
        InboxTransientFlags(
            filters =
                InboxFilterSelection(
                    activeFilter = activeFilter,
                    activeFormatFilter = activeFormatFilter,
                    scopedFeedFilter = scopedFeedFilter,
                    scopedFeedFormatFilter = scopedFeedFormatFilter,
                ),
            optimisticFavorites = optimisticFavorites,
            optimisticArchives = optimisticArchives,
            refreshingFeedIds = refreshingFeedIds,
            isSyncing = isSyncing,
            backfillingFeedId = backfillingFeedId,
            feedBackfillCursors = feedBackfillCursors,
        )
}

internal fun isVisibleInQueryScope(entry: InboxEntry, query: InboxWindowQuery): Boolean =
    (!entry.isShadowedByNewerRebroadcast ||
        query.filter != InboxFilter.UNREAD ||
        query.selectedTag != null) &&
        (query.selectedFeedId != null ||
            query.selectedTag != null ||
            !entry.isShadowedInGlobalInbox)

private data class LoadedInboxProjection(
    val window: InboxWindowSnapshot,
    val data: InboxWindowData,
    val feedsWithStats: List<FeedItem>,
    val effectiveVisible: List<InboxEntry>,
    val effectiveById: Map<String, InboxEntry>,
    val retained: RetainedScopeSnapshot,
    val isSummaryPending: Boolean,
    val windowMatchesNav: Boolean,
)

private object InboxStateAssembly {
    fun buildLoaded(
        projection: LoadedInboxProjection,
        settings: Settings,
        nav: InboxNavScopeKey,
        local: InboxTransientFlags,
        flags: InboxFeatureFlags,
    ): InboxUiState =
        InboxUiState(
            isInitialLoading = false,
            activeFilter = projection.window.query.filter,
            activeFormatFilter = projection.window.query.formatFilter,
            selectedTag = nav.selectedTag,
            selectedFeedId = nav.selectedFeedId,
            scopeOriginTab = nav.scopeOriginTab,
            allEntries = projection.effectiveVisible,
            visibleEntries = projection.effectiveVisible,
            unscopedInboxEntries = projection.retained.unscoped,
            entriesByFeedId = projection.retained.byFeed,
            entriesByTag = projection.retained.byTag,
            hasPrecomputedBuckets = true,
            entryById = projection.effectiveById,
            feeds = projection.feedsWithStats,
            tags = projection.data.tags,
            audioQueueEntryIds = projection.data.audioQueueEntryIds,
            isManualRefreshing = flags.isManualRefreshing,
            isSyncing = local.isSyncing || flags.isSyncActive,
            inFlightOfflineEntryIds = flags.inFlightOfflineEntryIds,
            refreshingFeedIds = local.refreshingFeedIds,
            backfillingFeedId = local.backfillingFeedId,
            feedBackfillCursors = local.feedBackfillCursors,
            hasMore = projection.data.hasMore,
            isLoadingMore = flags.isLoadingMore || projection.window.isLoadingMore,
            hasAnyEntriesInScope = projection.data.hasAnyInScope,
            batchDismissSummary =
                if (projection.windowMatchesNav) {
                    projection.retained.summaryForScope(nav.selectedFeedId, nav.selectedTag)
                } else {
                    null
                },
            isBatchDismissSummaryPending = projection.isSummaryPending,
            unscopedBatchDismissSummary = projection.retained.unscopedSummary,
            batchDismissSummaryByTag = projection.retained.summaryByTag,
            inboxUnreadCount = flags.inboxUnreadCount,
            settings = settings,
        )

    fun buildLoading(
        window: InboxWindowSnapshot,
        navScope: InboxBatchDismissScopeKey,
        settings: Settings,
        nav: InboxNavScopeKey,
        local: InboxTransientFlags,
        flags: InboxFeatureFlags,
        isSyncing: Boolean,
    ): InboxUiState =
        InboxUiState(
            isInitialLoading = true,
            activeFilter = window.query.filter,
            activeFormatFilter = window.query.formatFilter,
            selectedTag = nav.selectedTag,
            selectedFeedId = nav.selectedFeedId,
            scopeOriginTab = nav.scopeOriginTab,
            isManualRefreshing = flags.isManualRefreshing,
            isSyncing = isSyncing,
            inFlightOfflineEntryIds = flags.inFlightOfflineEntryIds,
            refreshingFeedIds = local.refreshingFeedIds,
            backfillingFeedId = local.backfillingFeedId,
            feedBackfillCursors = local.feedBackfillCursors,
            isBatchDismissSummaryPending = navScope.supportsSummary,
            inboxUnreadCount = flags.inboxUnreadCount,
            settings = settings,
        )
}

private data class InboxFeatureFlags(
    val isManualRefreshing: Boolean,
    val isSyncActive: Boolean,
    val inFlightOfflineEntryIds: Set<String>,
    val isLoadingMore: Boolean,
    val inboxUnreadCount: Int?,
)

internal fun InboxWindowQuery.toPaginationKey(): InboxPaginationKey =
    InboxPaginationKey(
        filter = filter,
        formatFilter = formatFilter,
        selectedFeedId = selectedFeedId,
        selectedTag = selectedTag,
    )

internal fun InboxBatchDismissScopeKey.toPaginationKey(): InboxPaginationKey =
    InboxPaginationKey(
        filter = filter,
        formatFilter = formatFilter,
        selectedFeedId = selectedFeedId,
        selectedTag = selectedTag,
    )

private class MutableSummaryCounts(
    private val base: InboxBatchDismissSummary,
    var dismissible: Int = base.dismissibleCount,
    var older7d: Int = base.olderThan7DaysCount,
    var older30d: Int = base.olderThan30DaysCount,
    var protectedCount: Int = base.protectedCount,
    var protectedOlder7d: Int = base.protectedOlderThan7DaysCount,
    var protectedOlder30d: Int = base.protectedOlderThan30DaysCount,
) {
    fun toSummary(): InboxBatchDismissSummary {
        val clampedDismissible = dismissible.coerceAtLeast(0)
        val clampedOlder7d = older7d.coerceIn(0, clampedDismissible)
        val clampedOlder30d = older30d.coerceIn(0, clampedOlder7d)
        val clampedProtected = protectedCount.coerceAtLeast(0)
        val clampedProtOlder7d = protectedOlder7d.coerceIn(0, clampedProtected)
        val clampedProtOlder30d = protectedOlder30d.coerceIn(0, clampedProtOlder7d)
        return base.copy(
            dismissibleCount = clampedDismissible,
            olderThan7DaysCount = clampedOlder7d,
            olderThan30DaysCount = clampedOlder30d,
            protectedCount = clampedProtected,
            protectedOlderThan7DaysCount = clampedProtOlder7d,
            protectedOlderThan30DaysCount = clampedProtOlder30d,
        )
    }
}

internal fun adjustBatchDismissSummaryForOptimisticState(
    base: InboxBatchDismissSummary,
    query: InboxWindowQuery,
    loadedEntriesById: Map<String, InboxEntry>,
    hasMore: Boolean = true,
    audioQueueEntryIds: List<String>,
    optimisticFavorites: Map<String, Boolean>,
    optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
    lookupRecentEntry: (String) -> InboxEntry?,
    nowInstant: Instant = Instant.now(),
): InboxBatchDismissSummary {
    val afterStars =
        adjustBatchDismissSummaryForOptimisticStars(
            base = base,
            query = query,
            loadedEntriesById = loadedEntriesById,
            audioQueueEntryIds = audioQueueEntryIds,
            optimisticFavorites = optimisticFavorites,
            lookupRecentEntry = lookupRecentEntry,
            nowInstant = nowInstant,
        )
    if (optimisticArchives.isEmpty() || !supportsBatchDismissSummary(query)) {
        return afterStars
    }
    val queueSet = audioQueueEntryIds.toHashSet()
    val (cutoff7d, cutoff30d) = resolveBatchSummaryCutoffs(afterStars, nowInstant)
    val counts = MutableSummaryCounts(afterStars)
    for ((id, patch) in optimisticArchives) {
        applyArchivePatchToSummary(
            id = id,
            patch = patch,
            query = query,
            loadedEntriesById = loadedEntriesById,
            hasMore = hasMore,
            queueSet = queueSet,
            optimisticFavorite = optimisticFavorites[id],
            lookupRecentEntry = lookupRecentEntry,
            counts = counts,
            cutoff7d = cutoff7d,
            cutoff30d = cutoff30d,
        )
    }
    return counts.toSummary()
}

private fun applyArchivePatchToSummary(
    id: String,
    patch: OptimisticEntryTriagePatch,
    query: InboxWindowQuery,
    loadedEntriesById: Map<String, InboxEntry>,
    hasMore: Boolean,
    queueSet: Set<String>,
    optimisticFavorite: Boolean?,
    lookupRecentEntry: (String) -> InboxEntry?,
    counts: MutableSummaryCounts,
    cutoff7d: Instant,
    cutoff30d: Instant,
) {
    val persisted =
        loadedEntriesById[id]
            ?: patch.persistedBefore?.takeIf { patch.isNew || hasMore }
            ?: lookupRecentEntry(id)?.takeIf { patch.isNew || hasMore }
            ?: return
    val effectiveFav = optimisticFavorite ?: persisted.isFavorite
    val nextEntry = patch.applyTo(persisted).copy(isFavorite = effectiveFav)
    val persistedCounted =
        isCountedInBatchDismissSummary(persisted.copy(isFavorite = effectiveFav), query)
    val nextCounted = !patch.isDeleted && isCountedInBatchDismissSummary(nextEntry, query)
    if (persistedCounted != nextCounted) {
        applyOptimisticSummaryDelta(
            counts = counts,
            persisted = persisted,
            isProtected =
                persisted.isInProgress || nextEntry.isInProgress || persisted.id in queueSet,
            added = nextCounted,
            cutoff7d = cutoff7d,
            cutoff30d = cutoff30d,
        )
    }
}

private fun resolveBatchSummaryCutoffs(
    summary: InboxBatchDismissSummary,
    nowInstant: Instant,
): Pair<Instant, Instant> {
    val cutoff7d =
        summary.cutoff7dIso?.let(::parseIsoInstant)
            ?: nowInstant.minus(BATCH_DISMISS_OLDER_THAN_7_DAYS.toLong(), ChronoUnit.DAYS)
    val cutoff30d =
        summary.cutoff30dIso?.let(::parseIsoInstant)
            ?: nowInstant.minus(BATCH_DISMISS_OLDER_THAN_30_DAYS.toLong(), ChronoUnit.DAYS)
    return cutoff7d to cutoff30d
}

private fun supportsBatchDismissSummary(query: InboxWindowQuery): Boolean =
    query.selectedFeedId == null &&
        query.filter != InboxFilter.ARCHIVED &&
        query.filter != InboxFilter.FINISHED

private fun isCountedInBatchDismissSummary(entry: InboxEntry, query: InboxWindowQuery): Boolean =
    entry.isNew &&
        entry.inFeedInbox &&
        (query.filter == InboxFilter.STARRED ||
            query.selectedTag != null ||
            !entry.isShadowedByNewerRebroadcast) &&
        (query.selectedTag != null || entry.visibleInFeedInbox && !entry.isShadowedInGlobalInbox) &&
        matchesScope(
            entry = entry,
            filter = query.filter,
            selectedTag = query.selectedTag,
            selectedFeedId = query.selectedFeedId,
            formatFilter = query.formatFilter,
        )

internal fun adjustBatchDismissSummaryForOptimisticStars(
    base: InboxBatchDismissSummary,
    query: InboxWindowQuery,
    loadedEntriesById: Map<String, InboxEntry>,
    audioQueueEntryIds: List<String>,
    optimisticFavorites: Map<String, Boolean>,
    lookupRecentEntry: (String) -> InboxEntry?,
    nowInstant: Instant = Instant.now(),
): InboxBatchDismissSummary {
    if (!supportsBatchDismissSummary(query)) {
        return InboxBatchDismissSummary()
    }
    if (query.filter != InboxFilter.STARRED || optimisticFavorites.isEmpty()) return base
    val queueSet = audioQueueEntryIds.toHashSet()
    val (cutoff7d, cutoff30d) = resolveBatchSummaryCutoffs(base, nowInstant)
    val counts = MutableSummaryCounts(base)
    for ((id, targetFav) in optimisticFavorites) {
        val persisted =
            if (targetFav) {
                loadedEntriesById[id] ?: lookupRecentEntry(id)
            } else {
                loadedEntriesById[id]
            } ?: continue
        if (isOptimisticStarSummaryCandidate(persisted, targetFav, query)) {
            applyOptimisticSummaryDelta(
                counts = counts,
                persisted = persisted,
                isProtected = persisted.isInProgress || persisted.id in queueSet,
                added = targetFav,
                cutoff7d = cutoff7d,
                cutoff30d = cutoff30d,
            )
        }
    }
    return counts.toSummary()
}

private fun isOptimisticStarSummaryCandidate(
    persisted: InboxEntry,
    targetFav: Boolean,
    query: InboxWindowQuery,
): Boolean =
    persisted.isNew &&
        persisted.inFeedInbox &&
        persisted.isFavorite != targetFav &&
        matchesScope(
            entry = persisted.copy(isFavorite = true),
            filter = query.filter,
            selectedTag = query.selectedTag,
            selectedFeedId = query.selectedFeedId,
            formatFilter = query.formatFilter,
        )

private fun applyOptimisticSummaryDelta(
    counts: MutableSummaryCounts,
    persisted: InboxEntry,
    isProtected: Boolean,
    added: Boolean,
    cutoff7d: Instant,
    cutoff30d: Instant,
) {
    val delta = if (added) 1 else -1
    val effInstant = parseIsoInstant(persisted.publishedAt) ?: parseIsoInstant(persisted.createdAt)
    val isOlder7d = effInstant != null && effInstant.isBefore(cutoff7d)
    val isOlder30d = effInstant != null && effInstant.isBefore(cutoff30d)
    if (isProtected) {
        counts.protectedCount += delta
        if (isOlder7d) counts.protectedOlder7d += delta
        if (isOlder30d) counts.protectedOlder30d += delta
    } else {
        counts.dismissible += delta
        if (isOlder7d) counts.older7d += delta
        if (isOlder30d) counts.older30d += delta
    }
}

internal fun resolveFeedStatsForInboxWindow(
    selectedFeedId: String?,
    windowInputStamp: InboxInputStamp?,
    emission: InboxFeedStatsEmission,
): Map<String, FeedStatsRow> =
    if (selectedFeedId == null) {
        if (emission.scopeFeedId == null) emission.statsById else emptyMap()
    } else {
        when (emission.scopeFeedId) {
            selectedFeedId -> emission.statsById
            null ->
                if (
                    windowInputStamp != null &&
                        emission.statsStamp?.isAtLeast(windowInputStamp.toFeedStatsStamp()) == true
                ) {
                    emission.statsById
                } else {
                    emptyMap()
                }
            else -> emptyMap()
        }
    }
