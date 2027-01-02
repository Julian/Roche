package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.ExtractedDocumentMetadata
import com.grayvines.roche.core.SCHEME_ARXIV
import com.grayvines.roche.core.SCHEME_DOI
import com.grayvines.roche.core.SCHEME_ISBN
import com.grayvines.roche.core.buildYoutubeChannelFeedUrl
import com.grayvines.roche.core.buildYoutubeChannelUrl
import com.grayvines.roche.core.buildYoutubePlaylistFeedUrl
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.canonicalizeYoutubeWebUrl
import com.grayvines.roche.core.classifyArticleFetchError
import com.grayvines.roche.core.createUnextractableFetchError
import com.grayvines.roche.core.deriveYoutubeFeedExternalUrl
import com.grayvines.roche.core.extractArxivIdFromText
import com.grayvines.roche.core.extractArxivIdentifier
import com.grayvines.roche.core.extractHostTitle
import com.grayvines.roche.core.extractYoutubePlaylistId
import com.grayvines.roche.core.fillMissingFrom
import com.grayvines.roche.core.formatDurationSecondsLabel
import com.grayvines.roche.core.inferFeedTypeWireValue
import com.grayvines.roche.core.isArxivPaperUrl
import com.grayvines.roche.core.isArxivUrl
import com.grayvines.roche.core.isBareYoutubeHandle
import com.grayvines.roche.core.isDirectFeedUrl
import com.grayvines.roche.core.isEmpty
import com.grayvines.roche.core.isHttpOrHttpsUrl
import com.grayvines.roche.core.isLikelyFeedUrl
import com.grayvines.roche.core.isLocalDocumentUrl
import com.grayvines.roche.core.isLocalEpubUrl
import com.grayvines.roche.core.isLocalPdfUrl
import com.grayvines.roche.core.isPlaceholderEntryTitle
import com.grayvines.roche.core.isPlaceholderFeedTitle
import com.grayvines.roche.core.isSubscriptionWrapperUrl
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.isValidArxivId
import com.grayvines.roche.core.isYoutubeChannelId
import com.grayvines.roche.core.isYoutubeChannelOrFeed
import com.grayvines.roche.core.isYoutubeFeedUrl
import com.grayvines.roche.core.isYoutubeUrl
import com.grayvines.roche.core.normalizeDoi
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.selectRasterHttpsFaviconUrl
import com.grayvines.roche.core.unwrapFeedSubscriptionUrl
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.DocumentEnrichmentPatch
import com.grayvines.roche.data.local.MAX_SQLITE_HTML_CHARS
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.applyDocumentEnrichment
import com.grayvines.roche.data.local.recordEntryFetchError
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.media.findCachedPdfFileForEntry
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.inferContentType
import java.io.File
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.roche_core.ArticleFetchError as CoreArticleFetchError
import uniffi.roche_core.DiscoveredFeedMetadata
import uniffi.roche_core_ffi.feedDiscoverMetadata
import uniffi.roche_core_ffi.htmlExtractSnapshot

internal data class DiscoveredFeedResult(
    val feedUrl: String,
    val siteTitle: String?,
    val siteUrl: String? = null,
    val prefetchedBatch: ParsedFeedBatch? = null,
    val thumbnailUrl: String? = null,
    val resolvedFeedType: FeedType = FeedType.RSS,
)

internal data class ExtractedWebPageSnapshot(
    val title: String?,
    val author: String?,
    val summary: String?,
    val contentHtml: String?,
    val thumbnailUrl: String?,
    val authors: List<String> = listOfNotNull(author),
    val publishedAt: String? = null,
    val releaseYear: Int? = null,
    val doi: String? = null,
    val isbn: String? = null,
    val duration: String? = null,
)

internal const val DEFAULT_FEED_DISCOVERY_TIMEOUT_MS = 15_000L

internal fun isLikelyAddFeedInput(rawUrl: String): Boolean {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return false
    val normalized = normalizeUserSubmittedUrl(trimmed)
    return isLikelyFeedUrl(trimmed) ||
        isLikelyFeedUrl(normalized) ||
        isSubscribablePodcastDirectoryUrl(trimmed) ||
        isSubscribablePodcastDirectoryUrl(normalized)
}

