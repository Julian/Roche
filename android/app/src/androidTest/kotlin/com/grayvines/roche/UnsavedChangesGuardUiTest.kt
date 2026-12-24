package com.grayvines.roche

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.catalog.EditEntryBottomSheet
import com.grayvines.roche.ui.catalog.QuickLogBottomSheet
import com.grayvines.roche.ui.diary.EditDiaryLogBottomSheet
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.ModalUiState
import com.grayvines.roche.ui.theme.RocheTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class UnsavedChangesGuardUiTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun editEntrySheetConfirmsBeforeDiscardingViaScrimSwipeBackAndCancel() {
        val actions = mutableListOf<MainAction>()
        val entry =
            CatalogEntryItem(
                id = "entry-1",
                kind = EntryKind.BOOK,
                title = "Dune",
                creators = listOf("Frank Herbert"),
                url = "https://example.com/dune",
                publishedAt = "1965-08-01T00:00:00Z",
                releaseYear = 1965,
                summary = "Classic sci-fi",
                thumbnailUrl = null,
                identifiers = emptyList(),
            )

        composeRule.setContent {
            RocheTheme {
                EditEntryBottomSheet(
                    entryId = entry.id,
                    state = ModalUiState(editingCatalogEntry = entry),
                    onAction = { actions.add(it) },
                )
            }
        }

        // Modify title so form becomes dirty
        composeRule
            .onNodeWithTag("edit_entry_title_input")
            .performTextReplacement("Dune (Edited Draft)")

        // 1. Tapping outside the bottom sheet (dimmed scrim) triggers confirmation
        composeRule.onNode(isDialog()).performTouchInput { click(Offset(centerX, 24f)) }
        composeRule.onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
        assertFalse(MainAction.CloseEditEntrySheet in actions)

        // Keep Editing preserves draft and keeps sheet open
        composeRule.keepEditingChanges()
        composeRule
            .onNodeWithTag("edit_entry_title_input")
            .performScrollTo()
            .assertTextContains("Dune (Edited Draft)")

        // 2. Swiping down on the dirty sheet blocks dismissal and prompts
        composeRule.onNodeWithTag("edit_entry_bottom_sheet").performTouchInput { swipeDown() }
        composeRule.onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
        assertFalse(MainAction.CloseEditEntrySheet in actions)
        composeRule.keepEditingChanges()

        // 3. Hardware/system Back press while dirty triggers confirmation instead of discarding
        composeRule.pressSystemBackForUnsavedGuard(expectGuardDialog = true)
        composeRule.onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
        assertFalse(MainAction.CloseEditEntrySheet in actions)
        composeRule.keepEditingChanges()
        composeRule
            .onNodeWithTag("edit_entry_title_input")
            .performScrollTo()
            .assertTextContains("Dune (Edited Draft)")

        // 4. Cancel also triggers confirmation dialog, and Discard dispatches CloseEditEntrySheet
        composeRule.clickScrolledFormButton(composeRule.onNodeWithTag("edit_entry_cancel_btn"))
        composeRule.onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
        assertFalse(MainAction.CloseEditEntrySheet in actions)
        composeRule.confirmDiscardChanges()
        assertTrue(MainAction.CloseEditEntrySheet in actions)
    }

    @Test
    fun editEntrySheetCleanCancelAndBackDismissWithoutConfirmation() {
        val actions = mutableListOf<MainAction>()
        val entry =
            CatalogEntryItem(
                id = "entry-2",
                kind = EntryKind.BOOK,
                title = "Hyperion",
                creators = listOf("Dan Simmons"),
                url = null,
                publishedAt = null,
                releaseYear = 1989,
                summary = null,
                thumbnailUrl = null,
                identifiers = emptyList(),
            )

        composeRule.setContent {
            RocheTheme {
                EditEntryBottomSheet(
                    entryId = entry.id,
                    state = ModalUiState(editingCatalogEntry = entry),
                    onAction = { actions.add(it) },
                )
            }
        }

        composeRule.pressSystemBackForUnsavedGuard()
        composeRule.onNodeWithTag("discard_changes_dialog").assertDoesNotExist()
        assertTrue(MainAction.CloseEditEntrySheet in actions)
    }

    @Test
    fun editDiaryLogBottomSheetGuardsScrimSwipeCancelBackAndPreservesDraftAcrossDeleteCancel() {
        var dismissed = false
        val log =
            DiaryEntryItem(
                id = "log-1",
                entryId = "entry-1",
                title = "Kind of Blue",
                kind = EntryKind.ALBUM,
                creators = listOf("Miles Davis"),
                releaseYear = 1959,
                ts = "2026-03-10T12:00:00Z",
                monthKey = "2026-03",
                dateLabel = "Mar 10",
                status = ConsumptionStatus.CONSUMED,
                notes = "Initial note",
                tier = null,
                thumbnailUrl = null,
            )

        composeRule.setContent {
            RocheTheme {
                EditDiaryLogBottomSheet(
                    log = log,
                    onDismiss = { dismissed = true },
                    onSave = { _, _, _ -> },
                    onDelete = {},
                )
            }
        }

        composeRule.onNodeWithTag("diary_edit_notes_input").performTextReplacement("Edited note")

        // Opening Delete confirmation and cancelling preserves dirty notes without unmounting sheet
        composeRule.onNodeWithTag("diary_delete_btn").performScrollTo().performClick()
        composeRule.onNodeWithTag("diary_delete_cancel_btn").performClick()
        composeRule.onNodeWithTag("diary_edit_notes_input").assertTextContains("Edited note")

        // Tapping outside the bottom sheet (dimmed scrim) triggers confirmation
        composeRule.onNode(isDialog()).performTouchInput { click(Offset(centerX, 24f)) }
        composeRule.onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
        assertFalse(dismissed)
        composeRule.keepEditingChanges()

        // Swiping down on the dirty sheet blocks dismissal and prompts
        composeRule.onNodeWithTag("edit_diary_bottom_sheet").performTouchInput { swipeDown() }
        composeRule.onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
        assertFalse(dismissed)
        composeRule.keepEditingChanges()

        // System Back while dirty prompts instead of silently closing
        composeRule.pressSystemBackForUnsavedGuard(expectGuardDialog = true)
        composeRule.onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
        assertFalse(dismissed)
        composeRule.keepEditingChanges()
        composeRule
            .onNodeWithTag("diary_edit_notes_input")
            .performScrollTo()
            .assertTextContains("Edited note")

        // Cancel also prompts and Discard dismisses
        composeRule.clickScrolledFormButton(composeRule.onNodeWithTag("diary_edit_cancel_btn"))
        composeRule.confirmDiscardChanges()
        assertTrue(dismissed)
    }

    @Test
    fun quickLogSheetConfirmsBeforeDiscardingTypedTitle() {
        val actions = mutableListOf<MainAction>()

        composeRule.setContent {
            RocheTheme {
                QuickLogBottomSheet(
                    defaultToWant = false,
                    onAction = { actions.add(it) },
                )
            }
        }

        composeRule.onNodeWithTag("quick_log_title_input").performTextReplacement("Draft Album")
        composeRule.clickScrolledFormButton(composeRule.onNodeWithText("Cancel"))
        composeRule.onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
        assertFalse(MainAction.CloseQuickLogSheet in actions)

        composeRule.keepEditingChanges()
        composeRule
            .onNodeWithTag("quick_log_title_input")
            .performScrollTo()
            .assertTextContains("Draft Album")

        composeRule.clickScrolledFormButton(composeRule.onNodeWithText("Cancel"))
        composeRule.confirmDiscardChanges()
        assertTrue(MainAction.CloseQuickLogSheet in actions)
    }
}
