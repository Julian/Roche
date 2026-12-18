package com.grayvines.roche.playback

import com.grayvines.roche.core.coreJson
import com.grayvines.roche.core.isDirectVideoUrl
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.NewEpisodesAction
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.model.normalized
import com.grayvines.roche.model.sanitizePodcastMinDuration
import com.grayvines.roche.model.sanitizePodcastPlaybackSpeed
import com.grayvines.roche.ui.inbox.formatCompactSecondsLabel
import com.grayvines.roche.ui.inbox.parseMinDurationDraft
import com.grayvines.roche.ui.inbox.summarizePodcastFilters
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PodcastMetadataAndChaptersTest {
    @Test
    fun `extractBestChaptersFromEntry prefers structured metadataJson chapters over show notes`() {
        val structuredJson =
            """{"chapters":[{"title":"Structured B","start_ms":90000,"link":"https://example.com/b"},{"title":"Structured A","start_ms":0,"image_url":"https://example.com/a.jpg"}]}"""
        val entryWithStructured =
            buildEpisodeEntry(
                metadataJson = structuredJson,
                contentHtml = "<p>00:00 Notes Chapter 1<br/>05:00 Notes Chapter 2</p>",
            )
        val structured = extractBestChaptersFromEntry(entryWithStructured)
        assertEquals(2, structured.size)
        assertEquals("Structured A", structured[0].title)
        assertEquals(0L, structured[0].startMs)
        assertEquals("https://example.com/a.jpg", structured[0].imageUrl)
        assertEquals("Structured B", structured[1].title)
        assertEquals(90_000L, structured[1].startMs)
        assertEquals("https://example.com/b", structured[1].link)

        val entryFallback =
            buildEpisodeEntry(
                metadataJson = "{}",
                contentHtml = "<p>00:00 Notes Chapter 1<br/>05:00 Notes Chapter 2</p>",
            )
        val fallback = extractBestChaptersFromEntry(entryFallback)
        assertEquals(listOf("Notes Chapter 1", "Notes Chapter 2"), fallback.map { it.title })
    }

    @Test
    fun `isDirectVideoUrl and podcast settings helpers validate edge cases`() {
        assertTrue(isDirectVideoUrl("https://cdn.example.com/video.mp4?token=123"))
        assertTrue(isDirectVideoUrl("https://cdn.example.com/clip.M4V"))
        assertTrue(isDirectVideoUrl("https://cdn.example.com/stream.webm#t=10"))
        assertTrue(isDirectVideoUrl("https://cdn.example.com/movie.mov"))
        assertFalse(isDirectVideoUrl("https://cdn.example.com/audio.mp3"))
        assertFalse(isDirectVideoUrl("https://example.com/article"))

        assertEquals(NewEpisodesAction.INBOX, NewEpisodesAction.fromWireValue(null))
        assertEquals(NewEpisodesAction.INBOX, NewEpisodesAction.fromWireValue("unknown"))
        assertEquals(NewEpisodesAction.QUEUE_TOP, NewEpisodesAction.fromWireValue("QUEUE_TOP"))
        assertEquals(
            NewEpisodesAction.QUEUE_BOTTOM,
            NewEpisodesAction.fromWireValue("queue_bottom"),
        )

        val clamped =
            PodcastFeedSettings(
                    customPlaybackSpeed = 9.0f,
                    skipIntroSecs = 5_000,
                    skipEndingSecs = -10,
                    includeFilter = "  " + "x".repeat(1_200),
                    minDurationSecs = 100_000,
                )
                .normalized()
        assertEquals(3.5f, clamped.customPlaybackSpeed)
        assertEquals(3_600, clamped.skipIntroSecs)
        assertEquals(0, clamped.skipEndingSecs)
        assertEquals(1_024, clamped.includeFilter.length)
        assertEquals(86_400, clamped.minDurationSecs)

        assertEquals("45s", formatCompactSecondsLabel(45))
        assertEquals("2m", formatCompactSecondsLabel(120))
        assertEquals("1m 30s", formatCompactSecondsLabel(90))
        assertEquals(
            "Include: tech · Exclude: trailer · Min: 5m",
            summarizePodcastFilters(
                PodcastFeedSettings(
                    includeFilter = "tech",
                    excludeFilter = "trailer",
                    minDurationSecs = 300,
                )
            ),
        )
    }

    @Test
    internal fun `sanitizePodcastMetadataJson strips malicious URLs control chars and negative counts`() {
        val raw =
            listOf(
                    """{"discussions":[{"url":"https://news.ycombinator.com/item?id=1"}],""",
                    """"video_url":"http://127.0.0.1/secret.mp4",""",
                    """"podcastindex_chapter_url":"http://10.0.0.1/ch.json",""",
                    """"podcastindex_transcript_url":"javascript:alert(1)",""",
                    """"podcastindex_transcript_type":"text/vtt",""",
                    """"enclosure_mime_type":"audio/mpeg\nInjected",""",
                    """"enclosure_file_size":-42,""",
                    """"played_duration_ms":12000,""",
                    """"chapters":[{"title":"Safe","start_ms":1000,"link":"http://169.254.169.254/meta","image_url":"https://cdn.example.com/ch.jpg"}]}""",
                )
                .joinToString("")
        val clean = sanitizePodcastMetadataJson(raw)!!
        val obj = coreJson.parseToJsonElement(clean) as JsonObject
        assertTrue("discussions" in obj)
        assertFalse(PODCAST_META_KEY_VIDEO_URL in obj)
        assertFalse(PODCAST_META_KEY_CHAPTER_URL in obj)
        assertFalse(PODCAST_META_KEY_TRANSCRIPT_URL in obj)
        assertFalse(PODCAST_META_KEY_TRANSCRIPT_TYPE in obj)
        assertFalse(PODCAST_META_KEY_ENCLOSURE_MIME_TYPE in obj)
        assertFalse(PODCAST_META_KEY_ENCLOSURE_FILE_SIZE in obj)
        assertEquals(12_000L, obj[PODCAST_META_KEY_PLAYED_DURATION_MS]?.jsonPrimitive?.longOrNull)
        val chapters = obj[PODCAST_META_KEY_CHAPTERS] as JsonArray
        assertEquals(1, chapters.size)
        val ch0 = chapters[0] as JsonObject
        assertFalse("link" in ch0)
        assertEquals(
            "https://cdn.example.com/ch.jpg",
            ch0["image_url"]?.jsonPrimitive?.contentOrNull,
        )
    }

    @Test
    fun `backfillPodcastMetadataJson preserves synced chapters and avoids churn when unchanged`() {
        val existing =
            """{"chapters":[{"title":"Synced","start_ms":0}],"video_url":"https://cdn.example.com/v1.mp4"}"""
        val samePatch =
            PodcastEpisodeMetadataPatch(
                chapters = listOf(PodcastChapter(1, "Polled", 0L)),
                videoUrl = "https://cdn.example.com/v1.mp4",
            )
        assertEquals(
            existing,
            backfillPodcastMetadataJson(existing, samePatch, replaceVideoUrl = false),
        )

        val rotatedPatch =
            PodcastEpisodeMetadataPatch(
                chapters = listOf(PodcastChapter(1, "Polled", 0L)),
                videoUrl = "https://cdn.example.com/v2.mp4",
                enclosureMimeType = "video/mp4",
            )
        val updated = backfillPodcastMetadataJson(existing, rotatedPatch, replaceVideoUrl = true)
        val obj = coreJson.parseToJsonElement(updated) as JsonObject
        assertEquals(
            "https://cdn.example.com/v2.mp4",
            obj[PODCAST_META_KEY_VIDEO_URL]?.jsonPrimitive?.contentOrNull,
        )
        assertEquals(
            "video/mp4",
            obj[PODCAST_META_KEY_ENCLOSURE_MIME_TYPE]?.jsonPrimitive?.contentOrNull,
        )
        assertEquals("Synced", parseMetadataJsonChapters(updated).single().title)
    }

    @Test
    fun `parseChaptersFromEpisodeNotes handles bullets 3-digit minutes and rejects clock times`() {
        val notes =
            listOf(
                    "- 00:00 Intro",
                    "* 05:30 Deep Dive",
                    "• 105:00 Extended Q&A",
                    "10:30 AM Live Q&A",
                    "2:15 p.m. Afternoon Session",
                )
                .joinToString("\n")
        val chapters = parseChaptersFromEpisodeNotes(notes)
        assertEquals(3, chapters.size)
        assertEquals("Intro", chapters[0].title)
        assertEquals(330_000L, chapters[1].startMs)
        assertEquals(6_300_000L, chapters[2].startMs)
    }

    @Test
    fun `canonical minDuration treats zero as null and rounds playback speed to 2 decimals`() {
        assertNull(sanitizePodcastMinDuration(0))
        assertNull(sanitizePodcastMinDuration(-10))
        assertEquals(300, sanitizePodcastMinDuration(300))
        assertNull(parseMinDurationDraft("0"))
        assertNull(parseMinDurationDraft(""))
        assertEquals(180, parseMinDurationDraft("180"))
        assertEquals(1.34f, sanitizePodcastPlaybackSpeed(1.336f))
        assertEquals(3.5f, sanitizePodcastPlaybackSpeed(5.0f))
        assertEquals("", summarizePodcastFilters(PodcastFeedSettings(minDurationSecs = 0)))
    }

    internal fun buildEpisodeEntry(
        metadataJson: String,
        contentHtml: String?,
    ): InboxEntry =
        InboxEntry(
            id = "ep-1",
            feedId = "pod-1",
            feedTitle = "Test Pod",
            title = "Episode 1",
            url = "https://example.com/ep1",
            author = null,
            summary = null,
            contentText = null,
            contentHtml = contentHtml,
            contentType = ContentType.AUDIO,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = null,
            createdAt = "2026-08-01T00:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = "30m",
            tags = emptyList(),
            audioUrl = "https://cdn.example.com/ep1.mp3",
            entryKind = EntryKind.PODCAST_EPISODE,
            metadataJson = metadataJson,
        )
}
