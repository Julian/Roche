package com.grayvines.roche.ui

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.SyncStatusState
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.collectInBackground
import com.grayvines.roche.data.mockRepository
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.sync.SyncEntityKind
import com.grayvines.roche.data.sync.SyncEntityProgress
import com.grayvines.roche.data.sync.SyncEntityStatus
import com.grayvines.roche.data.sync.SyncPhase
import com.grayvines.roche.data.sync.SyncProgressState
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.ui.components.formatSyncEntityCount
import com.grayvines.roche.ui.components.formatSyncHeadline
import com.grayvines.roche.ui.components.formatSyncHealthHubSubtitle
import com.grayvines.roche.ui.components.formatSyncLiveSubtitle
import com.grayvines.roche.ui.components.formatSyncPageBadge
import com.grayvines.roche.ui.components.formatSyncPercentage
import com.grayvines.roche.ui.components.syncProgressAccentColor
import com.grayvines.roche.ui.settings.SettingsSyncButtonState
import com.grayvines.roche.ui.settings.SettingsUiState
import com.grayvines.roche.ui.settings.resolveSettingsSyncButtonState
import com.grayvines.roche.ui.settings.resolveSyncHealthPresentation
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.SYNC_STOPPED_MESSAGE
import com.grayvines.roche.ui.shell.SettingsNavKey
import com.grayvines.roche.ui.shell.computeChromeFlags
import com.grayvines.roche.ui.theme.DarkRocheColors
import com.grayvines.roche.ui.theme.LightRocheColors
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
class SyncProgressUiTest {
    @TempDir lateinit var tempDir: File

    private var envOrNull: TestRocheEnv? = null
    private val createdViewModels = mutableListOf<MainViewModel>()

    private val env: TestRocheEnv
        get() =
            envOrNull
                ?: TestRocheEnv(tempDir, "sync_progress_ui_test.preferences_pb").also {
                    envOrNull = it
                }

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
    fun `sync progress formatters handle determinate indeterminate older server cancelling and empty states`() {
        assertNull(formatSyncPercentage(null))
        assertNull(formatSyncPercentage(Float.NaN))
        assertNull(formatSyncPercentage(Float.POSITIVE_INFINITY))
        assertEquals("0%", formatSyncPercentage(-0.5f))
        assertEquals("36%", formatSyncPercentage(0.364f))
        assertEquals("100%", formatSyncPercentage(1.2f))

        val withTotal =
            SyncEntityProgress(
                kind = SyncEntityKind.ITEMS,
                completed = 1_240,
                total = 3_400,
                status = SyncEntityStatus.ACTIVE,
            )
        val unknownTotalSynced =
            SyncEntityProgress(
                kind = SyncEntityKind.ITEMS,
                completed = 1_240,
                total = null,
                status = SyncEntityStatus.ACTIVE,
            )
        val unknownTotalWaiting =
            SyncEntityProgress(
                kind = SyncEntityKind.BOARDS,
                completed = 0,
                total = null,
                status = SyncEntityStatus.PENDING,
            )
        assertEquals("1,240 / 3,400", formatSyncEntityCount(withTotal))
        assertEquals("1,240 synced", formatSyncEntityCount(unknownTotalSynced))
        assertEquals("Waiting", formatSyncEntityCount(unknownTotalWaiting))

        val pullingDeterminate =
            SyncProgressState(
                isActive = true,
                phase = SyncPhase.PULLING,
                headline = "Syncing library",
                currentPage = 2,
                currentSeq = 120L,
                targetSeq = 400L,
                overallFraction = 0.36f,
                entities =
                    listOf(
                        SyncEntityProgress(
                            kind = SyncEntityKind.FEEDS,
                            completed = 12,
                            total = 12,
                            status = SyncEntityStatus.COMPLETED,
                        ),
                        withTotal,
                    ),
                canCancel = true,
            )
        assertEquals("Syncing library", formatSyncHeadline(pullingDeterminate))
        assertEquals(
            "Articles & Episodes · 1,240 / 3,400 · Page 2",
            formatSyncLiveSubtitle(pullingDeterminate),
        )
        assertEquals("Page 2 · 120/400", formatSyncPageBadge(pullingDeterminate))
        assertEquals(
            "Syncing library (36%) · Articles & Episodes · 1,240 / 3,400 · Page 2",
            formatSyncHealthHubSubtitle(pullingDeterminate),
        )

        val olderServer =
            SyncProgressState(
                isActive = true,
                phase = SyncPhase.PULLING,
                headline = "",
                currentPage = 3,
                overallFraction = null,
                entities = listOf(unknownTotalSynced),
                canCancel = true,
            )
        assertEquals("Syncing library", formatSyncHeadline(olderServer))
        assertEquals(
            "Articles & Episodes · 1,240 synced · Page 3",
            formatSyncLiveSubtitle(olderServer),
        )
        assertEquals("Page 3", formatSyncPageBadge(olderServer))
        assertEquals(
            "Syncing library · Articles & Episodes · 1,240 synced · Page 3",
            formatSyncHealthHubSubtitle(olderServer),
        )

        val cancelling =
            SyncProgressState(
                isActive = true,
                phase = SyncPhase.CANCELLING,
                headline = "Stopping sync…",
                detail = "Keeping already synced pages",
                canCancel = false,
            )
        assertEquals("Stopping sync…", formatSyncHeadline(cancelling))
        assertEquals("Keeping already synced pages", formatSyncLiveSubtitle(cancelling))
        assertNull(formatSyncPageBadge(cancelling))

        val connectingEmpty = SyncProgressState(isActive = true, phase = SyncPhase.CONNECTING)
        assertEquals("Connecting to server…", formatSyncHeadline(connectingEmpty))
        assertEquals("Establishing peer sync session", formatSyncLiveSubtitle(connectingEmpty))
    }

