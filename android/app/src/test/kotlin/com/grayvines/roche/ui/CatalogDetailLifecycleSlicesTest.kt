package com.grayvines.roche.ui

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.catalog.UpdateCatalogEntryInput
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.testDispatchers
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ThemeMode
import com.grayvines.roche.ui.reader.readerBackLabel
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.SLICE_STOP_TIMEOUT_MS
import com.grayvines.roche.ui.shell.SavedNavigationUiState
import com.grayvines.roche.ui.shell.catalogDetailStack
import com.grayvines.roche.ui.shell.findMissingRestoredSelectionNarrow
import com.grayvines.roche.ui.shell.selectedReaderEntryId
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class CatalogDetailLifecycleSlicesTest {
    @TempDir lateinit var tempDir: File

    private lateinit var testDispatcher: TestDispatcher
    private var envOrNull: TestRocheEnv? = null
    private val createdViewModels = mutableListOf<MainViewModel>()

    private val env: TestRocheEnv
        get() =
            envOrNull
                ?: TestRocheEnv(
                        tempDir,
                        "catalog_detail_lifecycle_test.preferences_pb",
                        dispatchers = testDispatchers(testDispatcher),
                    )
                    .also { envOrNull = it }

    private fun createViewModel(
        initialSavedNavigationState: SavedNavigationUiState? = null
    ): MainViewModel =
        MainViewModel(
                repository = env.repository,
                settingsRepository = env.settings,
                sliceStopTimeoutMillis = SLICE_STOP_TIMEOUT_MS,
                initialSavedNavigationState = initialSavedNavigationState,
            )
            .also(createdViewModels::add)

    @BeforeEach
    fun setup() {
        testDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(testDispatcher)
    }

    @AfterEach
    fun tearDown() {
        createdViewModels.forEach { vm ->
            vm.playerController.releaseController()
            runBlocking { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        }
        createdViewModels.clear()
        envOrNull?.close()
        envOrNull = null
        Dispatchers.resetMain()
    }

    private suspend fun seedReadableArticle(id: String, title: String) {
        val dao = env.database.dao()
        dao.upsertFeed(
            FeedRow(
                id = "feed-1",
                title = "Blog",
                url = "https://blog.example.com/rss",
                siteUrl = "https://blog.example.com",
                feedType = "rss",
            )
        )
        dao.upsertItem(
            InboxItemRow(
                id = id,
                feedId = "feed-1",
                feedTitle = "Blog",
                title = title,
                url = "https://blog.example.com/$id",
                author = null,
                summary = null,
                contentText = null,
                contentHtml = "<p>Body</p>",
                contentType = "article",
                status = "unread",
                isFavorite = false,
                isCachedOffline = false,
                publishedAt = "2026-12-01T01:00:00Z",
                createdAt = "2026-12-01T01:00:00Z",
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = null,
            )
        )
    }

    @Test
    fun `idle catalogDetailState and modalState execute zero DB queries and ignore settings updates`() =
        runTest {
            val vm = createViewModel()
            val detailEmissions = AtomicInteger(0)
            val modalEmissions = AtomicInteger(0)
            val detailJob =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.catalogDetailState.collect { detailEmissions.incrementAndGet() }
                }
            val modalJob =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.modalState.collect { modalEmissions.incrementAndGet() }
                }
            advanceUntilIdle()
            assertEquals(0, env.repository.domainStreams.catalogOverviewLoadCount.get())

            val detailBefore = detailEmissions.get()
            val modalBefore = modalEmissions.get()
            env.settings.update { it.copy(themeMode = ThemeMode.DARK) }
            vm.updateTransient { it.copy(enrichingCatalogEntryIds = setOf("unrelated-id")) }
            advanceUntilIdle()

            assertEquals(detailBefore, detailEmissions.get())
            assertEquals(modalBefore, modalEmissions.get())
            assertEquals(0, env.repository.domainStreams.catalogOverviewLoadCount.get())
            detailJob.cancel()
            modalJob.cancel()
        }

    @Test
    fun `isReadable flag never bleeds across stacked switch from readable Article to Book`() =
        runTest {
            seedReadableArticle("art-1", "Deep Systems Article")
            val bookId =
                env.repository.catalog.logEntry(
                    UpsertCatalogEntryInput(kind = EntryKind.BOOK, title = "Dune"),
                    ConsumptionStatus.CONSUMED,
                )
            val vm = createViewModel()
            val observed = CopyOnWriteArrayList<Triple<String?, String?, Boolean>>()
            val detailJob =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.catalogDetailState.collect { st ->
                        observed.add(Triple(st.topEntryId, st.targetFlagsEntryId, st.isReadable))
                    }
                }
            vm.dispatch(MainAction.OpenCatalogDetail("art-1"))
            vm.catalogDetailState.first { it.topEntryId == "art-1" && it.isReadable }

            observed.clear()
            vm.dispatch(MainAction.OpenCatalogDetail(bookId))
            vm.catalogDetailState.first {
                it.topEntryId == bookId && it.catalogDetail?.entry?.id == bookId
            }

            assertTrue(
                observed.none { (topId, _, isReadable) -> topId == bookId && isReadable },
                "Book must never observe stale isReadable=true from previous Article: $observed",
            )
            detailJob.cancel()
        }

    @Test
    fun `CatalogDetail to Reader sets back label preserves underlying Reader and unwinds cleanly`() =
        runTest {
            seedReadableArticle("art-a", "Article Alpha")
            seedReadableArticle("art-b", "Article Beta")
            val vm = createViewModel()
            val readerJob =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.readerState.collect {}
                }

            vm.dispatch(MainAction.OpenReader("art-a"))
            vm.dispatch(MainAction.OpenCatalogDetail("art-b"))
            vm.dispatch(MainAction.OpenReader("art-b", push = true))
            val readerState =
                vm.readerState.first {
                    it.selectedReaderEntryId == "art-b" &&
                        it.isAboveCatalogDetail &&
                        it.previousCatalogDetailTitle == "Article Beta"
                }
            assertEquals("← Article Beta", readerBackLabel(readerState))
            assertEquals(
                listOf(
                    RocheNavKey.Tab(AppTab.HOME),
                    RocheNavKey.Reader("art-a"),
                    RocheNavKey.CatalogDetail("art-b"),
                    RocheNavKey.Reader("art-b"),
                ),
                vm.navBackStack.value,
            )

            // Unwinding back to an earlier CatalogDetail above Reader cleans up readerFeature.
            vm.dispatch(MainAction.OpenCatalogDetail("art-a"))
            vm.dispatch(MainAction.OpenReader("art-b", push = true))
            vm.dispatch(MainAction.OpenCatalogDetail("art-b"))
            advanceUntilIdle()
            assertEquals(listOf("art-b"), vm.navBackStack.value.catalogDetailStack)
            assertEquals("art-a", vm.navBackStack.value.selectedReaderEntryId)
            assertEquals("art-a", vm.readerFeature.state.value.selectedReaderEntryId)
            readerJob.cancel()
        }

    @Test
    fun `DeleteEntry prunes CatalogDetail while archive keeps CatalogDetail open`() = runTest {
        seedReadableArticle("art-del", "Ephemeral Note")
        seedReadableArticle("art-arch", "Archived Note")
        val vm = createViewModel()

        vm.dispatch(MainAction.OpenCatalogDetail("art-arch"))
        val archEntry = env.repository.inbox.loadInboxEntry("art-arch")!!
        vm.dispatch(MainAction.ToggleArchive(archEntry))
        vm.awaitPendingArchiveWrites()
        advanceUntilIdle()
        assertEquals(listOf("art-arch"), vm.navBackStack.value.catalogDetailStack)

        vm.dispatch(MainAction.OpenCatalogDetail("art-del"))
        vm.dispatch(MainAction.DeleteEntry("art-del"))
        vm.awaitPendingArchiveWrites()
        advanceUntilIdle()
        assertEquals(listOf("art-arch"), vm.navBackStack.value.catalogDetailStack)
    }

    @Test
    fun `merged CatalogDetail redirects to canonical id and restore prunes missing entries`() =
        runTest {
            val canonId =
                env.repository.catalog.logEntry(
                    UpsertCatalogEntryInput(kind = EntryKind.BOOK, title = "Canonical Dune"),
                    ConsumptionStatus.CONSUMED,
                )
            env.database
                .dao()
                .upsertEntry(
                    EntryEntity(
                        id = "dup-dune",
                        kind = EntryKind.BOOK.wireValue,
                        title = "Duplicate Dune",
                        createdAt = "2026-12-01T00:00:00Z",
                        updatedAt = "2026-12-01T00:00:00Z",
                        mergedIntoId = canonId,
                    )
                )
            val saved =
                SavedNavigationUiState(
                    backStack =
                        listOf(
                            RocheNavKey.Tab(AppTab.HOME),
                            RocheNavKey.CatalogDetail("dup-dune"),
                            RocheNavKey.CatalogDetail("gone-entry"),
                        )
                )
            val missing = findMissingRestoredSelectionNarrow(saved, env.repository)
            assertEquals(setOf("gone-entry"), missing.missingCatalogDetailIds)
            assertEquals(mapOf("dup-dune" to canonId), missing.catalogDetailRedirects)

            val vm = createViewModel(initialSavedNavigationState = saved)
            val reconciled = vm.navBackStack.first { it.catalogDetailStack == listOf(canonId) }
            assertEquals(listOf(canonId), reconciled.catalogDetailStack)

            // Live redirect when opening merged ID directly.
            val detailJob =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.catalogDetailState.collect {}
                }
            vm.dispatch(MainAction.CloseCatalogDetail)
            vm.dispatch(MainAction.OpenCatalogDetail("dup-dune"))
            val redirected =
                vm.catalogDetailState.first {
                    it.topEntryId == canonId && it.catalogDetail?.entry?.title == "Canonical Dune"
                }
            assertEquals(listOf(canonId), redirected.entryStack)
            detailJob.cancel()
        }

    @Test
    fun `EditEntrySheet does not emit stale closed CatalogDetail cache after DB update`() =
        runTest {
            val bookId =
                env.repository.catalog.logEntry(
                    UpsertCatalogEntryInput(kind = EntryKind.BOOK, title = "Original Title"),
                    ConsumptionStatus.CONSUMED,
                )
            val vm = createViewModel()
            val detailJob =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.catalogDetailState.collect {}
                }
            val observedEditTitles = CopyOnWriteArrayList<String>()
            val modalJob =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.modalState.collect { st ->
                        st.editingCatalogEntry?.title?.let(observedEditTitles::add)
                    }
                }

            vm.dispatch(MainAction.OpenCatalogDetail(bookId))
            vm.catalogDetailState.first { it.catalogDetail?.entry?.title == "Original Title" }
            vm.dispatch(MainAction.CloseCatalogDetail)
            vm.catalogDetailState.first { it.entryStack.isEmpty() }

            // Mutate entry in SQLite while detail is closed.
            env.repository.catalog.updateEntry(
                entryId = bookId,
                input =
                    UpdateCatalogEntryInput(kind = EntryKind.BOOK, title = "Fresh Synced Title"),
            )

            observedEditTitles.clear()
            vm.dispatch(MainAction.OpenEditEntrySheet(bookId))
            val loaded = vm.modalState.first { it.editingCatalogEntry?.id == bookId }
            assertEquals("Fresh Synced Title", loaded.editingCatalogEntry?.title)
            assertFalse(
                "Original Title" in observedEditTitles,
                "EditEntrySheet must not emit stale cached title: $observedEditTitles",
            )
            detailJob.cancel()
            modalJob.cancel()
        }
}