internal fun normalizeUserSubmittedUrl(
    rawInput: String,
    rewriteYoutubeFeedUrls: Boolean = true,
): String {
    val trimmed = rawInput.trim()
    if (trimmed.isEmpty()) return trimmed
    unwrapFeedSubscriptionUrl(trimmed)?.let {
        return it
    }
    return when {
        isYoutubeChannelId(trimmed) ->
            if (rewriteYoutubeFeedUrls) {
                buildYoutubeChannelFeedUrl(trimmed)
            } else {
                buildYoutubeChannelUrl(trimmed)
            }
        isBareYoutubeHandle(trimmed) -> "https://www.youtube.com/$trimmed"
        rewriteYoutubeFeedUrls && extractYoutubePlaylistId(trimmed) != null ->
            buildYoutubePlaylistFeedUrl(extractYoutubePlaylistId(trimmed).orEmpty())
        isHttpOrHttpsUrl(trimmed) || isLocalDocumentUrl(trimmed) -> trimmed
        "://" in trimmed -> trimmed
        else -> "https://$trimmed"
    }
}

internal fun validateEditedFeedUrl(rawInput: String, currentFeedType: FeedType): String {
    val trimmed = rawInput.trim()
    require(trimmed.isNotEmpty()) { "Feed URL cannot be empty" }
    val preCanonical = canonicalizeFeedUrl(normalizeUserSubmittedUrl(trimmed))
    val normalized = canonicalizeSyncUrl(preCanonical)
    require(!isSubscriptionWrapperUrl(normalized)) { INVALID_SUBSCRIPTION_WRAPPER_ERROR }
    require(normalized.none(Char::isWhitespace) && isSyncablePublicUrl(normalized)) {
        "Enter a valid public http:// or https:// feed URL"
    }
    validateEditedFeedUrlForType(trimmed, normalized, currentFeedType)
    return normalized
}

private fun validateEditedFeedUrlForType(
    rawTrimmed: String,
    normalizedUrl: String,
    currentFeedType: FeedType,
) {
    when (currentFeedType) {
        FeedType.YOUTUBE -> {
            require(isYoutubeFeedUrl(normalizedUrl)) {
                "YouTube feed URL must be a @handle, channel ID, /channel/UC... URL, /playlist?list=... URL, or youtube.com/feeds/videos.xml URL"
            }
        }
        FeedType.ARXIV -> {
            require(isArxivUrl(normalizedUrl)) { "arXiv feed URL must point to arxiv.org" }
            val path = runCatching { URI.create(normalizedUrl).path.orEmpty() }.getOrDefault("")
            val isSinglePaper =
                isArxivPaperUrl(normalizedUrl) ||
                    path.startsWith("/abs/") ||
                    path.startsWith("/pdf/") ||
                    path.endsWith(".pdf", ignoreCase = true)
            require(!isSinglePaper) { "URL points to a single arXiv paper, not an arXiv feed" }
        }
        FeedType.RSS,
        FeedType.PODCAST,
        FeedType.SAVED -> {
            val isYoutubeTarget =
                isYoutubeChannelOrFeed(rawTrimmed) || isYoutubeChannelOrFeed(normalizedUrl)
            require(!isYoutubeTarget && !isArxivUrl(normalizedUrl)) {
                "Feed URL points to a different source kind than this feed"
            }
        }
    }
}

internal suspend fun discoverFeedFromUrl(
    publicWebFetcher: PublicWebFetcher,
    rawInputUrl: String,
    explicitFeedType: FeedType? = null,
    hintedFeedType: FeedType? = null,
    timeoutMs: Long? = DEFAULT_FEED_DISCOVERY_TIMEOUT_MS,
): Result<DiscoveredFeedResult> =
    withContext(Dispatchers.Default) {
        runSuspendCatching {
            val trimmed = rawInputUrl.trim()
            val inputHintFeedType =
                inferFeedTypeWireValue(trimmed).takeUnless { it == FeedType.RSS.wireValue }
                    ?: hintedFeedType?.wireValue
            val normalizedUrl = canonicalizeFeedUrl(normalizeUserSubmittedUrl(trimmed))
            check(normalizedUrl.isNotBlank()) { "Enter a valid site or feed URL" }
            require(!isSubscriptionWrapperUrl(normalizedUrl)) { INVALID_SUBSCRIPTION_WRAPPER_ERROR }
            require(isSyncablePublicUrl(normalizedUrl)) {
                "Enter a valid public http:// or https:// site or feed URL"
            }
            if (timeoutMs != null) {
                withTimeoutOrNull(timeoutMs) {
                    probeSiteForRssFeed(
                        publicWebFetcher = publicWebFetcher,
                        siteUrl = normalizedUrl,
                        explicitFeedType = explicitFeedType,
                        inputHintFeedType = inputHintFeedType,
                    )
                } ?: error("Timed out finding feed")
            } else {
                probeSiteForRssFeed(
                    publicWebFetcher = publicWebFetcher,
                    siteUrl = normalizedUrl,
                    explicitFeedType = explicitFeedType,
                    inputHintFeedType = inputHintFeedType,
                )
            }
        }
    }

