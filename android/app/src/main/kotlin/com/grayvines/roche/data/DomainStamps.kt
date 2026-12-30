package com.grayvines.roche.data

import com.grayvines.roche.data.boards.ProjectedBoardsSnapshot
import com.grayvines.roche.data.boards.RawBoardTables
import com.grayvines.roche.data.local.FeedStatsRow
import com.grayvines.roche.data.local.RepositoryStampRow
import com.grayvines.roche.model.TagItem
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

    fun maxWith(other: InboxInputStamp): InboxInputStamp =
        InboxInputStamp(
            entriesStamp = maxOf(entriesStamp, other.entriesStamp),
            identsStamp = maxOf(identsStamp, other.identsStamp),
            specsStamp = maxOf(specsStamp, other.specsStamp),
            membersStamp = maxOf(membersStamp, other.membersStamp),
            logsStamp = maxOf(logsStamp, other.logsStamp),
            statesStamp = maxOf(statesStamp, other.statesStamp),
            contentsStamp = maxOf(contentsStamp, other.contentsStamp),
            feedsStamp = maxOf(feedsStamp, other.feedsStamp),
            entryLinksStamp = maxOf(entryLinksStamp, other.entryLinksStamp),
            rebroadcastLinksStamp = maxOf(rebroadcastLinksStamp, other.rebroadcastLinksStamp),
            rebroadcastCuesStamp = maxOf(rebroadcastCuesStamp, other.rebroadcastCuesStamp),
        )

    fun toArchiveRevisionStamp(): ArchiveRevisionStamp =
        ArchiveRevisionStamp(
            entriesStamp = entriesStamp,
            statesStamp = statesStamp,
            logsStamp = logsStamp,
            membersStamp = membersStamp,
        )

    fun toLightweightFeedsStamp(): LightweightFeedsStamp =
        LightweightFeedsStamp(feedsStamp = feedsStamp, entriesStamp = entriesStamp)

    fun toFeedStatsStamp(): FeedStatsStamp =
        FeedStatsStamp(
            entriesStamp = entriesStamp,
            statesStamp = statesStamp,
            contentsStamp = contentsStamp,
            specsStamp = specsStamp,
            membersStamp = membersStamp,
            feedsStamp = feedsStamp,
            logsStamp = logsStamp,
            entryLinksStamp = entryLinksStamp,
            rebroadcastLinksStamp = rebroadcastLinksStamp,
        )

    fun toFeedAffinityStamp(): FeedAffinityStamp =
        FeedAffinityStamp(
            entriesStamp = entriesStamp,
            contentsStamp = contentsStamp,
            specsStamp = specsStamp,
            membersStamp = membersStamp,
            feedsStamp = feedsStamp,
            logsStamp = logsStamp,
            entryLinksStamp = entryLinksStamp,
            rebroadcastLinksStamp = rebroadcastLinksStamp,
        )

    fun toTagUnreadStamp(): TagUnreadStamp =
        TagUnreadStamp(
            entriesStamp = entriesStamp,
            specsStamp = specsStamp,
            membersStamp = membersStamp,
            logsStamp = logsStamp,
            statesStamp = statesStamp,
            contentsStamp = contentsStamp,
            entryLinksStamp = entryLinksStamp,
            rebroadcastLinksStamp = rebroadcastLinksStamp,
        )
}

internal data class FeedStatsStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val feedsStamp: Long,
    val logsStamp: Long,
    val entryLinksStamp: Long = 0L,
    val rebroadcastLinksStamp: Long = 0L,
) {
    fun isAtLeast(other: FeedStatsStamp): Boolean =
        entriesStamp >= other.entriesStamp &&
            statesStamp >= other.statesStamp &&
            contentsStamp >= other.contentsStamp &&
            specsStamp >= other.specsStamp &&
            membersStamp >= other.membersStamp &&
            feedsStamp >= other.feedsStamp &&
            logsStamp >= other.logsStamp &&
            entryLinksStamp >= other.entryLinksStamp &&
            rebroadcastLinksStamp >= other.rebroadcastLinksStamp

    fun toFeedAffinityStamp(): FeedAffinityStamp =
        FeedAffinityStamp(
            entriesStamp = entriesStamp,
            contentsStamp = contentsStamp,
            specsStamp = specsStamp,
            membersStamp = membersStamp,
            feedsStamp = feedsStamp,
            logsStamp = logsStamp,
            entryLinksStamp = entryLinksStamp,
            rebroadcastLinksStamp = rebroadcastLinksStamp,
        )
}

/**
 * Structural/consumption subset of [FeedStatsStamp] omitting `statesStamp`. Inbox only renders Feed
 * Affinity on unread rows (`entry.isNew`), where `unreadCount >= 1` guarantees
 * `unreadCount.coerceAtMost(1) == 1`; omitting `statesStamp` avoids re-running `FEED_STATS_SQL` on
 * every Inbox swipe/dismiss/progress mutation while still refreshing on consumption, feed polls,
 * feed edits, and link updates.
 */
