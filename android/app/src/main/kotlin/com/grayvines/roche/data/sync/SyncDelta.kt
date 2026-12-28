package com.grayvines.roche.data.sync

import com.grayvines.roche.core.PROTECTED_SYSTEM_COLLECTION_IDS
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemStateEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryLinkEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedLinkEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.LocalSyncFlagEntity
import com.grayvines.roche.data.local.RebroadcastCueEntity
import com.grayvines.roche.data.local.RebroadcastLinkEntity
import com.grayvines.roche.data.local.SyncDao
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import java.util.Locale

internal const val FLAG_POLL_ONLY_DIRTY_SOURCES = "poll_only_dirty_sources"
private const val POLL_ONLY_FLAG_SEP = '\t'

private const val KEY_SEP = "\u0000"
private const val PREFIX_COLLECTION = "col:"
private const val PREFIX_FEED = "feed:"
private const val PREFIX_BOARD = "board:"
private const val PREFIX_GENERATOR = "cg:"
private const val PREFIX_LOG = "log:"
private const val PREFIX_COMPARISON = "cmp:"
private const val PREFIX_BOARD_STATE = "bis:"
private const val PREFIX_FEED_LINK = "fl:"
private const val PREFIX_ENTRY_LINK = "el:"
private const val PREFIX_REBROADCAST_LINK = "rl:"
private const val PREFIX_REBROADCAST_CUE = "rc:"
private const val PREFIX_DELETION = "del:"
private const val PREFIX_MERGE = "merge:"
private const val PREFIX_PRUNED = "prune:"

/**
 * Per-sync-run delta counts exchanged with the server (distinct from total local database size).
 *
 * [entryCount] is the count of distinct live content entries (articles, episodes, videos, papers,
 * catalog works) uploaded or actually applied into Room during this sync run. [otherUpdateCount]
 * counts non-entry user changes (deletions, diary logs, rankings, lists/tags, standalone
 * memberships, links, merges, board state updates, and non-telemetry feed/board updates), excluding
 * routine poll-timestamp heartbeats, suppressed tombstoned records, and unchanged rows.
 */
data class SyncDelta(
    val entryCount: Int = 0,
    val otherUpdateCount: Int = 0,
) {
    val hasChanges: Boolean
        get() = entryCount > 0 || otherUpdateCount > 0

    val reportedCount: Int
        get() = if (entryCount > 0) entryCount else otherUpdateCount

    companion object {
        val Empty = SyncDelta()
    }
}

/**
 * Per-transaction collector populated inside `reconcilePeerSyncInTx` with canonical IDs/keys of
 * rows that actually changed in Room. Merged into [SyncDeltaAccumulator] only after the transaction
 * commits.
 */
internal class SyncPullAppliedChanges {
    val entryIds: MutableSet<String> = HashSet()
    val otherKeys: MutableSet<String> = HashSet()
    val memberships: MutableSet<Pair<String, String>> = HashSet()

    fun recordEntry(entryId: String) {
        val clean = entryId.trim()
        if (clean.isNotEmpty()) {
            entryIds.add(clean)
        }
    }

    fun recordFeed(feedId: String) {
        val clean = feedId.trim()
        if (clean.isNotEmpty()) {
            otherKeys.add("$PREFIX_FEED$clean")
        }
    }

    fun recordCollection(collectionId: String) {
        val clean = collectionId.trim()
        if (clean.isNotEmpty()) {
            otherKeys.add("$PREFIX_COLLECTION$clean")
        }
    }

    fun recordMembership(collectionId: String, entryId: String) {
        val col = collectionId.trim()
        val entry = entryId.trim()
        if (col.isNotEmpty() && entry.isNotEmpty() && entry !in entryIds) {
            memberships.add(col to entry)
        }
    }

    fun recordGenerator(collectionId: String) {
        val clean = collectionId.trim()
        if (clean.isNotEmpty()) {
            otherKeys.add("$PREFIX_GENERATOR$clean")
        }
    }

    fun recordLog(logId: String) {
        val clean = logId.trim()
        if (clean.isNotEmpty()) {
            otherKeys.add("$PREFIX_LOG$clean")
        }
    }

    fun recordComparison(comparisonId: String) {
        val clean = comparisonId.trim()
        if (clean.isNotEmpty()) {
            otherKeys.add("$PREFIX_COMPARISON$clean")
        }
    }

