package com.grayvines.roche.data.sync

import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.core.normalizeConsecutiveFailures
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.resolveOrSynthesizeHlc
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TombstoneEntity
import java.util.Locale
import uniffi.roche_core_ffi.FfiPollTelemetrySnapshot
import uniffi.roche_core_ffi.crdtResolveMergedPollTelemetry
import uniffi.roche_core_ffi.crdtTombstoneBeatsRecord

private const val KNOWN_ID_BIND_CHUNK_SIZE = 450
private const val MAX_MERGE_REDIRECT_HOPS = 16

/**
 * Per-transaction shared cache and helper context for incoming peer-sync reconciliation.
 *
 * Loads tombstones, feed sources, and collection specs at most once across tombstones, entries,
 * graph edges, and boards, keeping all in-memory indexes coherent as rows mutate within the tx.
 */
@Suppress("TooManyFunctions")
internal class SyncTransactionContext(
    val dao: RocheDao,
    val serverNode: String,
    val localPeerId: String,
    val nowIso: String,
    val nowMs: Long,
) {
    private var tombstonesByType: MutableMap<String, MutableMap<String, TombstoneEntity>>? = null
    private var feedsById: MutableMap<String, FeedSourceEntity>? = null
    private var feedIdByCanonUrl: MutableMap<String, String>? = null
    private var specsById: MutableMap<String, CollectionSpecEntity>? = null
    private val verifiedKnownIds = HashSet<String>()
    private val verifiedMissingIds = HashSet<String>()

    fun resolveHlc(rawHlc: String?, fallbackIso: String?): String =
        resolveOrSynthesizeHlc(rawHlc, fallbackIso, nowIso, serverNode, nowMs)

    suspend fun nextLocalHlc(): String = PersistedHlcClock.tickInTx(dao, localPeerId)

    suspend fun tombstonesFor(entityType: String): MutableMap<String, TombstoneEntity> {
        val grouped = ensureTombstonesLoaded()
        return grouped.getOrPut(entityType.lowercase(Locale.ROOT)) { HashMap() }
    }

    suspend fun upsertCleanTombstone(
        entityType: String,
        naturalKey: String,
        deletedAt: String,
        hlc: String,
    ) {
        val map = tombstonesFor(entityType)
        val current = map[naturalKey]
        if (current != null && compareHlc(current.hlc, hlc) > 0) return
        val entity =
            TombstoneEntity(
                entityType = entityType,
                naturalKey = naturalKey,
                deletedAt = deletedAt,
                hlc = hlc,
                isLocalDirty = false,
            )
        dao.upsertTombstone(entity)
        map[naturalKey] = entity
    }

    suspend fun deleteTombstone(entityType: String, naturalKey: String) {
        dao.deleteTombstone(entityType, naturalKey)
        tombstonesByType?.get(entityType.lowercase(Locale.ROOT))?.remove(naturalKey)
    }

    fun registerTombstones(rows: List<TombstoneEntity>) {
        if (rows.isEmpty()) return
        val grouped = tombstonesByType ?: return
        for (tomb in rows) {
            grouped
                .getOrPut(tomb.entityType.lowercase(Locale.ROOT)) { HashMap() }[tomb.naturalKey] =
                tomb
        }
    }

    suspend fun isSuppressedByTombstone(
        entityType: String,
        naturalKey: String,
        incomingHlc: String,
    ): Boolean {
        val tomb = tombstonesFor(entityType)[naturalKey] ?: return false
        if (crdtTombstoneBeatsRecord(tomb.hlc, incomingHlc)) return true
        deleteTombstone(entityType, naturalKey)
        return false
    }

    suspend fun isSuppressedByAnyTombstone(
        entityType: String,
        naturalKeys: Collection<String>,
        incomingHlc: String,
    ): Boolean {
        val map = tombstonesFor(entityType)
        val staleKeys = ArrayList<String>(naturalKeys.size)
        for (key in naturalKeys) {
            val tomb = map[key] ?: continue
            if (crdtTombstoneBeatsRecord(tomb.hlc, incomingHlc)) return true
            staleKeys.add(key)
        }
        for (staleKey in staleKeys) {
            deleteTombstone(entityType, staleKey)
        }
        return false
    }

    suspend fun feedSources(): Collection<FeedSourceEntity> = ensureFeedsLoaded().values

    suspend fun feedSourcesById(): Map<String, FeedSourceEntity> = ensureFeedsLoaded()

    suspend fun feedIdByCanonUrl(): Map<String, String> {
        ensureFeedsLoaded()
        return checkNotNull(feedIdByCanonUrl)
    }

    suspend fun findFeedByKeyOrId(canonKey: String, rawKey: String): FeedSourceEntity? {
        val byId = ensureFeedsLoaded()
        val byCanon = checkNotNull(feedIdByCanonUrl)
        return byId[rawKey] ?: byCanon[canonKey]?.let { byId[it] }
    }

    fun onFeedUpserted(feed: FeedSourceEntity, previousFeedUrl: String? = null) {
        val byId = feedsById ?: return
        val byCanon = checkNotNull(feedIdByCanonUrl)
        byId[feed.collectionId] = feed
        if (previousFeedUrl != null && previousFeedUrl != feed.feedUrl) {
            releaseCanonicalFeedUrl(
                canonicalizeSyncUrl(previousFeedUrl),
                feed.collectionId,
                byId,
                byCanon,
            )
        }
        val newCanon = canonicalizeSyncUrl(feed.feedUrl)
        if (newCanon.isNotEmpty()) {
            byCanon[newCanon] = feed.collectionId
        }
    }

    fun onFeedDeleted(feedId: String, canonKey: String, matchedFeedUrl: String? = null) {
        val byId = feedsById
        val byCanon = feedIdByCanonUrl
        byId?.remove(feedId)
        if (byId != null && byCanon != null) {
            val urlsToCheck =
                listOfNotNull(
                        canonicalizeSyncUrl(canonKey).takeIf { it.isNotEmpty() },
                        matchedFeedUrl?.let(::canonicalizeSyncUrl)?.takeIf { it.isNotEmpty() },
                    )
                    .distinct()
            for (url in urlsToCheck) {
                releaseCanonicalFeedUrl(url, feedId, byId, byCanon)
            }
        }
        specsById?.remove(feedId)
        invalidateKnownEntry(feedId)
    }

    private fun releaseCanonicalFeedUrl(
        oldCanon: String,
        removedFeedId: String,
        byId: Map<String, FeedSourceEntity>,
        byCanon: MutableMap<String, String>,
    ) {
        if (oldCanon.isEmpty() || byCanon[oldCanon] != removedFeedId) return
        val replacement =
            byId.values.firstOrNull { canonicalizeSyncUrl(it.feedUrl) == oldCanon }?.collectionId
        if (replacement != null) {
            byCanon[oldCanon] = replacement
        } else {
            byCanon.remove(oldCanon)
        }
    }

    suspend fun specsById(): Map<String, CollectionSpecEntity> =
        specsById
            ?: dao.getAllCollectionSpecs()
                .associateByTo(HashMap()) { it.collectionId }
                .also { specsById = it }

    fun onSpecUpserted(spec: CollectionSpecEntity) {
        specsById?.set(spec.collectionId, spec)
    }

    fun onSpecDeleted(collectionId: String) {
        specsById?.remove(collectionId)
    }

    suspend fun refreshSpecIfLoaded(collectionId: String) {
        val map = specsById ?: return
        val current = dao.getCollectionSpecById(collectionId)
        if (current != null) {
            map[collectionId] = current
        } else {
            map.remove(collectionId)
        }
    }

    fun onEntryUpserted(entryId: String) {
        verifiedKnownIds.add(entryId)
        verifiedMissingIds.remove(entryId)
    }

    fun invalidateKnownEntry(entryId: String) {
        verifiedKnownIds.remove(entryId)
        verifiedMissingIds.remove(entryId)
    }

    suspend fun followMergedId(entryId: String): String? {
        var current = entryId.trim()
        if (current.isEmpty()) return null
        val visited = HashSet<String>()
        var result: String? = null
        var hops = 0
        while (result == null && hops < MAX_MERGE_REDIRECT_HOPS && visited.add(current)) {
            val row = dao.getEntryById(current) ?: break
            val next = row.mergedIntoId?.trim()?.takeIf { it.isNotEmpty() }
            if (next == null) {
                result = row.id
            } else {
                current = next
                hops++
            }
        }
        return result
    }

    suspend fun resolveRedirectOrSelf(redirects: MergeRedirectIndex, rawId: String): String {
        val clean = rawId.trim()
        if (clean.isEmpty()) return ""
        val remapped = redirects.resolve(clean).ifBlank { clean }
        return followMergedId(remapped) ?: remapped
    }

    suspend fun resolveKnownEntryIds(candidates: Collection<String>): Set<String> {
        val toQuery =
            candidates
                .asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && it !in verifiedKnownIds && it !in verifiedMissingIds }
                .distinct()
                .toList()
        for (chunk in toQuery.chunked(KNOWN_ID_BIND_CHUNK_SIZE)) {
            val found = dao.getExistingEntryIdsIn(chunk).toHashSet()
            verifiedKnownIds.addAll(found)
            for (id in chunk) {
                if (id !in found) verifiedMissingIds.add(id)
            }
        }
        return verifiedKnownIds
    }

    private suspend fun ensureTombstonesLoaded():
        MutableMap<String, MutableMap<String, TombstoneEntity>> {
        val existing = tombstonesByType
        if (existing != null) return existing
        val grouped = HashMap<String, MutableMap<String, TombstoneEntity>>()
        for (tomb in dao.getAllTombstones()) {
            grouped
                .getOrPut(tomb.entityType.lowercase(Locale.ROOT)) { HashMap() }[tomb.naturalKey] =
                tomb
        }
        tombstonesByType = grouped
        return grouped
    }

    private suspend fun ensureFeedsLoaded(): MutableMap<String, FeedSourceEntity> {
        val existing = feedsById
        if (existing != null) return existing
        val allFeeds = dao.getAllFeedSources()
        val byId = HashMap<String, FeedSourceEntity>(allFeeds.size)
        val byCanon = HashMap<String, String>(allFeeds.size)
        for (src in allFeeds) {
            byId[src.collectionId] = src
            val canonUrl = canonicalizeSyncUrl(src.feedUrl)
            if (canonUrl.isNotEmpty()) {
                byCanon.putIfAbsent(canonUrl, src.collectionId)
            }
        }
        feedsById = byId
        feedIdByCanonUrl = byCanon
        return byId
    }
}

