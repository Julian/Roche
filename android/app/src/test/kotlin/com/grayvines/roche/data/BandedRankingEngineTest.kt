package com.grayvines.roche.data

import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ranking.EpRankingEngine
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val BANDED_TEST_TS = "2026-06-01T12:00:00Z"
private const val BANDED_TEST_HLC = "001795500000000-0000-test"
private const val MANUAL_MIX_COL_ID = "col-banded-mix"
private const val MANUAL_GEN_COL_ID = "col-banded-gen"

class BandedRankingEngineTest {
    private var managedDbOrNull: ManagedTestDatabase? = null
    private val database: RocheDatabase
        get() = (managedDbOrNull ?: ManagedTestDatabase().also { managedDbOrNull = it }).database

    @AfterEach
    fun tearDown() {
        managedDbOrNull?.close()
        managedDbOrNull = null
    }

    @Test
    fun `large dynamic kind collection paginates tiers with ordinal ranks and settles across bands`() =
        runTest {
            val catalog = CatalogStore(database)
            catalog.ensureSystemSeeded()
            seedLargeConsumedBooks(count = 512)
            // book-001 > book-002 (mean 0.0 => bandZeroCompared) > book-003 (below zero)
            catalog.recordComparison(
                listOf(listOf("book-001"), listOf("book-002"), listOf("book-003"))
            )

            val page1 = catalog.loadCollectionPage("books", limit = 10, offset = 0)
            assertEquals(512, page1.totalCount)
            assertEquals("book-001", page1.entries.first().entry.id)
            assertEquals(1, page1.entries.first().rank)
            assertTrue(page1.hasMore)

            val tailPage = catalog.loadCollectionPage("books", limit = 10, offset = 505)
            assertEquals("book-003", tailPage.entries.last().entry.id)
            assertEquals(512, tailPage.entries.last().rank)
            assertFalse(tailPage.hasMore)

            verifyDynamicTierFiltering(
                catalog,
                page1.entries.first().tier,
                tailPage.entries.last().tier,
            )
            verifyDynamicBandSettlements(catalog)
        }

    @Test
    fun `large dynamic kind collection selects rank cluster respecting focus and exclusions`() =
        runTest {
            val catalog = CatalogStore(database)
            catalog.ensureSystemSeeded()
            seedLargeConsumedBooks(count = 510)
            catalog.recordComparison(listOf(listOf("book-001"), listOf("book-002")))

            val excluded = setOf("book-003", "book-004")
            val cluster =
                catalog.selectNextRankCluster(
                    collectionIdOrSlug = "books",
                    focusEntryId = "book-005",
                    excludedOpponentIds = excluded,
                )
            assertTrue(cluster.size >= EpRankingEngine.MIN_K)
            assertTrue(cluster.any { it.entryId == "book-005" })
            assertTrue(cluster.none { it.entryId in excluded })
        }

    @Test
    fun `large multi-kind manual collection filters kinds settles zero band with tie breaks and draws cluster`() =
        runTest {
            val catalog = CatalogStore(database)
            catalog.ensureSystemSeeded()
            seedLargeManualMixedCollection(bookCount = 505, movieCount = 8)
            // mix-b-001 > mix-b-002 (mean 0.0 => bandZeroCompared) > mix-b-003 (below zero)
            catalog.recordComparison(
                listOf(listOf("mix-b-001"), listOf("mix-b-002"), listOf("mix-b-003"))
            )

            val moviesOnly =
                catalog.loadCollectionPage(
                    MANUAL_MIX_COL_ID,
                    kindFilters = setOf(EntryKind.MOVIE),
                    limit = 20,
                )
            assertEquals(513, moviesOnly.totalCount)
            assertEquals(8, moviesOnly.filteredTotalCount)
            assertEquals((1..8).toList(), moviesOnly.entries.map { it.rank })
            assertTrue(moviesOnly.entries.all { it.entry.kind == EntryKind.MOVIE })

            val noMatch =
                catalog.loadCollectionPage(
                    MANUAL_MIX_COL_ID,
                    kindFilters = setOf(EntryKind.GAME),
                    limit = 20,
                )
            assertEquals(0, noMatch.filteredTotalCount)
            assertTrue(noMatch.entries.isEmpty())
            assertFalse(noMatch.hasMore)

            verifyManualZeroBandAndCluster(catalog)
        }

