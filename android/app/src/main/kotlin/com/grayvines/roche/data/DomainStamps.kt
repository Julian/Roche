package com.grayvines.roche.data

import com.grayvines.roche.data.boards.ProjectedBoardsSnapshot
import com.grayvines.roche.data.boards.RawBoardTables
import com.grayvines.roche.data.local.RepositoryStampRow
import kotlin.math.abs
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

internal data class ArchiveRevisionStamp(
    val entriesStamp: Long = 0L,
    val statesStamp: Long = 0L,
    val logsStamp: Long = 0L,
    val membersStamp: Long = 0L,
) {
    val isZero: Boolean
        get() = entriesStamp == 0L && statesStamp == 0L && logsStamp == 0L && membersStamp == 0L

    fun isAtLeast(required: ArchiveRevisionStamp): Boolean =
        entriesStamp >= required.entriesStamp &&
            statesStamp >= required.statesStamp &&
            logsStamp >= required.logsStamp &&
            membersStamp >= required.membersStamp

    fun maxWith(other: ArchiveRevisionStamp): ArchiveRevisionStamp =
        ArchiveRevisionStamp(
            entriesStamp = maxOf(entriesStamp, other.entriesStamp),
            statesStamp = maxOf(statesStamp, other.statesStamp),
            logsStamp = maxOf(logsStamp, other.logsStamp),
            membersStamp = maxOf(membersStamp, other.membersStamp),
        )

    companion object {
        val ZERO = ArchiveRevisionStamp()
    }
}

internal data class BoardRevisionStamp(
    val boardsStamp: Long = 0L,
    val boardItemsStamp: Long = 0L,
    val boardItemStatesStamp: Long = 0L,
    val entriesStamp: Long = 0L,
    val statesStamp: Long = 0L,
) {
    val isZero: Boolean
        get() =
            boardsStamp == 0L &&
                boardItemsStamp == 0L &&
                boardItemStatesStamp == 0L &&
                entriesStamp == 0L &&
                statesStamp == 0L

    fun isAtLeast(required: BoardRevisionStamp): Boolean =
        boardsStamp >= required.boardsStamp &&
            boardItemsStamp >= required.boardItemsStamp &&
            boardItemStatesStamp >= required.boardItemStatesStamp &&
            entriesStamp >= required.entriesStamp &&
            statesStamp >= required.statesStamp

    fun maxWith(other: BoardRevisionStamp): BoardRevisionStamp =
        BoardRevisionStamp(
            boardsStamp = maxOf(boardsStamp, other.boardsStamp),
            boardItemsStamp = maxOf(boardItemsStamp, other.boardItemsStamp),
            boardItemStatesStamp = maxOf(boardItemStatesStamp, other.boardItemStatesStamp),
            entriesStamp = maxOf(entriesStamp, other.entriesStamp),
            statesStamp = maxOf(statesStamp, other.statesStamp),
        )

    companion object {
        val ZERO = BoardRevisionStamp()
    }
}

internal fun RepositoryStampRow.toArchiveRevisionStamp(): ArchiveRevisionStamp =
    ArchiveRevisionStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        logsStamp = logsStamp,
        membersStamp = membersStamp,
    )

internal fun computeRequiredArchiveStamp(
    before: RepositoryStampRow,
    after: RepositoryStampRow,
): ArchiveRevisionStamp =
    ArchiveRevisionStamp(
        entriesStamp = if (after.entriesStamp > before.entriesStamp) after.entriesStamp else 0L,
        statesStamp = if (after.statesStamp > before.statesStamp) after.statesStamp else 0L,
        logsStamp = if (after.logsStamp > before.logsStamp) after.logsStamp else 0L,
        membersStamp = if (after.membersStamp > before.membersStamp) after.membersStamp else 0L,
    )

internal fun computeRequiredBoardStamp(
    before: RepositoryStampRow,
    after: RepositoryStampRow,
): BoardRevisionStamp =
    BoardRevisionStamp(
        boardsStamp = if (after.boardsStamp > before.boardsStamp) after.boardsStamp else 0L,
        boardItemsStamp =
            if (after.boardItemsStamp > before.boardItemsStamp) after.boardItemsStamp else 0L,
        boardItemStatesStamp =
            if (after.boardItemStatesStamp > before.boardItemStatesStamp) {
                after.boardItemStatesStamp
            } else {
                0L
            },
        entriesStamp = if (after.entriesStamp > before.entriesStamp) after.entriesStamp else 0L,
        statesStamp = if (after.statesStamp > before.statesStamp) after.statesStamp else 0L,
    )

