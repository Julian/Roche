package com.grayvines.roche.ui.inbox

import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.data.BATCH_DISMISS_OLDER_THAN_30_DAYS
import com.grayvines.roche.data.BATCH_DISMISS_OLDER_THAN_7_DAYS
import com.grayvines.roche.data.DEFAULT_INBOX_PAGE_SIZE
import com.grayvines.roche.data.InboxBatchDismissSummary
import com.grayvines.roche.data.InboxWindowData
import com.grayvines.roche.data.InboxWindowQuery
import com.grayvines.roche.data.feeds.YoutubeBackfillCursor
import com.grayvines.roche.data.matchesScope
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.InboxUiState
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.TransientUiState
import com.grayvines.roche.ui.shell.applyOptimisticFavorites
import com.grayvines.roche.ui.shell.resolveEffectiveInboxFilter
import com.grayvines.roche.ui.shell.resolveEffectiveInboxFormatFilter
import com.grayvines.roche.ui.shell.scopeOriginTab
import com.grayvines.roche.ui.shell.selectedFeedId
import com.grayvines.roche.ui.shell.selectedTag
import com.grayvines.roche.ui.shell.stateInDestination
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
 * active `(filter, formatFilter)` pair. Keeps predictive-back transitions between `Inbox` and
 * `ScopedInbox` visually seamless with zero extra SQL queries.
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
    private val windowByScope = LinkedHashMap<InboxPaginationKey, InboxWindowData>()

    @Synchronized
    fun recordWindowData(query: InboxWindowQuery, data: InboxWindowData) {
        val key = query.toPaginationKey()
        windowByScope.remove(key)
        windowByScope[key] = data
        if (windowByScope.size > MAX_RETAINED_SCOPES + 1) {
            val eldest = windowByScope.entries.iterator().next().key
            windowByScope.remove(eldest)
        }
    }

    @Synchronized
    fun lookupCachedData(query: InboxWindowQuery): InboxWindowData? =
        windowByScope[query.toPaginationKey()]

    @Synchronized
    fun recordAndSnapshot(
        query: InboxWindowQuery,
        effectiveVisible: List<InboxEntry>,
        effectiveSummary: InboxBatchDismissSummary,
    ): RetainedScopeSnapshot {
        val filterKey = InboxFilterKey(query.filter, query.formatFilter)
        if (activeFilterKey != filterKey) {
            activeFilterKey = filterKey
            unscoped = emptyList()
            fallbackByFeed = emptyMap()
            fallbackByTag = emptyMap()
            scopedByFeed.clear()
            scopedByTag.clear()
            unscopedSummary = null
            scopedSummaryByTag.clear()
        }
        when {
            query.selectedTag != null -> {
                val normalizedTag = query.selectedTag.lowercase(Locale.US)
                putBounded(scopedByTag, normalizedTag, effectiveVisible)
                putBounded(scopedSummaryByTag, normalizedTag, effectiveSummary)
            }
            query.selectedFeedId != null -> {
                putBounded(scopedByFeed, query.selectedFeedId, effectiveVisible)
            }
            else -> {
                unscoped = effectiveVisible
                unscopedSummary = effectiveSummary
                val buckets =
                    buildInboxScopeBuckets(effectiveVisible, query.filter, query.formatFilter)
                fallbackByFeed = buckets.entriesByFeedId
                fallbackByTag = buckets.entriesByTag
            }
        }
        val mergedByFeed =
            if (scopedByFeed.isEmpty()) fallbackByFeed else fallbackByFeed + scopedByFeed
        val mergedByTag = if (scopedByTag.isEmpty()) fallbackByTag else fallbackByTag + scopedByTag
        return RetainedScopeSnapshot(
            unscoped = unscoped,
            byFeed = mergedByFeed,
            byTag = mergedByTag,
            unscopedSummary = unscopedSummary,
            summaryByTag = scopedSummaryByTag.toMap(),
        )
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
            .inbox(queryFlow)
            .map { (loadedQuery, data) ->
                retainedScopes.recordWindowData(loadedQuery, data)
                clearLoadingMoreIfLoaded(loadedQuery, data)
                InboxWindowSnapshot(query = loadedQuery, data = data, isLoadingMore = false)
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
                env.domainStreams.shellUnreadCount
                    .map<Int, Int?> { it }
                    .onStart { emit(env.domainStreams.latestShellUnreadCount) }
                    .distinctUntilChanged(),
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
                ::assembleState,
            )
            .distinctUntilChanged()
            .stateInDestination(env) {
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
                            inboxUnreadCount = env.domainStreams.latestShellUnreadCount,
                        ),
                )
            }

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
            cached?.takeIf { it.first == query }?.second ?: retainedScopes.lookupCachedData(query)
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
                optimisticFavorites = local.optimisticFavorites,
                query = window.query,
            )
        val effectiveById =
            buildEffectiveEntryMap(
                loadedById = data.entryById,
                effectiveVisible = effectiveVisible,
                optimisticFavorites = local.optimisticFavorites,
            )
        val effectiveSummary =
            adjustBatchDismissSummaryForOptimisticStars(
                base = data.batchDismissSummary,
                query = window.query,
                loadedEntriesById = data.entryById,
                audioQueueEntryIds = data.audioQueueEntryIds,
                optimisticFavorites = local.optimisticFavorites,
                lookupRecentEntry = env.domainStreams.recentEntries::get,
            )
        val retained =
            retainedScopes.recordAndSnapshot(window.query, effectiveVisible, effectiveSummary)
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
            readableEntryIds = effectiveById.keys,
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
        optimisticFavorites: Map<String, Boolean>,
        query: InboxWindowQuery,
    ): List<InboxEntry> {
        if (optimisticFavorites.isEmpty()) return loaded
        val patched = applyOptimisticFavorites(loaded, optimisticFavorites)
        if (query.filter != InboxFilter.STARRED) return patched
        val retained = patched.filter { it.isFavorite }.toMutableList()
        val presentIds = retained.mapTo(HashSet(retained.size)) { it.id }
        for ((id, fav) in optimisticFavorites) {
            if (!fav || id in presentIds) continue
            val candidate = env.domainStreams.recentEntries.get(id)?.copy(isFavorite = true)
            if (
                candidate != null &&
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
        return retained
    }

    private fun buildEffectiveEntryMap(
        loadedById: Map<String, InboxEntry>,
        effectiveVisible: List<InboxEntry>,
        optimisticFavorites: Map<String, Boolean>,
    ): Map<String, InboxEntry> {
        val map = HashMap<String, InboxEntry>(loadedById.size + effectiveVisible.size)
        for ((id, entry) in loadedById) {
            val opt = optimisticFavorites[id]
            map[id] =
                if (opt != null && entry.isFavorite != opt) entry.copy(isFavorite = opt) else entry
        }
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
            refreshingFeedIds = refreshingFeedIds,
            isSyncing = isSyncing,
            backfillingFeedId = backfillingFeedId,
            feedBackfillCursors = feedBackfillCursors,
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

internal fun adjustBatchDismissSummaryForOptimisticStars(
    base: InboxBatchDismissSummary,
    query: InboxWindowQuery,
    loadedEntriesById: Map<String, InboxEntry>,
    audioQueueEntryIds: List<String>,
    optimisticFavorites: Map<String, Boolean>,
    lookupRecentEntry: (String) -> InboxEntry?,
    nowInstant: Instant = Instant.now(),
): InboxBatchDismissSummary {
    if (
        query.selectedFeedId != null ||
            query.filter == InboxFilter.ARCHIVED ||
            query.filter == InboxFilter.FINISHED
    ) {
        return InboxBatchDismissSummary()
    }
    if (query.filter != InboxFilter.STARRED || optimisticFavorites.isEmpty()) return base
    val queueSet = audioQueueEntryIds.toHashSet()
    val cutoff7d =
        base.cutoff7dIso?.let(::parseIsoInstant)
            ?: nowInstant.minus(BATCH_DISMISS_OLDER_THAN_7_DAYS.toLong(), ChronoUnit.DAYS)
    val cutoff30d =
        base.cutoff30dIso?.let(::parseIsoInstant)
            ?: nowInstant.minus(BATCH_DISMISS_OLDER_THAN_30_DAYS.toLong(), ChronoUnit.DAYS)
    val counts = MutableSummaryCounts(base)
    for ((id, targetFav) in optimisticFavorites) {
        val persisted =
            if (targetFav) {
                loadedEntriesById[id] ?: lookupRecentEntry(id)
            } else {
                loadedEntriesById[id]
            } ?: continue
        if (isOptimisticStarSummaryCandidate(persisted, targetFav, query)) {
            applyOptimisticStarDelta(counts, persisted, targetFav, queueSet, cutoff7d, cutoff30d)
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

private fun applyOptimisticStarDelta(
    counts: MutableSummaryCounts,
    persisted: InboxEntry,
    targetFav: Boolean,
    queueSet: Set<String>,
    cutoff7d: Instant,
    cutoff30d: Instant,
) {
    val delta = if (targetFav) 1 else -1
    val effInstant = parseIsoInstant(persisted.publishedAt) ?: parseIsoInstant(persisted.createdAt)
    val isOlder7d = effInstant != null && effInstant.isBefore(cutoff7d)
    val isOlder30d = effInstant != null && effInstant.isBefore(cutoff30d)
    if (persisted.isInProgress || persisted.id in queueSet) {
        counts.protectedCount += delta
        if (isOlder7d) counts.protectedOlder7d += delta
        if (isOlder30d) counts.protectedOlder30d += delta
    } else {
        counts.dismissible += delta
        if (isOlder7d) counts.older7d += delta
        if (isOlder30d) counts.older30d += delta
    }
}
