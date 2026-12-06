@file:Suppress("MagicNumber", "StringLiteralDuplication")

package com.grayvines.roche.playback.smarttube

import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.components.resolveCatalogEntryOpenAction
import com.grayvines.roche.ui.components.resolveInboxEntryOpenAction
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