    fun recordBoard(boardId: String) {
        val clean = boardId.trim()
        if (clean.isNotEmpty()) {
            otherKeys.add("$PREFIX_BOARD$clean")
        }
    }

    fun recordBoardItemState(boardId: String, externalId: String) {
        val board = boardId.trim()
        val ext = externalId.trim()
        if (board.isNotEmpty() && ext.isNotEmpty()) {
            otherKeys.add("$PREFIX_BOARD_STATE$board$KEY_SEP$ext")
        }
    }

    fun recordFeedLink(feedAId: String, feedBId: String) {
        otherKeys.add("$PREFIX_FEED_LINK${canonicalOrderedPairKey(feedAId, feedBId)}")
    }

    fun recordEntryLink(entryAId: String, entryBId: String) {
        otherKeys.add("$PREFIX_ENTRY_LINK${canonicalOrderedPairKey(entryAId, entryBId)}")
    }

    fun recordRebroadcastLink(originalEntryId: String, rebroadcastEntryId: String) {
        val orig = originalEntryId.trim()
        val reb = rebroadcastEntryId.trim()
        if (orig.isNotEmpty() && reb.isNotEmpty()) {
            otherKeys.add("$PREFIX_REBROADCAST_LINK$orig$KEY_SEP$reb")
        }
    }

    fun recordRebroadcastCue(entryId: String) {
        val clean = entryId.trim()
        if (clean.isNotEmpty()) {
            otherKeys.add("$PREFIX_REBROADCAST_CUE$clean")
        }
    }

    fun recordMerge(duplicateEntryId: String, canonicalEntryId: String) {
        val dup = duplicateEntryId.trim()
        val canon = canonicalEntryId.trim()
        if (dup.isNotEmpty() && canon.isNotEmpty()) {
            otherKeys.add("$PREFIX_MERGE$dup$KEY_SEP$canon")
        }
    }

    fun recordDeletion(entityType: String, key: String) {
        val normType = entityType.trim().lowercase(Locale.ROOT)
        val cleanKey = key.trim()
        if (normType.isNotEmpty() && cleanKey.isNotEmpty()) {
            otherKeys.add("$PREFIX_DELETION$normType$KEY_SEP$cleanKey")
        }
    }
}

internal class SyncDeltaAccumulator {
    private val entryIds = HashSet<String>()
    private val otherKeys = HashSet<String>()
    private val standaloneMemberships = HashSet<Pair<String, String>>()

    @Synchronized
    fun recordAcceptedUpload(tracked: TrackedOutgoingSyncBatch) {
        val req = tracked.request
        val isInitial = tracked.isInitialFullSync
        recordUploadedEntries(tracked, req, isInitial)
        recordUploadedBoards(tracked, req, isInitial)
        recordUploadedMemberships(tracked, req, isInitial)
        recordUploadedGraphAndLinks(tracked, req, isInitial)
    }

    @Synchronized
    fun mergeAppliedPull(applied: SyncPullAppliedChanges) {
        entryIds.addAll(applied.entryIds)
        otherKeys.addAll(applied.otherKeys)
        for (pair in applied.memberships) {
            if (pair.second !in entryIds) {
                standaloneMemberships.add(pair)
            }
        }
    }

    @Synchronized
    fun recordPrunedMemberships(prunedPairs: Collection<Pair<String, String>>) {
        for ((colId, entryId) in prunedPairs) {
            val col = colId.trim()
            val entry = entryId.trim()
            if (col.isNotEmpty() && entry.isNotEmpty()) {
                otherKeys.add("$PREFIX_PRUNED$col$KEY_SEP$entry")
            }
        }
    }

    @Synchronized
    fun snapshot(): SyncDelta {
        var extraMemberships = 0
        for ((_, entryId) in standaloneMemberships) {
            if (entryId !in entryIds) {
                extraMemberships += 1
            }
        }
        return SyncDelta(
            entryCount = entryIds.size,
            otherUpdateCount = safeAddInt(otherKeys.size, extraMemberships),
        )
    }

    private fun recordUploadedEntries(
        tracked: TrackedOutgoingSyncBatch,
        req: PeerSyncRequestDto,
        isInitial: Boolean,
    ) {
        for (entry in req.entries) {
            val id = entry.id.trim()
            val mergedInto = entry.mergedIntoId?.trim().orEmpty()
            if (mergedInto.isNotEmpty()) {
                if (!isInitial && id.isNotEmpty() && id in tracked.sentEntryHlcById) {
                    otherKeys.add("$PREFIX_MERGE$id$KEY_SEP$mergedInto")
                }
                continue
            }
            when {
                entry.feedSource != null -> recordUploadedFeed(id, tracked, isInitial)
                entry.collectionSpec != null ->
                    recordUploadedCollection(id, entry.title, tracked, isInitial)
                else -> recordUploadedContentEntry(id, entry, tracked, isInitial)
            }
        }
    }

