package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.extractHtmlFaviconUrls
import com.grayvines.roche.core.isFeedProxyHost
import com.grayvines.roche.core.isHttpsUrl
import com.grayvines.roche.core.isSvgFaviconUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.resolveAndValidateFaviconUrl
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.upgradeHttpDefaultPortToHttps
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.updateFeedThumbnailIfMissingInTx
import com.grayvines.roche.data.remote.PublicWebFetcher
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.roche_core_ffi.urlParse

private const val DEFAULT_FAVICON_COOLDOWN_MS = 24L * 60L * 60L * 1_000L
private const val MAX_FAVICON_COOLDOWN_ENTRIES = 2_048
private const val FAVICON_HOMEPAGE_FETCH_TIMEOUT_MS = 6_000L
private const val FAVICON_PROBE_TIMEOUT_MS = 4_000L
private const val FAVICON_DISCOVERY_TOTAL_TIMEOUT_MS = 10_000L
internal const val DISCOVERY_FAVICON_PROBE_TOTAL_TIMEOUT_MS = 6_000L
private const val MAX_FAVICON_PROBE_CANDIDATES = 6
private const val FEED_TYPE_ARXIV = "arxiv"
private const val ARXIV_HOMEPAGE_URL = "https://arxiv.org/"
private const val ARXIV_RSS_HOST = "rss.arxiv.org"

/**
 * Bounded in-memory negative cache preventing repeated homepage/favicon probes on every poll for
 * feeds whose websites genuinely lack a usable raster favicon.
 */
internal class FeedFaviconDiscoveryCooldown(
    private val ttlMs: Long = DEFAULT_FAVICON_COOLDOWN_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val misses = ConcurrentHashMap<String, Long>()

    private fun key(feedId: String, feedUrl: String): String = "$feedId\u0000$feedUrl"

    fun isOnCooldown(feedId: String, feedUrl: String): Boolean {
        val k = key(feedId, feedUrl)
        val recordedAt = misses[k] ?: return false
        val elapsed = clockMs() - recordedAt
        return if (elapsed in 0L until ttlMs) {
            true
        } else {
            misses.remove(k, recordedAt)
            false
        }
    }

    fun recordMiss(feedId: String, feedUrl: String) {
        val k = key(feedId, feedUrl)
        val now = clockMs()
        if (misses.size >= MAX_FAVICON_COOLDOWN_ENTRIES && !misses.containsKey(k)) {
            misses.entries.removeIf { now - it.value >= ttlMs }
            if (misses.size >= MAX_FAVICON_COOLDOWN_ENTRIES) {
                misses.entries.minByOrNull { it.value }?.key?.let { misses.remove(it) }
            }
        }
        misses[k] = now
    }

    fun clear(feedId: String, feedUrl: String) {
        misses.remove(key(feedId, feedUrl))
    }

    fun clearAll() {
        misses.clear()
    }
}

internal val defaultFeedFaviconCooldown = FeedFaviconDiscoveryCooldown()

internal fun resolveFaviconHomepageUrl(
    feedType: String,
    feedUrl: String,
    siteUrl: String?,
): String? {
    if (feedType.equals(FEED_TYPE_YOUTUBE, ignoreCase = true)) return null
    val cleanSite = siteUrl?.trim()?.takeIf { it.isNotEmpty() && isSyncablePublicUrl(it) }
    return if (feedType.equals(FEED_TYPE_ARXIV, ignoreCase = true)) {
        resolveArxivHomepageUrl(cleanSite)
    } else {
        resolveGeneralHomepageUrl(cleanSite, feedUrl)
    }
}

private fun resolveArxivHomepageUrl(cleanSite: String?): String {
    val parsedSite = cleanSite?.let(::urlParse)
    val validArxivSite =
        parsedSite != null &&
            !isFeedProxyHost(parsedSite.host) &&
            !parsedSite.host.equals(ARXIV_RSS_HOST, ignoreCase = true) &&
            !parsedSite.path.startsWith("/rss/")
    return if (validArxivSite) {
        ensureHttpsPublicUrl(cleanSite) ?: ARXIV_HOMEPAGE_URL
    } else {
        ARXIV_HOMEPAGE_URL
    }
}

private fun resolveGeneralHomepageUrl(cleanSite: String?, feedUrl: String): String? {
    val siteCandidate =
        cleanSite
            ?.takeIf { urlParse(it)?.let { p -> !isFeedProxyHost(p.host) } == true }
            ?.let(::ensureHttpsPublicUrl)
    if (siteCandidate != null) return siteCandidate
    val cleanFeed = feedUrl.trim().takeIf { it.isNotEmpty() && isSyncablePublicUrl(it) }
    val parsedFeed = cleanFeed?.let(::urlParse)?.takeUnless { isFeedProxyHost(it.host) }
    return parsedFeed
        ?.let { buildOriginRootUrl(it.scheme, it.host, it.port?.toInt()) }
        ?.let(::ensureHttpsPublicUrl)
}

internal fun buildHttpsFaviconProbeCandidates(
    initialCandidates: List<String>,
    homepageUrl: String?,
): List<String> {
    val out = ArrayList<String>(MAX_FAVICON_PROBE_CANDIDATES)
    val seen = HashSet<String>(MAX_FAVICON_PROBE_CANDIDATES)
    for (raw in initialCandidates) {
        appendHttpsRasterCandidate(out, seen, raw, homepageUrl)
        if (out.size >= MAX_FAVICON_PROBE_CANDIDATES) return out
    }
    val parsedHome = homepageUrl?.let(::urlParse)
    if (parsedHome != null) {
        val origin =
            buildOriginRootUrl(parsedHome.scheme, parsedHome.host, parsedHome.port?.toInt())
                .trimEnd('/')
        appendHttpsRasterCandidate(out, seen, "$origin/favicon.ico", homepageUrl)
        appendHttpsRasterCandidate(out, seen, "$origin/apple-touch-icon.png", homepageUrl)
    }
    return out
}

