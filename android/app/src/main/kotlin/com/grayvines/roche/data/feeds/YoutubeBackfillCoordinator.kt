package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.buildYoutubePlaylistUrl
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.canonicalizeUrlMatchKey
import com.grayvines.roche.core.extractYoutubeFeedChannelId
import com.grayvines.roche.core.extractYoutubePlaylistId
import com.grayvines.roche.core.formatUtcMillisIso
import com.grayvines.roche.core.isPlaceholderFeedTitle
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.boards.resolveDedupEntryIdInDao
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.updateFeedThumbnailIfMissingInTx
import com.grayvines.roche.data.local.updateFeedTitleIfPlaceholderInTx
import com.grayvines.roche.data.missingFeedError
import com.grayvines.roche.data.remote.ApiProtocolException
import com.grayvines.roche.data.remote.BotChallengeException
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.ResponseTooLargeException
import java.io.IOException
import java.time.Instant
import java.time.temporal.ChronoUnit
import javax.net.ssl.SSLException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

const val DEFAULT_YT_BACKFILL_MAX_PAGES = 3
private const val MAX_SKIPPED_KNOWN_PAGES = 10
internal const val DEFAULT_YT_BACKFILL_PAGE_DELAY_MS = 200L
private const val YT_BACKFILL_RETRY_DELAY_1_MS = 250L
private const val YT_BACKFILL_RETRY_DELAY_2_MS = 750L
internal val DEFAULT_YT_BACKFILL_RETRY_DELAYS_MS =
    listOf(YT_BACKFILL_RETRY_DELAY_1_MS, YT_BACKFILL_RETRY_DELAY_2_MS)
private const val HTTP_REQUEST_TIMEOUT = 408
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_SERVER_ERROR_START = 500
private const val HTTP_SERVER_ERROR_END = 599

data class YoutubeBackfillCursor(
    val continuation: String?,
    val apiKey: String?,
    val clientVersion: String?,
    val hasMore: Boolean,
    val lastFailed: Boolean = false,
    val autoPaused: Boolean = false,
    val oldestPublishedAt: Instant? = null,
    val feedUrl: String? = null,
    val includeShorts: Boolean? = null,
)

data class YoutubeBackfillResult(
    val pagesFetched: Int,
    val videosSeen: Int,
    val inserted: Int,
    val existing: Int,
    val skippedShorts: Int,
    val cursor: YoutubeBackfillCursor,
    val linked: Int = 0,
    val aborted: Boolean = false,
)

internal class YoutubeBackfillPartialFailureException(
    cause: Throwable,
    val progressedCursor: YoutubeBackfillCursor,
) : Exception(cause.message ?: "YouTube backfill failed", cause)

internal data class YoutubeBrowseTarget(
    val initialUrl: String,
    val isPlaylist: Boolean,
    val defaultAuthor: String?,
)

private data class BackfillPageOutcome(
    val page: YoutubeBrowsePage,
    val nextCursor: YoutubeBackfillCursor,
    val channelAvatarUrl: String? = null,
)

private data class PersistedBackfillStats(
    val inserted: Int,
    val linked: Int,
    val existing: Int,
    val skippedShorts: Int,
    val mutated: Boolean,
    val oldestPublishedAt: Instant? = null,
    val aborted: Boolean = false,
)

internal fun YoutubeBackfillCursor.matchesFeed(
    feedUrl: String,
    includeShorts: Boolean,
): Boolean =
    (this.feedUrl == null || canonicalizeSyncUrl(this.feedUrl) == canonicalizeSyncUrl(feedUrl)) &&
        (this.includeShorts == null || this.includeShorts == includeShorts)

internal fun Map<String, YoutubeBackfillCursor>.cursorForFeed(
    feedId: String,
    feedUrl: String,
    includeShorts: Boolean,
): YoutubeBackfillCursor? = this[feedId]?.takeIf { it.matchesFeed(feedUrl, includeShorts) }