    private fun recordUploadedFeed(
        id: String,
        tracked: TrackedOutgoingSyncBatch,
        isInitial: Boolean,
    ) {
        val isDirtyFeed = id in tracked.sentFeedSourceVersionById || id in tracked.sentEntryHlcById
        val include = isInitial || isDirtyFeed && id !in tracked.telemetryOnlySourceIds
        if (include && id.isNotEmpty()) {
            otherKeys.add("$PREFIX_FEED$id")
        }
    }

    private fun recordUploadedCollection(
        id: String,
        title: String,
        tracked: TrackedOutgoingSyncBatch,
        isInitial: Boolean,
    ) {
        val include =
            id !in PROTECTED_SYSTEM_COLLECTION_IDS && (isInitial || id in tracked.sentEntryHlcById)
        if (include) {
            val key = id.ifEmpty { title.trim() }
            if (key.isNotEmpty()) otherKeys.add("$PREFIX_COLLECTION$key")
        }
    }

    private fun recordUploadedContentEntry(
        id: String,
        entry: com.grayvines.roche.data.remote.SyncEntryRecordDto,
        tracked: TrackedOutgoingSyncBatch,
        isInitial: Boolean,
    ) {
        val include = isInitial || id in tracked.sentEntryHlcById || id in tracked.sentStateHlcById
        if (include) {
            val key = id.ifEmpty {
                "${entry.kind}$KEY_SEP${entry.url.orEmpty()}$KEY_SEP${entry.title}"
            }
            entryIds.add(key)
        }
    }

    private fun recordUploadedBoards(
        tracked: TrackedOutgoingSyncBatch,
        req: PeerSyncRequestDto,
        isInitial: Boolean,
    ) {
        for (board in req.boards) {
            val id = board.id.trim()
            val hasSnapshot =
                board.snapshotItems != null && (isInitial || id in tracked.sentBoardSnapshotHlcById)
            val hasConfigChange =
                isInitial ||
                    id in tracked.sentBoardVersionById && id !in tracked.telemetryOnlySourceIds
            if (hasSnapshot || hasConfigChange) {
                val key = id.ifEmpty { "${board.adapterType}$KEY_SEP${board.sourceKey}" }
                otherKeys.add("$PREFIX_BOARD$key")
            }
        }
    }

    private fun recordUploadedMemberships(
        tracked: TrackedOutgoingSyncBatch,
        req: PeerSyncRequestDto,
        isInitial: Boolean,
    ) {
        if (isInitial) {
            for (row in req.collectionEntries) {
                addStandaloneUploadMembership(row.collectionId, row.entryId)
            }
        } else {
            for ((colId, entryId) in tracked.sentMembershipHlcByKey.keys) {
                addStandaloneUploadMembership(colId, entryId)
            }
        }
    }

    private fun addStandaloneUploadMembership(rawColId: String, rawEntryId: String) {
        val col = rawColId.trim()
        val entry = rawEntryId.trim()
        if (col.isNotEmpty() && entry.isNotEmpty() && entry !in entryIds) {
            standaloneMemberships.add(col to entry)
        }
    }

    private fun recordUploadedGraphAndLinks(
        tracked: TrackedOutgoingSyncBatch,
        req: PeerSyncRequestDto,
        isInitial: Boolean,
    ) {
        if (isInitial) {
            recordInitialPrimaryGraph(req)
            recordInitialLinksAndTombstones(req)
        } else {
            recordDirtyPrimaryGraph(tracked)
            recordDirtyLinksAndTombstones(tracked)
        }
    }

    private fun recordInitialPrimaryGraph(req: PeerSyncRequestDto) {
        for (row in req.collectionGenerators) {
            otherKeys.add("$PREFIX_GENERATOR${row.collectionId.trim()}")
        }
        for (row in req.consumptionLog) {
            val key =
                row.id.trim().ifEmpty { "${row.entryId}$KEY_SEP${row.ts}$KEY_SEP${row.status}" }
            otherKeys.add("$PREFIX_LOG$key")
        }
        for (row in req.comparisons) {
            val key = row.id.trim().ifEmpty { row.ts }
            otherKeys.add("$PREFIX_COMPARISON$key")
        }
        for (row in req.boardItemStates) {
            otherKeys.add(
                "$PREFIX_BOARD_STATE${row.boardId.trim()}$KEY_SEP${row.externalId.trim()}"
            )
        }
    }

