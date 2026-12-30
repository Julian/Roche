package com.grayvines.roche.ui

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_SLUG
import com.grayvines.roche.data.RecentEntryCache
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListAppearance
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.loadHomeDomainDataWithStatus
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.testDispatchers
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.catalog.CatalogEntryContextTarget
import com.grayvines.roche.ui.catalog.buildCatalogDetailModel
import com.grayvines.roche.ui.catalog.buildEntryContextState
import com.grayvines.roche.ui.catalog.canRankAppearance
import com.grayvines.roche.ui.catalog.resolveRowCanRank
import com.grayvines.roche.ui.queue.resolvePrioritizeCollectionId
import com.grayvines.roche.ui.ranking.RankSessionAction
import com.grayvines.roche.ui.ranking.RankSessionFeatureModel
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.ModalUiState
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class UnifiedQueuePrioritizeAndStarredGuardTest {
    @TempDir lateinit var tempDir: File

    private lateinit var testDispatcher: TestDispatcher
    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        testDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(testDispatcher)
        env =
            TestRocheEnv(
                tempDir,
                "unified_queue_prioritize_starred.preferences_pb",
                dispatchers = testDispatchers(testDispatcher),
            )
    }

    @AfterEach
    fun tearDown() {
        env.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `Queue Prioritize supports cross-type All and kind-filtered ranking across submit, skip, and resize`() =
        runTest {
            val catalog = env.repository.catalog
            val bookIds =
                (1..4).map { i ->
                    catalog.wantEntry(
                        UpsertCatalogEntryInput(kind = EntryKind.BOOK, title = "Book $i")
                    )
                }
            val movieIds =
                (1..3).map { i ->
                    catalog.wantEntry(
                        UpsertCatalogEntryInput(kind = EntryKind.MOVIE, title = "Movie $i")
                    )
                }
            catalog.wantEntry(
                UpsertCatalogEntryInput(kind = EntryKind.ARTICLE, title = "Solo Essay")
            )

            val messages = mutableListOf<String>()
            val feature =
                RankSessionFeatureModel(
                    scope = this,
                    catalog = catalog,
                    settingsRepository = env.settings,
                    onShowStatusMessage = messages::add,
                    computeDispatcher = testDispatcher,
                )

            // Unfiltered Queue session includes all 8 mixed-kind entries.
            assertTrue(feature.openSession(WANT_TO_READ_COLLECTION_ID, focusEntryId = null))
            val allSession = requireNotNull(feature.session.value)
            assertEquals("Queue", allSession.collectionTitle)
            assertEquals(WANT_TO_READ_COLLECTION_ID, allSession.scopeCollectionId)
            assertNull(allSession.kindFilter)
            assertEquals(8, allSession.collectionMemberCount)
            feature.closeSession()

            // Kind-filtered Queue session for BOOK restricts memberCount, initial cluster, next
            // round, resize, and skip strictly to BOOK while writing to canonical Queue scope.
            assertTrue(
                feature.openSession(
                    collectionIdOrSlug = WANT_TO_READ_COLLECTION_ID,
                    focusEntryId = null,
                    kindFilter = EntryKind.BOOK,
                )
            )
            val bookSession = requireNotNull(feature.session.value)
            assertEquals("Queue · Books", bookSession.collectionTitle)
            assertEquals(WANT_TO_READ_COLLECTION_ID, bookSession.scopeCollectionId)
            assertEquals(EntryKind.BOOK, bookSession.kindFilter)
            assertEquals(4, bookSession.collectionMemberCount)
            assertTrue(bookSession.cluster.all { it.kind == EntryKind.BOOK })
            assertTrue(bookSession.cluster.all { it.entryId in bookIds })

            // Resize to 2 -> still strictly BOOK.
            feature.setClusterSize(clusterSize = 2, reloadCluster = true)
            val resized = requireNotNull(feature.session.value)
            assertEquals(2, resized.cluster.size)
            assertTrue(resized.cluster.all { it.kind == EntryKind.BOOK })

            // Skip -> still strictly BOOK.
            feature.skipCluster()
            val skipped = requireNotNull(feature.session.value)
            assertTrue(skipped.cluster.isNotEmpty())
            assertTrue(skipped.cluster.all { it.kind == EntryKind.BOOK })

            // Submit comparison -> persists under WANT_TO_READ_COLLECTION_ID and next round stays
            // BOOK.
            val ordering = skipped.cluster.map { listOf(it.entryId) }
            feature.submitCluster(ordering)
            val comps =
                env.database.dao().getScopedComparisonsIn(listOf(WANT_TO_READ_COLLECTION_ID))
            assertEquals(1, comps.size)
            feature.session.value?.let { next ->
                assertTrue(next.cluster.all { it.kind == EntryKind.BOOK })
                assertTrue(next.cluster.none { it.entryId in movieIds })
            }
            feature.closeSession()

            // Filtered kind with only 1 entry cannot open a prioritize session.
            assertFalse(
                feature.openSession(
                    collectionIdOrSlug = WANT_TO_READ_COLLECTION_ID,
                    focusEntryId = null,
                    kindFilter = EntryKind.ARTICLE,
                )
            )
            assertNull(feature.session.value)
        }

    @Test
    fun `resolvePrioritizeCollectionId checks active kind filter count cleanly`() {
        val queue =
            CatalogListSummary(
                collectionId = WANT_TO_READ_COLLECTION_ID,
                slug = WANT_TO_READ_SLUG,
                title = "Queue",
                isDynamic = false,
                role = CollectionRole.WANT,
                entryCount = 5,
                isPriorityScoped = true,
            )
        val kindCounts = listOf(EntryKind.BOOK to 3, EntryKind.ARTICLE to 1, EntryKind.VIDEO to 1)
        assertEquals(
            WANT_TO_READ_COLLECTION_ID,
            resolvePrioritizeCollectionId(queue, entriesCount = 5, isLoadingQueue = false),
        )
        assertEquals(
            WANT_TO_READ_COLLECTION_ID,
            resolvePrioritizeCollectionId(
                activeQueue = queue,
                entriesCount = 5,
                isLoadingQueue = false,
                selectedKind = EntryKind.BOOK,
                kindCounts = kindCounts,
            ),
        )
        assertNull(
            resolvePrioritizeCollectionId(
                activeQueue = queue,
                entriesCount = 5,
                isLoadingQueue = false,
                selectedKind = EntryKind.ARTICLE,
                kindCounts = kindCounts,
            )
        )
    }

    @Test
    fun `Home Queue widget preserves addedAt DESC across mixed kinds even with EP priority comparisons`() =
        runTest {
            val catalog = env.repository.catalog
            val dao = env.database.dao()
            catalog.ensureSystemSeeded()
            val artId =
                catalog.upsertEntry(
                    UpsertCatalogEntryInput(kind = EntryKind.ARTICLE, title = "Essay")
                )
            val bookId =
                catalog.upsertEntry(
                    UpsertCatalogEntryInput(kind = EntryKind.BOOK, title = "Piranesi")
                )
            val videoId =
                catalog.upsertEntry(UpsertCatalogEntryInput(kind = EntryKind.VIDEO, title = "Talk"))

            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    WANT_TO_READ_COLLECTION_ID,
                    artId,
                    addedAt = "2026-12-01T10:00:00Z",
                )
            )
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    WANT_TO_READ_COLLECTION_ID,
                    bookId,
                    addedAt = "2026-12-02T10:00:00Z",
                )
            )
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    WANT_TO_READ_COLLECTION_ID,
                    videoId,
                    addedAt = "2026-12-03T10:00:00Z",
                )
            )
            // Rank oldest item highest in Queue EP priority.
            catalog.recordComparison(
                ordering = listOf(listOf(artId), listOf(bookId), listOf(videoId)),
                scopeCollectionId = WANT_TO_READ_COLLECTION_ID,
            )
            catalog.prewarmEpInBackgroundIfNeeded()

            val loaded = loadHomeDomainDataWithStatus(dao, catalog, RecentEntryCache())
            assertEquals(
                listOf(videoId, bookId, artId),
                loaded.data.catalog.wantToReadPreview.map { it.entry.id },
            )
            assertEquals(3, loaded.data.catalog.wantItemCount)
        }

    @Test
    fun `Starred ranking is blocked across session, context sheet, detail appearance, and list rows`() =
        runTest {
            val catalog = env.repository.catalog
            val bookA =
                catalog.logEntry(
                    UpsertCatalogEntryInput(kind = EntryKind.BOOK, title = "Dune"),
                    ConsumptionStatus.CONSUMED,
                )
            val bookB =
                catalog.logEntry(
                    UpsertCatalogEntryInput(kind = EntryKind.BOOK, title = "Hyperion"),
                    ConsumptionStatus.CONSUMED,
                )
            catalog.addCollectionEntry(STARRED_COLLECTION_ID, bookA)
            catalog.addCollectionEntry(STARRED_COLLECTION_ID, bookB)

            // 1. RankSessionFeatureModel rejects STARRED_COLLECTION_ID and "starred" slug.
            val messages = mutableListOf<String>()
            val feature =
                RankSessionFeatureModel(
                    scope = this,
                    catalog = catalog,
                    settingsRepository = env.settings,
                    onShowStatusMessage = messages::add,
                    computeDispatcher = testDispatcher,
                )
            assertFalse(feature.openSession(STARRED_COLLECTION_ID, focusEntryId = null))
            assertFalse(feature.openSession("starred", focusEntryId = bookA))
            feature.startSession(STARRED_COLLECTION_ID, focusEntryId = null)
            assertNull(feature.session.value)
            assertTrue(messages.any { it.contains("Starred", ignoreCase = true) })

            // 2. Context sheet blocks ranking for Starred even if target/sourceList has >= 2 items.
            val starredSummary =
                CatalogListSummary(
                    collectionId = STARRED_COLLECTION_ID,
                    slug = "starred",
                    title = "Starred",
                    isDynamic = false,
                    role = CollectionRole.LIST,
                    entryCount = 2,
                    isPriorityScoped = false,
                )
            val sampleEntry =
                CatalogEntryItem(
                    id = bookA,
                    kind = EntryKind.BOOK,
                    title = "Dune",
                    creators = listOf("Frank Herbert"),
                    url = null,
                    publishedAt = null,
                    releaseYear = 1965,
                    thumbnailUrl = null,
                    summary = null,
                    identifiers = emptyList(),
                )
            val ctxState =
                buildEntryContextState(
                    target =
                        CatalogEntryContextTarget(
                            entry = sampleEntry,
                            sourceCollectionId = STARRED_COLLECTION_ID,
                            sourceCollectionTitle = "Starred",
                            canModifySourceList = false,
                            canRankInSourceList = true,
                        ),
                    state =
                        ModalUiState(
                            catalog =
                                CatalogSnapshot(
                                    lists = listOf(starredSummary),
                                    starredEntryIds = setOf(bookA, bookB),
                                )
                        ),
                )
            assertFalse(ctxState.canRankInSourceList)

            // 3. Detail appearance and row rank helper both reject STARRED_COLLECTION_ID.
            val starredAppearance =
                CatalogListAppearance(
                    collectionId = STARRED_COLLECTION_ID,
                    title = "Starred",
                    rank = 1,
                    totalCount = 2,
                    tier = 'S',
                    isDynamic = false,
                )
            val booksAppearance =
                CatalogListAppearance(
                    collectionId = "col-books",
                    title = "Books",
                    rank = 1,
                    totalCount = 2,
                    tier = 'S',
                    isDynamic = true,
                )
            assertFalse(canRankAppearance(starredAppearance))
            assertTrue(canRankAppearance(booksAppearance))

            val unrankedRow =
                RankedCatalogEntry(
                    entry = sampleEntry,
                    rank = 1,
                    mean = 0.0,
                    variance = 1.0,
                    scoreOutOfTen = 5.0,
                    tier = null,
                    isUnranked = true,
                )
            assertFalse(
                resolveRowCanRank(
                    item = unrankedRow,
                    collectionState =
                        CatalogCollectionUiState(
                            collectionId = STARRED_COLLECTION_ID,
                            totalCount = 2,
                            isLoaded = true,
                        ),
                    activeList = starredSummary,
                    canRankInList = true,
                )
            )

            // 4. Detail primaryAppearance prefers Books over Starred when entry is in both.
            val vm = MainViewModel(env.repository, env.settings)
            val detailJob = launch(testDispatcher) { vm.catalogDetailState.collect {} }
            try {
                vm.dispatch(MainAction.OpenCatalogDetail(bookA))
                val detail = vm.catalogDetailState.first { it.catalogDetail?.entry?.id == bookA }
                val detailModel = requireNotNull(buildCatalogDetailModel(bookA, detail))
                assertNotNull(detailModel.primaryAppearance)
                assertTrue(detailModel.primaryAppearance!!.collectionId != STARRED_COLLECTION_ID)
            } finally {
                detailJob.cancel()
                vm.playerController.releaseController()
                runBlocking { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
            }

            // Ensure RankSessionAction.StartSession preserves kindFilter cleanly.
            val startAction =
                RankSessionAction.StartSession(
                    collectionIdOrSlug = WANT_TO_READ_COLLECTION_ID,
                    kindFilter = EntryKind.BOOK,
                )
            assertEquals(EntryKind.BOOK, startAction.kindFilter)
        }
}
