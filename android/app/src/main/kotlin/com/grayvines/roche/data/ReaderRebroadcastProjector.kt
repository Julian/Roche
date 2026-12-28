package com.grayvines.roche.data

import com.grayvines.roche.core.cleanSearchSnippetText
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.RebroadcastLinkEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.collectLiveRebroadcastComponent
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ReaderNewerEditionHint
import com.grayvines.roche.model.ReaderRebroadcastBundle
import com.grayvines.roche.model.ReaderRebroadcastEdition
import com.grayvines.roche.model.ReaderStandaloneRebroadcast
import com.grayvines.roche.model.RebroadcastCueStatus
import com.grayvines.roche.model.RebroadcastLinkOrigin
import com.grayvines.roche.model.parseJsonStringList
import java.time.Instant
import uniffi.roche_core_ffi.rebroadcastCompareChronology

internal const val REBROADCAST_SPARSE_PROSE_CHARS = 300
private const val REBROADCAST_PROSE_MULTIPLIER = 2
private const val REBROADCAST_PROGRESS_EPSILON = 1e-9

internal data class EditionProseFallback(
    val html: String?,
    val text: String?,
    val entryId: String,
    val baseUrl: String?,
    val publishedAt: String?,
)

internal data class ProjectedReaderRebroadcast(
    val resolvedEntry: InboxEntry,
    val bundle: ReaderRebroadcastBundle,
    val fallbackProseCandidate: EditionProseFallback? = null,
)

internal suspend fun loadReaderRebroadcastBundleFromDao(
    dao: RocheDao,
    requestedEntryId: String,
    exactEdition: Boolean,
    openedEntryOverride: InboxEntry? = null,
    openedEntryId: String = requestedEntryId,
    applyFallbackProse: Boolean = true,
): ProjectedReaderRebroadcast? {
    val trimmedOpen = openedEntryId.trim()
    val cleanOpen =
        if (trimmedOpen.isEmpty()) "" else followMergedIdInDao(dao, trimmedOpen) ?: trimmedOpen
    if (cleanOpen.isEmpty()) return null
    val trimmedReq = requestedEntryId.trim()
    val cleanReq =
        if (trimmedReq.isEmpty()) cleanOpen else followMergedIdInDao(dao, trimmedReq) ?: trimmedReq
    val (componentIds, links) = dao.collectLiveRebroadcastComponent(cleanOpen)
    return if (componentIds.size >= 2) {
        val effectiveReqId = if (cleanReq in componentIds) cleanReq else cleanOpen
        buildEditionChainProjection(
            dao = dao,
            openedId = cleanOpen,
            requestedId = effectiveReqId,
            exactEdition = exactEdition,
            componentIds = componentIds,
            links = links,
            openedEntryOverride = openedEntryOverride,
            applyFallbackProse = applyFallbackProse,
        )
    } else {
        loadStandaloneCueProjection(dao, cleanOpen, openedEntryOverride)
    }
}

internal fun applyRebroadcastFallbackProse(
    projected: ProjectedReaderRebroadcast
): ProjectedReaderRebroadcast {
    val fallback = projected.fallbackProseCandidate ?: return projected
    val resolved = projected.resolvedEntry
    val nextHtml =
        when {
            fallback.html != null -> fallback.html
            fallback.text != null -> null
            else -> resolved.contentHtml
        }
    val nextText = fallback.text ?: resolved.contentText
    val updatedEntry =
        if (nextHtml != resolved.contentHtml || nextText != resolved.contentText) {
            resolved.copy(contentHtml = nextHtml, contentText = nextText)
        } else {
            resolved
        }
    return projected.copy(
        resolvedEntry = updatedEntry,
        bundle =
            projected.bundle.copy(
                richerProseHtml = fallback.html,
                richerProseText = fallback.text,
                richerProseEntryId = fallback.entryId,
                richerProseBaseUrl = fallback.baseUrl,
                richerProsePublishedAt = fallback.publishedAt,
            ),
    )
}