    private fun recordDirtyPrimaryGraph(tracked: TrackedOutgoingSyncBatch) {
        for (colId in tracked.sentGeneratorHlcById.keys) {
            otherKeys.add("$PREFIX_GENERATOR${colId.trim()}")
        }
        for (logId in tracked.sentLogHlcById.keys) {
            otherKeys.add("$PREFIX_LOG${logId.trim()}")
        }
        for (compId in tracked.sentComparisonHlcById.keys) {
            otherKeys.add("$PREFIX_COMPARISON${compId.trim()}")
        }
        for ((boardId, extId) in tracked.sentBoardItemStateHlcByKey.keys) {
            otherKeys.add("$PREFIX_BOARD_STATE${boardId.trim()}$KEY_SEP${extId.trim()}")
        }
    }

    private fun recordInitialLinksAndTombstones(req: PeerSyncRequestDto) {
        for (row in req.feedLinks) {
            otherKeys.add("$PREFIX_FEED_LINK${canonicalOrderedPairKey(row.feedAId, row.feedBId)}")
        }
        for (row in req.entryLinks) {
            otherKeys.add(
                "$PREFIX_ENTRY_LINK${canonicalOrderedPairKey(row.entryAId, row.entryBId)}"
            )
        }
        for (row in req.rebroadcastLinks) {
            otherKeys.add(
                "$PREFIX_REBROADCAST_LINK${row.originalEntryId.trim()}$KEY_SEP${row.rebroadcastEntryId.trim()}"
            )
        }
        for (row in req.rebroadcastCues) {
            otherKeys.add("$PREFIX_REBROADCAST_CUE${row.entryId.trim()}")
        }
        for (row in req.tombstones) {
            addDeletionKey(row.entityType, row.naturalKey)
        }
    }

    private fun recordDirtyLinksAndTombstones(tracked: TrackedOutgoingSyncBatch) {
        for ((a, b) in tracked.sentFeedLinkHlcByKey.keys) {
            otherKeys.add("$PREFIX_FEED_LINK${canonicalOrderedPairKey(a, b)}")
        }
        for ((a, b) in tracked.sentEntryLinkHlcByKey.keys) {
            otherKeys.add("$PREFIX_ENTRY_LINK${canonicalOrderedPairKey(a, b)}")
        }
        for ((orig, reb) in tracked.sentRebroadcastLinkHlcByKey.keys) {
            otherKeys.add("$PREFIX_REBROADCAST_LINK${orig.trim()}$KEY_SEP${reb.trim()}")
        }
        for (entryId in tracked.sentRebroadcastCueHlcById.keys) {
            otherKeys.add("$PREFIX_REBROADCAST_CUE${entryId.trim()}")
        }
        for ((entityType, natKey) in tracked.sentTombstoneHlcByKey.keys) {
            addDeletionKey(entityType, natKey)
        }
    }

    private fun addDeletionKey(entityType: String, naturalKey: String) {
        val normType = entityType.trim().lowercase(Locale.ROOT)
        val cleanKey = naturalKey.trim()
        if (normType.isNotEmpty() && cleanKey.isNotEmpty()) {
            otherKeys.add("$PREFIX_DELETION$normType$KEY_SEP$cleanKey")
        }
    }
}

internal fun canonicalOrderedPairKey(first: String, second: String): String {
    val a = first.trim()
    val b = second.trim()
    return if (a <= b) "$a$KEY_SEP$b" else "$b$KEY_SEP$a"
}

internal fun isUserVisibleWorkEntryChange(
    existingEntry: EntryEntity?,
    mergedEntry: EntryEntity,
): Boolean {
    if (existingEntry == null) return true
    val withoutSyncMeta =
        mergedEntry.copy(
            updatedAt = existingEntry.updatedAt,
            hlc = existingEntry.hlc,
            isLocalDirty = existingEntry.isLocalDirty,
        )
    return withoutSyncMeta != existingEntry
}

