package com.grayvines.roche

import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.platform.app.InstrumentationRegistry

internal fun ComposeTestRule.pressSystemBackForUnsavedGuard(expectGuardDialog: Boolean = false) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val maxAttempts = if (expectGuardDialog) 3 else 1
    repeat(maxAttempts) {
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        waitForIdle()
        if (!expectGuardDialog) return
        val shown = runCatching {
            waitUntil(timeoutMillis = 600L) {
                onAllNodesWithTag("discard_changes_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            true
        }
            .getOrDefault(false)
        if (shown) return
    }
}

/**
 * Clicks a button inside a Compose [androidx.compose.material3.AlertDialog] via its semantics click
 * action after asserting it is displayed and enabled.
 *
 * When a text field inside a bottom sheet or screen holds focus while an AlertDialog opens, Android
 * runs an asynchronous cross-process `IME_INSETS_HIDE_ANIMATION` that shifts the dialog window
 * vertically by ~500px; raw screen-coordinate `performClick()` can sample coordinates before the
 * shift and land on non-clickable dialog content or the scrim.
 */
internal fun ComposeTestRule.clickDisplayedDialogButton(node: SemanticsNodeInteraction) {
    node.assertIsDisplayed().assertIsEnabled().assertHasClickAction()
    node.performSemanticsAction(SemanticsActions.OnClick)
    waitForIdle()
}

internal fun ComposeTestRule.clickScrolledFormButton(node: SemanticsNodeInteraction) {
    node.performScrollTo().assertExists().assertIsEnabled().assertHasClickAction()
    node.performSemanticsAction(SemanticsActions.OnClick)
    waitForIdle()
}

internal fun ComposeTestRule.confirmDiscardChanges() {
    onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
    clickDisplayedDialogButton(onNodeWithTag("discard_changes_confirm_btn"))
    onNodeWithTag("discard_changes_dialog").assertDoesNotExist()
}

internal fun ComposeTestRule.keepEditingChanges() {
    onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
    clickDisplayedDialogButton(onNodeWithTag("discard_changes_keep_btn"))
    onNodeWithTag("discard_changes_dialog").assertDoesNotExist()
}