internal data class InboxInputStamp(
    val entriesStamp: Long,
    val identsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val logsStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val feedsStamp: Long,
    val entryLinksStamp: Long = 0L,
    val rebroadcastLinksStamp: Long = 0L,
    val rebroadcastCuesStamp: Long = 0L,
) {
    fun isAtLeast(other: InboxInputStamp): Boolean =
        entriesStamp >= other.entriesStamp &&
            identsStamp >= other.identsStamp &&
            specsStamp >= other.specsStamp &&
            membersStamp >= other.membersStamp &&
            logsStamp >= other.logsStamp &&
            statesStamp >= other.statesStamp &&
            contentsStamp >= other.contentsStamp &&
            feedsStamp >= other.feedsStamp &&
            entryLinksStamp >= other.entryLinksStamp &&
            rebroadcastLinksStamp >= other.rebroadcastLinksStamp &&
            rebroadcastCuesStamp >= other.rebroadcastCuesStamp

    fun toArchiveRevisionStamp(): ArchiveRevisionStamp =
        ArchiveRevisionStamp(
            entriesStamp = entriesStamp,
            statesStamp = statesStamp,
            logsStamp = logsStamp,
            membersStamp = membersStamp,
        )
}

internal const val MAX_BATCH_DISMISS_SUMMARY_CACHE_ENTRIES = 16
internal const val MAX_BATCH_DISMISS_SUMMARY_AGE_MS = 10L * 60L * 1_000L

internal data class InboxWindowEmission(
    val query: InboxWindowQuery,
    val data: InboxWindowData,
    val inputStamp: InboxInputStamp,
) {
    val archiveStamp: ArchiveRevisionStamp
        get() = inputStamp.toArchiveRevisionStamp()
}

internal data class InboxBatchDismissSummaryEmission(
    val scope: InboxBatchDismissScopeKey,
    val summary: InboxBatchDismissSummary?,
    val inputStamp: InboxInputStamp,
) {
    val archiveStamp: ArchiveRevisionStamp
        get() = inputStamp.toArchiveRevisionStamp()
}

internal data class CachedInboxBatchDismissSummary(
    val scope: InboxBatchDismissScopeKey,
    val summary: InboxBatchDismissSummary,
    val archiveStamp: ArchiveRevisionStamp,
    val inputStamp: InboxInputStamp,
    val computedAtEpochMillis: Long,
)

/**
 * Bounded, stamp-keyed LRU cache with wall-clock TTL for DB-wide Inbox batch-dismiss summaries.
 * Cleared automatically whenever [InboxInputStamp] advances and expired after
 * [MAX_BATCH_DISMISS_SUMMARY_AGE_MS] so age-bucket cutoffs (7d / 30d) never go stale across hours
 * or midnight, while tab switches, rotations, pagination, and scope flips at the same DB revision
 * hit in 0 ms without re-scanning SQLite.
 */
