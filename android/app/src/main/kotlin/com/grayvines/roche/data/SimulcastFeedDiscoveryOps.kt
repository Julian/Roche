package com.grayvines.roche.data

import com.grayvines.roche.core.SORT_TITLE_COMPARATOR
import com.grayvines.roche.core.extractCleanDomain
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.resolveFaviconCandidates
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.local.FeedLinkEntity
import com.grayvines.roche.data.local.FeedLinkViewRow
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.remote.ApiProtocolException
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.ProblemDetailsException
import com.grayvines.roche.data.remote.ResponseTooLargeException
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.remote.SimulcastScanReportDto
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedLinkOrigin
import com.grayvines.roche.model.FeedLinkSuggestionModel
import com.grayvines.roche.model.FeedLinkView
import com.grayvines.roche.model.FeedLinksOverviewState
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.LinkStatus
import com.grayvines.roche.model.SimulcastScanOutcome
import com.grayvines.roche.model.displayLabel
import com.grayvines.roche.model.toCoreOrNull
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.flow.first
import uniffi.roche_core.DiscoveredFeedLink
import uniffi.roche_core.FeedLinkDiscovery
import uniffi.roche_core.FeedMatchCandidate
import uniffi.roche_core_ffi.FfiLinkPair
import uniffi.roche_core_ffi.FfiObservedCrossLinkCount
import uniffi.roche_core_ffi.simulcastCanonicalLinkPair
import uniffi.roche_core_ffi.simulcastDiscoverFeedLinks

private val SCAN_FALLBACK_GATEWAY_STATUSES: Set<Int> = setOf(502, 503, 504)

private val FEED_ITEM_TITLE_COMPARATOR: Comparator<FeedItem> = Comparator { a, b ->
    val cmp = SORT_TITLE_COMPARATOR.compare(a.title, b.title)
    if (cmp != 0) cmp else a.id.compareTo(b.id)
}

private val SUGGESTION_COMPARATOR: Comparator<FeedLinkSuggestionModel> =
    compareByDescending<FeedLinkSuggestionModel> { it.confidence }
        .thenByDescending { it.isAutoCandidate }
        .thenByDescending { it.observedCrossLinks }
        .thenBy { it.feedATitle.lowercase(Locale.ROOT) }
        .thenBy { it.feedBTitle.lowercase(Locale.ROOT) }
        .thenBy { it.feedAId }
        .thenBy { it.feedBId }

internal data class LocalAutoFeedLinkResult(
    val createdCount: Int,
    val remainingSuggestionCount: Int,
)

internal interface SimulcastScanServerBridge {
    suspend fun resolveEndpointIfAvailable(): AuthorizedServerEndpoint?

    suspend fun syncPeerStateOnly(): Result<Int>

    suspend fun scanSimulcasts(serverUrl: String, token: String): SimulcastScanReportDto?

    suspend fun recordAuthFailure(error: Throwable)

    fun recordTransportFailure()
}

internal fun createSimulcastScanServerBridge(
    serverApi: RocheServerApi,
    settings: SettingsRepository,
    syncManager: SyncManager,
): SimulcastScanServerBridge =
    object : SimulcastScanServerBridge {
        override suspend fun resolveEndpointIfAvailable(): AuthorizedServerEndpoint? {
            if (syncManager.isServerInBackoff()) return null
            val currentSettings = settings.settings.first()
            return syncManager.resolveAuthorizedServer(currentSettings)
        }

        override suspend fun syncPeerStateOnly(): Result<Int> = syncManager.syncPeerStateOnly()

        override suspend fun scanSimulcasts(
            serverUrl: String,
            token: String,
        ): SimulcastScanReportDto? =
            serverApi.scanSimulcasts(serverUrl = serverUrl, token = token, dryRun = false)

        override suspend fun recordAuthFailure(error: Throwable) {
            syncManager.recordServerAuthFailure(error)
        }

        override fun recordTransportFailure() {
            syncManager.recordServerTransportFailure()
        }
    }

internal fun isSimulcastScanFallbackFailure(error: Throwable): Boolean =
    when (error) {
        is ApiProtocolException,
        is ResponseTooLargeException -> false
        is ProblemDetailsException -> error.statusCode in SCAN_FALLBACK_GATEWAY_STATUSES
        is HttpStatusException -> error.statusCode in SCAN_FALLBACK_GATEWAY_STATUSES
        is IOException -> true
        else -> false
    }

