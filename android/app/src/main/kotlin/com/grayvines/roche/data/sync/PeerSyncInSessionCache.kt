package com.grayvines.roche.data.sync

import com.grayvines.roche.core.METADATA_KEY_EPUB_POSITION
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_GENERATOR
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COMPARISON
import com.grayvines.roche.core.TOMBSTONE_ENTITY_CONSUMPTION_LOG
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_FEED
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.TOMBSTONE_ENTITY_TAG
import com.grayvines.roche.core.TOMBSTONE_TYPE_BOARD
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.canonicalizeUrlMatchKeysBatch
import com.grayvines.roche.core.extractArxivIdentifier
import com.grayvines.roche.core.normalizeIdentifierScheme
import com.grayvines.roche.core.resolveOrSynthesizeHlc
import com.grayvines.roche.data.catalog.chooseDeterministicEntryId
import com.grayvines.roche.data.catalog.decodeComparisonOrdering
import com.grayvines.roche.data.catalog.normalizeIdentifierValue
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncBoardDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncTombstoneDto
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.EntryKind
import java.util.Locale
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import uniffi.roche_core_ffi.FfiValidatedBoardSource
import uniffi.roche_core_ffi.boardValidateSourceConfig
import uniffi.roche_core_ffi.crdtBuildItemTombstoneIndex
import uniffi.roche_core_ffi.crdtIsReservedSyncIdentScheme
import uniffi.roche_core_ffi.hlcClampIncomingTimestampIso

internal data class ItemTombstoneIndex(
    val detIdToNaturalKey: Map<String, String>,
    val tombstonedUrls: Set<String>,
) {
    companion object {
        val EMPTY = ItemTombstoneIndex(emptyMap(), emptySet())
    }
}

/**
 * Per-sync-cycle cache shared across continuation pages of a single pull session.
 *
 * Instantiated once per sync cycle (never global/static) so Pages 2..N skip re-indexing item
 * tombstones over FFI whenever `sync_tombstones` item keys did not change.
 */
internal class PeerSyncInSessionCache {
    private var cachedItemKeys: Set<String>? = null
    private var cachedItemIndex: ItemTombstoneIndex? = null

    var itemTombstoneIndexBuildCount: Int = 0
        private set

    fun getOrBuildItemTombstoneIndex(itemKeys: Set<String>): ItemTombstoneIndex {
        val prevKeys = cachedItemKeys
        val prevIndex = cachedItemIndex
        val resolved =
            when {
                itemKeys.isEmpty() -> {
                    cachedItemKeys = emptySet()
                    cachedItemIndex = ItemTombstoneIndex.EMPTY
                    ItemTombstoneIndex.EMPTY
                }
                prevIndex != null && prevKeys != null && prevKeys == itemKeys -> {
                    prevIndex
                }
                else -> {
                    val built = buildItemTombstoneIndexViaFfi(itemKeys)
                    itemTombstoneIndexBuildCount += 1
                    cachedItemKeys = HashSet(itemKeys)
                    cachedItemIndex = built
                    built
                }
            }
        return resolved
    }

    fun invalidateItemTombstoneIndex() {
        cachedItemKeys = null
        cachedItemIndex = null
    }
}

internal fun buildItemTombstoneIndexViaFfi(itemKeys: Collection<String>): ItemTombstoneIndex {
    if (itemKeys.isEmpty()) return ItemTombstoneIndex.EMPTY
    val ffiIndex = crdtBuildItemTombstoneIndex(itemKeys.toList())
    val nonEmptyUrls = LinkedHashSet<String>(ffiIndex.tombstonedUrls.size)
    for (url in ffiIndex.tombstonedUrls) {
        if (url.isNotEmpty()) {
            nonEmptyUrls.add(url)
        }
    }
    return ItemTombstoneIndex(
        detIdToNaturalKey = ffiIndex.detIdToNaturalKey,
        tombstonedUrls = nonEmptyUrls,
    )
}