internal data class PollTelemetrySnapshot(
    val lastPolledAt: String?,
    val lastPolledBy: String?,
    val lastError: String?,
    val lastErrorBy: String?,
    val consecutiveFailures: Int,
)

internal fun normalizePollTelemetry(
    lastPolledAt: String?,
    lastPolledBy: String?,
    lastError: String?,
    lastErrorBy: String?,
    consecutiveFailures: Int,
): PollTelemetrySnapshot {
    val cleanError = lastError?.trim()?.takeIf { it.isNotEmpty() }
    val cleanErrorBy = cleanError?.let { lastErrorBy?.trim()?.takeIf { s -> s.isNotEmpty() } }
    return PollTelemetrySnapshot(
        lastPolledAt = lastPolledAt?.trim()?.takeIf { it.isNotEmpty() },
        lastPolledBy = lastPolledBy?.trim()?.takeIf { it.isNotEmpty() },
        lastError = cleanError,
        lastErrorBy = cleanErrorBy,
        consecutiveFailures = normalizeConsecutiveFailures(cleanError, consecutiveFailures),
    )
}

internal fun PollTelemetrySnapshot.normalized(): PollTelemetrySnapshot =
    normalizePollTelemetry(
        lastPolledAt = lastPolledAt,
        lastPolledBy = lastPolledBy,
        lastError = lastError,
        lastErrorBy = lastErrorBy,
        consecutiveFailures = consecutiveFailures,
    )