internal data class FeedAffinityStamp(
    val entriesStamp: Long,
    val contentsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val feedsStamp: Long,
    val logsStamp: Long,
    val entryLinksStamp: Long = 0L,
    val rebroadcastLinksStamp: Long = 0L,
) {
    fun isAtLeast(other: FeedAffinityStamp): Boolean =
        entriesStamp >= other.entriesStamp &&
            contentsStamp >= other.contentsStamp &&
            specsStamp >= other.specsStamp &&
            membersStamp >= other.membersStamp &&
            feedsStamp >= other.feedsStamp &&
            logsStamp >= other.logsStamp &&
            entryLinksStamp >= other.entryLinksStamp &&
            rebroadcastLinksStamp >= other.rebroadcastLinksStamp
}

internal data class CachedFeedStatsEntry(
    val stamp: FeedStatsStamp,
    val statsById: Map<String, FeedStatsRow>,
)

/**
 * Stamp-keyed in-memory cache of per-feed stats (`unreadCount`, `consumedCount`, `entryCount`,
 * `latestEntryAt`) shared across Feeds, Search, and deferred Inbox Feed Affinity hydration so
 * `FEED_STATS_SQL` is never re-executed at the same DB revision.
 */
internal class FeedStatsCache {
    private val lock = Any()
    private var activeStamp: FeedStatsStamp? = null
    private var statsById: Map<String, FeedStatsRow>? = null

    fun get(stamp: FeedStatsStamp): Map<String, FeedStatsRow>? =
        synchronized(lock) { if (activeStamp == stamp) statsById else null }

    fun getEntryAtLeast(minStamp: FeedStatsStamp): CachedFeedStatsEntry? =
        synchronized(lock) {
            val current = activeStamp ?: return null
            val stats = statsById ?: return null
            if (current.isAtLeast(minStamp)) CachedFeedStatsEntry(current, stats) else null
        }

    fun getAtLeast(minStamp: FeedStatsStamp): Map<String, FeedStatsRow>? =
        getEntryAtLeast(minStamp)?.statsById

    fun getEntryForAffinity(minStamp: FeedAffinityStamp): CachedFeedStatsEntry? =
        synchronized(lock) {
            val current = activeStamp ?: return null
            val stats = statsById ?: return null
            if (current.toFeedAffinityStamp().isAtLeast(minStamp)) {
                CachedFeedStatsEntry(current, stats)
            } else {
                null
            }
        }

    fun getForAffinity(minStamp: FeedAffinityStamp): Map<String, FeedStatsRow>? =
        getEntryForAffinity(minStamp)?.statsById

    fun put(stamp: FeedStatsStamp, stats: Map<String, FeedStatsRow>) {
        synchronized(lock) {
            val prev = activeStamp
            if (prev != null && !stamp.isAtLeast(prev)) return
            activeStamp = stamp
            statsById = stats
        }
    }
}

internal data class LightweightFeedsStamp(
    val feedsStamp: Long,
    val entriesStamp: Long,
) {
    fun isAtLeast(other: LightweightFeedsStamp): Boolean =
        feedsStamp >= other.feedsStamp && entriesStamp >= other.entriesStamp
}

internal data class TagUnreadStamp(
    val entriesStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val logsStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val entryLinksStamp: Long,
    val rebroadcastLinksStamp: Long,
) {
    fun isAtLeast(other: TagUnreadStamp): Boolean =
        entriesStamp >= other.entriesStamp &&
            specsStamp >= other.specsStamp &&
            membersStamp >= other.membersStamp &&
            logsStamp >= other.logsStamp &&
            statesStamp >= other.statesStamp &&
            contentsStamp >= other.contentsStamp &&
            entryLinksStamp >= other.entryLinksStamp &&
            rebroadcastLinksStamp >= other.rebroadcastLinksStamp
}

/**
 * Stamp-keyed in-memory cache for lightweight Inbox feeds (`feedsStamp`, `entriesStamp`) and tags
 * with unread counts ([TagUnreadStamp]). Avoids re-querying and re-sorting 400+ feeds on every
 * pagination, filter/format/scope switch, or single-item triage mutation (`entry_state` changes
 * leave `feedsStamp` + `entriesStamp` unchanged).
 */
internal class LightweightInboxMetadataCache {
    private val lock = Any()
    private var feedsStamp: LightweightFeedsStamp? = null
    private var cachedFeeds: LightweightFeedsData? = null
    private var tagsStamp: TagUnreadStamp? = null
    private var cachedTags: List<TagItem>? = null

    fun getFeeds(stamp: LightweightFeedsStamp): LightweightFeedsData? =
        synchronized(lock) { if (feedsStamp == stamp) cachedFeeds else null }

