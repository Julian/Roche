package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.MAX_CONSECUTIVE_FAILURES
import com.grayvines.roche.core.buildYoutubeChannelFeedUrl
import com.grayvines.roche.core.buildYoutubePlaylistFeedUrl
import com.grayvines.roche.core.canonicalArxivAbstractUrl
import com.grayvines.roche.core.canonicalYoutubeWatchUrl
import com.grayvines.roche.core.extractYoutubeFeedChannelId
import com.grayvines.roche.core.extractYoutubePlaylistId
import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.formatBotChallengeError
import com.grayvines.roche.core.formatDurationSecondsLabel
import com.grayvines.roche.core.formatUtcMillisIso
import com.grayvines.roche.core.inferFeedTypeWireValue
import com.grayvines.roche.core.isArxivUrl
import com.grayvines.roche.core.isDirectAudioUrl
import com.grayvines.roche.core.isDirectVideoUrl
import com.grayvines.roche.core.isEntryUserEdited
import com.grayvines.roche.core.isNonThumbnailUrl
import com.grayvines.roche.core.isPlaceholderFeedTitle
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.isUrlPlaceholderFeedTitle
import com.grayvines.roche.core.isYoutubeUrl
import com.grayvines.roche.core.normalizeConsecutiveFailures
import com.grayvines.roche.core.normalizeFeedPlainText
import com.grayvines.roche.core.normalizePlainText
import com.grayvines.roche.core.normalizeTitleText
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.selectRasterHttpsFaviconUrl
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.core.truncatePlainTextByCodePoints
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.DbWritePriority
import com.grayvines.roche.data.local.DocumentEnrichmentPatch
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.applyDocumentEnrichment
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.remote.BotChallengeException
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.ProblemDetailsException
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.sync.recordPollOnlyDirtySourceInTx
import com.grayvines.roche.media.fetchFullArticleOnDevice
import com.grayvines.roche.playback.PodcastEpisodeMetadataPatch
import com.grayvines.roche.playback.toDomainChapters
import com.grayvines.roche.reader.sanitizeRocheHtml
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.roche_core.FeedType as CoreFeedType
import uniffi.roche_core.ParsedFeedItem
import uniffi.roche_core_ffi.FfiFeedException
import uniffi.roche_core_ffi.crdtPickRicherText
import uniffi.roche_core_ffi.feedParseXml
import uniffi.roche_core_ffi.urlExtractFirstImageFromHtml

internal const val MAX_PARSED_FEED_ENTRIES = 1_000
private const val MAX_FULL_ARTICLE_ENRICH_PER_POLL = 15
private const val ENRICHMENT_MAX_CONCURRENCY = 4
private const val ENRICHMENT_ITEM_TIMEOUT_MS = 15_000L

internal data class ParsedFeedCandidateItem(
    val title: String,
    val url: String,
    val author: String?,
    val publishedAt: String?,
    val summary: String,
    val contentHtml: String?,
    val thumbnailUrl: String?,
    val contentType: String,
    val audioUrl: String? = null,
    val videoUrl: String? = null,
    val duration: String? = null,
    val authors: List<String> = listOfNotNull(author?.takeIf { it.isNotBlank() }),
    val isShort: Boolean = false,
    val guid: String? = null,
    val podcastMetadata: PodcastEpisodeMetadataPatch? = null,
    val hasSharedUrl: Boolean = false,
)

internal data class ParsedFeedBatch(
    val title: String?,
    val description: String?,
    val language: String?,
    val siteUrl: String?,
    val items: List<ParsedFeedCandidateItem>,
    val feedThumbnailUrl: String? = null,
    val resolvedFeedType: String? = null,
    val rawFfiItems: List<ParsedFeedItem>? = null,
    val episodeFallbackThumbnailUrl: String? = null,
    val newFeedUrl: String? = null,
)

internal data class PolledFeedOutcome(
    val itemCount: Int,
    val effectiveFeedUrl: String,
)

internal data class FetchedFeedBatch(
    val batch: ParsedFeedBatch,
    val permanentRedirectUrl: String? = null,
)

internal enum class FeedPollAbortReason {
    DELETED,
    PAUSED,
    URL_CHANGED,
}

internal class FeedPollAbortedException(
    val reason: FeedPollAbortReason,
    val feedTitle: String = "",
) : IllegalStateException("Feed poll aborted ($reason)")

internal fun resolveFeedPollAbortReason(
    freshFeed: FeedRow?,
    fetchUrl: String,
): FeedPollAbortReason? =
    when {
        freshFeed == null -> FeedPollAbortReason.DELETED
        !freshFeed.isActive -> FeedPollAbortReason.PAUSED
        canonicalizeFeedUrl(freshFeed.url) != fetchUrl -> FeedPollAbortReason.URL_CHANGED
        else -> null
    }

internal fun canonicalizeFeedUrl(rawUrl: String): String {
    val trimmed = rawUrl.trim()
    val channelId = extractYoutubeFeedChannelId(trimmed)
    if (channelId != null) return buildYoutubeChannelFeedUrl(channelId)
    val playlistId = extractYoutubePlaylistId(trimmed)
    return if (playlistId != null) buildYoutubePlaylistFeedUrl(playlistId) else trimmed
}

internal object LocalFeedPoller {
    private val endpointIpPortRegex =
        Regex(
            """/(?:\[[0-9a-fA-F:.]+(?:%[A-Za-z0-9._-]+)?]|(?:[0-9a-fA-F]{0,4}:){2,7}[0-9a-fA-F:.]*(?:%[A-Za-z0-9._-]+)?|\d{1,3}(?:\.\d{1,3}){3})(?::\d{1,5})?"""
        )

