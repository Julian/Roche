package com.grayvines.roche

import androidx.activity.ComponentActivity
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.playback.AudioMediaCategory
import com.grayvines.roche.playback.PlayerDrawerTab
import com.grayvines.roche.playback.PodcastChapter
import com.grayvines.roche.playback.PodcastPlayerState
import com.grayvines.roche.playback.SleepTimerMode
import com.grayvines.roche.ui.player.DockedMiniPlayer
import com.grayvines.roche.ui.player.FullscreenPodcastPlayer
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.RocheTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MusicPlayerUiTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun sampleMusicEntry(
        id: String = "song-1",
        summary: String? = null,
    ): InboxEntry =
        InboxEntry(
            id = id,
            feedId = "feed-music-1",
            feedTitle = "Bandcamp Weekly",
            title = "Midnight City",
            url = "https://music.example.com/midnight-city",
            author = "M83",
            summary = summary,
            contentText = null,
            contentHtml = null,
            contentType = ContentType.AUDIO,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-01-01T00:00:00Z",
            createdAt = "2026-01-01T00:00:00Z",
            readProgress = 0.2,
            thumbnailMediaId = null,
            duration = "04:03",
            tags = emptyList(),
            audioUrl = "https://cdn.example.com/midnight-city.mp3",
            entryKind = EntryKind.SONG,
        )

    private fun samplePodcastEntry(id: String = "pod-1"): InboxEntry =
        sampleMusicEntry(id = id, summary = "Episode show notes.")
            .copy(
                feedId = "feed-pod-1",
                feedTitle = "Oxide and Friends",
                title = "Async Rust Deep Dive",
                entryKind = EntryKind.PODCAST_EPISODE,
            )

    private fun overriddenFeed(): FeedItem =
        FeedItem(
            id = "feed-pod-1",
            title = "Oxide and Friends",
            url = "https://oxide.computer/feed.xml",
            siteUrl = "https://oxide.computer",
            feedType = FeedType.PODCAST,
            unreadCount = 2,
            customPlaybackSpeed = 1.5f,
            skipIntroSecs = 15,
        )

    @Test
    fun dockedMiniPlayerAdaptsSkipNextForMusicAndPreservesSpokenWord() {
        val actions = mutableListOf<MainAction>()
        var playerState by
            mutableStateOf(
                PodcastPlayerState(
                    currentEntryId = "song-1",
                    mediaCategory = AudioMediaCategory.MUSIC,
                    hasNextQueuedAudio = false,
                    isPlaying = true,
                    positionMs = 45_000L,
                    durationMs = 240_000L,
                )
            )
        val entry = sampleMusicEntry()

        composeRule.setContent {
            RocheTheme {
                DockedMiniPlayer(
                    entry = entry,
                    playerState = playerState,
                    onAction = { actions.add(it) },
                )
            }
        }

        composeRule.onNodeWithTag("mini_player_ff_btn").assertDoesNotExist()
        composeRule
            .onNodeWithTag("mini_player_skip_next_btn")
            .assertIsDisplayed()
            .assertContentDescriptionEquals("Next track")
            .assertIsNotEnabled()
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "Up Next is empty",
                )
            )

        composeRule.runOnIdle { playerState = playerState.copy(hasNextQueuedAudio = true) }
        composeRule.onNodeWithTag("mini_player_skip_next_btn").assertIsEnabled().performClick()
        assertTrue(MainAction.SkipToNextQueuedAudio in actions)

        composeRule.runOnIdle {
            playerState = playerState.copy(mediaCategory = AudioMediaCategory.SPOKEN_WORD)
        }
        composeRule.onNodeWithTag("mini_player_ff_btn").assertIsDisplayed().performClick()
        assertTrue(MainAction.SkipPlayerBySeconds(30) in actions)
        composeRule.onNodeWithTag("mini_player_skip_next_btn").assertDoesNotExist()
    }

    @Test
    fun wideDockedMiniPlayerSwapsRewindForRestartTrackInMusicMode() {
        val actions = mutableListOf<MainAction>()
        var playerState by
            mutableStateOf(
                PodcastPlayerState(
                    currentEntryId = "song-1",
                    mediaCategory = AudioMediaCategory.MUSIC,
                    hasNextQueuedAudio = true,
                    isPlaying = true,
                    positionMs = 45_000L,
                    durationMs = 240_000L,
                )
            )
        val entry = sampleMusicEntry()

        composeRule.setContent {
            RocheTheme {
                Row(modifier = Modifier.horizontalScroll(rememberScrollState())) {
                    Box(modifier = Modifier.width(500.dp)) {
                        DockedMiniPlayer(
                            entry = entry,
                            playerState = playerState,
                            onAction = { actions.add(it) },
                        )
                    }
                }
            }
        }

        composeRule
            .onNodeWithTag("mini_player_restart_btn")
            .performScrollTo()
            .assertIsDisplayed()
            .assertContentDescriptionEquals("Restart track")
            .performClick()
        assertTrue(MainAction.SeekPlayerToMs(0L) in actions)
        composeRule.onNodeWithTag("mini_player_rewind_btn").assertDoesNotExist()

        composeRule.runOnIdle {
            playerState = playerState.copy(mediaCategory = AudioMediaCategory.SPOKEN_WORD)
        }
        composeRule
            .onNodeWithTag("mini_player_rewind_btn")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertTrue(MainAction.SkipPlayerBySeconds(-15) in actions)
        composeRule.onNodeWithTag("mini_player_restart_btn").assertDoesNotExist()
    }

    @Test
    fun fullscreenMusicPlayerShowsMusicTransportTopBarSpeedAdaptedDrawerAndTrackCopy() {
        val actions = mutableListOf<MainAction>()
        val musicEntry = sampleMusicEntry()
        val queuedTrack = sampleMusicEntry(id = "song-2").copy(title = "Wait")
        val musicFeed = overriddenFeed().copy(id = "feed-music-1", title = "Bandcamp Weekly")
        var activeTab by mutableStateOf<PlayerDrawerTab?>(PlayerDrawerTab.SHOW_NOTES)

        composeRule.setContent {
            RocheTheme {
                FullscreenPodcastPlayer(
                    entry = musicEntry,
                    feed = musicFeed,
                    playerState =
                        PodcastPlayerState(
                            currentEntryId = musicEntry.id,
                            mediaCategory = AudioMediaCategory.MUSIC,
                            hasNextQueuedAudio = true,
                            isPlaying = true,
                            positionMs = 60_000L,
                            durationMs = 243_000L,
                            playbackSpeed = 1.25f,
                            sleepTimerMode = SleepTimerMode.EndOfEpisode,
                        ),
                    upNextAudioEntries = listOf(queuedTrack),
                    activeDrawerTab = activeTab,
                    onAction = { action ->
                        actions.add(action)
                        if (action is MainAction.SelectPlayerDrawerTab) {
                            activeTab = action.tab
                        }
                    },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        // Hidden SHOW_NOTES tab on a song without notes automatically falls back to UP_NEXT
        composeRule.waitForIdle()
        assertTrue(MainAction.SelectPlayerDrawerTab(PlayerDrawerTab.UP_NEXT) in actions)

        // Close drawer to inspect the main player surface cleanly
        composeRule.runOnIdle { activeTab = null }
        composeRule.waitForIdle()

        composeRule
            .onNodeWithTag("player_restart_btn")
            .assertIsDisplayed()
            .assertContentDescriptionEquals("Restart track")
            .performClick()
        assertTrue(MainAction.SeekPlayerToMs(0L) in actions)

        composeRule
            .onNodeWithTag("player_skip_next_btn")
            .assertIsDisplayed()
            .assertContentDescriptionEquals("Next track")
            .performClick()
        assertTrue(MainAction.SkipToNextQueuedAudio in actions)

        composeRule.onNodeWithTag("player_rewind_btn").assertDoesNotExist()
        composeRule.onNodeWithTag("player_ff_btn").assertDoesNotExist()
        composeRule
            .onNodeWithTag("player_speed_override_dot", useUnmergedTree = true)
            .assertDoesNotExist()

        composeRule
            .onNodeWithTag("player_speed_btn")
            .assertIsDisplayed()
            .assertContentDescriptionEquals("Playback speed 1.25x")
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
            .performClick()
        composeRule.onNodeWithText("1.25x", useUnmergedTree = true).assertExists()
        assertTrue(MainAction.SetPlayerSpeedSheetOpen(true) in actions)

        composeRule.onNodeWithTag("player_star_btn").assertContentDescriptionEquals("Star track")
        composeRule.onNodeWithTag("player_cast_btn").assertContentDescriptionEquals("Cast audio")

        // Drawer bar hides empty Show Notes & Chapters tabs for music
        composeRule.onNodeWithTag("player_drawer_shownotes").assertDoesNotExist()
        composeRule.onNodeWithTag("player_drawer_chapters").assertDoesNotExist()
        composeRule.onNodeWithTag("player_drawer_up_next").assertIsDisplayed()
        composeRule.onNodeWithText("Up Next (1)").assertIsDisplayed()

        // Sleep timer shows EoT badge, track description, and "End of track" menu label
        composeRule
            .onNodeWithTag("player_sleep_btn")
            .assertContentDescriptionEquals("Sleep timer, pause at end of track")
        composeRule.onNodeWithText("EoT", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag("player_sleep_btn").performClick()
        composeRule.onNodeWithText("✓ End of track").assertIsDisplayed()
        composeRule.onNodeWithText("End of episode", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("✓ End of track").performClick()
        composeRule.waitForIdle()

        // Overflow menu adapts all podcast-specific wording to Track / Feed
        composeRule.onNodeWithTag("player_overflow_btn").performClick()
        composeRule.onNodeWithText("Download Track").assertExists()
        composeRule.onNodeWithText("Open Track Details").assertExists()
        composeRule.onNodeWithText("Open Feed (Bandcamp Weekly)").assertExists()
        composeRule.onNodeWithText("Finish & Rank Track").assertExists()
        composeRule.onNodeWithText("Visit Track Website ↗").assertExists()
        composeRule.onNodeWithText("Share Track").assertExists()
        composeRule.onNodeWithText("Dismiss Track").assertExists()
        composeRule.onNodeWithText("Download Episode").assertDoesNotExist()
        composeRule.onNodeWithText("Open Full Show Notes in Reader").assertDoesNotExist()
    }

    @Test
    fun fullscreenMusicPlayerShowsTrackNotesChaptersAndEmptyUpNextDrawerCopy() {
        val annotatedTrack = sampleMusicEntry(summary = "Recorded live in Paris.")
        val chapters = listOf(PodcastChapter(index = 1, title = "Intro", startMs = 0L))
        var activeDrawerTab by mutableStateOf<PlayerDrawerTab?>(null)

        composeRule.setContent {
            RocheTheme {
                FullscreenPodcastPlayer(
                    entry = annotatedTrack,
                    feed = null,
                    playerState =
                        PodcastPlayerState(
                            currentEntryId = annotatedTrack.id,
                            mediaCategory = AudioMediaCategory.MUSIC,
                            chapters = chapters,
                        ),
                    upNextAudioEntries = emptyList(),
                    activeDrawerTab = activeDrawerTab,
                    onAction = {},
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("player_drawer_shownotes").assertIsDisplayed()
        composeRule.onNodeWithText("Track Notes").assertIsDisplayed()
        composeRule.onNodeWithTag("player_drawer_chapters").assertIsDisplayed()
        composeRule.onNodeWithText("Chapters (1)").assertIsDisplayed()
        composeRule.onNodeWithTag("player_drawer_up_next").assertIsDisplayed()

        composeRule.runOnIdle { activeDrawerTab = PlayerDrawerTab.UP_NEXT }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("player_content_drawer_sheet").assertIsDisplayed()
        composeRule.onNodeWithText("No other tracks in Up Next.").assertIsDisplayed()
    }

    @Test
    fun playbackSpeedSheetHidesPodcastSettingsForMusicAndShowsThemForSpokenWord() {
        var mediaCategory by mutableStateOf(AudioMediaCategory.MUSIC)
        val entry = samplePodcastEntry()
        val feed = overriddenFeed()

        composeRule.setContent {
            RocheTheme {
                FullscreenPodcastPlayer(
                    entry = entry,
                    feed = feed,
                    playerState =
                        PodcastPlayerState(
                            currentEntryId = entry.id,
                            mediaCategory = mediaCategory,
                            positionMs = 120_000L,
                            durationMs = 3_600_000L,
                            playbackSpeed = 1.25f,
                        ),
                    upNextAudioEntries = emptyList(),
                    isSpeedSheetOpen = true,
                    onAction = {},
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("playback_speed_sheet").assertIsDisplayed()
        composeRule.onNodeWithText("Session speed").assertIsDisplayed()
        composeRule.onNodeWithText("Smart Rewind").assertDoesNotExist()
        composeRule.onNodeWithText("Skip Silence", ignoreCase = true).assertDoesNotExist()
        composeRule.onNodeWithTag("player_volume_boost_section").assertDoesNotExist()
        composeRule.onNodeWithText("Intro:", substring = true).assertDoesNotExist()

        composeRule.runOnIdle { mediaCategory = AudioMediaCategory.SPOKEN_WORD }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Podcast override · Oxide and Friends").assertExists()
        composeRule.onNodeWithText("Smart Rewind").assertExists()
        composeRule.onNodeWithText("SKIP SILENCE").assertExists()
        composeRule.onNodeWithTag("player_volume_boost_section").assertExists()
        composeRule.onNodeWithText("Intro:", substring = true).assertExists()
    }

    @Test
    fun fullscreenSpokenWordPlayerPreservesPodcastTransportDrawerTabsAndCopy() {
        val actions = mutableListOf<MainAction>()
        val podcastEntry = samplePodcastEntry()

        composeRule.setContent {
            RocheTheme {
                FullscreenPodcastPlayer(
                    entry = podcastEntry,
                    feed = overriddenFeed(),
                    playerState =
                        PodcastPlayerState(
                            currentEntryId = podcastEntry.id,
                            mediaCategory = AudioMediaCategory.SPOKEN_WORD,
                            hasNextQueuedAudio = false,
                            isPlaying = true,
                            positionMs = 120_000L,
                            durationMs = 3_600_000L,
                            playbackSpeed = 1.5f,
                        ),
                    upNextAudioEntries = emptyList(),
                    onAction = { actions.add(it) },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule
            .onNodeWithTag("player_speed_btn")
            .assertIsDisplayed()
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "Podcast override active",
                )
            )
        composeRule
            .onNodeWithTag("player_speed_override_dot", useUnmergedTree = true)
            .assertExists()
        composeRule.onNodeWithTag("player_rewind_btn").assertIsDisplayed().performClick()
        assertTrue(MainAction.SkipPlayerBySeconds(-15) in actions)
        composeRule.onNodeWithTag("player_ff_btn").assertIsDisplayed().performClick()
        assertTrue(MainAction.SkipPlayerBySeconds(30) in actions)
        composeRule.onNodeWithTag("player_restart_btn").assertDoesNotExist()
        composeRule
            .onNodeWithTag("player_skip_next_btn")
            .assertContentDescriptionEquals("Skip to next episode in Up Next")

        composeRule.onNodeWithTag("player_drawer_shownotes").assertIsDisplayed()
        composeRule.onNodeWithText("Show Notes").assertIsDisplayed()
        composeRule.onNodeWithTag("player_drawer_chapters").assertIsDisplayed()
        composeRule.onNodeWithText("Chapters (0)").assertIsDisplayed()
        composeRule.onNodeWithTag("player_drawer_up_next").assertIsDisplayed()

        composeRule.onNodeWithTag("player_overflow_btn").performClick()
        composeRule.onNodeWithText("Download Episode").assertExists()
        composeRule.onNodeWithText("Open Full Show Notes in Reader").assertExists()
        composeRule.onNodeWithText("Open Podcast (Oxide and Friends)").assertExists()
        composeRule.onNodeWithText("Finish & Rank Episode").assertExists()
        composeRule.onNodeWithText("Visit Episode Website ↗").assertExists()
        composeRule.onNodeWithText("Share Episode").assertExists()
        composeRule.onNodeWithText("Dismiss Episode").assertExists()
    }
}