internal fun isUserVisibleEntryStateChange(
    existingState: EntryStateEntity?,
    mergedState: EntryStateEntity,
): Boolean {
    if (existingState == null) return true
    val withoutSyncMeta =
        mergedState.copy(
            interactionUpdatedAt = existingState.interactionUpdatedAt,
            updatedAt = existingState.updatedAt,
            hlc = existingState.hlc,
            isLocalDirty = existingState.isLocalDirty,
            sortTs = existingState.sortTs,
        )
    return withoutSyncMeta != existingState
}

internal fun isUserVisibleCollectionChange(
    existingEntry: EntryEntity?,
    mergedEntry: EntryEntity,
    existingSpec: CollectionSpecEntity?,
    mergedSpec: CollectionSpecEntity?,
): Boolean {
    if (existingEntry == null || mergedSpec != existingSpec) return true
    return isUserVisibleWorkEntryChange(existingEntry, mergedEntry)
}

internal fun isUserVisibleFeedChange(
    existingEntry: EntryEntity?,
    alignedEntry: EntryEntity,
    existingFeed: FeedSourceEntity?,
    mergedFeed: FeedSourceEntity,
): Boolean {
    if (existingFeed == null || existingEntry == null) return true
    val entryMetadataChanged =
        alignedEntry.title != existingEntry.title ||
            alignedEntry.url != existingEntry.url ||
            alignedEntry.summary != existingEntry.summary ||
            alignedEntry.thumbnailUrl != existingEntry.thumbnailUrl ||
            alignedEntry.kind != existingEntry.kind
    if (entryMetadataChanged) return true
    val feedWithoutTelemetry =
        mergedFeed.copy(
            lastPolledAt = existingFeed.lastPolledAt,
            lastPolledBy = existingFeed.lastPolledBy,
            lastError = existingFeed.lastError,
            lastErrorBy = existingFeed.lastErrorBy,
            consecutiveFailures = existingFeed.consecutiveFailures,
            hlc = existingFeed.hlc,
            isLocalDirty = existingFeed.isLocalDirty,
        )
    return feedWithoutTelemetry != existingFeed
}

internal fun isUserVisibleBoardChange(
    existingBoard: BoardEntity?,
    mergedBoard: BoardEntity,
    snapshotReplaced: Boolean,
): Boolean {
    if (existingBoard == null || snapshotReplaced) return true
    val boardWithoutTelemetry =
        mergedBoard.copy(
            lastPolledAt = existingBoard.lastPolledAt,
            lastPolledBy = existingBoard.lastPolledBy,
            lastError = existingBoard.lastError,
            lastErrorBy = existingBoard.lastErrorBy,
            consecutiveFailures = existingBoard.consecutiveFailures,
            snapshotFetchedAt = existingBoard.snapshotFetchedAt,
            snapshotHlc = existingBoard.snapshotHlc,
            updatedAt = existingBoard.updatedAt,
            hlc = existingBoard.hlc,
            isLocalDirty = existingBoard.isLocalDirty,
            isSnapshotDirty = existingBoard.isSnapshotDirty,
        )
    return boardWithoutTelemetry != existingBoard
}

internal fun isUserVisibleBoardItemStateChange(
    existingState: BoardItemStateEntity?,
    mergedState: BoardItemStateEntity,
): Boolean {
    if (existingState == null) return true
    val withoutTelemetry =
        mergedState.copy(
            lastSeenInSnapshotAt = existingState.lastSeenInSnapshotAt,
            updatedAt = existingState.updatedAt,
            hlc = existingState.hlc,
            isLocalDirty = existingState.isLocalDirty,
        )
    return withoutTelemetry != existingState
}

internal fun isUserVisibleConsumptionLogChange(
    existingLog: ConsumptionLogEntity?,
    mergedLog: ConsumptionLogEntity,
): Boolean {
    if (existingLog == null) return true
    val withoutSyncMeta =
        mergedLog.copy(
            hlc = existingLog.hlc,
            isLocalDirty = existingLog.isLocalDirty,
        )
    return withoutSyncMeta != existingLog
}

internal fun isUserVisibleGeneratorChange(
    existingGen: CollectionGeneratorEntity?,
    mergedGen: CollectionGeneratorEntity,
): Boolean {
    if (existingGen == null) return true
    val withoutSyncMeta =
        mergedGen.copy(
            updatedAt = existingGen.updatedAt,
            hlc = existingGen.hlc,
            isLocalDirty = existingGen.isLocalDirty,
        )
    return withoutSyncMeta != existingGen
}