    suspend fun pollFeed(
        dao: RocheDao,
        publicWebFetcher: PublicWebFetcher,
        feed: FeedRow,
        localPeerId: String,
        writeLock: DbWriteLock,
        nowInstant: Instant? = null,
        prefetchedBatch: ParsedFeedBatch? = null,
        clock: () -> Instant = { Instant.now().truncatedTo(ChronoUnit.SECONDS) },
        faviconCooldown: FeedFaviconDiscoveryCooldown = defaultFeedFaviconCooldown,
        migrationLoopGuard: FeedMigrationLoopGuard = defaultFeedMigrationLoopGuard,
    ): Result<Int> =
        pollFeedDetailed(
                dao = dao,
                publicWebFetcher = publicWebFetcher,
                feed = feed,
                localPeerId = localPeerId,
                writeLock = writeLock,
                nowInstant = nowInstant,
                prefetchedBatch = prefetchedBatch,
                clock = clock,
                faviconCooldown = faviconCooldown,
                migrationLoopGuard = migrationLoopGuard,
            )
            .map { it.itemCount }

    @Suppress("LongParameterList")
    suspend fun pollFeedDetailed(
        dao: RocheDao,
        publicWebFetcher: PublicWebFetcher,
        feed: FeedRow,
        localPeerId: String,
        writeLock: DbWriteLock,
        nowInstant: Instant? = null,
        prefetchedBatch: ParsedFeedBatch? = null,
        clock: () -> Instant = { Instant.now().truncatedTo(ChronoUnit.SECONDS) },
        faviconCooldown: FeedFaviconDiscoveryCooldown = defaultFeedFaviconCooldown,
        migrationLoopGuard: FeedMigrationLoopGuard = defaultFeedMigrationLoopGuard,
    ): Result<PolledFeedOutcome> =
        withContext(Dispatchers.Default) {
            pollFeedInternal(
                dao = dao,
                publicWebFetcher = publicWebFetcher,
                feed = feed,
                localPeerId = localPeerId,
                resolveNow = { nowInstant ?: clock() },
                prefetchedBatch = prefetchedBatch,
                writeLock = writeLock,
                faviconCooldown = faviconCooldown,
                migrationLoopGuard = migrationLoopGuard,
            )
        }

    private suspend fun pollFeedInternal(
        dao: RocheDao,
        publicWebFetcher: PublicWebFetcher,
        feed: FeedRow,
        localPeerId: String,
        resolveNow: () -> Instant,
        prefetchedBatch: ParsedFeedBatch?,
        writeLock: DbWriteLock,
        faviconCooldown: FeedFaviconDiscoveryCooldown,
        migrationLoopGuard: FeedMigrationLoopGuard,
    ): Result<PolledFeedOutcome> {
        val fetchUrl = canonicalizeFeedUrl(feed.url)
        val syncableFeed = isSyncablePublicUrl(feed.url)
        val effectiveNodeId = localPeerId.ifBlank { DEFAULT_LOCAL_HLC_NODE }
        val fetched =
            prefetchedBatch?.let {
                FetchedFeedBatch(batch = retargetBatchItemsForFeedType(it, feed.feedType))
            }
                ?: fetchAndParseFeedBatch(
                        dao = dao,
                        publicWebFetcher = publicWebFetcher,
                        feed = feed,
                        fetchUrl = fetchUrl,
                        localPeerId = localPeerId,
                        resolveNow = resolveNow,
                        syncableFeed = syncableFeed,
                        nodeId = effectiveNodeId,
                        writeLock = writeLock,
                    )
                    .getOrElse { error ->
                        return Result.failure(error)
                    }
        val batch = fetched.batch

        val nowIso = formatUtcMillisIso(resolveNow())
        val upsertResult =
            persistPolledBatchLocked(
                dao = dao,
                writeLock = writeLock,
                feed = feed,
                fetchUrl = fetchUrl,
                batch = batch,
                nowIso = nowIso,
                localPeerId = localPeerId,
                syncableFeed = syncableFeed,
                nodeId = effectiveNodeId,
            )
        upsertResult.abortReason?.let { reason ->
            return Result.failure(FeedPollAbortedException(reason, feed.title))
        }
        val baseFeed = upsertResult.effectiveFeed ?: feed
        val outcome =
            finalizePolledFeed(
                dao = dao,
                publicWebFetcher = publicWebFetcher,
                originalFeed = feed,
                baseFeed = baseFeed,
                fetched = fetched,
                upsertResult = upsertResult,
                nowIso = nowIso,
                nodeId = effectiveNodeId,
                writeLock = writeLock,
                faviconCooldown = faviconCooldown,
                migrationLoopGuard = migrationLoopGuard,
            )
        return Result.success(outcome)
    }

    internal suspend fun runPostPollEnrichments(
        dao: RocheDao,
        publicWebFetcher: PublicWebFetcher,
        originalFeed: FeedRow,
        effectiveFeed: FeedRow,
        batch: ParsedFeedBatch,
        upsertResult: PolledUpsertResult,
        nowIso: String,
        syncableFeed: Boolean,
        nodeId: String,
        writeLock: DbWriteLock,
        faviconCooldown: FeedFaviconDiscoveryCooldown,
    ) {
        discoverFeedFaviconIfMissing(
            dao = dao,
            publicWebFetcher = publicWebFetcher,
            feed = effectiveFeed,
            batchFeedThumbnailUrl = batch.feedThumbnailUrl,
            canAutoDiscover = upsertResult.canAutoDiscoverFavicon,
            nowIso = nowIso,
            syncableFeed = syncableFeed,
            nodeId = nodeId,
            writeLock = writeLock,
            cooldown = faviconCooldown,
        )
        enrichYoutubeDurationsIfNeeded(
            dao = dao,
            publicWebFetcher = publicWebFetcher,
            feed = originalFeed,
            newlyInsertedVideos = upsertResult.insertedVideoItems,
            writeLock = writeLock,
            nodeId = nodeId,
        )
        enrichFullArticlesIfNeeded(
            dao = dao,
            publicWebFetcher = publicWebFetcher,
            fetchFullContent = upsertResult.fetchFullContent,
            newlyInsertedArticles = upsertResult.insertedArticleItems,
            writeLock = writeLock,
            syncableFeed = syncableFeed,
            nodeId = nodeId,
        )
        enrichArxivPapersIfNeeded(
            dao = dao,
            publicWebFetcher = publicWebFetcher,
            newlyInsertedPapers = upsertResult.insertedPaperItems,
            writeLock = writeLock,
            syncableFeed = syncableFeed,
            nodeId = nodeId,
        )
    }