internal class InboxBatchDismissSummaryCache(
    private val nowMillis: () -> Long = System::currentTimeMillis
) {
    private val lock = Any()
    private var activeStamp: InboxInputStamp? = null
    private var latestArchiveStamp: ArchiveRevisionStamp = ArchiveRevisionStamp.ZERO
    private val byScope = LinkedHashMap<InboxBatchDismissScopeKey, CachedInboxBatchDismissSummary>()

    @Volatile
    var latest: CachedInboxBatchDismissSummary? = null
        private set

    fun get(
        stamp: InboxInputStamp,
        scope: InboxBatchDismissScopeKey,
    ): CachedInboxBatchDismissSummary? =
        synchronized(lock) {
            if (activeStamp != stamp) return null
            val hit = byScope[scope] ?: return null
            if (isExpired(hit, nowMillis())) {
                evictScopeLocked(scope, hit)
                null
            } else {
                byScope.remove(scope)
                byScope[scope] = hit
                hit
            }
        }

    fun put(
        stamp: InboxInputStamp,
        scope: InboxBatchDismissScopeKey,
        summary: InboxBatchDismissSummary,
        archiveStamp: ArchiveRevisionStamp,
    ): CachedInboxBatchDismissSummary {
        val computedAt = nowMillis()
        val entry =
            CachedInboxBatchDismissSummary(
                scope = scope,
                summary = summary,
                archiveStamp = archiveStamp,
                inputStamp = stamp,
                computedAtEpochMillis = computedAt,
            )
        synchronized(lock) {
            val current = activeStamp
            if (current != null && !stamp.isAtLeast(current)) {
                return entry
            }
            if (current != stamp) {
                activeStamp = stamp
                byScope.clear()
                latest = null
            }
            latestArchiveStamp = latestArchiveStamp.maxWith(archiveStamp)
            byScope.remove(scope)
            byScope[scope] = entry
            if (byScope.size > MAX_BATCH_DISMISS_SUMMARY_CACHE_ENTRIES) {
                val eldest = byScope.entries.iterator().next().key
                byScope.remove(eldest)
            }
            latest = entry
        }
        return entry
    }

    fun lookupLatestForScope(
        scope: InboxBatchDismissScopeKey,
        expectedInputStamp: InboxInputStamp?,
        minArchiveStamp: ArchiveRevisionStamp = ArchiveRevisionStamp.ZERO,
    ): CachedInboxBatchDismissSummary? =
        synchronized(lock) {
            val currentStamp = activeStamp ?: return null
            if (expectedInputStamp == null || currentStamp != expectedInputStamp) {
                return null
            }
            val entry = byScope[scope] ?: return null
            if (isExpired(entry, nowMillis())) {
                evictScopeLocked(scope, entry)
                null
            } else {
                val effectiveMin = minArchiveStamp.maxWith(latestArchiveStamp)
                entry.takeIf { effectiveMin.isZero || it.archiveStamp.isAtLeast(effectiveMin) }
            }
        }

    private fun isExpired(entry: CachedInboxBatchDismissSummary, now: Long): Boolean =
        abs(now - entry.computedAtEpochMillis) >= MAX_BATCH_DISMISS_SUMMARY_AGE_MS

    private fun evictScopeLocked(
        scope: InboxBatchDismissScopeKey,
        entry: CachedInboxBatchDismissSummary,
    ) {
        byScope.remove(scope)
        if (latest == entry) {
            latest = null
        }
    }
}

internal data class BoardsInputStamp(
    val boardsStamp: Long,
    val boardItemsStamp: Long,
    val boardItemStatesStamp: Long,
    val entriesStamp: Long,
    val identsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val logsStamp: Long,
    val statesStamp: Long,
    val feedsStamp: Long,
) {
    fun toBoardRevisionStamp(): BoardRevisionStamp =
        BoardRevisionStamp(
            boardsStamp = boardsStamp,
            boardItemsStamp = boardItemsStamp,
            boardItemStatesStamp = boardItemStatesStamp,
            entriesStamp = entriesStamp,
            statesStamp = statesStamp,
        )
}

internal data class CachedBoardTablesState(
    val stamp: RepositoryStampRow,
    val tables: RawBoardTables,
)

internal data class CachedBoardsBase(
    val stamp: BoardsInputStamp,
    val projected: ProjectedBoardsSnapshot,
)

internal data class PrewarmedHomeSnapshot(
    val homeStamp: HomeStamp,
    val epWarmupRevision: Long,
    val hadWarmEpCache: Boolean,
    val data: HomeDomainData,
    val archiveStamp: ArchiveRevisionStamp,
)

internal data class PrewarmedShellUnreadSnapshot(
    val shellStamp: ShellStamp,
    val snapshot: ShellUnreadSnapshot,
)

internal class ColdStartPrewarmCache {
    private val lock = Any()
    private var homePrewarm: PrewarmedHomeSnapshot? = null
    private var shellPrewarm: PrewarmedShellUnreadSnapshot? = null
    private var liveHomeCommitted = false
    private var liveShellCommitted = false

    @Volatile
    var latestHome: HomeDomainData? = null
        private set