    @Test
    fun `large generator manual collection restricts pagination and settlement to consumed members`() =
        runTest {
            val catalog = CatalogStore(database)
            catalog.ensureSystemSeeded()
            seedGeneratorManualCollection(consumedCount = 505, unconsumedCount = 10)

            val page = catalog.loadCollectionPage(MANUAL_GEN_COL_ID, limit = 10, offset = 0)
            assertEquals(505, page.totalCount)
            assertEquals(505, page.filteredTotalCount)
            assertEquals(10, page.entries.size)

            assertNull(catalog.resolveEntrySettlement("gen-unconsumed-001", MANUAL_GEN_COL_ID))
            val consumedSettlement =
                checkNotNull(catalog.resolveEntrySettlement("gen-consumed-001", MANUAL_GEN_COL_ID))
            assertEquals(1, consumedSettlement.rank)
            assertEquals(505, consumedSettlement.totalCount)
        }

    @Test
    fun `large priority scoped collection omits tier labels and uses scoped comparisons`() =
        runTest {
            val catalog = CatalogStore(database)
            catalog.ensureSystemSeeded()
            val entries = (1..510).map { i -> bandedEntry("up", i, EntryKind.BOOK) }
            val memberships = entries.map { entry ->
                CollectionEntryEntity(UP_NEXT_COLLECTION_ID, entry.id, addedAt = BANDED_TEST_TS)
            }
            database.inWriteTx {
                database.catalogEntryDao().upsertEntries(entries)
                database.collectionDao().upsertCollectionEntries(memberships)
            }
            catalog.recordComparison(
                ordering = listOf(listOf("up-001"), listOf("up-002")),
                scopeCollectionId = UP_NEXT_COLLECTION_ID,
            )

            val page = catalog.loadCollectionPage(UP_NEXT_COLLECTION_ID, limit = 5, offset = 0)
            assertEquals(510, page.totalCount)
            assertEquals(emptyMap<Char, Int>(), page.tierCounts)
            assertEquals("up-001", page.entries.first().entry.id)
            assertNull(page.entries.first().tier)

            val settlement = catalog.resolveEntrySettlement("up-002", UP_NEXT_COLLECTION_ID)
            assertNotNull(settlement)
            assertEquals(2, settlement!!.rank)
            assertEquals(2, settlement.comparedCount)
            assertEquals(510, settlement.totalCount)
            assertTrue(settlement.isCompared)
            assertNull(settlement.tier)
            assertEquals(listOf("up-001", "up-002"), settlement.neighbors.map { it.entry.id })
        }

    private suspend fun verifyDynamicTierFiltering(
        catalog: CatalogStore,
        topTier: Char?,
        bottomTier: Char?,
    ) {
        val resolvedTop = checkNotNull(topTier)
        val resolvedBottom = checkNotNull(bottomTier)
        val bottomOnly =
            catalog.loadCollectionPage("books", tierFilter = resolvedBottom, limit = 10)
        assertEquals(1, bottomOnly.filteredTotalCount)
        assertEquals("book-003", bottomOnly.entries.single().entry.id)
        assertEquals(1, bottomOnly.entries.single().rank)

        // Zero-band items receive the default tier (distinct from top/bottom singletons).
        val zeroSample = catalog.loadCollectionPage("books", limit = 1, offset = 1)
        val defaultTier = checkNotNull(zeroSample.entries.single().tier)
        val defaultTierPage =
            catalog.loadCollectionPage("books", tierFilter = defaultTier, limit = 15, offset = 0)
        assertTrue(defaultTierPage.filteredTotalCount >= 509)
        assertTrue(defaultTierPage.entries.all { it.tier == defaultTier })
        assertEquals((1..15).toList(), defaultTierPage.entries.map { it.rank })
        assertTrue(
            defaultTier != resolvedTop || defaultTierPage.entries.first().entry.id == "book-001"
        )
    }