    private suspend fun fetchAndParseFeedBatch(
        dao: RocheDao,
        publicWebFetcher: PublicWebFetcher,
        feed: FeedRow,
        fetchUrl: String,
        localPeerId: String,
        resolveNow: () -> Instant,
        syncableFeed: Boolean,
        nodeId: String,
        writeLock: DbWriteLock,
    ): Result<FetchedFeedBatch> {
        val payload =
            publicWebFetcher.fetchFeedPayload(fetchUrl).getOrElse { error ->
                val abortReason =
                    recordPollFailure(
                        dao = dao,
                        feed = feed,
                        fetchUrl = fetchUrl,
                        localPeerId = localPeerId,
                        completedIso = formatUtcMillisIso(resolveNow()),
                        errorMessage = sanitizeFeedFetchError(error),
                        syncableFeed = syncableFeed,
                        nodeId = nodeId,
                        writeLock = writeLock,
                    )
                return Result.failure(
                    abortReason?.let { FeedPollAbortedException(it, feed.title) } ?: error
                )
            }
        return runSuspendCatching {
                val parsed =
                    parseFeedXml(xml = payload.body, feedUrl = fetchUrl, feedType = feed.feedType)
                FetchedFeedBatch(
                    batch = parsed,
                    permanentRedirectUrl = payload.permanentRedirectUrl,
                )
            }
            .fold(
                onSuccess = { Result.success(it) },
                onFailure = { error ->
                    val abortReason =
                        recordPollFailure(
                            dao = dao,
                            feed = feed,
                            fetchUrl = fetchUrl,
                            localPeerId = localPeerId,
                            completedIso = formatUtcMillisIso(resolveNow()),
                            errorMessage = sanitizeFeedParseError(error),
                            syncableFeed = syncableFeed,
                            nodeId = nodeId,
                            writeLock = writeLock,
                        )
                    Result.failure(
                        abortReason?.let { FeedPollAbortedException(it, feed.title) } ?: error
                    )
                },
            )
    }

    private suspend fun enrichFullArticlesIfNeeded(
        dao: RocheDao,
        publicWebFetcher: PublicWebFetcher,
        fetchFullContent: Boolean,
        newlyInsertedArticles: List<InboxItemRow>,
        writeLock: DbWriteLock,
        syncableFeed: Boolean,
        nodeId: String,
    ) {
        if (!fetchFullContent || newlyInsertedArticles.isEmpty()) return
        val candidates =
            newlyInsertedArticles
                .sortedByDescending { it.publishedAt ?: it.createdAt }
                .take(MAX_FULL_ARTICLE_ENRICH_PER_POLL)
        runBoundedEnrichments(candidates) { item ->
            fetchFullArticleOnDevice(
                dao = dao,
                writeLock = writeLock,
                publicWebFetcher = publicWebFetcher,
                item = item,
                onlyIfBlank = false,
                onlyIfRicher = true,
                markDirty = syncableFeed,
                nodeId = nodeId,
                writePriority = DbWritePriority.BACKGROUND,
            )
        }
    }

    private suspend fun enrichArxivPapersIfNeeded(
        dao: RocheDao,
        publicWebFetcher: PublicWebFetcher,
        newlyInsertedPapers: List<InboxItemRow>,
        writeLock: DbWriteLock,
        syncableFeed: Boolean,
        nodeId: String,
    ) {
        if (newlyInsertedPapers.isEmpty()) return
        val candidates =
            newlyInsertedPapers
                .sortedByDescending { it.publishedAt ?: it.createdAt }
                .take(MAX_FULL_ARTICLE_ENRICH_PER_POLL)
        runBoundedEnrichments(candidates) { item ->
            fetchFullArticleOnDevice(
                dao = dao,
                writeLock = writeLock,
                publicWebFetcher = publicWebFetcher,
                item = item,
                onlyIfBlank = false,
                onlyIfRicher = true,
                markDirty = syncableFeed,
                nodeId = nodeId,
                writePriority = DbWritePriority.BACKGROUND,
            )
        }
    }

    private suspend fun enrichYoutubeDurationsIfNeeded(
        dao: RocheDao,
        publicWebFetcher: PublicWebFetcher,
        feed: FeedRow,
        newlyInsertedVideos: List<InboxItemRow>,
        writeLock: DbWriteLock,
        nodeId: String,
    ) {
        if (!feed.feedType.equals(FEED_TYPE_YOUTUBE, ignoreCase = true)) return
        val candidates =
            newlyInsertedVideos
                .filter { it.duration.isNullOrBlank() && extractYoutubeVideoId(it.url) != null }
                .sortedByDescending { it.publishedAt ?: it.createdAt }
                .take(MAX_YT_DURATION_ENRICH_PER_POLL)
        runBoundedEnrichments(candidates) { item ->
            val html = publicWebFetcher.fetchHtml(item.url).getOrNull()
            val duration = html?.let(::extractVideoDurationFromHtml)
            if (duration != null) {
                writeLock.withBackgroundLock {
                    dao.applyDocumentEnrichment(
                        DocumentEnrichmentPatch(
                            entryId = item.id,
                            duration = duration,
                            nodeId = nodeId,
                        )
                    )
                }
            }
        }
    }

