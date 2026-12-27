package com.grayvines.roche.data

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.grayvines.roche.core.LOCAL_PDF_SCHEME
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.formatUtcMillisIso
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.ItemTagRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TagRow
import com.grayvines.roche.data.local.enqueueAudioEntryInTx
import com.grayvines.roche.data.local.insertItemTag
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.local.upsertTag
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.inbox.BULK_DISMISS_CONFIRM_THRESHOLD
import com.grayvines.roche.ui.inbox.adjustBatchDismissSummaryForOptimisticStars
import com.grayvines.roche.ui.inbox.isBulkDismissConfirmEnabled
import com.grayvines.roche.ui.inbox.matchesBulkDismissCountInput
import com.grayvines.roche.ui.inbox.requiresTypedCountConfirmation
import com.grayvines.roche.ui.inbox.resolveInboxBatchDismissSummary
import com.grayvines.roche.ui.shell.BATCH_UNDO_SNACKBAR_AUTO_DISMISS_MS
import com.grayvines.roche.ui.shell.InboxUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.STATUS_SNACKBAR_AUTO_DISMISS_MS
import com.grayvines.roche.ui.shell.UNDO_SNACKBAR_AUTO_DISMISS_MS
import com.grayvines.roche.ui.shell.UndoActionEvent
import com.grayvines.roche.ui.shell.UndoActionKind
import com.grayvines.roche.ui.shell.batchDismissSummaryForScope
import com.grayvines.roche.ui.shell.resolveSnackbarAutoDismissMs
import java.io.File
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class BatchDismissSafetyAndPerformanceTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `batch dismiss protects in-progress, started-log, Up Next, and linked siblings everywhere`() =
        runTest {
            val env = TestRocheEnv(tempDir, "batch_dismiss_protection.preferences_pb")
            try {
                env.repository.catalog.ensureSystemSeeded()
                val dao = env.database.dao()
                seedProtectionFeeds(dao)
                val now = Instant.parse("2026-06-15T12:00:00Z")
                val pubIso = formatUtcMillisIso(now.minus(10, ChronoUnit.DAYS))

                seedProtectionFixtureItems(env, dao, pubIso)

                val matchingIds =
                    findMatchingUnreadIdsInDao(
                        dao = dao,
                        filter = InboxFilter.UNREAD,
                        formatFilter = InboxFormatFilter.ALL,
                        selectedFeedId = null,
                        selectedTag = null,
                        searchQuery = "",
                        optimisticFavorites = emptyMap(),
                        nowInstant = now,
                    )
                assertEquals(
                    setOf("e-plain", "e-low-prog", "e-abandoned-started"),
                    matchingIds.toSet(),
                )

                val window =
                    loadInboxWindowData(
                        dao = dao,
                        query = InboxWindowQuery(filter = InboxFilter.UNREAD),
                        recentCache = RecentEntryCache(),
                        nowInstant = now,
                    )
                assertEquals(3, window.batchDismissSummary.dismissibleCount)
                assertEquals(3, window.batchDismissSummary.olderThan7DaysCount)
                assertEquals(0, window.batchDismissSummary.olderThan30DaysCount)
                assertEquals(7, window.batchDismissSummary.protectedCount)

                // Tag-scoped summary must exclude non-feed (`inboxState = 'none'`) items.
                val tagWindow =
                    loadInboxWindowData(
                        dao = dao,
                        query = InboxWindowQuery(filter = InboxFilter.UNREAD, selectedTag = "rust"),
                        recentCache = RecentEntryCache(),
                        nowInstant = now,
                    )
                assertEquals(1, tagWindow.batchDismissSummary.dismissibleCount)
                assertEquals(0, tagWindow.batchDismissSummary.protectedCount)
                assertEquals(
                    listOf("e-plain"),
                    findMatchingUnreadIdsInDao(
                        dao = dao,
                        filter = InboxFilter.UNREAD,
                        formatFilter = InboxFormatFilter.ALL,
                        selectedFeedId = null,
                        selectedTag = "rust",
                        searchQuery = "",
                        optimisticFavorites = emptyMap(),
                        nowInstant = now,
                    ),
                )

                // Feed context modal retains total unreadCount while exposing dismissible vs
                // protected counts (including 1-hop linked sibling protection on FEED_YT).
                val feedModal = loadFeedContextModalDataFromDao(dao, FEED_MAIN)
                assertEquals(7, feedModal.feed?.unreadCount)
                assertEquals(3, feedModal.batchDismissSummary?.dismissibleCount)
                assertEquals(4, feedModal.batchDismissSummary?.protectedCount)

                val ytModal = loadFeedContextModalDataFromDao(dao, FEED_YT)
                assertEquals(3, ytModal.feed?.unreadCount)
                assertEquals(0, ytModal.batchDismissSummary?.dismissibleCount)
                assertEquals(3, ytModal.batchDismissSummary?.protectedCount)
                assertTrue(
                    findMatchingUnreadIdsInDao(
                            dao = dao,
                            filter = InboxFilter.UNREAD,
                            formatFilter = InboxFormatFilter.ALL,
                            selectedFeedId = FEED_YT,
                            selectedTag = null,
                            searchQuery = "",
                            optimisticFavorites = emptyMap(),
                            nowInstant = now,
                        )
                        .isEmpty()
                )

                // Direct archiveBatchWithOutcome with ALL IDs still refuses to dismiss protected
                // entries.
                val allSeededIds =
                    listOf(
                        "e-plain",
                        "e-low-prog",
                        "e-abandoned-started",
                        "e-in-progress",
                        "e-started-active",
                        "e-restarted",
                        "e-up-next",
                        "e-yt-unprog",
                        "e-pod-inprog",
                        "e-yt-upnext-sib",
                        "e-pod-upnext",
                        "e-yt-started-sib",
                        "e-pod-started",
                        "e-non-feed-tagged",
                    )
                val snapshots = env.repository.inbox.archiveBatchWithOutcome(allSeededIds).snapshots
                assertEquals(
                    setOf("e-plain", "e-low-prog", "e-abandoned-started"),
                    snapshots.map { it.itemId }.toSet(),
                )
                assertEquals("unread", dao.getItemById("e-in-progress")!!.status)
                assertEquals("unread", dao.getItemById("e-started-active")!!.status)
                assertEquals("unread", dao.getItemById("e-restarted")!!.status)
                assertEquals("unread", dao.getItemById("e-up-next")!!.status)
                assertEquals("unread", dao.getItemById("e-yt-unprog")!!.status)
                assertEquals("unread", dao.getItemById("e-yt-upnext-sib")!!.status)
                assertEquals("unread", dao.getItemById("e-yt-started-sib")!!.status)
                assertEquals("none", dao.getEntryStateById("e-non-feed-tagged")!!.inboxState)
            } finally {
                env.close()
            }
        }

    @Test
    fun `batchDismissSummary reflects full DB total past 150-row page window and olderThanDays cutoffs`() =
        runTest {
            val env = TestRocheEnv(tempDir, "batch_dismiss_window_summary.preferences_pb")
            try {
                env.repository.catalog.ensureSystemSeeded()
                val dao = env.database.dao()
                seedFeed(dao, FEED_MAIN, "Main Feed", "https://main.example.com/rss.xml")
                val now = Instant.parse("2026-06-15T12:00:00Z")
                val recentIso = formatUtcMillisIso(now.minus(2, ChronoUnit.DAYS))
                val tenDaysIso = formatUtcMillisIso(now.minus(10, ChronoUnit.DAYS))
                val fortyDaysIso = formatUtcMillisIso(now.minus(40, ChronoUnit.DAYS))

                // 60 recent, 70 aged 10d, 50 aged 40d -> 180 dismissible + 4 old protected items.
                seedBulkFeedEntries(
                    dao = dao,
                    feedId = FEED_MAIN,
                    count = 60,
                    idPrefix = "recent-",
                    publishedIso = recentIso,
                )
                seedBulkFeedEntries(
                    dao = dao,
                    feedId = FEED_MAIN,
                    count = 70,
                    idPrefix = "age10-",
                    publishedIso = tenDaysIso,
                )
                seedBulkFeedEntries(
                    dao = dao,
                    feedId = FEED_MAIN,
                    count = 50,
                    idPrefix = "age40-",
                    publishedIso = fortyDaysIso,
                )
                seedBulkFeedEntries(
                    dao = dao,
                    feedId = FEED_MAIN,
                    count = 4,
                    idPrefix = "prot40-",
                    publishedIso = fortyDaysIso,
                    progress = 0.35,
                )

                val window =
                    loadInboxWindowData(
                        dao = dao,
                        query =
                            InboxWindowQuery(
                                filter = InboxFilter.UNREAD,
                                limit = DEFAULT_INBOX_PAGE_SIZE,
                            ),
                        recentCache = RecentEntryCache(),
                        nowInstant = now,
                    )
                assertEquals(DEFAULT_INBOX_PAGE_SIZE, window.visibleEntries.size)
                assertTrue(window.hasMore)
                assertEquals(180, window.batchDismissSummary.dismissibleCount)
                assertEquals(120, window.batchDismissSummary.olderThan7DaysCount)
                assertEquals(50, window.batchDismissSummary.olderThan30DaysCount)
                assertEquals(4, window.batchDismissSummary.protectedCount)
                assertEquals(4, window.batchDismissSummary.protectedOlderThan7DaysCount)
                assertEquals(4, window.batchDismissSummary.protectedOlderThan30DaysCount)
                assertEquals(
                    formatUtcMillisIso(now.minus(7, ChronoUnit.DAYS)),
                    window.batchDismissSummary.cutoff7dIso,
                )
                assertEquals(
                    formatUtcMillisIso(now.minus(30, ChronoUnit.DAYS)),
                    window.batchDismissSummary.cutoff30dIso,
                )

                // Archived and Finished filters must always return zero counts.
                for (terminalFilter in listOf(InboxFilter.ARCHIVED, InboxFilter.FINISHED)) {
                    val termWindow =
                        loadInboxWindowData(
                            dao = dao,
                            query = InboxWindowQuery(filter = terminalFilter),
                            recentCache = RecentEntryCache(),
                            nowInstant = now,
                        )
                    assertEquals(InboxBatchDismissSummary(), termWindow.batchDismissSummary)
                }

                // olderThanDays queries filter strictly by cutoff and exclude protected items.
                val older7Ids =
                    findMatchingUnreadIdsInDao(
                        dao = dao,
                        filter = InboxFilter.UNREAD,
                        formatFilter = InboxFormatFilter.ALL,
                        selectedFeedId = null,
                        selectedTag = null,
                        searchQuery = "",
                        optimisticFavorites = emptyMap(),
                        olderThanDays = BATCH_DISMISS_OLDER_THAN_7_DAYS,
                        nowInstant = now,
                    )
                assertEquals(120, older7Ids.size)
                assertTrue(older7Ids.none { it.startsWith("recent-") || it.startsWith("prot40-") })

                val older30Ids =
                    findMatchingUnreadIdsInDao(
                        dao = dao,
                        filter = InboxFilter.UNREAD,
                        formatFilter = InboxFormatFilter.ALL,
                        selectedFeedId = null,
                        selectedTag = null,
                        searchQuery = "",
                        optimisticFavorites = emptyMap(),
                        olderThanDays = BATCH_DISMISS_OLDER_THAN_30_DAYS,
                        nowInstant = now,
                    )
                assertEquals(50, older30Ids.size)
                assertTrue(older30Ids.all { it.startsWith("age40-") })
            } finally {
                env.close()
            }
        }

    @Test
    fun `batched dismiss and restore handle 600+ items across chunk boundary with HLC, progress, localpdf, and post-finish guard`() =
        runTest {
            val env = TestRocheEnv(tempDir, "batch_dismiss_scale_600.preferences_pb")
            try {
                env.repository.catalog.ensureSystemSeeded()
                val dao = env.database.dao()
                seedFeed(dao, FEED_MAIN, "Main Feed", "https://main.example.com/rss.xml")
                val ts = "2026-06-01T12:00:00Z"

                // 590 regular syncable entries, 5 sub-threshold progress (0.02), 5 localpdf://, 5
                // protected in-progress (0.40) -> 605 total, 600 dismissible (> 450 SQL chunk).
                seedBulkFeedEntries(dao, FEED_MAIN, 590, "reg-", ts)
                seedBulkFeedEntries(dao, FEED_MAIN, 5, "subprog-", ts, progress = 0.02)
                seedBulkFeedEntries(
                    dao = dao,
                    feedId = FEED_MAIN,
                    count = 5,
                    idPrefix = "lpdf-",
                    publishedIso = ts,
                    urlPrefix = "${LOCAL_PDF_SCHEME}doc-",
                    isLocalDirty = false,
                )
                seedBulkFeedEntries(dao, FEED_MAIN, 5, "inprog-", ts, progress = 0.40)

                val snapshots =
                    env.repository.inbox
                        .archiveBatchWithOutcome(
                            entryIds = emptyList(),
                            feedId = null,
                            allUnread = true,
                        )
                        .snapshots
                assertEquals(600, snapshots.size)

                val dismissedReg = dao.getEntryStateById("reg-0")!!
                val dismissedLast = dao.getEntryStateById("reg-589")!!
                val dismissedSubProg = dao.getEntryStateById("subprog-0")!!
                val dismissedLocalPdf = dao.getEntryStateById("lpdf-0")!!
                val untouchedInProg = dao.getEntryStateById("inprog-0")!!

                // Batched dismiss uses a single HLC tick for the whole batch.
                assertEquals("dismissed", dismissedReg.inboxState)
                assertEquals(dismissedReg.hlc, dismissedLast.hlc)
                assertTrue(dismissedReg.isLocalDirty)
                assertEquals(0.02, dismissedSubProg.progress, 0.0001)
                assertEquals("dismissed", dismissedLocalPdf.inboxState)
                assertFalse(dismissedLocalPdf.isLocalDirty)
                assertEquals("unread", untouchedInProg.inboxState)

                // Finish one dismissed item after the batch dismiss -> undo must NOT clobber it!
                env.repository.inbox.markFeedItemFinished("reg-10")
                assertTrue(dao.getItemStateById("reg-10")!!.isFinished)

                val restoredCount = env.repository.inbox.restoreArchiveSnapshots(snapshots)
                assertEquals(599, restoredCount)

                val restoredReg = dao.getEntryStateById("reg-0")!!
                val restoredLast = dao.getEntryStateById("reg-589")!!
                val restoredSubProg = dao.getEntryStateById("subprog-0")!!
                val restoredLocalPdf = dao.getEntryStateById("lpdf-0")!!
                val finishedAfter = dao.getItemStateById("reg-10")!!

                assertEquals("unread", restoredReg.inboxState)
                assertEquals("unread", restoredLast.inboxState)
                assertEquals(restoredReg.hlc, restoredLast.hlc)
                assertNotEquals(dismissedReg.hlc, restoredReg.hlc)
                assertTrue(restoredReg.hlc > dismissedReg.hlc)
                assertTrue(restoredReg.isLocalDirty)
                assertEquals(0.02, restoredSubProg.progress, 0.0001)
                assertEquals("unread", restoredLocalPdf.inboxState)
                assertFalse(restoredLocalPdf.isLocalDirty)
                // Finished item was NOT reverted to unread.
                assertTrue(finishedAfter.isFinished)
                assertEquals("dismissed", dao.getEntryStateById("reg-10")!!.inboxState)
            } finally {
                env.close()
            }
        }

    @Test
    fun `batched getDirectLiveLinkedSiblingIdsForEntries resolves live siblings and merged IDs in one read tx`() =
        runTest {
            val env = TestRocheEnv(tempDir, "batch_simulcast_siblings.preferences_pb")
            try {
                val dao = env.database.dao()
                seedProtectionFeeds(dao)
                val ts = "2026-06-01T12:00:00Z"
                dao.upsertItem(sampleRow("pod-1", FEED_POD, ts, kind = "podcast_episode"))
                dao.upsertItem(
                    sampleRow("yt-1", FEED_YT, ts, kind = "video", contentType = "video")
                )
                dao.upsertItem(sampleRow("pod-2", FEED_POD, ts, kind = "podcast_episode"))
                dao.upsertItem(
                    sampleRow("yt-2", FEED_YT, ts, kind = "video", contentType = "video")
                )
                dao.upsertItem(sampleRow("pod-unlinked", FEED_POD, ts, kind = "podcast_episode"))
                dao.upsertItem(
                    sampleRow("yt-unlinked", FEED_YT, ts, kind = "video", contentType = "video")
                )
                env.repository.simulcast.linkEntries("pod-1", "yt-1")
                env.repository.simulcast.linkEntries("pod-2", "yt-2")
                env.repository.simulcast.linkEntries("pod-unlinked", "yt-unlinked")
                env.repository.simulcast.unlinkEntryPair("pod-unlinked", "yt-unlinked")

                // Add a merged duplicate pointing at pod-2 to verify batch merge following.
                dao.upsertEntry(
                    EntryEntity(
                        id = "pod-2-dup",
                        kind = "podcast_episode",
                        title = "Dup",
                        mergedIntoId = "pod-2",
                        createdAt = ts,
                        updatedAt = ts,
                        hlc = "1-0-n",
                    )
                )

                val siblings =
                    env.repository.simulcast.getDirectLiveLinkedSiblingIdsForEntries(
                        listOf("pod-1", "pod-2-dup", "pod-unlinked")
                    )
                assertEquals(setOf("yt-1", "yt-2"), siblings)
            } finally {
                env.close()
            }
        }

    @Test
    fun `ArchiveVisibleEntries with olderThanDays dismisses only older eligible items via ViewModel`() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher())
            val env = TestRocheEnv(tempDir, "vm_archive_older_than.preferences_pb")
            var vm: MainViewModel? = null
            try {
                env.repository.catalog.ensureSystemSeeded()
                val dao = env.database.dao()
                seedFeed(dao, FEED_MAIN, "Main Feed", "https://main.example.com/rss.xml")
                val now = Instant.now()
                dao.upsertItem(
                    sampleRow(
                        "fresh-1",
                        FEED_MAIN,
                        formatUtcMillisIso(now.minus(1, ChronoUnit.DAYS)),
                    )
                )
                dao.upsertItem(
                    sampleRow(
                        "old-1",
                        FEED_MAIN,
                        formatUtcMillisIso(now.minus(15, ChronoUnit.DAYS)),
                    )
                )
                dao.upsertItem(
                    sampleRow(
                        id = "old-inprog",
                        feedId = FEED_MAIN,
                        ts = formatUtcMillisIso(now.minus(20, ChronoUnit.DAYS)),
                        progress = 0.5,
                    )
                )

                val model =
                    MainViewModel(
                            repository = env.repository,
                            settingsRepository = env.settings,
                            savedStateHandle = SavedStateHandle(),
                        )
                        .also { vm = it }
                val shellJob = collectInBackground(model.shellState)
                val inboxJob = collectInBackground(model.inboxState)

                model.inboxState.first { !it.isInitialLoading && it.visibleEntries.size == 3 }
                model.dispatch(MainAction.ArchiveVisibleEntries(olderThanDays = 7))
                model.shellState.first { it.undoEvent?.kind is UndoActionKind.RestoreBatchArchive }

                assertEquals("unread", dao.getItemById("fresh-1")!!.status)
                assertEquals("archived", dao.getItemById("old-1")!!.status)
                assertEquals("unread", dao.getItemById("old-inprog")!!.status)

                // Undo restores 1 entry with singular grammar ("Restored 1 entry").
                model.dispatch(MainAction.UndoLastArchive)
                val restoredBanner =
                    model.shellState.first { it.statusBanner == "Restored 1 entry" }
                assertEquals("Restored 1 entry", restoredBanner.statusBanner)
                assertEquals("unread", dao.getItemById("old-1")!!.status)

                shellJob.cancel()
                inboxJob.cancel()
            } finally {
                vm?.playerController?.releaseController()
                vm?.let { runBlocking { it.viewModelScope.coroutineContext[Job]?.cancelAndJoin() } }
                env.close()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `high-threshold confirmation, optimistic star summary, scope retention, and snackbar timeout work accurately`() {
        assertFalse(requiresTypedCountConfirmation(BULK_DISMISS_CONFIRM_THRESHOLD))
        assertTrue(requiresTypedCountConfirmation(BULK_DISMISS_CONFIRM_THRESHOLD + 1))

        assertTrue(isBulkDismissConfirmEnabled(count = 50, typedInput = ""))
        assertFalse(isBulkDismissConfirmEnabled(count = 51, typedInput = ""))
        assertFalse(isBulkDismissConfirmEnabled(count = 51, typedInput = "50"))
        assertFalse(isBulkDismissConfirmEnabled(count = 51, typedInput = "051"))
        assertTrue(isBulkDismissConfirmEnabled(count = 51, typedInput = " 51 "))
        assertTrue(matchesBulkDismissCountInput(" 1,234 ", 1234))
        assertTrue(matchesBulkDismissCountInput("3000", 3000))
        assertFalse(matchesBulkDismissCountInput("3,00", 3000))
        assertFalse(isBulkDismissConfirmEnabled(count = 0, typedInput = "0"))

        assertEquals(STATUS_SNACKBAR_AUTO_DISMISS_MS, resolveSnackbarAutoDismissMs(null))
        assertEquals(
            UNDO_SNACKBAR_AUTO_DISMISS_MS,
            resolveSnackbarAutoDismissMs(
                UndoActionEvent(
                    "Dismissed",
                    UndoActionKind.RestoreEntryArchive("a", ItemStatus.UNREAD),
                )
            ),
        )
        assertEquals(
            15_000L,
            resolveSnackbarAutoDismissMs(
                UndoActionEvent("Dismissed 10", UndoActionKind.RestoreBatchArchive(emptyList()))
            ),
        )
        assertEquals(15_000L, BATCH_UNDO_SNACKBAR_AUTO_DISMISS_MS)

        // Scope isolation during predictive back + fallback when summary is null.
        val unscopedSum =
            InboxBatchDismissSummary(dismissibleCount = 300, olderThan7DaysCount = 100)
        val tagSum = InboxBatchDismissSummary(dismissibleCount = 12, olderThan7DaysCount = 4)
        val stateWithScopes =
            InboxUiState(
                isInitialLoading = false,
                selectedTag = "systems",
                batchDismissSummary = tagSum,
                unscopedBatchDismissSummary = unscopedSum,
                batchDismissSummaryByTag = mapOf("systems" to tagSum),
            )
        assertEquals(unscopedSum, stateWithScopes.batchDismissSummaryForScope(null, null))
        assertEquals(tagSum, stateWithScopes.batchDismissSummaryForScope(null, "Systems"))

        val now = Instant.parse("2026-06-15T12:00:00Z")
        val oldFavEntry =
            sampleInboxEntry(
                id = "star-1",
                isFavorite = true,
                publishedAt = formatUtcMillisIso(now.minus(40, ChronoUnit.DAYS)),
            )
        val newUnstarredProt =
            sampleInboxEntry(
                id = "star-2",
                isFavorite = false,
                readProgress = 0.4,
                publishedAt = formatUtcMillisIso(now.minus(10, ChronoUnit.DAYS)),
            )
        val adjusted =
            adjustBatchDismissSummaryForOptimisticStars(
                base =
                    InboxBatchDismissSummary(
                        dismissibleCount = 5,
                        olderThan7DaysCount = 3,
                        olderThan30DaysCount = 2,
                        protectedCount = 1,
                    ),
                query = InboxWindowQuery(filter = InboxFilter.STARRED),
                loadedEntriesById = mapOf(oldFavEntry.id to oldFavEntry),
                audioQueueEntryIds = emptyList(),
                optimisticFavorites = mapOf("star-1" to false, "star-2" to true),
                lookupRecentEntry = { id -> if (id == "star-2") newUnstarredProt else null },
                nowInstant = now,
            )
        assertEquals(4, adjusted.dismissibleCount)
        assertEquals(2, adjusted.olderThan7DaysCount)
        assertEquals(1, adjusted.olderThan30DaysCount)
        assertEquals(2, adjusted.protectedCount)

        // Fallback summary excludes in-progress and Audio Up Next entries.
        val fallbackState =
            InboxUiState(
                isInitialLoading = false,
                audioQueueEntryIds = listOf("q-1"),
            )
        val fallback =
            resolveInboxBatchDismissSummary(
                state = fallbackState,
                entries =
                    listOf(
                        sampleInboxEntry("ok-1"),
                        sampleInboxEntry("prog-1", readProgress = 0.25),
                        sampleInboxEntry("q-1"),
                    ),
                selectedFeedId = null,
                selectedTag = null,
            )
        assertEquals(1, fallback.dismissibleCount)
        assertEquals(2, fallback.protectedCount)
    }

    private suspend fun seedProtectionFeeds(dao: RocheDao) {
        seedFeed(dao, FEED_MAIN, "Main Feed", "https://main.example.com/rss.xml")
        seedFeed(dao, FEED_POD, "Pod Feed", "https://pod.example.com/rss.xml", feedType = "podcast")
        seedFeed(dao, FEED_YT, "YT Feed", "https://yt.example.com/rss.xml", feedType = "youtube")
    }

    private suspend fun seedFeed(
        dao: RocheDao,
        id: String,
        title: String,
        url: String,
        feedType: String = "rss",
    ) {
        dao.upsertFeed(
            FeedRow(
                id = id,
                title = title,
                url = url,
                feedType = feedType,
                showInInbox = true,
            )
        )
    }

    private suspend fun seedProtectionFixtureItems(
        env: TestRocheEnv,
        dao: RocheDao,
        pubIso: String,
    ) {
        // 3 eligible items in FEED_MAIN
        dao.upsertItem(sampleRow("e-plain", FEED_MAIN, pubIso))
        dao.upsertItem(sampleRow("e-low-prog", FEED_MAIN, pubIso, progress = 0.02))
        dao.upsertItem(sampleRow("e-abandoned-started", FEED_MAIN, pubIso))
        dao.upsertConsumptionLog(
            ConsumptionLogEntity(
                id = "log-st-ab-1",
                entryId = "e-abandoned-started",
                ts = "2026-06-10T10:00:00Z",
                status = "started",
                createdAt = "2026-06-10T10:00:00Z",
                hlc = "10-0-n",
            )
        )
        dao.upsertConsumptionLog(
            ConsumptionLogEntity(
                id = "log-st-ab-2",
                entryId = "e-abandoned-started",
                ts = "2026-06-11T10:00:00Z",
                status = "abandoned",
                createdAt = "2026-06-11T10:00:00Z",
                hlc = "11-0-n",
            )
        )

        // 4 directly protected items in FEED_MAIN
        dao.upsertItem(sampleRow("e-in-progress", FEED_MAIN, pubIso, progress = 0.25))
        dao.upsertItem(sampleRow("e-started-active", FEED_MAIN, pubIso))
        dao.upsertConsumptionLog(
            ConsumptionLogEntity(
                id = "log-st-active",
                entryId = "e-started-active",
                ts = "2026-06-12T10:00:00Z",
                status = "started",
                createdAt = "2026-06-12T10:00:00Z",
                hlc = "12-0-n",
            )
        )
        dao.upsertItem(sampleRow("e-restarted", FEED_MAIN, pubIso))
        dao.upsertConsumptionLog(
            ConsumptionLogEntity(
                id = "log-re-1",
                entryId = "e-restarted",
                ts = "2026-06-10T10:00:00Z",
                status = "started",
                createdAt = "2026-06-10T10:00:00Z",
                hlc = "13-0-n",
            )
        )
        dao.upsertConsumptionLog(
            ConsumptionLogEntity(
                id = "log-re-2",
                entryId = "e-restarted",
                ts = "2026-06-11T10:00:00Z",
                status = "abandoned",
                createdAt = "2026-06-11T10:00:00Z",
                hlc = "14-0-n",
            )
        )
        dao.upsertConsumptionLog(
            ConsumptionLogEntity(
                id = "log-re-3",
                entryId = "e-restarted",
                ts = "2026-06-12T10:00:00Z",
                status = "started",
                createdAt = "2026-06-12T10:00:00Z",
                hlc = "15-0-n",
            )
        )
        dao.upsertItem(
            sampleRow(
                id = "e-up-next",
                feedId = FEED_MAIN,
                ts = pubIso,
                kind = "podcast_episode",
                contentType = "audio",
            )
        )
        dao.enqueueAudioEntryInTx("e-up-next", nodeId = "test")

        // 3 linked simulcast pairs where sibling protection protects the unprogressed counterpart
        // Pair 1: YT unprogressed, linked Pod in-progress
        dao.upsertItem(
            sampleRow("e-yt-unprog", FEED_YT, pubIso, kind = "video", contentType = "video")
        )
        dao.upsertItem(
            sampleRow(
                id = "e-pod-inprog",
                feedId = FEED_POD,
                ts = pubIso,
                kind = "podcast_episode",
                contentType = "audio",
                progress = 0.25,
            )
        )
        env.repository.simulcast.linkEntries("e-yt-unprog", "e-pod-inprog")

        // Pair 2: YT unprogressed, linked Pod in Audio Up Next
        dao.upsertItem(
            sampleRow("e-yt-upnext-sib", FEED_YT, pubIso, kind = "video", contentType = "video")
        )
        dao.upsertItem(
            sampleRow(
                id = "e-pod-upnext",
                feedId = FEED_POD,
                ts = pubIso,
                kind = "podcast_episode",
                contentType = "audio",
            )
        )
        dao.upsertCollectionEntry(
            CollectionEntryEntity(
                collectionId = UP_NEXT_COLLECTION_ID,
                entryId = "e-pod-upnext",
                addedAt = pubIso,
            )
        )
        env.repository.simulcast.linkEntries("e-yt-upnext-sib", "e-pod-upnext")

        // Pair 3: YT unprogressed, linked Pod has active 'started' log
        dao.upsertItem(
            sampleRow("e-yt-started-sib", FEED_YT, pubIso, kind = "video", contentType = "video")
        )
        dao.upsertItem(
            sampleRow(
                id = "e-pod-started",
                feedId = FEED_POD,
                ts = pubIso,
                kind = "podcast_episode",
                contentType = "audio",
            )
        )
        dao.upsertConsumptionLog(
            ConsumptionLogEntity(
                id = "log-sib-started",
                entryId = "e-pod-started",
                ts = "2026-06-13T10:00:00Z",
                status = "started",
                createdAt = "2026-06-13T10:00:00Z",
                hlc = "16-0-n",
            )
        )
        env.repository.simulcast.linkEntries("e-yt-started-sib", "e-pod-started")

        // Tag-scoped non-feed item (`inboxState = 'none'`) must NOT be counted as dismissible
        dao.upsertTag(TagRow(id = "tag-rust", name = "rust"))
        dao.insertItemTag(ItemTagRow(itemId = "e-plain", tagId = "tag-rust"))
        dao.upsertItem(
            sampleRow(
                id = "e-non-feed-tagged",
                feedId = null,
                ts = pubIso,
                inboxState = "none",
            )
        )
        dao.insertItemTag(ItemTagRow(itemId = "e-non-feed-tagged", tagId = "tag-rust"))
    }

    private suspend fun seedBulkFeedEntries(
        dao: RocheDao,
        feedId: String,
        count: Int,
        idPrefix: String,
        publishedIso: String,
        progress: Double = 0.0,
        urlPrefix: String = "https://main.example.com/",
        isLocalDirty: Boolean = false,
    ) {
        val entries = ArrayList<EntryEntity>(count)
        val states = ArrayList<EntryStateEntity>(count)
        val contents = ArrayList<EntryContentEntity>(count)
        val memberships = ArrayList<CollectionEntryEntity>(count)
        for (i in 0 until count) {
            val id = "$idPrefix$i"
            entries.add(
                EntryEntity(
                    id = id,
                    kind = "article",
                    title = "Entry $id",
                    url = "$urlPrefix$id",
                    publishedAt = publishedIso,
                    createdAt = publishedIso,
                    updatedAt = publishedIso,
                    hlc = "1-0-seed",
                    isLocalDirty = isLocalDirty,
                )
            )
            states.add(
                EntryStateEntity(
                    entryId = id,
                    inboxState = "unread",
                    progress = progress,
                    updatedAt = publishedIso,
                    hlc = "1-0-seed",
                    isLocalDirty = isLocalDirty,
                )
            )
            contents.add(
                EntryContentEntity(
                    entryId = id,
                    contentType = "article",
                    contentText = "Body $id",
                )
            )
            memberships.add(
                CollectionEntryEntity(
                    collectionId = feedId,
                    entryId = id,
                    addedAt = publishedIso,
                )
            )
        }
        dao.executeInTransaction {
            for (chunk in entries.chunked(400)) dao.upsertEntries(chunk)
            for (chunk in states.chunked(400)) dao.insertEntryStatesIgnore(chunk)
            for (chunk in contents.chunked(400)) dao.insertEntryContentsIgnore(chunk)
            for (chunk in memberships.chunked(400)) dao.upsertCollectionEntries(chunk)
        }
    }

    private fun sampleRow(
        id: String,
        feedId: String?,
        ts: String,
        kind: String = "article",
        contentType: String = "article",
        progress: Double = 0.0,
        inboxState: String = if (feedId != null) "unread" else "none",
    ): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = "Feed",
            title = "Title $id",
            url = "https://example.com/$id",
            author = "Ada",
            summary = "Summary",
            contentText = "Body",
            contentHtml = "<p>Body</p>",
            contentType = contentType,
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = ts,
            createdAt = ts,
            readProgress = progress,
            thumbnailMediaId = null,
            duration = null,
            inboxState = inboxState,
            entryKind = kind,
        )

    private fun sampleInboxEntry(
        id: String,
        isFavorite: Boolean = false,
        readProgress: Double = 0.0,
        publishedAt: String = "2026-06-10T12:00:00Z",
    ): InboxEntry =
        InboxEntry(
            id = id,
            feedId = FEED_MAIN,
            feedTitle = "Main Feed",
            title = "Entry $id",
            url = "https://main.example.com/$id",
            author = "Ada",
            summary = "Summary",
            contentText = "Body",
            contentHtml = "<p>Body</p>",
            contentType = ContentType.ARTICLE,
            status = ItemStatus.UNREAD,
            isFavorite = isFavorite,
            isCachedOffline = false,
            publishedAt = publishedAt,
            createdAt = publishedAt,
            readProgress = readProgress,
            thumbnailMediaId = null,
            duration = null,
            tags = emptyList(),
            entryKind = EntryKind.ARTICLE,
            inFeedInbox = true,
            feedShowsInInbox = true,
        )

    private companion object {
        private const val FEED_MAIN = "feed-main"
        private const val FEED_POD = "feed-pod"
        private const val FEED_YT = "feed-yt"
    }
}
