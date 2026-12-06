package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.buildYoutubePlaylistUrl
import com.grayvines.roche.core.extractHostTitle
import com.grayvines.roche.core.extractYoutubeFeedChannelId
import com.grayvines.roche.core.extractYoutubePlaylistId
import com.grayvines.roche.core.formatUtcMillisIso
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.updateFeedThumbnailIfMissingInTx
import com.grayvines.roche.data.missingFeedError
import com.grayvines.roche.data.remote.PublicWebFetcher
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

const val DEFAULT_YT_BACKFILL_MAX_PAGES = 3
private const val MAX_SKIPPED_KNOWN_PAGES = 10

data class YoutubeBackfillCursor(
    val continuation: String?,
    val apiKey: String?,
    val clientVersion: String?,
    val hasMore: Boolean,
    val lastFailed: Boolean = false,
    val autoPaused: Boolean = false,
)

data class YoutubeBackfillResult(
    val pagesFetched: Int,
    val videosSeen: Int,
    val inserted: Int,
    val existing: Int,
    val skippedShorts: Int,
    val cursor: YoutubeBackfillCursor,
)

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
    val existing: Int,
    val skippedShorts: Int,
    val mutated: Boolean,
)

internal class YoutubeBackfillCoordinator(
    private val database: RocheDatabase,
    private val publicWebFetcher: PublicWebFetcher,
    private val localPeerIdProvider: suspend () -> String,
    private val mutationNotifier: LocalMutationNotifier,
    private val clock: () -> Instant = { Instant.now().truncatedTo(ChronoUnit.SECONDS) },
) {
    suspend fun backfillYoutubeFeed(
        feedId: String,
        cursor: YoutubeBackfillCursor? = null,
        maxPages: Int = DEFAULT_YT_BACKFILL_MAX_PAGES,
        skipKnownPages: Boolean = true,
    ): YoutubeBackfillResult =
        withContext(Dispatchers.Default) {
            require(maxPages > 0) { "maxPages must be positive" }
            val dao = database.dao()
            val feed = dao.getFeedById(feedId) ?: missingFeedError(feedId)
            val target = resolveYoutubeBrowseTarget(feed)
            if (cursor != null && !cursor.hasMore) {
                YoutubeBackfillResult(
                    pagesFetched = 0,
                    videosSeen = 0,
                    inserted = 0,
                    existing = 0,
                    skippedShorts = 0,
                    cursor = cursor,
                )
            } else {
                executeBackfillLoop(
                    feed = feed,
                    target = target,
                    initialCursor = cursor,
                    maxPages = maxPages,
                    skipKnownPages = skipKnownPages,
                )
            }
        }

    private suspend fun executeBackfillLoop(
        feed: FeedRow,
        target: YoutubeBrowseTarget,
        initialCursor: YoutubeBackfillCursor?,
        maxPages: Int,
        skipKnownPages: Boolean,
    ): YoutubeBackfillResult {
        val nodeId = localPeerIdProvider().ifBlank { DEFAULT_LOCAL_HLC_NODE }
        val markDirty = isSyncablePublicUrl(feed.url)
        val needsChannelAvatar = !target.isPlaylist && feed.thumbnailUrl.isNullOrBlank()
        val seenTokens = HashSet<String>()
        var currentCursor = initialCursor
        var pagesFetched = 0
        var productivePages = 0
        var skippedKnownPages = 0
        var videosSeen = 0
        var totalInserted = 0
        var totalExisting = 0
        var totalSkippedShorts = 0
        var anyMutated = false
        var keepGoing = true

        while (keepGoing && productivePages < maxPages) {
            val fetched = fetchNextPage(target, currentCursor, seenTokens, needsChannelAvatar)
            if (fetched == null) {
                currentCursor = exhaustedCursor(currentCursor)
                keepGoing = false
            } else {
                pagesFetched++
                videosSeen += fetched.page.videos.size
                val stats =
                    persistPageVideos(
                        feedId = feed.id,
                        videos = fetched.page.videos,
                        channelAvatarUrl = fetched.channelAvatarUrl,
                        markDirty = markDirty,
                        nodeId = nodeId,
                    )
                totalInserted += stats.inserted
                totalExisting += stats.existing
                totalSkippedShorts += stats.skippedShorts
                anyMutated = anyMutated || stats.mutated
                currentCursor = fetched.nextCursor
                if (stats.inserted > 0 || !skipKnownPages) {
                    productivePages++
                } else {
                    skippedKnownPages++
                }
                keepGoing = currentCursor.hasMore && skippedKnownPages < MAX_SKIPPED_KNOWN_PAGES
            }
        }
        if (anyMutated) {
            mutationNotifier.notifyLocalMutation()
        }
        return YoutubeBackfillResult(
            pagesFetched = pagesFetched,
            videosSeen = videosSeen,
            inserted = totalInserted,
            existing = totalExisting,
            skippedShorts = totalSkippedShorts,
            cursor = currentCursor ?: exhaustedCursor(null),
        )
    }

    private suspend fun fetchNextPage(
        target: YoutubeBrowseTarget,
        cursor: YoutubeBackfillCursor?,
        seenTokens: MutableSet<String>,
        needsChannelAvatar: Boolean,
    ): BackfillPageOutcome? {
        val isInitialFetch =
            cursor == null || cursor.continuation == null && cursor.apiKey == null && cursor.hasMore
        return if (isInitialFetch) {
            fetchInitialBrowsePage(target, needsChannelAvatar)
        } else {
            fetchContinuationPage(target, cursor, seenTokens)
        }
    }

    private suspend fun fetchInitialBrowsePage(
        target: YoutubeBrowseTarget,
        needsChannelAvatar: Boolean,
    ): BackfillPageOutcome {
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
                now = clock(),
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
            )
        return BackfillPageOutcome(
            page = page,
            nextCursor = nextCursor,
            channelAvatarUrl = channelAvatarUrl,
        )
    }

    private suspend fun fetchContinuationPage(
        target: YoutubeBrowseTarget,
        cursor: YoutubeBackfillCursor,
        seenTokens: MutableSet<String>,
    ): BackfillPageOutcome? {
        val token = cursor.continuation?.trim()?.takeIf(::isValidYoutubeContToken) ?: return null
        val apiKey = cursor.apiKey?.trim()?.takeIf(::isValidYoutubeApiKey) ?: return null
        val clientVersion =
            cursor.clientVersion?.trim()?.takeIf(::isValidYoutubeClientVersion)
                ?: DEFAULT_YT_CLIENT_VERSION
        if (!seenTokens.add(token)) return null
        val postUrl = buildYoutubeBrowseContUrl(apiKey)
        val postBody =
            buildYoutubeBrowsePostBody(continuation = token, clientVersion = clientVersion)
        val rawJson = publicWebFetcher.postYoutubeJson(postUrl, postBody)
        val page =
            parseYoutubeContinuationJson(
                rawJson = rawJson,
                now = clock(),
                isPlaylist = target.isPlaylist,
                defaultAuthor = target.defaultAuthor,
            )
        val nextToken =
            page.continuation?.trim()?.takeIf {
                isValidYoutubeContToken(it) && it != token && it !in seenTokens
            }
        val nextCursor =
            cursor.copy(
                continuation = nextToken,
                clientVersion = clientVersion,
                hasMore = nextToken != null,
            )
        return BackfillPageOutcome(page = page, nextCursor = nextCursor)
    }

    private suspend fun persistPageVideos(
        feedId: String,
        videos: List<ParsedFeedCandidateItem>,
        channelAvatarUrl: String?,
        markDirty: Boolean,
        nodeId: String,
    ): PersistedBackfillStats {
        if (videos.isEmpty() && channelAvatarUrl == null) {
            return PersistedBackfillStats(0, 0, 0, mutated = false)
        }
        val nowIso = formatUtcMillisIso(clock())
        return database.inWriteTx {
            persistPageVideosInTx(
                feedId = feedId,
                videos = videos,
                channelAvatarUrl = channelAvatarUrl,
                nowIso = nowIso,
                markDirty = markDirty,
                nodeId = nodeId,
            )
        }
    }

    @Suppress("LongParameterList")
    private suspend fun persistPageVideosInTx(
        feedId: String,
        videos: List<ParsedFeedCandidateItem>,
        channelAvatarUrl: String?,
        nowIso: String,
        markDirty: Boolean,
        nodeId: String,
    ): PersistedBackfillStats {
        val dao = database.dao()
        val freshFeed = dao.getFeedById(feedId) ?: return PersistedBackfillStats(0, 0, 0, false)
        val avatarUpdated =
            channelAvatarUrl != null &&
                dao.updateFeedThumbnailIfMissingInTx(
                    feedId = feedId,
                    thumbnailUrl = channelAvatarUrl,
                    nowIso = nowIso,
                    nodeId = nodeId,
                )
        if (videos.isEmpty()) {
            return PersistedBackfillStats(0, 0, 0, mutated = avatarUpdated)
        }
        val skippedShorts = videos.count { shouldSkipShortCandidate(freshFeed, it) }
        val eligible = (videos.size - skippedShorts).coerceAtLeast(0)
        val upserted =
            upsertPolledFeedBatch(
                dao = dao,
                feed = freshFeed,
                candidates = videos,
                nowIso = nowIso,
                markDirty = markDirty,
                nodeId = nodeId,
            )
        val existing = (eligible - upserted.newCount).coerceAtLeast(0)
        return PersistedBackfillStats(
            inserted = upserted.newCount,
            existing = existing,
            skippedShorts = skippedShorts,
            mutated = upserted.mutated || avatarUpdated,
        )
    }
}

internal fun exhaustedCursor(previous: YoutubeBackfillCursor?): YoutubeBackfillCursor =
    YoutubeBackfillCursor(
        continuation = null,
        apiKey = previous?.apiKey,
        clientVersion = previous?.clientVersion,
        hasMore = false,
    )

internal fun resolveYoutubeBrowseTarget(feed: FeedRow): YoutubeBrowseTarget {
    val channelId = extractYoutubeFeedChannelId(feed.url)
    if (channelId != null) {
        val defaultAuthor =
            feed.title.takeIf {
                it.isNotBlank() &&
                    it != "YouTube Channel" &&
                    it != "YouTube Playlist" &&
                    !it.equals(extractHostTitle(feed.url), ignoreCase = true)
            }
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