internal class YoutubeBackfillCoordinator(
    private val database: RocheDatabase,
    private val publicWebFetcher: PublicWebFetcher,
    private val localPeerIdProvider: suspend () -> String,
    private val mutationNotifier: LocalMutationNotifier,
    private val clock: () -> Instant = { Instant.now().truncatedTo(ChronoUnit.SECONDS) },
    private val computationDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val pageDelayMs: Long = DEFAULT_YT_BACKFILL_PAGE_DELAY_MS,
    private val retryDelaysMs: List<Long> = DEFAULT_YT_BACKFILL_RETRY_DELAYS_MS,
) {
    suspend fun backfillYoutubeFeed(
        feedId: String,
        cursor: YoutubeBackfillCursor? = null,
        maxPages: Int = DEFAULT_YT_BACKFILL_MAX_PAGES,
        skipKnownPages: Boolean = true,
    ): YoutubeBackfillResult =
        withContext(computationDispatcher) {
            require(maxPages > 0) { "maxPages must be positive" }
            val dao = database.dao()
            val feed = dao.getFeedById(feedId) ?: missingFeedError(feedId)
            val target = resolveYoutubeBrowseTarget(feed)
            val matchingCursor = cursor?.takeIf { it.matchesFeed(feed.url, feed.includeShorts) }
            if (matchingCursor != null && !matchingCursor.hasMore) {
                YoutubeBackfillResult(
                    pagesFetched = 0,
                    videosSeen = 0,
                    inserted = 0,
                    existing = 0,
                    skippedShorts = 0,
                    cursor = matchingCursor,
                )
            } else {
                executeBackfillLoop(
                    feed = feed,
                    target = target,
                    initialCursor = matchingCursor,
                    maxPages = maxPages,
                    skipKnownPages = skipKnownPages,
                )
            }
        }

    private class BackfillLoopState(
        var target: YoutubeBrowseTarget,
        var cursor: YoutubeBackfillCursor?,
        val feedUrl: String,
        val includeShorts: Boolean,
    ) {
        val seenTokens = HashSet<String>()
        var oldestPublishedAt: Instant? = if (target.isPlaylist) null else cursor?.oldestPublishedAt
        var pagesFetched = 0
        var productivePages = 0
        var skippedKnownPages = 0
        var videosSeen = 0
        var totalInserted = 0
        var totalLinked = 0
        var totalExisting = 0
        var totalSkippedShorts = 0
        var anyMutated = false
        var keepGoing = true
        var aborted = false

        fun applyPage(
            fetched: BackfillPageOutcome,
            stats: PersistedBackfillStats,
            skipKnownPages: Boolean,
        ) {
            pagesFetched++
            videosSeen += fetched.page.videos.size
            target = promoteBackfillDefaultAuthor(target, feedUrl, fetched.page)
            oldestPublishedAt = stats.oldestPublishedAt
            totalInserted += stats.inserted
            totalLinked += stats.linked
            totalExisting += stats.existing
            totalSkippedShorts += stats.skippedShorts
            anyMutated = anyMutated || stats.mutated
            cursor =
                fetched.nextCursor.copy(
                    oldestPublishedAt = if (fetched.nextCursor.hasMore) oldestPublishedAt else null,
                    feedUrl = feedUrl,
                    includeShorts = includeShorts,
                )
            if (stats.inserted > 0 || stats.linked > 0 || !skipKnownPages) {
                productivePages++
            } else {
                skippedKnownPages++
            }
            keepGoing = fetched.nextCursor.hasMore && skippedKnownPages < MAX_SKIPPED_KNOWN_PAGES
        }

        fun toResult(): YoutubeBackfillResult =
            YoutubeBackfillResult(
                pagesFetched = pagesFetched,
                videosSeen = videosSeen,
                inserted = totalInserted,
                existing = totalExisting,
                skippedShorts = totalSkippedShorts,
                cursor = cursor ?: exhaustedCursor(null, feedUrl, includeShorts),
                linked = totalLinked,
                aborted = aborted,
            )
    }

    private suspend fun executeBackfillLoop(
        feed: FeedRow,
        target: YoutubeBrowseTarget,
        initialCursor: YoutubeBackfillCursor?,
        maxPages: Int,
        skipKnownPages: Boolean,
    ): YoutubeBackfillResult {
        val nodeId = localPeerIdProvider().ifBlank { DEFAULT_LOCAL_HLC_NODE }
        val expectedCanonUrl = canonicalizeSyncUrl(feed.url)
        val markDirty = isSyncablePublicUrl(feed.url)
        val needsChannelAvatar = !target.isPlaylist && feed.thumbnailUrl.isNullOrBlank()
        val batchNow = clock()
        val state =
            BackfillLoopState(
                target = target,
                cursor = initialCursor,
                feedUrl = feed.url,
                includeShorts = feed.includeShorts,
            )

        try {
            runBackfillPages(
                feed = feed,
                expectedCanonUrl = expectedCanonUrl,
                state = state,
                initialCursor = initialCursor,
                maxPages = maxPages,
                skipKnownPages = skipKnownPages,
                needsChannelAvatar = needsChannelAvatar,
                batchNow = batchNow,
                markDirty = markDirty,
                nodeId = nodeId,
            )
        } finally {
            if (state.anyMutated) {
                mutationNotifier.notifyLocalMutation()
            }
        }
        return state.toResult()
    }

    private suspend fun runBackfillPages(
        feed: FeedRow,
        expectedCanonUrl: String,
        state: BackfillLoopState,
        initialCursor: YoutubeBackfillCursor?,
        maxPages: Int,
        skipKnownPages: Boolean,
        needsChannelAvatar: Boolean,
        batchNow: Instant,
        markDirty: Boolean,
        nodeId: String,
    ) {
        while (state.keepGoing && state.productivePages < maxPages) {
            val liveFeed = database.dao().getFeedById(feed.id)
            if (!feedMatchesBackfillIdentity(liveFeed, expectedCanonUrl, feed.includeShorts)) {
                state.aborted = true
                state.keepGoing = false
            } else {
                if (state.pagesFetched > 0 && pageDelayMs > 0L) {
                    delay(pageDelayMs)
                }
                val fetchResult = runSuspendCatching {
                    withBackfillRetries {
                        fetchNextPage(state, needsChannelAvatar, batchNow)
                    }
                }
                val fetchErr = fetchResult.exceptionOrNull()
                if (fetchErr != null) {
                    handlePageFetchFailure(state, initialCursor, fetchErr)
                } else {
                    handleFetchedPage(
                        feed = feed,
                        expectedCanonUrl = expectedCanonUrl,
                        state = state,
                        fetched = fetchResult.getOrNull(),
                        skipKnownPages = skipKnownPages,
                        markDirty = markDirty,
                        nodeId = nodeId,
                    )
                }
            }
        }
    }

    private fun handlePageFetchFailure(
        state: BackfillLoopState,
        initialCursor: YoutubeBackfillCursor?,
        error: Throwable,
    ) {
        if (state.pagesFetched == 0) throw error
        if (state.totalInserted + state.totalLinked > 0) {
            state.keepGoing = false
            return
        }
        val progressed =
            state.cursor ?: exhaustedCursor(initialCursor, state.feedUrl, state.includeShorts)
        throw YoutubeBackfillPartialFailureException(error, progressed)
    }

    private suspend fun handleFetchedPage(
        feed: FeedRow,
        expectedCanonUrl: String,
        state: BackfillLoopState,
        fetched: BackfillPageOutcome?,
        skipKnownPages: Boolean,
        markDirty: Boolean,
        nodeId: String,
    ) {
        if (fetched == null) {
            state.cursor = exhaustedCursor(state.cursor, state.feedUrl, state.includeShorts)
            state.keepGoing = false
            return
        }
        val stats =
            persistPageVideos(
                feedId = feed.id,
                expectedCanonUrl = expectedCanonUrl,
                expectedIncludeShorts = feed.includeShorts,
                isPlaylist = state.target.isPlaylist,
                initialOldestPublishedAt = state.oldestPublishedAt,
                videos = fetched.page.videos,
                channelTitle = fetched.page.channelTitle,
                channelAvatarUrl = fetched.channelAvatarUrl,
                markDirty = markDirty,
                nodeId = nodeId,
            )
        if (stats.aborted) {
            state.aborted = true
            state.keepGoing = false
        } else {
            state.applyPage(fetched, stats, skipKnownPages)
        }
    }

    private suspend fun <T> withBackfillRetries(block: suspend () -> T): T {
        var attempt = 0
        while (true) {
            val result = runSuspendCatching { block() }
            val err = result.exceptionOrNull() ?: return result.getOrThrow()
            if (attempt >= retryDelaysMs.size || !isRetryableBackfillError(err)) {
                throw err
            }
            val waitMs = retryDelaysMs[attempt]
            attempt++
            if (waitMs > 0L) delay(waitMs)
        }
    }

    private suspend fun fetchNextPage(
        state: BackfillLoopState,
        needsChannelAvatar: Boolean,
        batchNow: Instant,
    ): BackfillPageOutcome? {
        val cursor = state.cursor
        val isInitialFetch =
            cursor == null || cursor.continuation.isNullOrBlank() || cursor.apiKey.isNullOrBlank()
        return if (isInitialFetch) {
            state.oldestPublishedAt = null
            fetchInitialBrowsePage(state, needsChannelAvatar, batchNow)
        } else {
            fetchContinuationPage(state, cursor, batchNow)
        }
    }

    private suspend fun fetchInitialBrowsePage(
        state: BackfillLoopState,
        needsChannelAvatar: Boolean,
        batchNow: Instant,
    ): BackfillPageOutcome {
        val target = state.target
        val html = publicWebFetcher.fetchHtml(target.initialUrl).getOrThrow()
        val channelAvatarUrl =
            if (!target.isPlaylist && needsChannelAvatar) {
                extractYoutubeChannelAvatar(html, target.initialUrl)
            } else {
                null
            }
        val page =
            parseYoutubeBrowseHtml(
                html = html,
                now = batchNow,
                isPlaylist = target.isPlaylist,
                defaultAuthor = target.defaultAuthor,
            )
        val nextToken = page.continuation?.trim()?.takeIf(::isValidYoutubeContToken)
        val validApiKey = page.apiKey?.trim()?.takeIf(::isValidYoutubeApiKey)
        val validClientVersion =
            page.clientVersion?.trim()?.takeIf(::isValidYoutubeClientVersion)
                ?: DEFAULT_YT_CLIENT_VERSION
        val nextCursor =
            YoutubeBackfillCursor(
                continuation = nextToken,
                apiKey = validApiKey,
                clientVersion = validClientVersion,
                hasMore = nextToken != null && validApiKey != null,
                feedUrl = state.feedUrl,
                includeShorts = state.includeShorts,
            )
        return BackfillPageOutcome(
            page = page,
            nextCursor = nextCursor,
            channelAvatarUrl = channelAvatarUrl,
        )
    }

    private suspend fun fetchContinuationPage(
        state: BackfillLoopState,
        cursor: YoutubeBackfillCursor,
        batchNow: Instant,
    ): BackfillPageOutcome? {
        val token = cursor.continuation?.trim()?.takeIf(::isValidYoutubeContToken) ?: return null
        val apiKey = cursor.apiKey?.trim()?.takeIf(::isValidYoutubeApiKey) ?: return null
        val clientVersion =
            cursor.clientVersion?.trim()?.takeIf(::isValidYoutubeClientVersion)
                ?: DEFAULT_YT_CLIENT_VERSION
        if (token in state.seenTokens) return null
        val postUrl = buildYoutubeBrowseContUrl(apiKey)
        val postBody =
            buildYoutubeBrowsePostBody(continuation = token, clientVersion = clientVersion)
        val rawJson = publicWebFetcher.postYoutubeJson(postUrl, postBody)
        val page =
            parseYoutubeContinuationJson(
                rawJson = rawJson,
                now = batchNow,
                isPlaylist = state.target.isPlaylist,
                defaultAuthor = state.target.defaultAuthor,
            )
        state.seenTokens.add(token)
        val nextToken =
            page.continuation?.trim()?.takeIf {
                isValidYoutubeContToken(it) && it != token && it !in state.seenTokens
            }
        val nextCursor =
            cursor.copy(
                continuation = nextToken,
                clientVersion = clientVersion,
                hasMore = nextToken != null,
                lastFailed = false,
                autoPaused = false,
                feedUrl = state.feedUrl,
                includeShorts = state.includeShorts,
            )
        return BackfillPageOutcome(page = page, nextCursor = nextCursor)
    }

    private suspend fun persistPageVideos(
        feedId: String,
        expectedCanonUrl: String,
        expectedIncludeShorts: Boolean,
        isPlaylist: Boolean,
        initialOldestPublishedAt: Instant?,
        videos: List<ParsedFeedCandidateItem>,
        channelTitle: String?,
        channelAvatarUrl: String?,
        markDirty: Boolean,
        nodeId: String,
    ): PersistedBackfillStats {
        if (videos.isEmpty() && channelTitle.isNullOrBlank() && channelAvatarUrl == null) {
            return PersistedBackfillStats(
                inserted = 0,
                linked = 0,
                existing = 0,
                skippedShorts = 0,
                mutated = false,
                oldestPublishedAt = initialOldestPublishedAt,
            )
        }
        val nowIso = formatUtcMillisIso(clock())
        return database.inBackgroundWriteTx {
            persistPageVideosInTx(
                feedId = feedId,
                expectedCanonUrl = expectedCanonUrl,
                expectedIncludeShorts = expectedIncludeShorts,
                isPlaylist = isPlaylist,
                initialOldestPublishedAt = initialOldestPublishedAt,
                videos = videos,
                channelTitle = channelTitle,
                channelAvatarUrl = channelAvatarUrl,
                nowIso = nowIso,
                markDirty = markDirty,
                nodeId = nodeId,
            )
        }
    }

    private suspend fun persistPageVideosInTx(
        feedId: String,
        expectedCanonUrl: String,
        expectedIncludeShorts: Boolean,
        isPlaylist: Boolean,
        initialOldestPublishedAt: Instant?,
        videos: List<ParsedFeedCandidateItem>,
        channelTitle: String?,
        channelAvatarUrl: String?,
        nowIso: String,
        markDirty: Boolean,
        nodeId: String,
    ): PersistedBackfillStats {
        val dao = database.dao()
        val verifiedFeed =
            dao.getFeedById(feedId)?.takeIf {
                feedMatchesBackfillIdentity(it, expectedCanonUrl, expectedIncludeShorts)
            } ?: return PersistedBackfillStats(0, 0, 0, 0, mutated = false, aborted = true)
        val (titleUpdated, metaUpdated) =
            updateBackfillFeedMetadataInTx(
                dao = dao,
                feedId = feedId,
                channelTitle = channelTitle,
                channelAvatarUrl = channelAvatarUrl,
                nowIso = nowIso,
                markDirty = markDirty,
                nodeId = nodeId,
            )
        if (videos.isEmpty()) {
            return PersistedBackfillStats(0, 0, 0, 0, metaUpdated, initialOldestPublishedAt)
        }
        val freshFeed = if (titleUpdated) dao.getFeedById(feedId) ?: verifiedFeed else verifiedFeed
        val (normalizedVideos, nextOldest) =
            if (isPlaylist) {
                videos to initialOldestPublishedAt
            } else {
                anchorAndNormalizeChannelVideosInTx(
                    dao,
                    freshFeed,
                    videos,
                    initialOldestPublishedAt,
                )
            }
        val skippedShorts = normalizedVideos.count { shouldSkipShortCandidate(freshFeed, it) }
        val eligible = (normalizedVideos.size - skippedShorts).coerceAtLeast(0)
        val upserted =
            upsertPolledFeedBatch(dao, freshFeed, normalizedVideos, nowIso, markDirty, nodeId)
        val existing = (eligible - upserted.newCount - upserted.linkedCount).coerceAtLeast(0)
        return PersistedBackfillStats(
            inserted = upserted.newCount,
            linked = upserted.linkedCount,
            existing = existing,
            skippedShorts = skippedShorts,
            mutated = upserted.mutated || metaUpdated,
            oldestPublishedAt = nextOldest,
        )
    }

    private suspend fun updateBackfillFeedMetadataInTx(
        dao: RocheDao,
        feedId: String,
        channelTitle: String?,
        channelAvatarUrl: String?,
        nowIso: String,
        markDirty: Boolean,
        nodeId: String,
    ): Pair<Boolean, Boolean> {
        val titleUpdated =
            !channelTitle.isNullOrBlank() &&
                dao.updateFeedTitleIfPlaceholderInTx(
                    feedId = feedId,
                    title = channelTitle,
                    nowIso = nowIso,
                    markDirty = markDirty,
                    nodeId = nodeId,
                )
        val avatarUpdated =
            channelAvatarUrl != null &&
                dao.updateFeedThumbnailIfMissingInTx(
                    feedId = feedId,
                    thumbnailUrl = channelAvatarUrl,
                    nowIso = nowIso,
                    nodeId = nodeId,
                    markDirty = markDirty,
                )
        return titleUpdated to (titleUpdated || avatarUpdated)
    }
}

