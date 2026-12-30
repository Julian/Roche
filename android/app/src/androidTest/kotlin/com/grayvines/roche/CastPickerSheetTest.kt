package com.grayvines.roche

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.grayvines.roche.playback.cast.CastDiscoveryStatus
import com.grayvines.roche.playback.cast.CastRemoteMediaState
import com.grayvines.roche.playback.cast.CastRouteInfo
import com.grayvines.roche.playback.cast.ChromecastUiState
import com.grayvines.roche.playback.smarttube.PairedSmartTubeDevice
import com.grayvines.roche.playback.smarttube.SmartTubePlaybackOrigin
import com.grayvines.roche.playback.smarttube.SmartTubePlaybackState
import com.grayvines.roche.playback.smarttube.SmartTubePlayerStatus
import com.grayvines.roche.playback.smarttube.SmartTubeUiState
import com.grayvines.roche.ui.player.CastDevicesPanel
import com.grayvines.roche.ui.player.DockedChromecastMiniBar
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.RocheTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CastPickerSheetTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun chromecastSectionShowsPermissionPromptSearchingEmptyRescanAndRoutes() {
        val actions = mutableListOf<MainAction>()
        var castState by
            mutableStateOf(
                ChromecastUiState(
                    isAvailable = true,
                    discoveryStatus = CastDiscoveryStatus.NEEDS_LOCAL_NETWORK_PERMISSION,
                )
            )

        composeRule.setContent {
            RocheTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    CastDevicesPanel(
                        castState = castState,
                        smartTubeState = SmartTubeUiState(),
                        onAction = { actions.add(it) },
                    )
                }
            }
        }

        composeRule.waitForIdle()
        assertTrue(MainAction.StartCastDiscovery in actions)
        composeRule
            .onNodeWithText("Linked TVs (YouTube Videos)", ignoreCase = true)
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag("cast_local_network_permission_block")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag("cast_local_network_permission_btn")
            .performScrollTo()
            .assertIsDisplayed()

        composeRule.runOnIdle {
            castState = castState.copy(discoveryStatus = CastDiscoveryStatus.SCANNING)
        }
        composeRule.onNodeWithTag("cast_searching_row").performScrollTo().assertIsDisplayed()

        composeRule.runOnIdle {
            castState = castState.copy(discoveryStatus = CastDiscoveryStatus.NO_DEVICES_FOUND)
        }
        composeRule.onNodeWithTag("cast_no_devices_found").performScrollTo().assertIsDisplayed()
        composeRule
            .onNodeWithTag("cast_rescan_btn")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule.waitForIdle()
        assertTrue(MainAction.RestartCastDiscovery in actions)

        composeRule.runOnIdle {
            castState =
                castState.copy(
                    discoveryStatus = CastDiscoveryStatus.IDLE,
                    availableRoutes =
                        listOf(
                            CastRouteInfo(
                                id = "route-1",
                                name = "Living Room Speaker",
                                description = "Google Cast",
                            )
                        ),
                )
        }
        composeRule
            .onNodeWithText("Living Room Speaker")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule.waitForIdle()
        assertTrue(MainAction.SelectCastRoute("route-1") in actions)
    }

    @Test
    fun smartTubeSectionSupportsConnectDisconnectOfflineStatusAndPairing() {
        val actions = mutableListOf<MainAction>()
        val tv =
            PairedSmartTubeDevice(
                id = "st-1",
                name = "Living Room TV",
                screenId = "scr-1",
                loungeToken = "tok",
                tokenExpiresAtMs = 9_000_000_000_000L,
            )
        var smartTubeState by
            mutableStateOf(
                SmartTubeUiState(
                    devices = listOf(tv),
                    connectedDeviceId = null,
                    availabilityByDeviceId = mapOf("st-1" to true),
                )
            )

        composeRule.setContent {
            RocheTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    CastDevicesPanel(
                        castState = ChromecastUiState(isAvailable = false),
                        smartTubeState = smartTubeState,
                        onAction = { actions.add(it) },
                    )
                }
            }
        }

        composeRule.onNodeWithText("Living Room TV").assertIsDisplayed()
        composeRule.onNodeWithText("Online").assertIsDisplayed()
        composeRule.onNodeWithTag("smarttube_toggle_st-1").performClick()
        composeRule.waitForIdle()
        assertTrue(MainAction.ConnectSmartTube("st-1") in actions)

        composeRule.runOnIdle {
            smartTubeState =
                smartTubeState.copy(
                    connectedDeviceId = "st-1",
                    availabilityByDeviceId = mapOf("st-1" to false),
                )
        }
        composeRule.onNodeWithText("Connected · Offline").assertIsDisplayed()
        composeRule.onNodeWithTag("smarttube_toggle_st-1").performClick()
        composeRule.waitForIdle()
        assertTrue(MainAction.DisconnectSmartTube in actions)

        composeRule
            .onNodeWithTag("smarttube_pair_submit_btn")
            .performScrollTo()
            .assertIsNotEnabled()
        composeRule
            .onNodeWithTag("smarttube_pair_code_input")
            .performScrollTo()
            .performTextInput("123456789012")
        composeRule.onNodeWithTag("smarttube_pair_submit_btn").assertIsEnabled().performClick()
        composeRule.waitForIdle()
        assertTrue(MainAction.PairSmartTube(code = "123456789012", name = null) in actions)
    }

    @Test
    fun busyChromecastRequiresConfirmationAndActiveMediaShowsOnConnectedDevices() {
        val actions = mutableListOf<MainAction>()
        val tv =
            PairedSmartTubeDevice(
                id = "st-1",
                name = "Living Room TV",
                screenId = "scr-1",
                loungeToken = "tok",
                tokenExpiresAtMs = 9_000_000_000_000L,
            )
        var castState by
            mutableStateOf(
                ChromecastUiState(
                    isAvailable = true,
                    discoveryStatus = CastDiscoveryStatus.IDLE,
                    availableRoutes =
                        listOf(
                            CastRouteInfo(
                                id = "route-busy",
                                name = "Kitchen TV",
                                description = "Casting YouTube",
                                activeAppStatus = "YouTube",
                            )
                        ),
                )
            )
        val smartTubeState =
            SmartTubeUiState(
                devices = listOf(tv),
                connectedDeviceId = "st-1",
                availabilityByDeviceId = mapOf("st-1" to true),
                playback =
                    SmartTubePlaybackState(
                        status = SmartTubePlayerStatus.PLAYING,
                        videoId = "extVid12345",
                        title = "External Documentary",
                        currentTimeSec = 65.0,
                        durationSec = 600.0,
                        origin = SmartTubePlaybackOrigin.EXTERNAL,
                    ),
            )

        composeRule.setContent {
            RocheTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    CastDevicesPanel(
                        castState = castState,
                        smartTubeState = smartTubeState,
                        onAction = { actions.add(it) },
                    )
                }
            }
        }

        // Connected TV shows externally playing media right in the picker
        composeRule
            .onNodeWithTag("smarttube_now_playing_label", useUnmergedTree = true)
            .assertIsDisplayed()

        // Busy Chromecast shows "In use · YouTube" and requires confirmation before selecting
        composeRule.onNodeWithText("In use · YouTube").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("cast_route_route-busy").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertFalse(MainAction.SelectCastRoute("route-busy") in actions)

        composeRule
            .onNodeWithTag("cast_busy_confirm_replace_btn")
            .assertIsDisplayed()
            .performClick()
        composeRule.waitForIdle()
        assertTrue(MainAction.SelectCastRoute("route-busy") in actions)

        // Connected Chromecast with active media exposes Stop vs non-destructive Disconnect
        composeRule.runOnIdle {
            castState =
                castState.copy(
                    isConnected = true,
                    connectedDeviceName = "Kitchen TV",
                    remoteMedia =
                        CastRemoteMediaState(
                            contentId = "https://cdn.example/pod.mp3",
                            title = "Already Playing Podcast",
                            subtitle = "Podcast Feed",
                            isPlaying = true,
                            positionMs = 30_000L,
                            durationMs = 180_000L,
                        ),
                )
        }
        composeRule.onNodeWithTag("cast_connected_media_row").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("cast_connected_seek_back_btn").performScrollTo().performClick()
        composeRule.onNodeWithTag("cast_connected_seek_fwd_btn").performScrollTo().performClick()
        composeRule.onNodeWithTag("cast_disconnect_btn").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertTrue(MainAction.CastRemoteSeekBy(-15_000L) in actions)
        assertTrue(MainAction.CastRemoteSeekBy(30_000L) in actions)
        assertTrue(MainAction.DetachCastKeepPlaying in actions)
    }

    @Test
    fun dockedChromecastMiniBarReflectsPausedStateAndDetachesNonDestructively() {
        val actions = mutableListOf<MainAction>()
        val castState =
            ChromecastUiState(
                isConnected = true,
                connectedDeviceName = "Office Speaker",
                remoteMedia =
                    CastRemoteMediaState(
                        contentId = "https://other.example/stream.mp3",
                        title = "External News",
                        subtitle = "Morning Show",
                        isPlaying = false,
                        positionMs = 60_000L,
                        durationMs = 300_000L,
                    ),
            )

        composeRule.setContent {
            RocheTheme {
                DockedChromecastMiniBar(
                    castState = castState,
                    onAction = { actions.add(it) },
                )
            }
        }

        composeRule.onNodeWithText("External News").assertIsDisplayed()
        composeRule
            .onNodeWithText("Office Speaker · Paused · Morning Show · 01:00 / 05:00")
            .assertIsDisplayed()
        composeRule.onNodeWithTag("chromecast_mini_play_pause_btn").performClick()
        composeRule.onNodeWithTag("chromecast_mini_detach_btn").performClick()
        composeRule.waitForIdle()
        assertTrue(MainAction.CastRemoteTogglePlayPause in actions)
        assertTrue(MainAction.DetachCastKeepPlaying in actions)
    }
}
