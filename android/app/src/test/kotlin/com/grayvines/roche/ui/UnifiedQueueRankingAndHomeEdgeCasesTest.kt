package com.grayvines.roche.ui

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_SLUG
import com.grayvines.roche.core.WANT_TO_READ_TITLE
import com.grayvines.roche.core.systemCollectionUuid
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.catalog.resolveImplicitWantKindFilter
import com.grayvines.roche.data.testDispatchers
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.catalog.buildEntryContextState
import com.grayvines.roche.ui.catalog.resolveCanRankList
import com.grayvines.roche.ui.catalog.resolveRowCanRank
import com.grayvines.roche.ui.home.buildHomeWantContextTarget
import com.grayvines.roche.ui.home.formatHomeWantMeta
import com.grayvines.roche.ui.queue.openWantQueueContextSheet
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
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class UnifiedQueueRankingAndHomeEdgeCasesTest {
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
                "unified_queue_edge_cases.preferences_pb",
                dispatchers = testDispatchers(testDispatcher),
            )
    }

    @AfterEach
    fun tearDown() {
        env.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `focused Queue session supports matching kindFilter, settlement, undo, finishEarly, and rejects wrong kindFilter`() =
        runTest {
            val catalog = env.repository.catalog
            val bookIds =
                (1..3).map { i ->
                    catalog.wantEntry(
                        UpsertCatalogEntryInput(kind = EntryKind.BOOK, title = "Book $i")
                    )
                }
            (1..2).forEach { i ->
                catalog.wantEntry(
                    UpsertCatalogEntryInput(kind = EntryKind.MOVIE, title = "Movie $i")
                )
            }

            val messages = mutableListOf<String>()
            val feature =
                RankSessionFeatureModel(
                    scope = this,
                    catalog = catalog,
                    settingsRepository = env.settings,
                    onShowStatusMessage = messages::add,
                    computeDispatcher = testDispatcher,
                )

            // Wrong kindFilter for a focused Book fails cleanly.
            assertFalse(
                feature.openSession(
                    collectionIdOrSlug = WANT_TO_READ_COLLECTION_ID,
                    focusEntryId = bookIds[0],
                    kindFilter = EntryKind.MOVIE,
                )
            )
            assertNull(feature.session.value)

            // Matching kindFilter scopes cluster, settlement title, neighbors, undo, and
            // finishEarly.
            assertTrue(
                feature.openSession(
                    collectionIdOrSlug = WANT_TO_READ_COLLECTION_ID,
                    focusEntryId = bookIds[0],
                    kindFilter = EntryKind.BOOK,
                )
            )
            val opened = requireNotNull(feature.session.value)
            assertEquals("Queue · Books", opened.collectionTitle)
            assertTrue(opened.cluster.any { it.entryId == bookIds[0] })
            assertTrue(opened.cluster.all { it.kind == EntryKind.BOOK })

            val ordering = opened.cluster.map { listOf(it.entryId) }
            feature.submitCluster(ordering)
            feature.undoLastRound()
            val afterUndo = requireNotNull(feature.session.value)
            assertEquals(EntryKind.BOOK, afterUndo.kindFilter)
            assertEquals(0, afterUndo.roundIndex)

            feature.submitCluster(ordering)
            feature.finishEarly()
            val settled = requireNotNull(feature.session.value?.settlement)
            assertEquals("Queue · Books", settled.collectionTitle)
            assertEquals(3, settled.totalCount)
            assertTrue(settled.neighbors.all { it.entry.id in bookIds })
        }

    @Test
    fun `legacy want UUID resolves implicit EntryKind filter in Queue ranking`() = runTest {
        val wantMoviesId = systemCollectionUuid("want:movies")
        assertEquals(EntryKind.MOVIE, resolveImplicitWantKindFilter(wantMoviesId))
        assertEquals(EntryKind.BOOK, resolveImplicitWantKindFilter("want:read_books"))
        assertNull(resolveImplicitWantKindFilter(WANT_TO_READ_COLLECTION_ID))

        val catalog = env.repository.catalog
        val movIds =
            (1..3).map { i ->
                catalog.wantEntry(
                    UpsertCatalogEntryInput(kind = EntryKind.MOVIE, title = "Movie $i")
                )
            }
        catalog.wantEntry(UpsertCatalogEntryInput(kind = EntryKind.BOOK, title = "Book 1"))

        val feature =
            RankSessionFeatureModel(
                scope = this,
                catalog = catalog,
                settingsRepository = env.settings,
                onShowStatusMessage = {},
                computeDispatcher = testDispatcher,
            )
        assertTrue(feature.openSession(wantMoviesId, focusEntryId = null))
        val session = requireNotNull(feature.session.value)
        assertEquals(EntryKind.MOVIE, session.kindFilter)
        assertEquals("Queue · Movies", session.collectionTitle)
        assertEquals(3, session.collectionMemberCount)
        assertTrue(session.cluster.all { it.entryId in movIds })
    }

    @Test
    fun `mixed-kind custom manual list rejects unfocused unfiltered rank, allows kind-filtered rank, and auto-scopes focused rank`() =
        runTest {
            val catalog = env.repository.catalog
            val mixedListId = catalog.createCustomList("Favorites")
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
            val movieA =
                catalog.logEntry(
                    UpsertCatalogEntryInput(kind = EntryKind.MOVIE, title = "Stalker"),
                    ConsumptionStatus.CONSUMED,
                )
            val movieB =
                catalog.logEntry(
                    UpsertCatalogEntryInput(kind = EntryKind.MOVIE, title = "Solaris"),
                    ConsumptionStatus.CONSUMED,
                )
            for (id in listOf(bookA, bookB, movieA, movieB)) {
                catalog.addCollectionEntry(mixedListId, id)
            }

            val messages = mutableListOf<String>()
            val feature =
                RankSessionFeatureModel(
                    scope = this,
                    catalog = catalog,
                    settingsRepository = env.settings,
                    onShowStatusMessage = messages::add,
                    computeDispatcher = testDispatcher,
                )

            // 1. Unfiltered, unfocused startSession rejected with clear status message.
            feature.startSession(mixedListId, focusEntryId = null)
            assertNull(feature.session.value)
            assertEquals(listOf("Filter by Media Type to rank a mixed-kind list"), messages)

            // 2. Kind-filtered openSession succeeds with kind-scoped title and candidates.
            assertTrue(
                feature.openSession(
                    collectionIdOrSlug = mixedListId,
                    focusEntryId = null,
                    kindFilter = EntryKind.BOOK,
                )
            )
            val filtered = requireNotNull(feature.session.value)
            assertEquals("Favorites · Books", filtered.collectionTitle)
            assertEquals(EntryKind.BOOK, filtered.kindFilter)
            assertTrue(filtered.cluster.all { it.kind == EntryKind.BOOK })
            feature.closeSession()

            // 3. Focused openSession auto-scopes to focused entry's EntryKind.
            assertTrue(feature.openSession(collectionIdOrSlug = mixedListId, focusEntryId = movieA))
            val focused = requireNotNull(feature.session.value)
            assertEquals("Favorites · Movies", focused.collectionTitle)
            assertEquals(EntryKind.MOVIE, focused.kindFilter)
            assertTrue(focused.cluster.all { it.kind == EntryKind.MOVIE })
            assertTrue(focused.cluster.any { it.entryId == movieA })
            feature.closeSession()

            // 4. UI helpers resolveCanRankList & resolveRowCanRank mirror mixed-kind guard.
            val mixedSummary =
                CatalogListSummary(
                    collectionId = mixedListId,
                    slug = "custom:favorites",
                    title = "Favorites",
                    isDynamic = false,
                    role = CollectionRole.LIST,
                    entryCount = 3,
                    isPriorityScoped = false,
                )
            val mixedState =
                CatalogCollectionUiState(
                    collectionId = mixedListId,
                    totalCount = 3,
                    kindCounts = listOf(EntryKind.BOOK to 2, EntryKind.MOVIE to 1),
                    isLoaded = true,
                )
            assertFalse(resolveCanRankList(mixedSummary, mixedState))
            assertTrue(
                resolveCanRankList(mixedSummary, mixedState.copy(selectedKind = EntryKind.BOOK))
            )
            assertFalse(
                resolveCanRankList(mixedSummary, mixedState.copy(selectedKind = EntryKind.MOVIE))
            )
            val bookRow = sampleRanked(bookA, EntryKind.BOOK, "Dune")
            val movieRow = sampleRanked(movieA, EntryKind.MOVIE, "Stalker")
            assertTrue(resolveRowCanRank(bookRow, mixedState, mixedSummary, canRankInList = false))
            assertFalse(
                resolveRowCanRank(movieRow, mixedState, mixedSummary, canRankInList = false)
            )
        }

    @Test
    fun `Starred tab FAB quick-log and single-item custom list quick-log fall back to kind system list`() =
        runTest {
            val catalog = env.repository.catalog
            catalog.logEntry(
                UpsertCatalogEntryInput(kind = EntryKind.BOOK, title = "Existing Book"),
                ConsumptionStatus.CONSUMED,
            )
            val tinyListId = catalog.createCustomList("Tiny Shelf")

            val vm = MainViewModel(env.repository, env.settings)
            val rankJob = launch(testDispatcher) { vm.rankSessionState.collect {} }
            try {
                // Starred FAB quick-log with rankAfterLog = true must rank in "books", not Starred.
                vm.dispatch(
                    MainAction.SubmitQuickLog(
                        kind = EntryKind.BOOK,
                        title = "Starred New Book",
                        creatorsCsv = "Ursula K. Le Guin",
                        releaseYear = 1969,
                        status = ConsumptionStatus.CONSUMED,
                        notes = "",
                        addToWant = false,
                        rankAfterLog = true,
                        targetCollectionId = STARRED_COLLECTION_ID,
                    )
                )
                val starredLogSession = vm.rankSessionState.first { it != null }!!
                assertEquals("books", starredLogSession.collectionIdOrSlug)
                assertTrue(starredLogSession.scopeCollectionId != STARRED_COLLECTION_ID)
                vm.dispatchRank(RankSessionAction.Close)
                vm.rankSessionState.first { it == null }

                // Custom list with only 1 logged item falls back to "books" system list too.
                vm.dispatch(
                    MainAction.SubmitQuickLog(
                        kind = EntryKind.BOOK,
                        title = "Tiny Shelf First Book",
                        creatorsCsv = "Gene Wolfe",
                        releaseYear = 1980,
                        status = ConsumptionStatus.CONSUMED,
                        notes = "",
                        addToWant = false,
                        rankAfterLog = true,
                        targetCollectionId = tinyListId,
                    )
                )
                val fallbackSession = vm.rankSessionState.first { it != null }!!
                assertEquals("books", fallbackSession.collectionIdOrSlug)
            } finally {
                rankJob.cancel()
                vm.playerController.releaseController()
                runBlocking { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
            }
        }

    @Test
    fun `Home Queue formats non-reader metadata and populates Queue context target, and Queue context sheet honors sourceKindFilter`() {
        val bookRow =
            sampleRanked(
                id = "bk-1",
                kind = EntryKind.BOOK,
                title = "Piranesi",
                creators = listOf("Susanna Clarke"),
                releaseYear = 2020,
            )
        assertEquals("Susanna Clarke · 2020 · Book", formatHomeWantMeta(bookRow, null))

        val videoRow =
            sampleRanked(
                id = "vid-1",
                kind = EntryKind.VIDEO,
                title = "Compiler Talk",
                creators = listOf("Systems Conf"),
                url = "https://www.youtube.com/watch?v=abc",
            )
        assertEquals("youtube.com · 14:20 · Video", formatHomeWantMeta(videoRow, "14:20"))

        val homeTarget = buildHomeWantContextTarget(bookRow, totalCount = 3)
        assertEquals(WANT_TO_READ_COLLECTION_ID, homeTarget.sourceCollectionId)
        assertEquals(WANT_TO_READ_TITLE, homeTarget.sourceCollectionTitle)
        assertTrue(homeTarget.canModifySourceList)
        assertTrue(homeTarget.canRankInSourceList)
        assertTrue(homeTarget.isWantQueueSource)

        val queueSummary =
            CatalogListSummary(
                collectionId = WANT_TO_READ_COLLECTION_ID,
                slug = WANT_TO_READ_SLUG,
                title = WANT_TO_READ_TITLE,
                isDynamic = false,
                role = CollectionRole.WANT,
                entryCount = 3,
                isPriorityScoped = true,
            )
        val dispatched = mutableListOf<MainAction>()
        openWantQueueContextSheet(
            item = bookRow,
            activeQueue = queueSummary,
            totalLoadedCount = 3,
            readableIds = emptySet(),
            onAction = dispatched::add,
            selectedKind = EntryKind.BOOK,
            kindCounts = listOf(EntryKind.BOOK to 1, EntryKind.MOVIE to 2),
        )
        val opened = dispatched.single() as MainAction.OpenCatalogEntryContextSheet
        assertEquals(EntryKind.BOOK, opened.target.sourceKindFilter)
        assertFalse(opened.target.canRankInSourceList)

        val liveBlockedState =
            buildEntryContextState(
                target = opened.target,
                state =
                    ModalUiState(
                        activeWantQueue =
                            CatalogCollectionUiState(
                                collectionId = WANT_TO_READ_COLLECTION_ID,
                                totalCount = 3,
                                kindCounts = listOf(EntryKind.BOOK to 1, EntryKind.MOVIE to 2),
                                isLoaded = true,
                            )
                    ),
            )
        assertFalse(liveBlockedState.canRankInSourceList)
        assertEquals(EntryKind.BOOK, liveBlockedState.sourceKindFilter)

        val liveRankableState =
            buildEntryContextState(
                target = opened.target,
                state =
                    ModalUiState(
                        activeWantQueue =
                            CatalogCollectionUiState(
                                collectionId = WANT_TO_READ_COLLECTION_ID,
                                totalCount = 4,
                                kindCounts = listOf(EntryKind.BOOK to 2, EntryKind.MOVIE to 2),
                                isLoaded = true,
                            )
                    ),
            )
        assertTrue(liveRankableState.canRankInSourceList)
    }

    private fun sampleRanked(
        id: String,
        kind: EntryKind,
        title: String,
        creators: List<String> = emptyList(),
        releaseYear: Int? = null,
        url: String? = null,
    ): RankedCatalogEntry =
        RankedCatalogEntry(
            entry =
                CatalogEntryItem(
                    id = id,
                    kind = kind,
                    title = title,
                    creators = creators,
                    url = url,
                    publishedAt = null,
                    releaseYear = releaseYear,
                    thumbnailUrl = null,
                    summary = null,
                    identifiers = emptyList(),
                ),
            rank = 1,
            mean = 0.0,
            variance = 1.0,
            scoreOutOfTen = 5.0,
            tier = null,
        )
}
