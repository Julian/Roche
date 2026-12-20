package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.PROTECTED_SYSTEM_COLLECTION_IDS
import com.grayvines.roche.core.SEED_EPOCH_ISO
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.STARRED_SLUG
import com.grayvines.roche.core.STARRED_TITLE
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.UP_NEXT_SLUG
import com.grayvines.roche.core.UP_NEXT_TITLE
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_SLUG
import com.grayvines.roche.core.WANT_TO_READ_TITLE
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.systemCollectionUuid
import com.grayvines.roche.data.feeds.FLAG_DECOUPLED_RSS_AUDIO_ENTRIES
import com.grayvines.roche.data.feeds.FLAG_MIGRATED_PODCAST_PREFS_HLC
import com.grayvines.roche.data.feeds.FLAG_REPAIRED_IMPLICIT_PODCASTS
import com.grayvines.roche.data.feeds.decoupleRssAudioEntriesInTx
import com.grayvines.roche.data.feeds.migrateLegacyPodcastPrefsInTx
import com.grayvines.roche.data.feeds.repairPodcastDataInTx
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.LocalSyncFlagEntity
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.buildSeededCollectionEntry
import com.grayvines.roche.data.local.buildStarredCollectionSpec
import com.grayvines.roche.data.local.buildWantToReadCollectionSpec
import com.grayvines.roche.data.local.deleteEntryCascade
import com.grayvines.roche.data.local.isDynamic
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.EntryKind
import kotlin.random.Random
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Narrow port needed by peer sync to ensure system collections exist and draw replacement
 * collection generator items without depending on [CatalogStore] or its mutation notifier.
 */
interface CatalogSyncPort {
    val writeLock: DbWriteLock

    suspend fun ensureSystemSeeded()

    suspend fun drawRandomRemainingId(collectionId: String): String?
}

