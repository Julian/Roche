package com.grayvines.roche.data

import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.RocheDispatchers
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RebroadcastCueEntity
import com.grayvines.roche.data.local.RebroadcastLinkEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.SimulcastOnlyHandledStateRow
import com.grayvines.roche.data.local.buildSqlContainsPattern
import com.grayvines.roche.data.local.collectLiveRebroadcastComponent
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.data.local.listSatisfiedRebroadcastIds
import com.grayvines.roche.data.local.listSatisfyingRebroadcastIds
import com.grayvines.roche.data.local.removeEntryFromUpNextInTx
import com.grayvines.roche.data.local.replaceUpNextEntryInPlaceInTx
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.LinkCandidate
import com.grayvines.roche.model.LinkStatus
import com.grayvines.roche.model.RebroadcastCueStatus
import com.grayvines.roche.model.RebroadcastLinkOrigin
import com.grayvines.roche.model.RebroadcastScanOutcome
import com.grayvines.roche.model.isPlayablePodcastMedia
import com.grayvines.roche.model.isSimulcastLinkable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import uniffi.roche_core_ffi.rebroadcastCompareChronology
import uniffi.roche_core_ffi.rebroadcastMaxChainSize

private const val DEFAULT_REBROADCAST_CANDIDATE_LIMIT = 20
private const val MAX_REBROADCAST_CANDIDATE_LIMIT = 50
private const val MANUAL_REASONS_JSON = """["manual"]"""
private const val TRANSITIVE_REASONS_JSON = """["transitive_chain"]"""