    @Volatile
    var latestShellUnreadSnapshot: ShellUnreadSnapshot? = null
        private set

    fun recordPrewarm(
        loaded: HomeDomainLoadResult,
        epRevBefore: Long,
        epRevAfter: Long,
        hadWarmEpCache: Boolean,
    ) {
        val repoStamp = loaded.repositoryStamp
        val archiveStamp = repoStamp.toArchiveRevisionStamp()
        val homeEligible = epRevBefore == epRevAfter && !loaded.needsOutOfTxEpRefresh
        val shellSnapshot =
            ShellUnreadSnapshot(
                count = loaded.data.inboxUnreadCount,
                archiveStamp = archiveStamp,
            )
        synchronized(lock) {
            val prevHome = homePrewarm
            val homeNotOlder = prevHome == null || archiveStamp.isAtLeast(prevHome.archiveStamp)
            if (!liveHomeCommitted && homeEligible && homeNotOlder) {
                homePrewarm =
                    PrewarmedHomeSnapshot(
                        homeStamp = repoStamp.toHomeStamp(),
                        epWarmupRevision = epRevAfter,
                        hadWarmEpCache = hadWarmEpCache,
                        data = loaded.data,
                        archiveStamp = archiveStamp,
                    )
                latestHome = loaded.data
            }
            val prevShell = shellPrewarm
            val shellNotOlder =
                prevShell == null || archiveStamp.isAtLeast(prevShell.snapshot.archiveStamp)
            if (!liveShellCommitted && shellNotOlder) {
                shellPrewarm =
                    PrewarmedShellUnreadSnapshot(
                        shellStamp = repoStamp.toShellStamp(),
                        snapshot = shellSnapshot,
                    )
                latestShellUnreadSnapshot = shellSnapshot
            }
        }
    }

    /**
     * One-shot consumption of a matching prewarmed Home snapshot. Always clears any stored prewarm
     * entry (on hit or miss) so cold-start payloads are neither pinned in memory nor served stale.
     */
    fun consumeMatchingHome(
        stamp: HomeStamp,
        epWarmupRevision: Long,
        hasWarmEpCacheNow: Boolean,
        comparisonChanged: Boolean,
    ): Pair<HomeDomainData, ArchiveRevisionStamp>? =
        synchronized(lock) {
            val cached = homePrewarm
            homePrewarm = null
            if (cached == null || comparisonChanged) return null
            val epAligned =
                cached.epWarmupRevision == epWarmupRevision &&
                    (cached.hadWarmEpCache || !hasWarmEpCacheNow)
            if (cached.homeStamp != stamp || !epAligned) return null
            liveHomeCommitted = true
            latestHome = cached.data
            cached.data to cached.archiveStamp
        }

    fun commitLiveHome(data: HomeDomainData) {
        synchronized(lock) {
            liveHomeCommitted = true
            homePrewarm = null
            latestHome = data
        }
    }

    /**
     * One-shot consumption of a matching prewarmed Shell unread snapshot. Always clears any stored
     * prewarm entry so stale counts are never retained or re-served.
     */
    fun consumeMatchingShell(
        stamp: ShellStamp,
        hasOptimisticIds: Boolean,
    ): ShellUnreadSnapshot? =
        synchronized(lock) {
            val cached = shellPrewarm
            shellPrewarm = null
            if (cached == null || hasOptimisticIds) return null
            if (cached.shellStamp != stamp) return null
            liveShellCommitted = true
            latestShellUnreadSnapshot = cached.snapshot
            cached.snapshot
        }

    fun commitLiveShell(snapshot: ShellUnreadSnapshot) {
        synchronized(lock) {
            liveShellCommitted = true
            shellPrewarm = null
            latestShellUnreadSnapshot = snapshot
        }
    }
}

internal fun formatCatalogRevisionStamp(stamp: RepositoryStampRow): String =
    "${stamp.entriesStamp}|${stamp.identsStamp}|${stamp.specsStamp}|" +
        "${stamp.membersStamp}|${stamp.generatorsStamp}|${stamp.logsStamp}|${stamp.comparisonsStamp}"

