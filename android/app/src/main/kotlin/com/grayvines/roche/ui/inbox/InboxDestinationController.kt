package com.grayvines.roche.ui.inbox

import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.data.ArchiveRevisionStamp
import com.grayvines.roche.data.BATCH_DISMISS_OLDER_THAN_30_DAYS
import com.grayvines.roche.data.BATCH_DISMISS_OLDER_THAN_7_DAYS
import com.grayvines.roche.data.DEFAULT_INBOX_PAGE_SIZE
import com.grayvines.roche.data.InboxBatchDismissSummary
import com.grayvines.roche.data.InboxWindowData
import com.grayvines.roche.data.InboxWindowQuery
import com.grayvines.roche.data.SLICE_KEY_INBOX
import com.grayvines.roche.data.feeds.YoutubeBackfillCursor
import com.grayvines.roche.data.matchesInboxFilter
import com.grayvines.roche.data.matchesScope
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.model.AppTab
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update

private data class InboxNavScopeKey(
    val selectedTag: String?,
    val selectedFeedId: String?,
    val scopeOriginTab: AppTab?,
)

private data class InboxTransientFlags(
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
    val archiveStamp: ArchiveRevisionStamp = ArchiveRevisionStamp.ZERO,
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
    private var latestWindowStamp: ArchiveRevisionStamp = ArchiveRevisionStamp.ZERO
    private val windowByScope =
        LinkedHashMap<InboxPaginationKey, Pair<InboxWindowData, ArchiveRevisionStamp>>()

    @Synchronized
    fun recordWindowData(
        query: InboxWindowQuery,
        data: InboxWindowData,
        archiveStamp: ArchiveRevisionStamp,
    ) {
        if (!archiveStamp.isZero && archiveStamp != latestWindowStamp) {
            latestWindowStamp = latestWindowStamp.maxWith(archiveStamp)
            windowByScope.clear()
        }
        val key = query.toPaginationKey()
        windowByScope.remove(key)
        windowByScope[key] = data to archiveStamp
        if (windowByScope.size > MAX_RETAINED_SCOPES + 1) {
            val eldest = windowByScope.entries.iterator().next().key
            windowByScope.remove(eldest)
        }
    }

    @Synchronized
    fun lookupCachedData(
        query: InboxWindowQuery,
        currentInboxStamp: ArchiveRevisionStamp,
    ): InboxWindowData? {
        val (data, recordedStamp) = windowByScope[query.toPaginationKey()] ?: return null
        return if (currentInboxStamp.isZero || recordedStamp.isAtLeast(currentInboxStamp)) {
            data
        } else {
            null
        }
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
            unscopedSummary = null
            scopedSummaryByTag.clear()
            windowByScope.clear()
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
            unscopedSummary = null
            scopedSummaryByTag.clear()
            windowByScope.clear()
        }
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
        query: InboxWindowQuery,
        rawVisible: List<InboxEntry>,
        rawSummary: InboxBatchDismissSummary,
        effectiveVisible: List<InboxEntry>,
        effectiveSummary: InboxBatchDismissSummary,
        audioQueueEntryIds: List<String>,
        optimisticFavorites: Map<String, Boolean>,
        optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
        lookupRecentEntry: (String) -> InboxEntry?,
    ): RetainedScopeSnapshot {
        resetIfFilterChanged(InboxFilterKey(query.filter, query.formatFilter))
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
    }

    private fun recordRawScope(
        query: InboxWindowQuery,
        rawVisible: List<InboxEntry>,
        rawSummary: InboxBatchDismissSummary,
    ) {
        when {
            query.selectedTag != null -> {
                val normalizedTag = query.selectedTag.lowercase(Locale.US)
                putBounded(scopedByTag, normalizedTag, rawVisible)
                putBounded(scopedSummaryByTag, normalizedTag, rawSummary)
            }
            query.selectedFeedId != null -> {
                putBounded(scopedByFeed, query.selectedFeedId, rawVisible)
            }
            else -> {
                unscoped = rawVisible
                unscopedSummary = rawSummary
                val buckets = buildInboxScopeBuckets(rawVisible, query.filter, query.formatFilter)
                fallbackByFeed = buckets.entriesByFeedId
                fallbackByTag = buckets.entriesByTag
            }
        }
    }

    private fun buildRetainedSnapshot(
        query: InboxWindowQuery,
        effectiveVisible: List<InboxEntry>,
        effectiveSummary: InboxBatchDismissSummary,
        audioQueueEntryIds: List<String>,
        optimisticFavorites: Map<String, Boolean>,
        optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
        lookupRecentEntry: (String) -> InboxEntry?,
    ): RetainedScopeSnapshot {
        val mergedByFeed =
            if (scopedByFeed.isEmpty()) fallbackByFeed else fallbackByFeed + scopedByFeed
        val mergedByTag = if (scopedByTag.isEmpty()) fallbackByTag else fallbackByTag + scopedByTag
        val normalizedSelectedTag = query.selectedTag?.lowercase(Locale.US)
        val isUnscoped = query.selectedFeedId == null && normalizedSelectedTag == null
        val unscopedQuery = query.copy(selectedFeedId = null, selectedTag = null)
        return RetainedScopeSnapshot(
            unscoped =
                if (isUnscoped) {
                    effectiveVisible
                } else {
                    overlayRetainedEntries(
                        entries = unscoped,
                        scopeQuery = unscopedQuery,
                        optimisticFavorites = optimisticFavorites,
                        optimisticArchives = optimisticArchives,
                        lookupRecentEntry = lookupRecentEntry,
                    )
                },
            byFeed =
                overlayRetainedMap(
                    source = mergedByFeed,
                    activeKey = query.selectedFeedId,
                    effectiveVisible = effectiveVisible,
                    scopeQueryForKey = { feedId ->
                        query.copy(selectedFeedId = feedId, selectedTag = null)
                    },
                    optimisticFavorites = optimisticFavorites,
                    optimisticArchives = optimisticArchives,
                    lookupRecentEntry = lookupRecentEntry,
                ),
            byTag =
                overlayRetainedMap(
                    source = mergedByTag,
                    activeKey = normalizedSelectedTag,
                    effectiveVisible = effectiveVisible,
                    scopeQueryForKey = { tag ->
                        query.copy(selectedFeedId = null, selectedTag = tag)
                    },
                    optimisticFavorites = optimisticFavorites,
                    optimisticArchives = optimisticArchives,
                    lookupRecentEntry = lookupRecentEntry,
                ),
            unscopedSummary =
                resolveRetainedUnscopedSummary(
                    isUnscoped = isUnscoped,
                    effectiveSummary = effectiveSummary,
                    unscopedQuery = unscopedQuery,
                    audioQueueEntryIds = audioQueueEntryIds,
                    optimisticFavorites = optimisticFavorites,
                    optimisticArchives = optimisticArchives,
                    lookupRecentEntry = lookupRecentEntry,
                ),
            summaryByTag =
                normalizedSelectedTag?.let { scopedSummaryByTag + (it to effectiveSummary) }
                    ?: scopedSummaryByTag.toMap(),
        )
    }

    private fun resolveRetainedUnscopedSummary(
        isUnscoped: Boolean,
        effectiveSummary: InboxBatchDismissSummary,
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

    private val queryFlow =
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
                pagination,
            ) { filters, (feedId, tag), pag ->
                val effectiveFilter = filters.effectiveFilter(feedId)
                val effectiveFormat = filters.effectiveFormatFilter(feedId)
                val key = InboxPaginationKey(effectiveFilter, effectiveFormat, feedId, tag)
                val effectiveLimit = if (pag.key == key) pag.limit else DEFAULT_INBOX_PAGE_SIZE
                InboxWindowQuery(
                    filter = effectiveFilter,
                    formatFilter = effectiveFormat,
                    selectedFeedId = feedId,
                    selectedTag = tag,
                    limit = effectiveLimit,
                )
            }
            .distinctUntilChanged()

    private val windowSnapshotFlow =
        env.domainStreams
            .inboxStamped(queryFlow)
            .map { (loadedQuery, data, archiveStamp) ->
                retainedScopes.recordWindowData(loadedQuery, data, archiveStamp)
                clearLoadingMoreIfLoaded(loadedQuery, data)
                InboxWindowSnapshot(
                    query = loadedQuery,
                    data = data,
                    isLoadingMore = false,
                    archiveStamp = archiveStamp,
                )
            }
            .onStart { emit(currentWindowSnapshot()) }
            .distinctUntilChanged()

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
            ) { manual, syncActive, inFlight, loadingMore, unreadCount ->
                InboxFeatureFlags(manual, syncActive, inFlight, loadingMore, unreadCount)
            }
            .distinctUntilChanged()

    val state: StateFlow<InboxUiState> =
        combine(
                windowSnapshotFlow,
                env.redactedSettingsForUi,
                env.navBackStack.map { it.toNavScopeKey() }.distinctUntilChanged(),
                env.transientState.map { it.toTransientFlags() }.distinctUntilChanged(),
                syncAndOfflineFlow,
            ) { window, settings, nav, local, flags ->
                assembleState(window, settings, nav, local, flags) to window.archiveStamp
            }
            .distinctUntilChanged()
            .stateInTrackedDestination(
                env = env,
                sliceKey = SLICE_KEY_INBOX,
                snapshotNow = {
                    assembleState(
                        window = currentWindowSnapshot(),
                        settings = env.currentRedactedSettings(),
                        nav = env.navBackStack.value.toNavScopeKey(),
                        local = env.transientState.value.toTransientFlags(),
                        flags =
                            InboxFeatureFlags(
                                isManualRefreshing = env.inboxFeedsFeature.isManualRefreshing.value,
                                isSyncActive =
                                    env.inboxFeedsFeature.isSyncActive.value ||
                                        env.inboxFeedsFeature.syncProgress.value.isActive,
                                inFlightOfflineEntryIds =
                                    env.inboxFeedsFeature.inFlightOfflineEntryIds.value,
                                isLoadingMore = pagination.value.isLoadingMore,
                                inboxUnreadCount = env.effectiveShellUnreadCountFlow.value,
                            ),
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
        return InboxPaginationKey(
            filter = local.effectiveInboxFilter(feedId),
            formatFilter = local.effectiveInboxFormatFilter(feedId),
            selectedFeedId = feedId,
            selectedTag = nav.selectedTag,
        )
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

    private fun currentWindowSnapshot(): InboxWindowSnapshot {
        val query = currentQuery()
        val cached = env.domainStreams.latestInbox
        val matchingData =
            cached?.takeIf { it.first == query }?.second
                ?: retainedScopes.lookupCachedData(query, env.domainStreams.latestInboxArchiveStamp)
        return InboxWindowSnapshot(
            query = query,
            data = matchingData,
            isLoadingMore = pagination.value.isLoadingMore,
        )
    }

    private fun assembleState(
        window: InboxWindowSnapshot,
        settings: Settings,
        nav: InboxNavScopeKey,
        local: InboxTransientFlags,
        flags: InboxFeatureFlags,
    ): InboxUiState {
        val isSyncing = local.isSyncing || flags.isSyncActive
        val data = window.data
        if (data == null) {
            return loadingInboxState(window, settings, nav, local, flags, isSyncing)
        }
        val effectiveVisible =
            resolveEffectiveVisibleEntries(
                loaded = data.visibleEntries,
                loadedById = data.entryById,
                optimisticFavorites = local.optimisticFavorites,
                optimisticArchives = local.optimisticArchives,
                query = window.query,
            )
        val effectiveById =
            buildEffectiveEntryMap(
                loadedById = data.entryById,
                effectiveVisible = effectiveVisible,
                optimisticFavorites = local.optimisticFavorites,
                optimisticArchives = local.optimisticArchives,
            )
        val effectiveSummary =
            adjustBatchDismissSummaryForOptimisticState(
                base = data.batchDismissSummary,
                query = window.query,
                loadedEntriesById = data.entryById,
                hasMore = data.hasMore,
                audioQueueEntryIds = data.audioQueueEntryIds,
                optimisticFavorites = local.optimisticFavorites,
                optimisticArchives = local.optimisticArchives,
                lookupRecentEntry = env.domainStreams.recentEntries::get,
            )
        val retained =
            retainedScopes.recordRawAndSnapshot(
                query = window.query,
                rawVisible = data.visibleEntries,
                rawSummary = data.batchDismissSummary,
                effectiveVisible = effectiveVisible,
                effectiveSummary = effectiveSummary,
                audioQueueEntryIds = data.audioQueueEntryIds,
                optimisticFavorites = local.optimisticFavorites,
                optimisticArchives = local.optimisticArchives,
                lookupRecentEntry = env.domainStreams.recentEntries::get,
            )
        return buildLoadedInboxState(
            window = window,
            data = data,
            effectiveVisible = effectiveVisible,
            effectiveById = effectiveById,
            retained = retained,
            settings = settings,
            nav = nav,
            local = local,
            flags = flags,
        )
    }

    private fun buildLoadedInboxState(
        window: InboxWindowSnapshot,
        data: InboxWindowData,
        effectiveVisible: List<InboxEntry>,
        effectiveById: Map<String, InboxEntry>,
        retained: RetainedScopeSnapshot,
        settings: Settings,
        nav: InboxNavScopeKey,
        local: InboxTransientFlags,
        flags: InboxFeatureFlags,
    ): InboxUiState =
        InboxUiState(
            isInitialLoading = false,
            activeFilter = window.query.filter,
            activeFormatFilter = window.query.formatFilter,
            selectedTag = nav.selectedTag,
            selectedFeedId = nav.selectedFeedId,
            scopeOriginTab = nav.scopeOriginTab,
            allEntries = effectiveVisible,
            visibleEntries = effectiveVisible,
            unscopedInboxEntries = retained.unscoped,
            entriesByFeedId = retained.byFeed,
            entriesByTag = retained.byTag,
            hasPrecomputedBuckets = true,
            entryById = effectiveById,
            feeds = data.feeds,
            tags = data.tags,
            audioQueueEntryIds = data.audioQueueEntryIds,
            isManualRefreshing = flags.isManualRefreshing,
            isSyncing = local.isSyncing || flags.isSyncActive,
            inFlightOfflineEntryIds = flags.inFlightOfflineEntryIds,
            refreshingFeedIds = local.refreshingFeedIds,
            backfillingFeedId = local.backfillingFeedId,
            feedBackfillCursors = local.feedBackfillCursors,
            hasMore = data.hasMore,
            isLoadingMore = flags.isLoadingMore || window.isLoadingMore,
            hasAnyEntriesInScope = data.hasAnyInScope,
            batchDismissSummary = retained.summaryForScope(nav.selectedFeedId, nav.selectedTag),
            unscopedBatchDismissSummary = retained.unscopedSummary,
            batchDismissSummaryByTag = retained.summaryByTag,
            inboxUnreadCount = flags.inboxUnreadCount,
            settings = settings,
        )

    private fun loadingInboxState(
        window: InboxWindowSnapshot,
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
            inboxUnreadCount = flags.inboxUnreadCount,
            settings = settings,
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