internal class CatalogSeeder(
    private val dao: RocheDao,
    override val writeLock: DbWriteLock,
    private val localPeerIdProvider: suspend () -> String = { DEFAULT_LOCAL_HLC_NODE },
    internal val random: Random = Random.Default,
) : CatalogSyncPort {
    @Volatile private var systemSeeded = false

    @Volatile
    internal var writeLockAcquisitions: Int = 0
        private set

    override suspend fun ensureSystemSeeded() {
        if (systemSeeded) return
        if (isAlreadySeededReadOnly()) {
            systemSeeded = true
            return
        }
        writeLock.withLock {
            writeLockAcquisitions += 1
            if (!systemSeeded) {
                if (isAlreadySeededReadOnly()) {
                    systemSeeded = true
                } else {
                    withContext(NonCancellable) {
                        seedSystemSpecs()
                        systemSeeded = true
                    }
                }
            }
        }
    }

    private suspend fun isAlreadySeededReadOnly(): Boolean = dao.executeInReadTransaction {
        checkSeededInReadTx()
    }

    private suspend fun checkSeededInReadTx(): Boolean {
        val legacySpec = dao.getCollectionSpecById(LEGACY_PLACEHOLDER_COLLECTION_ID)
        val hasFlags =
            dao.getPresentLocalSyncFlags(REQUIRED_REPAIR_FLAGS).size >= REQUIRED_REPAIR_FLAGS.size
        val needsLegacyWork = legacySpec != null && legacyPlaceholderNeedsWork(legacySpec)
        if (!hasFlags || needsLegacyWork) return false
        val specsById =
            dao.getCollectionSpecsByIds(SYSTEM_COLLECTION_IDS).associateBy { it.collectionId }
        val starredSpec = specsById[STARRED_COLLECTION_ID]
        val specsComplete =
            specsById.size == SYSTEM_COLLECTION_IDS.size &&
                starredSpec != null &&
                !starredSpec.isDynamic &&
                starredSpec.role == CollectionRole.LIST.wireValue
        return specsComplete &&
            dao.getExistingEntryIdsIn(SYSTEM_COLLECTION_IDS).size == SYSTEM_COLLECTION_IDS.size
    }

    private suspend fun legacyPlaceholderNeedsWork(legacySpec: CollectionSpecEntity): Boolean =
        when {
            CollectionRole.fromWireValue(legacySpec.role) == CollectionRole.SYSTEM -> {
                true
            }
            dao.countCollectionEntries(LEGACY_PLACEHOLDER_COLLECTION_ID) > 0 -> {
                false
            }
            else -> {
                val gen = dao.getCollectionGenerator(LEGACY_PLACEHOLDER_COLLECTION_ID)
                gen == null || !gen.enabled && gen.currentEntryId.isNullOrBlank()
            }
        }

    override suspend fun drawRandomRemainingId(collectionId: String): String? {
        val remaining = dao.getEligibleDrawEntryIds(collectionId)
        return if (remaining.isEmpty()) null else remaining[random.nextInt(remaining.size)]
    }

    private suspend fun seedSystemSpecs() {
        pruneLegacyPlaceholder()
        val existingSpecs = dao.getAllCollectionSpecs().associateBy { it.collectionId }
        val wasEmptyDatabase = !dao.hasAnyEntries()
        val existingEntryIds = dao.getExistingEntryIdsIn(SYSTEM_COLLECTION_IDS).toHashSet()
        val seedHlc = HlcTimestamp.fromIsoOrEpoch(SEED_EPOCH_ISO, DEFAULT_LOCAL_HLC_NODE).encode()

        val specsToInsert = ArrayList<CollectionSpecEntity>()
        val entriesToInsert = ArrayList<EntryEntity>()
        val identsToInsert = ArrayList<EntryIdentifierEntity>()

        collectManualSystemSpecs(
            existingSpecs = existingSpecs,
            existingEntryIds = existingEntryIds,
            seedHlc = seedHlc,
            specsToInsert = specsToInsert,
            entriesToInsert = entriesToInsert,
            identsToInsert = identsToInsert,
        )
        collectDynamicSystemSpecs(
            existingSpecs = existingSpecs,
            existingEntryIds = existingEntryIds,
            seedHlc = seedHlc,
            specsToInsert = specsToInsert,
            entriesToInsert = entriesToInsert,
            identsToInsert = identsToInsert,
        )

        persistSeedWritesInTx(
            entriesToInsert = entriesToInsert,
            specsToInsert = specsToInsert,
            identsToInsert = identsToInsert,
            wasEmptyDatabase = wasEmptyDatabase,
        )
        if (!wasEmptyDatabase) {
            migrateManualInboxOnce()
            runPodcastRepairsOnce()
            migrateKindListRulesOnce(dao)
        }
    }

    private suspend fun persistSeedWritesInTx(
        entriesToInsert: List<EntryEntity>,
        specsToInsert: List<CollectionSpecEntity>,
        identsToInsert: List<EntryIdentifierEntity>,
        wasEmptyDatabase: Boolean,
    ) {
        val hasWrites =
            entriesToInsert.isNotEmpty() ||
                specsToInsert.isNotEmpty() ||
                identsToInsert.isNotEmpty() ||
                wasEmptyDatabase
        if (!hasWrites) return
        dao.executeInTransaction {
            if (entriesToInsert.isNotEmpty()) {
                dao.upsertEntries(entriesToInsert)
            }
            if (specsToInsert.isNotEmpty()) {
                dao.upsertCollectionSpecs(specsToInsert)
            }
            if (identsToInsert.isNotEmpty()) {
                dao.insertEntryIdentifiersIgnore(identsToInsert)
            }
            if (wasEmptyDatabase) {
                for (flagKey in REQUIRED_REPAIR_FLAGS) {
                    dao.upsertLocalSyncFlag(LocalSyncFlagEntity(flagKey, "1"))
                }
            }
        }
    }

    private suspend fun pruneLegacyPlaceholder() {
        val legacySpec = dao.getCollectionSpecById(LEGACY_PLACEHOLDER_COLLECTION_ID) ?: return
        val memberCount = dao.countCollectionEntries(LEGACY_PLACEHOLDER_COLLECTION_ID)
        val gen = dao.getCollectionGenerator(LEGACY_PLACEHOLDER_COLLECTION_ID)
        val isUnused =
            memberCount == 0 && (gen == null || !gen.enabled && gen.currentEntryId.isNullOrBlank())
        dao.executeInTransaction {
            if (isUnused) {
                dao.deleteEntryCascade(LEGACY_PLACEHOLDER_COLLECTION_ID)
            } else if (CollectionRole.fromWireValue(legacySpec.role) == CollectionRole.SYSTEM) {
                dao.upsertCollectionSpec(legacySpec.copy(role = CollectionRole.LIST.wireValue))
            }
        }
    }

    private fun collectManualSystemSpecs(
        existingSpecs: Map<String, CollectionSpecEntity>,
        existingEntryIds: Set<String>,
        seedHlc: String,
        specsToInsert: MutableList<CollectionSpecEntity>,
        entriesToInsert: MutableList<EntryEntity>,
        identsToInsert: MutableList<EntryIdentifierEntity>,
    ) {
        seedOrUpgradeStarredSpec(
            existingSpecs,
            existingEntryIds,
            seedHlc,
            specsToInsert,
            entriesToInsert,
            identsToInsert,
        )
        if (UP_NEXT_COLLECTION_ID !in existingEntryIds) {
            entriesToInsert.add(
                buildSeededCollectionEntry(UP_NEXT_COLLECTION_ID, UP_NEXT_TITLE, seedHlc)
            )
        }
        if (UP_NEXT_COLLECTION_ID !in existingSpecs) {
            specsToInsert.add(
                CollectionSpecEntity(
                    collectionId = UP_NEXT_COLLECTION_ID,
                    slug = UP_NEXT_SLUG,
                    role = CollectionRole.SYSTEM.wireValue,
                )
            )
            identsToInsert.add(EntryIdentifierEntity("slug", UP_NEXT_SLUG, UP_NEXT_COLLECTION_ID))
        }
        if (WANT_TO_READ_COLLECTION_ID !in existingEntryIds) {
            entriesToInsert.add(
                buildSeededCollectionEntry(WANT_TO_READ_COLLECTION_ID, WANT_TO_READ_TITLE, seedHlc)
            )
        }
        if (WANT_TO_READ_COLLECTION_ID !in existingSpecs) {
            specsToInsert.add(buildWantToReadCollectionSpec())
            identsToInsert.add(
                EntryIdentifierEntity("slug", WANT_TO_READ_SLUG, WANT_TO_READ_COLLECTION_ID)
            )
        }
    }

    private fun seedOrUpgradeStarredSpec(
        existingSpecs: Map<String, CollectionSpecEntity>,
        existingEntryIds: Set<String>,
        seedHlc: String,
        specsToInsert: MutableList<CollectionSpecEntity>,
        entriesToInsert: MutableList<EntryEntity>,
        identsToInsert: MutableList<EntryIdentifierEntity>,
    ) {
        if (STARRED_COLLECTION_ID !in existingEntryIds) {
            entriesToInsert.add(
                buildSeededCollectionEntry(STARRED_COLLECTION_ID, STARRED_TITLE, seedHlc)
            )
        }
        val existingStarred = existingSpecs[STARRED_COLLECTION_ID]
        if (
            existingStarred == null ||
                existingStarred.isDynamic ||
                existingStarred.role != CollectionRole.LIST.wireValue
        ) {
            specsToInsert.add(buildStarredCollectionSpec(existingStarred?.color))
            identsToInsert.add(EntryIdentifierEntity("slug", STARRED_SLUG, STARRED_COLLECTION_ID))
        }
    }

    private suspend fun migrateManualInboxOnce() {
        if (dao.getLocalSyncFlag(FLAG_MIGRATED_MANUAL_WANT_READ) != null) return
        val manualStates = findLegacyManualUnreadStates()
        if (manualStates.isNotEmpty()) {
            promoteManualToWantRead(manualStates)
        }
        dao.upsertLocalSyncFlag(LocalSyncFlagEntity(FLAG_MIGRATED_MANUAL_WANT_READ, "1"))
    }

    private suspend fun runPodcastRepairsOnce() {
        val needsImplicitRepair = dao.getLocalSyncFlag(FLAG_REPAIRED_IMPLICIT_PODCASTS) == null
        val needsAudioDecouple = dao.getLocalSyncFlag(FLAG_DECOUPLED_RSS_AUDIO_ENTRIES) == null
        val needsLegacyPrefsMigration =
            dao.getLocalSyncFlag(FLAG_MIGRATED_PODCAST_PREFS_HLC) == null
        if (!needsImplicitRepair && !needsAudioDecouple && !needsLegacyPrefsMigration) return
        val nowIso = nowUtcIso()
        val nodeId = localPeerIdProvider().ifBlank { DEFAULT_LOCAL_HLC_NODE }
        dao.executeInTransaction {
            if (needsImplicitRepair) {
                repairPodcastDataInTx(dao, nowIso, nodeId)
                dao.upsertLocalSyncFlag(LocalSyncFlagEntity(FLAG_REPAIRED_IMPLICIT_PODCASTS, "1"))
            }
            if (needsAudioDecouple) {
                decoupleRssAudioEntriesInTx(dao, nowIso, nodeId)
                dao.upsertLocalSyncFlag(LocalSyncFlagEntity(FLAG_DECOUPLED_RSS_AUDIO_ENTRIES, "1"))
            }
            if (needsLegacyPrefsMigration) {
                migrateLegacyPodcastPrefsInTx(dao, nodeId)
                dao.upsertLocalSyncFlag(LocalSyncFlagEntity(FLAG_MIGRATED_PODCAST_PREFS_HLC, "1"))
            }
        }
    }

    private suspend fun findLegacyManualUnreadStates():
        List<com.grayvines.roche.data.local.EntryStateEntity> {
        val allStates = dao.getAllEntryStates().filter { it.inboxState == "unread" }
        if (allStates.isEmpty()) return emptyList()
        val feedCollectionIds =
            dao.getAllFeedSources()
                .mapTo(HashSet()) { it.collectionId }
                .apply {
                    dao.getAllCollectionSpecs()
                        .filter { it.role.equals("feed", ignoreCase = true) }
                        .forEach { add(it.collectionId) }
                }
        val specsById = dao.getAllCollectionSpecs().associateBy { it.collectionId }
        val membershipsByEntry = dao.getAllCollectionEntries().groupBy { it.entryId }
        return allStates.filter { state ->
            val entryMemberships = membershipsByEntry[state.entryId].orEmpty()
            entryMemberships.none { mem ->
                mem.collectionId in feedCollectionIds ||
                    isImplicitFeedMembership(mem.collectionId, specsById)
            }
        }
    }

    private fun isImplicitFeedMembership(
        collectionId: String,
        specsById: Map<String, CollectionSpecEntity>,
    ): Boolean = collectionId !in PROTECTED_SYSTEM_COLLECTION_IDS && specsById[collectionId] == null

    private suspend fun promoteManualToWantRead(
        manualStates: List<com.grayvines.roche.data.local.EntryStateEntity>
    ) {
        val nowIso = nowUtcIso()
        val nodeId = localPeerIdProvider().ifBlank { DEFAULT_LOCAL_HLC_NODE }
        dao.executeInTransaction {
            val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
            dao.getEntryById(WANT_TO_READ_COLLECTION_ID)?.let { wantCol ->
                dao.upsertEntry(wantCol.copy(updatedAt = nowIso, hlc = hlc, isLocalDirty = true))
            }
            for (state in manualStates) {
                if (dao.hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, state.entryId) == 0) {
                    dao.upsertCollectionEntry(
                        CollectionEntryEntity(
                            collectionId = WANT_TO_READ_COLLECTION_ID,
                            entryId = state.entryId,
                            position = null,
                            addedAt = nowIso,
                            hlc = hlc,
                            isLocalDirty = true,
                        )
                    )
                }
                val freshState = dao.getEntryStateById(state.entryId) ?: state
                dao.upsertEntryState(
                    freshState.copy(
                        inboxState = "none",
                        updatedAt = nowIso,
                        hlc = hlc,
                        isLocalDirty = true,
                    )
                )
            }
        }
    }

    private fun collectDynamicSystemSpecs(
        existingSpecs: Map<String, CollectionSpecEntity>,
        existingEntryIds: Set<String>,
        seedHlc: String,
        specsToInsert: MutableList<CollectionSpecEntity>,
        entriesToInsert: MutableList<EntryEntity>,
        identsToInsert: MutableList<EntryIdentifierEntity>,
    ) {
        for (kind in EntryKind.systemDynamicKinds) {
            val id = systemCollectionUuid(kind.systemListSlug)
            if (id !in existingEntryIds) {
                entriesToInsert.add(buildSeededCollectionEntry(id, kind.systemListTitle, seedHlc))
            }
            if (id !in existingSpecs) {
                specsToInsert.add(
                    CollectionSpecEntity(
                        collectionId = id,
                        slug = kind.systemListSlug,
                        role = CollectionRole.LIST.wireValue,
                        ruleJson = """{"kind":"${kind.wireValue}"}""",
                    )
                )
                identsToInsert.add(EntryIdentifierEntity("slug", kind.systemListSlug, id))
            }
        }
    }
}