/**
 * Per-transaction index of entry IDs referenced inside `comparisons.orderingJson`.
 *
 * Eliminates per-entry `comparisons LIKE '%"id"%'` full table scans during tombstone replay.
 */
internal class ComparisonOrderingRefIndex
private constructor(
    private val orderingEntryIds: Set<String>,
    private val scopeCollectionIds: Set<String>,
    private val unparseableOrderingJsons: List<String>,
) {
    fun containsEntryId(entryId: String): Boolean =
        entryId in orderingEntryIds || unparseableOrderingJsons.any { raw -> "\"$entryId\"" in raw }

    fun referencesScope(entryId: String): Boolean = entryId in scopeCollectionIds

    companion object {
        suspend fun load(dao: RocheDao): ComparisonOrderingRefIndex {
            val ids = HashSet<String>()
            val scopes = HashSet<String>()
            val unparseable = ArrayList<String>()
            for (row in dao.getAllComparisonCatalogRefs()) {
                row.scopeCollectionId?.trim()?.takeIf { it.isNotEmpty() }?.let(scopes::add)
                val decoded = decodeComparisonOrdering(row.orderingJson)
                if (decoded != null) {
                    decoded.forEach { tier -> ids.addAll(tier) }
                } else if (row.orderingJson.isNotEmpty()) {
                    unparseable.add(row.orderingJson)
                }
            }
            return ComparisonOrderingRefIndex(ids, scopes, unparseable)
        }
    }
}

/**
 * Lazily populated per-transaction index of live tag entries for [resolveTagTargetId].
 *
 * Avoids eagerly querying tags when a page has no tag specs and replaces per-tag DB lookups with a
 * single chunked batch load.
 */
internal class LiveTagIndex
private constructor(
    private val liveTagIds: MutableSet<String>,
    private val idByLowerSlug: MutableMap<String, String>,
    private val idByLowerTitle: MutableMap<String, String>,
) {
    fun isLive(id: String): Boolean = id in liveTagIds

    fun findBySlug(lowerSlug: String): String? = idByLowerSlug[lowerSlug]

    fun findByTitle(lowerTitle: String): String? = idByLowerTitle[lowerTitle]

    fun onTagUpserted(entryId: String, title: String, slug: String?) {
        onEntryRemoved(entryId)
        liveTagIds.add(entryId)
        slug
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() }
            ?.let { cleanSlug ->
                idByLowerSlug[cleanSlug] = entryId
            }
        title
            .lowercase(Locale.ROOT)
            .takeIf { it.isNotEmpty() }
            ?.let { cleanTitle ->
                idByLowerTitle[cleanTitle] = entryId
            }
    }

    fun onEntryRemoved(entryId: String) {
        if (liveTagIds.remove(entryId)) {
            idByLowerSlug.entries.removeAll { it.value == entryId }
            idByLowerTitle.entries.removeAll { it.value == entryId }
        }
    }

    companion object {
        suspend fun load(dao: RocheDao, specs: Collection<CollectionSpecEntity>): LiveTagIndex {
            val tagSpecs = specs.filter {
                CollectionRole.fromWireValue(it.role) == CollectionRole.TAG
            }
            if (tagSpecs.isEmpty()) {
                return LiveTagIndex(HashSet(), HashMap(), HashMap())
            }
            val liveIds = HashSet<String>(tagSpecs.size)
            val bySlug = HashMap<String, String>(tagSpecs.size)
            val byTitle = HashMap<String, String>(tagSpecs.size)
            val specById = tagSpecs.associateBy { it.collectionId }
            for (chunk in tagSpecs.map { it.collectionId }.chunked(SYNC_BIND_CHUNK_SIZE)) {
                for (entry in dao.getEntriesByIds(chunk)) {
                    if (!entry.mergedIntoId.isNullOrBlank()) continue
                    liveIds.add(entry.id)
                    specById[entry.id]
                        ?.slug
                        ?.trim()
                        ?.lowercase(Locale.ROOT)
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { slug -> bySlug.putIfAbsent(slug, entry.id) }
                    entry.title
                        .lowercase(Locale.ROOT)
                        .takeIf { it.isNotEmpty() }
                        ?.let { title -> byTitle.putIfAbsent(title, entry.id) }
                }
            }
            return LiveTagIndex(liveIds, bySlug, byTitle)
        }
    }
}

