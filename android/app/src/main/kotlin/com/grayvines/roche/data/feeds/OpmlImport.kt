@file:Suppress("MatchingDeclarationName", "TooManyFunctions")

package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.SplitHierarchicalUrl
import com.grayvines.roche.core.TOMBSTONE_ENTITY_FEED
import com.grayvines.roche.core.buildYoutubeChannelFeedUrl
import com.grayvines.roche.core.buildYoutubePlaylistFeedUrl
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.decodePercentUtf8
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.extractHostTitle
import com.grayvines.roche.core.feedNaturalKey
import com.grayvines.roche.core.isPlaceholderFeedTitle
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.isUrlPlaceholderFeedTitle
import com.grayvines.roche.core.isValidYoutubePlaylistId
import com.grayvines.roche.core.isYoutubeChannelId
import com.grayvines.roche.core.splitHierarchicalUrl
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.updateFeedActiveGraph
import com.grayvines.roche.data.local.updateFeedTitleGraph
import com.grayvines.roche.data.local.updateFeedTypeGraph
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.model.FeedType
import java.util.Locale
import java.util.UUID
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser

internal const val MAX_OPML_OUTLINES = 2_000
internal const val MAX_OPML_INPUT_CHARS = 10 * 1024 * 1024

private const val OUTLINE_TAG = "outline"
private const val ATTR_XML_URL = "xmlurl"
private const val ATTR_TITLE = "title"
private const val ATTR_TEXT = "text"
private const val ATTR_TYPE = "type"
private const val ATTR_ROCHE_FEED_TYPE = "rochefeedtype"
private const val ATTR_FEED_TYPE = "feedtype"
private const val PODCAST_TYPE_VALUE = "podcast"
private const val ARXIV_ABS_PREFIX = "/abs/"
private const val ARXIV_PDF_PREFIX = "/pdf/"
private const val PDF_EXTENSION = ".pdf"
private const val PDF_PATH_SUFFIX = "/pdf"
private const val YOUTUBE_FEED_PATH = "/feeds/videos.xml"
private const val YOUTUBE_PLAYLIST_PATH = "/playlist"
private const val YOUTUBE_CHANNEL_SEGMENT = "channel"
private const val QUERY_CHANNEL_ID = "channel_id"
private const val QUERY_PLAYLIST_ID = "playlist_id"
private const val QUERY_LIST = "list"

private val PODCAST_TYPE_ATTR_KEYS = setOf(ATTR_TYPE, ATTR_ROCHE_FEED_TYPE, ATTR_FEED_TYPE)
private val ARXIV_PAPER_PATH_PREFIXES = listOf(ARXIV_ABS_PREFIX, ARXIV_PDF_PREFIX)
private val ARXIV_PAPER_PATH_SUFFIXES = listOf(PDF_EXTENSION, PDF_PATH_SUFFIX)
private val OPML_ARXIV_HOSTS =
    setOf("arxiv.org", "www.arxiv.org", "rss.arxiv.org", "export.arxiv.org")
private val RUST_YOUTUBE_WEB_HOSTS =
    setOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com")
private val RUST_YOUTUBE_SHORT_HOSTS = setOf("youtu.be", "www.youtu.be")
private val RUST_YOUTUBE_HOSTS = RUST_YOUTUBE_WEB_HOSTS + RUST_YOUTUBE_SHORT_HOSTS

internal data class ParsedOpmlOutline(
    val feedType: FeedType,
    val xmlUrl: String,
    val title: String?,
)

internal fun parseOpmlDocument(opmlXml: String): List<ParsedOpmlOutline> {
    require(opmlXml.length <= MAX_OPML_INPUT_CHARS) { "OPML file is too large" }
    if (opmlXml.isBlank()) return emptyList()
    val doc = Jsoup.parse(opmlXml, "", Parser.xmlParser())
    val results = ArrayList<ParsedOpmlOutline>()
    for (element in doc.allElements) {
        if (results.size >= MAX_OPML_OUTLINES) break
        if (element.tagName().equals(OUTLINE_TAG, ignoreCase = true)) {
            parseOutlineElement(element)?.let(results::add)
        }
    }
    return results
}

private fun parseOutlineElement(element: Element): ParsedOpmlOutline? {
    var rawXmlUrl: String? = null
    var title: String? = null
    var text: String? = null
    var explicitPodcast = false

    for (attr in element.attributes()) {
        val key = attr.key
        when {
            key.equals(ATTR_XML_URL, ignoreCase = true) -> rawXmlUrl = attr.value
            key.equals(ATTR_TITLE, ignoreCase = true) -> title = attr.value
            key.equals(ATTR_TEXT, ignoreCase = true) -> text = attr.value
            isPodcastTypeAttribute(key, attr.value) -> explicitPodcast = true
        }
    }

    val canonicalUrl = rawXmlUrl?.let(::canonicalizePublicOpmlUrl)
    val normalized = canonicalUrl?.let { url -> normalizeOpmlFeedUrl(url, explicitPodcast) }
    return normalized?.let { (feedType, normalizedUrl) ->
        ParsedOpmlOutline(
            feedType = feedType,
            xmlUrl = normalizedUrl,
            title = title ?: text,
        )
    }
}