    private suspend fun persistPolledBatchLocked(
        dao: RocheDao,
        writeLock: DbWriteLock,
        feed: FeedRow,
        fetchUrl: String,
        batch: ParsedFeedBatch,
        nowIso: String,
        localPeerId: String,
        syncableFeed: Boolean,
        nodeId: String,
    ): PolledUpsertResult =
        writeLock.withBackgroundWriteTx(dao) {
            val freshFeed = dao.getFeedById(feed.id)
            val abortReason = resolveFeedPollAbortReason(freshFeed, fetchUrl)
            if (abortReason != null || freshFeed == null) {
                PolledUpsertResult(
                    newCount = 0,
                    insertedVideoItems = emptyList(),
                    abortReason = abortReason ?: FeedPollAbortReason.DELETED,
                )
            } else {
                persistVerifiedPolledBatchInTx(
                    dao = dao,
                    freshFeed = freshFeed,
                    batch = batch,
                    nowIso = nowIso,
                    localPeerId = localPeerId,
                    syncableFeed = syncableFeed,
                    nodeId = nodeId,
                )
            }
        }

    private suspend fun recordPollFailure(
        dao: RocheDao,
        feed: FeedRow,
        fetchUrl: String,
        localPeerId: String,
        completedIso: String,
        errorMessage: String,
        syncableFeed: Boolean,
        nodeId: String,
        writeLock: DbWriteLock,
    ): FeedPollAbortReason? =
        writeLock.withBackgroundWriteTx(dao) {
            val freshFeed = dao.getFeedById(feed.id)
            val abortReason = resolveFeedPollAbortReason(freshFeed, fetchUrl)
            if (abortReason != null || freshFeed == null) {
                abortReason ?: FeedPollAbortReason.DELETED
            } else {
                val existingSource = dao.getFeedSourceById(freshFeed.id)
                val existingEntry = dao.getEntryById(freshFeed.id)
                val wasClean =
                    !freshFeed.isLocalDirty &&
                        existingSource?.isLocalDirty != true &&
                        existingEntry?.isLocalDirty != true
                val previousFailures =
                    normalizeConsecutiveFailures(
                        freshFeed.lastError,
                        freshFeed.consecutiveFailures,
                    )
                val nextFailures = (previousFailures + 1).coerceAtMost(MAX_CONSECUTIVE_FAILURES)
                dao.upsertFeed(
                    feed =
                        freshFeed.copy(
                            lastPolled = completedIso,
                            lastError = errorMessage,
                            lastErrorBy = localPeerId,
                            consecutiveFailures = nextFailures,
                            isLocalDirty = syncableFeed || freshFeed.isLocalDirty,
                        ),
                    nodeId = nodeId,
                )
                recordPollOnlyFeedIfCleanInTx(dao, freshFeed.id, wasClean, syncableFeed)
                null
            }
        }

    internal fun sanitizeFeedFetchError(error: Throwable): String =
        when (error) {
            is BotChallengeException -> {
                formatBotChallengeError(error)
            }
            is HttpStatusException -> {
                "HTTP ${error.statusCode}"
            }
            is ProblemDetailsException -> {
                "HTTP ${error.statusCode}"
            }
            else -> {
                val firstNonBlankLine =
                    error.message?.lineSequence()?.firstNotNullOfOrNull { line ->
                        sanitizeSingleLineErrorDetail(line)
                    }
                val scrubbed =
                    firstNonBlankLine
                        ?.let { line -> endpointIpPortRegex.replace(line, "") }
                        ?.let(::sanitizeSingleLineErrorDetail)
                if (scrubbed == null) {
                    FEED_FETCH_FAILED_FALLBACK
                } else {
                    truncateSafely(scrubbed, MAX_FEED_ERROR_CHARS).trimEnd()
                }
            }
        }

    internal fun sanitizeFeedParseError(error: Throwable): String {
        val rawReason =
            if (error is FfiFeedException.InvalidInput) {
                error.reason
            } else {
                (error.cause as? FfiFeedException.InvalidInput)?.reason ?: error.message
            }
        val detail = sanitizeSingleLineErrorDetail(rawReason)
        return if (detail == null) {
            FEED_XML_PARSE_FAILED_PREFIX
        } else {
            truncateSafely("$FEED_XML_PARSE_FAILED_PREFIX: $detail", MAX_FEED_ERROR_CHARS).trimEnd()
        }
    }

    private fun sanitizeSingleLineErrorDetail(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned =
            buildString(raw.length) {
                    var lastWasSpace = true
                    for (ch in raw) {
                        if (ch.isWhitespace() && !lastWasSpace) {
                            append(' ')
                            lastWasSpace = true
                        } else if (!ch.isWhitespace() && !ch.isISOControl()) {
                            append(ch)
                            lastWasSpace = false
                        }
                    }
                }
                .trimEnd()
        return cleaned.takeIf { it.isNotEmpty() }
    }

    private fun truncateSafely(text: String, maxChars: Int): String =
        when {
            maxChars <= 0 || text.isEmpty() -> ""
            text.length <= maxChars -> text
            text[maxChars - 1].isHighSurrogate() -> text.substring(0, maxChars - 1)
            else -> text.substring(0, maxChars)
        }