    @Test
    fun `sync progress formatters handle edge cases for counts seq overflow multi-active upload and phases`() {
        assertEquals(
            "15 / 15",
            formatSyncEntityCount(
                SyncEntityProgress(
                    kind = SyncEntityKind.ITEMS,
                    completed = 15,
                    total = 10,
                    status = SyncEntityStatus.ACTIVE,
                )
            ),
        )
        assertEquals(
            "Done",
            formatSyncEntityCount(
                SyncEntityProgress(
                    kind = SyncEntityKind.FEEDS,
                    completed = 0,
                    total = 0,
                    status = SyncEntityStatus.COMPLETED,
                )
            ),
        )
        assertEquals(
            "Waiting",
            formatSyncEntityCount(
                SyncEntityProgress(
                    kind = SyncEntityKind.FEEDS,
                    completed = 0,
                    total = 0,
                    status = SyncEntityStatus.PENDING,
                )
            ),
        )
        assertEquals(
            "4 / 4",
            formatSyncEntityCount(
                SyncEntityProgress(
                    kind = SyncEntityKind.FEEDS,
                    completed = 4,
                    total = 0,
                    status = SyncEntityStatus.ACTIVE,
                )
            ),
        )
        assertEquals(
            "Done",
            formatSyncEntityCount(
                SyncEntityProgress(
                    kind = SyncEntityKind.DELETIONS,
                    completed = 0,
                    total = null,
                    status = SyncEntityStatus.COMPLETED,
                )
            ),
        )
        assertEquals(
            "7 synced",
            formatSyncEntityCount(
                SyncEntityProgress(
                    kind = SyncEntityKind.DIARY,
                    completed = 7,
                    total = null,
                    status = SyncEntityStatus.COMPLETED,
                )
            ),
        )

        val seqOverflow =
            SyncProgressState(
                isActive = true,
                phase = SyncPhase.PULLING,
                currentPage = 4,
                currentSeq = 410L,
                targetSeq = 400L,
            )
        assertEquals("Page 4 · 410/410", formatSyncPageBadge(seqOverflow))
        assertEquals("Page 4", formatSyncPageBadge(seqOverflow.copy(targetSeq = 0L)))

        val multiActiveUpload =
            SyncProgressState(
                isActive = true,
                phase = SyncPhase.UPLOADING,
                detail = "Sending 10 changes",
                entities =
                    listOf(
                        SyncEntityProgress(
                            kind = SyncEntityKind.ITEMS,
                            completed = 3,
                            total = 5,
                            status = SyncEntityStatus.ACTIVE,
                        ),
                        SyncEntityProgress(
                            kind = SyncEntityKind.DIARY,
                            completed = 2,
                            total = 5,
                            status = SyncEntityStatus.ACTIVE,
                        ),
                    ),
            )
        assertEquals("Sending 10 changes", formatSyncLiveSubtitle(multiActiveUpload))
        assertEquals(
            "Articles & Episodes · 3 / 5",
            formatSyncLiveSubtitle(multiActiveUpload.copy(detail = "")),
        )
        assertEquals(
            "Articles & Episodes · 3 / 5",
            formatSyncLiveSubtitle(
                multiActiveUpload.copy(entities = multiActiveUpload.entities.take(1))
            ),
        )

        val reconciling = SyncProgressState(isActive = true, phase = SyncPhase.RECONCILING)
        assertEquals("Verifying list links…", formatSyncHeadline(reconciling))
        assertEquals("Checking list memberships", formatSyncLiveSubtitle(reconciling))
        assertEquals(
            "Checking 4 lists",
            formatSyncLiveSubtitle(reconciling.copy(detail = "Checking 4 lists")),
        )

        val pollingLocal = SyncProgressState(isActive = true, phase = SyncPhase.POLLING_LOCAL)
        assertEquals("Refreshing sources…", formatSyncHeadline(pollingLocal))
        assertEquals("Checking due sources", formatSyncLiveSubtitle(pollingLocal))
        assertEquals(
            "3 of 8 feeds",
            formatSyncLiveSubtitle(pollingLocal.copy(detail = "3 of 8 feeds")),
        )

        val idle = SyncProgressState.Idle
        assertEquals("Syncing…", formatSyncHeadline(idle))
        assertEquals("", formatSyncLiveSubtitle(idle))

        assertEquals(
            DarkRocheColors.accentEcru,
            syncProgressAccentColor(SyncPhase.CANCELLING, DarkRocheColors),
        )
        assertEquals(
            LightRocheColors.accentBlue,
            syncProgressAccentColor(SyncPhase.PULLING, LightRocheColors),
        )
    }