internal fun isUserVisibleMembershipChange(
    existing: CollectionEntryEntity?,
    merged: CollectionEntryEntity,
): Boolean {
    if (existing == null) return true
    val withoutSyncMeta =
        merged.copy(
            hlc = existing.hlc,
            isLocalDirty = existing.isLocalDirty,
        )
    return withoutSyncMeta != existing
}

internal fun isUserVisibleFeedLinkChange(
    existing: FeedLinkEntity?,
    merged: FeedLinkEntity,
): Boolean {
    if (existing == null) return true
    val withoutSyncMeta =
        merged.copy(
            updatedAt = existing.updatedAt,
            hlc = existing.hlc,
            isLocalDirty = existing.isLocalDirty,
        )
    return withoutSyncMeta != existing
}

internal fun isUserVisibleEntryLinkChange(
    existing: EntryLinkEntity?,
    merged: EntryLinkEntity,
): Boolean {
    if (existing == null) return true
    val withoutSyncMeta =
        merged.copy(
            updatedAt = existing.updatedAt,
            hlc = existing.hlc,
            isLocalDirty = existing.isLocalDirty,
        )
    return withoutSyncMeta != existing
}

internal fun isUserVisibleRebroadcastLinkChange(
    existing: RebroadcastLinkEntity?,
    merged: RebroadcastLinkEntity,
): Boolean {
    if (existing == null) return true
    val withoutSyncMeta =
        merged.copy(
            updatedAt = existing.updatedAt,
            hlc = existing.hlc,
            isLocalDirty = existing.isLocalDirty,
        )
    return withoutSyncMeta != existing
}

internal fun isUserVisibleRebroadcastCueChange(
    existing: RebroadcastCueEntity?,
    merged: RebroadcastCueEntity,
): Boolean {
    if (existing == null) return true
    val withoutSyncMeta =
        merged.copy(
            updatedAt = existing.updatedAt,
            hlc = existing.hlc,
            isLocalDirty = existing.isLocalDirty,
        )
    return withoutSyncMeta != existing
}

internal suspend fun loadPollOnlyDirtySources(dao: SyncDao): Map<String, String> {
    val raw = dao.getLocalSyncFlag(FLAG_POLL_ONLY_DIRTY_SOURCES) ?: return emptyMap()
    val result = LinkedHashMap<String, String>()
    for (line in raw.lineSequence()) {
        val sep = line.indexOf(POLL_ONLY_FLAG_SEP)
        if (sep > 0 && sep + 1 < line.length) {
            val id = line.substring(0, sep)
            val hlc = line.substring(sep + 1)
            if (id.isNotEmpty() && hlc.isNotEmpty()) {
                result[id] = hlc
            }
        }
    }
    return result
}

internal suspend fun recordPollOnlyDirtySourceInTx(
    dao: SyncDao,
    sourceId: String,
    hlc: String,
) {
    val cleanId = sourceId.trim()
    val cleanHlc = hlc.trim()
    val valid =
        cleanId.isNotEmpty() &&
            cleanHlc.isNotEmpty() &&
            POLL_ONLY_FLAG_SEP !in cleanId &&
            '\n' !in cleanId &&
            POLL_ONLY_FLAG_SEP !in cleanHlc &&
            '\n' !in cleanHlc
    if (!valid) return
    val current = LinkedHashMap(loadPollOnlyDirtySources(dao))
    if (current[cleanId] == cleanHlc) return
    current[cleanId] = cleanHlc
    savePollOnlyDirtySourcesInTx(dao, current)
}

internal suspend fun clearPollOnlyDirtySourcesInTx(
    dao: SyncDao,
    clearedIds: Set<String>,
) {
    if (clearedIds.isEmpty()) return
    val current = LinkedHashMap(loadPollOnlyDirtySources(dao))
    if (current.isEmpty()) return
    var changed = false
    for (id in clearedIds) {
        if (current.remove(id) != null) {
            changed = true
        }
    }
    if (!changed) return
    savePollOnlyDirtySourcesInTx(dao, current)
}

private suspend fun savePollOnlyDirtySourcesInTx(
    dao: SyncDao,
    map: Map<String, String>,
) {
    if (map.isEmpty()) {
        dao.deleteLocalSyncFlag(FLAG_POLL_ONLY_DIRTY_SOURCES)
    } else {
        val encoded = map.entries.joinToString("\n") { (id, hlc) -> "$id$POLL_ONLY_FLAG_SEP$hlc" }
        dao.upsertLocalSyncFlag(LocalSyncFlagEntity(FLAG_POLL_ONLY_DIRTY_SOURCES, encoded))
    }
}