private suspend fun loadStandaloneCueProjection(
    dao: RocheDao,
    cleanId: String,
    openedEntryOverride: InboxEntry?,
): ProjectedReaderRebroadcast? {
    val cue = dao.getRebroadcastCue(cleanId)
    val isDetected =
        cue != null &&
            RebroadcastCueStatus.fromWireValue(cue.status) == RebroadcastCueStatus.DETECTED
    val base =
        if (isDetected) {
            openedEntryOverride ?: loadFullInboxEntryForRebroadcast(dao, cleanId)
        } else {
            null
        }
    return if (cue == null || base == null) {
        null
    } else {
        val standalone =
            ReaderStandaloneRebroadcast(
                cues = parseJsonStringList(cue.cuesJson),
                hasUpdates = cue.hasUpdates,
                updateReasons = parseJsonStringList(cue.updateReasonsJson),
                originalAirHint = cue.originalAirHint?.takeIf { it.isNotBlank() },
            )
        ProjectedReaderRebroadcast(
            resolvedEntry = base,
            bundle =
                ReaderRebroadcastBundle(
                    requestedEntryId = cleanId,
                    resolvedEntryId = base.id,
                    redirectedToLatest = false,
                    originalPublishedAt = null,
                    editions = emptyList(),
                    newerUnconsumedEdition = null,
                    standalone = standalone,
                ),
        )
    }
}

@Suppress("LongParameterList")
private suspend fun buildEditionChainProjection(
    dao: RocheDao,
    openedId: String,
    requestedId: String,
    exactEdition: Boolean,
    componentIds: Set<String>,
    links: List<RebroadcastLinkEntity>,
    openedEntryOverride: InboxEntry?,
    applyFallbackProse: Boolean,
): ProjectedReaderRebroadcast? {
    val entries =
        loadSortedEditionEntries(dao, openedId, componentIds.toList(), openedEntryOverride)
    if (entries.size < 2) return null
    val latest = entries.last()
    val original = entries.first()
    val openedEntry = entries.firstOrNull { it.id == openedId } ?: latest
    val resolved = if (exactEdition) openedEntry else latest
    val fallbackProse = selectRicherEditionProse(resolved, entries)
    val rawStatesById = dao.getEntryStatesByIds(componentIds.toList()).associateBy { it.entryId }
    val carryProgress = computeDirectionalCarryOverProgress(resolved, entries, links, rawStatesById)
    val editions = buildEditionRows(entries, links, resolved.id, latest.id)
    val base =
        ProjectedReaderRebroadcast(
            resolvedEntry = applyRebroadcastProgress(resolved, carryProgress),
            bundle =
                ReaderRebroadcastBundle(
                    requestedEntryId = requestedId,
                    resolvedEntryId = resolved.id,
                    redirectedToLatest = !exactEdition && resolved.id != requestedId,
                    originalPublishedAt = original.publishedAt ?: original.createdAt,
                    editions = editions,
                    newerUnconsumedEdition =
                        buildNewerEditionHint(resolved, latest, editions, links),
                    standalone = null,
                    carryOverProgress = carryProgress,
                ),
            fallbackProseCandidate = fallbackProse,
        )
    return if (applyFallbackProse) applyRebroadcastFallbackProse(base) else base
}

private suspend fun loadSortedEditionEntries(
    dao: RocheDao,
    openedId: String,
    idList: List<String>,
    openedEntryOverride: InboxEntry?,
): List<InboxEntry> {
    val rows = dao.getFullItemsByIds(idList).associateBy { it.id }
    val tagsByItem = dao.getTagNamesForItems(idList).groupBy({ it.itemId }, { it.name })
    return idList
        .mapNotNull { id ->
            val fromRow = rows[id]?.let { toInboxEntry(it, tagsByItem[id].orEmpty()) }
            if (id == openedId && openedEntryOverride != null) {
                fromRow?.let { mergeEntryDiscussions(it, openedEntryOverride) }
                    ?: openedEntryOverride
            } else {
                fromRow
            }
        }
        .sortedWith { a, b ->
            rebroadcastCompareChronology(
                aPublishedAt = a.publishedAt,
                aCreatedAt = a.createdAt,
                aId = a.id,
                bPublishedAt = b.publishedAt,
                bCreatedAt = b.createdAt,
                bId = b.id,
            )
        }
}

