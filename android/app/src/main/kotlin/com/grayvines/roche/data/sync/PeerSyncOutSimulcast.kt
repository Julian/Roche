package com.grayvines.roche.data.sync

import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.data.local.EntryLinkEntity
import com.grayvines.roche.data.local.FeedLinkEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.remote.SyncEntryLinkDto
import com.grayvines.roche.data.remote.SyncFeedLinkDto

private const val MAX_SYNC_FEED_LINKS = 2_000
private const val MAX_SYNC_ENTRY_LINKS = 8_000
private const val COMPOSITE_KEY_SEP = '\u001F'
internal const val FEED_LINK_JSON_EST_BYTES = 192
internal const val ENTRY_LINK_JSON_EST_BYTES = 192

internal fun collectSimulcastLinkRefIds(
    feedLinks: List<FeedLinkEntity>,
    entryLinks: List<EntryLinkEntity>,
): Set<String> = buildSet {
    for (link in feedLinks) {
        add(link.feedAId)
        add(link.feedBId)
        link.staticVideoFeedId?.takeIf(String::isNotBlank)?.let(::add)
    }
    for (link in entryLinks) {
        add(link.entryAId)
        add(link.entryBId)
    }
}

internal data class SimulcastLinkSliceSelection<T>(
    val sent: List<T> = emptyList(),
    val deferredKeys: Set<Pair<String, String>> = emptySet(),
    val skippedDirtyHlcByKey: Map<Pair<String, String>, String> = emptyMap(),
)

internal data class FilteredSimulcastLinks(
    val feedLinks: List<FeedLinkEntity> = emptyList(),
    val entryLinks: List<EntryLinkEntity> = emptyList(),
    val deferredFeedLinkKeys: Set<Pair<String, String>> = emptySet(),
    val deferredEntryLinkKeys: Set<Pair<String, String>> = emptySet(),
)

internal data class LoadedInitialSimulcastLinks(
    val feedLinks: List<FeedLinkEntity>,
    val entryLinks: List<EntryLinkEntity>,
    val overflow: UnloadedInitialOverflow,
)

internal suspend fun loadInitialSimulcastLinksForSnapshot(
    dao: RocheDao,
    loadedEntryIds: Set<String>,
    baseOverflow: UnloadedInitialOverflow,
): LoadedInitialSimulcastLinks {
    val feedPart =
        partitionInitialFeedLinks(
            allFeedLinks = dao.getAllFeedLinks(),
            loadedEntryIds = loadedEntryIds,
            unloadedSyncableEntryIds = baseOverflow.entryIds,
        )
    val entryPart =
        partitionInitialEntryLinks(
            allEntryLinks = dao.getAllEntryLinks(),
            loadedEntryIds = loadedEntryIds,
            unloadedSyncableEntryIds = baseOverflow.entryIds,
        )
    return LoadedInitialSimulcastLinks(
        feedLinks = feedPart.loaded,
        entryLinks = entryPart.loaded,
        overflow =
            baseOverflow.copy(
                feedLinkKeys = feedPart.deferredKeys,
                entryLinkKeys = entryPart.deferredKeys,
            ),
    )
}

internal data class InitialSimulcastLinksPartition<T>(
    val loaded: List<T> = emptyList(),
    val deferredKeys: Set<Pair<String, String>> = emptySet(),
)

/**
 * Partitions all local `feed_links` during initial full sync so only links whose both endpoints are
 * loaded into `snap.entries` are eligible for the current page, while remaining links referencing
 * syncable unloaded feeds are deferred instead of leaking unvalidated endpoints.
 */
internal fun partitionInitialFeedLinks(
    allFeedLinks: List<FeedLinkEntity>,
    loadedEntryIds: Set<String>,
    unloadedSyncableEntryIds: Set<String>,
): InitialSimulcastLinksPartition<FeedLinkEntity> =
    partitionInitialLinks(
        links = allFeedLinks,
        firstId = FeedLinkEntity::feedAId,
        secondId = FeedLinkEntity::feedBId,
        loadedEntryIds = loadedEntryIds,
        unloadedSyncableEntryIds = unloadedSyncableEntryIds,
    )

/**
 * Partitions all local `entry_links` during initial full sync so clean links referencing unloaded
 * `localpdf://` or unsynced-feed entries are NEVER emitted (and NEVER deferred), while clean links
 * referencing syncable unloaded entries are deferred until their endpoints are loaded.
 */