class RebroadcastRepository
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

    suspend fun searchRebroadcastCandidates(
        entryId: String,
        query: String? = null,
        limit: Int = DEFAULT_REBROADCAST_CANDIDATE_LIMIT,
    ): List<LinkCandidate> =
        withContext(dispatchers.default) {
            database.inReadTx { searchRebroadcastCandidatesInTx(entryId, query, limit) }
        }

    suspend fun linkEntriesManual(
        firstEntryId: String,
        secondEntryId: String,
        hasUpdates: Boolean = false,
    ): RebroadcastLinkEntity =
        withContext(dispatchers.default) {
            val nodeId = localPeerIdProvider()
            val link = database.inWriteTx {
                linkEntriesManualInTx(firstEntryId, secondEntryId, hasUpdates, nodeId)
            }
            mutationNotifier.notifyLocalMutation()
            link
        }

    suspend fun unlinkEntryFromChain(entryId: String): Int =
        withContext(dispatchers.default) {
            val nodeId = localPeerIdProvider()
            val (unlinkedCount, cueDismissed) =
                database.inWriteTx { unlinkEntryFromChainInTx(entryId, nodeId) }
            if (unlinkedCount > 0 || cueDismissed) {
                mutationNotifier.notifyLocalMutation()
            }
            if (unlinkedCount > 0) unlinkedCount else if (cueDismissed) 1 else 0
        }

    suspend fun resolveCanonicalLatestEditionId(entryId: String): String =
        withContext(dispatchers.default) {
            database.inReadTx { resolveCanonicalLatestEditionIdInTx(entryId) }
        }

    suspend fun getSatisfiedRebroadcastIds(entryId: String): List<String> =
        withContext(dispatchers.default) {
            database.inReadTx {
                val canon = followMergedIdInDao(dao, entryId.trim()) ?: entryId.trim()
                dao.listSatisfiedRebroadcastIds(canon)
            }
        }

    suspend fun getSatisfiedRebroadcastIdsForEntries(entryIds: Collection<String>): Set<String> =
        withContext(dispatchers.default) {
            if (entryIds.isEmpty()) {
                emptySet()
            } else {
                database.inReadTx {
                    val out = LinkedHashSet<String>()
                    for (rawId in entryIds.distinct()) {
                        val canon = followMergedIdInDao(dao, rawId.trim()) ?: rawId.trim()
                        out.addAll(dao.listSatisfiedRebroadcastIds(canon))
                    }
                    out
                }
            }
        }

    suspend fun getSatisfyingRebroadcastIds(entryId: String): List<String> =
        withContext(dispatchers.default) {
            database.inReadTx {
                val canon = followMergedIdInDao(dao, entryId.trim()) ?: entryId.trim()
                dao.listSatisfyingRebroadcastIds(canon)
            }
        }

    suspend fun getSatisfyingRebroadcastIdsForEntries(entryIds: Collection<String>): Set<String> =
        withContext(dispatchers.default) {
            if (entryIds.isEmpty()) {
                emptySet()
            } else {
                database.inReadTx {
                    val out = LinkedHashSet<String>()
                    for (rawId in entryIds.distinct()) {
                        val canon = followMergedIdInDao(dao, rawId.trim()) ?: rawId.trim()
                        out.addAll(dao.listSatisfyingRebroadcastIds(canon))
                    }
                    out
                }
            }
        }

    suspend fun dismissStandaloneCue(entryId: String): Boolean =
        withContext(dispatchers.default) {
            val nodeId = localPeerIdProvider()
            val updated = database.inWriteTx { dismissStandaloneCueInTx(entryId, nodeId) }
            if (updated) {
                mutationNotifier.notifyLocalMutation()
            }
            updated
        }

    suspend fun scanRebroadcasts(): RebroadcastScanOutcome =
        withContext(dispatchers.default) { scanRebroadcastsImpl() }

    private suspend fun resolveCanonicalLatestEditionIdInTx(rawEntryId: String): String {
        val trimmed = rawEntryId.trim()
        if (trimmed.isEmpty()) return trimmed
        val canon = followMergedIdInDao(dao, trimmed) ?: trimmed
        val (componentIds, _) = dao.collectLiveRebroadcastComponent(canon)
        if (componentIds.size < 2) return canon
        val items = dao.getFullItemsByIds(componentIds.toList())
        return items.sortedWith(::compareRebroadcastItemsChronologically).lastOrNull()?.id ?: canon
    }

    private suspend fun searchRebroadcastCandidatesInTx(
        entryId: String,
        query: String?,
        limit: Int,
    ): List<LinkCandidate> {
        val canon = followMergedIdInDao(dao, entryId.trim()) ?: return emptyList()
        val item = dao.getItemById(canon) ?: return emptyList()
        val feedId = item.feedId ?: return emptyList()
        val cleanQuery = query?.trim()?.takeIf { it.isNotEmpty() }
        val likePattern = cleanQuery?.let(::buildSqlContainsPattern)
        val cap = limit.coerceIn(1, MAX_REBROADCAST_CANDIDATE_LIMIT)
        return dao.searchRebroadcastCandidates(
                entryId = canon,
                feedId = feedId,
                likePattern = likePattern,
                limit = cap,
            )
            .map(::toLinkCandidate)
    }

    private suspend fun linkEntriesManualInTx(
        rawFirstId: String,
        rawSecondId: String,
        hasUpdates: Boolean,
        nodeId: String,
    ): RebroadcastLinkEntity {
        val (canonFirst, canonSecond) = validateManualRebroadcastPair(rawFirstId, rawSecondId)
        val orderedItems = loadOrderedManualChainItems(canonFirst, canonSecond)
        val orderedIds = orderedItems.map { it.id }
        val directPair = resolveChronologicalPair(orderedIds, canonFirst, canonSecond)
        val existingByPair = loadExistingChainLinkMap(orderedIds)
        val stepUpdates =
            computeManualStepUpdates(orderedIds, directPair, hasUpdates, existingByPair)
        val nowIso = nowUtcIso()
        val primary =
            writeManualTransitiveClosureInTx(
                orderedIds = orderedIds,
                directPair = directPair,
                stepUpdates = stepUpdates,
                existingByPair = existingByPair,
                nowIso = nowIso,
                nodeId = nodeId,
            )
        reconcileManualChainUpNextInTx(orderedItems, stepUpdates, nowIso, nodeId)
        return primary
    }

    private suspend fun validateManualRebroadcastPair(
        rawFirstId: String,
        rawSecondId: String,
    ): Pair<String, String> {
        val canonFirst =
            followMergedIdInDao(dao, rawFirstId.trim())
                ?: throw IllegalArgumentException("Entry not found")
        val canonSecond =
            followMergedIdInDao(dao, rawSecondId.trim())
                ?: throw IllegalArgumentException("Entry not found")
        require(canonFirst != canonSecond) { "Cannot link an entry to itself" }
        require(dao.findSharedFeedId(canonFirst, canonSecond) != null) {
            "Rebroadcast editions must belong to the same feed"
        }
        return canonFirst to canonSecond
    }

    private suspend fun loadOrderedManualChainItems(
        canonFirst: String,
        canonSecond: String,
    ): List<InboxItemRow> {
        val maxChain = rebroadcastMaxChainSize().toInt()
        val memberIds = LinkedHashSet<String>()
        memberIds.add(canonFirst)
        memberIds.add(canonSecond)
        for (link in dao.getActiveLiveRebroadcastLinksForEntries(listOf(canonFirst, canonSecond))) {
            memberIds.add(link.originalEntryId)
            memberIds.add(link.rebroadcastEntryId)
        }
        require(memberIds.size <= maxChain) {
            "Rebroadcast chain cannot exceed $maxChain editions"
        }
        val items = dao.getFullItemsByIds(memberIds.toList())
        val firstItem = items.firstOrNull { it.id == canonFirst }
        val secondItem = items.firstOrNull { it.id == canonSecond }
        require(
            firstItem != null &&
                secondItem != null &&
                EntryKind.fromWireValue(firstItem.entryKind).isSimulcastLinkable() &&
                EntryKind.fromWireValue(secondItem.entryKind).isSimulcastLinkable()
        ) {
            "Only reader-openable entries can be linked as rebroadcast editions"
        }
        return items.sortedWith(::compareRebroadcastItemsChronologically)
    }

    private suspend fun loadExistingChainLinkMap(
        orderedIds: List<String>
    ): Map<Pair<String, String>, RebroadcastLinkEntity> {
        val map = HashMap<Pair<String, String>, RebroadcastLinkEntity>()
        for (id in orderedIds) {
            for (link in dao.getRebroadcastLinksInvolvingEntry(id)) {
                map[link.originalEntryId to link.rebroadcastEntryId] = link
            }
        }
        return map
    }

    private suspend fun writeManualTransitiveClosureInTx(
        orderedIds: List<String>,
        directPair: Pair<String, String>,
        stepUpdates: BooleanArray,
        existingByPair: Map<Pair<String, String>, RebroadcastLinkEntity>,
        nowIso: String,
        nodeId: String,
    ): RebroadcastLinkEntity {
        val upserts = ArrayList<RebroadcastLinkEntity>()
        var primary: RebroadcastLinkEntity? = null
        for (lo in orderedIds.indices) {
            for (hi in lo + 1 until orderedIds.size) {
                val pair = orderedIds[lo] to orderedIds[hi]
                val revPair = pair.second to pair.first
                existingByPair[revPair]
                    ?.takeIf { LinkStatus.fromWireValue(it.status) == LinkStatus.LINKED }
                    ?.let { rev ->
                        val revHlc = PersistedHlcClock.tickInTx(dao, nodeId)
                        upserts.add(
                            rev.copy(
                                status = LinkStatus.REJECTED.wireValue,
                                origin = RebroadcastLinkOrigin.MANUAL.wireValue,
                                updatedAt = nowIso,
                                hlc = revHlc,
                                isLocalDirty = true,
                            )
                        )
                    }
                val isDirect = pair == directPair
                val existing = existingByPair[pair]
                val cumulativeUpdates = hasUpdatesInRange(stepUpdates, lo + 1, hi)
                val alreadyMatches =
                    !isDirect &&
                        existing != null &&
                        LinkStatus.fromWireValue(existing.status) == LinkStatus.LINKED &&
                        existing.hasUpdates == cumulativeUpdates
                if (alreadyMatches) continue
                val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
                val entity =
                    buildManualRebroadcastLinkEntity(
                        pair = pair,
                        isDirect = isDirect,
                        existing = existing,
                        cumulativeUpdates = cumulativeUpdates,
                        nowIso = nowIso,
                        hlc = hlc,
                    )
                upserts.add(entity)
                if (isDirect) primary = entity
            }
        }
        if (upserts.isNotEmpty()) {
            dao.upsertRebroadcastLinks(upserts)
        }
        return requireNotNull(primary) { "Failed to create rebroadcast link" }
    }

    private suspend fun reconcileManualChainUpNextInTx(
        orderedItems: List<InboxItemRow>,
        stepUpdates: BooleanArray,
        nowIso: String,
        nodeId: String,
    ) {
        if (orderedItems.size < 2) return
        val latestIdx = orderedItems.lastIndex
        val latest = orderedItems[latestIdx]
        val handledById =
            dao.getSimulcastOnlyHandledStatesByIds(orderedItems.map { it.id }).associateBy {
                it.entryId
            }
        if (isSimulcastOnlyHandled(latest.id, handledById)) {
            pruneUpNextEditionsInTx(orderedItems.subList(0, latestIdx), nowIso, nodeId)
            return
        }
        val context = buildManualUpNextContext(orderedItems, stepUpdates, handledById)
        val swapTargetIdx = resolveManualSwapTargetIdx(orderedItems, stepUpdates, context)
        var swapped = false
        for (idx in latestIdx - 1 downTo 0) {
            val old = orderedItems[idx]
            if (swapTargetIdx == idx) continue
            val eligible =
                swapTargetIdx != null &&
                    idx < swapTargetIdx &&
                    isManualEditionUnhandled(idx, old, stepUpdates, context)
            if (eligible && !swapped) {
                val targetId = orderedItems[swapTargetIdx].id
                swapped = dao.replaceUpNextEntryInPlaceInTx(old.id, targetId, nowIso, nodeId)
            } else {
                dao.removeEntryFromUpNextInTx(old.id, nowIso, nodeId)
            }
        }
        if (!swapped && context.latestSatisfied) {
            dao.removeEntryFromUpNextInTx(latest.id, nowIso, nodeId)
        }
    }

    private suspend fun pruneUpNextEditionsInTx(
        items: List<InboxItemRow>,
        nowIso: String,
        nodeId: String,
    ) {
        for (item in items) {
            dao.removeEntryFromUpNextInTx(item.id, nowIso, nodeId)
        }
    }

    private suspend fun scanRebroadcastsImpl(): RebroadcastScanOutcome {
        val api = serverApi
        val settingsRepo = settings
        val sync = syncManager
        val savedSettings = settingsRepo?.settings?.first()
        val serverConfigured =
            savedSettings != null &&
                savedSettings.serverUrl.isNotBlank() &&
                savedSettings.bearerToken.isNotBlank()
        val hasServerDeps = api != null && savedSettings != null && sync != null
        val endpoint =
            if (hasServerDeps && !sync.isServerInBackoff()) {
                sync.resolveAuthorizedServer(savedSettings)
            } else {
                null
            }
        val summary =
            if (api != null && sync != null && endpoint != null) {
                runSuspendCatching {
                    api.scanRebroadcasts(
                        serverUrl = endpoint.serverUrl,
                        token = endpoint.bearerToken,
                        dryRun = false,
                        allFeeds = false,
                    )
                }
                    .onFailure { err ->
                        sync.recordServerAuthFailure(err)
                        if (isSimulcastScanFallbackFailure(err)) {
                            sync.recordServerTransportFailure()
                        }
                    }
                    .getOrThrow()
            } else {
                null
            }
        return if (summary == null || sync == null) {
            RebroadcastScanOutcome(usedServer = false, serverConfigured = serverConfigured)
        } else {
            val syncWarning = sync.syncPeerStateOnly().exceptionOrNull()?.message
            RebroadcastScanOutcome(
                usedServer = true,
                serverConfigured = true,
                linksCreated = summary.linksCreated,
                linksUpdated = summary.linksUpdated,
                cuesCreated = summary.cuesCreated,
                queueSwapped = summary.queueSwapped,
                queuePruned = summary.queuePruned,
                syncWarning = syncWarning,
            )
        }
    }

    private suspend fun unlinkEntryFromChainInTx(
        rawEntryId: String,
        nodeId: String,
    ): Pair<Int, Boolean> {
        val canon = followMergedIdInDao(dao, rawEntryId.trim()) ?: return 0 to false
        val links = dao.getRebroadcastLinksInvolvingEntry(canon)
        val nowIso = nowUtcIso()
        val updated = ArrayList<RebroadcastLinkEntity>()
        for (link in links) {
            if (LinkStatus.fromWireValue(link.status) == LinkStatus.LINKED) {
                val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
                updated.add(
                    link.copy(
                        status = LinkStatus.REJECTED.wireValue,
                        origin = RebroadcastLinkOrigin.MANUAL.wireValue,
                        updatedAt = nowIso,
                        hlc = hlc,
                        isLocalDirty = true,
                    )
                )
            }
        }
        if (updated.isNotEmpty()) {
            dao.upsertRebroadcastLinks(updated)
        }
        val cueDismissed = dismissActiveCueIfPresentInTx(canon, nowIso, nodeId)
        return updated.size to cueDismissed
    }

    private suspend fun dismissActiveCueIfPresentInTx(
        canon: String,
        nowIso: String,
        nodeId: String,
    ): Boolean {
        val existingCue = dao.getRebroadcastCue(canon) ?: return false
        if (
            RebroadcastCueStatus.fromWireValue(existingCue.status) != RebroadcastCueStatus.DETECTED
        ) {
            return false
        }
        val cueHlc = PersistedHlcClock.tickInTx(dao, nodeId)
        dao.upsertRebroadcastCue(
            existingCue.copy(
                status = RebroadcastCueStatus.REJECTED.wireValue,
                updatedAt = nowIso,
                hlc = cueHlc,
                isLocalDirty = true,
            )
        )
        return true
    }

    private suspend fun dismissStandaloneCueInTx(rawEntryId: String, nodeId: String): Boolean {
        val canon = followMergedIdInDao(dao, rawEntryId.trim()) ?: return false
        val existing = dao.getRebroadcastCue(canon) ?: return false
        if (RebroadcastCueStatus.fromWireValue(existing.status) == RebroadcastCueStatus.REJECTED) {
            return false
        }
        val nowIso = nowUtcIso()
        val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
        val updated: RebroadcastCueEntity =
            existing.copy(
                status = RebroadcastCueStatus.REJECTED.wireValue,
                updatedAt = nowIso,
                hlc = hlc,
                isLocalDirty = true,
            )
        dao.upsertRebroadcastCue(updated)
        return true
    }
}

