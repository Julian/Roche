package com.grayvines.roche.ui

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SheetValue
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.boards.DEFAULT_BOARD_POLL_INTERVAL_MINUTES
import com.grayvines.roche.data.boards.HackerNewsSection
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.ui.boards.hasAddBoardUnsavedChanges
import com.grayvines.roche.ui.boards.hasEditBoardUnsavedChanges
import com.grayvines.roche.ui.catalog.EditEntryInitialValues
import com.grayvines.roche.ui.catalog.QuickLogDirtySnapshot
import com.grayvines.roche.ui.catalog.hasEditEntryUnsavedChanges
import com.grayvines.roche.ui.catalog.hasQuickLogUnsavedChanges
import com.grayvines.roche.ui.components.SheetDismissDecision
import com.grayvines.roche.ui.components.UnsavedChangesTracker
import com.grayvines.roche.ui.components.resolveDismissDecision
import com.grayvines.roche.ui.components.shouldAllowSheetValueChange
import com.grayvines.roche.ui.diary.hasDiaryEditUnsavedChanges
import com.grayvines.roche.ui.feeds.hasManualFeedLinkUnsavedChanges
import com.grayvines.roche.ui.inbox.hasAddUrlSheetUnsavedChanges
import com.grayvines.roche.ui.settings.hasServerPageUnsavedChanges
import com.grayvines.roche.ui.shell.AddSheetMode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalMaterial3Api::class)
class UnsavedChangesGuardTest {

    @Test
    fun `resolveDismissDecision sheet value guard and tracker aggregate dirty state`() {
        assertEquals(SheetDismissDecision.DISMISS, resolveDismissDecision(false))
        assertEquals(SheetDismissDecision.CONFIRM_DISCARD, resolveDismissDecision(true))

        assertTrue(shouldAllowSheetValueChange(SheetValue.Hidden, hasUnsavedChanges = false))
        assertFalse(shouldAllowSheetValueChange(SheetValue.Hidden, hasUnsavedChanges = true))
        assertTrue(shouldAllowSheetValueChange(SheetValue.Expanded, hasUnsavedChanges = true))
        assertTrue(
            shouldAllowSheetValueChange(SheetValue.PartiallyExpanded, hasUnsavedChanges = true)
        )

        val tracker = UnsavedChangesTracker()
        assertFalse(tracker.hasAnyDirty)
        tracker.setDirty("rename", true)
        assertTrue(tracker.hasAnyDirty)
        tracker.setDirty("filters", true)
        tracker.setDirty("rename", false)
        assertTrue(tracker.hasAnyDirty)
        tracker.clearKey("filters")
        assertFalse(tracker.hasAnyDirty)
    }

    @Test
    fun `hasEditEntryUnsavedChanges detects edits across all metadata fields`() {
        val initial =
            EditEntryInitialValues(
                title = "Dune",
                kindWire = EntryKind.BOOK.wireValue,
                creators = "Frank Herbert",
                date = "1965-08-01",
                year = "1965",
                url = "https://example.com/dune",
                summary = "Desert planet epic",
                doi = "",
                arxiv = "",
                isbn = "9780441172719",
            )

        assertFalse(hasEditEntryUnsavedChanges(initial, initial))
        assertFalse(hasEditEntryUnsavedChanges(initial, initial.copy(title = "  Dune  ")))

        assertTrue(hasEditEntryUnsavedChanges(initial, initial.copy(title = "Dune Messiah")))
        assertTrue(
            hasEditEntryUnsavedChanges(initial, initial.copy(kindWire = EntryKind.MOVIE.wireValue))
        )
        assertTrue(hasEditEntryUnsavedChanges(initial, initial.copy(creators = "F. Herbert")))
        assertTrue(hasEditEntryUnsavedChanges(initial, initial.copy(date = "1965-08-02")))
        assertTrue(hasEditEntryUnsavedChanges(initial, initial.copy(year = "1966")))
        assertTrue(hasEditEntryUnsavedChanges(initial, initial.copy(url = "")))
        assertTrue(hasEditEntryUnsavedChanges(initial, initial.copy(summary = "Updated")))
        assertTrue(hasEditEntryUnsavedChanges(initial, initial.copy(doi = "10.1000/test")))
        assertTrue(hasEditEntryUnsavedChanges(initial, initial.copy(arxiv = "2501.00001")))
        assertTrue(hasEditEntryUnsavedChanges(initial, initial.copy(isbn = "")))
        assertTrue(
            hasEditEntryUnsavedChanges(
                initial,
                initial.copy(thumbnailUrl = "https://cdn.example.com/dune.jpg"),
            )
        )
    }