    private suspend fun verifyDynamicBandSettlements(catalog: CatalogStore) {
        // Compared items rank and neighbor strictly within the compared pool (1..3 of 3 ranked).
        val topSettlement = checkNotNull(catalog.resolveEntrySettlement("book-001", "books"))
        assertEquals(1, topSettlement.rank)
        assertEquals(3, topSettlement.comparedCount)
        assertEquals(512, topSettlement.totalCount)
        assertTrue(topSettlement.isCompared)
        assertEquals(listOf("book-001", "book-002"), topSettlement.neighbors.map { it.entry.id })

        // bandZeroCompared item ("book-002", mean 0.0) neighbors only compared items ("book-001",
        // "book-003"), never unranked alphabetical items.
        val zeroCompared = checkNotNull(catalog.resolveEntrySettlement("book-002", "books"))
        assertEquals(2, zeroCompared.rank)
        assertEquals(3, zeroCompared.comparedCount)
        assertTrue(zeroCompared.isCompared)
        assertEquals(
            listOf("book-001", "book-002", "book-003"),
            zeroCompared.neighbors.map { it.entry.id },
        )

        // Uncompared zero-band item ("book-512") is marked uncompared and keeps full-list band
        // position.
        val lastZero = checkNotNull(catalog.resolveEntrySettlement("book-512", "books"))
        assertFalse(lastZero.isCompared)
        assertEquals(3, lastZero.comparedCount)
        assertEquals(511, lastZero.rank)
        assertEquals(
            listOf("book-511", "book-512", "book-003"),
            lastZero.neighbors.map { it.entry.id },
        )

        val bottomSettlement = checkNotNull(catalog.resolveEntrySettlement("book-003", "books"))
        assertEquals(3, bottomSettlement.rank)
        assertEquals(3, bottomSettlement.comparedCount)
        assertEquals(512, bottomSettlement.totalCount)
        assertTrue(bottomSettlement.isCompared)
        assertEquals(listOf("book-002", "book-003"), bottomSettlement.neighbors.map { it.entry.id })
    }

    private suspend fun verifyManualZeroBandAndCluster(catalog: CatalogStore) {
        // mix-b-002 is bandZeroCompared at first zero-band slot; transitions to bandAbove
        // ("mix-b-001").
        val midZero = checkNotNull(catalog.resolveEntrySettlement("mix-b-002", MANUAL_MIX_COL_ID))
        assertEquals(2, midZero.rank)
        assertEquals("mix-b-001", midZero.neighbors.first().entry.id)
        assertEquals("mix-b-002", midZero.neighbors[1].entry.id)

        // Two movies share case-insensitive title "same title" so SQLite LOWER(title), id orders
        // them.
        val tieA = checkNotNull(catalog.resolveEntrySettlement("mix-m-001", MANUAL_MIX_COL_ID))
        val tieB = checkNotNull(catalog.resolveEntrySettlement("mix-m-002", MANUAL_MIX_COL_ID))
        assertEquals(tieA.rank + 1, tieB.rank)
        assertEquals("mix-m-002", tieA.neighbors.last().entry.id)
        assertEquals("mix-m-001", tieB.neighbors.first().entry.id)

        val excluded = setOf("mix-b-004", "mix-b-005")
        val cluster =
            catalog.selectNextRankCluster(
                collectionIdOrSlug = MANUAL_MIX_COL_ID,
                focusEntryId = "mix-b-006",
                excludedOpponentIds = excluded,
            )
        assertTrue(cluster.size >= EpRankingEngine.MIN_K)
        assertTrue(cluster.any { it.entryId == "mix-b-006" })
        assertTrue(cluster.none { it.entryId in excluded })
    }

    private suspend fun seedLargeConsumedBooks(count: Int) {
        val entries = (1..count).map { i -> bandedEntry("book", i, EntryKind.BOOK) }
        val logs = entries.map(::consumedLog)
        database.inWriteTx {
            database.catalogEntryDao().upsertEntries(entries)
            database.diaryDao().insertConsumptionLogsIgnore(logs)
        }
    }

