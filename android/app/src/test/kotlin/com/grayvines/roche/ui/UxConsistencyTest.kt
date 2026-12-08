package com.grayvines.roche.ui

import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.catalog.WantQueueSort
import com.grayvines.roche.data.filterInboxEntries
import com.grayvines.roche.data.matchesInboxFilter
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.boards.formatBoardFreshnessLabel
import com.grayvines.roche.ui.catalog.parseOptionalEditUrl
import com.grayvines.roche.ui.components.formatRelativeTimeAgo
import com.grayvines.roche.ui.feeds.FeedSortOrder
import com.grayvines.roche.ui.feeds.FeedStatusFilter
import com.grayvines.roche.ui.feeds.FeedTypeFilter
import com.grayvines.roche.ui.feeds.filterAndSortFeeds
import com.grayvines.roche.ui.feeds.formatFeedsHeaderCount
import com.grayvines.roche.ui.feeds.resolveFeedsEmptyMessage
import com.grayvines.roche.ui.inbox.resolveInboxFormatFilters
import com.grayvines.roche.ui.inbox.resolveInboxRowLayout
import com.grayvines.roche.ui.queue.shouldShowWantQueueRankNumber
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainUiState
import com.grayvines.roche.ui.shell.SavedNavigationUiState
import com.grayvines.roche.ui.shell.TransientUiState
import com.grayvines.roche.ui.shell.reduceUiAction
import com.grayvines.roche.ui.shell.toInitialTransientUiState
import java.time.Instant
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UxConsistencyTest {
    @Test
    fun `matchesInboxFilter composes status and format filters cleanly`() {
        val newVideo =
            sampleEntry(id = "v-new", contentType = ContentType.VIDEO, entryKind = EntryKind.VIDEO)
        val finishedPaper =
            sampleEntry(
                id = "p-done",
                contentType = ContentType.PDF,
                entryKind = EntryKind.PAPER,
                isFinished = true,
            )
        val dismissedPodcast =
            sampleEntry(
                id = "pod-dis",
                contentType = ContentType.AUDIO,
                entryKind = EntryKind.PODCAST_EPISODE,
                status = ItemStatus.ARCHIVED,
            )
        val newArticle =
            sampleEntry(
                id = "a-new",
                contentType = ContentType.ARTICLE,
                entryKind = EntryKind.ARTICLE,
            )
        val all = listOf(newVideo, finishedPaper, dismissedPodcast, newArticle)

        assertEquals(
            listOf("v-new"),
            filterInboxEntries(all, InboxFilter.UNREAD, formatFilter = InboxFormatFilter.VIDEOS)
                .map(InboxEntry::id),
        )
        assertEquals(
            listOf("p-done"),
            filterInboxEntries(all, InboxFilter.FINISHED, formatFilter = InboxFormatFilter.PAPERS)
                .map(InboxEntry::id),
        )
        assertEquals(
            listOf("pod-dis"),
            filterInboxEntries(all, InboxFilter.ARCHIVED, formatFilter = InboxFormatFilter.PODCASTS)
                .map(InboxEntry::id),
        )
        assertEquals(
            listOf("pod-dis"),
            filterInboxEntries(all, InboxFilter.ALL, formatFilter = InboxFormatFilter.AUDIO)
                .map(InboxEntry::id),
        )
        // Legacy format-only InboxFilter values stay backward compatible.
        assertTrue(matchesInboxFilter(newVideo, InboxFilter.VIDEOS))
        assertFalse(matchesInboxFilter(finishedPaper, InboxFilter.PAPERS))
    }

    @Test
    fun `filterAndSortFeeds composes status and source type filters`() {
        val active = sampleFeedFixtures()

        assertEquals(
            listOf("f-yt-err"),
            filterAndSortFeeds(
                    activeFeeds = active,
                    archivedFeeds = emptyList(),
                    statusFilter = FeedStatusFilter.ERRORS,
                    typeFilter = FeedTypeFilter.YOUTUBE,
                    sortOrder = FeedSortOrder.ALPHABETICAL,
                )
                .map(FeedItem::id),
        )
        assertEquals(
            listOf("f-pod-new"),
            filterAndSortFeeds(
                    activeFeeds = active,
                    archivedFeeds = emptyList(),
                    statusFilter = FeedStatusFilter.UNREAD,
                    typeFilter = FeedTypeFilter.PODCAST,
                    sortOrder = FeedSortOrder.ALPHABETICAL,
                )
                .map(FeedItem::id),
        )
    }

    @Test
    fun `filterAndSortFeeds filters feeds by inline search query`() {
        val active = sampleFeedFixtures()

        assertEquals(
            listOf("f-rss-err"),
            filterAndSortFeeds(
                    activeFeeds = active,
                    archivedFeeds = emptyList(),
                    statusFilter = FeedStatusFilter.ALL,
                    typeFilter = FeedTypeFilter.ALL,
                    searchQuery = "broken.example.org",
                    sortOrder = FeedSortOrder.ALPHABETICAL,
                )
                .map(FeedItem::id),
        )
        assertEquals(
            listOf("f-yt-new"),
            filterAndSortFeeds(
                    activeFeeds = active,
                    archivedFeeds = emptyList(),
                    statusFilter = FeedStatusFilter.ALL,
                    typeFilter = FeedTypeFilter.ALL,
                    searchQuery = "computerphile",
                    sortOrder = FeedSortOrder.ALPHABETICAL,
                )
                .map(FeedItem::id),
        )
    }

    private fun sampleFeedFixtures(): List<FeedItem> =
        listOf(
            sampleFeed(
                id = "f-yt-err",
                title = "3Blue1Brown",
                url = "https://youtube.com/@3blue1brown",
                feedType = FeedType.YOUTUBE,
                unreadCount = 0,
                lastError = "HTTP 429",
            ),
            sampleFeed(
                id = "f-yt-new",
                title = "Computerphile",
                url = "https://youtube.com/@computerphile",
                feedType = FeedType.YOUTUBE,
                unreadCount = 3,
            ),
            sampleFeed(
                id = "f-rss-err",
                title = "Broken Blog",
                url = "https://broken.example.org/rss.xml",
                feedType = FeedType.RSS,
                unreadCount = 2,
                lastError = "Timeout",
            ),
            sampleFeed(
                id = "f-pod-new",
                title = "Acquired",
                url = "https://feeds.acquired.fm/rss",
                feedType = FeedType.PODCAST,
                unreadCount = 1,
            ),
        )

    @Test
    fun `formatRelativeTimeAgo switches to calendar dates after 30 days`() {
        val now = Instant.parse("2026-11-27T12:00:00Z")
        val utc = ZoneOffset.UTC

        assertEquals(
            "29d ago",
            formatRelativeTimeAgo("2026-10-29T12:00:00Z", "Never", now = now, zoneId = utc),
        )
        assertEquals(
            "Oct 28",
            formatRelativeTimeAgo("2026-10-28T12:00:00Z", "Never", now = now, zoneId = utc),
        )
        assertEquals(
            "Dec 12, 2024",
            formatRelativeTimeAgo("2024-12-12T12:00:00Z", "Never", now = now, zoneId = utc),
        )

        val oldBoard =
            BoardSummary(
                id = "b-1",
                adapterType = BoardAdapterType.HACKER_NEWS,
                sourceKey = "top",
                sourceUrl = "https://news.ycombinator.com/",
                sourceConfigJson = "{}",
                title = "HN Top",
                orderMode = BoardOrderMode.RANKED,
                pollInterval = 30,
                isActive = true,
                snapshotFetchedAt = "2024-12-12T12:00:00Z",
            )
        assertEquals(
            "Updated Dec 12, 2024",
            formatBoardFreshnessLabel(oldBoard, now = now, zoneId = utc),
        )
    }

    @Test
    fun `parseOptionalEditUrl validates localpdf scheme and emits accurate error`() {
        assertNull(parseOptionalEditUrl("   "))
        assertEquals("https://example.com/a", parseOptionalEditUrl("https://example.com/a"))
        assertEquals("localpdf://doc-42", parseOptionalEditUrl("localpdf://doc-42"))

        val err = runCatching { parseOptionalEditUrl("local-pdf://doc-42") }.exceptionOrNull()
        assertEquals("URL must start with http://, https://, or localpdf://", err?.message)
    }

    @Test
    fun `want queue rank numbers only appear for priority sort`() {
        assertTrue(shouldShowWantQueueRankNumber(WantQueueSort.PRIORITY))
        assertFalse(shouldShowWantQueueRankNumber(WantQueueSort.RECENTLY_ADDED))
        assertFalse(shouldShowWantQueueRankNumber(WantQueueSort.NEWEST_PUBLISHED))
        assertFalse(shouldShowWantQueueRankNumber(WantQueueSort.TITLE_ASC))
    }

    @Test
    fun `starred compact row layout exposes leading star and hides archive button`() {
        val layout =
            resolveInboxRowLayout(
                isCompactWidth = true,
                swipeToArchiveEnabled = false,
                alwaysShowLeadingStarButton = true,
                showArchiveButtonOverride = false,
            )
        assertTrue(layout.showLeadingStarButton)
        assertFalse(layout.showCompactStarDot)
        assertFalse(layout.showTrailingArchiveButton)
    }

    @Test
    fun `canonical vocabulary labels match cross-platform specification`() {
        assertEquals("Starred", AppTab.STARRED.label)
        assertEquals("Podcast Show", EntryKind.PODCAST.displayLabel)
        assertTrue(EntryKind.PODCAST_EPISODE in EntryKind.quickLogKinds)
        assertEquals("Chronological", BoardOrderMode.CHRONOLOGICAL.displayLabel)
    }

    @Test
    fun `legacy InboxFilter format variants normalize into composable status and format state`() {
        val reduced =
            reduceUiAction(TransientUiState(), MainAction.SelectFilter(InboxFilter.VIDEOS))
        assertEquals(InboxFilter.UNREAD, reduced.activeFilter)
        assertEquals(InboxFormatFilter.VIDEOS, reduced.activeFormatFilter)

        val restoredLegacy =
            SavedNavigationUiState(activeFilter = InboxFilter.PAPERS)
                .toInitialTransientUiState(NetworkTier.WIFI)
        assertEquals(InboxFilter.UNREAD, restoredLegacy.activeFilter)
        assertEquals(InboxFormatFilter.PAPERS, restoredLegacy.activeFormatFilter)

        val restoredExplicitFormat =
            SavedNavigationUiState(
                    activeFilter = InboxFilter.PAPERS,
                    activeFormatFilter = InboxFormatFilter.VIDEOS,
                )
                .toInitialTransientUiState(NetworkTier.WIFI)
        assertEquals(InboxFilter.UNREAD, restoredExplicitFormat.activeFilter)
        assertEquals(InboxFormatFilter.VIDEOS, restoredExplicitFormat.activeFormatFilter)

        val singleShapeState =
            MainUiState(
                activeFilter = InboxFilter.VIDEOS,
                allEntries =
                    listOf(
                        sampleEntry(
                            id = "a-1",
                            contentType = ContentType.ARTICLE,
                            entryKind = EntryKind.ARTICLE,
                        )
                    ),
            )
        assertEquals(
            InboxFormatFilter.chipFilters,
            resolveInboxFormatFilters(singleShapeState, selectedFeedId = "f-1"),
        )
    }

    @Test
    fun `feeds empty messages and header count reflect active type and status filters`() {
        assertEquals(
            "All active feeds are healthy.",
            resolveFeedsEmptyMessage(
                hasActiveFeeds = true,
                archivedCount = 0,
                showArchived = false,
                statusFilter = FeedStatusFilter.ERRORS,
                typeFilter = FeedTypeFilter.ALL,
                searchQuery = "",
            ),
        )
        assertEquals(
            "No YouTube feeds with errors.",
            resolveFeedsEmptyMessage(
                hasActiveFeeds = true,
                archivedCount = 0,
                showArchived = false,
                statusFilter = FeedStatusFilter.ERRORS,
                typeFilter = FeedTypeFilter.YOUTUBE,
                searchQuery = "",
            ),
        )
        assertEquals(
            "No Podcast feeds with new items.",
            resolveFeedsEmptyMessage(
                hasActiveFeeds = true,
                archivedCount = 0,
                showArchived = false,
                statusFilter = FeedStatusFilter.UNREAD,
                typeFilter = FeedTypeFilter.PODCAST,
                searchQuery = "",
            ),
        )
        assertEquals("3 / 12", formatFeedsHeaderCount(3, 12, isFiltered = true))
        assertEquals("1,200", formatFeedsHeaderCount(1200, 1200, isFiltered = false))
    }

    private fun sampleEntry(
        id: String,
        contentType: ContentType,
        entryKind: EntryKind,
        status: ItemStatus = ItemStatus.UNREAD,
        isFinished: Boolean = false,
    ): InboxEntry =
        InboxEntry(
            id = id,
            feedId = "f-1",
            feedTitle = "Test Feed",
            title = "Entry $id",
            url = "https://example.com/$id",
            author = null,
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = contentType,
            status = status,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-11-26T12:00:00Z",
            createdAt = "2026-11-26T12:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
            tags = emptyList(),
            inFeedInbox = true,
            entryKind = entryKind,
            isFinished = isFinished,
        )

    private fun sampleFeed(
        id: String,
        title: String,
        url: String,
        feedType: FeedType,
        unreadCount: Int,
        lastError: String? = null,
    ): FeedItem =
        FeedItem(
            id = id,
            title = title,
            url = url,
            siteUrl = null,
            feedType = feedType,
            unreadCount = unreadCount,
            lastError = lastError,
        )
}
