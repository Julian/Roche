package com.grayvines.roche.data

import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.RocheDispatchers
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.resolveFaviconCandidates
import com.grayvines.roche.data.local.EntryLinkEntity
import com.grayvines.roche.data.local.FeedLinkEntity
import com.grayvines.roche.data.local.LinkCandidateRow
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.buildSqlContainsPattern
import com.grayvines.roche.data.local.collectLiveLinkedComponentIds
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.data.local.getLiveLinkedComponentSiblingIds
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.EntryLinkOrigin
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedLinkOrigin
import com.grayvines.roche.model.FeedLinkView
import com.grayvines.roche.model.FeedLinksOverviewState
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.LinkCandidate
import com.grayvines.roche.model.LinkStatus
import com.grayvines.roche.model.ReaderSimulcastBundle
import com.grayvines.roche.model.SimulcastScanOutcome
import com.grayvines.roche.model.isSimulcastLinkable
import kotlinx.coroutines.withContext
import uniffi.roche_core_ffi.simulcastCanonicalLinkPair
import uniffi.roche_core_ffi.simulcastMaxGroupSize

private const val DEFAULT_CANDIDATE_LIMIT = 20
private const val MAX_CANDIDATE_LIMIT = 50
private const val BATCH_SIMULCAST_CHUNK_SIZE = 450
private const val MAX_BATCH_MERGE_HOPS = 8