    @Test
    fun `settings sync button state and chrome flags handle busy non-cancellable and server page states`() {
        val cancellable =
            SyncProgressState(isActive = true, phase = SyncPhase.PULLING, canCancel = true)
        val cancelling =
            SyncProgressState(isActive = true, phase = SyncPhase.CANCELLING, canCancel = false)
        val nonCancellableUpload =
            SyncProgressState(isActive = true, phase = SyncPhase.UPLOADING, canCancel = false)

        assertEquals(
            SettingsSyncButtonState(label = "Cancel Sync", enabled = true, isCancelAction = true),
            resolveSettingsSyncButtonState(
                isSyncing = true,
                syncProgress = cancellable,
                idleLabel = "Sync Now",
                cancelLabel = "Cancel Sync",
            ),
        )
        assertEquals(
            SettingsSyncButtonState(label = "Stop", enabled = true, isCancelAction = true),
            resolveSettingsSyncButtonState(
                isSyncing = true,
                syncProgress = cancellable,
                idleLabel = "Sync",
                cancelLabel = "Stop",
            ),
        )
        assertEquals(
            SettingsSyncButtonState(label = "Stopping…", enabled = false, isCancelAction = true),
            resolveSettingsSyncButtonState(
                isSyncing = true,
                syncProgress = cancelling,
                idleLabel = "Sync Now",
                cancelLabel = "Cancel Sync",
            ),
        )
        assertEquals(
            SettingsSyncButtonState(label = "Syncing…", enabled = false, isCancelAction = false),
            resolveSettingsSyncButtonState(
                isSyncing = true,
                syncProgress = nonCancellableUpload,
                idleLabel = "Sync Now",
                cancelLabel = "Cancel Sync",
            ),
        )
        assertEquals(
            SettingsSyncButtonState(label = "Syncing…", enabled = false, isCancelAction = false),
            resolveSettingsSyncButtonState(
                isSyncing = true,
                syncProgress = SyncProgressState.Idle,
                idleLabel = "Sync Now",
                cancelLabel = "Cancel Sync",
            ),
        )
        assertEquals(
            SettingsSyncButtonState(label = "Sync Now", enabled = true, isCancelAction = false),
            resolveSettingsSyncButtonState(
                isSyncing = false,
                syncProgress = SyncProgressState.Idle,
                idleLabel = "Sync Now",
                cancelLabel = "Cancel Sync",
            ),
        )

        val serverPageChrome = computeChromeFlags(RocheNavKey.SettingsPage(SettingsNavKey.Server))
        assertTrue(serverPageChrome.showChrome)
        assertFalse(serverPageChrome.showSyncProgressBanner)
        assertFalse(serverPageChrome.hasFab)

        val appearancePageChrome =
            computeChromeFlags(RocheNavKey.SettingsPage(SettingsNavKey.Appearance))
        assertTrue(appearancePageChrome.showChrome)
        assertTrue(appearancePageChrome.showSyncProgressBanner)

        val settingsHubChrome = computeChromeFlags(RocheNavKey.Tab(AppTab.SETTINGS))
        assertTrue(settingsHubChrome.showChrome)
        assertTrue(settingsHubChrome.showSyncProgressBanner)

        val readerChrome = computeChromeFlags(RocheNavKey.Reader("entry-1"))
        assertFalse(readerChrome.showChrome)
        assertFalse(readerChrome.showSyncProgressBanner)
    }