private fun canonicalizePublicOpmlUrl(rawUrl: String): String? {
    val cleaned = rawUrl.trim().filterNot { it == '\t' || it == '\r' || it == '\n' }
    if (cleaned.isEmpty() || !isSyncablePublicUrl(cleaned)) return null
    val canonicalUrl = canonicalizeSyncUrl(cleaned)
    return canonicalUrl.takeIf(::isSyncablePublicUrl)
}

private fun isPodcastTypeAttribute(key: String, value: String): Boolean =
    key.lowercase(Locale.ROOT) in PODCAST_TYPE_ATTR_KEYS &&
        value.trim().equals(PODCAST_TYPE_VALUE, ignoreCase = true)

private fun normalizeOpmlFeedUrl(
    canonicalUrl: String,
    explicitPodcast: Boolean,
): Pair<FeedType, String>? {
    val split = splitHierarchicalUrl(canonicalUrl) ?: return null
    val host = split.host.trimEnd('.')
    return resolveYoutubeOpmlFeed(split, canonicalUrl, explicitPodcast)
        ?: when {
            host in OPML_ARXIV_HOSTS ->
                if (isSingleArxivPaperPath(split.rawPath)) {
                    null
                } else {
                    FeedType.ARXIV to canonicalUrl
                }
            explicitPodcast -> FeedType.PODCAST to canonicalUrl
            else -> FeedType.RSS to canonicalUrl
        }
}

private fun resolveYoutubeOpmlFeed(
    split: SplitHierarchicalUrl,
    canonicalUrl: String,
    explicitPodcast: Boolean,
): Pair<FeedType, String>? {
    val host = split.host.trimEnd('.')
    if (host !in RUST_YOUTUBE_HOSTS) return null
    val isYoutubeFeed = host in RUST_YOUTUBE_WEB_HOSTS && split.rawPath == YOUTUBE_FEED_PATH
    val channelId = if (isYoutubeFeed) null else extractOpmlYoutubeChannelId(split)
    val playlistId =
        if (isYoutubeFeed || channelId != null) {
            null
        } else {
            extractOpmlYoutubePlaylistId(split)
        }
    return when {
        isYoutubeFeed -> FeedType.YOUTUBE to canonicalUrl
        channelId != null -> FeedType.YOUTUBE to buildYoutubeChannelFeedUrl(channelId)
        playlistId != null -> FeedType.YOUTUBE to buildYoutubePlaylistFeedUrl(playlistId)
        !explicitPodcast -> FeedType.YOUTUBE to canonicalUrl
        else -> null
    }
}

private fun extractOpmlYoutubeChannelId(split: SplitHierarchicalUrl): String? {
    if (split.host.trimEnd('.') !in RUST_YOUTUBE_WEB_HOSTS) return null
    return extractQueryParamMatching(split.rawQuery, QUERY_CHANNEL_ID, ::isYoutubeChannelId)
        ?: split.rawPath.split('/').let { segments ->
            (0 until segments.lastIndex)
                .asSequence()
                .filter { idx -> segments[idx] == YOUTUBE_CHANNEL_SEGMENT }
                .map { idx -> segments[idx + 1] }
                .firstOrNull(::isYoutubeChannelId)
        }
}

private fun extractOpmlYoutubePlaylistId(split: SplitHierarchicalUrl): String? {
    if (split.host.trimEnd('.') !in RUST_YOUTUBE_WEB_HOSTS) return null
    val queryKey =
        when {
            split.rawPath == YOUTUBE_FEED_PATH -> QUERY_PLAYLIST_ID
            split.rawPath.trimEnd('/') == YOUTUBE_PLAYLIST_PATH -> QUERY_LIST
            else -> null
        }
    return queryKey?.let { key ->
        extractQueryParamMatching(split.rawQuery, key, ::isValidYoutubePlaylistId)
    }
}

private fun extractQueryParamMatching(
    rawQuery: String?,
    key: String,
    predicate: (String) -> Boolean,
): String? {
    if (rawQuery.isNullOrBlank()) return null
    val prefix = "$key="
    return rawQuery
        .split('&')
        .asSequence()
        .filter { it.startsWith(prefix) }
        .map { decodePercentUtf8(it.removePrefix(prefix)).trim() }
        .firstOrNull(predicate)
}

private fun isSingleArxivPaperPath(rawPath: String): Boolean {
    val lowerPath = rawPath.lowercase(Locale.ROOT)
    return ARXIV_PAPER_PATH_PREFIXES.any(lowerPath::startsWith) ||
        ARXIV_PAPER_PATH_SUFFIXES.any(lowerPath::endsWith)
}