private suspend fun probeSiteForRssFeed(
    publicWebFetcher: PublicWebFetcher,
    siteUrl: String,
    explicitFeedType: FeedType? = null,
    inputHintFeedType: String? = null,
): DiscoveredFeedResult {
    classifyPodcastDirectoryUrl(siteUrl)?.let { directory ->
        return discoverPodcastDirectoryFeed(
            publicWebFetcher = publicWebFetcher,
            directory = directory,
            directoryUrl = siteUrl,
            explicitFeedType = explicitFeedType,
            inputHintFeedType = inputHintFeedType,
        )
    }
    return probeDirectOrHtmlFeed(
        publicWebFetcher = publicWebFetcher,
        siteUrl = siteUrl,
        explicitFeedType = explicitFeedType,
        inputHintFeedType = inputHintFeedType,
        allowPageAsSiteUrl = true,
    )
}

internal suspend fun probeDirectOrHtmlFeed(
    publicWebFetcher: PublicWebFetcher,
    siteUrl: String,
    explicitFeedType: FeedType? = null,
    inputHintFeedType: String? = null,
    allowPageAsSiteUrl: Boolean = true,
): DiscoveredFeedResult {
    val allowPodcastAutoDetect = explicitFeedType == null
    val explicitWire = explicitFeedType?.wireValue
    val isYoutubeHtmlPage = isYoutubeUrl(siteUrl) && !isYoutubeFeedUrl(siteUrl)
    val effectiveSiteUrl = if (isYoutubeHtmlPage) canonicalizeYoutubeWebUrl(siteUrl) else siteUrl
    val directBaseType = resolveDiscoveryFeedType(effectiveSiteUrl, explicitWire, inputHintFeedType)
    val pageBody =
        fetchDiscoveryPageBody(publicWebFetcher, effectiveSiteUrl, isYoutubeHtmlPage)
            ?: return DiscoveredFeedResult(
                feedUrl = effectiveSiteUrl,
                siteTitle = null,
                resolvedFeedType = FeedType.fromWireValue(directBaseType),
            )
    val directFeed =
        parseDirectFeedCandidate(
            pageBody = pageBody,
            siteUrl = effectiveSiteUrl,
            isYoutubeHtmlPage = isYoutubeHtmlPage,
            baseFeedType = directBaseType,
            allowPodcastAutoDetect = allowPodcastAutoDetect,
        )
    if (directFeed != null) {
        val resolvedType =
            FeedType.fromWireValue(
                resolveDiscoveredBatchFeedType(
                    baseFeedType = directBaseType,
                    batchResolvedFeedType = directFeed.resolvedFeedType ?: directBaseType,
                    allowPodcastAutoDetect = allowPodcastAutoDetect,
                )
            )
        return buildDirectFeedDiscoveryResult(directFeed, effectiveSiteUrl, resolvedType)
    }

    val meta = feedDiscoverMetadata(rawHtml = pageBody, baseUrl = effectiveSiteUrl)
    return probeCandidateListOrNull(
        publicWebFetcher = publicWebFetcher,
        effectiveSiteUrl = effectiveSiteUrl,
        isYoutubeHtmlPage = isYoutubeHtmlPage,
        candidates = meta.candidates,
        meta = meta,
        explicitWire = explicitWire,
        inputHintFeedType = inputHintFeedType,
        allowPodcastAutoDetect = allowPodcastAutoDetect,
        allowPageAsSiteUrl = allowPageAsSiteUrl,
    ) ?: error("No RSS, Atom, or JSON feed found at ${extractHostTitle(effectiveSiteUrl)}")
}

internal suspend fun probeCandidateListOrNull(
    publicWebFetcher: PublicWebFetcher,
    effectiveSiteUrl: String,
    isYoutubeHtmlPage: Boolean,
    candidates: List<String>,
    meta: DiscoveredFeedMetadata,
    explicitWire: String?,
    inputHintFeedType: String?,
    allowPodcastAutoDetect: Boolean,
    allowPageAsSiteUrl: Boolean = true,
): DiscoveredFeedResult? {
    val pageTitle = if (isYoutubeHtmlPage) meta.youtubeChannelTitle else meta.pageTitle
    for (candidateUrl in candidates.take(MAX_DISCOVERY_PROBES)) {
        val candBaseType = resolveDiscoveryFeedType(candidateUrl, explicitWire, inputHintFeedType)
        val probed =
            probeCandidateFeedUrl(
                publicWebFetcher = publicWebFetcher,
                candidateUrl = candidateUrl,
                baseFeedType = candBaseType,
                allowPodcastAutoDetect = allowPodcastAutoDetect,
            )
        if (probed != null) {
            return buildProbedHtmlFeedDiscoveryResult(
                publicWebFetcher = publicWebFetcher,
                effectiveSiteUrl = effectiveSiteUrl,
                isYoutubeHtmlPage = isYoutubeHtmlPage,
                candidateUrl = candidateUrl,
                candBaseType = candBaseType,
                probed = probed,
                meta = meta,
                pageTitle = if (allowPageAsSiteUrl) pageTitle else null,
                allowPodcastAutoDetect = allowPodcastAutoDetect,
                allowPageAsSiteUrl = allowPageAsSiteUrl,
            )
        }
    }
    return null
}