internal suspend fun probeFirstRasterFaviconCandidate(
    publicWebFetcher: PublicWebFetcher,
    initialCandidates: List<String>,
    homepageUrl: String?,
    totalTimeoutMs: Long = FAVICON_DISCOVERY_TOTAL_TIMEOUT_MS,
): String? {
    val probeCandidates = buildHttpsFaviconProbeCandidates(initialCandidates, homepageUrl)
    if (probeCandidates.isEmpty()) return null
    return withTimeoutOrNull(totalTimeoutMs) {
        probeCandidates.firstOrNull { candidate ->
            withTimeoutOrNull(FAVICON_PROBE_TIMEOUT_MS) {
                publicWebFetcher.probeRasterFavicon(candidate)
            } == true
        }
    }
}

internal suspend fun discoverBestRasterFaviconOnDevice(
    publicWebFetcher: PublicWebFetcher,
    feedType: String,
    feedUrl: String,
    siteUrl: String?,
    preDiscoveredIconUrl: String? = null,
): String? {
    if (feedType.equals(FEED_TYPE_YOUTUBE, ignoreCase = true)) return null
    val homepageUrl = resolveFaviconHomepageUrl(feedType, feedUrl, siteUrl)
    return withTimeoutOrNull(FAVICON_DISCOVERY_TOTAL_TIMEOUT_MS) {
        val rawCandidates = ArrayList<String>(MAX_FAVICON_PROBE_CANDIDATES)
        preDiscoveredIconUrl?.trim()?.takeIf { it.isNotEmpty() }?.let(rawCandidates::add)
        if (homepageUrl != null) {
            val html =
                withTimeoutOrNull(FAVICON_HOMEPAGE_FETCH_TIMEOUT_MS) {
                    publicWebFetcher.fetchHtml(homepageUrl).getOrNull()
                }
            if (!html.isNullOrBlank()) {
                rawCandidates.addAll(extractHtmlFaviconUrls(html, homepageUrl))
            }
        }
        val probeCandidates = buildHttpsFaviconProbeCandidates(rawCandidates, homepageUrl)
        probeCandidates.firstOrNull { candidate ->
            withTimeoutOrNull(FAVICON_PROBE_TIMEOUT_MS) {
                publicWebFetcher.probeRasterFavicon(candidate)
            } == true
        }
    }
}

internal suspend fun discoverFeedFaviconIfMissing(
    dao: RocheDao,
    publicWebFetcher: PublicWebFetcher,
    feed: FeedRow,
    batchFeedThumbnailUrl: String?,
    canAutoDiscover: Boolean,
    nowIso: String,
    syncableFeed: Boolean,
    nodeId: String,
    writeLock: DbWriteLock,
    cooldown: FeedFaviconDiscoveryCooldown = defaultFeedFaviconCooldown,
): String? {
    if (!canAutoDiscover || !feed.thumbnailUrl.isNullOrBlank()) return null
    if (feed.feedType.equals(FEED_TYPE_YOUTUBE, ignoreCase = true)) return null
    if (cooldown.isOnCooldown(feed.id, feed.url)) return null

    val discovered = runSuspendCatching {
        discoverBestRasterFaviconOnDevice(
            publicWebFetcher = publicWebFetcher,
            feedType = feed.feedType,
            feedUrl = feed.url,
            siteUrl = feed.siteUrl,
            preDiscoveredIconUrl = batchFeedThumbnailUrl,
        )
    }
        .getOrNull()
    if (discovered == null) {
        cooldown.recordMiss(feed.id, feed.url)
        return null
    }
    cooldown.clear(feed.id, feed.url)
    val persisted =
        writeLock.withWriteTx(dao) {
            dao.updateFeedThumbnailIfMissingInTx(
                feedId = feed.id,
                thumbnailUrl = discovered,
                nowIso = nowIso,
                nodeId = nodeId,
                markDirty = syncableFeed,
            )
        }
    return if (persisted) discovered else null
}

private fun appendHttpsRasterCandidate(
    out: MutableList<String>,
    seen: MutableSet<String>,
    raw: String,
    baseUrl: String?,
) {
    if (out.size >= MAX_FAVICON_PROBE_CANDIDATES) return
    val validated = resolveAndValidateFaviconUrl(raw, baseUrl) ?: return
    if (isSvgFaviconUrl(validated)) return
    val httpsUrl = ensureHttpsPublicUrl(validated) ?: return
    if (seen.add(httpsUrl)) {
        out.add(httpsUrl)
    }
}

private fun ensureHttpsPublicUrl(rawUrl: String): String? =
    if (isHttpsUrl(rawUrl)) {
        rawUrl.trim().takeIf(::isSyncablePublicUrl)
    } else {
        upgradeHttpDefaultPortToHttps(rawUrl)
    }

private fun buildOriginRootUrl(scheme: String, host: String, port: Int?): String {
    val formattedHost =
        if (':' in host && !host.startsWith('[')) {
            "[$host]"
        } else {
            host
        }
    val portSuffix = if (port != null) ":$port" else ""
    return "$scheme://$formattedHost$portSuffix/"
}