internal fun RepositoryStampRow.toInboxInputStamp(): InboxInputStamp =
    InboxInputStamp(
        entriesStamp = entriesStamp,
        identsStamp = identsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        logsStamp = logsStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        feedsStamp = feedsStamp,
        entryLinksStamp = entryLinksStamp,
        rebroadcastLinksStamp = rebroadcastLinksStamp,
        rebroadcastCuesStamp = rebroadcastCuesStamp,
    )

internal fun RepositoryStampRow.toBoardsInputStamp(): BoardsInputStamp =
    BoardsInputStamp(
        boardsStamp = boardsStamp,
        boardItemsStamp = boardItemsStamp,
        boardItemStatesStamp = boardItemStatesStamp,
        entriesStamp = entriesStamp,
        identsStamp = identsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        logsStamp = logsStamp,
        statesStamp = statesStamp,
        feedsStamp = feedsStamp,
    )

private class PendingEmission<T>(val value: T)

internal data class StampThrottleEvent<T>(
    val value: T,
    val multiPagePullActive: Boolean,
    val forceFlush: Boolean = false,
)

internal fun <T> Flow<StampThrottleEvent<T>>.throttleDuringMultiPagePullEvents(
    mergePending: (T, T) -> T = { _, next -> next }
): Flow<T> = flow {
    var hasEmittedInitial = false
    var pending: PendingEmission<T>? = null
    collect { event ->
        if (!hasEmittedInitial || !event.multiPagePullActive || event.forceFlush) {
            hasEmittedInitial = true
            val toEmit = pending?.let { mergePending(it.value, event.value) } ?: event.value
            pending = null
            emit(toEmit)
        } else {
            pending = PendingEmission(event.value)
        }
    }
    pending?.let { emit(it.value) }
}

internal fun Flow<RepositoryStampRow>.enforceMonotonicRepositoryStamp(): Flow<RepositoryStampRow> =
    flow {
        var latest: RepositoryStampRow? = null
        collect { next ->
            val merged = latest?.let { prev -> mergeRepositoryStampsMax(prev, next) } ?: next
            latest = merged
            emit(merged)
        }
    }

internal fun mergeRepositoryStampsMax(
    prev: RepositoryStampRow,
    next: RepositoryStampRow,
): RepositoryStampRow =
    RepositoryStampRow(
        entriesStamp = maxOf(prev.entriesStamp, next.entriesStamp),
        identsStamp = maxOf(prev.identsStamp, next.identsStamp),
        specsStamp = maxOf(prev.specsStamp, next.specsStamp),
        membersStamp = maxOf(prev.membersStamp, next.membersStamp),
        generatorsStamp = maxOf(prev.generatorsStamp, next.generatorsStamp),
        logsStamp = maxOf(prev.logsStamp, next.logsStamp),
        comparisonsStamp = maxOf(prev.comparisonsStamp, next.comparisonsStamp),
        statesStamp = maxOf(prev.statesStamp, next.statesStamp),
        contentsStamp = maxOf(prev.contentsStamp, next.contentsStamp),
        feedsStamp = maxOf(prev.feedsStamp, next.feedsStamp),
        boardsStamp = maxOf(prev.boardsStamp, next.boardsStamp),
        boardItemsStamp = maxOf(prev.boardItemsStamp, next.boardItemsStamp),
        boardItemStatesStamp = maxOf(prev.boardItemStatesStamp, next.boardItemStatesStamp),
        feedLinksStamp = maxOf(prev.feedLinksStamp, next.feedLinksStamp),
        entryLinksStamp = maxOf(prev.entryLinksStamp, next.entryLinksStamp),
        rebroadcastLinksStamp = maxOf(prev.rebroadcastLinksStamp, next.rebroadcastLinksStamp),
        rebroadcastCuesStamp = maxOf(prev.rebroadcastCuesStamp, next.rebroadcastCuesStamp),
    )

internal data class ShellStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val membersStamp: Long,
    val feedsStamp: Long,
    val logsStamp: Long,
    val entryLinksStamp: Long = 0L,
    val rebroadcastLinksStamp: Long = 0L,
    val rebroadcastCuesStamp: Long = 0L,
)

internal data class HomeStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val generatorsStamp: Long,
    val feedsStamp: Long,
    val logsStamp: Long,
    val identsStamp: Long,
    val comparisonsStamp: Long,
    val entryLinksStamp: Long = 0L,
    val rebroadcastLinksStamp: Long = 0L,
    val rebroadcastCuesStamp: Long = 0L,
)