private suspend fun buildProbedHtmlFeedDiscoveryResult(
    publicWebFetcher: PublicWebFetcher,
    effectiveSiteUrl: String,
    isYoutubeHtmlPage: Boolean,
    candidateUrl: String,
    candBaseType: String,
    probed: ParsedFeedBatch,
    meta: DiscoveredFeedMetadata,
    pageTitle: String?,
    allowPodcastAutoDetect: Boolean,
    allowPageAsSiteUrl: Boolean,
): DiscoveredFeedResult {
    val cleanProbedTitle =
        probed.title?.trim()?.takeIf {
            it.isNotEmpty() && !isPlaceholderFeedTitle(it, candidateUrl)
        }
    val resolvedType =
        FeedType.fromWireValue(
            resolveDiscoveredBatchFeedType(
                baseFeedType = candBaseType,
                batchResolvedFeedType = probed.resolvedFeedType ?: candBaseType,
                allowPodcastAutoDetect = allowPodcastAutoDetect,
            )
        )
    val discoveredSiteUrl =
        probed.siteUrl?.trim()?.takeIf(::isSyncablePublicUrl)
            ?: effectiveSiteUrl.takeIf {
                allowPageAsSiteUrl && !isYoutubeHtmlPage && isSyncablePublicUrl(it)
            }
    val discoveredThumb =
        resolveDiscoveredHtmlFeedThumbnail(
            publicWebFetcher = publicWebFetcher,
            isYoutubeHtmlPage = isYoutubeHtmlPage,
            isPodcastFeed = resolvedType == FeedType.PODCAST,
            meta = meta,
            probedFeedThumbnailUrl = probed.feedThumbnailUrl,
            baseUrl = discoveredSiteUrl ?: effectiveSiteUrl,
            allowHtmlFavicons = allowPageAsSiteUrl,
        )
    return DiscoveredFeedResult(
        feedUrl = candidateUrl,
        siteTitle = cleanProbedTitle ?: pageTitle,
        siteUrl = discoveredSiteUrl,
        prefetchedBatch = probed,
        thumbnailUrl = discoveredThumb,
        resolvedFeedType = resolvedType,
    )
}

private fun buildDirectFeedDiscoveryResult(
    directFeed: ParsedFeedBatch,
    effectiveSiteUrl: String,
    resolvedFeedType: FeedType,
): DiscoveredFeedResult {
    val directSiteUrl =
        directFeed.siteUrl?.trim()?.takeIf(::isSyncablePublicUrl)
            ?: deriveYoutubeFeedExternalUrl(effectiveSiteUrl)
    val directThumb =
        selectRasterHttpsFaviconUrl(
            directFeed.feedThumbnailUrl,
            directSiteUrl ?: effectiveSiteUrl,
        )
    return DiscoveredFeedResult(
        feedUrl = effectiveSiteUrl,
        siteTitle = directFeed.title,
        siteUrl = directSiteUrl,
        prefetchedBatch = directFeed,
        thumbnailUrl = directThumb,
        resolvedFeedType = resolvedFeedType,
    )
}

private suspend fun resolveDiscoveredHtmlFeedThumbnail(
    publicWebFetcher: PublicWebFetcher,
    isYoutubeHtmlPage: Boolean,
    isPodcastFeed: Boolean,
    meta: DiscoveredFeedMetadata,
    probedFeedThumbnailUrl: String?,
    baseUrl: String,
    allowHtmlFavicons: Boolean = true,
): String? {
    if (isYoutubeHtmlPage) return meta.youtubeChannelAvatarUrl
    if (!allowHtmlFavicons) {
        return selectRasterHttpsFaviconUrl(probedFeedThumbnailUrl, baseUrl)
    }
    val htmlCandidates = meta.siteFaviconUrls.ifEmpty { listOfNotNull(meta.siteFaviconUrl) }
    val orderedCandidates =
        if (isPodcastFeed) {
            listOfNotNull(probedFeedThumbnailUrl) + htmlCandidates
        } else {
            htmlCandidates + listOfNotNull(probedFeedThumbnailUrl)
        }
    return runSuspendCatching {
        probeFirstRasterFaviconCandidate(
            publicWebFetcher = publicWebFetcher,
            initialCandidates = orderedCandidates,
            homepageUrl = baseUrl,
            totalTimeoutMs = DISCOVERY_FAVICON_PROBE_TOTAL_TIMEOUT_MS,
        )
    }
        .getOrNull()
}

