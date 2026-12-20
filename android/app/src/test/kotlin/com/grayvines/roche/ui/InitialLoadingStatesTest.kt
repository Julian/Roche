package com.grayvines.roche.ui

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.mockRepository
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.ui.shell.MainViewModel
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class InitialLoadingStatesTest {
    @TempDir lateinit var tempDir: File

    private val createdViewModels = mutableListOf<MainViewModel>()
    private var envOrNull: TestRocheEnv? = null

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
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

    @Test
    fun `all 9 tabs report isInitialLoading true before first load and false once empty DB loads`() =
        runTest {
            val releaseGate = CompletableDeferred<Unit>()
            val env = createEnv()
            val vm = createGatedViewModel(env, releaseGate)

            val collectors = launchAllTabCollectors(vm)
            try {
                assertAllNineTabsLoading(vm)

                releaseGate.complete(Unit)
                awaitAllNineTabsLoaded(vm)

                assertFalse(vm.homeState.value.isInitialLoading)
                assertFalse(vm.feedsState.value.isInitialLoading)
                assertFalse(vm.inboxState.value.isInitialLoading)
                assertFalse(vm.boardsState.value.isInitialLoading)
                assertFalse(vm.listsState.value.isInitialLoading)
                assertFalse(vm.queueState.value.isInitialLoading)
                assertFalse(vm.starredState.value.isInitialLoading)
                assertFalse(vm.diaryState.value.isInitialLoading)
                assertFalse(vm.offlineState.value.isInitialLoading)
                assertTrue(vm.feedsState.value.feeds.isEmpty())
            } finally {
                collectors.forEach { it.cancel() }
            }
        }

    @Test
    fun `all 9 tabs transition from isInitialLoading true to false with populated library data`() =
        runTest {
            val releaseGate = CompletableDeferred<Unit>()
            val env = createEnv()
            seedSampleLibrary(env)
            val vm = createGatedViewModel(env, releaseGate)

            val collectors = launchAllTabCollectors(vm)
            try {
                assertAllNineTabsLoading(vm)

                releaseGate.complete(Unit)
                awaitAllNineTabsLoaded(vm)

                assertTrue(vm.feedsState.value.feeds.any { it.id == "feed-loading-test" })
                assertTrue(vm.homeState.value.allEntries.any { it.id == "item-loading-test" })
                assertTrue(vm.inboxState.value.allEntries.any { it.id == "item-loading-test" })
                assertTrue(vm.boardsState.value.boards.any { it.id == "board-loading-test" })
                assertTrue(
                    vm.starredState.value.starredEntries.any { it.id == "item-loading-test" }
                )
                assertTrue(
                    vm.offlineState.value.offlineEntries.any { it.id == "item-loading-test" }
                )
                assertTrue(vm.listsState.value.catalog.lists.isNotEmpty())
            } finally {
                collectors.forEach { it.cancel() }
            }
        }

    private fun createEnv(): TestRocheEnv =
        TestRocheEnv(tempDir, "initial_loading_states.preferences_pb").also { envOrNull = it }

    private fun createGatedViewModel(
        env: TestRocheEnv,
        releaseGate: CompletableDeferred<Unit>,
    ): MainViewModel {
        val gatedRepo =
            mockRepository(
                database = env.database,
                settings = env.settings,
                transport = { HttpResponse(statusCode = 200, body = "{}") },
                beforeSnapshotLoad = { releaseGate.await() },
            )
        return MainViewModel(repository = gatedRepo, settingsRepository = env.settings)
            .also(createdViewModels::add)
    }

    private suspend fun seedSampleLibrary(env: TestRocheEnv) {
        val dao = env.database.dao()
        dao.upsertFeed(
            FeedRow(
                id = "feed-loading-test",
                title = "Tech Blog",
                url = "https://tech.example.com/rss.xml",
                feedType = "rss",
                isActive = true,
                showInInbox = true,
            )
        )
        dao.upsertItem(
            InboxItemRow(
                id = "item-loading-test",
                feedId = "feed-loading-test",
                feedTitle = "Tech Blog",
                title = "Fast Cold Start",
                url = "https://tech.example.com/fast-cold-start",
                author = "Ada",
                summary = "Summary",
                contentText = "Body",
                contentHtml = "<p>Body</p>",
                contentType = "article",
                status = "unread",
                isFavorite = true,
                isCachedOffline = true,
                publishedAt = "2026-12-01T10:00:00Z",
                createdAt = "2026-12-01T10:00:00Z",
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = null,
                feedShowsInInbox = true,
            )
        )
        dao.upsertBoard(
            BoardEntity(
                id = "board-loading-test",
                adapterType = "hacker_news",
                sourceKey = "top",
                sourceUrl = "https://news.ycombinator.com/",
                title = "HN Top",
                createdAt = "2026-12-01T10:00:00Z",
                updatedAt = "2026-12-01T10:00:00Z",
            )
        )
    }

    private fun kotlinx.coroutines.CoroutineScope.launchAllTabCollectors(
        vm: MainViewModel
    ): List<Job> =
        listOf(
            launch(UnconfinedTestDispatcher()) { vm.homeState.collect {} },
            launch(UnconfinedTestDispatcher()) { vm.feedsState.collect {} },
            launch(UnconfinedTestDispatcher()) { vm.inboxState.collect {} },
            launch(UnconfinedTestDispatcher()) { vm.boardsState.collect {} },
            launch(UnconfinedTestDispatcher()) { vm.listsState.collect {} },
            launch(UnconfinedTestDispatcher()) { vm.queueState.collect {} },
            launch(UnconfinedTestDispatcher()) { vm.starredState.collect {} },
            launch(UnconfinedTestDispatcher()) { vm.diaryState.collect {} },
            launch(UnconfinedTestDispatcher()) { vm.offlineState.collect {} },
        )

    private fun assertAllNineTabsLoading(vm: MainViewModel) {
        assertTrue(vm.homeState.value.isInitialLoading, "Home must be loading before first emit")
        assertTrue(vm.feedsState.value.isInitialLoading, "Feeds must be loading before first emit")
        assertTrue(vm.inboxState.value.isInitialLoading, "Inbox must be loading before first emit")
        assertTrue(
            vm.boardsState.value.isInitialLoading,
            "Boards must be loading before first emit",
        )
        assertTrue(vm.listsState.value.isInitialLoading, "Lists must be loading before first emit")
        assertTrue(vm.queueState.value.isInitialLoading, "Queue must be loading before first emit")
        assertTrue(
            vm.starredState.value.isInitialLoading,
            "Starred must be loading before first emit",
        )
        assertTrue(vm.diaryState.value.isInitialLoading, "Diary must be loading before first emit")
        assertTrue(
            vm.offlineState.value.isInitialLoading,
            "Offline must be loading before first emit",
        )
    }

    private suspend fun awaitAllNineTabsLoaded(vm: MainViewModel) {
        vm.homeState.first { !it.isInitialLoading }
        vm.feedsState.first { !it.isInitialLoading }
        vm.inboxState.first { !it.isInitialLoading }
        vm.boardsState.first { !it.isInitialLoading }
        vm.listsState.first { !it.isInitialLoading }
        vm.queueState.first { !it.isInitialLoading }
        vm.starredState.first { !it.isInitialLoading }
        vm.diaryState.first { !it.isInitialLoading }
        vm.offlineState.first { !it.isInitialLoading }
    }
}