    private suspend fun seedLargeManualMixedCollection(bookCount: Int, movieCount: Int) {
        val colEntry =
            EntryEntity(
                id = MANUAL_MIX_COL_ID,
                kind = EntryKind.COLLECTION.wireValue,
                title = "Banded Mixed List",
                createdAt = BANDED_TEST_TS,
                updatedAt = BANDED_TEST_TS,
                hlc = BANDED_TEST_HLC,
            )
        val colSpec =
            CollectionSpecEntity(
                collectionId = MANUAL_MIX_COL_ID,
                slug = "banded-mix",
                role = CollectionRole.LIST.wireValue,
            )
        val books = (1..bookCount).map { i -> bandedEntry("mix-b", i, EntryKind.BOOK) }
        val movies =
            (1..movieCount).map { i ->
                val title =
                    when (i) {
                        1 -> "Same Title"
                        2 -> "same title"
                        else -> "Zed Movie %03d".format(i)
                    }
                bandedEntry("mix-m", i, EntryKind.MOVIE, titleOverride = title)
            }
        val members = books + movies
        database.inWriteTx {
            database.catalogEntryDao().upsertEntries(listOf(colEntry) + members)
            database.collectionDao().upsertCollectionSpec(colSpec)
            database
                .collectionDao()
                .upsertCollectionEntries(
                    members.map {
                        CollectionEntryEntity(MANUAL_MIX_COL_ID, it.id, addedAt = BANDED_TEST_TS)
                    }
                )
        }
    }

    private suspend fun seedGeneratorManualCollection(
        consumedCount: Int,
        unconsumedCount: Int,
    ) {
        val colEntry =
            EntryEntity(
                id = MANUAL_GEN_COL_ID,
                kind = EntryKind.COLLECTION.wireValue,
                title = "Banded Generator Pool",
                createdAt = BANDED_TEST_TS,
                updatedAt = BANDED_TEST_TS,
                hlc = BANDED_TEST_HLC,
            )
        val colSpec =
            CollectionSpecEntity(
                collectionId = MANUAL_GEN_COL_ID,
                slug = "banded-gen",
                role = CollectionRole.LIST.wireValue,
            )
        val consumed =
            (1..consumedCount).map { i -> bandedEntry("gen-consumed", i, EntryKind.BOOK) }
        val unconsumed =
            (1..unconsumedCount).map { i -> bandedEntry("gen-unconsumed", i, EntryKind.BOOK) }
        val allMembers = consumed + unconsumed
        database.inWriteTx {
            database.catalogEntryDao().upsertEntries(listOf(colEntry) + allMembers)
            database.collectionDao().upsertCollectionSpec(colSpec)
            database
                .collectionDao()
                .upsertCollectionGenerator(
                    CollectionGeneratorEntity(
                        collectionId = MANUAL_GEN_COL_ID,
                        enabled = true,
                        currentEntryId = unconsumed.first().id,
                        drawnAt = BANDED_TEST_TS,
                        updatedAt = BANDED_TEST_TS,
                        hlc = BANDED_TEST_HLC,
                    )
                )
            database
                .collectionDao()
                .upsertCollectionEntries(
                    allMembers.map {
                        CollectionEntryEntity(MANUAL_GEN_COL_ID, it.id, addedAt = BANDED_TEST_TS)
                    }
                )
            database.diaryDao().insertConsumptionLogsIgnore(consumed.map(::consumedLog))
        }
    }
}

private fun bandedEntry(
    prefix: String,
    index: Int,
    kind: EntryKind,
    titleOverride: String? = null,
): EntryEntity {
    val padded = "%03d".format(index)
    return EntryEntity(
        id = "$prefix-$padded",
        kind = kind.wireValue,
        title = titleOverride ?: "Banded $prefix $padded",
        createdAt = BANDED_TEST_TS,
        updatedAt = BANDED_TEST_TS,
        hlc = BANDED_TEST_HLC,
    )
}

private fun consumedLog(entry: EntryEntity): ConsumptionLogEntity =
    ConsumptionLogEntity(
        id = "log-${entry.id}",
        entryId = entry.id,
        ts = BANDED_TEST_TS,
        status = "consumed",
        createdAt = BANDED_TEST_TS,
        hlc = BANDED_TEST_HLC,
    )