internal suspend fun loadFeedLinksOverviewFromDao(
    dao: RocheDao,
    feeds: List<FeedItem>,
): FeedLinksOverviewState {
    val activeLinks = dao.listActiveFeedLinkViews().map { toFeedLinkViewFromRow(it).toViewModel() }
    val linkableFeeds =
        feeds.filter { it.feedType.toCoreOrNull() != null }.sortedWith(FEED_ITEM_TITLE_COMPARATOR)
    if (linkableFeeds.size < 2) {
        return FeedLinksOverviewState(
            links = activeLinks,
            suggestions = emptyList(),
            availableFeeds = linkableFeeds,
        )
    }
    val discovery = discoverFeedLinksInDao(dao, linkableFeeds)
    val feedById = linkableFeeds.associateBy { it.id }
    val suggestions = buildList {
        discovery.autoLinks.forEach { link ->
            toSuggestionModel(link, feedById, isAutoCandidate = true)?.let(::add)
        }
        discovery.suggestions.forEach { link ->
            toSuggestionModel(link, feedById, isAutoCandidate = false)?.let(::add)
        }
    }
        .sortedWith(SUGGESTION_COMPARATOR)
    return FeedLinksOverviewState(
        links = activeLinks,
        suggestions = suggestions,
        availableFeeds = linkableFeeds,
    )
}

internal suspend fun applyDiscoveredAutoFeedLinksDetailedInTx(
    dao: RocheDao,
    feeds: List<FeedItem>,
    nodeId: String,
): LocalAutoFeedLinkResult {
    val linkableFeeds = feeds.filter { it.feedType.toCoreOrNull() != null }
    if (linkableFeeds.size < 2) return LocalAutoFeedLinkResult(0, 0)
    val discovery = discoverFeedLinksInDao(dao, linkableFeeds)
    val nowIso = nowUtcIso()
    var created = 0
    for (link in discovery.autoLinks) {
        if (tryInsertAutoFeedLinkInTx(dao, link, nowIso, nodeId)) {
            created++
        }
    }
    return LocalAutoFeedLinkResult(
        createdCount = created,
        remainingSuggestionCount = discovery.suggestions.size,
    )
}

private suspend fun tryInsertAutoFeedLinkInTx(
    dao: RocheDao,
    link: DiscoveredFeedLink,
    nowIso: String,
    nodeId: String,
): Boolean {
    val pair = simulcastCanonicalLinkPair(link.feedAId, link.feedBId) ?: return false
    if (!dao.feedExists(pair.firstId) || !dao.feedExists(pair.secondId)) return false
    // Never overwrite an existing `'linked'` or `'rejected'` row.
    if (dao.getFeedLink(pair.firstId, pair.secondId) != null) return false
    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
    dao.upsertFeedLink(
        FeedLinkEntity(
            feedAId = pair.firstId,
            feedBId = pair.secondId,
            status = LinkStatus.LINKED.wireValue,
            origin = FeedLinkOrigin.AUTO.wireValue,
            staticVideoFeedId = null,
            createdAt = nowIso,
            updatedAt = nowIso,
            hlc = hlc,
            isLocalDirty = true,
        )
    )
    return true
}

internal suspend fun runSimulcastScanWithFallback(
    feeds: List<FeedItem>,
    serverBridge: SimulcastScanServerBridge?,
    applyLocalAutoLinks: suspend (List<FeedItem>) -> LocalAutoFeedLinkResult,
): SimulcastScanOutcome {
    val serverOutcome = serverBridge?.let { tryServerSimulcastScan(it) }
    if (serverOutcome != null) return serverOutcome
    val local = applyLocalAutoLinks(feeds)
    return SimulcastScanOutcome(
        usedServer = false,
        feedLinksCreated = local.createdCount,
        entryLinksCreated = 0,
        suggestedCount = local.remainingSuggestionCount,
    )
}

private suspend fun tryServerSimulcastScan(
    bridge: SimulcastScanServerBridge
): SimulcastScanOutcome? {
    val endpoint = bridge.resolveEndpointIfAvailable() ?: return null
    val preSyncResult = bridge.syncPeerStateOnly()
    val preSyncError = preSyncResult.exceptionOrNull()
    val report =
        if (preSyncError != null) {
            if (!isSimulcastScanFallbackFailure(preSyncError)) throw preSyncError
            null
        } else {
            invokeServerSimulcastScan(bridge, endpoint)
        }
    return report?.let { completed ->
        val postSync = bridge.syncPeerStateOnly()
        SimulcastScanOutcome(
            usedServer = true,
            feedLinksCreated = completed.feedLinksCreated,
            entryLinksCreated = completed.entryLinksCreated,
            suggestedCount = completed.suggestedFeedLinks.size,
            syncWarning = postSync.exceptionOrNull()?.message,
        )
    }
}