internal fun feedMatchesBackfillIdentity(
    liveFeed: FeedRow?,
    expectedCanonUrl: String,
    expectedIncludeShorts: Boolean,
): Boolean =
    liveFeed != null &&
        canonicalizeSyncUrl(liveFeed.url) == expectedCanonUrl &&
        liveFeed.includeShorts == expectedIncludeShorts

internal fun isRetryableBackfillError(error: Throwable): Boolean =
    when (error) {
        is BotChallengeException,
        is SSLException,
        is ApiProtocolException,
        is ResponseTooLargeException -> false
        is HttpStatusException ->
            error.statusCode == HTTP_REQUEST_TIMEOUT ||
                error.statusCode == HTTP_TOO_MANY_REQUESTS ||
                error.statusCode in HTTP_SERVER_ERROR_START..HTTP_SERVER_ERROR_END
        is IOException -> true
        else -> false
    }

internal suspend fun anchorAndNormalizeChannelVideosInTx(
    dao: RocheDao,
    feed: FeedRow,
    videos: List<ParsedFeedCandidateItem>,
    initialOldest: Instant?,
): Pair<List<ParsedFeedCandidateItem>, Instant?> {
    val existingItems = dao.getItemsForFeed(feedId = feed.id, feedUrl = feed.url)
    val byNaturalUrl = existingItems.associateBy { canonicalizeSyncUrl(it.url) }
    val byMatchKey =
        existingItems
            .mapNotNull { item -> canonicalizeUrlMatchKey(item.url)?.let { it to item } }
            .toMap()
    var oldest = initialOldest
    val adjusted = ArrayList<ParsedFeedCandidateItem>(videos.size)
    for (item in videos) {
        if (shouldSkipShortCandidate(feed, item)) {
            adjusted.add(item)
        } else {
            val (exists, existingPublishedAt) =
                resolveExistingBackfillItemInTx(dao, item.url, byNaturalUrl, byMatchKey)
            if (exists && existingPublishedAt != null) {
                oldest = tightenOldestInstant(oldest, existingPublishedAt)
                adjusted.add(item)
            } else {
                val (normalized, nextOldest) = normalizeSingleChannelTimestamp(item, oldest)
                oldest = nextOldest
                adjusted.add(normalized)
            }
        }
    }
    return adjusted to oldest
}

