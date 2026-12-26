package com.grayvines.roche.data

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.grayvines.roche.core.FLAG_LOCAL_HLC
import com.grayvines.roche.core.formatUtcMillisIso
import com.grayvines.roche.data.local.EntryLinkEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.ItemTagRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TagRow
import com.grayvines.roche.data.local.enqueueAudioEntryInTx
import com.grayvines.roche.data.local.getAudioQueueEntryIds
import com.grayvines.roche.data.local.insertItemTag
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.local.upsertTag
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.EntryLinkOrigin
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.LinkStatus
import com.grayvines.roche.ui.inbox.adjustBatchDismissSummaryForOptimisticStars
import com.grayvines.roche.ui.inbox.matchesBulkDismissCountInput
import com.grayvines.roche.ui.inbox.resolveInboxBatchDismissSummary
import com.grayvines.roche.ui.shell.InboxUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.UndoActionKind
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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class BatchDismissEdgeCasesAndUiLogicTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `optimistic unstar after DB commit does not double-decrement and propagates age-scoped protected counts`() {
        val now = Instant.parse("2026-06-15T12:00:00Z")
        val cutoff7d = formatUtcMillisIso(now.minus(7, ChronoUnit.DAYS))
        val cutoff30d = formatUtcMillisIso(now.minus(30, ChronoUnit.DAYS))
        val staleCachedUnstarred =
            sampleEntry(
                id = "star-committed",
                isFavorite = true,
                publishedAt = formatUtcMillisIso(now.minus(40, ChronoUnit.DAYS)),
            )
        val newlyStarredOldProtected =
            sampleEntry(
                id = "star-prot-40d",
                isFavorite = false,
                readProgress = 0.5,
                publishedAt = formatUtcMillisIso(now.minus(40, ChronoUnit.DAYS)),
            )
        val base =
            InboxBatchDismissSummary(
                dismissibleCount = 3,
                olderThan7DaysCount = 2,
                olderThan30DaysCount = 1,
                protectedCount = 1,
                protectedOlderThan7DaysCount = 1,
                protectedOlderThan30DaysCount = 0,
                cutoff7dIso = cutoff7d,
                cutoff30dIso = cutoff30d,
            )

        // star-committed is absent from loadedEntriesById (already removed by DB unstar),
        // even though lookupRecentEntry still holds a stale isFavorite = true copy -> MUST NOT
        // double-decrement!
        val adjusted =
            adjustBatchDismissSummaryForOptimisticStars(
                base = base,
                query = InboxWindowQuery(filter = InboxFilter.STARRED),
                loadedEntriesById = emptyMap(),
                audioQueueEntryIds = emptyList(),
                optimisticFavorites = mapOf("star-committed" to false, "star-prot-40d" to true),
                lookupRecentEntry = { id ->
                    when (id) {
                        "star-committed" -> staleCachedUnstarred
                        "star-prot-40d" -> newlyStarredOldProtected
                        else -> null
                    }
                },
                nowInstant = now,
            )
        assertEquals(3, adjusted.dismissibleCount)
        assertEquals(2, adjusted.olderThan7DaysCount)
        assertEquals(1, adjusted.olderThan30DaysCount)
        assertEquals(2, adjusted.protectedCount)
        assertEquals(2, adjusted.protectedOlderThan7DaysCount)
        assertEquals(1, adjusted.protectedOlderThan30DaysCount)
        assertEquals(cutoff7d, adjusted.cutoff7dIso)
        assertEquals(cutoff30d, adjusted.cutoff30dIso)
    }

    @Test
    fun `expectedMaxCount aborts without mutating rows when new items arrive before confirm`() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher())
            val env = TestRocheEnv(tempDir, "batch_dismiss_toctou_abort.preferences_pb")
            var vm: MainViewModel? = null
            try {
                env.repository.catalog.ensureSystemSeeded()
                val dao = env.database.dao()
                seedFeed(dao, FEED_MAIN, "Main Feed", "https://main.example.com/rss.xml")
                val ts = "2026-06-01T12:00:00Z"
                dao.upsertItem(sampleRow("e-1", FEED_MAIN, ts))
                dao.upsertItem(sampleRow("e-2", FEED_MAIN, ts))
                dao.upsertItem(sampleRow("e-3", FEED_MAIN, ts))

                // Direct repository check: 3 items present > expectedMaxCount = 2 -> abort cleanly.
                val repoOutcome =
                    env.repository.inbox.archiveBatchWithOutcome(
                        entryIds = emptyList(),
                        feedId = FEED_MAIN,
                        expectedMaxCount = 2,
                    )
                assertTrue(repoOutcome.abortedNewItemsArrived)
                assertTrue(repoOutcome.snapshots.isEmpty())
                assertEquals("unread", dao.getItemById("e-1")!!.status)
                assertEquals("unread", dao.getItemById("e-2")!!.status)
                assertEquals("unread", dao.getItemById("e-3")!!.status)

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

                // ViewModel ArchiveVisibleEntries aborts when expectedMaxCount < current count.
                model.dispatch(MainAction.ArchiveVisibleEntries(expectedMaxCount = 2))
                val abortedVisible =
                    model.shellState.first {
                        it.statusBanner == BATCH_DISMISS_NEW_ITEMS_ARRIVED_MESSAGE
                    }
                assertEquals(BATCH_DISMISS_NEW_ITEMS_ARRIVED_MESSAGE, abortedVisible.statusBanner)
                assertEquals("unread", dao.getItemById("e-1")!!.status)

                // ViewModel ArchiveFeedUnread aborts cleanly inside write tx too.
                model.dispatch(MainAction.DismissMessages)
                model.shellState.first { it.statusBanner == null }
                model.dispatch(
                    MainAction.ArchiveFeedUnread(feedId = FEED_MAIN, expectedMaxCount = 2)
                )
                val abortedFeed =
                    model.shellState.first {
                        it.statusBanner == BATCH_DISMISS_NEW_ITEMS_ARRIVED_MESSAGE
                    }
                assertEquals(BATCH_DISMISS_NEW_ITEMS_ARRIVED_MESSAGE, abortedFeed.statusBanner)
                assertEquals("unread", dao.getItemById("e-3")!!.status)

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
    fun `1-hop cleanup does not evict 2-hop rejected sibling in Audio Up Next during batch dismiss`() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher())
            val env = TestRocheEnv(tempDir, "batch_dismiss_2hop_upnext.preferences_pb")
            var vm: MainViewModel? = null
            try {
                env.repository.catalog.ensureSystemSeeded()
                val dao = env.database.dao()
                seedFeed(dao, FEED_MAIN, "Blog", "https://main.example.com/rss.xml")
                seedFeed(dao, FEED_YT, "YT", "https://yt.example.com/rss.xml", feedType = "youtube")
                seedFeed(
                    dao,
                    FEED_POD,
                    "Pod",
                    "https://pod.example.com/rss.xml",
                    feedType = "podcast",
                )
                val ts = "2026-06-01T12:00:00Z"

                dao.upsertItem(sampleRow("e-a", FEED_MAIN, ts))
                dao.upsertItem(sampleRow("e-b", FEED_YT, ts, kind = "video", contentType = "video"))
                dao.upsertItem(
                    sampleRow("e-c", FEED_POD, ts, kind = "podcast_episode", contentType = "audio")
                )
                // A--B linked, B--C linked, A--C explicitly rejected (2-hop path only).
                dao.upsertEntryLinks(
                    listOf(
                        EntryLinkEntity(
                            entryAId = "e-a",
                            entryBId = "e-b",
                            status = LinkStatus.LINKED.wireValue,
                            origin = EntryLinkOrigin.MANUAL.wireValue,
                            createdAt = ts,
                            updatedAt = ts,
                            hlc = "10-0-n",
                        ),
                        EntryLinkEntity(
                            entryAId = "e-b",
                            entryBId = "e-c",
                            status = LinkStatus.LINKED.wireValue,
                            origin = EntryLinkOrigin.MANUAL.wireValue,
                            createdAt = ts,
                            updatedAt = ts,
                            hlc = "11-0-n",
                        ),
                        EntryLinkEntity(
                            entryAId = "e-a",
                            entryBId = "e-c",
                            status = LinkStatus.REJECTED.wireValue,
                            origin = EntryLinkOrigin.MANUAL.wireValue,
                            createdAt = ts,
                            updatedAt = ts,
                            hlc = "12-0-n",
                        ),
                    )
                )
                dao.enqueueAudioEntryInTx("e-c", nodeId = "test")
                assertEquals(listOf("e-c"), dao.getAudioQueueEntryIds())

                // Direct 1-hop lookup from e-a returns ONLY e-b (never 2-hop e-c).
                assertEquals(
                    setOf("e-b"),
                    env.repository.simulcast.getDirectLiveLinkedSiblingIdsForEntries(listOf("e-a")),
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
                model.inboxState.first { !it.isInitialLoading && it.visibleEntries.isNotEmpty() }

                // Batch dismiss FEED_MAIN (contains e-a). e-c MUST stay in Audio Up Next!
                model.dispatch(MainAction.ArchiveFeedUnread(feedId = FEED_MAIN))
                model.shellState.first { it.undoEvent?.kind is UndoActionKind.RestoreBatchArchive }

                assertEquals("dismissed", dao.getEntryStateById("e-a")!!.inboxState)
                assertEquals(listOf("e-c"), dao.getAudioQueueEntryIds())
                assertEquals("unread", dao.getEntryStateById("e-c")!!.inboxState)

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
    fun `batch undo restores dismissed linked sibling, skips sibling-finished entries, and skips HLC tick on 0-row undo`() =
        runTest {
            val env = TestRocheEnv(tempDir, "batch_undo_simulcast_parity.preferences_pb")
            try {
                env.repository.catalog.ensureSystemSeeded()
                val dao = env.database.dao()
                seedFeed(
                    dao,
                    FEED_POD,
                    "Pod",
                    "https://pod.example.com/rss.xml",
                    feedType = "podcast",
                )
                seedFeed(dao, FEED_YT, "YT", "https://yt.example.com/rss.xml", feedType = "youtube")
                val ts = "2026-06-01T12:00:00Z"

                // Pair 1: both pod-1 and yt-1 end up dismissed -> restoring pod-1 also restores
                // yt-1 so pod-1 is visible as unread!
                dao.upsertItem(
                    sampleRow(
                        "pod-1",
                        FEED_POD,
                        ts,
                        kind = "podcast_episode",
                        contentType = "audio",
                    )
                )
                dao.upsertItem(
                    sampleRow("yt-1", FEED_YT, ts, kind = "video", contentType = "video")
                )
                env.repository.simulcast.linkEntries("pod-1", "yt-1")

                // Pair 2: pod-2 dismissed, then yt-2 finished afterwards -> undo skips pod-2!
                dao.upsertItem(
                    sampleRow(
                        "pod-2",
                        FEED_POD,
                        ts,
                        kind = "podcast_episode",
                        contentType = "audio",
                    )
                )
                dao.upsertItem(
                    sampleRow("yt-2", FEED_YT, ts, kind = "video", contentType = "video")
                )
                env.repository.simulcast.linkEntries("pod-2", "yt-2")

                val snapshots =
                    env.repository.inbox.archiveBatchWithOutcome(listOf("pod-1", "pod-2")).snapshots
                assertEquals(2, snapshots.size)

                // Mark yt-1 dismissed separately too, and finish yt-2 after dismissal.
                dao.upsertEntryState(dao.getEntryStateById("yt-1")!!.copy(inboxState = "dismissed"))
                env.repository.inbox.markFeedItemFinished("yt-2")

                val restoredCount = env.repository.inbox.restoreArchiveSnapshots(snapshots)
                assertEquals(1, restoredCount)
                assertEquals("unread", dao.getEntryStateById("pod-1")!!.inboxState)
                assertEquals("unread", dao.getEntryStateById("yt-1")!!.inboxState)
                assertEquals("unread", dao.getItemById("pod-1")!!.status)
                // pod-2 was skipped because its linked sibling yt-2 is finished.
                assertEquals("dismissed", dao.getEntryStateById("pod-2")!!.inboxState)

                // Second undo is a 0-row no-op and MUST NOT advance persisted HLC!
                val hlcBeforeNoOp = dao.getLocalSyncFlag(FLAG_LOCAL_HLC)
                assertEquals(0, env.repository.inbox.restoreArchiveSnapshots(snapshots))
                assertEquals(hlcBeforeNoOp, dao.getLocalSyncFlag(FLAG_LOCAL_HLC))
            } finally {
                env.close()
            }
        }

    @Test
    fun `duplicate case-insensitive tags count once, credentialed URL stays clean, and feed 7d-30d dismiss works with cutoffIso`() =
        runTest {
            val env = TestRocheEnv(tempDir, "batch_tags_cred_feed_age.preferences_pb")
            try {
                env.repository.catalog.ensureSystemSeeded()
                val dao = env.database.dao()
                seedFeed(dao, FEED_MAIN, "Main", "https://main.example.com/rss.xml")
                val now = Instant.parse("2026-06-15T12:00:00Z")
                val recentIso = formatUtcMillisIso(now.minus(2, ChronoUnit.DAYS))
                val tenDaysIso = formatUtcMillisIso(now.minus(10, ChronoUnit.DAYS))
                val fortyDaysIso = formatUtcMillisIso(now.minus(40, ChronoUnit.DAYS))

                dao.upsertItem(sampleRow("f-recent", FEED_MAIN, recentIso))
                dao.upsertItem(sampleRow("f-10d", FEED_MAIN, tenDaysIso))
                dao.upsertItem(
                    sampleRow(
                        id = "f-40d-cred",
                        feedId = FEED_MAIN,
                        ts = fortyDaysIso,
                        url = "https://user:pass@private.example.com/post",
                    )
                )

                // Two tags differing only in case attached to the same entry -> counted ONCE.
                dao.upsertTag(TagRow(id = "tag-a", name = "Rust"))
                dao.upsertTag(TagRow(id = "tag-b", name = "rust"))
                dao.insertItemTag(ItemTagRow(itemId = "f-10d", tagId = "tag-a"))
                dao.insertItemTag(ItemTagRow(itemId = "f-10d", tagId = "tag-b"))

                val tagWindow =
                    loadInboxWindowData(
                        dao = dao,
                        query = InboxWindowQuery(filter = InboxFilter.UNREAD, selectedTag = "rust"),
                        recentCache = RecentEntryCache(),
                        nowInstant = now,
                    )
                assertEquals(1, tagWindow.batchDismissSummary.dismissibleCount)
                assertEquals(1, tagWindow.batchDismissSummary.olderThan7DaysCount)

                // Feed summary exposes 7d and 30d counts + pinned cutoffs.
                val feedSummary = queryFeedBatchDismissSummary(dao, FEED_MAIN, nowInstant = now)
                assertEquals(3, feedSummary.dismissibleCount)
                assertEquals(2, feedSummary.olderThan7DaysCount)
                assertEquals(1, feedSummary.olderThan30DaysCount)

                // Dismiss older than 30d using the pinned cutoffIso from feedSummary.
                val outcome30d =
                    env.repository.inbox.archiveBatchWithOutcome(
                        entryIds = emptyList(),
                        feedId = FEED_MAIN,
                        olderThanDays = BATCH_DISMISS_OLDER_THAN_30_DAYS,
                        cutoffIso = feedSummary.cutoff30dIso,
                        expectedMaxCount = feedSummary.olderThan30DaysCount,
                    )
                assertEquals(listOf("f-40d-cred"), outcome30d.snapshots.map { it.itemId })
                assertEquals("unread", dao.getEntryStateById("f-10d")!!.inboxState)
                assertEquals("unread", dao.getEntryStateById("f-recent")!!.inboxState)
                // Credentialed URL must remain isLocalDirty = false on both dismiss and restore!
                assertFalse(dao.getEntryStateById("f-40d-cred")!!.isLocalDirty)
                assertEquals(1, env.repository.inbox.restoreArchiveSnapshots(outcome30d.snapshots))
                assertFalse(dao.getEntryStateById("f-40d-cred")!!.isLocalDirty)

                // End-to-end ViewModel ArchiveFeedUnread with 7d cutoff dismisses f-10d &
                // f-40d-cred while keeping f-recent unread.
                Dispatchers.setMain(UnconfinedTestDispatcher())
                val model =
                    MainViewModel(
                        repository = env.repository,
                        settingsRepository = env.settings,
                        savedStateHandle = SavedStateHandle(),
                    )
                val shellJob = collectInBackground(model.shellState)
                try {
                    model.dispatch(
                        MainAction.ArchiveFeedUnread(
                            feedId = FEED_MAIN,
                            olderThanDays = BATCH_DISMISS_OLDER_THAN_7_DAYS,
                            cutoffIso = feedSummary.cutoff7dIso,
                            expectedMaxCount = feedSummary.olderThan7DaysCount,
                        )
                    )
                    val undoShell =
                        model.shellState.first {
                            it.undoEvent?.kind is UndoActionKind.RestoreBatchArchive
                        }
                    assertEquals(
                        "Dismissed 2 entries older than 7 days in feed",
                        undoShell.undoEvent?.message,
                    )
                    assertEquals("unread", dao.getEntryStateById("f-recent")!!.inboxState)
                    assertEquals("dismissed", dao.getEntryStateById("f-10d")!!.inboxState)
                    assertEquals("dismissed", dao.getEntryStateById("f-40d-cred")!!.inboxState)
                } finally {
                    shellJob.cancel()
                    model.playerController.releaseController()
                    runBlocking { model.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
                    Dispatchers.resetMain()
                }
            } finally {
                env.close()
            }
        }

    @Test
    fun `matchesBulkDismissCountInput handles Unicode spaces and fallback summary filters non-feed, hidden, and shadowed entries`() {
        assertTrue(matchesBulkDismissCountInput("1\u00A0234", 1234))
        assertTrue(matchesBulkDismissCountInput(" 1\u202F234 ", 1234))
        assertTrue(matchesBulkDismissCountInput("1, 234", 1234))
        assertTrue(matchesBulkDismissCountInput("\t51\n", 51))
        assertFalse(matchesBulkDismissCountInput("051", 51))

        val fallbackEntries =
            listOf(
                sampleEntry(id = "visible-ok"),
                sampleEntry(id = "non-feed", inFeedInbox = false, feedShowsInInbox = false),
                sampleEntry(id = "hidden-feed", inFeedInbox = true, feedShowsInInbox = false),
                sampleEntry(id = "shadowed", isShadowedInGlobalInbox = true),
                sampleEntry(id = "in-prog", readProgress = 0.25),
            )
        val unscoped =
            resolveInboxBatchDismissSummary(
                state = InboxUiState(isInitialLoading = false),
                entries = fallbackEntries,
                selectedFeedId = null,
                selectedTag = null,
            )
        assertEquals(1, unscoped.dismissibleCount)
        assertEquals(1, unscoped.protectedCount)

        // Tag-scoped fallback still allows hidden-feed & shadowed feed entries, while excluding
        // non-feed items.
        val tagScoped =
            resolveInboxBatchDismissSummary(
                state = InboxUiState(isInitialLoading = false, selectedTag = "rust"),
                entries = fallbackEntries,
                selectedFeedId = null,
                selectedTag = "rust",
            )
        assertEquals(3, tagScoped.dismissibleCount)
        assertEquals(1, tagScoped.protectedCount)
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

    private fun sampleRow(
        id: String,
        feedId: String,
        ts: String,
        kind: String = "article",
        contentType: String = "article",
        url: String = "https://example.com/$id",
    ): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = "Feed",
            title = "Title $id",
            url = url,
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
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
            inboxState = "unread",
            entryKind = kind,
        )

    private fun sampleEntry(
        id: String,
        isFavorite: Boolean = false,
        readProgress: Double = 0.0,
        publishedAt: String = "2026-06-10T12:00:00Z",
        inFeedInbox: Boolean = true,
        feedShowsInInbox: Boolean = true,
        isShadowedInGlobalInbox: Boolean = false,
    ): InboxEntry =
        InboxEntry(
            id = id,
            feedId = if (inFeedInbox) FEED_MAIN else null,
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
            inFeedInbox = inFeedInbox,
            feedShowsInInbox = feedShowsInInbox,
            isShadowedInGlobalInbox = isShadowedInGlobalInbox,
        )

    private companion object {
        private const val FEED_MAIN = "feed-main"
        private const val FEED_POD = "feed-pod"
        private const val FEED_YT = "feed-yt"
    }
}