    fun putFeeds(stamp: LightweightFeedsStamp, data: LightweightFeedsData) {
        synchronized(lock) {
            val prev = feedsStamp
            if (prev != null && !stamp.isAtLeast(prev)) return
            feedsStamp = stamp
            cachedFeeds = data
        }
    }

    fun getTags(stamp: TagUnreadStamp): List<TagItem>? =
        synchronized(lock) { if (tagsStamp == stamp) cachedTags else null }

    fun putTags(stamp: TagUnreadStamp, tags: List<TagItem>) {
        synchronized(lock) {
            val prev = tagsStamp
            if (prev != null && !stamp.isAtLeast(prev)) return
            tagsStamp = stamp
            cachedTags = tags
        }
    }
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

    fun get(
        stamp: InboxInputStamp,
        scope: InboxBatchDismissScopeKey,
    ): CachedInboxBatchDismissSummary? =
        synchronized(lock) {
            if (activeStamp != stamp) return null
            val hit = byScope[scope] ?: return null
            if (isExpired(hit, nowMillis())) {
                byScope.remove(scope)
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
            }
            latestArchiveStamp = latestArchiveStamp.maxWith(archiveStamp)
            byScope.remove(scope)
            byScope[scope] = entry
            if (byScope.size > MAX_BATCH_DISMISS_SUMMARY_CACHE_ENTRIES) {
                val eldest = byScope.entries.iterator().next().key
                byScope.remove(eldest)
            }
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
                byScope.remove(scope)
                null
            } else {
                val effectiveMin = minArchiveStamp.maxWith(latestArchiveStamp)
                entry.takeIf { effectiveMin.isZero || it.archiveStamp.isAtLeast(effectiveMin) }
            }
        }

    private fun isExpired(entry: CachedInboxBatchDismissSummary, now: Long): Boolean =
        abs(now - entry.computedAtEpochMillis) >= MAX_BATCH_DISMISS_SUMMARY_AGE_MS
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
    private var inboxPrewarm: InboxWindowEmission? = null
    private var liveHomeCommitted = false
    private var liveShellCommitted = false
    private var liveInboxCommitted = false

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

    fun recordInboxPrewarm(
        emission: InboxWindowEmission,
        minArchiveStamp: ArchiveRevisionStamp,
        minInputStamp: InboxInputStamp?,
    ): Boolean =
        synchronized(lock) {
            if (liveInboxCommitted) return false
            if (!minArchiveStamp.isZero && !emission.archiveStamp.isAtLeast(minArchiveStamp)) {
                return false
            }
            if (minInputStamp != null && !emission.inputStamp.isAtLeast(minInputStamp)) {
                return false
            }
            val prev = inboxPrewarm
            if (prev != null && !emission.inputStamp.isAtLeast(prev.inputStamp)) {
                return false
            }
            inboxPrewarm = emission
            true
        }

    fun peekValidPrewarmedInbox(
        minArchiveStamp: ArchiveRevisionStamp,
        minInputStamp: InboxInputStamp?,
    ): InboxWindowEmission? =
        synchronized(lock) {
            val cached = inboxPrewarm ?: return null
            val staleArchive =
                !minArchiveStamp.isZero && !cached.archiveStamp.isAtLeast(minArchiveStamp)
            val staleInput = minInputStamp != null && !cached.inputStamp.isAtLeast(minInputStamp)
            if (liveInboxCommitted || staleArchive || staleInput) {
                inboxPrewarm = null
                null
            } else {
                cached
            }
        }

    /**
     * One-shot consumption of a matching prewarmed default Inbox window. Always clears any stored
     * prewarm entry and marks live Inbox committed so background prewarm can never resurrect stale
     * snapshots after Inbox has been subscribed.
     */
    fun consumeMatchingInbox(
        query: InboxWindowQuery,
        stamp: InboxInputStamp,
    ): InboxWindowEmission? =
        synchronized(lock) {
            val cached = inboxPrewarm
            inboxPrewarm = null
            liveInboxCommitted = true
            if (cached == null || cached.query != query || cached.inputStamp != stamp) {
                null
            } else {
                cached
            }
        }

    fun markLiveInboxCommitted() {
        synchronized(lock) {
            liveInboxCommitted = true
            inboxPrewarm = null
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

internal fun RepositoryStampRow.toFeedStatsStamp(): FeedStatsStamp =
    FeedStatsStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        feedsStamp = feedsStamp,
        logsStamp = logsStamp,
        entryLinksStamp = entryLinksStamp,
        rebroadcastLinksStamp = rebroadcastLinksStamp,
    )

internal fun RepositoryStampRow.toFeedAffinityStamp(): FeedAffinityStamp =
    FeedAffinityStamp(
        entriesStamp = entriesStamp,
        contentsStamp = contentsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        feedsStamp = feedsStamp,
        logsStamp = logsStamp,
        entryLinksStamp = entryLinksStamp,
        rebroadcastLinksStamp = rebroadcastLinksStamp,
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