internal data class FeedsStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val feedsStamp: Long,
    val logsStamp: Long,
    val feedLinksStamp: Long = 0L,
    val entryLinksStamp: Long = 0L,
    val rebroadcastLinksStamp: Long = 0L,
    val rebroadcastCuesStamp: Long = 0L,
)

internal data class QueueStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val logsStamp: Long,
    val feedsStamp: Long,
    val identsStamp: Long,
    val comparisonsStamp: Long,
    val entryLinksStamp: Long = 0L,
    val rebroadcastLinksStamp: Long = 0L,
    val rebroadcastCuesStamp: Long = 0L,
)

internal data class StarredStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val logsStamp: Long,
    val feedsStamp: Long,
    val identsStamp: Long,
    val entryLinksStamp: Long = 0L,
    val rebroadcastLinksStamp: Long = 0L,
    val rebroadcastCuesStamp: Long = 0L,
)

internal data class OfflineStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val feedsStamp: Long,
    val logsStamp: Long,
    val identsStamp: Long,
    val entryLinksStamp: Long = 0L,
    val rebroadcastLinksStamp: Long = 0L,
    val rebroadcastCuesStamp: Long = 0L,
)

internal data class ReaderStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val feedsStamp: Long,
    val logsStamp: Long,
    val identsStamp: Long,
    val boardsStamp: Long,
    val boardItemsStamp: Long,
    val feedLinksStamp: Long = 0L,
    val entryLinksStamp: Long = 0L,
    val rebroadcastLinksStamp: Long = 0L,
    val rebroadcastCuesStamp: Long = 0L,
)

internal data class PlaybackStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val feedsStamp: Long,
    val logsStamp: Long,
    val identsStamp: Long,
    val entryLinksStamp: Long = 0L,
    val rebroadcastLinksStamp: Long = 0L,
    val rebroadcastCuesStamp: Long = 0L,
)

internal data class EnabledDrawsStamp(
    val generatorsStamp: Long,
    val entriesStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val logsStamp: Long,
    val identsStamp: Long,
)

internal data class EntryContextModalStamp(
    val inboxStamp: InboxInputStamp,
    val boardsStamp: Long,
    val boardItemsStamp: Long,
)

internal data class ModalTargetEntryStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val feedsStamp: Long,
    val logsStamp: Long,
    val identsStamp: Long,
    val entryLinksStamp: Long = 0L,
    val rebroadcastLinksStamp: Long = 0L,
    val rebroadcastCuesStamp: Long = 0L,
)

internal fun QueueStamp.toArchiveRevisionStamp(): ArchiveRevisionStamp =
    ArchiveRevisionStamp(entriesStamp, statesStamp, logsStamp, membersStamp)

internal fun StarredStamp.toArchiveRevisionStamp(): ArchiveRevisionStamp =
    ArchiveRevisionStamp(entriesStamp, statesStamp, logsStamp, membersStamp)

internal fun OfflineStamp.toArchiveRevisionStamp(): ArchiveRevisionStamp =
    ArchiveRevisionStamp(entriesStamp, statesStamp, logsStamp, membersStamp)

internal fun ReaderStamp.toArchiveRevisionStamp(): ArchiveRevisionStamp =
    ArchiveRevisionStamp(entriesStamp, statesStamp, logsStamp, membersStamp)

internal fun RepositoryStampRow.toShellStamp(): ShellStamp =
    ShellStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        membersStamp = membersStamp,
        feedsStamp = feedsStamp,
        logsStamp = logsStamp,
        entryLinksStamp = entryLinksStamp,
        rebroadcastLinksStamp = rebroadcastLinksStamp,
        rebroadcastCuesStamp = rebroadcastCuesStamp,
    )

internal fun RepositoryStampRow.toHomeStamp(): HomeStamp =
    HomeStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        generatorsStamp = generatorsStamp,
        feedsStamp = feedsStamp,
        logsStamp = logsStamp,
        identsStamp = identsStamp,
        comparisonsStamp = comparisonsStamp,
        entryLinksStamp = entryLinksStamp,
        rebroadcastLinksStamp = rebroadcastLinksStamp,
        rebroadcastCuesStamp = rebroadcastCuesStamp,
    )