internal fun partitionInitialEntryLinks(
    allEntryLinks: List<EntryLinkEntity>,
    loadedEntryIds: Set<String>,
    unloadedSyncableEntryIds: Set<String>,
): InitialSimulcastLinksPartition<EntryLinkEntity> =
    partitionInitialLinks(
        links = allEntryLinks,
        firstId = EntryLinkEntity::entryAId,
        secondId = EntryLinkEntity::entryBId,
        loadedEntryIds = loadedEntryIds,
        unloadedSyncableEntryIds = unloadedSyncableEntryIds,
    )

private fun <T> partitionInitialLinks(
    links: List<T>,
    firstId: (T) -> String,
    secondId: (T) -> String,
    loadedEntryIds: Set<String>,
    unloadedSyncableEntryIds: Set<String>,
): InitialSimulcastLinksPartition<T> {
    if (links.isEmpty()) return InitialSimulcastLinksPartition()
    val loaded = ArrayList<T>(links.size)
    val deferred = LinkedHashSet<Pair<String, String>>()
    for (link in links) {
        val a = firstId(link)
        val b = secondId(link)
        val aLoaded = a in loadedEntryIds
        val bLoaded = b in loadedEntryIds
        if (aLoaded && bLoaded) {
            loaded.add(link)
        } else {
            val aSyncable = aLoaded || a in unloadedSyncableEntryIds
            val bSyncable = bLoaded || b in unloadedSyncableEntryIds
            if (aSyncable && bSyncable) {
                deferred.add(a to b)
            }
        }
    }
    return InitialSimulcastLinksPartition(loaded = loaded, deferredKeys = deferred)
}

internal fun selectOutgoingFeedLinks(
    links: List<FeedLinkEntity>,
    excludedFeedIds: Set<String>,
    isInitial: Boolean,
): SimulcastLinkSliceSelection<FeedLinkEntity> {
    val eligible = ArrayList<FeedLinkEntity>()
    val skippedDirty = LinkedHashMap<Pair<String, String>, String>()
    for (link in links) {
        val key = link.feedAId to link.feedBId
        if (link.feedAId in excludedFeedIds || link.feedBId in excludedFeedIds) {
            if (link.isLocalDirty) skippedDirty[key] = link.hlc
        } else if (isInitial || link.isLocalDirty) {
            eligible.add(link)
        }
    }
    val sorted =
        eligible.sortedWith(
            compareByDescending<FeedLinkEntity> { it.isLocalDirty }
                .thenComparator { a, b -> compareHlc(a.hlc, b.hlc) }
        )
    val sent = sorted.take(MAX_SYNC_FEED_LINKS)
    val deferred =
        sorted.drop(MAX_SYNC_FEED_LINKS).mapTo(LinkedHashSet()) { it.feedAId to it.feedBId }
    return SimulcastLinkSliceSelection(sent, deferred, skippedDirty)
}

internal fun selectOutgoingEntryLinks(
    links: List<EntryLinkEntity>,
    excludedEntryIds: Set<String>,
    isInitial: Boolean,
): SimulcastLinkSliceSelection<EntryLinkEntity> {
    val eligible = ArrayList<EntryLinkEntity>()
    val skippedDirty = LinkedHashMap<Pair<String, String>, String>()
    for (link in links) {
        val key = link.entryAId to link.entryBId
        if (link.entryAId in excludedEntryIds || link.entryBId in excludedEntryIds) {
            if (link.isLocalDirty) skippedDirty[key] = link.hlc
        } else if (isInitial || link.isLocalDirty) {
            eligible.add(link)
        }
    }
    val sorted =
        eligible.sortedWith(
            compareByDescending<EntryLinkEntity> { it.isLocalDirty }
                .thenComparator { a, b -> compareHlc(a.hlc, b.hlc) }
        )
    val sent = sorted.take(MAX_SYNC_ENTRY_LINKS)
    val deferred =
        sorted.drop(MAX_SYNC_ENTRY_LINKS).mapTo(LinkedHashSet()) { it.entryAId to it.entryBId }
    return SimulcastLinkSliceSelection(sent, deferred, skippedDirty)
}

internal fun filterSimulcastLinksByOverflow(
    feedLinks: List<FeedLinkEntity>,
    entryLinks: List<EntryLinkEntity>,
    nonQuarantineOverflowIds: Set<String>,
    quarantineOverflowIds: Set<String>,
): FilteredSimulcastLinks {
    if (nonQuarantineOverflowIds.isEmpty() && quarantineOverflowIds.isEmpty()) {
        return FilteredSimulcastLinks(feedLinks = feedLinks, entryLinks = entryLinks)
    }
    val (keptFeedLinks, deferredFeedKeys) =
        partitionLinksByOverflow(
            links = feedLinks,
            firstId = FeedLinkEntity::feedAId,
            secondId = FeedLinkEntity::feedBId,
            nonQuarantineOverflowIds = nonQuarantineOverflowIds,
            quarantineOverflowIds = quarantineOverflowIds,
        )
    val (keptEntryLinks, deferredEntryKeys) =
        partitionLinksByOverflow(
            links = entryLinks,
            firstId = EntryLinkEntity::entryAId,
            secondId = EntryLinkEntity::entryBId,
            nonQuarantineOverflowIds = nonQuarantineOverflowIds,
            quarantineOverflowIds = quarantineOverflowIds,
        )
    return FilteredSimulcastLinks(
        feedLinks = keptFeedLinks,
        entryLinks = keptEntryLinks,
        deferredFeedLinkKeys = deferredFeedKeys,
        deferredEntryLinkKeys = deferredEntryKeys,
    )
}