internal suspend fun migrateKindListRulesOnce(dao: RocheDao) {
    if (dao.getLocalSyncFlag(FLAG_MIGRATED_ALL_ENTRIES_DEFAULT_KIND_LISTS) != null) return
    val existingSpecs = dao.getAllCollectionSpecs().associateBy { it.collectionId }
    val specsToUpdate = ArrayList<CollectionSpecEntity>()
    for (kind in EntryKind.systemDynamicKinds) {
        val existing = existingSpecs[systemCollectionUuid(kind.systemListSlug)]
        if (existing != null && parseSimpleConsumedKindRule(existing.ruleJson) == kind) {
            specsToUpdate.add(existing.copy(ruleJson = """{"kind":"${kind.wireValue}"}"""))
        }
    }
    dao.executeInTransaction {
        if (specsToUpdate.isNotEmpty()) {
            dao.upsertCollectionSpecs(specsToUpdate)
        }
        dao.upsertLocalSyncFlag(
            LocalSyncFlagEntity(FLAG_MIGRATED_ALL_ENTRIES_DEFAULT_KIND_LISTS, "1")
        )
    }
}

private const val LEGACY_PLACEHOLDER_COLLECTION_ID = "9eb44de7-bdfb-5bea-85d1-be913c542d8b"
private const val FLAG_MIGRATED_MANUAL_WANT_READ = "migrated_manual_inbox_to_want_read_v1"
private const val FLAG_MIGRATED_ALL_ENTRIES_DEFAULT_KIND_LISTS =
    "migrated_all_entries_default_kind_lists_v1"

private val SYSTEM_COLLECTION_IDS: List<String> =
    listOf(STARRED_COLLECTION_ID, UP_NEXT_COLLECTION_ID, WANT_TO_READ_COLLECTION_ID) +
        EntryKind.systemDynamicKinds.map { systemCollectionUuid(it.systemListSlug) }

private val REQUIRED_REPAIR_FLAGS: List<String> =
    listOf(
        FLAG_MIGRATED_MANUAL_WANT_READ,
        FLAG_REPAIRED_IMPLICIT_PODCASTS,
        FLAG_DECOUPLED_RSS_AUDIO_ENTRIES,
        FLAG_MIGRATED_PODCAST_PREFS_HLC,
        FLAG_MIGRATED_ALL_ENTRIES_DEFAULT_KIND_LISTS,
    )