internal fun PollTelemetrySnapshot.toFfiPollTelemetrySnapshot(): FfiPollTelemetrySnapshot =
    FfiPollTelemetrySnapshot(
        lastPolledAt = lastPolledAt,
        lastPolledBy = lastPolledBy,
        lastError = lastError,
        lastErrorBy = lastErrorBy,
        consecutiveFailures = consecutiveFailures,
    )

internal fun FfiPollTelemetrySnapshot.toDomainPollTelemetry(): PollTelemetrySnapshot =
    PollTelemetrySnapshot(
        lastPolledAt = lastPolledAt,
        lastPolledBy = lastPolledBy,
        lastError = lastError,
        lastErrorBy = lastErrorBy,
        consecutiveFailures = consecutiveFailures,
    )

internal fun mergeSameSourcePollTelemetry(
    existing: PollTelemetrySnapshot,
    incoming: PollTelemetrySnapshot,
    configWins: Boolean,
    existingIsActive: Boolean,
    incomingIsActive: Boolean,
    nowMs: Long = System.currentTimeMillis(),
): PollTelemetrySnapshot =
    crdtResolveMergedPollTelemetry(
            existing = existing.toFfiPollTelemetrySnapshot(),
            incoming = incoming.toFfiPollTelemetrySnapshot(),
            nowMs = nowMs,
            configWins = configWins,
            urlChanged = false,
            unarchived = !existingIsActive && incomingIsActive,
        )
        .toDomainPollTelemetry()

internal fun sameOptionalTimestamp(a: String?, b: String?): Boolean {
    val cleanA = a?.trim()?.takeIf { it.isNotEmpty() }
    val cleanB = b?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanA == cleanB) return true
    if (cleanA == null || cleanB == null) return false
    val instA = parseIsoInstant(cleanA)
    val instB = parseIsoInstant(cleanB)
    return instA != null && instB != null && instA == instB
}
