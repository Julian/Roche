package com.grayvines.roche.ui.feeds

import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.loadFeedsAndTagsDomainDataWithStats
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryLinkEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.RebroadcastLinkEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedSortOrder
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.buildFeedTileContentDescription
import com.grayvines.roche.ui.inbox.formatFeedContextSubtitle
import com.grayvines.roche.ui.shell.FeedsUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.TransientUiState
import com.grayvines.roche.ui.shell.formatToggleFeedArchiveMessage
import com.grayvines.roche.ui.shell.reduceUiAction
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class FinishedPodcastFeedsTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `isFinishedPodcast matches only podcasts with all entries consumed and zero unread`() {
        assertFalse(
            sampleFeed("pod-empty", FeedType.PODCAST, entryCount = 0, consumedCount = 0)
                .isFinishedPodcast
        )
        assertFalse(
            sampleFeed(
                    "pod-partial",
                    FeedType.PODCAST,
                    entryCount = 4,
                    consumedCount = 3,
                    unreadCount = 1,
                )
                .isFinishedPodcast
        )
        assertFalse(
            sampleFeed(
                    "pod-dismissed-only",
                    FeedType.PODCAST,
                    entryCount = 4,
                    consumedCount = 3,
                    unreadCount = 0,
                )
                .isFinishedPodcast
        )
        assertFalse(
            sampleFeed(
                    "pod-unread-nonzero",
                    FeedType.PODCAST,
                    entryCount = 4,
                    consumedCount = 4,
                    unreadCount = 1,
                )
                .isFinishedPodcast
        )
        assertTrue(
            sampleFeed(
                    "pod-done",
                    FeedType.PODCAST,
                    entryCount = 4,
                    consumedCount = 4,
                    unreadCount = 0,
                )
                .isFinishedPodcast
        )
        for (nonPodcast in listOf(FeedType.RSS, FeedType.YOUTUBE, FeedType.ARXIV, FeedType.SAVED)) {
            assertFalse(
                sampleFeed(
                        "non-pod-${nonPodcast.wireValue}",
                        nonPodcast,
                        entryCount = 4,
                        consumedCount = 4,
                        unreadCount = 0,
                    )
                    .isFinishedPodcast
            )
        }
    }

    @Test
    fun `filterAndSortFeeds hides finished podcasts by default and keeps failing ones under ERRORS`() {
        val ongoingRss =
            sampleFeed(
                "rss-1",
                FeedType.RSS,
                title = "Alpha Blog",
                consumedCount = 2,
                entryCount = 5,
            )
        val ongoingPod =
            sampleFeed(
                "pod-open",
                FeedType.PODCAST,
                title = "Beta Cast",
                consumedCount = 1,
                entryCount = 3,
                unreadCount = 2,
            )
        val finishedPodLow =
            sampleFeed(
                "pod-fin-low",
                FeedType.PODCAST,
                title = "Finished Short Series",
                consumedCount = 3,
                entryCount = 3,
                unreadCount = 0,
            )
        val finishedPodHigh =
            sampleFeed(
                "pod-fin-high",
                FeedType.PODCAST,
                title = "Hardcore History",
                consumedCount = 20,
                entryCount = 20,
                unreadCount = 0,
                lastError = "HTTP 503",
            )
        val pausedFinishedPod =
            sampleFeed(
                "pod-paused-fin",
                FeedType.PODCAST,
                title = "Paused Miniseries",
                consumedCount = 10,
                entryCount = 10,
                unreadCount = 0,
                isActive = false,
            )
        val active = listOf(ongoingRss, ongoingPod, finishedPodLow, finishedPodHigh)
        val archived = listOf(pausedFinishedPod)

        // Default hides active finished podcasts and paused feeds
        val defaultVisible =
            filterAndSortFeeds(
                activeFeeds = active,
                archivedFeeds = archived,
                statusFilter = FeedStatusFilter.ALL,
                typeFilter = FeedTypeFilter.ALL,
                sortOrder = FeedSortOrder.MOST_CONSUMED,
            )
        assertEquals(listOf("rss-1", "pod-open"), defaultVisible.map(FeedItem::id))

        // Enabling showFinished + showArchived sorts each bucket independently: Ongoing -> Finished
        // -> Paused
        val allBuckets =
            filterAndSortFeeds(
                activeFeeds = active,
                archivedFeeds = archived,
                statusFilter = FeedStatusFilter.ALL,
                typeFilter = FeedTypeFilter.ALL,
                sortOrder = FeedSortOrder.MOST_CONSUMED,
                showArchived = true,
                showFinished = true,
            )
        assertEquals(
            listOf("rss-1", "pod-open", "pod-fin-high", "pod-fin-low", "pod-paused-fin"),
            allBuckets.map(FeedItem::id),
        )

        // ERRORS always surfaces failing finished podcasts even when showFinished == false
        val failingVisible =
            filterAndSortFeeds(
                activeFeeds = active,
                archivedFeeds = archived,
                statusFilter = FeedStatusFilter.ERRORS,
                typeFilter = FeedTypeFilter.ALL,
                showFinished = false,
            )
        assertEquals(listOf("pod-fin-high"), failingVisible.map(FeedItem::id))

        // Hidden match counting respects status, type, search, and showFinished
        assertEquals(
            2,
            countHiddenFinishedPodcastMatches(
                activeFeeds = active,
                statusFilter = FeedStatusFilter.ALL,
                typeFilter = FeedTypeFilter.PODCAST,
                searchQuery = "",
                showFinished = false,
            ),
        )
        assertEquals(
            1,
            countHiddenFinishedPodcastMatches(
                activeFeeds = active,
                statusFilter = FeedStatusFilter.ALL,
                typeFilter = FeedTypeFilter.ALL,
                searchQuery = "history",
                showFinished = false,
            ),
        )
        assertEquals(
            0,
            countHiddenFinishedPodcastMatches(
                activeFeeds = active,
                statusFilter = FeedStatusFilter.ALL,
                typeFilter = FeedTypeFilter.ALL,
                searchQuery = "history",
                showFinished = true,
            ),
        )
        assertEquals(
            0,
            countHiddenFinishedPodcastMatches(
                activeFeeds = active,
                statusFilter = FeedStatusFilter.ERRORS,
                typeFilter = FeedTypeFilter.ALL,
                searchQuery = "",
                showFinished = false,
            ),
        )
        assertEquals(
            0,
            countHiddenFinishedPodcastMatches(
                activeFeeds = active,
                statusFilter = FeedStatusFilter.UNREAD,
                typeFilter = FeedTypeFilter.PODCAST,
                searchQuery = "",
                showFinished = false,
            ),
        )
    }

    @Test
    fun `reducer updates showFinished resets on ClearFeedsFilters and JSON serialization stays backward compatible`() {
        val withFinished =
            reduceUiAction(
                TransientUiState(),
                MainAction.SetShowFinishedPodcasts(true),
            )
        assertTrue(withFinished.feedsFilter.showFinished)
        assertFalse(withFinished.feedsFilter.showArchived)

        val cleared = reduceUiAction(withFinished, MainAction.ClearFeedsFilters)
        assertEquals(FeedsFilterState(), cleared.feedsFilter)
        assertFalse(cleared.feedsFilter.showFinished)

        val encoded = Json.encodeToString(FeedsFilterState.serializer(), withFinished.feedsFilter)
        val decoded = Json.decodeFromString(FeedsFilterState.serializer(), encoded)
        assertEquals(withFinished.feedsFilter, decoded)

        // Legacy payload without showFinished decodes cleanly with showFinished = false
        val legacyJson =
            """{"statusFilter":"ALL","typeFilter":"PODCAST","showArchived":true,"searchQuery":"oxide"}"""
        val legacyDecoded = Json.decodeFromString(FeedsFilterState.serializer(), legacyJson)
        assertEquals(
            FeedsFilterState(
                statusFilter = FeedStatusFilter.ALL,
                typeFilter = FeedTypeFilter.PODCAST,
                showArchived = true,
                showFinished = false,
                searchQuery = "oxide",
            ),
            legacyDecoded,
        )
    }

    @Test
    fun `derived state header counts empty states and accessibility labels treat finished and paused cleanly`() {
        val ongoingRss = sampleFeed("rss-1", FeedType.RSS, title = "Systems Blog", unreadCount = 2)
        val finishedPod =
            sampleFeed(
                "pod-fin",
                FeedType.PODCAST,
                title = "Revolutions",
                entryCount = 12,
                consumedCount = 12,
                unreadCount = 0,
                lastError = "Timeout",
            )
        val pausedFinPod =
            sampleFeed(
                "pod-paused",
                FeedType.PODCAST,
                title = "Paused Show",
                entryCount = 5,
                consumedCount = 5,
                unreadCount = 0,
                isActive = false,
            )
        val state =
            FeedsUiState(
                isInitialLoading = false,
                feeds = listOf(ongoingRss, finishedPod, pausedFinPod),
                activeFeeds = listOf(ongoingRss, finishedPod),
                archivedFeeds = listOf(pausedFinPod),
            )

        // Type chip retains PODCAST even when all podcasts are finished
        val defaultDerived =
            computeFeedsListDerived(
                activeFeeds = state.activeFeeds,
                archivedFeeds = state.archivedFeeds,
                statusFilter = FeedStatusFilter.ALL,
                typeFilter = FeedTypeFilter.ALL,
                searchQuery = "",
                sortOrder = FeedSortOrder.MOST_CONSUMED,
                showArchived = false,
                showFinished = false,
            )
        assertTrue(FeedTypeFilter.PODCAST in defaultDerived.availableTypeFilters)
        assertEquals(1, defaultDerived.finishedPodcastCount)
        assertEquals(1, defaultDerived.hiddenFinishedMatchCount)
        assertEquals(
            "1",
            resolveFeedsHeaderCountText(
                state = state,
                derived = defaultDerived,
                showArchived = false,
                showFinished = false,
                searchQuery = "",
            ),
        )

        // Showing finished updates header denominator
        val shownDerived =
            computeFeedsListDerived(
                activeFeeds = state.activeFeeds,
                archivedFeeds = state.archivedFeeds,
                statusFilter = FeedStatusFilter.ALL,
                typeFilter = FeedTypeFilter.ALL,
                searchQuery = "",
                sortOrder = FeedSortOrder.MOST_CONSUMED,
                showArchived = false,
                showFinished = true,
            )
        assertEquals(
            "2",
            resolveFeedsHeaderCountText(
                state = state,
                derived = shownDerived,
                showArchived = false,
                showFinished = true,
                searchQuery = "",
            ),
        )

        // ERRORS uses full activeFeeds.size (including finished podcast)
        val errorDerived =
            computeFeedsListDerived(
                activeFeeds = state.activeFeeds,
                archivedFeeds = state.archivedFeeds,
                statusFilter = FeedStatusFilter.ERRORS,
                typeFilter = FeedTypeFilter.ALL,
                searchQuery = "",
                sortOrder = FeedSortOrder.MOST_CONSUMED,
                showArchived = false,
                showFinished = false,
            )
        assertEquals(
            "1 / 2",
            resolveFeedsHeaderCountText(
                state = state,
                derived = errorDerived,
                showArchived = false,
                showFinished = false,
                searchQuery = "",
            ),
        )

        // Active filter count includes showFinished
        assertEquals(
            1,
            resolveFeedsActiveFilterCount(
                status = FeedStatusFilter.ALL,
                type = FeedTypeFilter.ALL,
                showArchived = false,
                showFinished = true,
                searchQuery = "",
            ),
        )

        // Tailored empty messages
        assertEquals(
            "All 2 subscribed podcasts are finished. Enable Show finished in Filter to view them.",
            resolveFeedsEmptyMessage(
                hasActiveFeeds = true,
                hasOngoingActiveFeeds = false,
                archivedCount = 0,
                finishedPodcastCount = 2,
                hiddenFinishedMatchCount = 2,
                showArchived = false,
                showFinished = false,
                statusFilter = FeedStatusFilter.ALL,
                typeFilter = FeedTypeFilter.ALL,
                searchQuery = "",
            ),
        )
        assertEquals(
            "No ongoing feeds. Enable Show finished or Show paused in Filter to view hidden feeds.",
            resolveFeedsEmptyMessage(
                hasActiveFeeds = true,
                hasOngoingActiveFeeds = false,
                archivedCount = 1,
                finishedPodcastCount = 2,
                hiddenFinishedMatchCount = 2,
                showArchived = false,
                showFinished = false,
                statusFilter = FeedStatusFilter.ALL,
                typeFilter = FeedTypeFilter.ALL,
                searchQuery = "",
            ),
        )
        assertEquals(
            "No ongoing podcasts. 1 finished podcast is hidden.",
            resolveFeedsEmptyMessage(
                hasActiveFeeds = true,
                hasOngoingActiveFeeds = true,
                archivedCount = 0,
                finishedPodcastCount = 1,
                hiddenFinishedMatchCount = 1,
                showArchived = false,
                showFinished = false,
                statusFilter = FeedStatusFilter.ALL,
                typeFilter = FeedTypeFilter.PODCAST,
                searchQuery = "",
            ),
        )
        assertEquals(
            "No active feeds matched \"revolutions\". 1 finished podcast matches.",
            resolveFeedsEmptyMessage(
                hasActiveFeeds = true,
                hasOngoingActiveFeeds = true,
                archivedCount = 0,
                finishedPodcastCount = 1,
                hiddenFinishedMatchCount = 1,
                showArchived = false,
                showFinished = false,
                statusFilter = FeedStatusFilter.ALL,
                typeFilter = FeedTypeFilter.ALL,
                searchQuery = "revolutions",
            ),
        )
        assertEquals(
            "No visible feeds matched \"revolutions\". 1 finished podcast matches.",
            resolveFeedsEmptyMessage(
                hasActiveFeeds = true,
                hasOngoingActiveFeeds = true,
                archivedCount = 1,
                finishedPodcastCount = 1,
                hiddenFinishedMatchCount = 1,
                showArchived = true,
                showFinished = false,
                statusFilter = FeedStatusFilter.ALL,
                typeFilter = FeedTypeFilter.ALL,
                searchQuery = "revolutions",
            ),
        )
        assertEquals(
            "No active feeds. Enable Show paused in Filter to view paused feeds.",
            resolveFeedsEmptyMessage(
                hasActiveFeeds = false,
                hasOngoingActiveFeeds = false,
                archivedCount = 1,
                showArchived = false,
                statusFilter = FeedStatusFilter.ALL,
                typeFilter = FeedTypeFilter.ALL,
                searchQuery = "",
            ),
        )

        // Single-pass section partitioning keeps Ongoing, Finished, and Paused disjoint
        val sections = partitionFeedSections(listOf(ongoingRss, finishedPod, pausedFinPod))
        assertEquals(listOf("rss-1"), sections.ongoing.map(FeedItem::id))
        assertEquals(listOf("pod-fin"), sections.finished.map(FeedItem::id))
        assertEquals(listOf("pod-paused"), sections.archived.map(FeedItem::id))

        // Resuming a paused finished podcast explains where it moved
        assertEquals(
            "Resumed \"Revolutions\" (in Finished podcasts)",
            formatToggleFeedArchiveMessage(
                title = "Revolutions",
                isArchived = false,
                isFinishedPodcast = true,
            ),
        )
        assertEquals(
            "Resumed feed \"Systems Blog\"",
            formatToggleFeedArchiveMessage(
                title = "Systems Blog",
                isArchived = false,
                isFinishedPodcast = false,
            ),
        )
        assertEquals(
            "Paused feed \"Revolutions\"",
            formatToggleFeedArchiveMessage(
                title = "Revolutions",
                isArchived = true,
                isFinishedPodcast = true,
            ),
        )

        // Tile contentDescription, grid meta, and context subtitle show Finished only when active
        assertTrue(buildFeedTileContentDescription(finishedPod).contains("Finished"))
        assertFalse(buildFeedTileContentDescription(pausedFinPod).contains("Finished"))
        assertTrue(buildFeedTileContentDescription(pausedFinPod).contains("Paused"))

        assertTrue(buildFeedGridMetaText(finishedPod, isArchived = false).startsWith("Finished"))
        assertTrue(buildFeedGridMetaText(pausedFinPod, isArchived = true).startsWith("Paused"))
        assertFalse(buildFeedGridMetaText(pausedFinPod, isArchived = true).contains("Finished"))

        assertTrue(formatFeedContextSubtitle(finishedPod).contains("FINISHED"))
        assertFalse(formatFeedContextSubtitle(pausedFinPod).contains("FINISHED"))
        assertTrue(formatFeedContextSubtitle(pausedFinPod).contains("PAUSED"))
    }

    @Test
    fun `Room DAO FEED_STATS_SQL and FEED_STATS_BY_IDS_SQL track finished podcast lifecycle including new episodes unfinish rebroadcasts simulcasts and dismiss`() =
        runTest {
            val env = TestRocheEnv(tempDir, "finished_podcast_dao.preferences_pb")
            try {
                val dao = env.database.dao()
                val podId = "pod-series"
                val ytId = "yt-simulcast"
                dao.upsertFeed(
                    FeedRow(
                        id = podId,
                        title = "History Miniseries",
                        url = "https://history.example/feed.xml",
                        feedType = "podcast",
                    )
                )
                dao.upsertFeed(
                    FeedRow(
                        id = ytId,
                        title = "History Video Companion",
                        url = "https://youtube.com/feeds/videos.xml?channel_id=UC123",
                        feedType = "youtube",
                    )
                )

                // 1. Seed 2 unread episodes -> not finished
                seedEpisode(dao, podId, "ep-1", "2026-01-01T10:00:00Z", "unread")
                seedEpisode(dao, podId, "ep-2", "2026-01-02T10:00:00Z", "unread")
                assertPodcastStats(
                    dao,
                    podId,
                    entryCount = 2,
                    consumedCount = 0,
                    unreadCount = 2,
                    expectedFinished = false,
                )

                // 2. Play both episodes -> finished!
                markConsumed(dao, "ep-1", "log-ep-1", "2026-01-01T12:00:00Z")
                markConsumed(dao, "ep-2", "log-ep-2", "2026-01-02T12:00:00Z")
                assertPodcastStats(
                    dao,
                    podId,
                    entryCount = 2,
                    consumedCount = 2,
                    unreadCount = 0,
                    expectedFinished = true,
                )

                // 3. New episode arrives -> reappears (no longer finished)!
                seedEpisode(dao, podId, "ep-3", "2026-01-10T10:00:00Z", "unread")
                assertPodcastStats(
                    dao,
                    podId,
                    entryCount = 3,
                    consumedCount = 2,
                    unreadCount = 1,
                    expectedFinished = false,
                )

                // 4. Play 3rd episode -> finished again
                markConsumed(dao, "ep-3", "log-ep-3", "2026-01-10T12:00:00Z")
                assertPodcastStats(
                    dao,
                    podId,
                    entryCount = 3,
                    consumedCount = 3,
                    unreadCount = 0,
                    expectedFinished = true,
                )

                // 5. Unfinish 3rd episode -> reappears
                dao.deleteConsumptionLogById("log-ep-3")
                dao.upsertEntryState(
                    EntryStateEntity(
                        entryId = "ep-3",
                        inboxState = "unread",
                        updatedAt = "2026-01-10T13:00:00Z",
                    )
                )
                assertPodcastStats(
                    dao,
                    podId,
                    entryCount = 3,
                    consumedCount = 2,
                    unreadCount = 1,
                    expectedFinished = false,
                )

                // Re-finish 3rd episode
                markConsumed(dao, "ep-3", "log-ep-3b", "2026-01-10T14:00:00Z")
                assertPodcastStats(
                    dao,
                    podId,
                    entryCount = 3,
                    consumedCount = 3,
                    unreadCount = 0,
                    expectedFinished = true,
                )

                // 6. Un-updated rebroadcast (hasUpdates = false) of ep-1 -> stays finished!
                seedEpisode(dao, podId, "ep-1-reb", "2026-01-15T10:00:00Z", "unread")
                dao.upsertRebroadcastLinks(
                    listOf(
                        RebroadcastLinkEntity(
                            originalEntryId = "ep-1",
                            rebroadcastEntryId = "ep-1-reb",
                            status = "linked",
                            hasUpdates = false,
                            createdAt = "2026-01-15T10:05:00Z",
                            updatedAt = "2026-01-15T10:05:00Z",
                        )
                    )
                )
                assertPodcastStats(
                    dao,
                    podId,
                    entryCount = 4,
                    consumedCount = 4,
                    unreadCount = 0,
                    expectedFinished = true,
                )

                // 7. Updated rebroadcast (hasUpdates = true) of ep-2 -> reappears!
                seedEpisode(dao, podId, "ep-2-upd", "2026-01-20T10:00:00Z", "unread")
                dao.upsertRebroadcastLinks(
                    listOf(
                        RebroadcastLinkEntity(
                            originalEntryId = "ep-2",
                            rebroadcastEntryId = "ep-2-upd",
                            status = "linked",
                            hasUpdates = true,
                            createdAt = "2026-01-20T10:05:00Z",
                            updatedAt = "2026-01-20T10:05:00Z",
                        )
                    )
                )
                assertPodcastStats(
                    dao,
                    podId,
                    entryCount = 5,
                    consumedCount = 4,
                    unreadCount = 1,
                    expectedFinished = false,
                )

                // Consume updated rebroadcast -> finished again
                markConsumed(dao, "ep-2-upd", "log-ep-2-upd", "2026-01-20T12:00:00Z")
                assertPodcastStats(
                    dao,
                    podId,
                    entryCount = 5,
                    consumedCount = 5,
                    unreadCount = 0,
                    expectedFinished = true,
                )

                // 8. Simulcast episode consumed on companion YouTube feed -> stays finished!
                seedEpisode(dao, podId, "ep-4-sim", "2026-01-25T10:00:00Z", "unread")
                seedEpisode(
                    dao,
                    ytId,
                    "yt-4-sim",
                    "2026-01-25T10:00:00Z",
                    "dismissed",
                    kind = "video",
                    contentType = "video",
                )
                markConsumed(dao, "yt-4-sim", "log-yt-4", "2026-01-25T11:00:00Z")
                dao.upsertEntryLink(
                    EntryLinkEntity(
                        entryAId = "ep-4-sim",
                        entryBId = "yt-4-sim",
                        status = "linked",
                        createdAt = "2026-01-25T10:05:00Z",
                        updatedAt = "2026-01-25T10:05:00Z",
                    )
                )
                assertPodcastStats(
                    dao,
                    podId,
                    entryCount = 6,
                    consumedCount = 6,
                    unreadCount = 0,
                    expectedFinished = true,
                )

                // 9. Dismissed-only episode (never played) -> NOT finished!
                seedEpisode(dao, podId, "ep-5-dismissed", "2026-01-28T10:00:00Z", "dismissed")
                assertPodcastStats(
                    dao,
                    podId,
                    entryCount = 7,
                    consumedCount = 6,
                    unreadCount = 0,
                    expectedFinished = false,
                )
            } finally {
                env.close()
            }
        }

    private suspend fun assertPodcastStats(
        dao: RocheDao,
        feedId: String,
        entryCount: Int,
        consumedCount: Int,
        unreadCount: Int,
        expectedFinished: Boolean,
    ) {
        val allStats = dao.getFeedStats().single { it.id == feedId }
        val byIdsStats = dao.getFeedStatsByIds(listOf(feedId)).single { it.id == feedId }
        assertEquals(allStats, byIdsStats, "FEED_STATS_SQL and FEED_STATS_BY_IDS_SQL must match")
        assertEquals(entryCount, allStats.entryCount)
        assertEquals(consumedCount, allStats.consumedCount)
        assertEquals(unreadCount, allStats.unreadCount)

        val feedItem =
            loadFeedsAndTagsDomainDataWithStats(dao).first.feeds.single { it.id == feedId }
        assertEquals(expectedFinished, feedItem.isFinishedPodcast)
    }

    private suspend fun seedEpisode(
        dao: RocheDao,
        feedId: String,
        entryId: String,
        timestamp: String,
        inboxState: String,
        kind: String = "podcast_episode",
        contentType: String = "audio",
    ) {
        dao.upsertEntry(
            EntryEntity(
                id = entryId,
                kind = kind,
                title = "Episode $entryId",
                url = "https://history.example/$entryId",
                publishedAt = timestamp,
                createdAt = timestamp,
                updatedAt = timestamp,
            )
        )
        dao.upsertEntryContent(EntryContentEntity(entryId = entryId, contentType = contentType))
        dao.upsertEntryState(
            EntryStateEntity(
                entryId = entryId,
                inboxState = inboxState,
                updatedAt = timestamp,
            )
        )
        dao.upsertCollectionEntry(
            CollectionEntryEntity(collectionId = feedId, entryId = entryId, addedAt = timestamp)
        )
    }

    private suspend fun markConsumed(
        dao: RocheDao,
        entryId: String,
        logId: String,
        timestamp: String,
    ) {
        dao.upsertEntryState(
            EntryStateEntity(
                entryId = entryId,
                inboxState = "dismissed",
                readAt = timestamp,
                progress = 1.0,
                updatedAt = timestamp,
            )
        )
        dao.upsertConsumptionLogs(
            listOf(
                ConsumptionLogEntity(
                    id = logId,
                    entryId = entryId,
                    ts = timestamp,
                    status = "consumed",
                    createdAt = timestamp,
                )
            )
        )
    }

    private fun sampleFeed(
        id: String,
        feedType: FeedType,
        title: String = "Feed $id",
        unreadCount: Int = 0,
        consumedCount: Int = 0,
        entryCount: Int = 0,
        lastError: String? = null,
        isActive: Boolean = true,
    ): FeedItem =
        FeedItem(
            id = id,
            title = title,
            url = "https://example.org/$id.xml",
            siteUrl = "https://example.org",
            feedType = feedType,
            unreadCount = unreadCount,
            lastError = lastError,
            isActive = isActive,
            consumedCount = consumedCount,
            entryCount = entryCount,
        )
}