private suspend fun resolveExistingBackfillItemInTx(
    dao: RocheDao,
    rawUrl: String,
    byNaturalUrl: Map<String, InboxItemRow>,
    byMatchKey: Map<String, InboxItemRow>,
): Pair<Boolean, Instant?> {
    val cleanUrl = rawUrl.trim()
    if (cleanUrl.isEmpty()) return false to null
    val canonKey = canonicalizeSyncUrl(cleanUrl)
    val matchKey = canonicalizeUrlMatchKey(cleanUrl)
    val localMatch = byNaturalUrl[canonKey] ?: matchKey?.let { byMatchKey[it] }
    if (localMatch != null) {
        return true to localMatch.publishedAt?.let(::parseIsoInstant)
    }
    val dedupId = resolveDedupEntryIdInDao(dao, cleanUrl) ?: return false to null
    val entry = dao.getEntryById(dedupId) ?: return false to null
    return true to entry.publishedAt?.let(::parseIsoInstant)
}

private fun tightenOldestInstant(current: Instant?, candidate: Instant?): Instant? =
    when {
        candidate == null -> current
        current == null || candidate.isBefore(current) -> candidate
        else -> current
    }

private fun normalizeSingleChannelTimestamp(
    item: ParsedFeedCandidateItem,
    oldest: Instant?,
): Pair<ParsedFeedCandidateItem, Instant?> {
    val parsed = item.publishedAt?.let(::parseIsoInstant) ?: return item to oldest
    val effective =
        if (oldest != null && !parsed.isBefore(oldest)) {
            if (oldest.isAfter(Instant.MIN)) oldest.minusSeconds(1L) else oldest
        } else {
            parsed
        }
    val updatedItem =
        if (effective == parsed) item else item.copy(publishedAt = formatUtcMillisIso(effective))
    return updatedItem to effective
}