    internal fun buildUpdatedPolledFeed(
        feed: FeedRow,
        batch: ParsedFeedBatch,
        nowIso: String,
        localPeerId: String,
        syncableFeed: Boolean,
        allowAutoThumbnail: Boolean,
    ): FeedRow {
        val batchTitle =
            batch.title?.let(::normalizePlainText)?.takeIf {
                it.isNotEmpty() && !isUrlPlaceholderFeedTitle(it, feed.url)
            }
        val healedLegacyTitle = resolveHealedLegacyFeedTitle(feed.title, batchTitle)
        val resolvedTitle =
            when {
                isPlaceholderFeedTitle(feed.title, feed.url) -> batchTitle ?: feed.title
                healedLegacyTitle != null -> healedLegacyTitle
                else -> feed.title
            }
        val cleanBatchDescription =
            batch.description?.let(::plainTextExcerpt)?.takeIf { it.isNotEmpty() }
        val cleanSiteUrl =
            feed.siteUrl?.takeIf { it.isNotBlank() }
                ?: batch.siteUrl?.trim()?.takeIf(::isSyncablePublicUrl)
        val resolvedThumbnailUrl =
            resolvePolledFeedThumbnail(feed, batch, cleanSiteUrl, allowAutoThumbnail)
        return feed.copy(
            title = resolvedTitle,
            siteUrl = cleanSiteUrl,
            feedType = feed.feedType,
            description = feed.description ?: cleanBatchDescription,
            language = feed.language ?: batch.language,
            lastPolled = nowIso,
            lastPolledBy = localPeerId,
            lastError = null,
            lastErrorBy = null,
            consecutiveFailures = 0,
            isLocalDirty = syncableFeed || feed.isLocalDirty,
            thumbnailUrl = resolvedThumbnailUrl,
        )
    }

    internal suspend fun upsertPolledItems(
        dao: RocheDao,
        feed: FeedRow,
        candidates: List<ParsedFeedCandidateItem>,
        nowIso: String,
        markDirty: Boolean,
        nodeId: String,
        isFirstPoll: Boolean,
    ): PolledUpsertResult =
        upsertPolledFeedBatch(
            dao = dao,
            feed = feed,
            candidates = candidates,
            nowIso = nowIso,
            markDirty = markDirty,
            nodeId = nodeId,
            isFirstPoll = isFirstPoll,
        )

    internal fun parseFeedXml(
        xml: String,
        feedUrl: String,
        feedType: String = inferFeedTypeWireValue(feedUrl),
        allowPodcastAutoDetect: Boolean = false,
    ): ParsedFeedBatch {
        val cleanXml = stripLeadingBom(xml).trim()
        require(cleanXml.isNotEmpty()) { "Feed XML is empty" }
        val ffiBatch =
            try {
                feedParseXml(
                    xml = cleanXml,
                    feedUrl = feedUrl,
                    feedType = parseCoreFeedType(feedType),
                )
            } catch (err: FfiFeedException) {
                val reason =
                    when (err) {
                        is FfiFeedException.InvalidInput -> err.reason
                    }
                throw IllegalArgumentException(reason.ifBlank { "Invalid feed XML" }, err)
            }
        val batchResolvedWireType = ffiBatch.resolvedFeedType.toWireValue()
        val effectiveFeedType =
            resolveDiscoveredBatchFeedType(
                baseFeedType = feedType,
                batchResolvedFeedType = batchResolvedWireType,
                allowPodcastAutoDetect = allowPodcastAutoDetect,
            )
        val episodeArtwork = ffiBatch.episodeFallbackThumbnailUrl ?: ffiBatch.feedThumbnailUrl
        val items =
            ffiBatch.items.mapNotNull { item ->
                mapFfiFeedItem(
                    item = item,
                    feedType = effectiveFeedType,
                    channelArtworkUrl = episodeArtwork,
                )
            }
        return ParsedFeedBatch(
            title = ffiBatch.title?.let(::normalizePlainText)?.takeIf { it.isNotEmpty() },
            description = ffiBatch.description?.let(::plainTextExcerpt)?.takeIf { it.isNotEmpty() },
            language = ffiBatch.language,
            siteUrl = ffiBatch.siteUrl,
            items = items,
            feedThumbnailUrl = ffiBatch.feedThumbnailUrl,
            resolvedFeedType = effectiveFeedType,
            rawFfiItems = ffiBatch.items,
            episodeFallbackThumbnailUrl = episodeArtwork,
            newFeedUrl = ffiBatch.newFeedUrl,
        )
    }
}

@Suppress("LongParameterList")
internal suspend fun LocalFeedPoller.finalizePolledFeed(
    dao: RocheDao,
    publicWebFetcher: PublicWebFetcher,
    originalFeed: FeedRow,
    baseFeed: FeedRow,
    fetched: FetchedFeedBatch,
    upsertResult: PolledUpsertResult,
    nowIso: String,
    nodeId: String,
    writeLock: DbWriteLock,
    faviconCooldown: FeedFaviconDiscoveryCooldown,
    migrationLoopGuard: FeedMigrationLoopGuard,
): PolledFeedOutcome {
    val migratedUrl =
        maybePersistPollFeedMigration(
            dao = dao,
            writeLock = writeLock,
            feed = baseFeed,
            publicWebFetcher = publicWebFetcher,
            xmlNewFeedUrl = fetched.batch.newFeedUrl,
            permanentRedirectUrl = fetched.permanentRedirectUrl,
            nowIso = nowIso,
            nodeId = nodeId,
            loopGuard = migrationLoopGuard,
        )
    val effectiveFeed = migratedUrl?.let { baseFeed.copy(url = it) } ?: baseFeed
    runPostPollEnrichments(
        dao = dao,
        publicWebFetcher = publicWebFetcher,
        originalFeed = originalFeed,
        effectiveFeed = effectiveFeed,
        batch = fetched.batch,
        upsertResult = upsertResult,
        nowIso = nowIso,
        syncableFeed = isSyncablePublicUrl(effectiveFeed.url),
        nodeId = nodeId,
        writeLock = writeLock,
        faviconCooldown = faviconCooldown,
    )
    val eligibleCount =
        fetched.batch.items.count {
            !shouldSkipShortCandidate(effectiveFeed, it) &&
                !shouldSkipPodcastCandidate(effectiveFeed, it)
        }
    return PolledFeedOutcome(
        itemCount = maxOf(upsertResult.newCount, eligibleCount),
        effectiveFeedUrl = effectiveFeed.url,
    )
}