private fun buildNewerEditionHint(
    resolved: InboxEntry,
    latest: InboxEntry,
    editions: List<ReaderRebroadcastEdition>,
    links: List<RebroadcastLinkEntity>,
): ReaderNewerEditionHint? {
    if (resolved.id == latest.id || latest.isFinished) return null
    val resolvedIdx = editions.indexOfFirst { it.entryId == resolved.id }
    val hasUpdatesSinceCurrent =
        if (resolvedIdx >= 0) {
            editions.subList(resolvedIdx + 1, editions.size).any { it.hasUpdates }
        } else {
            links.any {
                it.originalEntryId == resolved.id &&
                    it.rebroadcastEntryId == latest.id &&
                    it.hasUpdates
            }
        }
    return ReaderNewerEditionHint(
        entryId = latest.id,
        title = latest.title,
        publishedAt = latest.publishedAt ?: latest.createdAt,
        hasUpdates = hasUpdatesSinceCurrent,
    )
}

private fun mergeEntryDiscussions(base: InboxEntry, overrideEntry: InboxEntry): InboxEntry =
    if (overrideEntry.discussions.size > base.discussions.size) {
        base.copy(discussions = overrideEntry.discussions)
    } else {
        base
    }

private fun buildEditionRows(
    entries: List<InboxEntry>,
    links: List<RebroadcastLinkEntity>,
    resolvedId: String,
    latestId: String,
): List<ReaderRebroadcastEdition> {
    val edgeMap = links.associateBy { it.originalEntryId to it.rebroadcastEntryId }
    val incomingByRebId = links.groupBy { it.rebroadcastEntryId }
    return entries.mapIndexed { idx, entry ->
        val incomingEdge =
            if (idx > 0) {
                edgeMap[entries[idx - 1].id to entry.id] ?: incomingByRebId[entry.id]?.firstOrNull()
            } else {
                null
            }
        val hasUpdates = incomingEdge?.hasUpdates == true
        val reasons = incomingEdge?.let { parseJsonStringList(it.updateReasonsJson) }.orEmpty()
        val origin = incomingEdge?.let { RebroadcastLinkOrigin.fromWireValue(it.origin) }
        ReaderRebroadcastEdition(
            entryId = entry.id,
            title = entry.title,
            publishedAt = entry.publishedAt ?: entry.createdAt,
            duration = entry.duration,
            isCurrent = entry.id == resolvedId,
            isLatest = entry.id == latestId,
            isConsumed = entry.isFinished,
            hasUpdates = hasUpdates,
            updateReasons = reasons,
            linkOrigin = origin,
        )
    }
}

private fun selectRicherEditionProse(
    resolved: InboxEntry,
    entries: List<InboxEntry>,
): EditionProseFallback? {
    val resolvedChars = plainProseLength(resolved)
    if (resolvedChars >= REBROADCAST_SPARSE_PROSE_CHARS) return null
    val best =
        entries.filter { it.id != resolved.id }.maxByOrNull { plainProseLength(it) } ?: return null
    val bestChars = plainProseLength(best)
    val significantlyRicher =
        bestChars > resolvedChars &&
            (resolvedChars == 0 || bestChars >= resolvedChars * REBROADCAST_PROSE_MULTIPLIER)
    if (!significantlyRicher) return null
    val html = best.contentHtml?.takeIf { it.isNotBlank() }
    val text =
        best.contentText?.takeIf { it.isNotBlank() } ?: best.summary?.takeIf { it.isNotBlank() }
    if (html == null && text == null) return null
    return EditionProseFallback(
        html = html,
        text = text,
        entryId = best.id,
        baseUrl = best.url.takeIf { it.isNotBlank() } ?: resolved.url.takeIf { it.isNotBlank() },
        publishedAt = best.publishedAt ?: best.createdAt,
    )
}

private fun plainProseLength(entry: InboxEntry): Int {
    val raw =
        entry.contentHtml?.takeIf { it.isNotBlank() }
            ?: entry.contentText?.takeIf { it.isNotBlank() }
            ?: entry.summary?.takeIf { it.isNotBlank() }
            ?: return 0
    return cleanSearchSnippetText(raw).length
}

/**
 * Resolves playback resume progress by recency (`interactionUpdatedAt`) across un-updated
 * (`hasUpdates = false`) rebroadcast peers: never carries an older edition's position forward into
 * an updated rebroadcast, never copies completed (`1.0`) progress onto an unfinished edition, and
 * never snaps back a newer seek/progress on [resolved] to a stale higher value from another
 * edition.
 */