private fun <T> partitionLinksByOverflow(
    links: List<T>,
    firstId: (T) -> String,
    secondId: (T) -> String,
    nonQuarantineOverflowIds: Set<String>,
    quarantineOverflowIds: Set<String>,
): Pair<List<T>, LinkedHashSet<Pair<String, String>>> {
    val kept = ArrayList<T>(links.size)
    val deferred = LinkedHashSet<Pair<String, String>>()
    for (link in links) {
        val a = firstId(link)
        val b = secondId(link)
        val blockedByQ = a in quarantineOverflowIds || b in quarantineOverflowIds
        val blockedByOv = a in nonQuarantineOverflowIds || b in nonQuarantineOverflowIds
        if (!blockedByQ && !blockedByOv) {
            kept.add(link)
        } else if (blockedByOv && !blockedByQ) {
            deferred.add(a to b)
        }
    }
    return kept to deferred
}

internal fun toWireFeedLinkDtos(rows: List<FeedLinkEntity>): List<SyncFeedLinkDto> = rows.map {
    SyncFeedLinkDto(
        feedAId = it.feedAId,
        feedBId = it.feedBId,
        status = it.status,
        origin = it.origin,
        staticVideoFeedId = it.staticVideoFeedId,
        createdAt = it.createdAt,
        updatedAt = it.updatedAt,
        hlc = it.hlc,
    )
}

internal fun toWireEntryLinkDtos(rows: List<EntryLinkEntity>): List<SyncEntryLinkDto> = rows.map {
    SyncEntryLinkDto(
        entryAId = it.entryAId,
        entryBId = it.entryBId,
        status = it.status,
        origin = it.origin,
        confidence = it.confidence,
        createdAt = it.createdAt,
        updatedAt = it.updatedAt,
        hlc = it.hlc,
    )
}

internal suspend fun batchClearFeedLinksDirty(
    dao: RocheDao,
    expectedHlcByKey: Map<Pair<String, String>, String>,
) {
    if (expectedHlcByKey.isEmpty()) return
    val keys =
        expectedHlcByKey.entries.map { (pair, hlc) ->
            "${pair.first}$COMPOSITE_KEY_SEP${pair.second}$COMPOSITE_KEY_SEP$hlc"
        }
    for (chunk in keys.chunked(SYNC_BIND_CHUNK_SIZE)) {
        dao.markFeedLinksCleanByCompositeKeys(chunk)
    }
}

internal suspend fun batchClearEntryLinksDirty(
    dao: RocheDao,
    expectedHlcByKey: Map<Pair<String, String>, String>,
) {
    if (expectedHlcByKey.isEmpty()) return
    val keys =
        expectedHlcByKey.entries.map { (pair, hlc) ->
            "${pair.first}$COMPOSITE_KEY_SEP${pair.second}$COMPOSITE_KEY_SEP$hlc"
        }
    for (chunk in keys.chunked(SYNC_BIND_CHUNK_SIZE)) {
        dao.markEntryLinksCleanByCompositeKeys(chunk)
    }
}

internal suspend fun markDeferredSimulcastLinksDirty(
    dao: RocheDao,
    deferredFeedKeys: Set<Pair<String, String>>,
    deferredEntryKeys: Set<Pair<String, String>>,
) {
    if (deferredFeedKeys.isNotEmpty()) {
        val pairKeys = deferredFeedKeys.map { (a, b) -> "$a$COMPOSITE_KEY_SEP$b" }
        for (chunk in pairKeys.chunked(SYNC_BIND_CHUNK_SIZE)) {
            dao.markFeedLinksDirtyByPairKeys(chunk)
        }
    }
    if (deferredEntryKeys.isNotEmpty()) {
        val pairKeys = deferredEntryKeys.map { (a, b) -> "$a$COMPOSITE_KEY_SEP$b" }
        for (chunk in pairKeys.chunked(SYNC_BIND_CHUNK_SIZE)) {
            dao.markEntryLinksDirtyByPairKeys(chunk)
        }
    }
}