private suspend fun fetchDiscoveryPageBody(
    publicWebFetcher: PublicWebFetcher,
    siteUrl: String,
    isYoutubeHtmlPage: Boolean,
): String? {
    val fetchResult =
        if (isYoutubeHtmlPage) {
            publicWebFetcher.fetchHtml(siteUrl)
        } else {
            publicWebFetcher.fetchFeedXml(siteUrl)
        }
    return fetchResult.getOrElse { error ->
        if (!isYoutubeHtmlPage && isDirectFeedUrl(siteUrl)) {
            return null
        }
        throw IllegalArgumentException(
            error.message ?: "Could not reach ${extractHostTitle(siteUrl)}",
            error,
        )
    }
}

private fun parseDirectFeedCandidate(
    pageBody: String,
    siteUrl: String,
    isYoutubeHtmlPage: Boolean,
    baseFeedType: String,
    allowPodcastAutoDetect: Boolean,
): ParsedFeedBatch? {
    if (isYoutubeHtmlPage) return null
    return runCatching {
        LocalFeedPoller.parseFeedXml(
            xml = pageBody,
            feedUrl = siteUrl,
            feedType = baseFeedType,
            allowPodcastAutoDetect = allowPodcastAutoDetect,
        )
    }
        .getOrNull()
}

private suspend fun probeCandidateFeedUrl(
    publicWebFetcher: PublicWebFetcher,
    candidateUrl: String,
    baseFeedType: String,
    allowPodcastAutoDetect: Boolean,
): ParsedFeedBatch? =
    publicWebFetcher.fetchFeedXml(candidateUrl).getOrNull()?.let { xml ->
        runCatching {
            LocalFeedPoller.parseFeedXml(
                xml = xml,
                feedUrl = candidateUrl,
                feedType = baseFeedType,
                allowPodcastAutoDetect = allowPodcastAutoDetect,
            )
        }
            .getOrNull()
    }

internal fun resolveDiscoveryFeedType(
    url: String,
    requestedFeedType: String?,
    inputHintFeedType: String? = null,
): String {
    val inferred = inferFeedTypeWireValue(url)
    if (inferred == FeedType.YOUTUBE.wireValue || inferred == FeedType.ARXIV.wireValue) {
        return inferred
    }
    return when {
        requestedFeedType.equals(FeedType.PODCAST.wireValue, ignoreCase = true) ->
            FeedType.PODCAST.wireValue
        requestedFeedType.equals(FeedType.RSS.wireValue, ignoreCase = true) ->
            FeedType.RSS.wireValue
        inferred == FeedType.PODCAST.wireValue ||
            inputHintFeedType.equals(FeedType.PODCAST.wireValue, ignoreCase = true) ->
            FeedType.PODCAST.wireValue
        else -> inferred
    }
}

internal suspend fun enrichWantToReadItemOnDevice(
    dao: RocheDao,
    publicWebFetcher: PublicWebFetcher,
    itemId: String,
    url: String,
    hasUserTitleOverride: Boolean,
    writeLock: DbWriteLock,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
    cacheDir: File? = null,
    forceRefresh: Boolean = false,
): Boolean {
    val isLocalPdf = isLocalPdfUrl(url)
    if (isLocalEpubUrl(url) || !isLocalPdf && !isSyncablePublicUrl(url)) return false
    val cachedPdf = cacheDir?.let { findCachedPdfFileForEntry(it, itemId) }
    val arxivId = if (!isLocalPdf) extractArxivIdentifier(url) else null
    val contentType = inferContentType(url)
    return when {
        arxivId != null ->
            enrichArxivItemOnDevice(
                dao = dao,
                publicWebFetcher = publicWebFetcher,
                itemId = itemId,
                arxivId = arxivId,
                hasUserTitleOverride = hasUserTitleOverride,
                nodeId = nodeId,
                writeLock = writeLock,
                forceRefresh = forceRefresh,
            )
        isLocalPdf || contentType == ContentType.PDF ->
            enrichPdfItemOnDevice(
                dao = dao,
                publicWebFetcher = publicWebFetcher,
                itemId = itemId,
                url = url,
                cachedPdf = cachedPdf,
                hasUserTitleOverride = hasUserTitleOverride,
                nodeId = nodeId,
                writeLock = writeLock,
                forceRefresh = forceRefresh,
            )
        contentType == ContentType.ARTICLE ->
            enrichHtmlItemOnDevice(
                dao = dao,
                publicWebFetcher = publicWebFetcher,
                itemId = itemId,
                url = url,
                hasUserTitleOverride = hasUserTitleOverride,
                nodeId = nodeId,
                writeLock = writeLock,
                forceRefresh = forceRefresh,
            )
        contentType == ContentType.VIDEO ->
            enrichVideoMetadataOnDevice(
                dao = dao,
                publicWebFetcher = publicWebFetcher,
                itemId = itemId,
                url = url,
                hasUserTitleOverride = hasUserTitleOverride,
                nodeId = nodeId,
                writeLock = writeLock,
                forceRefresh = forceRefresh,
            )
        else -> false
    }
}

