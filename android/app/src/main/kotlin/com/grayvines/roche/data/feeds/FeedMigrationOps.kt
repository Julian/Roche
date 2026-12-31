package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.SYNC_MAX_URL_LEN
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.feedNaturalKey
import com.grayvines.roche.core.isArxivPaperUrl
import com.grayvines.roche.core.isArxivUrl
import com.grayvines.roche.core.isSubscriptionWrapperUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.FeedPollMigrationResult
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.migrateFeedUrlForPollInTx
import com.grayvines.roche.data.remote.PublicWebFetcher
import java.net.URI
import kotlinx.coroutines.withTimeoutOrNull

private const val FEED_MIGRATION_LOG_TAG = "FeedMigrationOps"
private const val ITUNES_MIGRATION_VERIFY_TIMEOUT_MS = 10_000L
private const val MAX_MIGRATION_GUARD_FEEDS = 2_048
private const val MIGRATION_GUARD_TTL_MS = 24L * 60L * 60L * 1_000L
private const val MAX_TRACKED_MIGRATED_URLS_PER_FEED = 8
private const val MAX_MIGRATIONS_PER_WINDOW = 8
private const val GUARD_INITIAL_CAPACITY = 16
private const val GUARD_LOAD_FACTOR = 0.75f

private class FeedMigrationHistoryEntry(
    val createdAtMs: Long,
    val recentSources: MutableList<String>,
    var migrationCount: Int,
)

/**
 * Bounded in-memory per-feed guard preventing circular 301/308 or `<itunes:new-feed-url>`
 * migrations (`A <-> B` or rapid redirect storms) from ping-ponging across polls.
 */
internal class FeedMigrationLoopGuard(
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = MIGRATION_GUARD_TTL_MS,
    private val maxFeeds: Int = MAX_MIGRATION_GUARD_FEEDS,
) {
    private val lock = Any()
    private val history =
        LinkedHashMap<String, FeedMigrationHistoryEntry>(
            GUARD_INITIAL_CAPACITY,
            GUARD_LOAD_FACTOR,
            true,
        )

    fun wouldLoop(feedId: String, targetNaturalKey: String): Boolean =
        synchronized(lock) {
            val entry = getFreshEntryLocked(feedId) ?: return false
            entry.migrationCount >= MAX_MIGRATIONS_PER_WINDOW ||
                entry.recentSources.any { it == targetNaturalKey }
        }

    fun recordMigratedFrom(feedId: String, oldNaturalKey: String) {
        synchronized(lock) {
            val now = clockMs()
            val entry =
                getFreshEntryLocked(feedId)
                    ?: FeedMigrationHistoryEntry(
                            createdAtMs = now,
                            recentSources = ArrayList(),
                            migrationCount = 0,
                        )
                        .also {
                            evictIfFullLocked()
                            history[feedId] = it
                        }
            entry.migrationCount += 1
            if (oldNaturalKey !in entry.recentSources) {
                if (entry.recentSources.size >= MAX_TRACKED_MIGRATED_URLS_PER_FEED) {
                    entry.recentSources.removeAt(0)
                }
                entry.recentSources.add(oldNaturalKey)
            }
        }
    }

    fun clear(feedId: String) {
        synchronized(lock) { history.remove(feedId) }
    }

    private fun getFreshEntryLocked(feedId: String): FeedMigrationHistoryEntry? {
        val entry = history[feedId] ?: return null
        return if (clockMs() - entry.createdAtMs >= ttlMs) {
            history.remove(feedId)
            null
        } else {
            entry
        }
    }

    private fun evictIfFullLocked() {
        while (history.size >= maxFeeds) {
            val eldestKey = history.entries.firstOrNull()?.key ?: break
            history.remove(eldestKey)
        }
    }
}

internal val defaultFeedMigrationLoopGuard = FeedMigrationLoopGuard()

internal fun isValidArxivMigrationPath(url: String): Boolean {
    val path = runCatching { URI.create(url).path.orEmpty() }.getOrDefault("")
    if (isArxivPaperUrl(url) || path.endsWith(".pdf", ignoreCase = true)) return false
    return path.startsWith("/rss/") ||
        path.startsWith("/atom/") ||
        path == "/api/query" ||
        path == "/rss" ||
        path == "/atom"
}