internal fun resolveChronologicalPair(
    orderedIds: List<String>,
    firstId: String,
    secondId: String,
): Pair<String, String> {
    val firstIdx = orderedIds.indexOf(firstId)
    val secondIdx = orderedIds.indexOf(secondId)
    return if (firstIdx <= secondIdx) firstId to secondId else secondId to firstId
}

internal fun computeManualStepUpdates(
    orderedIds: List<String>,
    directPair: Pair<String, String>,
    hasUpdates: Boolean,
    existingByPair: Map<Pair<String, String>, RebroadcastLinkEntity>,
): BooleanArray {
    val directLo = orderedIds.indexOf(directPair.first).coerceAtLeast(0)
    val directHi = orderedIds.indexOf(directPair.second).coerceAtLeast(0)
    val stepUpdates = BooleanArray(orderedIds.size)
    for (hi in 1 until orderedIds.size) {
        stepUpdates[hi] =
            if (hi - 1 == directLo && hi == directHi) {
                hasUpdates
            } else {
                val adj = existingByPair[orderedIds[hi - 1] to orderedIds[hi]]
                adj != null &&
                    LinkStatus.fromWireValue(adj.status) == LinkStatus.LINKED &&
                    adj.hasUpdates
            }
    }
    if (
        directLo + 1 < directHi &&
            hasUpdates &&
            !hasUpdatesInRange(stepUpdates, directLo + 1, directHi)
    ) {
        stepUpdates[directHi] = true
    }
    val explicitUnupdatedAdjHi = if (directLo + 1 == directHi && !hasUpdates) directHi else null
    preservePreviouslyAdjacentUpdates(
        orderedIds = orderedIds,
        existingByPair = existingByPair,
        stepUpdates = stepUpdates,
        explicitUnupdatedAdjHi = explicitUnupdatedAdjHi,
    )
    return stepUpdates
}