internal fun promoteBackfillDefaultAuthor(
    target: YoutubeBrowseTarget,
    feedUrl: String,
    page: YoutubeBrowsePage,
): YoutubeBrowseTarget {
    if (target.isPlaylist || target.defaultAuthor != null) return target
    val healed =
        page.channelTitle?.trim()?.takeIf {
            it.isNotEmpty() && !isPlaceholderFeedTitle(it, feedUrl)
        }
    return if (healed != null) target.copy(defaultAuthor = healed) else target
}

internal fun normalizeChannelBackfillTimestamps(
    videos: List<ParsedFeedCandidateItem>,
    initialOldest: Instant?,
): Pair<List<ParsedFeedCandidateItem>, Instant?> {
    var oldest = initialOldest
    val adjusted = videos.map { item ->
        val (normalized, nextOldest) = normalizeSingleChannelTimestamp(item, oldest)
        oldest = nextOldest
        normalized
    }
    return adjusted to oldest
}

internal fun exhaustedCursor(
    previous: YoutubeBackfillCursor?,
    feedUrl: String? = previous?.feedUrl,
    includeShorts: Boolean? = previous?.includeShorts,
): YoutubeBackfillCursor =
    YoutubeBackfillCursor(
        continuation = null,
        apiKey = previous?.apiKey,
        clientVersion = previous?.clientVersion,
        hasMore = false,
        oldestPublishedAt = null,
        feedUrl = feedUrl,
        includeShorts = includeShorts,
    )

internal fun resolveYoutubeBrowseTarget(feed: FeedRow): YoutubeBrowseTarget {
    val channelId = extractYoutubeFeedChannelId(feed.url)
    if (channelId != null) {
        val defaultAuthor = feed.title.takeUnless { isPlaceholderFeedTitle(it, feed.url) }
        return YoutubeBrowseTarget(
            initialUrl = "https://www.youtube.com/channel/$channelId/videos",
            isPlaylist = false,
            defaultAuthor = defaultAuthor,
        )
    }
    val playlistId = extractYoutubePlaylistId(feed.url)
    if (playlistId != null) {
        return YoutubeBrowseTarget(
            initialUrl = buildYoutubePlaylistUrl(playlistId),
            isPlaylist = true,
            defaultAuthor = null,
        )
    }
    error("Feed is not a supported YouTube channel or playlist feed")
}