    @Test
    fun `resolveSyncHealthPresentation surfaces live sync progress and preserves idle error states`() {
        val now = Instant.parse("2026-11-22T12:30:00Z")
        val cfg = Settings(serverUrl = "https://roche.example.ts.net", bearerToken = "tok-1")
        val activeProgress =
            SyncProgressState(
                isActive = true,
                phase = SyncPhase.PULLING,
                headline = "Syncing library",
                currentPage = 1,
                overallFraction = 0.42f,
                entities =
                    listOf(
                        SyncEntityProgress(
                            kind = SyncEntityKind.FEEDS,
                            completed = 4,
                            total = 10,
                            status = SyncEntityStatus.ACTIVE,
                        )
                    ),
                canCancel = true,
            )

        // Active sync takes precedence over stale error from an earlier failed attempt
        val syncingState =
            SettingsUiState(
                settings = cfg,
                hasBearerToken = true,
                syncStatus = SyncStatusState(lastError = "Connection timed out"),
                syncProgress = activeProgress,
                isSyncing = true,
            )
        val liveDark = resolveSyncHealthPresentation(syncingState, true, DarkRocheColors, now)
        assertEquals(DarkRocheColors.accentBlue, liveDark.dotColor)
        assertEquals("Syncing library", liveDark.statusTitle)
        assertEquals("Syncing library (42%) · Feeds · 4 / 10 · Page 1", liveDark.hubSubtitle)

        val cancellingState =
            syncingState.copy(
                syncProgress =
                    activeProgress.copy(
                        phase = SyncPhase.CANCELLING,
                        headline = "Stopping sync…",
                        detail = "Keeping already synced pages",
                        overallFraction = null,
                        canCancel = false,
                    )
            )
        val cancellingLight =
            resolveSyncHealthPresentation(cancellingState, true, LightRocheColors, now)
        assertEquals(LightRocheColors.accentEcru, cancellingLight.dotColor)
        assertEquals("Stopping sync…", cancellingLight.statusTitle)
        assertEquals("Stopping sync… · Keeping already synced pages", cancellingLight.hubSubtitle)

        // Idle preserves exact prior behavior across auth error, offline, sync issue, and synced
        val authIdle =
            resolveSyncHealthPresentation(
                SettingsUiState(
                    settings = cfg,
                    hasBearerToken = true,
                    syncStatus = SyncStatusState(lastError = "401", isAuthError = true),
                    syncProgress = SyncProgressState.Idle,
                ),
                true,
                DarkRocheColors,
                now,
            )
        assertEquals("Auth expired — Re-pair", authIdle.statusTitle)

        val offlineIdle =
            resolveSyncHealthPresentation(
                SettingsUiState(
                    settings = cfg,
                    hasBearerToken = true,
                    localNetworkTier = NetworkTier.OFFLINE,
                ),
                true,
                DarkRocheColors,
                now,
            )
        assertEquals("Offline · Server Paired", offlineIdle.statusTitle)

        val syncedIdle =
            resolveSyncHealthPresentation(
                SettingsUiState(
                    settings = cfg,
                    hasBearerToken = true,
                    syncStatus = SyncStatusState(lastSyncedAtIso = "2026-11-22T12:20:00Z"),
                ),
                true,
                DarkRocheColors,
                now,
            )
        assertEquals("Synced 10m ago", syncedIdle.statusTitle)
        assertEquals(DarkRocheColors.accentVerdigris, syncedIdle.dotColor)
    }