internal data class PreparedIncomingTombstone(
    val entityType: String,
    val rawKey: String,
    val deletedAt: String,
    val tombHlc: String,
)

internal data class PreNormalizedIdent(
    val scheme: String,
    val rawNormalizedValue: String,
)

internal data class PreprocessedWorkEntry(
    val rec: SyncEntryRecordDto,
    val resolvedKind: EntryKind,
    val cleanTitle: String,
    val rawId: String,
    val cleanUrl: String?,
    val canonUrl: String?,
    val arxivIdFromUrl: String?,
    val entryHlc: String,
    val deterministicFallbackId: String?,
    val normalizedIdents: List<PreNormalizedIdent>,
)

internal data class ValidatedIncomingBoard(
    val dto: SyncBoardDto,
    val validated: FfiValidatedBoardSource,
)

internal data class PreprocessedPeerSyncResponse(
    val remoteHlcs: List<String>,
    val entryTombstones: List<PreparedIncomingTombstone>,
    val graphTombstones: List<PreparedIncomingTombstone>,
    val incomingItemTombstoneTargets: ItemTombstoneIndex,
    val feedEntries: List<SyncEntryRecordDto>,
    val specEntries: List<SyncEntryRecordDto>,
    val workEntries: List<PreprocessedWorkEntry>,
    val pendingMerges: List<SyncEntryRecordDto>,
    val hasAnyFeed: Boolean,
    val hasAnyCollection: Boolean,
    val hasAnyItem: Boolean,
    val incomingCatalogReferencedIds: Set<String>,
    val urlMatchKeysByRawUrl: Map<String, String?>,
    val canonSyncUrlsByRawUrl: Map<String, String>,
    val validatedBoards: List<ValidatedIncomingBoard>,
)

private val ENTRY_TOMBSTONE_TYPES =
    setOf(
        TOMBSTONE_ENTITY_FEED,
        TOMBSTONE_ENTITY_ITEM,
        TOMBSTONE_ENTITY_TAG,
        TOMBSTONE_ENTITY_ENTRY,
        TOMBSTONE_TYPE_BOARD,
    )

private val GRAPH_TOMBSTONE_TYPES =
    setOf(
        TOMBSTONE_ENTITY_COLLECTION_ENTRY,
        TOMBSTONE_ENTITY_COLLECTION_GENERATOR,
        TOMBSTONE_ENTITY_CONSUMPTION_LOG,
        TOMBSTONE_ENTITY_COMPARISON,
    )

/**
 * Pure stateless pre-processing of an incoming [PeerSyncResponseDto] executed BEFORE acquiring
 * `DbWriteLock`. Performs HLC collection, tombstone parsing/partitioning, entry classification,
 * batch URL match-key canonicalization, work-entry identifier normalization, and board config
 * validation off the write lock.
 */
internal fun preprocessPeerSyncResponse(
    response: PeerSyncResponseDto,
    serverNode: String,
    nowIso: String,
    nowMs: Long,
): PreprocessedPeerSyncResponse {
    val remoteHlcs = collectNonBlankResponseHlcs(response)
    val (entryTombs, graphTombs) =
        partitionIncomingTombstones(response.tombstones, serverNode, nowIso, nowMs)
    val itemTargets = buildIncomingItemTombstoneTargets(entryTombs)
    val canonUrlsCache = HashMap<String, String>()
    val classified =
        classifyIncomingEntries(
            entries = response.entries,
            serverNode = serverNode,
            nowIso = nowIso,
            nowMs = nowMs,
            canonUrlsCache = canonUrlsCache,
        )
    val urlMatchKeys = computeBatchEntryUrlMatchKeys(response.entries)
    val validatedBoards = preprocessIncomingBoards(response.boards)
    return PreprocessedPeerSyncResponse(
        remoteHlcs = remoteHlcs,
        entryTombstones = entryTombs,
        graphTombstones = graphTombs,
        incomingItemTombstoneTargets = itemTargets,
        feedEntries = classified.feedEntries,
        specEntries = classified.specEntries,
        workEntries = classified.workEntries,
        pendingMerges = classified.pendingMerges,
        hasAnyFeed = classified.hasAnyFeed,
        hasAnyCollection = classified.hasAnyCollection,
        hasAnyItem = classified.hasAnyItem,
        incomingCatalogReferencedIds = collectIncomingCatalogRefIdsOffLock(response),
        urlMatchKeysByRawUrl = urlMatchKeys,
        canonSyncUrlsByRawUrl = canonUrlsCache,
        validatedBoards = validatedBoards,
    )
}