internal fun resolvePolledFeedThumbnail(
    feed: FeedRow,
    batch: ParsedFeedBatch,
    cleanSiteUrl: String?,
    allowAutoThumbnail: Boolean,
): String? {
    val isPodcastFeed = feed.feedType.equals(FEED_TYPE_PODCAST, ignoreCase = true)
    val existingThumb = feed.thumbnailUrl?.takeIf { it.isNotBlank() }
    val shouldResolveBatchThumb =
        allowAutoThumbnail &&
            (existingThumb == null || isPodcastFeed && !batch.feedThumbnailUrl.isNullOrBlank())
    val cleanBatchThumb =
        if (shouldResolveBatchThumb) {
            selectRasterHttpsFaviconUrl(batch.feedThumbnailUrl, cleanSiteUrl ?: feed.url)
        } else {
            null
        }
    return if (isPodcastFeed && cleanBatchThumb != null) {
        cleanBatchThumb
    } else {
        existingThumb ?: cleanBatchThumb
    }
}

internal suspend fun LocalFeedPoller.persistVerifiedPolledBatchInTx(
    dao: RocheDao,
    freshFeed: FeedRow,
    batch: ParsedFeedBatch,
    nowIso: String,
    localPeerId: String,
    syncableFeed: Boolean,
    nodeId: String,
): PolledUpsertResult {
    val isFirstPoll = freshFeed.lastPolled.isNullOrBlank()
    val existingSource = dao.getFeedSourceById(freshFeed.id)
    val existingEntry = dao.getEntryById(freshFeed.id)
    val isFeedUserEdited = existingEntry?.metadataJson?.let(::isEntryUserEdited) == true
    val updatedFeed =
        buildUpdatedPolledFeed(
            feed = freshFeed,
            batch = batch,
            nowIso = nowIso,
            localPeerId = localPeerId,
            syncableFeed = syncableFeed,
            allowAutoThumbnail = !isFeedUserEdited,
        )
    val expectedSourceTitle =
        updatedFeed.title.trim().takeUnless { isUrlPlaceholderFeedTitle(it, updatedFeed.url) }
    val configChanged =
        updatedFeed.title != freshFeed.title ||
            updatedFeed.feedType != freshFeed.feedType ||
            updatedFeed.siteUrl != freshFeed.siteUrl ||
            updatedFeed.thumbnailUrl != freshFeed.thumbnailUrl ||
            existingSource?.feedTitle != expectedSourceTitle
    val wasClean =
        !freshFeed.isLocalDirty &&
            existingSource?.isLocalDirty != true &&
            existingEntry?.isLocalDirty != true
    dao.upsertFeed(
        feed = updatedFeed,
        markDirty = configChanged && syncableFeed,
        nodeId = nodeId,
    )
    recordPollOnlyFeedIfCleanInTx(dao, freshFeed.id, wasClean && !configChanged, syncableFeed)
    return upsertPolledItems(
            dao = dao,
            feed = updatedFeed,
            candidates = batch.items,
            nowIso = nowIso,
            markDirty = syncableFeed,
            nodeId = nodeId,
            isFirstPoll = isFirstPoll,
        )
        .copy(
            canAutoDiscoverFavicon = !isFeedUserEdited && updatedFeed.thumbnailUrl.isNullOrBlank()
        )
}

internal suspend fun recordPollOnlyFeedIfCleanInTx(
    dao: RocheDao,
    feedId: String,
    wasCleanPollOnly: Boolean,
    syncableFeed: Boolean,
) {
    if (!syncableFeed || !wasCleanPollOnly) return
    dao.getFeedSourceById(feedId)?.hlc?.let { pollOnlyHlc ->
        recordPollOnlyDirtySourceInTx(dao, feedId, pollOnlyHlc)
    }
}

internal fun mapFfiFeedItem(
    item: ParsedFeedItem,
    feedType: String,
    channelArtworkUrl: String?,
): ParsedFeedCandidateItem? {
    val rawUrl = item.url?.takeIf { it.isNotBlank() } ?: return null
    val resolvedUrl = canonicalizeEntryUrl(rawUrl, feedType)
    val rawTitle = normalizeTitleText(item.title)
    val cleanAuthors = item.authors.map(::normalizePlainText).filter { it.isNotEmpty() }
    val isPodcastFeed = feedType.equals(FEED_TYPE_PODCAST, ignoreCase = true)
    val effectiveAudioUrl = item.audioUrl ?: resolvedUrl.takeIf(::isDirectAudioUrl)
    val effectiveVideoUrl =
        item.videoUrl ?: if (isPodcastFeed) resolvedUrl.takeIf(::isDirectVideoUrl) else null
    val hasMedia = effectiveAudioUrl != null || effectiveVideoUrl != null
    val rawContent =
        if (item.isYoutubePlainDescription) {
            formatPlainDescToHtml(item.description)
        } else {
            item.contentHtml
        }
    val sanitizedHtml = sanitizeCandidateHtml(rawContent, resolvedUrl)
    val resolvedContentType =
        resolveCandidateMediaType(feedType, resolvedUrl, effectiveAudioUrl, effectiveVideoUrl)
    val summaryText = resolveMappedItemSummary(item, feedType, resolvedContentType, rawTitle)
    val thumbnailUrl =
        resolveMappedItemThumbnail(
            item = item,
            isPodcastFeed = isPodcastFeed,
            hasMedia = hasMedia,
            channelArtworkUrl = channelArtworkUrl,
            sanitizedHtml = sanitizedHtml,
            resolvedUrl = resolvedUrl,
        )
    val duration = if (hasMedia) item.durationSecs?.let(::formatDurationSecondsLabel) else null
    return ParsedFeedCandidateItem(
        title = rawTitle.ifBlank { resolvedUrl },
        url = resolvedUrl,
        author = cleanAuthors.takeIf { it.isNotEmpty() }?.joinToString(", "),
        publishedAt = item.publishedAt,
        summary = summaryText,
        contentHtml = sanitizedHtml,
        thumbnailUrl = thumbnailUrl,
        contentType = resolvedContentType,
        audioUrl = effectiveAudioUrl,
        videoUrl = effectiveVideoUrl,
        duration = duration,
        authors = cleanAuthors,
        isShort = item.isShort,
        guid = item.guid,
        podcastMetadata = buildPodcastMetadataPatch(item, effectiveVideoUrl),
        hasSharedUrl = item.hasSharedUrl,
    )
}

