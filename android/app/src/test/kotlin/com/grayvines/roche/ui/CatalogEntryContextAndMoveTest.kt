package com.grayvines.roche.ui

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.core.LOCAL_PDF_SCHEME
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.collectInBackground
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.testDispatchers
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.catalog.CatalogEntryContextTarget
import com.grayvines.roche.ui.shell.ActiveModalSheet
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.TransientUiState
import com.grayvines.roche.ui.shell.UndoActionKind
import com.grayvines.roche.ui.shell.catalogEntryContextEntryId
import com.grayvines.roche.ui.shell.catalogEntryContextTarget
import com.grayvines.roche.ui.shell.clearCatalogContextIfMatching
import com.grayvines.roche.ui.shell.clearCatalogEntryContext
import com.grayvines.roche.ui.shell.clearForRemovedEntries
import com.grayvines.roche.ui.shell.reduceUiAction
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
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
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class CatalogEntryContextAndMoveTest {
    @TempDir lateinit var tempDir: File

    private lateinit var testDispatcher: TestDispatcher
    private var envOrNull: TestRocheEnv? = null
    private var viewModelOrNull: MainViewModel? = null

    private val env: TestRocheEnv
        get() =
            envOrNull
                ?: TestRocheEnv(
                        tempDir,
                        "catalog_entry_context_test.preferences_pb",
                        dispatchers = testDispatchers(testDispatcher),
                    )
                    .also { envOrNull = it }

    private val viewModel: MainViewModel
        get() =
            viewModelOrNull
                ?: MainViewModel(repository = env.repository, settingsRepository = env.settings)
                    .also { viewModelOrNull = it }

    @BeforeEach
    fun setUp() {
        testDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(testDispatcher)
    }

    @AfterEach
    fun tearDown() {
        viewModelOrNull?.let { vm ->
            vm.playerController.releaseController()
            runBlocking { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        }
        viewModelOrNull = null
        envOrNull?.close()
        envOrNull = null
        Dispatchers.resetMain()
    }

    @Test
    fun `catalog entry context modal reducer and targeted clear helpers isolate target modal`() {
        val target = sampleContextTarget()
        val opened =
            reduceUiAction(TransientUiState(), MainAction.OpenCatalogEntryContextSheet(target))
        assertEquals(ActiveModalSheet.CatalogEntryContext(target), opened.activeModal)
        assertEquals("book-dune", opened.activeModal.catalogEntryContextEntryId)

        assertNull(opened.activeModal.clearForRemovedEntries(setOf("book-dune"), false))
        assertEquals(
            opened.activeModal,
            opened.activeModal.clearForRemovedEntries(setOf("other-id"), false),
        )
        assertEquals(
            opened.activeModal,
            opened.activeModal.clearCatalogContextIfMatching("other-id"),
        )
        assertNull(opened.activeModal.clearCatalogContextIfMatching("book-dune"))
        assertNull(opened.activeModal.clearCatalogEntryContext())

        val closed = reduceUiAction(opened, MainAction.CloseCatalogEntryContextSheet)
        assertNull(closed.activeModal)
    }

    @Test
    fun `CatalogStore moveCollectionEntry tombstones source with monotonic HLC and undoMove restores`() =
        runTest {
            val catalog = env.repository.catalog
            val dao = env.database.dao()
            val listA = catalog.createCustomList("Sci-Fi Canon")
            val listB = catalog.createCustomList("Summer Reads")
            val bookId = upsertBook("book-dune", "Dune")
            catalog.addCollectionEntry(listA, bookId)
            assertEquals(setOf(listA), catalog.findMemberCollectionIds(bookId))

            val moved = catalog.moveCollectionEntry(listA, listB, bookId)
            assertTrue(moved.removedFromSource)
            assertFalse(moved.alreadyInTarget)
            assertEquals("Sci-Fi Canon", moved.fromCollectionTitle)
            assertEquals("Summer Reads", moved.toCollectionTitle)
            assertEquals(setOf(listB), catalog.findMemberCollectionIds(bookId))

            val targetMembership = dao.getCollectionEntry(listB, bookId)
            val sourceTombstone =
                dao.getTombstone(
                    TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                    collectionEntryNaturalKey(listA, bookId),
                )
            assertNotNull(targetMembership)
            assertNotNull(sourceTombstone)
            assertTrue(sourceTombstone!!.hlc > targetMembership!!.hlc)

            assertTrue(
                catalog.undoMoveCollectionEntry(listA, listB, bookId, removeFromTarget = true)
            )
            assertEquals(setOf(listA), catalog.findMemberCollectionIds(bookId))
            assertNull(
                dao.getTombstone(
                    TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                    collectionEntryNaturalKey(listA, bookId),
                )
            )
            assertNotNull(
                dao.getTombstone(
                    TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                    collectionEntryNaturalKey(listB, bookId),
                )
            )
        }

    @Test
    fun `CatalogStore move preserves existing target metadata and guards no-source moves`() =
        runTest {
            val catalog = env.repository.catalog
            val dao = env.database.dao()
            val listA = catalog.createCustomList("List Alpha")
            val listB = catalog.createCustomList("List Beta")
            val bookId = upsertBook("book-both", "Solaris")
            catalog.addCollectionEntry(listA, bookId)
            catalog.addCollectionEntry(listB, bookId, position = 42.0)
            val originalTarget = dao.getCollectionEntry(listB, bookId)!!

            val moved = catalog.moveCollectionEntry(listA, listB, bookId)
            assertTrue(moved.removedFromSource)
            assertTrue(moved.alreadyInTarget)
            assertEquals(setOf(listB), catalog.findMemberCollectionIds(bookId))
            val afterMoveTarget = dao.getCollectionEntry(listB, bookId)!!
            assertEquals(originalTarget.position, afterMoveTarget.position)
            assertEquals(originalTarget.addedAt, afterMoveTarget.addedAt)

            assertTrue(
                catalog.undoMoveCollectionEntry(
                    fromCollectionId = listA,
                    toCollectionId = listB,
                    entryId = bookId,
                    removeFromTarget = !moved.alreadyInTarget,
                )
            )
            assertEquals(setOf(listA, listB), catalog.findMemberCollectionIds(bookId))

            // Moving an entry not present in source adds to target without tombstoning source.
            val listC = catalog.createCustomList("List Gamma")
            val orphanId = upsertBook("book-orphan", "Piranesi")
            val noSourceMove = catalog.moveCollectionEntry(listA, listC, orphanId)
            assertFalse(noSourceMove.removedFromSource)
            assertFalse(noSourceMove.alreadyInTarget)
            assertEquals(setOf(listC), catalog.findMemberCollectionIds(orphanId))
            assertNull(
                dao.getTombstone(
                    TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                    collectionEntryNaturalKey(listA, orphanId),
                )
            )
        }

    @Test
    fun `CatalogStore rejects reserved slugs and non-mutable move endpoints`() = runTest {
        val catalog = env.repository.catalog
        val listA = catalog.createCustomList("Shelf One")
        val listB = catalog.createCustomList("Shelf Two")
        val drawList = catalog.createCustomList("Draw Pool")
        val bookId = upsertBook("book-guard", "Blindsight")
        catalog.addCollectionEntry(listA, bookId)
        catalog.addCollectionEntry(drawList, bookId)
        catalog.setCollectionGeneratorEnabled(drawList, true)

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { catalog.createCustomList("Up Next") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { catalog.createCustomList("Starred") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { catalog.createCustomList("Books") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { catalog.createCustomList("!!!") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { catalog.moveCollectionEntry(listA, listA, bookId) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { catalog.moveCollectionEntry("books", listB, bookId) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { catalog.moveCollectionEntry(listA, STARRED_COLLECTION_ID, bookId) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { catalog.moveCollectionEntry(listA, UP_NEXT_COLLECTION_ID, bookId) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { catalog.moveCollectionEntry(listA, drawList, bookId) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { catalog.moveCollectionEntry(drawList, listB, bookId) }
        }
    }

    @Test
    fun `CatalogStore rejects move cycles and guards self-undo and broken merge chains`() =
        runTest {
            val catalog = env.repository.catalog
            val dao = env.database.dao()
            val listA = catalog.createCustomList("Cycle One")
            val listB = catalog.createCustomList("Cycle Two")
            val bookId = upsertBook("book-cycle", "Echopraxia")
            catalog.addCollectionEntry(listA, bookId)
            catalog.addCollectionEntry(listA, listB)

            // Self-containment cycle must roll back atomically without tombstoning source.
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { catalog.moveCollectionEntry(listA, listB, listB) }
            }
            assertTrue(listA in catalog.findMemberCollectionIds(listB))

            // Self-undo with equal IDs must not remove existing membership.
            assertTrue(
                catalog.undoMoveCollectionEntry(listA, listA, bookId, removeFromTarget = true)
            )
            assertTrue(listA in catalog.findMemberCollectionIds(bookId))

            // Broken merge chain must not restore membership on a merged entry ID.
            dao.upsertEntry(
                EntryEntity(
                    id = "broken-alias",
                    kind = "book",
                    title = "Merged Ghost",
                    mergedIntoId = "missing-target",
                    createdAt = "2026-01-01T00:00:00Z",
                    updatedAt = "2026-01-01T00:00:00Z",
                )
            )
            assertFalse(
                catalog.undoMoveCollectionEntry(
                    listA,
                    listB,
                    "broken-alias",
                    removeFromTarget = true,
                )
            )
            assertFalse(
                catalog.undoMoveCollectionEntry(
                    "missing-col",
                    listB,
                    bookId,
                    removeFromTarget = true,
                )
            )
        }

    @Test
    fun `MainViewModel move observes membership and supports undo`() = runTest {
        val catalog = env.repository.catalog
        val listA = catalog.createCustomList("Shelf A")
        val listB = catalog.createCustomList("Shelf B")
        val bookId = upsertBook("book-vm-1", "The Left Hand of Darkness")
        catalog.addCollectionEntry(listA, bookId)
        viewModel.dispatch(MainAction.SelectCatalogCollection(listA))

        val target = sampleContextTarget(bookId, "The Left Hand of Darkness", listA, "Shelf A")
        viewModel.dispatch(MainAction.OpenCatalogEntryContextSheet(target))
        val openedState =
            viewModel.modalState.first {
                it.activeModal.catalogEntryContextTarget?.entry?.id == bookId &&
                    it.catalogEntryContextMembership?.entryId == bookId
            }
        assertTrue(listA in openedState.catalogEntryContextMembership!!.collectionIds)

        viewModel.dispatch(MainAction.MoveCatalogEntryToList(listA, listB, bookId))
        viewModel.modalState.first { it.activeModal.catalogEntryContextTarget == null }
        val movedState =
            viewModel.shellState.first {
                it.undoEvent?.kind is UndoActionKind.UndoMoveCollectionEntry
            }
        assertEquals("Moved to Shelf B", movedState.undoEvent?.message)
        assertEquals(setOf(listB), catalog.findMemberCollectionIds(bookId))

        viewModel.dispatch(MainAction.UndoLastArchive)
        val undoneState = viewModel.shellState.first { it.statusBanner == "Moved back to Shelf A" }
        assertNull(undoneState.undoEvent)
        assertEquals(setOf(listA), catalog.findMemberCollectionIds(bookId))
    }

    @Test
    fun `MainViewModel CreateCustomListWithEntry handles move, add, and reserved-name failures`() =
        runTest {
            val catalog = env.repository.catalog
            val listA = catalog.createCustomList("Shelf Origin")
            val bookId = upsertBook("book-vm-2", "The Dispossessed")
            catalog.addCollectionEntry(listA, bookId)
            val modalJob = collectInBackground(viewModel.modalState)
            val shellJob = collectInBackground(viewModel.shellState)
            viewModel.dispatch(MainAction.SelectCatalogCollection(listA))
            val target = sampleContextTarget(bookId, "The Dispossessed", listA, "Shelf Origin")

            // Move mode keeps selected list and supports Undo.
            viewModel.dispatch(MainAction.OpenCatalogEntryContextSheet(target))
            viewModel.dispatch(
                MainAction.CreateCustomListWithEntry(
                    "Shelf C",
                    bookId,
                    moveFromCollectionId = listA,
                )
            )
            viewModel.modalState.first { it.activeModal.catalogEntryContextTarget == null }
            val createdMoveState =
                viewModel.shellState.first { it.undoEvent?.message == "Moved to Shelf C" }
            assertEquals(listA, createdMoveState.selectedCatalogCollectionId)
            val shelfCId = catalog.findMemberCollectionIds(bookId).single()
            viewModel.dispatch(MainAction.UndoLastArchive)
            viewModel.shellState.first { it.statusBanner == "Moved back to Shelf Origin" }
            assertEquals(setOf(listA), catalog.findMemberCollectionIds(bookId))

            // Add mode adds without removing from source.
            viewModel.dispatch(MainAction.OpenCatalogEntryContextSheet(target))
            viewModel.dispatch(
                MainAction.CreateCustomListWithEntry("Shelf D", bookId, moveFromCollectionId = null)
            )
            viewModel.modalState.first { it.activeModal.catalogEntryContextTarget == null }
            viewModel.shellState.first { it.statusBanner == "Added to Shelf D" }
            val memberships = catalog.findMemberCollectionIds(bookId)
            assertTrue(listA in memberships && memberships.size == 2 && shelfCId !in memberships)

            // Reserved name failure closes modal so error snackbar is visible.
            viewModel.dispatch(MainAction.OpenCatalogEntryContextSheet(target))
            viewModel.dispatch(
                MainAction.CreateCustomListWithEntry(
                    "Up Next",
                    bookId,
                    moveFromCollectionId = listA,
                )
            )
            viewModel.modalState.first { it.activeModal.catalogEntryContextTarget == null }
            val errState =
                viewModel.shellState.first {
                    it.statusBanner?.contains("Could not create list") == true
                }
            assertNotNull(errState.statusBanner)
            modalJob.cancel()
            shellJob.cancel()
        }

    @Test
    fun `MainViewModel ToggleCatalogStar on readable local PDF updates state without dirty tombstone`() =
        runTest {
            val dao = env.database.dao()
            val pdfId = "local-pdf-star-1"
            dao.upsertItem(
                InboxItemRow(
                    id = pdfId,
                    feedId = null,
                    feedTitle = "Local PDF",
                    title = "Local Paper",
                    url = "${LOCAL_PDF_SCHEME}paper.pdf",
                    author = null,
                    summary = null,
                    contentText = null,
                    contentHtml = null,
                    contentType = "pdf",
                    status = "unread",
                    isFavorite = true,
                    isCachedOffline = true,
                    publishedAt = null,
                    createdAt = "2026-06-01T00:00:00Z",
                    readProgress = 0.0,
                    thumbnailMediaId = null,
                    duration = null,
                )
            )
            val offlineJob = collectInBackground(viewModel.offlineState)
            val modalJob = collectInBackground(viewModel.modalState)
            val shellJob = collectInBackground(viewModel.shellState)
            try {
                viewModel.offlineState.first { pdfId in it.entryById }

                viewModel.dispatch(
                    MainAction.OpenCatalogEntryContextSheet(
                        sampleContextTarget(pdfId, "Local Paper")
                    )
                )
                viewModel.modalState.first {
                    it.activeModal.catalogEntryContextTarget?.entry?.id == pdfId
                }

                viewModel.dispatch(MainAction.ToggleCatalogStar(pdfId))
                viewModel.modalState.first { it.activeModal.catalogEntryContextTarget == null }
                viewModel.offlineState.first { it.entryById[pdfId]?.isFavorite == false }
                val unstarred =
                    viewModel.shellState.first { it.undoEvent?.message == "Removed from Starred" }
                assertEquals("Removed from Starred", unstarred.undoEvent?.message)
                assertNull(
                    dao.getTombstone(
                        TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                        collectionEntryNaturalKey(STARRED_COLLECTION_ID, pdfId),
                    )
                )

                // Re-starring clears any stale optimisticFavorites entry cleanly.
                viewModel.dispatch(MainAction.ToggleCatalogStar(pdfId))
                viewModel.offlineState.first { it.entryById[pdfId]?.isFavorite == true }
                val restarred = viewModel.shellState.first { it.statusBanner == "Added to Starred" }
                assertEquals("Added to Starred", restarred.statusBanner)
            } finally {
                offlineJob.cancel()
                modalJob.cancel()
                shellJob.cancel()
            }
        }

    @Test
    fun `MainViewModel starting rank session closes open catalog entry context sheet`() = runTest {
        val catalog = env.repository.catalog
        val listId = catalog.createCustomList("Favorites")
        val id1 = upsertBook("f-1", "A")
        val id2 = upsertBook("f-2", "B")
        catalog.addCollectionEntry(listId, id1)
        catalog.addCollectionEntry(listId, id2)

        viewModel.dispatch(
            MainAction.OpenCatalogEntryContextSheet(
                sampleContextTarget(id1, "A", listId, "Favorites")
            )
        )
        viewModel.modalState.first { it.activeModal.catalogEntryContextTarget?.entry?.id == id1 }

        viewModel.dispatch(MainAction.StartRankingSession(listId, id1))
        val rankedSession = viewModel.rankSessionState.first { it != null }
        viewModel.modalState.first { it.activeModal.catalogEntryContextTarget == null }
        assertEquals(id1, rankedSession?.focusEntryId)
    }

    private suspend fun upsertBook(id: String, title: String): String =
        env.repository.catalog.upsertEntry(
            UpsertCatalogEntryInput(
                id = id,
                kind = EntryKind.BOOK,
                title = title,
                creators = listOf("Author"),
                releaseYear = 2020,
            )
        )

    private fun sampleContextTarget(
        entryId: String = "book-dune",
        title: String = "Dune",
        sourceId: String = "col-scifi",
        sourceTitle: String = "Sci-Fi Canon",
    ): CatalogEntryContextTarget =
        CatalogEntryContextTarget(
            entry =
                CatalogEntryItem(
                    id = entryId,
                    kind = EntryKind.BOOK,
                    title = title,
                    creators = listOf("Frank Herbert"),
                    url = null,
                    publishedAt = null,
                    releaseYear = 1965,
                    summary = null,
                    thumbnailUrl = null,
                    identifiers = emptyList(),
                ),
            sourceCollectionId = sourceId,
            sourceCollectionTitle = sourceTitle,
            canModifySourceList = true,
            canRankInSourceList = true,
            rank = 1,
            tier = 'S',
        )
}