private fun MutableList<String>.addIfNotBlank(raw: String?) {
    if (!raw.isNullOrBlank()) add(raw)
}

private fun collectNonBlankResponseHlcs(response: PeerSyncResponseDto): List<String> = buildList {
    addIfNotBlank(response.serverHlc)
    response.entries.forEach { rec ->
        addIfNotBlank(rec.hlc)
        addIfNotBlank(rec.state?.hlc)
        addIfNotBlank(rec.feedSource?.hlc)
        addIfNotBlank(extractRawEpubPositionHlc(rec.metadata))
    }
    response.collectionEntries.forEach { addIfNotBlank(it.hlc) }
    response.collectionGenerators.forEach { addIfNotBlank(it.hlc) }
    response.consumptionLog.forEach { addIfNotBlank(it.hlc) }
    response.comparisons.forEach { addIfNotBlank(it.hlc) }
    response.tombstones.forEach { addIfNotBlank(it.hlc) }
    response.boards.forEach { board ->
        addIfNotBlank(board.hlc)
        addIfNotBlank(board.snapshotHlc)
    }
    response.boardItemStates.forEach { addIfNotBlank(it.hlc) }
    response.feedLinks.forEach { addIfNotBlank(it.hlc) }
    response.entryLinks.forEach { addIfNotBlank(it.hlc) }
    response.rebroadcastLinks.forEach { addIfNotBlank(it.hlc) }
    response.rebroadcastCues.forEach { addIfNotBlank(it.hlc) }
}

private fun extractRawEpubPositionHlc(metadata: JsonElement?): String? {
    val epubPosition = (metadata as? JsonObject)?.get(METADATA_KEY_EPUB_POSITION) as? JsonObject
    val updatedHlc = epubPosition?.get(EPUB_POSITION_UPDATED_HLC_KEY) as? JsonPrimitive
    return updatedHlc?.takeIf { it.isString }?.content
}

private const val EPUB_POSITION_UPDATED_HLC_KEY = "updated_hlc"

private fun partitionIncomingTombstones(
    tombstones: List<SyncTombstoneDto>,
    serverNode: String,
    nowIso: String,
    nowMs: Long,
): Pair<List<PreparedIncomingTombstone>, List<PreparedIncomingTombstone>> {
    if (tombstones.isEmpty()) return emptyList<PreparedIncomingTombstone>() to emptyList()
    val entryTombs = ArrayList<PreparedIncomingTombstone>()
    val graphTombs = ArrayList<PreparedIncomingTombstone>()
    for (tomb in tombstones) {
        val prepared = prepareIncomingTombstone(tomb, serverNode, nowIso, nowMs)
        if (prepared != null) {
            if (prepared.entityType in ENTRY_TOMBSTONE_TYPES) {
                entryTombs.add(prepared)
            } else {
                graphTombs.add(prepared)
            }
        }
    }
    return entryTombs to graphTombs
}