internal fun validateFeedMigrationTargetUrl(feed: FeedRow, rawUrl: String): String? {
    val candidate = rawUrl.trim().substringBefore('#')
    val basicValid =
        candidate.isNotEmpty() &&
            candidate.length <= SYNC_MAX_URL_LEN &&
            candidate.none(Char::isWhitespace) &&
            isSyncablePublicUrl(candidate) &&
            !isSubscriptionWrapperUrl(candidate)
    if (!basicValid) return null
    val typeAllowed =
        when {
            feed.feedType.equals(FEED_TYPE_YOUTUBE, ignoreCase = true) -> false
            feed.feedType.equals(FEED_TYPE_ARXIV, ignoreCase = true) ->
                isArxivUrl(candidate) && isValidArxivMigrationPath(candidate)
            else -> true
        }
    if (!typeAllowed) return null
    val sameUrl =
        canonicalizeSyncUrl(feed.url) == canonicalizeSyncUrl(candidate) ||
            feedNaturalKey(feed.url) == feedNaturalKey(candidate)
    return candidate.takeUnless { sameUrl }
}

internal suspend fun verifyItunesNewFeedUrl(
    feed: FeedRow,
    targetUrl: String,
    publicWebFetcher: PublicWebFetcher,
): Boolean {
    val payload =
        withTimeoutOrNull(ITUNES_MIGRATION_VERIFY_TIMEOUT_MS) {
            publicWebFetcher.fetchFeedPayload(targetUrl).getOrNull()
        } ?: return false
    val oldNatKey = feedNaturalKey(feed.url)
    val redirectsBackToOrigin =
        payload.finalUrl?.let(::feedNaturalKey) == oldNatKey ||
            payload.permanentRedirectUrl?.let(::feedNaturalKey) == oldNatKey
    if (redirectsBackToOrigin) return false
    val effectiveTargetUrl = payload.finalUrl?.takeIf { it.isNotBlank() } ?: targetUrl
    val parsed = runCatching {
        LocalFeedPoller.parseFeedXml(
            xml = payload.body,
            feedUrl = effectiveTargetUrl,
            feedType = feed.feedType,
        )
    }
        .getOrNull()
    if (parsed == null) return false
    val pointsBack =
        parsed.newFeedUrl?.let { backUrl -> feedNaturalKey(backUrl) == oldNatKey } == true
    return !pointsBack
}

internal suspend fun maybePersistPollFeedMigration(
    dao: RocheDao,
    writeLock: DbWriteLock,
    feed: FeedRow,
    publicWebFetcher: PublicWebFetcher,
    xmlNewFeedUrl: String?,
    permanentRedirectUrl: String?,
    nowIso: String,
    nodeId: String,
    loopGuard: FeedMigrationLoopGuard = defaultFeedMigrationLoopGuard,
): String? {
    val verifiedItunesTarget =
        xmlNewFeedUrl
            ?.let { validateFeedMigrationTargetUrl(feed, it) }
            ?.takeIf { verifyItunesNewFeedUrl(feed, it, publicWebFetcher) }
    val targetUrl =
        verifiedItunesTarget
            ?: permanentRedirectUrl?.let { validateFeedMigrationTargetUrl(feed, it) }
            ?: return null
    val targetNatKey = feedNaturalKey(targetUrl)
    if (loopGuard.wouldLoop(feed.id, targetNatKey)) {
        RocheLog.warn(
            FEED_MIGRATION_LOG_TAG,
            "Skipping circular permanent feed URL migration for ${feed.id}",
        )
        return null
    }
    val oldNatKey = feedNaturalKey(feed.url)
    val outcome =
        writeLock.withBackgroundWriteTx(dao) {
            dao.migrateFeedUrlForPollInTx(
                feedId = feed.id,
                expectedCurrentUrl = feed.url,
                newFeedUrl = targetUrl,
                nowIso = nowIso,
                nodeId = nodeId,
            )
        }
    return if (outcome == FeedPollMigrationResult.MIGRATED) {
        loopGuard.recordMigratedFrom(feed.id, oldNatKey)
        targetUrl
    } else {
        null
    }
}