internal suspend fun enrichDocumentEntryOnDevice(
    dao: RocheDao,
    publicWebFetcher: PublicWebFetcher,
    entryId: String,
    writeLock: DbWriteLock,
    cacheDir: File? = null,
    forceRefresh: Boolean = true,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): Boolean {
    val entry = dao.getEntryById(entryId) ?: return false
    val kind = EntryKind.fromWireValue(entry.kind)
    val isDocKind = kind == EntryKind.PAPER || kind == EntryKind.ARTICLE || kind == EntryKind.BOOK
    if (!isDocKind) return false
    val url = entry.url?.trim().orEmpty()
    val allowUrlEnrichment =
        shouldRunOnDeviceUrlDocumentEnrichment(
            dao = dao,
            entryId = entryId,
            kind = kind,
            url = url,
            cacheDir = cacheDir,
            forceRefresh = forceRefresh,
        )
    val preserveNonPlaceholderTitle =
        !forceRefresh && !isPlaceholderEntryTitle(entry.title, url.ifEmpty { null })
    val enrichedByUrl =
        if (allowUrlEnrichment) {
            enrichWantToReadItemOnDevice(
                dao = dao,
                publicWebFetcher = publicWebFetcher,
                itemId = entryId,
                url = url,
                hasUserTitleOverride = preserveNonPlaceholderTitle,
                nodeId = nodeId,
                writeLock = writeLock,
                cacheDir = cacheDir,
                forceRefresh = forceRefresh,
            )
        } else {
            false
        }
    return enrichedByUrl ||
        enrichDocumentFromStoredIdents(
            dao = dao,
            publicWebFetcher = publicWebFetcher,
            entryId = entryId,
            entryUrl = entry.url,
            cacheDir = cacheDir,
            forceRefresh = forceRefresh,
            hasUserTitleOverride = preserveNonPlaceholderTitle,
            nodeId = nodeId,
            writeLock = writeLock,
        )
}

private suspend fun shouldRunOnDeviceUrlDocumentEnrichment(
    dao: RocheDao,
    entryId: String,
    kind: EntryKind,
    url: String,
    cacheDir: File?,
    forceRefresh: Boolean,
): Boolean {
    if (url.isEmpty() || !isLocalPdfUrl(url) && !isSyncablePublicUrl(url)) return false
    if (kind != EntryKind.BOOK || forceRefresh) return true
    if (isLocalPdfUrl(url) || cacheDir?.let { findCachedPdfFileForEntry(it, entryId) } != null) {
        return true
    }
    val idents = dao.getIdentifiersForEntry(entryId)
    return idents.any { it.scheme == SCHEME_DOI || it.scheme == SCHEME_ARXIV }
}

private suspend fun enrichDocumentFromStoredIdents(
    dao: RocheDao,
    publicWebFetcher: PublicWebFetcher,
    entryId: String,
    entryUrl: String?,
    cacheDir: File?,
    forceRefresh: Boolean,
    hasUserTitleOverride: Boolean = false,
    nodeId: String,
    writeLock: DbWriteLock,
): Boolean {
    val idents = dao.getIdentifiersForEntry(entryId)
    val seedMeta =
        ExtractedDocumentMetadata(
            doi = idents.firstOrNull { it.scheme == SCHEME_DOI }?.value?.let(::normalizeDoi),
            arxivId = idents.firstOrNull { it.scheme == SCHEME_ARXIV }?.value,
            isbn = idents.firstOrNull { it.scheme == SCHEME_ISBN }?.value,
        )
    val cachedPdf = cacheDir?.let { findCachedPdfFileForEntry(it, entryId) }
    val discovered =
        when {
            cachedPdf != null ->
                extractPdfMetadataOnDevice(cachedPdf, null, entryUrl, publicWebFetcher)
                    .fillMissingFrom(seedMeta)
            seedMeta.doi != null || seedMeta.arxivId != null ->
                lookupExternalDocumentMetadata(seedMeta, publicWebFetcher)
            else -> ExtractedDocumentMetadata()
        }
    if (discovered.isEmpty()) return false
    return writeLock.withBackgroundLock {
        dao.applyDocumentEnrichment(
            DocumentEnrichmentPatch(
                entryId = entryId,
                title = discovered.title,
                hasUserTitleOverride = hasUserTitleOverride,
                authors = discovered.authors,
                summary = discovered.summary,
                publishedAt = discovered.publishedAt,
                releaseYear = discovered.releaseYear,
                doi = discovered.doi,
                arxivId = discovered.arxivId,
                isbn = discovered.isbn,
                forceRefresh = forceRefresh,
                nodeId = nodeId,
            )
        )
    }
}