private fun resolveMappedItemSummary(
    item: ParsedFeedItem,
    feedType: String,
    resolvedContentType: String,
    rawTitle: String,
): String {
    val summaryMaxChars = resolveSummaryExcerptMaxChars(feedType, resolvedContentType)
    val summarySource = item.description.takeIf { it.isNotBlank() } ?: item.contentHtml
    return summarySource
        ?.let { plainTextExcerpt(it, summaryMaxChars) }
        .orEmpty()
        .ifBlank {
            stripInlineMathDelimiters(rawTitle)
        }
}

private fun resolveMappedItemThumbnail(
    item: ParsedFeedItem,
    isPodcastFeed: Boolean,
    hasMedia: Boolean,
    channelArtworkUrl: String?,
    sanitizedHtml: String?,
    resolvedUrl: String,
): String? {
    val channelFallbackThumb = channelArtworkUrl?.takeIf { hasMedia && !isNonThumbnailUrl(it) }
    val htmlThumb = { sanitizedHtml?.let { extractFirstImgUrl(it, resolvedUrl) } }
    return if (isPodcastFeed) {
        item.thumbnailUrl ?: channelFallbackThumb ?: htmlThumb()
    } else {
        item.thumbnailUrl ?: htmlThumb() ?: channelFallbackThumb
    }
}

private fun resolveSummaryExcerptMaxChars(feedType: String, contentType: String): Int =
    if (
        feedType.equals(FEED_TYPE_ARXIV, ignoreCase = true) ||
            contentType.equals(CONTENT_TYPE_PAPER, ignoreCase = true)
    ) {
        MAX_PAPER_SUMMARY_EXCERPT_CHARS
    } else {
        MAX_SUMMARY_EXCERPT_CHARS
    }

internal fun parseCoreFeedType(raw: String): CoreFeedType =
    when (raw.trim().lowercase(Locale.ROOT)) {
        FEED_TYPE_PODCAST -> CoreFeedType.PODCAST
        FEED_TYPE_YOUTUBE -> CoreFeedType.YOUTUBE
        FEED_TYPE_ARXIV -> CoreFeedType.ARXIV
        else -> CoreFeedType.RSS
    }

internal fun CoreFeedType.toWireValue(): String =
    when (this) {
        CoreFeedType.PODCAST -> FEED_TYPE_PODCAST
        CoreFeedType.YOUTUBE -> FEED_TYPE_YOUTUBE
        CoreFeedType.ARXIV -> FEED_TYPE_ARXIV
        CoreFeedType.RSS -> FEED_TYPE_RSS
    }

internal fun resolveDiscoveredBatchFeedType(
    baseFeedType: String,
    batchResolvedFeedType: String,
    allowPodcastAutoDetect: Boolean,
): String =
    when {
        batchResolvedFeedType.equals(FEED_TYPE_ARXIV, ignoreCase = true) ||
            batchResolvedFeedType.equals(FEED_TYPE_YOUTUBE, ignoreCase = true) ->
            batchResolvedFeedType
        baseFeedType.equals(FEED_TYPE_PODCAST, ignoreCase = true) ||
            allowPodcastAutoDetect &&
                batchResolvedFeedType.equals(FEED_TYPE_PODCAST, ignoreCase = true) ->
            FEED_TYPE_PODCAST
        else -> baseFeedType
    }

internal fun retargetBatchItemsForFeedType(
    batch: ParsedFeedBatch,
    targetFeedType: String,
): ParsedFeedBatch {
    val batchType = batch.resolvedFeedType ?: return batch
    if (batchType.equals(targetFeedType, ignoreCase = true)) return batch
    val rawItems = batch.rawFfiItems
    val remapped =
        if (rawItems != null) {
            val artwork = batch.episodeFallbackThumbnailUrl ?: batch.feedThumbnailUrl
            rawItems.mapNotNull { item ->
                mapFfiFeedItem(
                    item = item,
                    feedType = targetFeedType,
                    channelArtworkUrl = artwork,
                )
            }
        } else {
            batch.items.map { item ->
                item.copy(
                    contentType =
                        resolveCandidateMediaType(
                            feedType = targetFeedType,
                            resolvedUrl = item.url,
                            audioUrl = item.audioUrl,
                            videoUrl = item.videoUrl,
                        )
                )
            }
        }
    return batch.copy(items = remapped, resolvedFeedType = targetFeedType)
}

