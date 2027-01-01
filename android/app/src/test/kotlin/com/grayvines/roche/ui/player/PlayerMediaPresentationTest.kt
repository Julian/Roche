package com.grayvines.roche.ui.player

import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.playback.AudioMediaCategory
import com.grayvines.roche.playback.PlayerDrawerTab
import com.grayvines.roche.playback.PodcastPlayerState
import com.grayvines.roche.playback.SleepTimerMode
import com.grayvines.roche.playback.formatSleepTimerToast
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PlayerMediaPresentationTest {
    private fun sampleEntry(
        feedTitle: String = "Late Night Vinyl",
        author: String? = "Miles Davis",
        summary: String? = null,
        contentHtml: String? = null,
        contentText: String? = null,
        metadataJson: String = "{}",
        entryKind: EntryKind = EntryKind.SONG,
    ): InboxEntry =
        InboxEntry(
            id = "entry-1",
            feedId = "feed-1",
            feedTitle = feedTitle,
            title = "Blue in Green",
            url = "https://music.example.com/blue-in-green",
            author = author,
            summary = summary,
            contentText = contentText,
            contentHtml = contentHtml,
            contentType = ContentType.AUDIO,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-01-01T00:00:00Z",
            createdAt = "2026-01-01T00:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = "05:37",
            tags = emptyList(),
            audioUrl = "https://cdn.example.com/blue-in-green.mp3",
            entryKind = entryKind,
            metadataJson = metadataJson,
        )

    private fun sampleFeed(
        customPlaybackSpeed: Float? = null,
        skipIntroSecs: Int = 0,
        skipEndingSecs: Int = 0,
        skipSilence: Boolean? = null,
        volumeBoost: VolumeBoost? = null,
    ): FeedItem =
        FeedItem(
            id = "feed-1",
            title = "My Feed",
            url = "https://example.com/feed.xml",
            siteUrl = "https://example.com",
            feedType = FeedType.PODCAST,
            unreadCount = 3,
            customPlaybackSpeed = customPlaybackSpeed,
            skipIntroSecs = skipIntroSecs,
            skipEndingSecs = skipEndingSecs,
            skipSilence = skipSilence,
            volumeBoost = volumeBoost,
        )

    @Test
    fun `spoken word copy preserves exact podcast labels`() {
        val copy = resolvePlayerCopyLabels(AudioMediaCategory.SPOKEN_WORD)
        assertEquals("Podcast Episode", copy.fallbackSubtitle)
        assertEquals("Cast podcast audio", copy.castActionDescription)
        assertEquals("episode", copy.starNoun)
        assertEquals("End of episode", copy.sleepTimerEndOfItemLabel)
        assertEquals("Download Episode", copy.downloadLabel)
        assertEquals("Open Full Show Notes in Reader", copy.openInReaderLabel)
        assertEquals("Open Podcast (Oxide)", copy.openFeedLabel("Oxide"))
        assertEquals("Finish & Rank Episode", copy.finishAndRankLabel)
        assertEquals("Visit Episode Website ↗", copy.visitWebsiteLabel)
        assertEquals("Share Episode", copy.shareLabel)
        assertEquals("Dismiss Episode", copy.dismissLabel)
        assertEquals("Skip to next episode in Up Next", copy.skipNextActionDescription)
        assertEquals("Show Notes", copy.notesTabLabel)
        assertEquals("Back to show notes", copy.backToNotesDescription)
        assertEquals("No chapters available for this episode.", copy.emptyChaptersMessage)
        assertEquals("No other episodes in Up Next.", copy.emptyUpNextTitle)
    }

    @Test
    fun `music copy adapts all podcast labels to track terminology`() {
        val copy = resolvePlayerCopyLabels(AudioMediaCategory.MUSIC)
        assertEquals("Track", copy.fallbackSubtitle)
        assertEquals("Cast audio", copy.castActionDescription)
        assertEquals("track", copy.starNoun)
        assertEquals("End of track", copy.sleepTimerEndOfItemLabel)
        assertEquals("Download Track", copy.downloadLabel)
        assertEquals("Open Track Details", copy.openInReaderLabel)
        assertEquals("Open Feed (Bandcamp Daily)", copy.openFeedLabel("Bandcamp Daily"))
        assertEquals("Finish & Rank Track", copy.finishAndRankLabel)
        assertEquals("Visit Track Website ↗", copy.visitWebsiteLabel)
        assertEquals("Share Track", copy.shareLabel)
        assertEquals("Dismiss Track", copy.dismissLabel)
        assertEquals("Next track", copy.skipNextActionDescription)
        assertEquals("Restart track", copy.restartActionDescription)
        assertEquals("Track Notes", copy.notesTabLabel)
        assertEquals("Back to track notes", copy.backToNotesDescription)
        assertEquals("No chapters available for this track.", copy.emptyChaptersMessage)
        assertEquals("No other tracks in Up Next.", copy.emptyUpNextTitle)
    }

    @Test
    fun `subtitle ignores synthetic Saved Link placeholder for standalone entries and preserves real feeds`() {
        assertEquals(
            "Late Night Vinyl",
            resolvePlayerSubtitle(
                feedId = "feed-1",
                feedTitle = "Late Night Vinyl",
                author = "Miles Davis",
                mediaCategory = AudioMediaCategory.MUSIC,
            ),
        )
        assertEquals(
            "Miles Davis",
            resolvePlayerSubtitle(
                feedId = null,
                feedTitle = "   ",
                author = "Miles Davis",
                mediaCategory = AudioMediaCategory.MUSIC,
            ),
        )
        assertEquals(
            "Miles Davis",
            resolvePlayerSubtitle(
                feedId = null,
                feedTitle = "Saved Link",
                author = "Miles Davis",
                mediaCategory = AudioMediaCategory.MUSIC,
            ),
        )
        assertEquals(
            "Track",
            resolvePlayerSubtitle(
                feedId = null,
                feedTitle = "saved link",
                author = null,
                mediaCategory = AudioMediaCategory.MUSIC,
            ),
        )
        assertEquals(
            "Saved Link",
            resolvePlayerSubtitle(
                feedId = "feed-real",
                feedTitle = "Saved Link",
                author = "Miles Davis",
                mediaCategory = AudioMediaCategory.MUSIC,
            ),
        )
        assertEquals(
            "Podcast Episode",
            resolvePlayerSubtitle(
                feedId = null,
                feedTitle = "Saved Link",
                author = "  ",
                mediaCategory = AudioMediaCategory.SPOKEN_WORD,
            ),
        )
    }

    @Test
    fun `entry notes detection checks summary, html, plain text, and transcript link`() {
        assertFalse(hasPlayerEntryNotes(sampleEntry()))
        assertFalse(
            hasPlayerEntryNotes(sampleEntry(summary = "  ", contentHtml = "", contentText = "\n"))
        )
        assertTrue(hasPlayerEntryNotes(sampleEntry(summary = "Recorded in 1959.")))
        assertTrue(hasPlayerEntryNotes(sampleEntry(contentHtml = "<p>Liner notes</p>")))
        assertTrue(hasPlayerEntryNotes(sampleEntry(contentText = "Personnel credits")))
        assertTrue(
            hasPlayerEntryNotes(
                sampleEntry(
                    metadataJson =
                        """{"podcastindex_transcript_url":"https://music.example.com/lyrics.vtt"}"""
                )
            )
        )
    }

    @Test
    fun `visible drawer tabs stay full for spoken word and trim empty tabs for music`() {
        assertEquals(
            listOf(PlayerDrawerTab.SHOW_NOTES, PlayerDrawerTab.CHAPTERS, PlayerDrawerTab.UP_NEXT),
            resolveVisiblePlayerDrawerTabs(
                mediaCategory = AudioMediaCategory.SPOKEN_WORD,
                chapterCount = 0,
                hasNotes = false,
            ),
        )
        assertEquals(
            listOf(PlayerDrawerTab.UP_NEXT),
            resolveVisiblePlayerDrawerTabs(
                mediaCategory = AudioMediaCategory.MUSIC,
                chapterCount = 0,
                hasNotes = false,
            ),
        )
        assertEquals(
            listOf(PlayerDrawerTab.SHOW_NOTES, PlayerDrawerTab.UP_NEXT),
            resolveVisiblePlayerDrawerTabs(
                mediaCategory = AudioMediaCategory.MUSIC,
                chapterCount = 0,
                hasNotes = true,
            ),
        )
        assertEquals(
            listOf(PlayerDrawerTab.CHAPTERS, PlayerDrawerTab.UP_NEXT),
            resolveVisiblePlayerDrawerTabs(
                mediaCategory = AudioMediaCategory.MUSIC,
                chapterCount = 4,
                hasNotes = false,
            ),
        )
        assertEquals(
            listOf(PlayerDrawerTab.SHOW_NOTES, PlayerDrawerTab.CHAPTERS, PlayerDrawerTab.UP_NEXT),
            resolveVisiblePlayerDrawerTabs(
                mediaCategory = AudioMediaCategory.MUSIC,
                chapterCount = 2,
                hasNotes = true,
            ),
        )
    }

    @Test
    fun `effective drawer tab falls back to Up Next when hidden tab was active`() {
        val musicUpNextOnly = listOf(PlayerDrawerTab.UP_NEXT)
        assertNull(resolveEffectivePlayerDrawerTab(null, musicUpNextOnly))
        assertEquals(
            PlayerDrawerTab.UP_NEXT,
            resolveEffectivePlayerDrawerTab(PlayerDrawerTab.SHOW_NOTES, musicUpNextOnly),
        )
        assertEquals(
            PlayerDrawerTab.UP_NEXT,
            resolveEffectivePlayerDrawerTab(PlayerDrawerTab.CHAPTERS, musicUpNextOnly),
        )
        assertEquals(
            PlayerDrawerTab.UP_NEXT,
            resolveEffectivePlayerDrawerTab(PlayerDrawerTab.UP_NEXT, musicUpNextOnly),
        )

        val musicWithNotes = listOf(PlayerDrawerTab.SHOW_NOTES, PlayerDrawerTab.UP_NEXT)
        assertEquals(
            PlayerDrawerTab.SHOW_NOTES,
            resolveEffectivePlayerDrawerTab(PlayerDrawerTab.SHOW_NOTES, musicWithNotes),
        )
        assertEquals(
            PlayerDrawerTab.UP_NEXT,
            resolveEffectivePlayerDrawerTab(PlayerDrawerTab.CHAPTERS, musicWithNotes),
        )
    }

    @Test
    fun `drawer tab labels reflect category and counts`() {
        assertEquals(
            "Show Notes",
            formatPlayerDrawerTabLabel(
                PlayerDrawerTab.SHOW_NOTES,
                AudioMediaCategory.SPOKEN_WORD,
                0,
                0,
            ),
        )
        assertEquals(
            "Track Notes",
            formatPlayerDrawerTabLabel(PlayerDrawerTab.SHOW_NOTES, AudioMediaCategory.MUSIC, 0, 0),
        )
        assertEquals(
            "Chapters (3)",
            formatPlayerDrawerTabLabel(PlayerDrawerTab.CHAPTERS, AudioMediaCategory.MUSIC, 3, 2),
        )
        assertEquals(
            "Up Next",
            formatPlayerDrawerTabLabel(PlayerDrawerTab.UP_NEXT, AudioMediaCategory.MUSIC, 0, 0),
        )
        assertEquals(
            "Up Next (5)",
            formatPlayerDrawerTabLabel(PlayerDrawerTab.UP_NEXT, AudioMediaCategory.MUSIC, 0, 5),
        )
    }

    @Test
    fun `podcast override indicator is always suppressed for music`() {
        val overriddenFeed =
            sampleFeed(
                customPlaybackSpeed = 1.5f,
                skipIntroSecs = 30,
                skipEndingSecs = 15,
                skipSilence = true,
                volumeBoost = VolumeBoost.HEAVY_BOOST,
            )
        assertTrue(hasActivePodcastOverride(AudioMediaCategory.SPOKEN_WORD, overriddenFeed))
        assertFalse(hasActivePodcastOverride(AudioMediaCategory.MUSIC, overriddenFeed))
        assertFalse(hasActivePodcastOverride(AudioMediaCategory.SPOKEN_WORD, sampleFeed()))
        assertFalse(hasActivePodcastOverride(AudioMediaCategory.SPOKEN_WORD, null))
    }

    @Test
    fun `non-default speed and category-aware sleep timer badge, description, and toast resolve cleanly`() {
        assertFalse(isNonDefaultPlaybackSpeed(1.0f))
        assertFalse(isNonDefaultPlaybackSpeed(1.005f))
        assertTrue(isNonDefaultPlaybackSpeed(1.25f))
        assertTrue(isNonDefaultPlaybackSpeed(0.75f))

        val musicEndOfItem =
            PodcastPlayerState(
                mediaCategory = AudioMediaCategory.MUSIC,
                sleepTimerMode = SleepTimerMode.EndOfEpisode,
            )
        assertEquals("EoT", resolveSleepTimerBadge(musicEndOfItem))
        assertEquals(
            "Sleep timer, pause at end of track",
            resolveSleepTimerDescription(musicEndOfItem),
        )
        assertEquals(
            "Sleep timer: pause at end of track",
            formatSleepTimerToast(SleepTimerMode.EndOfEpisode, AudioMediaCategory.MUSIC),
        )

        val spokenWordEndOfItem =
            PodcastPlayerState(
                mediaCategory = AudioMediaCategory.SPOKEN_WORD,
                sleepTimerMode = SleepTimerMode.EndOfEpisode,
            )
        assertEquals("EoE", resolveSleepTimerBadge(spokenWordEndOfItem))
        assertEquals(
            "Sleep timer, pause at end of episode",
            resolveSleepTimerDescription(spokenWordEndOfItem),
        )
        assertEquals(
            "Sleep timer: pause at end of episode",
            formatSleepTimerToast(SleepTimerMode.EndOfEpisode, AudioMediaCategory.SPOKEN_WORD),
        )

        val countdownState =
            PodcastPlayerState(
                mediaCategory = AudioMediaCategory.MUSIC,
                sleepTimerMode = SleepTimerMode.Countdown(900),
                sleepTimerRemainingSec = 900,
            )
        assertEquals("15m", resolveSleepTimerBadge(countdownState))
        assertNull(
            resolveSleepTimerBadge(PodcastPlayerState(mediaCategory = AudioMediaCategory.MUSIC))
        )
    }
}