private suspend fun enrichPdfItemOnDevice(
    dao: RocheDao,
    publicWebFetcher: PublicWebFetcher,
    itemId: String,
    url: String,
    cachedPdf: File?,
    hasUserTitleOverride: Boolean,
    nodeId: String,
    writeLock: DbWriteLock,
    forceRefresh: Boolean,
): Boolean {
    val pdfBytes =
        if (cachedPdf != null) {
            null
        } else if (isSyncablePublicUrl(url)) {
            publicWebFetcher.fetchPdfBytes(url)
        } else {
            null
        }
    if (cachedPdf == null && pdfBytes == null) return false
    val discovered =
        extractPdfMetadataOnDevice(
            pdfFile = cachedPdf,
            pdfBytes = pdfBytes,
            sourceUrl = url,
            publicWebFetcher = publicWebFetcher,
        )
    if (discovered.isEmpty()) return false
    return writeLock.withBackgroundLock {
        dao.applyDocumentEnrichment(
            DocumentEnrichmentPatch(
                entryId = itemId,
                title = discovered.title,
                hasUserTitleOverride = hasUserTitleOverride,
                authors = discovered.authors,
                summary = discovered.summary,
                publishedAt = discovered.publishedAt,
                releaseYear = discovered.releaseYear,
                doi = discovered.doi,
                arxivId = discovered.arxivId,
                isbn = discovered.isbn,
                forceRefresh = forceRefresh,
                nodeId = nodeId,
            )
        )
    }
}

private suspend fun enrichHtmlItemOnDevice(
    dao: RocheDao,
    publicWebFetcher: PublicWebFetcher,
    itemId: String,
    url: String,
    hasUserTitleOverride: Boolean,
    nodeId: String,
    writeLock: DbWriteLock,
    forceRefresh: Boolean,
): Boolean {
    val html =
        publicWebFetcher.fetchHtml(url).getOrElse { failure ->
            recordHtmlEnrichmentFetchError(
                dao = dao,
                writeLock = writeLock,
                itemId = itemId,
                url = url,
                error = classifyArticleFetchError(failure),
                nodeId = nodeId,
            )
            return false
        }
    val snapshot = withContext(Dispatchers.Default) { extractWebPageSnapshot(html, url) }
    val docMeta = resolveEnrichedHtmlDocMeta(snapshot, url, publicWebFetcher)
    val enriched = writeLock.withBackgroundLock {
        dao.applyDocumentEnrichment(
            DocumentEnrichmentPatch(
                entryId = itemId,
                title = docMeta.title,
                hasUserTitleOverride = hasUserTitleOverride,
                authors = docMeta.authors,
                summary = docMeta.summary,
                publishedAt = docMeta.publishedAt,
                releaseYear = docMeta.releaseYear,
                thumbnailUrl = snapshot.thumbnailUrl,
                contentHtml = snapshot.contentHtml,
                doi = docMeta.doi,
                arxivId = docMeta.arxivId,
                isbn = docMeta.isbn,
                forceRefresh = forceRefresh,
                nodeId = nodeId,
            )
        )
    }
    if (snapshot.contentHtml.isNullOrBlank() && docMeta.summary.isNullOrBlank()) {
        recordHtmlEnrichmentFetchError(
            dao = dao,
            writeLock = writeLock,
            itemId = itemId,
            url = url,
            error = createUnextractableFetchError(),
            nodeId = nodeId,
        )
    }
    return enriched
}

private suspend fun resolveEnrichedHtmlDocMeta(
    snapshot: ExtractedWebPageSnapshot,
    url: String,
    publicWebFetcher: PublicWebFetcher,
): ExtractedDocumentMetadata {
    val initial =
        ExtractedDocumentMetadata(
            title = snapshot.title,
            authors = snapshot.authors,
            publishedAt = snapshot.publishedAt,
            releaseYear = snapshot.releaseYear,
            summary = snapshot.summary,
            doi = snapshot.doi,
            arxivId = extractArxivIdentifier(url) ?: extractArxivIdFromText(url),
            isbn = snapshot.isbn,
        )
    return if (initial.doi != null || initial.arxivId != null) {
        lookupExternalDocumentMetadata(initial, publicWebFetcher)
    } else {
        initial
    }
}