internal fun preservePreviouslyAdjacentUpdates(
    orderedIds: List<String>,
    existingByPair: Map<Pair<String, String>, RebroadcastLinkEntity>,
    stepUpdates: BooleanArray,
    explicitUnupdatedAdjHi: Int?,
) {
    for (hi in 2 until orderedIds.size) {
        for (lo in 0 until hi - 1) {
            if (
                shouldPropagatePreviouslyAdjacentUpdate(
                    orderedIds,
                    existingByPair,
                    stepUpdates,
                    lo,
                    hi,
                )
            ) {
                val targetStep = if (explicitUnupdatedAdjHi == hi) lo + 1 else hi
                stepUpdates[targetStep] = true
            }
        }
    }
}

internal fun shouldPropagatePreviouslyAdjacentUpdate(
    orderedIds: List<String>,
    existingByPair: Map<Pair<String, String>, RebroadcastLinkEntity>,
    stepUpdates: BooleanArray,
    lo: Int,
    hi: Int,
): Boolean {
    val prev = existingByPair[orderedIds[lo] to orderedIds[hi]]
    val prevUpdated =
        prev != null &&
            LinkStatus.fromWireValue(prev.status) == LinkStatus.LINKED &&
            prev.hasUpdates
    if (!prevUpdated || hasUpdatesInRange(stepUpdates, lo + 1, hi)) return false
    val hasLinkedIntermediate =
        (lo + 1 until hi).any { mid ->
            val midLink = existingByPair[orderedIds[lo] to orderedIds[mid]]
            midLink != null && LinkStatus.fromWireValue(midLink.status) == LinkStatus.LINKED
        }
    return !hasLinkedIntermediate
}

