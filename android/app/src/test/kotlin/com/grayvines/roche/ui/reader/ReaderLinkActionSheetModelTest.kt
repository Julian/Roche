package com.grayvines.roche.ui.reader

import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import com.grayvines.roche.core.FoundInSource
import com.grayvines.roche.data.UrlLibraryMatch
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.ReaderLinkedSource
import com.grayvines.roche.model.ReaderRebroadcastBundle
import com.grayvines.roche.model.ReaderRebroadcastEdition
import com.grayvines.roche.model.ReaderSimulcastBundle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReaderLinkActionSheetModelTest {
    private val sampleOrigin =
        ReaderLinkOrigin(
            entryId = "origin-1",
            title = "Why Software Takes So Long",
            url = "https://example.com/origin",
            sourceName = "Dan Luu",
        )

    @Test
    fun `not in library article video smarttube and subscribable feed or homepage`() {
        val article =
            resolveReaderLinkActionSheetPresentation(
                tappedLink =
                    TappedReaderLink(
                        url = "https://example.org/posts/deep-dive",
                        anchorText = "this deep dive",
                    ),
                origin = sampleOrigin,
                lookupResult = null,
                isSmartTubeConnected = false,
            )
        assertEquals(ReaderLinkTargetState.NOT_IN_LIBRARY, article.targetState)
        assertEquals("this deep dive", article.displayAnchorText)
        assertNull(article.statusBadge)
        assertEquals(listOf(ReaderLinkActionId.ADD_TO_QUEUE), article.primaryActions.map { it.id })
        assertEquals("Add to Queue", article.primaryActions.first().label)
        assertEquals(
            listOf(
                ReaderLinkActionId.OPEN_IN_BROWSER,
                ReaderLinkActionId.COPY_LINK,
                ReaderLinkActionId.SHARE_LINK,
            ),
            article.secondaryActions.map { it.id },
        )

        // Bare homepage offers Subscribe as Feed…
        val homepage =
            resolveReaderLinkActionSheetPresentation(
                tappedLink = TappedReaderLink("https://danluu.com/", "https://danluu.com/"),
                origin = sampleOrigin,
                lookupResult = null,
                isSmartTubeConnected = false,
            )
        assertNull(homepage.displayAnchorText)
        assertTrue(homepage.secondaryActions.any { it.id == ReaderLinkActionId.SUBSCRIBE_FEED })

        // RSS feed URL and YouTube channel URL offer Subscribe as Feed…
        assertTrue(isSubscribableFeedOrHomepageUrl("https://blog.example.com/feed.xml"))
        assertTrue(isSubscribableFeedOrHomepageUrl("https://www.youtube.com/@3blue1brown"))
        assertFalse(isSubscribableFeedOrHomepageUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))

        // YouTube video + SmartTube connected -> Add to Video Queue + Cast + Queue on TV.
        val ytVideo =
            resolveReaderLinkActionSheetPresentation(
                tappedLink =
                    TappedReaderLink(
                        url = "https://youtu.be/dQw4w9WgXcQ",
                        anchorText = "Watch keynote",
                    ),
                origin = sampleOrigin,
                lookupResult = null,
                isSmartTubeConnected = true,
            )
        assertTrue(ytVideo.isVideoUrl)
        assertEquals(
            listOf(
                ReaderLinkActionId.ADD_TO_QUEUE,
                ReaderLinkActionId.CAST_TO_TV,
                ReaderLinkActionId.QUEUE_ON_TV,
            ),
            ytVideo.primaryActions.map { it.id },
        )
        assertEquals("Add to Video Queue", ytVideo.primaryActions.first().label)
    }

    @Test
    fun `already in queue shows Note Found In only when source not yet recorded`() {
        val baseMatch =
            UrlLibraryMatch(
                entryId = "queued-1",
                title = "Queued Paper",
                feedTitle = "arXiv",
                entryKind = EntryKind.PAPER,
                contentType = ContentType.PDF,
                inQueue = true,
                isFinished = false,
                isDismissed = false,
                inInbox = false,
                isStarred = false,
                foundIn = emptyList(),
            )
        val withoutSource =
            resolveReaderLinkActionSheetPresentation(
                tappedLink = TappedReaderLink("https://arxiv.org/abs/2301.07041"),
                origin = sampleOrigin,
                lookupResult = baseMatch,
                isSmartTubeConnected = false,
            )
        assertEquals(ReaderLinkTargetState.ALREADY_IN_QUEUE, withoutSource.targetState)
        assertEquals("In Queue", withoutSource.statusBadge?.label)
        assertEquals(
            listOf(
                ReaderLinkActionId.OPEN_IN_READER,
                ReaderLinkActionId.NOTE_FOUND_IN,
                ReaderLinkActionId.REMOVE_FROM_QUEUE,
            ),
            withoutSource.primaryActions.map { it.id },
        )

        val withSource =
            resolveReaderLinkActionSheetPresentation(
                tappedLink = TappedReaderLink("https://arxiv.org/abs/2301.07041"),
                origin = sampleOrigin,
                lookupResult =
                    baseMatch.copy(
                        foundIn =
                            listOf(
                                FoundInSource(
                                    entryId = "origin-1",
                                    title = "Why Software Takes So Long",
                                    url = "https://example.com/origin",
                                )
                            )
                    ),
                isSmartTubeConnected = false,
            )
        assertEquals(
            listOf(
                ReaderLinkActionId.OPEN_IN_READER,
                ReaderLinkActionId.REMOVE_FROM_QUEUE,
            ),
            withSource.primaryActions.map { it.id },
        )
    }

    @Test
    fun `in inbox dismissed and finished resolve expected badges and actions`() {
        val inboxMatch =
            UrlLibraryMatch(
                entryId = "inbox-1",
                title = "Inbox Post",
                feedTitle = "Tech Feed",
                entryKind = EntryKind.ARTICLE,
                contentType = ContentType.ARTICLE,
                inQueue = false,
                isFinished = false,
                isDismissed = false,
                inInbox = true,
                isStarred = false,
            )
        val inboxPres =
            resolveReaderLinkActionSheetPresentation(
                tappedLink = TappedReaderLink("https://tech.example.com/post"),
                origin = sampleOrigin,
                lookupResult = inboxMatch,
                isSmartTubeConnected = false,
            )
        assertEquals(ReaderLinkTargetState.IN_INBOX, inboxPres.targetState)
        assertEquals("In Inbox", inboxPres.statusBadge?.label)
        assertEquals(
            listOf(ReaderLinkActionId.ADD_EXISTING_TO_QUEUE, ReaderLinkActionId.OPEN_IN_READER),
            inboxPres.primaryActions.map { it.id },
        )

        val dismissedPres =
            resolveReaderLinkActionSheetPresentation(
                tappedLink = TappedReaderLink("https://tech.example.com/post"),
                origin = sampleOrigin,
                lookupResult = inboxMatch.copy(inInbox = false, isDismissed = true),
                isSmartTubeConnected = false,
            )
        assertEquals(ReaderLinkTargetState.DISMISSED, dismissedPres.targetState)
        assertEquals("Dismissed", dismissedPres.statusBadge?.label)
        assertEquals(
            listOf(ReaderLinkActionId.ADD_EXISTING_TO_QUEUE, ReaderLinkActionId.OPEN_IN_READER),
            dismissedPres.primaryActions.map { it.id },
        )

        val finishedPres =
            resolveReaderLinkActionSheetPresentation(
                tappedLink = TappedReaderLink("https://tech.example.com/post"),
                origin = sampleOrigin,
                lookupResult = inboxMatch.copy(inInbox = false, isFinished = true),
                isSmartTubeConnected = false,
            )
        assertEquals(ReaderLinkTargetState.FINISHED, finishedPres.targetState)
        assertEquals("✓ Finished", finishedPres.statusBadge?.label)
        assertEquals(
            listOf(ReaderLinkActionId.OPEN_IN_READER, ReaderLinkActionId.READD_TO_QUEUE),
            finishedPres.primaryActions.map { it.id },
        )
        assertEquals("Re-add to Queue", finishedPres.primaryActions[1].label)
    }

    @Test
    fun `self-link and non-queueable links restrict actions cleanly`() {
        val selfPres =
            resolveReaderLinkActionSheetPresentation(
                tappedLink =
                    TappedReaderLink(
                        "http://www.example.com/origin/?utm_source=rss#section",
                        "permalink",
                    ),
                origin = sampleOrigin,
                lookupResult = null,
                isSmartTubeConnected = false,
            )
        assertEquals(ReaderLinkTargetState.SELF_LINK, selfPres.targetState)
        assertEquals("Current article", selfPres.statusBadge?.label)
        assertEquals(
            listOf(
                ReaderLinkActionId.OPEN_IN_BROWSER,
                ReaderLinkActionId.COPY_LINK,
                ReaderLinkActionId.SHARE_LINK,
            ),
            selfPres.primaryActions.map { it.id },
        )
        assertTrue(selfPres.secondaryActions.isEmpty())

        val mailtoPres =
            resolveReaderLinkActionSheetPresentation(
                tappedLink = TappedReaderLink("mailto:alice@example.com", "Email Alice"),
                origin = sampleOrigin,
                lookupResult = null,
                isSmartTubeConnected = false,
            )
        assertEquals(ReaderLinkTargetState.NON_QUEUEABLE, mailtoPres.targetState)
        assertEquals("Email", mailtoPres.domainLabel)
        assertEquals(
            listOf(ReaderLinkActionId.OPEN_EXTERNALLY, ReaderLinkActionId.COPY_LINK),
            mailtoPres.primaryActions.map { it.id },
        )

        val privatePres =
            resolveReaderLinkActionSheetPresentation(
                tappedLink = TappedReaderLink("http://192.168.1.50/admin"),
                origin = sampleOrigin,
                lookupResult = null,
                isSmartTubeConnected = false,
            )
        assertEquals(ReaderLinkTargetState.NON_QUEUEABLE, privatePres.targetState)
    }

    @Test
    fun `formatFoundInQueueSummary and html link click routing work as expected`() {
        assertNull(formatFoundInQueueSummary(emptyList()))
        assertEquals(
            "↳ via Systems Paper",
            formatFoundInQueueSummary(
                listOf(FoundInSource(entryId = "1", title = "Systems Paper"))
            ),
        )
        assertEquals(
            "↳ via Systems Paper +2",
            formatFoundInQueueSummary(
                listOf(
                    FoundInSource(entryId = "1", title = "Systems Paper"),
                    FoundInSource(entryId = "2", title = "Second"),
                    FoundInSource(entryId = "3", title = "Third"),
                )
            ),
        )

        // Anchor fragment still jumps in-article even when onLinkTap is provided.
        val jumped = mutableListOf<String>()
        val tapped = mutableListOf<TappedReaderLink>()
        handleRichHtmlLinkClick(
            link = LinkAnnotation.Url("#footnote-1"),
            baseUrl = "https://example.com/post",
            onOpenUrl = {},
            onJumpToAnchor = jumped::add,
            fallbackOpenUri = {},
            onLinkTap = tapped::add,
            anchorText = "[1]",
        )
        assertEquals(listOf("footnote-1"), jumped)
        assertTrue(tapped.isEmpty())

        // Non-anchor link invokes onLinkTap with anchor text.
        handleRichHtmlLinkClick(
            link = LinkAnnotation.Url("/other"),
            baseUrl = "https://example.com/post",
            onOpenUrl = {},
            onJumpToAnchor = jumped::add,
            fallbackOpenUri = {},
            onLinkTap = tapped::add,
            anchorText = "other post",
        )
        assertEquals(listOf(TappedReaderLink("https://example.com/other", "other post")), tapped)

        // extractAnchorTextForLink distinguishes two identical URLs with different anchor text.
        val link1 = LinkAnnotation.Url("https://example.com/same")
        val link2 = LinkAnnotation.Url("https://example.com/same")
        val annotated = buildAnnotatedString {
            pushLink(link1)
            append("first label")
            pop()
            append(" and ")
            pushLink(link2)
            append("second label")
            pop()
        }
        assertEquals("first label", extractAnchorTextForLink(annotated, link1))
        assertEquals("second label", extractAnchorTextForLink(annotated, link2))
    }

    @Test
    fun `loading state omits add action and url-like feed titles are stripped`() {
        val loading =
            resolveReaderLinkActionSheetPresentation(
                tappedLink = TappedReaderLink("https://example.org/post", "Read more"),
                origin = sampleOrigin,
                lookupResult = null,
                isSmartTubeConnected = false,
                isLoading = true,
            )
        assertEquals(ReaderLinkTargetState.LOADING, loading.targetState)
        assertEquals("Checking library…", loading.statusBadge?.label)
        assertTrue(loading.primaryActions.isEmpty())
        assertTrue(loading.secondaryActions.any { it.id == ReaderLinkActionId.COPY_LINK })

        // Credentialed / URL-like feedTitle is never surfaced in presentation or origin source.
        val matchWithUrlFeed =
            UrlLibraryMatch(
                entryId = "entry-priv",
                title = "Private Post",
                feedTitle = "https://user:secret@private.example.com/rss.xml",
                entryKind = EntryKind.ARTICLE,
                contentType = ContentType.ARTICLE,
                inQueue = false,
                isFinished = false,
                isDismissed = false,
                inInbox = true,
                isStarred = false,
            )
        val pres =
            resolveReaderLinkActionSheetPresentation(
                tappedLink = TappedReaderLink("https://private.example.com/post"),
                origin =
                    ReaderLinkOrigin(
                        entryId = "origin-2",
                        title = "Origin",
                        url = "https://example.com/origin-2",
                        sourceName = "https://token:pass@feed.example.com/atom.xml",
                    ),
                lookupResult = matchWithUrlFeed,
                isSmartTubeConnected = false,
            )
        assertNull(pres.libraryFeedTitle)
        assertNull(pres.originSource?.sourceName)

        // Blank titles are filtered before computing queue provenance summary.
        assertEquals(
            "↳ via Real Title",
            formatFoundInQueueSummary(
                listOf(
                    FoundInSource(entryId = "blank", title = "   "),
                    FoundInSource(entryId = "real", title = "Real Title"),
                )
            ),
        )
    }

    @Test
    fun `copyReaderLinkAndDismiss completes clipboard write and status before dismissing`() =
        runTest {
            val events = mutableListOf<String>()
            val sheetScope = CoroutineScope(coroutineContext + Job())
            val job = sheetScope.launch {
                copyReaderLinkAndDismiss(
                    url = "https://example.com/copied",
                    setClipboard = { copiedUrl ->
                        delay(50)
                        events.add("clipboard:$copiedUrl")
                    },
                    onCopied = { events.add("status:copied") },
                    onDismiss = {
                        events.add("dismiss")
                        // Simulate Compose disposing the sheet's coroutineScope on dismiss.
                        sheetScope.cancel(CancellationException("sheet dismissed"))
                    },
                )
            }
            job.join()
            assertEquals(
                listOf("clipboard:https://example.com/copied", "status:copied", "dismiss"),
                events,
            )
        }

    @Test
    fun `simulcast siblings and rebroadcast editions resolve as SELF_LINK via origin self-group`() {
        val currentEntry =
            InboxEntry(
                id = "ep-audio",
                feedId = "pod-feed",
                feedTitle = "Systems Podcast",
                title = "Episode 42",
                url = "https://pod.example.com/ep-42",
                author = null,
                summary = null,
                contentText = null,
                contentHtml = null,
                contentType = ContentType.AUDIO,
                status = ItemStatus.UNREAD,
                isFavorite = false,
                isCachedOffline = false,
                publishedAt = "2026-05-01T00:00:00Z",
                createdAt = "2026-05-01T00:00:00Z",
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = "45:00",
                tags = emptyList(),
                entryKind = EntryKind.PODCAST_EPISODE,
            )
        val simulcastBundle =
            ReaderSimulcastBundle(
                entryId = "ep-audio",
                linkedSources =
                    listOf(
                        ReaderLinkedSource(
                            entryId = "ep-audio",
                            feedId = "pod-feed",
                            feedTitle = "Systems Podcast",
                            feedType = null,
                            url = "https://pod.example.com/ep-42",
                            title = "Episode 42",
                            entryKind = EntryKind.PODCAST_EPISODE,
                            contentType = ContentType.AUDIO,
                            duration = "45:00",
                            isCurrent = true,
                            linkOrigin = null,
                        ),
                        ReaderLinkedSource(
                            entryId = "ep-video",
                            feedId = "yt-feed",
                            feedTitle = "Systems YouTube",
                            feedType = null,
                            url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                            title = "Episode 42 (Video)",
                            entryKind = EntryKind.VIDEO,
                            contentType = ContentType.VIDEO,
                            duration = "45:00",
                            isCurrent = false,
                            linkOrigin = null,
                        ),
                    ),
                richerProseBaseUrl = "localpdf://local-only-doc",
            )
        val rebroadcastBundle =
            ReaderRebroadcastBundle(
                requestedEntryId = "ep-audio-orig",
                resolvedEntryId = "ep-audio",
                redirectedToLatest = true,
                originalPublishedAt = "2025-05-01T00:00:00Z",
                editions =
                    listOf(
                        ReaderRebroadcastEdition(
                            entryId = "ep-audio-orig",
                            title = "Episode 42 (Original)",
                            publishedAt = "2025-05-01T00:00:00Z",
                            duration = "45:00",
                            isCurrent = false,
                            isLatest = false,
                            isConsumed = false,
                            hasUpdates = false,
                        ),
                        ReaderRebroadcastEdition(
                            entryId = "ep-audio",
                            title = "Episode 42",
                            publishedAt = "2026-05-01T00:00:00Z",
                            duration = "45:00",
                            isCurrent = true,
                            isLatest = true,
                            isConsumed = false,
                            hasUpdates = false,
                        ),
                    ),
            )

        val origin = buildReaderLinkOrigin(currentEntry, simulcastBundle, rebroadcastBundle)
        assertTrue(origin.selfEntryIds.containsAll(listOf("ep-audio", "ep-video", "ep-audio-orig")))
        assertTrue(origin.selfUrls.contains("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertFalse(origin.selfUrls.any { it.startsWith("localpdf://") })

        // Tapping the simulcast YouTube counterpart URL (even via youtu.be variant while loading)
        // resolves immediately to SELF_LINK.
        val simUrlPres =
            resolveReaderLinkActionSheetPresentation(
                tappedLink = TappedReaderLink("https://youtu.be/dQw4w9WgXcQ?t=12", "Watch video"),
                origin = origin,
                lookupResult = null,
                isSmartTubeConnected = true,
                isLoading = true,
            )
        assertEquals(ReaderLinkTargetState.SELF_LINK, simUrlPres.targetState)
        assertEquals("Current article", simUrlPres.statusBadge?.label)
        assertFalse(simUrlPres.primaryActions.any { it.id == ReaderLinkActionId.ADD_TO_QUEUE })

        // Tapping a link whose library match is a rebroadcast edition in selfEntryIds resolves to
        // SELF_LINK even when its URL differs from origin.url.
        val rebroadcastMatch =
            UrlLibraryMatch(
                entryId = "ep-audio-orig",
                title = "Episode 42 (Original)",
                feedTitle = "Systems Podcast",
                entryKind = EntryKind.PODCAST_EPISODE,
                contentType = ContentType.AUDIO,
                inQueue = false,
                isFinished = false,
                isDismissed = false,
                inInbox = true,
                isStarred = false,
            )
        val rebPres =
            resolveReaderLinkActionSheetPresentation(
                tappedLink = TappedReaderLink("https://pod.example.com/archive/ep-42-orig"),
                origin = origin,
                lookupResult = rebroadcastMatch,
                isSmartTubeConnected = false,
            )
        assertEquals(ReaderLinkTargetState.SELF_LINK, rebPres.targetState)
        assertNull(rebPres.match)
    }
}