class SimulcastRepository
internal constructor(
    private val database: RocheDatabase,
    private val localPeerIdProvider: suspend () -> String,
    private val mutationNotifier: LocalMutationNotifier,
    private val serverApi: RocheServerApi? = null,
    private val settings: SettingsRepository? = null,
    private val syncManager: SyncManager? = null,
    private val dispatchers: RocheDispatchers = RocheDispatchers.Default,
) {
    private val dao: RocheDao = database.dao()

    suspend fun linkEntries(
        entryAId: String,
        entryBId: String,
        origin: EntryLinkOrigin = EntryLinkOrigin.MANUAL,
        confidence: Double? = null,
    ): EntryLinkEntity =
        withContext(dispatchers.default) {
            val nodeId = localPeerIdProvider()
            val link = database.inWriteTx {
                linkEntriesInTx(entryAId, entryBId, origin, confidence, nodeId)
            }
            mutationNotifier.notifyLocalMutation()
            link
        }

    suspend fun unlinkEntryPair(entryAId: String, entryBId: String): Boolean =
        withContext(dispatchers.default) {
            val nodeId = localPeerIdProvider()
            val updated = database.inWriteTx { unlinkEntryPairInTx(entryAId, entryBId, nodeId) }
            if (updated) {
                mutationNotifier.notifyLocalMutation()
            }
            updated
        }

    suspend fun splitEntryFromGroup(entryId: String): Int =
        withContext(dispatchers.default) {
            val nodeId = localPeerIdProvider()
            val splitCount = database.inWriteTx { splitEntryFromGroupInTx(entryId, nodeId) }
            if (splitCount > 0) {
                mutationNotifier.notifyLocalMutation()
            }
            splitCount
        }

    suspend fun searchLinkCandidates(
        entryId: String,
        query: String? = null,
        limit: Int = DEFAULT_CANDIDATE_LIMIT,
    ): List<LinkCandidate> =
        withContext(dispatchers.default) {
            database.inReadTx { searchLinkCandidatesInTx(entryId, query, limit) }
        }

    private suspend fun searchLinkCandidatesInTx(
        entryId: String,
        query: String?,
        limit: Int,
    ): List<LinkCandidate> {
        val canon = followMergedIdInDao(dao, entryId.trim()) ?: return emptyList()
        val item = dao.getItemById(canon) ?: return emptyList()
        val cleanQuery = query?.trim()?.takeIf { it.isNotEmpty() }
        val likePattern = cleanQuery?.let(::buildSqlContainsPattern)
        val cap = limit.coerceIn(1, MAX_CANDIDATE_LIMIT)
        return dao.searchLinkCandidates(
                entryId = canon,
                sourceFeedId = item.feedId,
                sourceKind = item.entryKind,
                likePattern = likePattern,
                limit = cap,
            )
            .map(::toLinkCandidate)
    }

    suspend fun linkFeeds(
        feedAId: String,
        feedBId: String,
        origin: FeedLinkOrigin = FeedLinkOrigin.MANUAL,
        staticVideoFeedId: String? = null,
    ): FeedLinkView =
        withContext(dispatchers.default) {
            val nodeId = localPeerIdProvider()
            val (view, didWrite) =
                database.inWriteTx {
                    linkFeedsInTx(feedAId, feedBId, origin, staticVideoFeedId, nodeId)
                }
            if (didWrite) {
                mutationNotifier.notifyLocalMutation()
            }
            view
        }

    suspend fun updateFeedLink(
        feedAId: String,
        feedBId: String,
        staticVideoFeedId: String?,
    ): FeedLinkView =
        withContext(dispatchers.default) {
            val nodeId = localPeerIdProvider()
            val view = database.inWriteTx {
                updateFeedLinkInTx(feedAId, feedBId, staticVideoFeedId, nodeId)
            }
            mutationNotifier.notifyLocalMutation()
            view
        }

    suspend fun updateFeedLinkStaticVideo(
        feedAId: String,
        feedBId: String,
        staticVideoFeedId: String?,
    ): FeedLinkView = updateFeedLink(feedAId, feedBId, staticVideoFeedId)

    suspend fun unlinkFeeds(feedAId: String, feedBId: String): Boolean =
        withContext(dispatchers.default) {
            val nodeId = localPeerIdProvider()
            val updated = database.inWriteTx { unlinkFeedsInTx(feedAId, feedBId, nodeId) }
            if (updated) {
                mutationNotifier.notifyLocalMutation()
            }
            updated
        }

    suspend fun listFeedLinks(): List<FeedLinkView> =
        withContext(dispatchers.default) {
            database.inReadTx { dao.listActiveFeedLinkViews().map(::toFeedLinkViewFromRow) }
        }

    suspend fun loadFeedLinksOverview(feeds: List<FeedItem>): FeedLinksOverviewState =
        withContext(dispatchers.default) {
            database.inReadTx { loadFeedLinksOverviewFromDao(dao, feeds) }
        }

    suspend fun applyDiscoveredAutoFeedLinks(feeds: List<FeedItem>): Int =
        withContext(dispatchers.default) {
            applyDiscoveredAutoFeedLinksDetailed(feeds).createdCount
        }

    private suspend fun applyDiscoveredAutoFeedLinksDetailed(
        feeds: List<FeedItem>
    ): LocalAutoFeedLinkResult {
        val nodeId = localPeerIdProvider()
        val result = database.inWriteTx {
            applyDiscoveredAutoFeedLinksDetailedInTx(dao, feeds, nodeId)
        }
        if (result.createdCount > 0) {
            mutationNotifier.notifyLocalMutation()
        }
        return result
    }

    suspend fun scanSimulcasts(feeds: List<FeedItem>? = null): SimulcastScanOutcome =
        withContext(dispatchers.default) {
            val resolvedFeeds =
                feeds
                    ?: database.inReadTx {
                        dao.getAllFeeds().map { it.toDomainFeedItem(unreadCount = 0) }
                    }
            val bridge =
                if (serverApi != null && settings != null && syncManager != null) {
                    createSimulcastScanServerBridge(serverApi, settings, syncManager)
                } else {
                    null
                }
            runSimulcastScanWithFallback(
                feeds = resolvedFeeds,
                serverBridge = bridge,
                applyLocalAutoLinks = ::applyDiscoveredAutoFeedLinksDetailed,
            )
        }

    suspend fun loadReaderSimulcastBundle(
        entryId: String,
        openedEntryOverride: InboxEntry? = null,
    ): ReaderSimulcastBundle? =
        withContext(dispatchers.default) {
            database.inReadTx {
                loadReaderSimulcastBundleFromDao(dao, entryId, openedEntryOverride)
            }
        }

    suspend fun getLiveLinkedSiblingIds(entryId: String): List<String> =
        withContext(dispatchers.default) {
            database.inReadTx {
                val canon = followMergedIdInDao(dao, entryId.trim()) ?: entryId.trim()
                dao.getLiveLinkedComponentSiblingIds(canon)
            }
        }

    /**
     * Returns the **1-hop** live (non-merged, non-soft-deleted) `'linked'` simulcast siblings for
     * all [entryIds] in a single read transaction, matching `IS_GROUP_DISMISSED_ES_EXPR` and
     * `IS_PROTECTED_FROM_BATCH_DISMISS_ES_EXPR` semantics (never traversing 2-hop edges across
     * explicitly `'rejected'` pairs).
     */
    suspend fun getDirectLiveLinkedSiblingIdsForEntries(entryIds: Collection<String>): Set<String> =
        withContext(dispatchers.default) {
            val cleanInput =
                entryIds.mapNotNullTo(LinkedHashSet()) { raw ->
                    raw.trim().takeIf { it.isNotEmpty() }
                }
            if (cleanInput.isEmpty()) {
                emptySet()
            } else {
                database.inReadTx { collectDirectLiveLinkedSiblingsBatchInTx(dao, cleanInput) }
            }
        }

    private suspend fun linkEntriesInTx(
        rawA: String,
        rawB: String,
        origin: EntryLinkOrigin,
        confidence: Double?,
        nodeId: String,
    ): EntryLinkEntity {
        val canonA = requireLiveLinkableEntryId(rawA)
        val canonB = requireLiveLinkableEntryId(rawB)
        val pair =
            simulcastCanonicalLinkPair(canonA, canonB)
                ?: throw IllegalArgumentException("Cannot link an entry with itself")
        val existing = dao.getEntryLink(pair.firstId, pair.secondId)
        if (
            origin != EntryLinkOrigin.MANUAL &&
                existing != null &&
                LinkStatus.fromWireValue(existing.status) == LinkStatus.REJECTED
        ) {
            error("This entry pair was explicitly unlinked")
        }
        val maxGroupSize = simulcastMaxGroupSize().toInt()
        val group =
            dao.collectLiveLinkedComponentIds(
                seedIds = listOf(pair.firstId, pair.secondId),
                maxVisited = maxGroupSize + 1,
            )
        require(group.size <= maxGroupSize) {
            "Simulcast group cannot exceed $maxGroupSize linked entries"
        }
        val nowIso = nowUtcIso()
        val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
        val cleanConf = confidence?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)
        val primaryLink =
            EntryLinkEntity(
                entryAId = pair.firstId,
                entryBId = pair.secondId,
                status = LinkStatus.LINKED.wireValue,
                origin = origin.wireValue,
                confidence = cleanConf,
                createdAt = existing?.createdAt ?: nowIso,
                updatedAt = nowIso,
                hlc = hlc,
                isLocalDirty = true,
            )
        dao.upsertEntryLink(primaryLink)
        closeEntryCliqueInTx(group, pair.firstId, pair.secondId, origin, nowIso, nodeId)
        return primaryLink
    }

    private suspend fun closeEntryCliqueInTx(
        group: Set<String>,
        explicitA: String,
        explicitB: String,
        origin: EntryLinkOrigin,
        nowIso: String,
        nodeId: String,
    ) {
        val members = group.sorted()
        val closureLinks = ArrayList<EntryLinkEntity>()
        for (i in members.indices) {
            for (j in i + 1 until members.size) {
                val x = members[i]
                val y = members[j]
                if (x == explicitA && y == explicitB) continue
                // Never override an existing `'rejected'` edge during auto-closure.
                if (dao.getEntryLink(x, y) == null) {
                    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
                    closureLinks.add(
                        EntryLinkEntity(
                            entryAId = x,
                            entryBId = y,
                            status = LinkStatus.LINKED.wireValue,
                            origin = origin.wireValue,
                            confidence = null,
                            createdAt = nowIso,
                            updatedAt = nowIso,
                            hlc = hlc,
                            isLocalDirty = true,
                        )
                    )
                }
            }
        }
        if (closureLinks.isNotEmpty()) {
            dao.upsertEntryLinks(closureLinks)
        }
    }

    private suspend fun unlinkEntryPairInTx(
        rawA: String,
        rawB: String,
        nodeId: String,
    ): Boolean {
        val canonA = requireLiveLinkableEntryId(rawA)
        val canonB = requireLiveLinkableEntryId(rawB)
        val pair =
            requireNotNull(simulcastCanonicalLinkPair(canonA, canonB)) {
                "Cannot unlink an entry from itself"
            }
        val component = dao.collectLiveLinkedComponentIds(listOf(canonA))
        val nowIso = nowUtcIso()
        val toReject = collectEdgesToRejectOnUnlinkInTx(canonA, canonB, pair, component)
        val updated = toReject.map { (firstId, secondId, existing) ->
            val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
            EntryLinkEntity(
                entryAId = firstId,
                entryBId = secondId,
                status = LinkStatus.REJECTED.wireValue,
                origin = EntryLinkOrigin.MANUAL.wireValue,
                confidence = null,
                createdAt = existing?.createdAt ?: nowIso,
                updatedAt = nowIso,
                hlc = hlc,
                isLocalDirty = true,
            )
        }
        dao.upsertEntryLinks(updated)
        return true
    }

    private suspend fun collectEdgesToRejectOnUnlinkInTx(
        currentId: String,
        targetId: String,
        explicitPair: uniffi.roche_core_ffi.FfiLinkPair,
        component: Set<String>,
    ): List<Triple<String, String, EntryLinkEntity?>> {
        val result = ArrayList<Triple<String, String, EntryLinkEntity?>>()
        result.add(
            Triple(
                explicitPair.firstId,
                explicitPair.secondId,
                dao.getEntryLink(explicitPair.firstId, explicitPair.secondId),
            )
        )
        if (component.size <= 2 || targetId !in component) return result
        for (peer in component.filter { it != targetId && it != currentId }.sorted()) {
            val peerPair = simulcastCanonicalLinkPair(targetId, peer) ?: continue
            val existing = dao.getEntryLink(peerPair.firstId, peerPair.secondId)
            if (
                existing != null && LinkStatus.fromWireValue(existing.status) == LinkStatus.LINKED
            ) {
                result.add(Triple(peerPair.firstId, peerPair.secondId, existing))
            }
        }
        return result
    }

    private suspend fun splitEntryFromGroupInTx(entryId: String, nodeId: String): Int {
        val canon =
            followMergedIdInDao(dao, entryId.trim())
                ?: throw NoSuchElementException("Entry '$entryId' not found")
        val activeEdges = dao.getActiveEntryLinksInvolvingEntry(canon)
        if (activeEdges.isEmpty()) return 0
        val nowIso = nowUtcIso()
        val updated = activeEdges.map { edge ->
            val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
            edge.copy(
                status = LinkStatus.REJECTED.wireValue,
                origin = EntryLinkOrigin.MANUAL.wireValue,
                confidence = null,
                updatedAt = nowIso,
                hlc = hlc,
                isLocalDirty = true,
            )
        }
        dao.upsertEntryLinks(updated)
        return updated.size
    }

    private suspend fun linkFeedsInTx(
        rawA: String,
        rawB: String,
        origin: FeedLinkOrigin,
        staticVideoFeedId: String?,
        nodeId: String,
    ): Pair<FeedLinkView, Boolean> {
        val pair = resolveCanonicalLiveFeedPair(rawA, rawB)
        val existing = dao.getFeedLink(pair.first, pair.second)
        if (origin == FeedLinkOrigin.AUTO && existing != null) {
            return handleExistingAutoFeedLinkInTx(pair.first, pair.second, existing) to false
        }
        val cleanStatic = validateStaticVideoFeedIdInTx(staticVideoFeedId, pair.first, pair.second)
        val nowIso = nowUtcIso()
        val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
        dao.upsertFeedLink(
            FeedLinkEntity(
                feedAId = pair.first,
                feedBId = pair.second,
                status = LinkStatus.LINKED.wireValue,
                origin = origin.wireValue,
                staticVideoFeedId = cleanStatic,
                createdAt = existing?.createdAt ?: nowIso,
                updatedAt = nowIso,
                hlc = hlc,
                isLocalDirty = true,
            )
        )
        val view =
            dao.getFeedLinkView(pair.first, pair.second)?.let(::toFeedLinkViewFromRow)
                ?: error("Feed link disappeared after upsert")
        return view to true
    }

    private suspend fun handleExistingAutoFeedLinkInTx(
        firstFeedId: String,
        secondFeedId: String,
        existing: FeedLinkEntity,
    ): FeedLinkView =
        when (LinkStatus.fromWireValue(existing.status)) {
            LinkStatus.REJECTED -> error("This feed pair was explicitly unlinked")
            LinkStatus.LINKED ->
                dao.getFeedLinkView(firstFeedId, secondFeedId)?.let(::toFeedLinkViewFromRow)
                    ?: error("Feed link disappeared")
        }

    private suspend fun updateFeedLinkInTx(
        rawA: String,
        rawB: String,
        staticVideoFeedId: String?,
        nodeId: String,
    ): FeedLinkView {
        val pair = resolveCanonicalLiveFeedPair(rawA, rawB)
        val existing =
            dao.getFeedLink(pair.first, pair.second)?.takeIf {
                LinkStatus.fromWireValue(it.status) == LinkStatus.LINKED
            } ?: throw NoSuchElementException("Feed link not found")
        val cleanStatic = validateStaticVideoFeedIdInTx(staticVideoFeedId, pair.first, pair.second)
        val nowIso = nowUtcIso()
        val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
        dao.upsertFeedLink(
            existing.copy(
                staticVideoFeedId = cleanStatic,
                updatedAt = nowIso,
                hlc = hlc,
                isLocalDirty = true,
            )
        )
        return dao.getFeedLinkView(pair.first, pair.second)?.let(::toFeedLinkViewFromRow)
            ?: error("Feed link disappeared after update")
    }

    private suspend fun unlinkFeedsInTx(rawA: String, rawB: String, nodeId: String): Boolean {
        val pair = resolveCanonicalLiveFeedPair(rawA, rawB)
        val existing = dao.getFeedLink(pair.first, pair.second)
        val nowIso = nowUtcIso()
        val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
        dao.upsertFeedLink(
            FeedLinkEntity(
                feedAId = pair.first,
                feedBId = pair.second,
                status = LinkStatus.REJECTED.wireValue,
                origin = FeedLinkOrigin.MANUAL.wireValue,
                staticVideoFeedId = null,
                createdAt = existing?.createdAt ?: nowIso,
                updatedAt = nowIso,
                hlc = hlc,
                isLocalDirty = true,
            )
        )
        return true
    }

    private suspend fun requireLiveLinkableEntryId(rawId: String): String {
        val canon =
            followMergedIdInDao(dao, rawId.trim())
                ?: throw NoSuchElementException("Entry '$rawId' not found")
        val entry =
            dao.getEntryById(canon)?.takeIf { it.mergedIntoId.isNullOrBlank() }
                ?: throw NoSuchElementException("Entry '$rawId' not found")
        require(EntryKind.fromWireValue(entry.kind).isSimulcastLinkable()) {
            "Only reader-openable entries (article, paper, video, podcast_episode) can be linked"
        }
        return canon
    }

    private suspend fun requireResolvedEntryId(rawId: String, label: String): String =
        followMergedIdInDao(dao, rawId.trim())
            ?: throw NoSuchElementException("$label '$rawId' not found")

    private suspend fun resolveCanonicalLiveFeedPair(
        rawA: String,
        rawB: String,
    ): Pair<String, String> {
        val canonA = requireResolvedEntryId(rawA, "Feed")
        val canonB = requireResolvedEntryId(rawB, "Feed")
        val pair =
            requireNotNull(simulcastCanonicalLinkPair(canonA, canonB)) {
                "Cannot link a feed with itself"
            }
        if (!dao.feedExists(pair.firstId) || !dao.feedExists(pair.secondId)) {
            throw NoSuchElementException("One or both feeds do not exist")
        }
        return pair.firstId to pair.secondId
    }

    private suspend fun validateStaticVideoFeedIdInTx(
        rawStaticId: String?,
        firstFeedId: String,
        secondFeedId: String,
    ): String? {
        val trimmed = rawStaticId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val resolved = followMergedIdInDao(dao, trimmed) ?: trimmed
        require(resolved == firstFeedId || resolved == secondFeedId) {
            "static_video_feed_id must be one of the two linked feeds"
        }
        return resolved
    }
}