private fun buildPodcastMetadataPatch(
    item: ParsedFeedItem,
    effectiveVideoUrl: String?,
): PodcastEpisodeMetadataPatch? {
    val patch =
        PodcastEpisodeMetadataPatch(
            chapters = item.chapters.toDomainChapters().takeIf { it.isNotEmpty() },
            podcastIndexChapterUrl = item.podcastindexChapterUrl,
            podcastIndexTranscriptUrl = item.podcastindexTranscriptUrl,
            podcastIndexTranscriptType = item.podcastindexTranscriptType,
            enclosureMimeType = item.enclosureMimeType,
            enclosureFileSize = item.enclosureFileSize,
            videoUrl = effectiveVideoUrl,
        )
    return patch.takeUnless { it.isEmpty }
}

internal fun sanitizeCandidateHtml(rawHtml: String?, baseUrl: String): String? =
    rawHtml?.let { sanitizeFeedHtml(it, baseUrl = baseUrl) }?.takeIf { it.isNotBlank() }

internal fun pickRicherString(first: String?, second: String?): String? =
    crdtPickRicherText(first, second)

internal fun resolveCandidateMediaType(
    feedType: String,
    resolvedUrl: String,
    audioUrl: String?,
    videoUrl: String?,
): String {
    val isPodcastFeed = feedType.equals(FEED_TYPE_PODCAST, ignoreCase = true)
    return when {
        isPodcastFeed && !audioUrl.isNullOrBlank() -> CONTENT_TYPE_AUDIO
        isPodcastFeed && !videoUrl.isNullOrBlank() -> CONTENT_TYPE_VIDEO
        else -> resolveCandidateContentType(feedType, resolvedUrl)
    }
}

internal fun resolveCandidateContentType(feedType: String, itemUrl: String): String =
    when {
        feedType.equals(FEED_TYPE_ARXIV, ignoreCase = true) || isArxivUrl(itemUrl) -> "paper"
        feedType.equals(FEED_TYPE_YOUTUBE, ignoreCase = true) || isYoutubeUrl(itemUrl) ->
            CONTENT_TYPE_VIDEO
        isDirectAudioUrl(itemUrl) -> CONTENT_TYPE_AUDIO
        else -> "article"
    }

internal fun canonicalizeEntryUrl(rawUrl: String, feedType: String): String {
    val trimmed = rawUrl.trim()
    val ytVideoId = extractYoutubeVideoId(trimmed)
    if (ytVideoId != null) {
        return canonicalYoutubeWatchUrl(ytVideoId)
    }
    val shouldCheckArxiv =
        feedType.equals(FEED_TYPE_ARXIV, ignoreCase = true) ||
            trimmed.contains("arxiv.org/abs/", ignoreCase = true)
    if (shouldCheckArxiv && trimmed.contains("/abs/", ignoreCase = true)) {
        canonicalArxivAbstractUrl(trimmed)?.let {
            return it
        }
    }
    return trimmed
}

internal fun sanitizeFeedHtml(rawHtml: String, baseUrl: String): String =
    sanitizeRocheHtml(rawHtml, baseUrl)

internal fun extractFirstImgUrl(html: String, baseUrl: String): String? =
    urlExtractFirstImageFromHtml(html, baseUrl)

internal fun resolveHealedLegacyFeedTitle(existingTitle: String, batchTitle: String?): String? {
    val norm = normalizePlainText(existingTitle)
    val unwrapped = normalizeFeedPlainText(existingTitle)
    val matchesBatch =
        batchTitle != null &&
            (norm != existingTitle && norm == batchTitle ||
                unwrapped != existingTitle && unwrapped == batchTitle)
    return when {
        matchesBatch -> batchTitle
        batchTitle == null && norm != existingTitle && norm.isNotEmpty() -> norm
        batchTitle == null && unwrapped != existingTitle && unwrapped.isNotEmpty() -> unwrapped
        else -> null
    }
}

internal fun plainTextExcerpt(rawHtml: String, maxChars: Int = MAX_SUMMARY_EXCERPT_CHARS): String =
    truncatePlainTextByCodePoints(normalizePlainText(rawHtml), maxChars)

internal fun stripLeadingBom(text: String): String = text.removePrefix("\uFEFF")

internal suspend fun <T> runBoundedEnrichments(
    items: List<T>,
    action: suspend (T) -> Unit,
) {
    if (items.isEmpty()) return
    val permits = Semaphore(ENRICHMENT_MAX_CONCURRENCY)
    coroutineScope {
        for (item in items) {
            launch { runSingleBoundedEnrichment(permits, item, action) }
        }
    }
}

private suspend fun <T> runSingleBoundedEnrichment(
    permits: Semaphore,
    item: T,
    action: suspend (T) -> Unit,
) = permits.withPermit {
    withTimeoutOrNull(ENRICHMENT_ITEM_TIMEOUT_MS) { runSuspendCatching { action(item) } }
}

private const val FEED_FETCH_FAILED_FALLBACK = "Feed fetch failed"
private const val FEED_XML_PARSE_FAILED_PREFIX = "Feed XML parse failed"
private const val MAX_SUMMARY_EXCERPT_CHARS = 500
private const val MAX_PAPER_SUMMARY_EXCERPT_CHARS = 4_000
private const val MAX_FEED_ERROR_CHARS = 120
private const val MAX_YT_DURATION_ENRICH_PER_POLL = 15
private const val CONTENT_TYPE_AUDIO = "audio"
private const val CONTENT_TYPE_PAPER = "paper"
private const val CONTENT_TYPE_VIDEO = "video"
private const val FEED_TYPE_RSS = "rss"
internal const val FEED_TYPE_ARXIV = "arxiv"
internal const val FEED_TYPE_PODCAST = "podcast"
internal const val FEED_TYPE_YOUTUBE = "youtube"