    @Test
    fun `hasDiaryEditUnsavedChanges checks status date and notes against frozen baseline`() {
        assertFalse(
            hasDiaryEditUnsavedChanges(
                initialStatus = ConsumptionStatus.CONSUMED,
                initialDate = "2026-03-10",
                initialNotes = "Masterpiece",
                status = ConsumptionStatus.CONSUMED,
                dateText = "2026-03-10",
                notesText = " Masterpiece ",
            )
        )
        assertTrue(
            hasDiaryEditUnsavedChanges(
                initialStatus = ConsumptionStatus.CONSUMED,
                initialDate = "2026-03-10",
                initialNotes = "Masterpiece",
                status = ConsumptionStatus.STARTED,
                dateText = "2026-03-10",
                notesText = "Masterpiece",
            )
        )
        assertTrue(
            hasDiaryEditUnsavedChanges(
                initialStatus = ConsumptionStatus.CONSUMED,
                initialDate = "2026-03-10",
                initialNotes = "Masterpiece",
                status = ConsumptionStatus.CONSUMED,
                dateText = "2026-03-11",
                notesText = "Masterpiece",
            )
        )
        assertTrue(
            hasDiaryEditUnsavedChanges(
                initialStatus = ConsumptionStatus.CONSUMED,
                initialDate = "2026-03-10",
                initialNotes = "Masterpiece",
                status = ConsumptionStatus.CONSUMED,
                dateText = "2026-03-10",
                notesText = "Updated note",
            )
        )
    }

    @Test
    fun `board dirty checks cover all fields and trimmed titles`() {
        assertFalse(
            hasAddBoardUnsavedChanges(
                selectedSection = HackerNewsSection.TOP,
                customUrl = "",
                customTitle = "",
                pollInterval = DEFAULT_BOARD_POLL_INTERVAL_MINUTES,
            )
        )
        assertTrue(
            hasAddBoardUnsavedChanges(
                selectedSection = HackerNewsSection.BEST,
                customUrl = "",
                customTitle = "",
                pollInterval = DEFAULT_BOARD_POLL_INTERVAL_MINUTES,
            )
        )
        assertTrue(
            hasAddBoardUnsavedChanges(
                selectedSection = HackerNewsSection.TOP,
                customUrl = "https://news.ycombinator.com/ask",
                customTitle = "",
                pollInterval = DEFAULT_BOARD_POLL_INTERVAL_MINUTES,
            )
        )
        assertTrue(
            hasAddBoardUnsavedChanges(
                selectedSection = HackerNewsSection.TOP,
                customUrl = "",
                customTitle = "My HN Board",
                pollInterval = DEFAULT_BOARD_POLL_INTERVAL_MINUTES,
            )
        )
        assertTrue(
            hasAddBoardUnsavedChanges(
                selectedSection = HackerNewsSection.TOP,
                customUrl = "",
                customTitle = "",
                pollInterval = DEFAULT_BOARD_POLL_INTERVAL_MINUTES + 15,
            )
        )

        val board =
            BoardSummary(
                id = "b-1",
                adapterType = BoardAdapterType.HACKER_NEWS,
                sourceKey = "top",
                sourceUrl = "https://news.ycombinator.com/",
                sourceConfigJson = "{}",
                title = "  Hacker News  ",
                isActive = true,
                pollInterval = 30,
                orderMode = BoardOrderMode.RANKED,
                lastPolledAt = null,
                lastError = null,
                consecutiveFailures = 0,
                snapshotFetchedAt = null,
                visibleItemCount = 30,
                bufferedItemCount = 10,
                dismissedItemCount = 0,
            )
        assertFalse(hasEditBoardUnsavedChanges(board, "Hacker News", BoardOrderMode.RANKED, 30))
        assertTrue(hasEditBoardUnsavedChanges(board, "HN", BoardOrderMode.RANKED, 30))
        assertTrue(
            hasEditBoardUnsavedChanges(board, "Hacker News", BoardOrderMode.CHRONOLOGICAL, 30)
        )
        assertTrue(hasEditBoardUnsavedChanges(board, "Hacker News", BoardOrderMode.RANKED, 60))
    }

    @Test
    fun `quick log dirty check handles prefills hidden notes and option changes`() {
        val prefilledInitial =
            QuickLogDirtySnapshot(
                title = "Kind of Blue",
                creators = "Miles Davis",
                yearText = "1959",
                notes = "",
            )
        assertFalse(hasQuickLogUnsavedChanges(prefilledInitial, prefilledInitial))
        assertTrue(
            hasQuickLogUnsavedChanges(
                prefilledInitial.copy(notes = "Great listen"),
                prefilledInitial,
            )
        )
        // Switching to Want hides notes, so hidden notes do not spuriously count when clean
        val emptyInitial =
            QuickLogDirtySnapshot(
                title = "",
                creators = "",
                yearText = "",
                notes = "",
            )
        assertFalse(
            hasQuickLogUnsavedChanges(
                emptyInitial.copy(addToWant = true, notes = "Hidden draft"),
                emptyInitial,
            )
        )
        // Prefilled entry with changed mode or status IS dirty
        assertTrue(
            hasQuickLogUnsavedChanges(
                prefilledInitial.copy(status = ConsumptionStatus.STARTED),
                prefilledInitial,
            )
        )
        assertTrue(
            hasQuickLogUnsavedChanges(
                prefilledInitial.copy(addToWant = true),
                prefilledInitial,
            )
        )
    }