private fun prepareIncomingTombstone(
    tomb: SyncTombstoneDto,
    serverNode: String,
    nowIso: String,
    nowMs: Long,
): PreparedIncomingTombstone? {
    val rawKey = tomb.naturalKey.trim()
    val typeLower = tomb.entityType.trim().lowercase(Locale.ROOT)
    val supported =
        rawKey.isNotEmpty() &&
            (typeLower in ENTRY_TOMBSTONE_TYPES || typeLower in GRAPH_TOMBSTONE_TYPES)
    return if (!supported) {
        null
    } else {
        val deletedAt = hlcClampIncomingTimestampIso(tomb.deletedAt, nowMs) ?: nowIso
        val tombHlc = resolveOrSynthesizeHlc(tomb.hlc, deletedAt, nowIso, serverNode, nowMs)
        PreparedIncomingTombstone(typeLower, rawKey, deletedAt, tombHlc)
    }
}

private fun buildIncomingItemTombstoneTargets(
    entryTombstones: List<PreparedIncomingTombstone>
): ItemTombstoneIndex {
    val itemKeys = entryTombstones.mapNotNull { tomb ->
        tomb.rawKey.takeIf {
            tomb.entityType == TOMBSTONE_ENTITY_ITEM && it.count { ch -> ch == '\u0000' } == 1
        }
    }
    return buildItemTombstoneIndexViaFfi(itemKeys)
}

private data class ClassifiedIncomingEntries(
    val feedEntries: List<SyncEntryRecordDto>,
    val specEntries: List<SyncEntryRecordDto>,
    val workEntries: List<PreprocessedWorkEntry>,
    val pendingMerges: List<SyncEntryRecordDto>,
    val hasAnyFeed: Boolean,
    val hasAnyCollection: Boolean,
    val hasAnyItem: Boolean,
)

private fun classifyIncomingEntries(
    entries: List<SyncEntryRecordDto>,
    serverNode: String,
    nowIso: String,
    nowMs: Long,
    canonUrlsCache: MutableMap<String, String>,
): ClassifiedIncomingEntries {
    val feedEntries = ArrayList<SyncEntryRecordDto>()
    val specEntries = ArrayList<SyncEntryRecordDto>()
    val workEntries = ArrayList<PreprocessedWorkEntry>()
    val pendingMerges = ArrayList<SyncEntryRecordDto>()
    var hasAnyFeed = false
    var hasAnyCollection = false
    var hasAnyItem = false
    for (rec in entries) {
        when {
            rec.feedSource != null -> hasAnyFeed = true
            rec.collectionSpec != null -> hasAnyCollection = true
            else -> hasAnyItem = true
        }
        when {
            !rec.mergedIntoId.isNullOrBlank() -> {
                pendingMerges.add(rec)
            }
            rec.feedSource != null -> {
                feedEntries.add(rec)
            }
            rec.collectionSpec != null -> {
                specEntries.add(rec)
            }
            else -> {
                preprocessWorkEntry(rec, serverNode, nowIso, nowMs, canonUrlsCache)
                    ?.let(workEntries::add)
            }
        }
    }
    return ClassifiedIncomingEntries(
        feedEntries = feedEntries,
        specEntries = specEntries,
        workEntries = workEntries,
        pendingMerges = pendingMerges,
        hasAnyFeed = hasAnyFeed,
        hasAnyCollection = hasAnyCollection,
        hasAnyItem = hasAnyItem,
    )
}