internal fun hasUpdatesInRange(
    stepUpdates: BooleanArray,
    startInclusive: Int,
    endInclusive: Int,
): Boolean {
    for (i in startInclusive..endInclusive) {
        if (stepUpdates[i]) return true
    }
    return false
}

internal fun compareRebroadcastItemsChronologically(a: InboxItemRow, b: InboxItemRow): Int =
    rebroadcastCompareChronology(
        aPublishedAt = a.publishedAt,
        aCreatedAt = a.createdAt,
        aId = a.id,
        bPublishedAt = b.publishedAt,
        bCreatedAt = b.createdAt,
        bId = b.id,
    )

internal data class ManualUpNextContext(
    val handledById: Map<String, SimulcastOnlyHandledStateRow>,
    val newestHandledOlder: Int?,
    val latestSatisfied: Boolean,
    val latestPlayable: Boolean,
    val swapFloor: Int,
)

internal fun isSimulcastOnlyHandled(
    entryId: String,
    handledById: Map<String, SimulcastOnlyHandledStateRow>,
): Boolean {
    val row = handledById[entryId] ?: return false
    return row.isSimulcastConsumed || row.isSimulcastDismissed
}

internal fun isPlayableManualEdition(item: InboxItemRow): Boolean =
    isPlayablePodcastMedia(
        entryKind = item.entryKind,
        contentType = item.contentType,
        audioUrl = item.audioUrl,
        videoUrl = item.videoUrl,
    )