    @Test
    fun `add url manual feed link and server page dirty checks cover edge cases`() {
        // AddUrlOrFeed prefilled URL does not count as dirty until modified
        assertFalse(
            hasAddUrlSheetUnsavedChanges(
                url = "https://example.org",
                title = "Example",
                tags = "",
                initialUrl = "https://example.org",
                initialTitle = "Example",
            )
        )
        assertTrue(
            hasAddUrlSheetUnsavedChanges(
                url = "https://example.org/new",
                title = "Example",
                tags = "",
                initialUrl = "https://example.org",
                initialTitle = "Example",
            )
        )
        assertTrue(
            hasAddUrlSheetUnsavedChanges(
                url = "https://example.org",
                title = "Example",
                tags = "reading",
                initialUrl = "https://example.org",
                initialTitle = "Example",
            )
        )
        // Switching Queue <-> Subscribe Feed on a completely blank form is not dirty
        assertFalse(
            hasAddUrlSheetUnsavedChanges(
                url = "",
                title = "",
                tags = "",
                initialUrl = "",
                initialTitle = "",
                mode = AddSheetMode.SUBSCRIBE_FEED,
                initialMode = AddSheetMode.WANT_TO_READ,
            )
        )
        // In Subscribe Feed mode, hidden tags are ignored while feedType/showInInbox changes count
        assertFalse(
            hasAddUrlSheetUnsavedChanges(
                url = "",
                title = "",
                tags = "hidden-tag",
                initialUrl = "",
                initialTitle = "",
                mode = AddSheetMode.SUBSCRIBE_FEED,
                initialMode = AddSheetMode.SUBSCRIBE_FEED,
            )
        )
        assertTrue(
            hasAddUrlSheetUnsavedChanges(
                url = "",
                title = "",
                tags = "",
                initialUrl = "",
                initialTitle = "",
                mode = AddSheetMode.SUBSCRIBE_FEED,
                initialMode = AddSheetMode.SUBSCRIBE_FEED,
                feedType = FeedType.PODCAST,
                initialFeedType = FeedType.RSS,
            )
        )
        assertTrue(
            hasAddUrlSheetUnsavedChanges(
                url = "",
                title = "",
                tags = "",
                initialUrl = "",
                initialTitle = "",
                mode = AddSheetMode.SUBSCRIBE_FEED,
                initialMode = AddSheetMode.SUBSCRIBE_FEED,
                showInInbox = false,
            )
        )

        // ManualFeedLinkPickerCard
        assertFalse(
            hasManualFeedLinkUnsavedChanges(
                baselineFeedAId = "feed-a",
                selectedFeedAId = "feed-a",
                selectedFeedBId = null,
                staticVideoChecked = false,
            )
        )
        assertTrue(
            hasManualFeedLinkUnsavedChanges(
                baselineFeedAId = "feed-a",
                selectedFeedAId = "feed-c",
                selectedFeedBId = null,
                staticVideoChecked = false,
            )
        )
        assertTrue(
            hasManualFeedLinkUnsavedChanges(
                baselineFeedAId = "feed-a",
                selectedFeedAId = "feed-a",
                selectedFeedBId = "feed-b",
                staticVideoChecked = false,
            )
        )

        // SettingsServerPage
        assertFalse(
            hasServerPageUnsavedChanges(
                serverUrl = "https://roche.tail.ts.net/",
                savedServerUrl = "https://roche.tail.ts.net",
                tokenEdited = false,
                bearerTokenDraft = "revealed-saved-token",
                pairingCode = "   ",
            )
        )
        assertTrue(
            hasServerPageUnsavedChanges(
                serverUrl = "https://roche-other.tail.ts.net",
                savedServerUrl = "https://roche.tail.ts.net",
                tokenEdited = false,
                bearerTokenDraft = "",
                pairingCode = "",
            )
        )
        assertTrue(
            hasServerPageUnsavedChanges(
                serverUrl = "https://roche.tail.ts.net",
                savedServerUrl = "https://roche.tail.ts.net",
                tokenEdited = true,
                bearerTokenDraft = "new-secret-token",
                pairingCode = "",
            )
        )
        assertTrue(
            hasServerPageUnsavedChanges(
                serverUrl = "https://roche.tail.ts.net",
                savedServerUrl = "https://roche.tail.ts.net",
                tokenEdited = false,
                bearerTokenDraft = "",
                pairingCode = "ABCD-1234",
            )
        )
    }
}
