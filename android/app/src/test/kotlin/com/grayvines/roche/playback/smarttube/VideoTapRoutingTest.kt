package com.grayvines.roche.playback.smarttube

import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.boards.openBoardStoryItem
import com.grayvines.roche.ui.components.resolveCatalogEntryOpenAction
import com.grayvines.roche.ui.components.resolveInboxEntryOpenAction
import com.grayvines.roche.ui.shell.MainAction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VideoTapRoutingTest {
    @Test
    fun `connected SmartTube routes YouTube videos to cast with resume seconds and opens non-YouTube externally`() {
        val ytRequest =
            SmartTubeVideoRequest(
                entryId = "vid-1",
                url = "https://youtu.be/dQw4w9WgXcQ?si=abc",
                title = "Talk",
                channel = "Channel",
                readProgress = 0.25,
                durationSeconds = 400L,
            )

        val castDest = resolveVideoTapDestination(isSmartTubeConnected = true, request = ytRequest)
        assertTrue(castDest is VideoTapDestination.CastToSmartTube)
        val cast = castDest as VideoTapDestination.CastToSmartTube
        assertEquals("dQw4w9WgXcQ", cast.videoId)
        assertEquals(100.0, cast.startSeconds, 0.001)

        val disconnectedDest =
            resolveVideoTapDestination(isSmartTubeConnected = false, request = ytRequest)
        assertEquals(VideoTapDestination.OpenExternal(ytRequest.url), disconnectedDest)

        val vimeoRequest =
            SmartTubeVideoRequest(
                entryId = "vid-2",
                url = "https://vimeo.com/123456789",
                title = "Vimeo Clip",
            )
        val nonYoutubeDest =
            resolveVideoTapDestination(isSmartTubeConnected = true, request = vimeoRequest)
        assertEquals(VideoTapDestination.OpenExternal(vimeoRequest.url), nonYoutubeDest)
        assertFalse(shouldCastVideoToSmartTube(true, vimeoRequest.url))
    }

    @Test
    fun `resolveInboxEntryOpenAction forwards video metadata and duration to onOpenVideo`() {
        val videoRequests = mutableListOf<SmartTubeVideoRequest>()
        val externalUrls = mutableListOf<String>()
        val readerIds = mutableListOf<String>()
        val videoEntry = buildSampleVideoEntry()

        resolveInboxEntryOpenAction(
            entry = videoEntry,
            onOpenReader = readerIds::add,
            onOpenExternalUrl = externalUrls::add,
            onOpenVideo = videoRequests::add,
        )()

        assertTrue(readerIds.isEmpty())
        assertTrue(externalUrls.isEmpty())
        assertEquals(1, videoRequests.size)
        assertEquals("yt-1", videoRequests.single().entryId)
        assertEquals("Kernel Talk", videoRequests.single().title)
        assertEquals("Systems Channel", videoRequests.single().channel)
        assertEquals(0.5, videoRequests.single().readProgress)
        assertEquals(600L, videoRequests.single().durationSeconds)
    }

    @Test
    fun `resolveCatalogEntryOpenAction forwards video metadata to onOpenVideo`() {
        val videoRequests = mutableListOf<SmartTubeVideoRequest>()
        val externalUrls = mutableListOf<String>()
        val readerIds = mutableListOf<String>()

        resolveCatalogEntryOpenAction(
                entryId = "cat-vid-1",
                externalUrl = "https://www.youtube.com/watch?v=abcDEF12345",
                readableIds = setOf("cat-vid-1"),
                onOpenReader = readerIds::add,
                onOpenExternalUrl = externalUrls::add,
                entryKind = EntryKind.VIDEO,
                title = "Catalog Talk",
                channel = "Creator",
                readProgress = 0.2,
                durationSeconds = 500L,
                onOpenVideo = videoRequests::add,
            )!!
            .invoke()

        assertTrue(readerIds.isEmpty())
        assertTrue(externalUrls.isEmpty())
        assertEquals(1, videoRequests.size)
        assertEquals("cat-vid-1", videoRequests.single().entryId)
        assertEquals("Catalog Talk", videoRequests.single().title)
        assertEquals("Creator", videoRequests.single().channel)
        assertEquals(500L, videoRequests.single().durationSeconds)
    }

    @Test
    fun `openBoardStoryItem casts YouTube board stories when TV is connected and falls back otherwise`() {
        val ytStory =
            BoardItemView(
                boardId = "board-1",
                externalId = "hn-101",
                rank = 1,
                title = "Systems Talk",
                url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                discussionUrl = "https://news.ycombinator.com/item?id=101",
                author = "Speaker",
                domain = "youtube.com",
                publishedAt = "2026-06-01T00:00:00Z",
                score = 120,
                commentCount = 45,
                summary = null,
                selfTextHtml = null,
                linkedEntryId = "entry-yt-1",
                linkedFeedId = "feed-1",
                linkedReadProgress = 0.4,
            )
        val articleStory =
            ytStory.copy(
                externalId = "hn-102",
                url = "https://example.com/post",
                domain = "example.com",
                linkedEntryId = null,
                linkedFeedId = null,
            )

        val actions = mutableListOf<MainAction>()
        val videoRequests = mutableListOf<SmartTubeVideoRequest>()

        // Connected TV + YouTube board story -> marks seen & casts directly
        openBoardStoryItem(
            boardId = "board-1",
            item = ytStory,
            onAction = actions::add,
            isSmartTubeConnected = true,
            onOpenVideo = videoRequests::add,
        )
        assertEquals(1, videoRequests.size)
        assertEquals("entry-yt-1", videoRequests.single().entryId)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", videoRequests.single().url)
        assertEquals(0.4, videoRequests.single().readProgress, 0.001)
        assertEquals(listOf(MainAction.MarkBoardItemSeen("board-1", "hn-101")), actions)

        // Connected TV + non-YouTube article story -> still opens BoardReader
        actions.clear()
        videoRequests.clear()
        openBoardStoryItem(
            boardId = "board-1",
            item = articleStory,
            onAction = actions::add,
            isSmartTubeConnected = true,
            onOpenVideo = videoRequests::add,
        )
        assertTrue(videoRequests.isEmpty())
        assertTrue(actions.single() is MainAction.OpenBoardReader)

        // Disconnected TV + YouTube story -> opens Reader / BoardReader
        actions.clear()
        openBoardStoryItem(
            boardId = "board-1",
            item = ytStory,
            onAction = actions::add,
            isSmartTubeConnected = false,
            onOpenVideo = videoRequests::add,
        )
        assertTrue(videoRequests.isEmpty())
        assertTrue(actions.any { it is MainAction.OpenReader })
    }

    private fun buildSampleVideoEntry(): InboxEntry =
        InboxEntry(
            id = "yt-1",
            feedId = "feed-1",
            feedTitle = "Systems Channel",
            title = "Kernel Talk",
            url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            author = "Host",
            summary = "Summary",
            contentText = null,
            contentHtml = null,
            contentType = ContentType.VIDEO,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-06-01T00:00:00Z",
            createdAt = "2026-06-01T00:00:00Z",
            readProgress = 0.5,
            thumbnailMediaId = null,
            duration = "10:00",
            tags = emptyList(),
            entryKind = EntryKind.VIDEO,
        )
}