private fun preprocessWorkEntry(
    rec: SyncEntryRecordDto,
    serverNode: String,
    nowIso: String,
    nowMs: Long,
    canonUrlsCache: MutableMap<String, String>,
): PreprocessedWorkEntry? {
    val resolvedKind = EntryKind.fromWireValue(rec.kind)
    val cleanTitle = rec.title.trim().ifEmpty { rec.url?.trim().orEmpty() }
    if (resolvedKind == EntryKind.COLLECTION || cleanTitle.isEmpty()) return null
    val rawId = rec.id.trim()
    val cleanUrl = rec.url?.trim()?.takeIf { it.isNotEmpty() }
    val canonUrl =
        cleanUrl
            ?.let { raw -> canonUrlsCache.getOrPut(raw) { canonicalizeSyncUrl(raw) } }
            ?.takeIf { it.isNotEmpty() }
    val arxivIdFromUrl = cleanUrl?.let(::extractArxivIdentifier)
    val entryHlc =
        resolveOrSynthesizeHlc(rec.hlc, rec.updatedAt ?: rec.createdAt, nowIso, serverNode, nowMs)
    val fallbackId =
        if (rawId.isEmpty()) {
            chooseDeterministicEntryId(
                explicitId = null,
                kind = resolvedKind,
                title = cleanTitle.ifEmpty { rec.url.orEmpty() },
                creators = rec.creators,
                identifiers = rec.identifiers,
            )
        } else {
            null
        }
    val normalizedIdents = normalizeWorkEntryIdents(rec, resolvedKind)
    return PreprocessedWorkEntry(
        rec = rec,
        resolvedKind = resolvedKind,
        cleanTitle = cleanTitle,
        rawId = rawId,
        cleanUrl = cleanUrl,
        canonUrl = canonUrl,
        arxivIdFromUrl = arxivIdFromUrl,
        entryHlc = entryHlc,
        deterministicFallbackId = fallbackId,
        normalizedIdents = normalizedIdents,
    )
}

private fun normalizeWorkEntryIdents(
    rec: SyncEntryRecordDto,
    resolvedKind: EntryKind,
): List<PreNormalizedIdent> {
    if (rec.identifiers.isEmpty()) return emptyList()
    val result = ArrayList<PreNormalizedIdent>(rec.identifiers.size)
    for (ident in rec.identifiers) {
        val scheme = normalizeIdentifierScheme(ident.scheme)
        if (scheme.isEmpty() || crdtIsReservedSyncIdentScheme(scheme)) continue
        val rawNorm = normalizeIdentifierValue(resolvedKind, scheme, ident.value)
        if (rawNorm.isNotEmpty()) {
            result.add(PreNormalizedIdent(scheme = scheme, rawNormalizedValue = rawNorm))
        }
    }
    return result
}

private fun computeBatchEntryUrlMatchKeys(entries: List<SyncEntryRecordDto>): Map<String, String?> {
    if (entries.isEmpty()) return emptyMap()
    val distinctUrls = LinkedHashSet<String>(entries.size)
    for (rec in entries) {
        rec.url?.trim()?.takeIf { it.isNotEmpty() }?.let(distinctUrls::add)
        rec.feedSource?.let { fs ->
            fs.feedUrl.trim().takeIf { it.isNotEmpty() }?.let(distinctUrls::add)
            fs.siteUrl?.trim()?.takeIf { it.isNotEmpty() }?.let(distinctUrls::add)
        }
    }
    return if (distinctUrls.isEmpty()) {
        emptyMap()
    } else {
        val urlList = distinctUrls.toList()
        val keys = canonicalizeUrlMatchKeysBatch(urlList)
        val result = HashMap<String, String?>(urlList.size)
        for (idx in urlList.indices) {
            result[urlList[idx]] = keys[idx]
        }
        result
    }
}

private fun collectIncomingCatalogRefIdsOffLock(response: PeerSyncResponseDto): Set<String> =
    buildSet {
        response.consumptionLog.forEach { log ->
            log.entryId.trim().takeIf { it.isNotEmpty() }?.let(::add)
        }
        response.collectionGenerators.forEach { gen ->
            gen.currentEntryId?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        }
        response.comparisons.forEach { comp ->
            comp.scopeCollectionId?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            comp.ordering.flatten().forEach { id ->
                id.trim().takeIf { it.isNotEmpty() }?.let(::add)
            }
        }
    }

private fun preprocessIncomingBoards(boards: List<SyncBoardDto>): List<ValidatedIncomingBoard> {
    if (boards.isEmpty()) return emptyList()
    return boards.mapNotNull { dto ->
        boardValidateSourceConfig(
                adapterType = dto.adapterType,
                sourceKey = dto.sourceKey,
                sourceUrl = dto.sourceUrl,
                sourceConfigJson = dto.sourceConfigJson,
            )
            ?.let { validated -> ValidatedIncomingBoard(dto = dto, validated = validated) }
    }
}