internal suspend fun importOpmlOutlinesInDao(
    dao: RocheDao,
    outlines: List<ParsedOpmlOutline>,
    nodeId: String,
): Int {
    if (outlines.isEmpty()) return 0
    val existingFeeds = dao.getAllFeeds()
    val existingByCanonUrl = HashMap<String, FeedRow>(existingFeeds.size)
    val existingIds = HashSet<String>(existingFeeds.size)
    for (feed in existingFeeds) {
        existingIds.add(feed.id)
        val key = canonicalizeSyncUrl(feed.url)
        val previous = existingByCanonUrl[key]
        if (previous == null || !previous.isActive && feed.isActive) {
            existingByCanonUrl[key] = feed
        }
    }

    var importedCount = 0
    for (outline in outlines) {
        val imported =
            importSingleOpmlOutlineInDao(
                dao = dao,
                outline = outline,
                nodeId = nodeId,
                existingByCanonUrl = existingByCanonUrl,
                existingIds = existingIds,
            )
        if (imported) {
            importedCount += 1
        }
    }
    return importedCount
}

private suspend fun importSingleOpmlOutlineInDao(
    dao: RocheDao,
    outline: ParsedOpmlOutline,
    nodeId: String,
    existingByCanonUrl: MutableMap<String, FeedRow>,
    existingIds: MutableSet<String>,
): Boolean {
    val canonUrl = canonicalizeSyncUrl(outline.xmlUrl)
    val detId = deterministicFeedId(canonUrl)
    val cleanTitle = outline.title?.trim()?.takeIf { it.isNotEmpty() }

    dao.deleteTombstone(TOMBSTONE_ENTITY_FEED, feedNaturalKey(canonUrl))
    dao.deleteTombstone(TOMBSTONE_ENTITY_FEED, detId)

    val existing = existingByCanonUrl[canonUrl]
    return when {
        existing != null && existing.isActive -> {
            false
        }
        existing != null -> {
            existingByCanonUrl[canonUrl] =
                reactivateArchivedOpmlFeed(dao, existing, outline, cleanTitle, nodeId)
            true
        }
        else -> {
            val inserted = insertNewOpmlFeed(dao, outline, detId, nodeId, existingIds)
            existingIds.add(inserted.id)
            existingByCanonUrl[canonUrl] = inserted
            true
        }
    }
}

private suspend fun reactivateArchivedOpmlFeed(
    dao: RocheDao,
    existing: FeedRow,
    outline: ParsedOpmlOutline,
    cleanTitle: String?,
    nodeId: String,
): FeedRow {
    dao.deleteTombstone(TOMBSTONE_ENTITY_FEED, existing.id)
    dao.updateFeedActiveGraph(
        feedId = existing.id,
        isActive = true,
        markDirty = true,
        nodeId = nodeId,
    )
    val existingFeedTitle = dao.getFeedSourceById(existing.id)?.feedTitle
    val hasOnlyPlaceholderTitle =
        isPlaceholderFeedTitle(existingFeedTitle, existing.url) &&
            isPlaceholderFeedTitle(existing.title, existing.url)
    val titleToFill =
        cleanTitle
            ?.takeUnless { isUrlPlaceholderFeedTitle(it, existing.url) }
            ?.takeIf { hasOnlyPlaceholderTitle }
    if (titleToFill != null) {
        dao.updateFeedTitleGraph(
            feedId = existing.id,
            cleanTitle = titleToFill,
            markDirty = true,
            nodeId = nodeId,
        )
    }
    val promoteToPodcast =
        outline.feedType == FeedType.PODCAST &&
            FeedType.fromWireValue(existing.feedType) == FeedType.RSS
    if (promoteToPodcast) {
        dao.updateFeedTypeGraph(
            feedId = existing.id,
            targetFeedType = FeedType.PODCAST.wireValue,
            markDirty = true,
            nodeId = nodeId,
        )
    }
    return existing.copy(
        isActive = true,
        title = titleToFill ?: existing.title,
        feedType = if (promoteToPodcast) FeedType.PODCAST.wireValue else existing.feedType,
    )
}

private suspend fun insertNewOpmlFeed(
    dao: RocheDao,
    outline: ParsedOpmlOutline,
    detId: String,
    nodeId: String,
    existingIds: Set<String>,
): FeedRow {
    val canonicalUrl = canonicalizeSyncUrl(outline.xmlUrl)
    val cleanTitle =
        outline.title?.trim()?.takeIf {
            it.isNotEmpty() && !isUrlPlaceholderFeedTitle(it, canonicalUrl)
        }
    val feedId =
        if (detId in existingIds || dao.getFeedById(detId) != null) {
            UUID.randomUUID().toString()
        } else {
            detId
        }
    val row =
        FeedRow(
            id = feedId,
            title = cleanTitle ?: extractHostTitle(canonicalUrl),
            url = canonicalUrl,
            siteUrl = null,
            feedType = outline.feedType.wireValue,
            lastPolled = null,
        )
    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
    dao.upsertFeed(
        feed = row,
        markDirty = true,
        hlcOverride = hlc,
        nodeId = nodeId,
    )
    return row
}