private suspend fun recordHtmlEnrichmentFetchError(
    dao: RocheDao,
    writeLock: DbWriteLock,
    itemId: String,
    url: String,
    error: CoreArticleFetchError?,
    nodeId: String,
) {
    if (error == null) return
    writeLock.withBackgroundLock {
        dao.recordEntryFetchError(
            entryId = itemId,
            error = error,
            markDirty = isSyncableItemUrl(url),
            nodeId = nodeId,
        )
    }
}

private suspend fun enrichVideoMetadataOnDevice(
    dao: RocheDao,
    publicWebFetcher: PublicWebFetcher,
    itemId: String,
    url: String,
    hasUserTitleOverride: Boolean,
    nodeId: String,
    writeLock: DbWriteLock,
    forceRefresh: Boolean,
): Boolean {
    val fetchUrl = canonicalizeYoutubeWebUrl(url)
    val html = publicWebFetcher.fetchHtml(fetchUrl).getOrNull() ?: return false
    val snapshot =
        withContext(Dispatchers.Default) {
            extractWebPageSnapshot(
                rawHtml = html,
                pageUrl = fetchUrl,
                includeBodyHtml = false,
                preserveChannelAuthors = true,
            )
        }
    return writeLock.withBackgroundLock {
        dao.applyDocumentEnrichment(
            DocumentEnrichmentPatch(
                entryId = itemId,
                title = snapshot.title,
                hasUserTitleOverride = hasUserTitleOverride,
                authors = snapshot.authors,
                summary = snapshot.summary,
                publishedAt = snapshot.publishedAt,
                releaseYear = snapshot.releaseYear,
                thumbnailUrl = snapshot.thumbnailUrl,
                contentHtml = null,
                duration = snapshot.duration,
                forceRefresh = forceRefresh,
                nodeId = nodeId,
            )
        )
    }
}

private suspend fun enrichArxivItemOnDevice(
    dao: RocheDao,
    publicWebFetcher: PublicWebFetcher,
    itemId: String,
    arxivId: String,
    hasUserTitleOverride: Boolean,
    nodeId: String,
    writeLock: DbWriteLock,
    forceRefresh: Boolean,
): Boolean {
    if (!isValidArxivId(arxivId)) return false
    val boardSnap =
        fetchArxivPaperSnapshotForBoard(publicWebFetcher, arxivId).snapshot ?: return false
    val cleanTitle =
        boardSnap.title?.replace(WHITESPACE_SPLIT_REGEX, " ")?.trim()?.takeIf { it.isNotEmpty() }
    return writeLock.withBackgroundLock {
        dao.applyDocumentEnrichment(
            DocumentEnrichmentPatch(
                entryId = itemId,
                title = cleanTitle,
                hasUserTitleOverride = hasUserTitleOverride,
                authors = boardSnap.authors,
                summary = boardSnap.summary,
                publishedAt = boardSnap.publishedAt,
                releaseYear = boardSnap.releaseYear,
                contentHtml = boardSnap.contentHtml,
                arxivId = arxivId,
                forceRefresh = forceRefresh,
                nodeId = nodeId,
            )
        )
    }
}

internal fun extractWebPageSnapshot(
    rawHtml: String,
    pageUrl: String,
    includeBodyHtml: Boolean = true,
    preserveChannelAuthors: Boolean = false,
): ExtractedWebPageSnapshot {
    val snap =
        htmlExtractSnapshot(
            rawHtml = rawHtml,
            pageUrl = pageUrl,
            includeBodyHtml = includeBodyHtml,
            preserveChannelAuthors = preserveChannelAuthors,
        )
    return ExtractedWebPageSnapshot(
        title = snap.title,
        author = snap.authors.firstOrNull(),
        summary = snap.summary,
        contentHtml = snap.contentHtml.takeIf { it.isNotBlank() }?.take(MAX_SQLITE_HTML_CHARS),
        thumbnailUrl = snap.thumbnailUrl,
        authors = snap.authors,
        publishedAt = snap.publishedAt,
        releaseYear = snap.releaseYear,
        doi = snap.doi,
        isbn = snap.isbn,
        duration = snap.durationSecs?.let(::formatDurationSecondsLabel),
    )
}

private const val MAX_DISCOVERY_PROBES = 6
private const val INVALID_SUBSCRIPTION_WRAPPER_ERROR = "Invalid podcast subscription URL"
private val WHITESPACE_SPLIT_REGEX = Regex("""\s+""")
