package com.grayvines.roche.ui

import com.grayvines.roche.data.InboxBatchDismissSummary
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.ui.inbox.FeedContextActionId
import com.grayvines.roche.ui.inbox.FeedContextActionTone
import com.grayvines.roche.ui.inbox.InboxHeaderActionSlot
import com.grayvines.roche.ui.inbox.LABEL_REFRESHING_FEED
import com.grayvines.roche.ui.inbox.LABEL_REFRESH_FEED_NOW
import com.grayvines.roche.ui.inbox.LABEL_RETRY_NOW
import com.grayvines.roche.ui.inbox.LABEL_SHARE_FEED_URL
import com.grayvines.roche.ui.inbox.applyFeedTextDraftSettlement
import com.grayvines.roche.ui.inbox.buildFeedContextSheetPlan
import com.grayvines.roche.ui.inbox.evaluateFeedTextEditorState
import com.grayvines.roche.ui.inbox.formatFeedContextSubtitle
import com.grayvines.roche.ui.inbox.reconcileFeedTextDraftOnPersistedChange
import com.grayvines.roche.ui.inbox.resolveInboxHeaderActionSlots
import com.grayvines.roche.ui.inbox.showsInlineErrorRetryCard
import com.grayvines.roche.ui.shell.FeedDraftSettlementKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FeedContextSheetPlanAndDraftTest {

    @Test
    fun `isViewingFeed hides View Feed Items while non-viewing shows it with unread count`() {
        val unreadFeed = sampleFeed(unreadCount = 4)
        val outsidePlan = buildFeedContextSheetPlan(feed = unreadFeed, isViewingFeed = false)
        assertEquals(FeedContextActionId.VIEW_FEED_ITEMS, outsidePlan.primaryActions.first().id)
        assertEquals("View Feed Items (4 new)", outsidePlan.primaryActions.first().label)

        val zeroUnreadPlan =
            buildFeedContextSheetPlan(feed = sampleFeed(unreadCount = 0), isViewingFeed = false)
        assertEquals("View Feed Items", zeroUnreadPlan.primaryActions.first().label)

        val viewingPlan = buildFeedContextSheetPlan(feed = unreadFeed, isViewingFeed = true)
        assertFalse(viewingPlan.primaryActions.any { it.id == FeedContextActionId.VIEW_FEED_ITEMS })
        assertEquals(FeedContextActionId.REFRESH_FEED, viewingPlan.primaryActions.first().id)
    }

    @Test
    fun `active errored feed deduplicates refresh button and reflects busy refreshing state`() {
        val healthyFeed = sampleFeed(isActive = true, lastError = null)
        val healthyIdle = buildFeedContextSheetPlan(feed = healthyFeed, isRefreshing = false)
        assertFalse(healthyFeed.showsInlineErrorRetryCard())
        assertFalse(healthyIdle.health.showRetryButton)
        val refreshAction =
            healthyIdle.primaryActions.first { it.id == FeedContextActionId.REFRESH_FEED }
        assertEquals(LABEL_REFRESH_FEED_NOW, refreshAction.label)
        assertTrue(refreshAction.enabled)
        assertFalse(refreshAction.isLoading)

        val healthyBusy = buildFeedContextSheetPlan(feed = healthyFeed, isRefreshing = true)
        val busyRefresh =
            healthyBusy.primaryActions.first { it.id == FeedContextActionId.REFRESH_FEED }
        assertEquals(LABEL_REFRESHING_FEED, busyRefresh.label)
        assertFalse(busyRefresh.enabled)
        assertTrue(busyRefresh.isLoading)
        assertEquals(FeedContextActionTone.MUTED, busyRefresh.tone)

        val erroredFeed =
            sampleFeed(isActive = true, lastError = "HTTP 502 Bad Gateway", consecutiveFailures = 2)
        assertTrue(erroredFeed.showsInlineErrorRetryCard())
        val erroredIdle = buildFeedContextSheetPlan(feed = erroredFeed, isRefreshing = false)
        assertTrue(erroredIdle.health.isVisible)
        assertTrue(erroredIdle.health.showRetryButton)
        assertEquals(LABEL_RETRY_NOW, erroredIdle.health.retryLabel)
        assertTrue(erroredIdle.health.isRetryEnabled)
        assertFalse(erroredIdle.health.isRetryLoading)
        assertFalse(erroredIdle.primaryActions.any { it.id == FeedContextActionId.REFRESH_FEED })

        val erroredBusy = buildFeedContextSheetPlan(feed = erroredFeed, isRefreshing = true)
        assertTrue(erroredBusy.health.showRetryButton)
        assertEquals(LABEL_REFRESHING_FEED, erroredBusy.health.retryLabel)
        assertFalse(erroredBusy.health.isRetryEnabled)
        assertTrue(erroredBusy.health.isRetryLoading)
        assertFalse(erroredBusy.primaryActions.any { it.id == FeedContextActionId.REFRESH_FEED })
    }

    @Test
    fun `paused feed omits refresh and retry actions and shows Resume Feed in lifecycle`() {
        val pausedErrored =
            sampleFeed(
                isActive = false,
                lastError = "Previous error",
                lastPolled = "2026-12-20T00:00:00Z",
            )
        assertFalse(pausedErrored.showsInlineErrorRetryCard())
        assertTrue(formatFeedContextSubtitle(pausedErrored).contains("PAUSED"))

        val plan = buildFeedContextSheetPlan(feed = pausedErrored, isViewingFeed = true)
        assertTrue(plan.health.isVisible)
        assertFalse(plan.health.showRetryButton)
        assertFalse(plan.primaryActions.any { it.id == FeedContextActionId.REFRESH_FEED })
        val pauseAction = plan.lifecycleActions.first { it.id == FeedContextActionId.TOGGLE_PAUSE }
        assertEquals("Resume Feed", pauseAction.label)
    }

    @Test
    fun `primary actions include Share Feed URL and YouTube backfill while cleanup stays at bottom`() {
        val summary =
            InboxBatchDismissSummary(
                dismissibleCount = 12,
                olderThan7DaysCount = 5,
                olderThan30DaysCount = 2,
            )
        val ytFeed =
            sampleFeed(
                feedType = FeedType.YOUTUBE,
                url = "https://www.youtube.com/feeds/videos.xml?channel_id=UC123",
                unreadCount = 12,
            )
        val plan =
            buildFeedContextSheetPlan(
                feed = ytFeed,
                batchDismissSummary = summary,
                isViewingFeed = false,
                isBackfilling = true,
                hasMoreBackfill = true,
                isBackfillEnabled = false,
            )

        assertEquals(
            listOf(
                FeedContextActionId.VIEW_FEED_ITEMS,
                FeedContextActionId.REFRESH_FEED,
                FeedContextActionId.YOUTUBE_BACKFILL,
                FeedContextActionId.MANAGE_LINKED_FEEDS,
                FeedContextActionId.SHARE_FEED_URL,
                FeedContextActionId.OPEN_EXTERNAL,
            ),
            plan.primaryActions.map { it.id },
        )
        val shareAction = plan.primaryActions.first { it.id == FeedContextActionId.SHARE_FEED_URL }
        assertEquals(LABEL_SHARE_FEED_URL, shareAction.label)
        val ytBackfill = plan.primaryActions.first { it.id == FeedContextActionId.YOUTUBE_BACKFILL }
        assertEquals("Loading Older Videos…", ytBackfill.label)
        assertTrue(ytBackfill.isLoading)
        assertFalse(ytBackfill.enabled)

        // Batch dismisses and Pause/Unsubscribe are grouped together at the bottom — never at top!
        assertFalse(
            plan.primaryActions.any {
                it.id in
                    setOf(
                        FeedContextActionId.DISMISS_OLDER_7D,
                        FeedContextActionId.DISMISS_OLDER_30D,
                        FeedContextActionId.DISMISS_ALL_NEW,
                        FeedContextActionId.TOGGLE_PAUSE,
                        FeedContextActionId.UNSUBSCRIBE,
                    )
            }
        )
        assertEquals(
            listOf(
                FeedContextActionId.DISMISS_OLDER_7D,
                FeedContextActionId.DISMISS_OLDER_30D,
                FeedContextActionId.DISMISS_ALL_NEW,
            ),
            plan.batchDismissActions.map { it.id },
        )
        assertEquals(
            listOf(FeedContextActionId.TOGGLE_PAUSE, FeedContextActionId.UNSUBSCRIBE),
            plan.lifecycleActions.map { it.id },
        )
        assertEquals(FeedContextActionTone.DESTRUCTIVE, plan.lifecycleActions.last().tone)
        assertEquals("Unsubscribe from Feed", plan.lifecycleActions.last().label)
    }

    @Test
    fun `SAVED, blank, localpdf, roche, and ftp feeds with null siteUrl omit Share and Open External`() {
        val nonExternalFeeds =
            listOf(
                sampleFeed(
                    id = "saved",
                    feedType = FeedType.SAVED,
                    url = "https://saved.example.com/list",
                    siteUrl = null,
                    unreadCount = 0,
                ),
                sampleFeed(
                    id = "blank",
                    feedType = FeedType.RSS,
                    url = "   ",
                    siteUrl = null,
                    unreadCount = 0,
                ),
                sampleFeed(
                    id = "pdf",
                    feedType = FeedType.RSS,
                    url = "localpdf://doc-1",
                    siteUrl = null,
                    unreadCount = 0,
                ),
                sampleFeed(
                    id = "roche",
                    feedType = FeedType.RSS,
                    url = "roche://local/feed",
                    siteUrl = null,
                    unreadCount = 0,
                ),
                sampleFeed(
                    id = "ftp",
                    feedType = FeedType.RSS,
                    url = "ftp://files.example.com/feed.xml",
                    siteUrl = null,
                    unreadCount = 0,
                ),
            )
        nonExternalFeeds.forEach { feed ->
            val plan = buildFeedContextSheetPlan(feed = feed, isViewingFeed = true)
            assertFalse(
                plan.primaryActions.any { it.id == FeedContextActionId.SHARE_FEED_URL },
                "Expected SHARE_FEED_URL omitted for ${feed.id}",
            )
            assertFalse(
                plan.primaryActions.any { it.id == FeedContextActionId.OPEN_EXTERNAL },
                "Expected OPEN_EXTERNAL omitted for ${feed.id}",
            )
        }

        val savedPlan =
            buildFeedContextSheetPlan(feed = nonExternalFeeds.first(), isViewingFeed = true)
        assertTrue(savedPlan.batchDismissActions.isEmpty())
        assertFalse(
            savedPlan.primaryActions.any { it.id == FeedContextActionId.MANAGE_LINKED_FEEDS }
        )
        assertEquals(
            listOf(FeedContextActionId.TOGGLE_PAUSE, FeedContextActionId.UNSUBSCRIBE),
            savedPlan.lifecycleActions.map { it.id },
        )
    }

    @Test
    fun `draft settlement clears submittedDraft on failure so background sync preserves user draft, and resets on unchanged`() {
        val persistedOld = "https://old.example.com/rss.xml"
        val invalidDraft = "http://127.0.0.1/feed"

        // 1. User submits invalid URL -> validation fails -> FAILED settlement clears
        // submittedDraft while keeping the user's draft dirty.
        val settledFailure =
            applyFeedTextDraftSettlement(
                persistedValue = persistedOld,
                currentDraft = invalidDraft,
                submittedDraft = invalidDraft,
                settlementKind = FeedDraftSettlementKind.FAILED,
            )
        assertEquals(persistedOld, settledFailure.syncedValue)
        assertEquals(invalidDraft, settledFailure.draftValue)
        assertNull(settledFailure.submittedDraft)
        val failedEditorState = evaluateFeedTextEditorState(settledFailure.draftValue, persistedOld)
        assertTrue(failedEditorState.canSave)
        assertTrue(failedEditorState.hasUnsavedChanges)

        // Background sync then updates feed.url before the user edits -> user's draft MUST survive.
        val afterSyncWhileDirty =
            reconcileFeedTextDraftOnPersistedChange(
                persistedValue = "https://synced.example.com/rss.xml",
                previousSyncedValue = settledFailure.syncedValue,
                currentDraft = settledFailure.draftValue,
                submittedDraft = settledFailure.submittedDraft,
            )
        assertEquals("https://synced.example.com/rss.xml", afterSyncWhileDirty.syncedValue)
        assertEquals(invalidDraft, afterSyncWhileDirty.draftValue)

        // 2. Canonical-equivalent unchanged save -> UNCHANGED settlement resets draft to persisted
        // value and clears dirty state.
        val canonicalEquivDraft = "synced.example.com/rss.xml"
        val settledUnchanged =
            applyFeedTextDraftSettlement(
                persistedValue = "https://synced.example.com/rss.xml",
                currentDraft = canonicalEquivDraft,
                submittedDraft = canonicalEquivDraft,
                settlementKind = FeedDraftSettlementKind.UNCHANGED,
            )
        assertEquals("https://synced.example.com/rss.xml", settledUnchanged.draftValue)
        assertNull(settledUnchanged.submittedDraft)
        val cleanState =
            evaluateFeedTextEditorState(
                settledUnchanged.draftValue,
                "https://synced.example.com/rss.xml",
            )
        assertFalse(cleanState.canSave)
        assertFalse(cleanState.hasUnsavedChanges)

        // If user already started typing something else before UNCHANGED arrives, keep new typing.
        val preservedNewTyping =
            applyFeedTextDraftSettlement(
                persistedValue = "https://synced.example.com/rss.xml",
                currentDraft = "https://newer-typing.example.com/rss.xml",
                submittedDraft = canonicalEquivDraft,
                settlementKind = FeedDraftSettlementKind.UNCHANGED,
            )
        assertEquals("https://newer-typing.example.com/rss.xml", preservedNewTyping.draftValue)
        assertNull(preservedNewTyping.submittedDraft)

        // 3. Successful canonicalized URL persistence syncs draft cleanly to canonical persisted.
        val bareDraft = "newsite.example.com/atom.xml"
        val canonicalPersisted = "https://newsite.example.com/atom.xml"
        val afterCanonicalSave =
            reconcileFeedTextDraftOnPersistedChange(
                persistedValue = canonicalPersisted,
                previousSyncedValue = persistedOld,
                currentDraft = bareDraft,
                submittedDraft = bareDraft,
            )
        assertEquals(canonicalPersisted, afterCanonicalSave.syncedValue)
        assertEquals(canonicalPersisted, afterCanonicalSave.draftValue)
        assertNull(afterCanonicalSave.submittedDraft)
        val savedEditorState =
            evaluateFeedTextEditorState(afterCanonicalSave.draftValue, canonicalPersisted)
        assertFalse(savedEditorState.canSave)
        assertFalse(savedEditorState.hasUnsavedChanges)

        // 4. Blank draft cannot save while still marking unsaved changes.
        val blankTitleState = evaluateFeedTextEditorState("   ", "Original Title")
        assertFalse(blankTitleState.canSave)
        assertTrue(blankTitleState.hasUnsavedChanges)
    }

    @Test
    fun `resolveInboxHeaderActionSlots never flashes unscoped OVERFLOW_MENU while scoped feed is unhydrated`() {
        assertEquals(
            listOf(InboxHeaderActionSlot.TAG_FILTER),
            resolveInboxHeaderActionSlots(
                hasTags = true,
                hasScopedFeedSettings = false,
                unarchivedCount = 10,
                keepOverflowMounted = true,
                isFeedScoped = true,
            ),
        )
        assertEquals(
            emptyList<InboxHeaderActionSlot>(),
            resolveInboxHeaderActionSlots(
                hasTags = false,
                hasScopedFeedSettings = false,
                unarchivedCount = 5,
                keepOverflowMounted = true,
                isFeedScoped = true,
            ),
        )
        assertEquals(
            listOf(InboxHeaderActionSlot.TAG_FILTER, InboxHeaderActionSlot.FEED_SETTINGS),
            resolveInboxHeaderActionSlots(
                hasTags = true,
                hasScopedFeedSettings = true,
                unarchivedCount = 0,
                isFeedScoped = true,
            ),
        )
        assertEquals(
            listOf(InboxHeaderActionSlot.TAG_FILTER, InboxHeaderActionSlot.OVERFLOW_MENU),
            resolveInboxHeaderActionSlots(
                hasTags = true,
                hasScopedFeedSettings = false,
                unarchivedCount = 3,
                isFeedScoped = false,
            ),
        )
    }

    private fun sampleFeed(
        id: String = "feed-1",
        title: String = "Systems Blog",
        url: String = "https://systems.example.com/rss.xml",
        siteUrl: String? = "https://systems.example.com",
        feedType: FeedType = FeedType.RSS,
        unreadCount: Int = 3,
        isActive: Boolean = true,
        lastPolled: String? = null,
        lastError: String? = null,
        consecutiveFailures: Int = 0,
    ): FeedItem =
        FeedItem(
            id = id,
            title = title,
            url = url,
            siteUrl = siteUrl,
            feedType = feedType,
            unreadCount = unreadCount,
            lastPolled = lastPolled,
            lastError = lastError,
            consecutiveFailures = consecutiveFailures,
            isActive = isActive,
        )
}