internal fun buildManualUpNextContext(
    orderedItems: List<InboxItemRow>,
    stepUpdates: BooleanArray,
    handledById: Map<String, SimulcastOnlyHandledStateRow>,
): ManualUpNextContext {
    val latestIdx = orderedItems.lastIndex
    val latest = orderedItems[latestIdx]
    val newestHandledOlder =
        (latestIdx - 1 downTo 0).firstOrNull {
            isSimulcastOnlyHandled(orderedItems[it].id, handledById)
        }
    val updatesSinceHandled =
        newestHandledOlder != null &&
            hasUpdatesInRange(stepUpdates, newestHandledOlder + 1, latestIdx)
    return ManualUpNextContext(
        handledById = handledById,
        newestHandledOlder = newestHandledOlder,
        latestSatisfied = newestHandledOlder != null && !updatesSinceHandled,
        latestPlayable = isPlayableManualEdition(latest),
        swapFloor = newestHandledOlder?.plus(1) ?: 0,
    )
}

internal fun isManualEditionUnhandled(
    idx: Int,
    item: InboxItemRow,
    stepUpdates: BooleanArray,
    ctx: ManualUpNextContext,
): Boolean {
    val separatedFromHandled =
        ctx.newestHandledOlder == null ||
            hasUpdatesInRange(stepUpdates, ctx.newestHandledOlder + 1, idx)
    return idx >= ctx.swapFloor &&
        !isSimulcastOnlyHandled(item.id, ctx.handledById) &&
        !ctx.latestSatisfied &&
        separatedFromHandled
}