private suspend fun invokeServerSimulcastScan(
    bridge: SimulcastScanServerBridge,
    endpoint: AuthorizedServerEndpoint,
): SimulcastScanReportDto? = runSuspendCatching {
    bridge.scanSimulcasts(endpoint.serverUrl, endpoint.bearerToken)
}
    .fold(
        onSuccess = { it },
        onFailure = { err ->
            if (isAuthFailure(err)) {
                bridge.recordAuthFailure(err)
                throw err
            }
            if (isSimulcastScanFallbackFailure(err)) {
                bridge.recordTransportFailure()
                null
            } else {
                throw err
            }
        },
    )

private suspend fun discoverFeedLinksInDao(
    dao: RocheDao,
    linkableFeeds: List<FeedItem>,
): FeedLinkDiscovery {
    val candidates = linkableFeeds.mapNotNull(::toFeedMatchCandidate)
    val existingPairs =
        dao.getAllFeedLinks().map { link ->
            FfiLinkPair(firstId = link.feedAId, secondId = link.feedBId)
        }
    val observedCounts =
        dao.countObservedCrossFeedEntryLinks().map { row ->
            FfiObservedCrossLinkCount(
                firstFeedId = row.feedAId,
                secondFeedId = row.feedBId,
                count = row.linkCount.coerceAtLeast(0).toUInt(),
            )
        }
    return simulcastDiscoverFeedLinks(
        feeds = candidates,
        observedCrossLinks = observedCounts,
        existingPairs = existingPairs,
    )
}

private fun toFeedMatchCandidate(feed: FeedItem): FeedMatchCandidate? {
    val coreType = feed.feedType.toCoreOrNull() ?: return null
    return FeedMatchCandidate(
        id = feed.id,
        title = stripInlineMathDelimiters(feed.title),
        sourceType = coreType,
        feedUrl = feed.url,
        siteUrl = feed.siteUrl?.trim()?.takeIf { it.isNotEmpty() },
    )
}

private fun toSuggestionModel(
    link: DiscoveredFeedLink,
    feedById: Map<String, FeedItem>,
    isAutoCandidate: Boolean,
): FeedLinkSuggestionModel? {
    val feedA = feedById[link.feedAId] ?: return null
    val feedB = feedById[link.feedBId] ?: return null
    val observed = link.observedCrossLinks.toInt()
    return FeedLinkSuggestionModel(
        feedAId = feedA.id,
        feedATitle = stripInlineMathDelimiters(feedA.title),
        feedAType = feedA.feedType,
        feedBId = feedB.id,
        feedBTitle = stripInlineMathDelimiters(feedB.title),
        feedBType = feedB.feedType,
        reasonLabel = link.reason.displayLabel(observed),
        confidence = link.confidence,
        isAutoCandidate = isAutoCandidate,
        observedCrossLinks = observed,
        feedAThumbnailUrl = feedA.thumbnailUrl,
        feedAFaviconCandidates = feedA.faviconCandidates,
        feedADomain = feedA.displayDomain,
        feedBThumbnailUrl = feedB.thumbnailUrl,
        feedBFaviconCandidates = feedB.faviconCandidates,
        feedBDomain = feedB.displayDomain,
    )
}

internal fun toFeedLinkViewFromRow(row: FeedLinkViewRow): FeedLinkView =
    FeedLinkView(
        feedAId = row.feedAId,
        feedATitle = row.feedATitle,
        feedAType = FeedType.fromWireValue(row.feedAType),
        feedBId = row.feedBId,
        feedBTitle = row.feedBTitle,
        feedBType = FeedType.fromWireValue(row.feedBType),
        status = LinkStatus.fromWireValue(row.status),
        origin = FeedLinkOrigin.fromWireValue(row.origin),
        staticVideoFeedId = row.staticVideoFeedId,
        updatedAt = row.updatedAt,
        feedAThumbnailUrl = row.feedAThumbnailUrl,
        feedAFaviconCandidates =
            resolveFaviconCandidates(
                storedIconUrl = row.feedAThumbnailUrl,
                siteUrl = row.feedASiteUrl,
                feedUrl = row.feedAUrl,
                httpsOnly = true,
                allowSvg = false,
            ),
        feedADomain = extractCleanDomain(row.feedASiteUrl ?: row.feedAUrl.orEmpty()),
        feedBThumbnailUrl = row.feedBThumbnailUrl,
        feedBFaviconCandidates =
            resolveFaviconCandidates(
                storedIconUrl = row.feedBThumbnailUrl,
                siteUrl = row.feedBSiteUrl,
                feedUrl = row.feedBUrl,
                httpsOnly = true,
                allowSvg = false,
            ),
        feedBDomain = extractCleanDomain(row.feedBSiteUrl ?: row.feedBUrl.orEmpty()),
    )
