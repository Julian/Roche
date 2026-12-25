package com.grayvines.roche

import android.content.Intent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import androidx.compose.ui.unit.Density
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ThemeMode
import com.grayvines.roche.ui.share.ShareCatalogQueueSheet
import com.grayvines.roche.ui.theme.RocheTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ShareCatalogSheetTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun blogUrlDefaultsAttachOffAutoEnablesForArticleAndPreservesManualToggleOverride() {
        val draft =
            requireNotNull(
                extractCatalogShareDraft(
                    action = Intent.ACTION_SEND,
                    mimeType = "text/plain",
                    extraText = "Why I Loved Piranesi — https://blog.example.com/piranesi",
                )
            )
        var submitted: ShareCatalogSubmission? = null

        composeRule.setContent {
            RocheTheme {
                ShareCatalogQueueSheet(
                    draft = draft,
                    isBusy = false,
                    errorMessage = null,
                    onClearError = {},
                    onDismiss = {},
                    onSubmit = { submitted = it },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("share_catalog_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("share_catalog_attach_url_toggle").assertIsOff()
        composeRule.onNodeWithTag("share_catalog_url_input").assertDoesNotExist()

        // Automatic default switches ON for Article, then back OFF for Book before manual override.
        composeRule.onNodeWithTag("share_catalog_kind_strip").performScrollToKey("article")
        composeRule.onNodeWithTag("share_catalog_kind_article").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("share_catalog_attach_url_toggle").assertIsOn()
        composeRule.onNodeWithTag("share_catalog_url_input").assertIsDisplayed()

        composeRule.onNodeWithTag("share_catalog_kind_strip").performScrollToKey("book")
        composeRule.onNodeWithTag("share_catalog_kind_book").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("share_catalog_attach_url_toggle").assertIsOff()

        // Manual toggle ON sticks across subsequent Media Type changes.
        composeRule
            .onNodeWithTag("share_catalog_attach_url_toggle")
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("share_catalog_attach_url_toggle").assertIsOn()
        composeRule.onNodeWithTag("share_catalog_kind_strip").performScrollToKey("movie")
        composeRule.onNodeWithTag("share_catalog_kind_movie").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("share_catalog_attach_url_toggle").assertIsOn()

        // Manual toggle OFF also sticks even when switching to Article.
        composeRule
            .onNodeWithTag("share_catalog_attach_url_toggle")
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("share_catalog_kind_strip").performScrollToKey("article")
        composeRule.onNodeWithTag("share_catalog_kind_article").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("share_catalog_attach_url_toggle").assertIsOff()

        composeRule.onNodeWithTag("share_catalog_kind_strip").performScrollToKey("book")
        composeRule.onNodeWithTag("share_catalog_kind_book").performClick()
        composeRule.onNodeWithTag("share_catalog_clear_title_btn").performClick()
        composeRule.onNodeWithTag("share_catalog_submit_btn").assertIsNotEnabled()
        composeRule.onNodeWithTag("share_catalog_title_input").performTextInput("Piranesi")
        composeRule.onNodeWithTag("share_catalog_creator_input").performTextInput("Susanna Clarke")
        composeRule.onNodeWithTag("share_catalog_year_input").performTextInput("20a209")
        composeRule.onNodeWithTag("share_catalog_submit_btn").performScrollTo().performClick()
        composeRule.waitForIdle()

        val result = requireNotNull(submitted)
        assertEquals(EntryKind.BOOK, result.kind)
        assertEquals("Piranesi", result.title)
        assertEquals("Susanna Clarke", result.creatorsCsv)
        assertEquals(2020, result.releaseYear)
        assertTrue(result.addToWant)
        assertFalse(result.attachUrl)
    }

    @Test
    fun wikipediaUrlAutoAttachesSupportsClearUrlHintAndLogDiaryMode() {
        val draft =
            requireNotNull(
                extractCatalogShareDraft(
                    action = Intent.ACTION_SEND,
                    mimeType = "text/plain",
                    extraText = "https://en.wikipedia.org/wiki/Stalker_(1979_film)",
                    extraSubject = "Stalker (1979 film) - Wikipedia",
                )
            )
        var submitted: ShareCatalogSubmission? = null

        composeRule.setContent {
            RocheTheme {
                ShareCatalogQueueSheet(
                    draft = draft,
                    isBusy = false,
                    errorMessage = null,
                    onClearError = {},
                    onDismiss = {},
                    onSubmit = { submitted = it },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("share_catalog_attach_url_toggle").assertIsOn()
        composeRule.onNodeWithTag("share_catalog_url_input").assertIsDisplayed()

        // Clearing source URL updates toggle subtitle honestly instead of showing stale host.
        composeRule.onNodeWithTag("share_catalog_clear_url_btn").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Enter a URL to attach").assertIsDisplayed()
        composeRule
            .onNodeWithTag("share_catalog_url_input")
            .performTextReplacement("https://en.wikipedia.org/wiki/Stalker_(1979_film)")

        composeRule.onNodeWithTag("share_catalog_mode_log").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("share_catalog_status_started").performClick()
        composeRule
            .onNodeWithTag("share_catalog_notes_input")
            .performScrollTo()
            .performTextInput("Rewatching this weekend")
        composeRule.onNodeWithTag("share_catalog_submit_btn").performScrollTo().performClick()
        composeRule.waitForIdle()

        val result = requireNotNull(submitted)
        assertEquals(EntryKind.MOVIE, result.kind)
        assertEquals("Stalker", result.title)
        assertEquals(1979, result.releaseYear)
        assertFalse(result.addToWant)
        assertEquals(ConsumptionStatus.STARTED, result.status)
        assertEquals("Rewatching this weekend", result.notes)
        assertTrue(result.attachUrl)
    }

    @Test
    fun plainTextShareHidesUrlSectionGuardsUnsavedEditsAndDisablesControlsWhileBusy() {
        val draft =
            requireNotNull(
                extractCatalogShareDraft(
                    action = Intent.ACTION_SEND,
                    mimeType = "text/plain",
                    extraText = "The Left Hand of Darkness",
                )
            )
        var isBusy by mutableStateOf(false)
        var errorMessage by mutableStateOf<String?>("Enter a valid http(s) URL")
        var clearErrorCalls = 0
        var dismissCalls = 0

        composeRule.setContent {
            RocheTheme {
                ShareCatalogQueueSheet(
                    draft = draft,
                    isBusy = isBusy,
                    errorMessage = errorMessage,
                    onClearError = {
                        clearErrorCalls += 1
                        errorMessage = null
                    },
                    onDismiss = { dismissCalls += 1 },
                    onSubmit = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("share_catalog_attach_url_toggle").assertDoesNotExist()
        composeRule
            .onNodeWithTag("share_catalog_error_text")
            .assertIsDisplayed()
            .assertTextContains("Enter a valid http(s) URL")

        // Editing title clears error and triggers unsaved-changes guard on Cancel.
        composeRule.onNodeWithTag("share_catalog_title_input").performTextReplacement("Earthsea")
        composeRule.waitForIdle()
        assertTrue(clearErrorCalls > 0)
        composeRule.onNodeWithTag("share_catalog_error_text").assertDoesNotExist()

        composeRule.onNodeWithTag("share_catalog_cancel_btn").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
        composeRule.onNodeWithTag("discard_changes_keep_btn").performClick()
        composeRule.waitForIdle()
        assertEquals(0, dismissCalls)

        // While busy, controls and Cancel/Submit are disabled.
        composeRule.runOnIdle { isBusy = true }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("share_catalog_submit_btn").assertIsNotEnabled()
        composeRule.onNodeWithTag("share_catalog_cancel_btn").assertIsNotEnabled()
        composeRule.onNodeWithTag("share_catalog_title_input").assertIsNotEnabled()
        composeRule.onNodeWithTag("share_catalog_kind_movie").assertIsNotEnabled()

        // Once no longer busy, Cancel -> Discard invokes onDismiss cleanly.
        composeRule.runOnIdle { isBusy = false }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("share_catalog_cancel_btn").assertIsEnabled().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("discard_changes_confirm_btn").performClick()
        composeRule.waitForIdle()
        assertEquals(1, dismissCalls)
    }

    @Test
    fun shareCatalogSheetPassesAccessibilityChecksAcrossDarkLightAndLargeFont() {
        val draft =
            requireNotNull(
                extractCatalogShareDraft(
                    action = Intent.ACTION_SEND,
                    mimeType = "text/plain",
                    extraText = "https://en.wikipedia.org/wiki/Piranesi_(novel)",
                    extraSubject = "Piranesi (novel) - Wikipedia",
                )
            )
        var themeMode by mutableStateOf(ThemeMode.DARK)
        var fontScale by mutableStateOf(1.0f)

        composeRule.enableAccessibilityChecks()
        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = fontScale)
            ) {
                RocheTheme(themeMode = themeMode) {
                    ShareCatalogQueueSheet(
                        draft = draft,
                        isBusy = false,
                        errorMessage = null,
                        onClearError = {},
                        onDismiss = {},
                        onSubmit = {},
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("share_catalog_sheet").assertIsDisplayed()
        composeRule.onRoot().tryPerformAccessibilityChecks()

        composeRule.runOnIdle { themeMode = ThemeMode.LIGHT }
        composeRule.waitForIdle()
        composeRule.onRoot().tryPerformAccessibilityChecks()

        composeRule.runOnIdle { fontScale = 2.0f }
        composeRule.waitForIdle()
        composeRule.onRoot().tryPerformAccessibilityChecks()
    }
}
