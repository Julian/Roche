package com.grayvines.roche.data.sync

import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.canonicalizeUrlMatchKey
import com.grayvines.roche.core.canonicalizeUrlMatchKeysBatch
import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.core.hasDiscussionsInMetadata
import com.grayvines.roche.core.normalizeConsecutiveFailures
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.resolveOrSynthesizeHlc
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TombstoneEntity
import java.util.Locale
import uniffi.roche_core_ffi.FfiPollTelemetrySnapshot
import uniffi.roche_core_ffi.crdtResolveMergedPollTelemetry
import uniffi.roche_core_ffi.crdtTombstoneBeatsRecord

internal const val SYNC_BIND_CHUNK_SIZE = 450
internal const val MAX_MERGE_REDIRECT_HOPS = 16
private const val SQLITE_IGNORE_ROW_ID = -1L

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
    private val sessionCache: PeerSyncInSessionCache? = null,
    precomputedUrlMatchKeys: Map<String, String?> = emptyMap(),
    precomputedCanonSyncUrls: Map<String, String> = emptyMap(),
    private val bufferTombstoneDeletes: Boolean = false,
) {
    private var tombstonesByType: MutableMap<String, MutableMap<String, TombstoneEntity>>? = null
    private val pendingTombstoneUpserts = LinkedHashMap<Pair<String, String>, TombstoneEntity>()
    private val pendingTombstoneDeletes = LinkedHashMap<String, LinkedHashSet<String>>()
    private var itemTombstoneGeneration: Long = 0L
    private var cachedItemTombstoneIndexGen: Long = -1L
    private var cachedItemTombstoneIndex: ItemTombstoneIndex? = null
    private var feedsById: MutableMap<String, FeedSourceEntity>? = null
    private var feedIdByCanonUrl: MutableMap<String, String>? = null
    private var canonUrlByFeedId: MutableMap<String, String>? = null
    private var specsById: MutableMap<String, CollectionSpecEntity>? = null
    private var liveTagIndex: LiveTagIndex? = null
    private var comparisonOrderingRefs: ComparisonOrderingRefIndex? = null
    private val urlMatchKeyCache = HashMap<String, String?>(precomputedUrlMatchKeys)
    private val canonSyncUrlCache = HashMap<String, String>(precomputedCanonSyncUrls)
    private val verifiedKnownIds = HashSet<String>()
    private val verifiedMissingIds = HashSet<String>()
    private var nullUrlMatchKeyLoaded = false
    private var nullUrlMatchKeyIdsByKey: Map<String, List<String>> = emptyMap()

    fun resolveHlc(rawHlc: String?, fallbackIso: String?): String =
        resolveOrSynthesizeHlc(rawHlc, fallbackIso, nowIso, serverNode, nowMs)

    suspend fun nextLocalHlc(): String = PersistedHlcClock.tickInTx(dao, localPeerId)

    fun canonicalizeSyncUrlCached(raw: String): String =
        if (raw.isEmpty()) "" else canonSyncUrlCache.getOrPut(raw) { canonicalizeSyncUrl(raw) }

    fun hasCachedUrlMatchKey(raw: String): Boolean = urlMatchKeyCache.containsKey(raw)

    fun cacheUrlMatchKeys(entries: Map<String, String?>) {
        urlMatchKeyCache.putAll(entries)
    }

    fun urlMatchKey(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        return if (urlMatchKeyCache.containsKey(raw)) {
            urlMatchKeyCache[raw]
        } else {
            canonicalizeUrlMatchKey(raw).also { urlMatchKeyCache[raw] = it }
        }
    }

    suspend fun itemTombstoneIndex(): ItemTombstoneIndex {
        val cached = cachedItemTombstoneIndex
        if (cached != null && cachedItemTombstoneIndexGen == itemTombstoneGeneration) {
            return cached
        }
        val itemKeys = tombstonesFor(TOMBSTONE_ENTITY_ITEM).keys
        val resolved =
            sessionCache?.getOrBuildItemTombstoneIndex(itemKeys)
                ?: buildItemTombstoneIndexViaFfi(itemKeys)
        cachedItemTombstoneIndex = resolved
        cachedItemTombstoneIndexGen = itemTombstoneGeneration
        return resolved
    }

    suspend fun comparisonOrderingRefIndex(): ComparisonOrderingRefIndex =
        comparisonOrderingRefs
            ?: ComparisonOrderingRefIndex.load(dao).also { comparisonOrderingRefs = it }

    fun invalidateComparisonOrderingRefIndex() {
        comparisonOrderingRefs = null
    }

    private fun onItemTombstonesMutated() {
        itemTombstoneGeneration += 1L
        cachedItemTombstoneIndex = null
        sessionCache?.invalidateItemTombstoneIndex()
    }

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
        val normalizedType = entityType.lowercase(Locale.ROOT)
        val map = tombstonesFor(normalizedType)
        val current = map[naturalKey]
        if (current != null && compareHlc(current.hlc, hlc) > 0) return
        val entity =
            TombstoneEntity(
                entityType = normalizedType,
                naturalKey = naturalKey,
                deletedAt = deletedAt,
                hlc = hlc,
                isLocalDirty = false,
            )
        val cancelledPendingDelete = cancelPendingTombstoneDelete(normalizedType, naturalKey)
        if (current != entity || cancelledPendingDelete) {
            map[naturalKey] = entity
            pendingTombstoneUpserts[normalizedType to naturalKey] = entity
            if (normalizedType == TOMBSTONE_ENTITY_ITEM && current == null) {
                onItemTombstonesMutated()
            }
        }
    }

    suspend fun flushPendingTombstoneDeletes() {
        if (pendingTombstoneDeletes.isEmpty()) return
        val snapshot = pendingTombstoneDeletes.map { (type, keys) -> type to keys.toList() }
        pendingTombstoneDeletes.clear()
        for ((entityType, keys) in snapshot) {
            for (chunk in keys.chunked(SYNC_BIND_CHUNK_SIZE)) {
                dao.deleteTombstonesByTypeAndKeys(entityType, chunk)
            }
        }
    }

    suspend fun flushPendingTombstones() {
        flushPendingTombstoneDeletes()
        if (pendingTombstoneUpserts.isEmpty()) return
        val rows = pendingTombstoneUpserts.values.toList()
        pendingTombstoneUpserts.clear()
        for (chunk in rows.chunked(SYNC_BIND_CHUNK_SIZE)) {
            dao.upsertTombstones(chunk)
        }
    }

    suspend fun deleteTombstone(entityType: String, naturalKey: String) {
        val normalizedType = entityType.lowercase(Locale.ROOT)
        pendingTombstoneUpserts.remove(normalizedType to naturalKey)
        tombstonesByType?.get(normalizedType)?.remove(naturalKey)
        if (bufferTombstoneDeletes) {
            pendingTombstoneDeletes.getOrPut(normalizedType) { LinkedHashSet() }.add(naturalKey)
        } else {
            dao.deleteTombstone(normalizedType, naturalKey)
        }
        if (normalizedType == TOMBSTONE_ENTITY_ITEM) {
            onItemTombstonesMutated()
        }
    }

    fun registerTombstones(rows: List<TombstoneEntity>) {
        if (rows.isEmpty()) return
        val grouped = tombstonesByType
        var mutatedItemTombstones = false
        for (tomb in rows) {
            val normalizedType = tomb.entityType.lowercase(Locale.ROOT)
            cancelPendingTombstoneDelete(normalizedType, tomb.naturalKey)
            if (grouped != null) {
                grouped.getOrPut(normalizedType) { HashMap() }[tomb.naturalKey] = tomb
            }
            if (normalizedType == TOMBSTONE_ENTITY_ITEM) {
                mutatedItemTombstones = true
            }
        }
        if (mutatedItemTombstones) {
            onItemTombstonesMutated()
        }
    }

    private fun cancelPendingTombstoneDelete(normalizedType: String, naturalKey: String): Boolean {
        val keys = pendingTombstoneDeletes[normalizedType] ?: return false
        val removed = keys.remove(naturalKey)
        if (keys.isEmpty()) {
            pendingTombstoneDeletes.remove(normalizedType)
        }
        return removed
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

    suspend fun feedCanonUrlById(): Map<String, String> {
        ensureFeedsLoaded()
        return checkNotNull(canonUrlByFeedId)
    }

    suspend fun findFeedByKeyOrId(canonKey: String, rawKey: String): FeedSourceEntity? {
        val byId = ensureFeedsLoaded()
        val byCanon = checkNotNull(feedIdByCanonUrl)
        return byId[rawKey] ?: byCanon[canonKey]?.let { byId[it] }
    }

    fun onFeedUpserted(feed: FeedSourceEntity, previousFeedUrl: String? = null) {
        val byId = feedsById ?: return
        val byCanon = checkNotNull(feedIdByCanonUrl)
        val canonById = checkNotNull(canonUrlByFeedId)
        byId[feed.collectionId] = feed
        if (previousFeedUrl != null && previousFeedUrl != feed.feedUrl) {
            releaseCanonicalFeedUrl(
                canonicalizeSyncUrlCached(previousFeedUrl),
                feed.collectionId,
                byId,
                byCanon,
            )
        }
        val newCanon = canonicalizeSyncUrlCached(feed.feedUrl)
        canonById[feed.collectionId] = newCanon
        if (newCanon.isNotEmpty()) {
            byCanon[newCanon] = feed.collectionId
        }
    }

    fun onFeedDeleted(feedId: String, canonKey: String, matchedFeedUrl: String? = null) {
        val byId = feedsById
        val byCanon = feedIdByCanonUrl
        byId?.remove(feedId)
        canonUrlByFeedId?.remove(feedId)
        if (byId != null && byCanon != null) {
            val urlsToCheck =
                listOfNotNull(
                        canonicalizeSyncUrlCached(canonKey).takeIf { it.isNotEmpty() },
                        matchedFeedUrl?.let(::canonicalizeSyncUrlCached)?.takeIf {
                            it.isNotEmpty()
                        },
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
            byId.values
                .firstOrNull { canonicalizeSyncUrlCached(it.feedUrl) == oldCanon }
                ?.collectionId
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

    suspend fun findSpecBySlug(lowerSlug: String): CollectionSpecEntity? =
        specsById().values.firstOrNull { it.slug?.lowercase(Locale.ROOT) == lowerSlug }

    suspend fun isLiveTag(id: String): Boolean = ensureLiveTagIndex().isLive(id)

    suspend fun findLiveTagIdBySlug(lowerSlug: String): String? =
        ensureLiveTagIndex().findBySlug(lowerSlug)

    suspend fun findLiveTagIdByTitle(lowerTitle: String): String? =
        ensureLiveTagIndex().findByTitle(lowerTitle)

    fun onTagUpserted(entryId: String, title: String, slug: String?) {
        liveTagIndex?.onTagUpserted(entryId, title, slug)
    }

    fun onSpecUpserted(spec: CollectionSpecEntity) {
        specsById?.set(spec.collectionId, spec)
    }

    fun onSpecDeleted(collectionId: String) {
        specsById?.remove(collectionId)
        liveTagIndex?.onEntryRemoved(collectionId)
        if (comparisonOrderingRefs?.referencesScope(collectionId) == true) {
            invalidateComparisonOrderingRefIndex()
        }
    }

    suspend fun refreshSpecIfLoaded(collectionId: String) {
        val map = specsById ?: return
        val current = dao.getCollectionSpecById(collectionId)
        if (current != null) {
            map[collectionId] = current
        } else {
            map.remove(collectionId)
            liveTagIndex?.onEntryRemoved(collectionId)
        }
    }

    fun onEntryUpserted(entryId: String) {
        verifiedKnownIds.add(entryId)
        verifiedMissingIds.remove(entryId)
    }

    fun invalidateKnownEntry(entryId: String) {
        verifiedKnownIds.remove(entryId)
        verifiedMissingIds.remove(entryId)
        liveTagIndex?.onEntryRemoved(entryId)
        if (comparisonOrderingRefs?.referencesScope(entryId) == true) {
            invalidateComparisonOrderingRefIndex()
        }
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
        for (chunk in toQuery.chunked(SYNC_BIND_CHUNK_SIZE)) {
            val found = dao.getExistingEntryIdsIn(chunk).toHashSet()
            verifiedKnownIds.addAll(found)
            for (id in chunk) {
                if (id !in found) verifiedMissingIds.add(id)
            }
        }
        return verifiedKnownIds
    }

    suspend fun addNullUrlMatchKeyEntries(
        matchKeys: Set<String>,
        out: MutableMap<String, EntryEntity>,
    ) {
        if (matchKeys.isEmpty()) return
        if (!nullUrlMatchKeyLoaded) {
            loadNullUrlMatchKeyIndex(matchKeys, out)
        } else {
            val candidateIds = collectCachedNullUrlMatchKeyIds(matchKeys, out)
            if (candidateIds.isNotEmpty()) {
                addCachedNullUrlMatchKeyEntries(candidateIds, matchKeys, out)
            }
        }
    }

    private suspend fun addCachedNullUrlMatchKeyEntries(
        candidateIds: Set<String>,
        matchKeys: Set<String>,
        out: MutableMap<String, EntryEntity>,
    ) {
        for (chunk in candidateIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
            val entries = dao.getInboxStateEntriesByIds(chunk)
            val resolvedKeys = resolveEntryUrlMatchKeysBatch(entries)
            for (idx in entries.indices) {
                val key = resolvedKeys[idx]
                if (key != null && key in matchKeys) {
                    out.putIfAbsent(entries[idx].id, entries[idx])
                }
            }
        }
    }

    private suspend fun loadNullUrlMatchKeyIndex(
        matchKeys: Set<String>,
        out: MutableMap<String, EntryEntity>,
    ) {
        val rows = dao.getInboxStateEntriesWithNullUrlMatchKey()
        val resolvedKeys = resolveEntryUrlMatchKeysBatch(rows)
        val byKey = HashMap<String, ArrayList<String>>()
        for (idx in rows.indices) {
            val key = resolvedKeys[idx] ?: continue
            val entry = rows[idx]
            byKey.getOrPut(key) { ArrayList() }.add(entry.id)
            if (key in matchKeys) {
                out.putIfAbsent(entry.id, entry)
            }
        }
        nullUrlMatchKeyIdsByKey = if (byKey.isEmpty()) emptyMap() else byKey
        nullUrlMatchKeyLoaded = true
    }

    private fun collectCachedNullUrlMatchKeyIds(
        matchKeys: Set<String>,
        out: Map<String, EntryEntity>,
    ): Set<String> {
        if (nullUrlMatchKeyIdsByKey.isEmpty()) return emptySet()
        val candidateIds = LinkedHashSet<String>()
        for (key in matchKeys) {
            nullUrlMatchKeyIdsByKey[key]?.filterTo(candidateIds) { it !in out }
        }
        return candidateIds
    }

    private suspend fun ensureLiveTagIndex(): LiveTagIndex =
        liveTagIndex ?: LiveTagIndex.load(dao, specsById().values).also { liveTagIndex = it }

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
        for ((type, deletedKeys) in pendingTombstoneDeletes) {
            grouped[type]?.keys?.removeAll(deletedKeys)
        }
        for ((key, tomb) in pendingTombstoneUpserts) {
            grouped.getOrPut(key.first) { HashMap() }[key.second] = tomb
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
        val canonById = HashMap<String, String>(allFeeds.size)
        for (src in allFeeds) {
            byId[src.collectionId] = src
            val canonUrl = canonicalizeSyncUrlCached(src.feedUrl)
            canonById[src.collectionId] = canonUrl
            if (canonUrl.isNotEmpty()) {
                byCanon.putIfAbsent(canonUrl, src.collectionId)
            }
        }
        feedsById = byId
        feedIdByCanonUrl = byCanon
        canonUrlByFeedId = canonById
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

private fun EntryEntity.withNormalizedEntryMetadata(): EntryEntity {
    val normalizedKey = url?.let(::canonicalizeUrlMatchKey)
    val nextHasDiscussions = hasDiscussionsInMetadata(metadataJson)
    return if (urlMatchKey == normalizedKey && hasDiscussions == nextHasDiscussions) {
        this
    } else {
        copy(urlMatchKey = normalizedKey, hasDiscussions = nextHasDiscussions)
    }
}

internal suspend fun upsertEntryDirect(
    dao: RocheDao,
    entity: EntryEntity,
    existing: EntryEntity? = null,
    txCtx: SyncTransactionContext? = null,
    preserveNullUrlMatchKey: Boolean = false,
) {
    val normalized =
        if (preserveNullUrlMatchKey && entity.urlMatchKey == null) {
            entity
        } else if (txCtx != null) {
            val key = entity.url?.let(txCtx::urlMatchKey)
            val nextHasDiscussions = hasDiscussionsInMetadata(entity.metadataJson)
            if (entity.urlMatchKey == key && entity.hasDiscussions == nextHasDiscussions) {
                entity
            } else {
                entity.copy(urlMatchKey = key, hasDiscussions = nextHasDiscussions)
            }
        } else {
            entity.withNormalizedEntryMetadata()
        }
    if (existing != null && normalized == existing) return
    if (existing == null) {
        if (dao.insertEntryIgnore(normalized) == SQLITE_IGNORE_ROW_ID) {
            dao.updateEntry(normalized)
        }
    } else {
        dao.updateEntry(normalized)
    }
}

internal suspend fun upsertEntryContentDirect(
    dao: RocheDao,
    content: EntryContentEntity,
    existing: EntryContentEntity? = null,
) {
    if (existing != null && content == existing) return
    if (existing == null) {
        if (dao.insertEntryContentIgnore(content) == SQLITE_IGNORE_ROW_ID) {
            dao.updateEntryContent(content)
        }
    } else {
        dao.updateEntryContent(content)
    }
}

internal suspend fun upsertEntryStateDirect(
    dao: RocheDao,
    state: EntryStateEntity,
    existing: EntryStateEntity? = null,
) {
    if (existing != null && state == existing) return
    val single = listOf(state)
    if (existing == null) {
        if (dao.insertEntryStatesIgnore(single).firstOrNull() == SQLITE_IGNORE_ROW_ID) {
            dao.updateEntryStates(single)
        }
    } else {
        dao.updateEntryStates(single)
    }
}

internal suspend fun upsertCollectionSpecDirect(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    existing: CollectionSpecEntity? = null,
): CollectionSpecEntity {
    val cleanSlug = spec.slug?.trim()?.takeIf { it.isNotEmpty() }
    val cleanRule = spec.ruleJson?.trim()?.takeIf { it.isNotEmpty() }
    val hasConflictingOwner =
        cleanSlug != null && dao.findOtherCollectionIdBySlug(cleanSlug, spec.collectionId) != null
    val safeSlug = if (hasConflictingOwner) null else cleanSlug
    val safeSpec = spec.copy(slug = safeSlug, ruleJson = cleanRule)
    if (existing == null) {
        if (dao.insertCollectionSpecIgnore(safeSpec) == SQLITE_IGNORE_ROW_ID) {
            dao.updateCollectionSpec(safeSpec)
        }
    } else if (safeSpec != existing) {
        dao.updateCollectionSpec(safeSpec)
    }
    return safeSpec
}

internal suspend fun flushEntriesBatch(
    dao: RocheDao,
    toInsert: List<EntryEntity>,
    toUpdate: List<EntryEntity>,
    txCtx: SyncTransactionContext? = null,
    skipUrlMatchKeyIds: Set<String> = emptySet(),
) {
    flushInsertAndUpdateBatch(
        toInsert = normalizeEntriesUrlMatchKeysBatch(toInsert, txCtx, skipUrlMatchKeyIds),
        toUpdate = normalizeEntriesUrlMatchKeysBatch(toUpdate, txCtx, skipUrlMatchKeyIds),
        insertIgnore = dao::insertEntriesIgnore,
        update = dao::updateEntries,
    )
}

internal fun normalizeEntriesUrlMatchKeysBatch(
    entries: List<EntryEntity>,
    txCtx: SyncTransactionContext? = null,
    skipUrlMatchKeyIds: Set<String> = emptySet(),
): List<EntryEntity> {
    if (entries.isEmpty()) return entries
    val missingUrls = collectUncachedEntryUrls(entries, txCtx, skipUrlMatchKeyIds)
    val computedMap = computeUrlMatchKeyMap(missingUrls)
    if (txCtx != null && computedMap.isNotEmpty()) {
        txCtx.cacheUrlMatchKeys(computedMap)
    }
    return entries.map { entry ->
        applyEntryUrlMatchKey(entry, txCtx, computedMap, skipUrlMatchKeyIds)
    }
}

private fun collectUncachedEntryUrls(
    entries: List<EntryEntity>,
    txCtx: SyncTransactionContext?,
    skipUrlMatchKeyIds: Set<String>,
): List<String> {
    val missingUrls = LinkedHashSet<String>()
    for (entry in entries) {
        val rawUrl = entry.url?.takeIf { entry.id !in skipUrlMatchKeyIds && it.isNotBlank() }
        if (rawUrl != null && (txCtx == null || !txCtx.hasCachedUrlMatchKey(rawUrl))) {
            missingUrls.add(rawUrl)
        }
    }
    return missingUrls.toList()
}

private fun computeUrlMatchKeyMap(urls: List<String>): Map<String, String?> {
    if (urls.isEmpty()) return emptyMap()
    val keys = canonicalizeUrlMatchKeysBatch(urls)
    val map = HashMap<String, String?>(urls.size)
    for (idx in urls.indices) {
        map[urls[idx]] = keys[idx]
    }
    return map
}

private fun applyEntryUrlMatchKey(
    entry: EntryEntity,
    txCtx: SyncTransactionContext?,
    computedMap: Map<String, String?>,
    skipUrlMatchKeyIds: Set<String>,
): EntryEntity {
    if (entry.id in skipUrlMatchKeyIds) {
        return if (entry.urlMatchKey == null) entry else entry.copy(urlMatchKey = null)
    }
    val rawUrl = entry.url
    val normalizedKey =
        when {
            rawUrl == null -> null
            txCtx != null -> txCtx.urlMatchKey(rawUrl)
            else -> computedMap[rawUrl]
        }
    val nextHasDiscussions = hasDiscussionsInMetadata(entry.metadataJson)
    return if (entry.urlMatchKey == normalizedKey && entry.hasDiscussions == nextHasDiscussions) {
        entry
    } else {
        entry.copy(urlMatchKey = normalizedKey, hasDiscussions = nextHasDiscussions)
    }
}

internal fun resolveEntryUrlMatchKeysBatch(entries: List<EntryEntity>): List<String?> {
    if (entries.isEmpty()) return emptyList()
    val nonNullIndices = ArrayList<Int>(entries.size)
    val nonNullUrls = ArrayList<String>(entries.size)
    for (idx in entries.indices) {
        val url = entries[idx].url
        if (!url.isNullOrBlank()) {
            nonNullIndices.add(idx)
            nonNullUrls.add(url)
        }
    }
    val result = arrayOfNulls<String>(entries.size)
    if (nonNullUrls.isNotEmpty()) {
        val computed = canonicalizeUrlMatchKeysBatch(nonNullUrls)
        for (i in nonNullIndices.indices) {
            result[nonNullIndices[i]] = computed[i]
        }
    }
    return result.asList()
}

internal suspend fun flushEntryContentsBatch(
    dao: RocheDao,
    toInsert: List<EntryContentEntity>,
    toUpdate: List<EntryContentEntity>,
) {
    flushInsertAndUpdateBatch(
        toInsert = toInsert,
        toUpdate = toUpdate,
        insertIgnore = dao::insertEntryContentsIgnore,
        update = dao::updateEntryContents,
    )
}

internal suspend fun flushEntryStatesBatch(
    dao: RocheDao,
    toInsert: List<EntryStateEntity>,
    toUpdate: List<EntryStateEntity>,
) {
    flushInsertAndUpdateBatch(
        toInsert = toInsert,
        toUpdate = toUpdate,
        insertIgnore = dao::insertEntryStatesIgnore,
        update = dao::updateEntryStates,
    )
}

internal suspend fun flushBoardsBatch(
    dao: RocheDao,
    toInsert: List<BoardEntity>,
    toUpdate: List<BoardEntity>,
) {
    flushInsertAndUpdateBatch(
        toInsert = toInsert,
        toUpdate = toUpdate,
        insertIgnore = dao::insertBoardsIgnore,
        update = dao::updateBoards,
    )
}

internal fun <K, V> partitionChangedRows(
    touchedKeys: Set<K>,
    originalByKey: Map<K, V>,
    workingByKey: Map<K, V>,
): Pair<List<V>, List<V>> {
    val toInsert = ArrayList<V>()
    val toUpdate = ArrayList<V>()
    for (key in touchedKeys) {
        val current = workingByKey[key] ?: continue
        val original = originalByKey[key]
        if (original == null) {
            toInsert.add(current)
        } else if (current != original) {
            toUpdate.add(current)
        }
    }
    return toInsert to toUpdate
}

private suspend fun <T> flushInsertAndUpdateBatch(
    toInsert: List<T>,
    toUpdate: List<T>,
    insertIgnore: suspend (List<T>) -> List<Long>,
    update: suspend (List<T>) -> Unit,
) {
    val fallbackUpdates = ArrayList<T>()
    for (chunk in toInsert.chunked(SYNC_BIND_CHUNK_SIZE)) {
        val rowIds = insertIgnore(chunk)
        for (idx in chunk.indices) {
            if (rowIds[idx] == SQLITE_IGNORE_ROW_ID) {
                fallbackUpdates.add(chunk[idx])
            }
        }
    }
    val allUpdates = if (fallbackUpdates.isEmpty()) toUpdate else toUpdate + fallbackUpdates
    for (chunk in allUpdates.chunked(SYNC_BIND_CHUNK_SIZE)) {
        update(chunk)
    }
}

internal data class TargetedInboxUrlLookup(
    val entriesById: Map<String, EntryEntity>,
    val urlIdentOwnerByCanonUrl: Map<String, String>,
)

internal suspend fun loadTargetedInboxEntriesByUrls(
    dao: RocheDao,
    canonUrls: Set<String>,
    extraEntryIds: Set<String> = emptySet(),
    txCtx: SyncTransactionContext? = null,
): TargetedInboxUrlLookup {
    val nonEmptyUrls = canonUrls.filter { it.isNotEmpty() }
    val matchKeys = LinkedHashSet<String>(nonEmptyUrls.size)
    val unindexedUrls = LinkedHashSet<String>()
    val batchKeys = canonicalizeUrlMatchKeysBatch(nonEmptyUrls)
    for (idx in nonEmptyUrls.indices) {
        val matchKey = batchKeys[idx]
        if (matchKey != null) matchKeys.add(matchKey) else unindexedUrls.add(nonEmptyUrls[idx])
    }
    val urlIdentOwnerByCanonUrl = HashMap<String, String>()
    val lookupIds = LinkedHashSet<String>(extraEntryIds)
    for (chunk in nonEmptyUrls.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (ident in dao.getIdentifiersBySchemeValues(IDENT_SCHEME_URL, chunk)) {
            urlIdentOwnerByCanonUrl[ident.value] = ident.entryId
            lookupIds.add(ident.entryId)
        }
    }
    val entriesById = fetchTargetedInboxEntries(dao, lookupIds, matchKeys, unindexedUrls, txCtx)
    return TargetedInboxUrlLookup(entriesById, urlIdentOwnerByCanonUrl)
}

private suspend fun fetchTargetedInboxEntries(
    dao: RocheDao,
    lookupIds: Set<String>,
    matchKeys: Set<String>,
    unindexedUrls: Set<String>,
    txCtx: SyncTransactionContext?,
): Map<String, EntryEntity> {
    val entriesById = LinkedHashMap<String, EntryEntity>()
    addInboxEntriesByIds(dao, lookupIds, entriesById)
    addInboxEntriesByMatchKeys(dao, matchKeys, entriesById, txCtx)
    addUnindexedInboxEntries(dao, unindexedUrls, entriesById, txCtx)
    return entriesById
}

private suspend fun addInboxEntriesByIds(
    dao: RocheDao,
    lookupIds: Set<String>,
    out: MutableMap<String, EntryEntity>,
) {
    for (chunk in lookupIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (entry in dao.getInboxStateEntriesByIds(chunk)) {
            out[entry.id] = entry
        }
    }
}

private suspend fun addInboxEntriesByMatchKeys(
    dao: RocheDao,
    matchKeys: Set<String>,
    out: MutableMap<String, EntryEntity>,
    txCtx: SyncTransactionContext?,
) {
    if (matchKeys.isEmpty()) return
    for (chunk in matchKeys.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (entry in dao.getInboxStateEntriesByUrlMatchKeys(chunk)) {
            out[entry.id] = entry
        }
    }
    if (txCtx != null) {
        txCtx.addNullUrlMatchKeyEntries(matchKeys, out)
    } else {
        val rows = dao.getInboxStateEntriesWithNullUrlMatchKey()
        val resolvedKeys = resolveEntryUrlMatchKeysBatch(rows)
        for (idx in rows.indices) {
            val key = resolvedKeys[idx]
            if (key != null && key in matchKeys) {
                out.putIfAbsent(rows[idx].id, rows[idx])
            }
        }
    }
}

private suspend fun addUnindexedInboxEntries(
    dao: RocheDao,
    unindexedUrls: Set<String>,
    out: MutableMap<String, EntryEntity>,
    txCtx: SyncTransactionContext?,
) {
    if (unindexedUrls.isEmpty()) return
    for (entry in dao.getInboxStateEntriesWithUrl()) {
        val raw = entry.url.orEmpty()
        val canon = txCtx?.canonicalizeSyncUrlCached(raw) ?: canonicalizeSyncUrl(raw)
        if (canon in unindexedUrls) {
            out.putIfAbsent(entry.id, entry)
        }
    }
}