internal fun RepositoryStampRow.toFeedsStamp(): FeedsStamp =
    FeedsStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        feedsStamp = feedsStamp,
        logsStamp = logsStamp,
        feedLinksStamp = feedLinksStamp,
        entryLinksStamp = entryLinksStamp,
        rebroadcastLinksStamp = rebroadcastLinksStamp,
        rebroadcastCuesStamp = rebroadcastCuesStamp,
    )

internal fun RepositoryStampRow.toQueueStamp(): QueueStamp =
    QueueStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        logsStamp = logsStamp,
        feedsStamp = feedsStamp,
        identsStamp = identsStamp,
        comparisonsStamp = comparisonsStamp,
        entryLinksStamp = entryLinksStamp,
        rebroadcastLinksStamp = rebroadcastLinksStamp,
        rebroadcastCuesStamp = rebroadcastCuesStamp,
    )

internal fun RepositoryStampRow.toStarredStamp(): StarredStamp =
    StarredStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        logsStamp = logsStamp,
        feedsStamp = feedsStamp,
        identsStamp = identsStamp,
        entryLinksStamp = entryLinksStamp,
        rebroadcastLinksStamp = rebroadcastLinksStamp,
        rebroadcastCuesStamp = rebroadcastCuesStamp,
    )

internal fun RepositoryStampRow.toOfflineStamp(): OfflineStamp =
    OfflineStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        feedsStamp = feedsStamp,
        logsStamp = logsStamp,
        identsStamp = identsStamp,
        entryLinksStamp = entryLinksStamp,
        rebroadcastLinksStamp = rebroadcastLinksStamp,
        rebroadcastCuesStamp = rebroadcastCuesStamp,
    )

internal fun RepositoryStampRow.toReaderStamp(): ReaderStamp =
    ReaderStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        feedsStamp = feedsStamp,
        logsStamp = logsStamp,
        identsStamp = identsStamp,
        boardsStamp = boardsStamp,
        boardItemsStamp = boardItemsStamp,
        feedLinksStamp = feedLinksStamp,
        entryLinksStamp = entryLinksStamp,
        rebroadcastLinksStamp = rebroadcastLinksStamp,
        rebroadcastCuesStamp = rebroadcastCuesStamp,
    )

internal fun RepositoryStampRow.toSearchStamp(): RepositoryStampRow =
    copy(boardsStamp = 0L, boardItemsStamp = 0L, boardItemStatesStamp = 0L)

internal fun RepositoryStampRow.toSettingsStamp(): RepositoryStampRow =
    copy(boardItemStatesStamp = 0L, comparisonsStamp = 0L)

internal fun RepositoryStampRow.toPlaybackStamp(): PlaybackStamp =
    PlaybackStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        feedsStamp = feedsStamp,
        logsStamp = logsStamp,
        identsStamp = identsStamp,
        entryLinksStamp = entryLinksStamp,
        rebroadcastLinksStamp = rebroadcastLinksStamp,
        rebroadcastCuesStamp = rebroadcastCuesStamp,
    )

internal fun RepositoryStampRow.toEnabledDrawsStamp(): EnabledDrawsStamp =
    EnabledDrawsStamp(
        generatorsStamp = generatorsStamp,
        entriesStamp = entriesStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        logsStamp = logsStamp,
        identsStamp = identsStamp,
    )

internal fun RepositoryStampRow.toEntryContextModalStamp(): EntryContextModalStamp =
    EntryContextModalStamp(
        inboxStamp = toInboxInputStamp(),
        boardsStamp = boardsStamp,
        boardItemsStamp = boardItemsStamp,
    )

internal fun RepositoryStampRow.toModalTargetEntryStamp(): ModalTargetEntryStamp =
    ModalTargetEntryStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        feedsStamp = feedsStamp,
        logsStamp = logsStamp,
        identsStamp = identsStamp,
        entryLinksStamp = entryLinksStamp,
        rebroadcastLinksStamp = rebroadcastLinksStamp,
        rebroadcastCuesStamp = rebroadcastCuesStamp,
    )