internal fun computeDirectionalCarryOverProgress(
    resolved: InboxEntry,
    entries: List<InboxEntry>,
    links: List<RebroadcastLinkEntity>,
    rawStatesById: Map<String, EntryStateEntity>? = null,
): Double {
    val ownRaw =
        if (rawStatesById != null) {
            rawStatesById[resolved.id]?.progress ?: 0.0
        } else {
            resolved.readProgress
        }
    val ownClamped = if (ownRaw.isFinite()) ownRaw.coerceIn(0.0, 1.0) else 0.0
    if (ownClamped >= 1.0) return ownClamped
    val entryById = entries.associateBy { it.id }
    val reachableIds = collectUnUpdatedPeerIds(resolved.id, links)
    val ownTsRaw =
        if (rawStatesById != null) {
            rawStatesById[resolved.id]?.interactionUpdatedAt
        } else {
            resolved.interactionUpdatedAt
        }
    val initialBest =
        if (ownClamped > 0.0) {
            ProgressCandidate(
                ts = ownTsRaw?.let(::parseIsoInstant),
                progress = ownClamped,
                id = resolved.id,
            )
        } else {
            null
        }
    return selectLatestPartialPeerProgress(
        resolvedId = resolved.id,
        reachableIds = reachableIds,
        entryById = entryById,
        rawStatesById = rawStatesById,
        initialBest = initialBest,
    )
}

private data class ProgressCandidate(
    val ts: Instant?,
    val progress: Double,
    val id: String,
)

private fun selectLatestPartialPeerProgress(
    resolvedId: String,
    reachableIds: Set<String>,
    entryById: Map<String, InboxEntry>,
    rawStatesById: Map<String, EntryStateEntity>?,
    initialBest: ProgressCandidate?,
): Double {
    var best = initialBest
    val peers = reachableIds.asSequence().filter { it != resolvedId }.mapNotNull { entryById[it] }
    for (ed in peers) {
        val p =
            if (rawStatesById != null) rawStatesById[ed.id]?.progress ?: 0.0 else ed.readProgress
        if (p.isFinite() && p > 0.0 && p < 1.0) {
            val tsRaw =
                if (rawStatesById != null) {
                    rawStatesById[ed.id]?.interactionUpdatedAt
                } else {
                    ed.interactionUpdatedAt
                }
            val cand = ProgressCandidate(tsRaw?.let(::parseIsoInstant), p, ed.id)
            if (isRebroadcastProgressBetter(cand, best)) {
                best = cand
            }
        }
    }
    return best?.progress ?: 0.0
}

private fun collectUnUpdatedPeerIds(
    seedId: String,
    links: List<RebroadcastLinkEntity>,
): Set<String> {
    val adj = HashMap<String, MutableList<String>>()
    for (link in links) {
        if (!link.hasUpdates) {
            adj.getOrPut(link.originalEntryId) { ArrayList() }.add(link.rebroadcastEntryId)
            adj.getOrPut(link.rebroadcastEntryId) { ArrayList() }.add(link.originalEntryId)
        }
    }
    val visited = LinkedHashSet<String>()
    val queue = ArrayDeque<String>()
    visited.add(seedId)
    queue.add(seedId)
    while (queue.isNotEmpty()) {
        val cur = queue.removeFirst()
        for (next in adj[cur].orEmpty()) {
            if (visited.add(next)) queue.add(next)
        }
    }
    return visited
}

private fun isRebroadcastProgressBetter(
    cand: ProgressCandidate,
    best: ProgressCandidate?,
): Boolean {
    if (best == null) return true
    val newerTs =
        when {
            cand.ts == null -> false
            best.ts == null -> true
            else -> cand.ts.isAfter(best.ts)
        }
    if (newerTs) return true
    if (cand.ts != best.ts) return false
    return cand.progress > best.progress + REBROADCAST_PROGRESS_EPSILON ||
        kotlin.math.abs(cand.progress - best.progress) <= REBROADCAST_PROGRESS_EPSILON &&
            cand.id < best.id
}

private fun applyRebroadcastProgress(
    resolved: InboxEntry,
    carryProgress: Double,
): InboxEntry =
    if (carryProgress > 0.0 && carryProgress != resolved.readProgress) {
        resolved.copy(readProgress = carryProgress)
    } else {
        resolved
    }

private suspend fun loadFullInboxEntryForRebroadcast(dao: RocheDao, entryId: String): InboxEntry? {
    val row = dao.getItemById(entryId) ?: return null
    return toInboxEntry(row, dao.getTagNamesForItem(row.id))
}