internal suspend fun collectDirectLiveLinkedSiblingsBatchInTx(
    dao: RocheDao,
    cleanInput: Set<String>,
): Set<String> {
    val canonicalSeeds = resolveCanonicalEntryIdsBatchInTx(dao, cleanInput)
    val edges =
        canonicalSeeds.toList().chunked(BATCH_SIMULCAST_CHUNK_SIZE).flatMap { chunk ->
            dao.getActiveLiveEntryLinksForEntries(chunk)
        }
    val siblings = LinkedHashSet<String>()
    for (edge in edges) {
        if (edge.entryAId in canonicalSeeds && edge.entryBId !in canonicalSeeds) {
            siblings.add(edge.entryBId)
        }
        if (edge.entryBId in canonicalSeeds && edge.entryAId !in canonicalSeeds) {
            siblings.add(edge.entryAId)
        }
    }
    siblings.removeAll(cleanInput)
    return siblings
}

private suspend fun resolveCanonicalEntryIdsBatchInTx(
    dao: RocheDao,
    rawIds: Set<String>,
): Set<String> {
    val resolved = LinkedHashSet<String>(rawIds.size)
    var currentMap = rawIds.associateWith { it }.toMutableMap()
    var hop = 0
    while (currentMap.isNotEmpty() && hop < MAX_BATCH_MERGE_HOPS) {
        hop++
        val targets = currentMap.values.distinct()
        val entriesById =
            targets
                .chunked(BATCH_SIMULCAST_CHUNK_SIZE)
                .flatMap { dao.getEntrySyncProjectionsByIds(it) }
                .associateBy { it.id }
        val nextMap = LinkedHashMap<String, String>()
        for ((origin, cur) in currentMap) {
            val mergedInto = entriesById[cur]?.mergedIntoId?.trim().orEmpty()
            if (mergedInto.isEmpty() || mergedInto == cur) {
                resolved.add(cur)
            } else {
                nextMap[origin] = mergedInto
            }
        }
        currentMap = nextMap
    }
    resolved.addAll(currentMap.values)
    return resolved
}

private fun toLinkCandidate(row: LinkCandidateRow): LinkCandidate =
    LinkCandidate(
        entryId = row.entryId,
        title = row.title,
        url = row.url,
        feedId = row.feedId,
        feedTitle = row.feedTitle,
        feedType = row.feedType?.let { FeedType.fromWireValue(it) },
        entryKind = EntryKind.fromWireValue(row.entryKind),
        contentType = ContentType.fromWireValue(row.contentType),
        publishedAt = row.publishedAt,
        duration = row.duration,
        thumbnailUrl = row.thumbnailUrl,
        feedThumbnailUrl = row.feedThumbnailUrl,
        faviconCandidates =
            resolveFaviconCandidates(
                storedIconUrl = row.feedThumbnailUrl,
                siteUrl = row.feedSiteUrl,
                feedUrl = row.feedUrl,
                itemUrl = row.url,
                httpsOnly = true,
                allowSvg = false,
            ),
    )