internal fun resolveManualSwapTargetIdx(
    orderedItems: List<InboxItemRow>,
    stepUpdates: BooleanArray,
    ctx: ManualUpNextContext,
): Int? =
    when {
        ctx.latestSatisfied -> null
        ctx.latestPlayable -> orderedItems.lastIndex
        else ->
            (orderedItems.lastIndex - 1 downTo ctx.swapFloor).firstOrNull { idx ->
                isManualEditionUnhandled(idx, orderedItems[idx], stepUpdates, ctx) &&
                    isPlayableManualEdition(orderedItems[idx])
            }
    }

internal fun buildManualRebroadcastLinkEntity(
    pair: Pair<String, String>,
    isDirect: Boolean,
    existing: RebroadcastLinkEntity?,
    cumulativeUpdates: Boolean,
    nowIso: String,
    hlc: String,
): RebroadcastLinkEntity {
    val reasons =
        if (isDirect) {
            MANUAL_REASONS_JSON
        } else {
            existing?.reasonsJson ?: TRANSITIVE_REASONS_JSON
        }
    return RebroadcastLinkEntity(
        originalEntryId = pair.first,
        rebroadcastEntryId = pair.second,
        status = LinkStatus.LINKED.wireValue,
        origin = RebroadcastLinkOrigin.MANUAL.wireValue,
        confidence = if (isDirect) 1.0 else existing?.confidence ?: 1.0,
        matchTier = existing?.matchTier,
        reasonsJson = reasons,
        hasUpdates = cumulativeUpdates,
        updateReasonsJson = existing?.updateReasonsJson ?: "[]",
        createdAt = existing?.createdAt ?: nowIso,
        updatedAt = nowIso,
        hlc = hlc,
        isLocalDirty = true,
    )
}