    @Test
    fun `shellState and settingsState propagate live syncProgress from SyncManager and reset on finish`() =
        runTest {
            env.settings.update {
                it.copy(
                    serverUrl = "https://roche.tail1234.ts.net",
                    bearerToken = "tok-sync-progress",
                    lastPeerSyncCursor = "0",
                )
            }
            val page2Requested = CompletableDeferred<Unit>()
            val allowPage2 = CompletableDeferred<Unit>()
            val calls = AtomicInteger(0)
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = {
                        if (calls.incrementAndGet() == 1) {
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    buildSyncPageJson(
                                        entryId = "entry-page-1",
                                        syncSeq = 10L,
                                        serverHeadSeq = 20L,
                                        hasMore = true,
                                        remainingItems = 2L,
                                    ),
                            )
                        } else {
                            page2Requested.complete(Unit)
                            withTimeout(ASYNC_TIMEOUT_MS) { allowPage2.await() }
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    buildSyncPageJson(
                                        entryId = "entry-page-2",
                                        syncSeq = 20L,
                                        serverHeadSeq = 20L,
                                        hasMore = false,
                                    ),
                            )
                        }
                    },
                )
            val vm =
                MainViewModel(repository = repo, settingsRepository = env.settings)
                    .also(createdViewModels::add)
            val shellJob = collectInBackground(vm.shellState)
            val settingsJob = collectInBackground(vm.settingsState)
            vm.shellState.first { !it.isInitialLoading }

            vm.dispatch(MainAction.SyncNow)
            withContext(Dispatchers.Default) {
                withTimeout(ASYNC_TIMEOUT_MS) { page2Requested.await() }
            }

            val activeShell =
                withContext(Dispatchers.Default) {
                    withTimeout(ASYNC_TIMEOUT_MS) {
                        vm.shellState.first {
                            it.isSyncing &&
                                it.syncProgress.isActive &&
                                it.syncProgress.phase == SyncPhase.PULLING &&
                                it.syncProgress.currentPage == 1
                        }
                    }
                }
            val activeSettings =
                withContext(Dispatchers.Default) {
                    withTimeout(ASYNC_TIMEOUT_MS) {
                        vm.settingsState.first {
                            it.isSyncing &&
                                it.syncProgress.isActive &&
                                it.syncProgress.phase == SyncPhase.PULLING &&
                                it.syncProgress.currentPage == 1
                        }
                    }
                }
            assertTrue(activeShell.syncProgress.canCancel)
            assertEquals(
                1,
                activeShell.syncProgress.entities
                    .first { it.kind == SyncEntityKind.ITEMS }
                    .completed,
            )
            assertEquals(
                3,
                activeShell.syncProgress.entities.first { it.kind == SyncEntityKind.ITEMS }.total,
            )
            assertEquals(activeShell.syncProgress, activeSettings.syncProgress)

            allowPage2.complete(Unit)
            val settledShell =
                withContext(Dispatchers.Default) {
                    withTimeout(ASYNC_TIMEOUT_MS) {
                        vm.shellState.first { !it.isSyncing && !it.syncProgress.isActive }
                    }
                }
            val settledSettings =
                withContext(Dispatchers.Default) {
                    withTimeout(ASYNC_TIMEOUT_MS) {
                        vm.settingsState.first { !it.isSyncing && !it.syncProgress.isActive }
                    }
                }
            assertEquals(SyncProgressState.Idle, settledShell.syncProgress)
            assertEquals(SyncProgressState.Idle, settledSettings.syncProgress)
            assertNotNull(env.database.dao().getEntryById("entry-page-1"))
            assertNotNull(env.database.dao().getEntryById("entry-page-2"))

            shellJob.cancel()
            settingsJob.cancel()
        }

    @Test
    fun `CancelSync stops active foreground ManualRefresh without error and keeps synced items`() =
        runTest {
            env.settings.update {
                it.copy(
                    serverUrl = "https://roche.tail1234.ts.net",
                    bearerToken = "tok-cancel-sync",
                    lastPeerSyncCursor = "0",
                )
            }
            val page2Started = CompletableDeferred<Unit>()
            val neverFinish = CompletableDeferred<Unit>()
            val calls = AtomicInteger(0)
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = {
                        if (calls.incrementAndGet() == 1) {
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    buildSyncPageJson(
                                        entryId = "kept-page-1",
                                        syncSeq = 10L,
                                        serverHeadSeq = 40L,
                                        hasMore = true,
                                        remainingItems = 5L,
                                    ),
                            )
                        } else {
                            page2Started.complete(Unit)
                            neverFinish.await()
                            HttpResponse(statusCode = 200, body = "{}")
                        }
                    },
                )
            val vm =
                MainViewModel(repository = repo, settingsRepository = env.settings)
                    .also(createdViewModels::add)
            val shellJob = collectInBackground(vm.shellState)
            val inboxJob = collectInBackground(vm.inboxState)
            val settingsJob = collectInBackground(vm.settingsState)
            vm.shellState.first { !it.isInitialLoading }

            // Cancel when idle is a safe no-op
            vm.dispatch(MainAction.CancelSync)
            assertFalse(vm.shellState.value.isSyncing)
            assertNull(vm.shellState.value.statusBanner)

            vm.dispatch(MainAction.ManualRefresh)
            withContext(Dispatchers.Default) {
                withTimeout(ASYNC_TIMEOUT_MS) {
                    page2Started.await()
                    vm.shellState.first {
                        it.isSyncing && it.syncProgress.isActive && it.syncProgress.currentPage == 1
                    }
                }
            }
            assertTrue(vm.inboxState.value.isManualRefreshing)

            vm.dispatch(MainAction.CancelSync)
            val settledShell =
                withContext(Dispatchers.Default) {
                    withTimeout(ASYNC_TIMEOUT_MS) {
                        vm.shellState.first {
                            !it.isSyncing &&
                                !it.syncProgress.isActive &&
                                it.statusBanner == SYNC_STOPPED_MESSAGE
                        }
                    }
                }
            val settledInbox =
                withContext(Dispatchers.Default) {
                    withTimeout(ASYNC_TIMEOUT_MS) {
                        vm.inboxState.first { !it.isManualRefreshing && !it.isSyncing }
                    }
                }
            val settledSettings =
                withContext(Dispatchers.Default) {
                    withTimeout(ASYNC_TIMEOUT_MS) {
                        vm.settingsState.first { !it.isSyncing && !it.syncProgress.isActive }
                    }
                }

            assertFalse(settledShell.isSyncing)
            assertEquals(SyncProgressState.Idle, settledShell.syncProgress)
            assertEquals(SYNC_STOPPED_MESSAGE, settledShell.statusBanner)
            assertFalse(settledInbox.isManualRefreshing)
            assertNull(settledSettings.syncStatus.lastError)
            assertNotNull(env.database.dao().getEntryById("kept-page-1"))

            shellJob.cancel()
            inboxJob.cancel()
            settingsJob.cancel()
        }

    @Test
    fun `CancelSync does not cancel active OPML import and preserves isSyncing without progress banner`() =
        runTest {
            env.settings.update {
                it.copy(
                    serverUrl = "https://roche.tail1234.ts.net",
                    bearerToken = "tok-opml-isolation",
                )
            }
            val opmlRequestStarted = CompletableDeferred<Unit>()
            val allowOpmlFinish = CompletableDeferred<Unit>()
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = { req ->
                        if (req.url.endsWith("/api/v1/import/opml")) {
                            opmlRequestStarted.complete(Unit)
                            withTimeout(ASYNC_TIMEOUT_MS) { allowOpmlFinish.await() }
                            HttpResponse(statusCode = 200, body = """{"imported":1}""")
                        } else {
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    buildSyncPageJson(
                                        entryId = "after-opml-1",
                                        syncSeq = 1L,
                                        serverHeadSeq = 1L,
                                        hasMore = false,
                                    ),
                            )
                        }
                    },
                )
            val vm =
                MainViewModel(repository = repo, settingsRepository = env.settings)
                    .also(createdViewModels::add)
            val shellJob = collectInBackground(vm.shellState)
            vm.shellState.first { !it.isInitialLoading }

            val opmlXml =
                """<opml version="2.0"><body><outline text="Example" xmlUrl="https://example.com/rss.xml"/></body></opml>"""
            vm.dispatch(MainAction.ImportOpml(opmlXml))
            withContext(Dispatchers.Default) {
                withTimeout(ASYNC_TIMEOUT_MS) { opmlRequestStarted.await() }
            }

            // While OPML upload is in flight, isSyncing is true and syncProgress stays Idle
            val duringOpml =
                withContext(Dispatchers.Default) {
                    withTimeout(ASYNC_TIMEOUT_MS) { vm.shellState.first { it.isSyncing } }
                }
            assertTrue(duringOpml.isSyncing)
            assertFalse(duringOpml.syncProgress.isActive)

            // CancelSync must not cancel the OPML import
            vm.dispatch(MainAction.CancelSync)
            assertTrue(vm.shellState.value.isSyncing)

            allowOpmlFinish.complete(Unit)
            val afterOpml =
                withContext(Dispatchers.Default) {
                    withTimeout(ASYNC_TIMEOUT_MS) {
                        vm.shellState.first {
                            !it.isSyncing && it.statusBanner == "Imported 1 feed from OPML"
                        }
                    }
                }
            assertEquals("Imported 1 feed from OPML", afterOpml.statusBanner)
            shellJob.cancel()
        }

    @Test
    fun `piggybacked ManualRefresh settles cleanly when active SyncNow is cancelled`() = runTest {
        env.settings.update {
            it.copy(
                serverUrl = "https://roche.tail1234.ts.net",
                bearerToken = "tok-piggyback-cancel",
                lastPeerSyncCursor = "0",
            )
        }
        val page2Started = CompletableDeferred<Unit>()
        val neverFinish = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)
        val repo =
            mockRepository(
                database = env.database,
                settings = env.settings,
                transport = {
                    if (calls.incrementAndGet() == 1) {
                        HttpResponse(
                            statusCode = 200,
                            body =
                                buildSyncPageJson(
                                    entryId = "piggyback-page-1",
                                    syncSeq = 5L,
                                    serverHeadSeq = 20L,
                                    hasMore = true,
                                    remainingItems = 3L,
                                ),
                        )
                    } else {
                        page2Started.complete(Unit)
                        neverFinish.await()
                        HttpResponse(statusCode = 200, body = "{}")
                    }
                },
            )
        val vm =
            MainViewModel(repository = repo, settingsRepository = env.settings)
                .also(createdViewModels::add)
        val shellJob = collectInBackground(vm.shellState)
        val inboxJob = collectInBackground(vm.inboxState)
        vm.shellState.first { !it.isInitialLoading }

        vm.dispatch(MainAction.SyncNow)
        withContext(Dispatchers.Default) {
            withTimeout(ASYNC_TIMEOUT_MS) {
                page2Started.await()
                vm.shellState.first { it.isSyncing && it.syncProgress.isActive }
            }
        }

        // Pull-to-refresh while SyncNow already owns the sync lock attaches to it
        vm.dispatch(MainAction.ManualRefresh)
        val refreshingInbox =
            withContext(Dispatchers.Default) {
                withTimeout(ASYNC_TIMEOUT_MS) { vm.inboxState.first { it.isManualRefreshing } }
            }
        assertTrue(refreshingInbox.isManualRefreshing)

        vm.dispatch(MainAction.CancelSync)
        val settledShell =
            withContext(Dispatchers.Default) {
                withTimeout(ASYNC_TIMEOUT_MS) {
                    vm.shellState.first { !it.isSyncing && it.statusBanner == SYNC_STOPPED_MESSAGE }
                }
            }
        val settledInbox =
            withContext(Dispatchers.Default) {
                withTimeout(ASYNC_TIMEOUT_MS) {
                    vm.inboxState.first { !it.isManualRefreshing && !it.isSyncing }
                }
            }
        assertEquals(SYNC_STOPPED_MESSAGE, settledShell.statusBanner)
        assertFalse(settledInbox.isManualRefreshing)

        shellJob.cancel()
        inboxJob.cancel()
    }

    @Test
    fun `CancelSync stops active non-foreground sync in SyncManager and emits stopped message`() =
        runTest {
            env.settings.update {
                it.copy(
                    serverUrl = "https://roche.tail1234.ts.net",
                    bearerToken = "tok-non-fg-cancel",
                    lastPeerSyncCursor = "0",
                )
            }
            val page2Started = CompletableDeferred<Unit>()
            val neverFinish = CompletableDeferred<Unit>()
            val calls = AtomicInteger(0)
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = {
                        if (calls.incrementAndGet() == 1) {
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    buildSyncPageJson(
                                        entryId = "bg-kept-page-1",
                                        syncSeq = 10L,
                                        serverHeadSeq = 30L,
                                        hasMore = true,
                                        remainingItems = 4L,
                                    ),
                            )
                        } else {
                            page2Started.complete(Unit)
                            neverFinish.await()
                            HttpResponse(statusCode = 200, body = "{}")
                        }
                    },
                )
            val vm =
                MainViewModel(repository = repo, settingsRepository = env.settings)
                    .also(createdViewModels::add)
            val shellJob = collectInBackground(vm.shellState)
            val settingsJob = collectInBackground(vm.settingsState)
            vm.shellState.first { !it.isInitialLoading }

            val nonForegroundSync =
                backgroundScope.launch(Dispatchers.Default) { repo.sync.syncWithServer() }
            withContext(Dispatchers.Default) {
                withTimeout(ASYNC_TIMEOUT_MS) {
                    page2Started.await()
                    vm.shellState.first {
                        it.isSyncing && it.syncProgress.isActive && it.syncProgress.currentPage == 1
                    }
                    vm.settingsState.first { it.isSyncing && it.syncProgress.isActive }
                }
            }

            vm.dispatch(MainAction.CancelSync)
            withContext(Dispatchers.Default) {
                withTimeout(ASYNC_TIMEOUT_MS) { nonForegroundSync.join() }
            }
            val settledShell =
                withContext(Dispatchers.Default) {
                    withTimeout(ASYNC_TIMEOUT_MS) {
                        vm.shellState.first {
                            !it.isSyncing &&
                                !it.syncProgress.isActive &&
                                it.statusBanner == SYNC_STOPPED_MESSAGE
                        }
                    }
                }
            val settledSettings =
                withContext(Dispatchers.Default) {
                    withTimeout(ASYNC_TIMEOUT_MS) {
                        vm.settingsState.first { !it.isSyncing && !it.syncProgress.isActive }
                    }
                }

            assertTrue(nonForegroundSync.isCompleted)
            assertEquals(SYNC_STOPPED_MESSAGE, settledShell.statusBanner)
            assertEquals(SyncProgressState.Idle, settledShell.syncProgress)
            assertNull(settledSettings.syncStatus.lastError)
            assertNotNull(env.database.dao().getEntryById("bg-kept-page-1"))

            shellJob.cancel()
            settingsJob.cancel()
        }

    private fun buildSyncPageJson(
        entryId: String,
        syncSeq: Long,
        serverHeadSeq: Long,
        hasMore: Boolean,
        remainingItems: Long? = null,
    ): String {
        val remainingJson =
            if (hasMore && remainingItems != null) {
                ""","remaining_counts":{"feeds":0,"collections":0,"items":$remainingItems,""" +
                    """"collection_entries":0,"collection_generators":0,"consumption_log":0,""" +
                    """"comparisons":0,"tombstones":0,"boards":0,"board_item_states":0}"""
            } else {
                ""
            }
        return """{"server_peer_id":"server","sync_seq":$syncSeq,""" +
            """"server_head_seq":$serverHeadSeq,""" +
            """"server_hlc":"0017951000000$syncSeq-0000-server",""" +
            """"sync_timestamp":"$TEST_TS","has_more":$hasMore,"active_peers":[],""" +
            """"entries":[{"id":"$entryId","kind":"article",""" +
            """"title":"Synced Article $entryId",""" +
            """"url":"https://example.com/$entryId","status":"unread",""" +
            """"created_at":"$TEST_TS","updated_at":"$TEST_TS"}]""" +
            "$remainingJson}"
    }

    companion object {
        private const val TEST_TS = "2026-11-22T12:00:00Z"
        private const val ASYNC_TIMEOUT_MS = 10_000L
    }
}
