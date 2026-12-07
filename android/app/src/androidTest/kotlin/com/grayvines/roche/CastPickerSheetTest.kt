package com.grayvines.roche

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.grayvines.roche.playback.cast.CastDiscoveryStatus
import com.grayvines.roche.playback.cast.CastRouteInfo
import com.grayvines.roche.playback.cast.ChromecastUiState
import com.grayvines.roche.playback.smarttube.SmartTubeUiState
import com.grayvines.roche.ui.player.CastDevicesPanel
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.RocheTheme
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
                CastDevicesPanel(
                    castState = castState,
                    smartTubeState = SmartTubeUiState(),
                    onAction = { actions.add(it) },
                )
            }
        }

        composeRule.waitForIdle()
        assertTrue(MainAction.StartCastDiscovery in actions)
        composeRule.onNodeWithTag("cast_local_network_permission_block").assertIsDisplayed()
        composeRule.onNodeWithTag("cast_local_network_permission_btn").assertIsDisplayed()

        composeRule.runOnIdle {
            castState = castState.copy(discoveryStatus = CastDiscoveryStatus.SCANNING)
        }
        composeRule.onNodeWithTag("cast_searching_row").assertIsDisplayed()

        composeRule.runOnIdle {
            castState = castState.copy(discoveryStatus = CastDiscoveryStatus.NO_DEVICES_FOUND)
        }
        composeRule.onNodeWithTag("cast_no_devices_found").assertIsDisplayed()
        composeRule.onNodeWithTag("cast_rescan_btn").assertIsDisplayed().performClick()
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
        composeRule.onNodeWithText("Living Room Speaker").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertTrue(MainAction.SelectCastRoute("route-1") in actions)
    }
}
