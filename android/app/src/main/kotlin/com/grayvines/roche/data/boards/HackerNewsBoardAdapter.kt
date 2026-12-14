package com.grayvines.roche.data.boards

import com.grayvines.roche.core.extractHackerNewsItemId
import com.grayvines.roche.core.formatUtcMillisIso
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.stripHtmlTags
import com.grayvines.roche.data.local.MAX_SQLITE_HTML_CHARS
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.reader.sanitizeRocheHtml
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import uniffi.roche_core_ffi.boardHnParseItemJson
import uniffi.roche_core_ffi.boardHnParseStoryIds

private const val HN_FETCH_CONCURRENCY = 16
private const val HN_OVERFETCH_MIN_EXTRA = 40
private const val MAX_BOARD_SUMMARY_CHARS = 512

class HackerNewsBoardAdapter(private val publicWebFetcher: PublicWebFetcher) : BoardAdapter {
    override val adapterType: BoardAdapterType = BoardAdapterType.HACKER_NEWS

    override fun orderMode(sourceKey: String, sourceConfigJson: String): BoardOrderMode =
        resolveSection(sourceKey, sourceConfigJson).orderMode

    override fun defaultTitle(sourceKey: String, sourceConfigJson: String): String =
        resolveSection(sourceKey, sourceConfigJson).defaultTitle

    override suspend fun fetchSnapshot(
        sourceKey: String,
        sourceConfigJson: String,
        limit: Int,
    ): Result<BoardPollBatch> =
        fetchSlice(
            section = resolveSection(sourceKey, sourceConfigJson),
            offset = 0,
            limit = limit.coerceAtLeast(1),
        )

    override suspend fun fetchPage(
        sourceKey: String,
        sourceConfigJson: String,
        offset: Int,
        limit: Int,
    ): Result<BoardPollBatch> =
        fetchSlice(
            section = resolveSection(sourceKey, sourceConfigJson),
            offset = offset.coerceAtLeast(0),
            limit = limit.coerceAtLeast(1),
        )

    override suspend fun fetchSingleItem(
        sourceKey: String,
        sourceConfigJson: String,
        externalId: String,
    ): Result<BoardPollCandidate?> =
        withContext(Dispatchers.Default) {
            runSuspendCatching {
                val digits =
                    extractHackerNewsItemId(externalId)
                        ?: throw IllegalArgumentException(
                            "Invalid Hacker News item id: $externalId"
                        )
                val raw = publicWebFetcher.fetchJson(buildHackerNewsItemApiUrl(digits)).getOrThrow()
                parseStoryItem(rawJson = raw, fallbackId = digits.toLongOrNull(), rank = 1)
            }
        }

    private suspend fun fetchSlice(
        section: HackerNewsSection,
        offset: Int,
        limit: Int,
    ): Result<BoardPollBatch> =
        withContext(Dispatchers.Default) {
            runSuspendCatching {
                val rawIds = publicWebFetcher.fetchJson(section.apiStoriesUrl).getOrThrow()
                val allIds = parseStoryIds(rawIds)
                val safeOffset = offset.coerceAtLeast(0).coerceAtMost(allIds.size)
                val maxScanEnd =
                    minOf(
                        allIds.size,
                        safeOffset + maxOf(limit * 2, limit + HN_OVERFETCH_MIN_EXTRA),
                    )
                var cursor = safeOffset
                val collected = ArrayList<BoardPollCandidate>(limit)
                while (collected.size < limit && cursor < maxScanEnd) {
                    val remaining = limit - collected.size
                    val chunkEnd = minOf(maxScanEnd, cursor + remaining)
                    collected.addAll(fetchItemsConcurrently(allIds.subList(cursor, chunkEnd)))
                    cursor = chunkEnd
                }
                val ranked = collected.mapIndexed { idx, candidate ->
                    candidate.copy(rank = safeOffset + idx + 1)
                }
                BoardPollBatch(
                    items = ranked,
                    totalAvailable = allIds.size,
                    nextOffset = cursor,
                )
            }
        }

    private suspend fun fetchItemsConcurrently(storyIds: List<Long>): List<BoardPollCandidate> {
        if (storyIds.isEmpty()) return emptyList()
        val semaphore = Semaphore(HN_FETCH_CONCURRENCY)
        return coroutineScope {
            storyIds
                .map { storyId ->
                    async {
                        semaphore.withPermit {
                            val itemUrl = buildHackerNewsItemApiUrl(storyId.toString())
                            val raw = publicWebFetcher.fetchJson(itemUrl).getOrNull()
                            raw?.let {
                                parseStoryItem(rawJson = it, fallbackId = storyId, rank = 1)
                            }
                        }
                    }
                }
                .awaitAll()
                .filterNotNull()
        }
    }

    private fun resolveSection(sourceKey: String, sourceConfigJson: String): HackerNewsSection =
        HackerNewsSection.fromSourceConfigJson(sourceConfigJson, sourceKey) ?: HackerNewsSection.TOP

    companion object {
        internal fun parseStoryIds(rawJson: String): List<Long> = boardHnParseStoryIds(rawJson)

        internal fun parseStoryItem(
            rawJson: String,
            fallbackId: Long? = null,
            rank: Int = 1,
        ): BoardPollCandidate? {
            val parsed =
                boardHnParseItemJson(rawJson = rawJson, fallbackId = fallbackId) ?: return null
            val selfTextHtml =
                parsed.rawSelfText
                    ?.let { sanitizeRocheHtml(it, parsed.discussionUrl) }
                    ?.takeIf { it.isNotBlank() }
                    ?.take(MAX_SQLITE_HTML_CHARS)
            val summary =
                selfTextHtml
                    ?.let { stripHtmlTags(it).take(MAX_BOARD_SUMMARY_CHARS) }
                    ?.takeIf { it.isNotBlank() }
            val publishedAt =
                parsed.publishedAtEpochSecs?.let { secs ->
                    formatUtcMillisIso(Instant.ofEpochSecond(secs))
                }
            return BoardPollCandidate(
                externalId = parsed.externalId,
                rank = rank.coerceAtLeast(1),
                title = parsed.title,
                url = parsed.url,
                discussionUrl = parsed.discussionUrl,
                author = parsed.author,
                domain = parsed.domain,
                publishedAt = publishedAt,
                score = parsed.score?.takeIf { it in 0L..Int.MAX_VALUE }?.toInt(),
                commentCount = parsed.commentCount?.takeIf { it in 0L..Int.MAX_VALUE }?.toInt(),
                summary = summary,
                selfTextHtml = selfTextHtml,
            )
        }
    }
}
