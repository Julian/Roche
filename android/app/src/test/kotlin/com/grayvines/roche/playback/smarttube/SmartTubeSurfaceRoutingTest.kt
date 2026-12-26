package com.grayvines.roche.playback.smarttube

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.settings.AesGcmSecretKeyTokenCipher
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.ReaderLinkedSource
import com.grayvines.roche.ui.boards.buildBoardStoryContextLinkActions
import com.grayvines.roche.ui.boards.openBoardStoryItem
import com.grayvines.roche.ui.boards.toSmartTubeVideoRequest
import com.grayvines.roche.ui.catalog.CatalogEntryContextState
import com.grayvines.roche.ui.catalog.buildPrimaryContextActions
import com.grayvines.roche.ui.components.resolveCatalogEntryOpenAction
import com.grayvines.roche.ui.player.CastFeatureController
import com.grayvines.roche.ui.player.resolveSmartTubeStatusText
import com.grayvines.roche.ui.reader.handleRichHtmlLinkClick
import com.grayvines.roche.ui.reader.openLinkedSourceUrl
import com.grayvines.roche.ui.search.openSearchCatalogMatch
import com.grayvines.roche.ui.search.openSearchDiaryMatch
import com.grayvines.roche.ui.shell.MainAction
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SmartTubeSurfaceRoutingTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `openBoardStoryItem marks non-feed YouTube stories seen and prefers linkedFeedTitle`() {
        val nonFeedStory =
            sampleBoardStory(
                externalId = "hn-nonfeed",
                linkedEntryId = null,
                linkedFeedId = null,
                linkedFeedTitle = null,
                seenAt = null,
            )
        val seenFeedStory =
            sampleBoardStory(
                externalId = "hn-seen",
                linkedEntryId = "entry-1",
                linkedFeedId = "feed-1",
                linkedFeedTitle = "Systems YT Channel",
                seenAt = "2026-06-02T00:00:00Z",
            )
        val actions = mutableListOf<MainAction>()
        val casts = mutableListOf<SmartTubeVideoRequest>()

        openBoardStoryItem(
            boardId = "board-1",
            item = nonFeedStory,
            onAction = actions::add,
            isSmartTubeConnected = true,
            onOpenVideo = casts::add,
        )
        assertEquals(listOf(MainAction.MarkBoardItemSeen("board-1", "hn-nonfeed")), actions)
        assertEquals(1, casts.size)

        actions.clear()
        casts.clear()
        openBoardStoryItem(
            boardId = "board-1",
            item = seenFeedStory,
            onAction = actions::add,
            isSmartTubeConnected = true,
            onOpenVideo = casts::add,
        )
        assertTrue(actions.isEmpty())
        assertEquals("Systems YT Channel", seenFeedStory.toSmartTubeVideoRequest().channel)
    }

    @Test
    fun `buildBoardStoryContextLinkActions marks unseen seen on Cast and hides Details inside BoardReader`() {
        val story = sampleBoardStory(externalId = "hn-ctx", seenAt = null)
        val actions = mutableListOf<MainAction>()
        val casts = mutableListOf<SmartTubeVideoRequest>()

        val listActions =
            buildBoardStoryContextLinkActions(
                item = story,
                isSmartTubeConnected = true,
                isViewingInBoardReader = false,
                accentBlue = Color.Blue,
                onAction = actions::add,
                onOpenVideo = casts::add,
                onShareLink = { _, _ -> },
                onOpenExternalUrl = {},
            )
        assertTrue(listActions.any { it.label == "Details & Discussion" })
        listActions.first { it.label == "Cast to TV" }.onClick()
        assertTrue(MainAction.MarkBoardItemSeen("board-1", "hn-ctx") in actions)
        assertEquals(1, casts.size)

        val readerActions =
            buildBoardStoryContextLinkActions(
                item = story,
                isSmartTubeConnected = true,
                isViewingInBoardReader = true,
                accentBlue = Color.Blue,
                onAction = {},
                onOpenVideo = {},
                onShareLink = { _, _ -> },
                onOpenExternalUrl = {},
            )
        assertFalse(readerActions.any { it.label == "Details & Discussion" })
    }

    @Test
    fun `CatalogEntryContextSheet puts Cast and Queue in primary actions and skips channels`() {
        val videoEntry = sampleCatalogEntry(id = "vid-1", kind = EntryKind.VIDEO)
        val readable = sampleInboxEntry(id = "vid-1", readProgress = 0.4, duration = "10:00")
        val casts = mutableListOf<SmartTubeVideoRequest>()
        val readableActions =
            buildPrimaryContextActions(
                presentation =
                    sampleContextState(entry = videoEntry, isReadable = true, readable = readable),
                accentBlue = Color.Blue,
                onAction = {},
                isSmartTubeConnected = true,
                onOpenVideo = casts::add,
            )
        assertEquals("Cast to TV", readableActions.first().label)
        readableActions.first().onClick()
        assertEquals("vid-1", casts.single().entryId)
        assertEquals(0.4, casts.single().readProgress, 0.001)
        assertEquals(600L, casts.single().durationSeconds)

        casts.clear()
        val nonReadableActions =
            buildPrimaryContextActions(
                presentation =
                    sampleContextState(entry = videoEntry, isReadable = false, readable = null),
                accentBlue = Color.Blue,
                onAction = {},
                isSmartTubeConnected = true,
                onOpenVideo = casts::add,
            )
        nonReadableActions.first { it.label == "Cast to TV" }.onClick()
        assertNull(casts.single().entryId)

        val channelEntry = sampleCatalogEntry(id = "ch-1", kind = EntryKind.CHANNEL)
        val channelActions =
            buildPrimaryContextActions(
                presentation =
                    sampleContextState(entry = channelEntry, isReadable = false, readable = null),
                accentBlue = Color.Blue,
                onAction = {},
                isSmartTubeConnected = true,
                onOpenVideo = {},
            )
        assertFalse(channelActions.any { it.label == "Cast to TV" })
    }

    @Test
    fun `openLinkedSourceUrl forwards groupProgress and dismisses sheet`() {
        val ytSource =
            ReaderLinkedSource(
                entryId = "yt-linked",
                feedId = "feed-yt",
                feedTitle = "Linked YT",
                feedType = FeedType.YOUTUBE,
                entryKind = EntryKind.VIDEO,
                contentType = ContentType.VIDEO,
                title = "Episode Video",
                url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                duration = "20:00",
                isCurrent = false,
                linkOrigin = null,
            )
        val casts = mutableListOf<SmartTubeVideoRequest>()
        var dismissed = false
        openLinkedSourceUrl(
            source = ytSource,
            groupProgress = 0.35,
            onOpenVideo = casts::add,
            onOpenExternalUrl = {},
            onBeforeOpen = { dismissed = true },
        )
        assertTrue(dismissed)
        assertEquals("yt-linked", casts.single().entryId)
        assertEquals(0.35, casts.single().readProgress, 0.001)
        assertEquals(1200L, casts.single().durationSeconds)
    }

    @Test
    fun `prose links search matches and non-video YouTube catalog items route to TV when connected`() {
        val casts = mutableListOf<SmartTubeVideoRequest>()
        val externalUrls = mutableListOf<String>()
        val actions = mutableListOf<MainAction>()

        handleRichHtmlLinkClick(
            link = LinkAnnotation.Url("https://youtu.be/dQw4w9WgXcQ"),
            baseUrl = "https://example.com",
            isSmartTubeConnected = true,
            onOpenVideo = casts::add,
            onOpenUrl = externalUrls::add,
            onJumpToAnchor = null,
            fallbackOpenUri = externalUrls::add,
        )
        assertEquals(1, casts.size)
        assertTrue(externalUrls.isEmpty())

        openSearchCatalogMatch(
            entry = sampleCatalogEntry(id = "s-vid", kind = EntryKind.VIDEO),
            readableEntryIds = setOf("s-vid"),
            subscribedFeedIds = emptySet(),
            isSmartTubeConnected = true,
            onOpenVideo = casts::add,
            onAction = actions::add,
        )
        assertEquals(2, casts.size)
        assertEquals("s-vid", casts.last().entryId)

        openSearchDiaryMatch(
            log =
                DiaryEntryItem(
                    id = "log-1",
                    entryId = "d-vid",
                    title = "Diary Talk",
                    kind = EntryKind.VIDEO,
                    creators = listOf("Speaker"),
                    releaseYear = null,
                    ts = "2026-06-01T00:00:00Z",
                    monthKey = "2026-06",
                    dateLabel = "Jun 1",
                    status = ConsumptionStatus.CONSUMED,
                    notes = null,
                    tier = null,
                    url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                ),
            readableEntryIds = emptySet(),
            subscribedFeedIds = emptySet(),
            isSmartTubeConnected = true,
            onOpenVideo = casts::add,
            onAction = actions::add,
        )
        assertEquals(3, casts.size)
        assertNull(casts.last().entryId)

        resolveCatalogEntryOpenAction(
                entryId = "art-yt",
                externalUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                readableIds = emptySet(),
                onOpenReader = {},
                onOpenExternalUrl = externalUrls::add,
                entryKind = EntryKind.ARTICLE,
                onOpenVideo = casts::add,
            )!!
            .invoke()
        assertEquals(4, casts.size)
        assertEquals("Connected · Offline", resolveSmartTubeStatusText(true, false))
    }

    @Test
    fun `CastFeatureController leaves audio playing on failed cast and hydrates queued non-reader entryId`() =
        runTest {
            val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val ctrlScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
            val bindBody = AtomicReference("""[[0,["c","SID_1","",8]],[1,["S","GS_1"]]]""")
            val cmdBody = AtomicReference("""[[2,["loungeScreenDisconnected",{}]]]""")
            val stController =
                createConnectedSmartTubeController(dataStoreScope, ctrlScope, bindBody, cmdBody)
            try {
                var paused = false
                val messages = mutableListOf<String>()
                val feature =
                    CastFeatureController(
                        castSessionManager = null,
                        smartTubeController = stController,
                        showStatusMessage = messages::add,
                        onCloseContextSheet = {},
                        onPauseLocalAudio = { paused = true },
                        hydrateVideoRequest = { req ->
                            req.copy(entryId = null, channel = "Hydrated")
                        },
                    )
                feature.execute(
                    MainAction.OpenVideo(
                        entryId = "cat-only",
                        url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                        title = "Talk",
                    )
                )
                assertFalse(paused)
                assertTrue(messages.any { it.contains("offline", ignoreCase = true) })

                cmdBody.set("")
                feature.execute(
                    MainAction.QueueVideoOnSmartTube(
                        url = "https://www.youtube.com/watch?v=ccccccccccc",
                        title = "Queued Catalog",
                        entryId = "cat-only",
                    )
                )
                assertTrue(messages.contains("Queued on TV"))
                stController.castVideo(
                    SmartTubeVideoRequest(
                        url = "https://www.youtube.com/watch?v=aaaaaaaaaaa",
                        title = "A",
                    )
                )
                bindBody.set(
                    """[[0,["c","SID_2","",8]],[1,["S","GS_2"]],[2,["nowPlaying",{"videoId":"ccccccccccc","currentTime":"50.0","duration":"200.0","state":"1"}]]]"""
                )
                stController.pollOnce()
                assertEquals("ccccccccccc", stController.state.value.playback.videoId)
                assertNull(stController.state.value.playback.entryId)
                assertEquals("Hydrated", stController.state.value.playback.channel)
            } finally {
                ctrlScope.cancel()
                dataStoreScope.cancel()
            }
        }

    private suspend fun createConnectedSmartTubeController(
        dataStoreScope: CoroutineScope,
        ctrlScope: CoroutineScope,
        bindBody: AtomicReference<String>,
        cmdBody: AtomicReference<String>,
    ): SmartTubeController {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store =
            SmartTubeDevicesStore(
                PreferenceDataStoreFactory.create(scope = dataStoreScope) {
                    File(tempDir, "cast_feature.preferences_pb")
                },
                AesGcmSecretKeyTokenCipher(key),
            )
        val controller =
            SmartTubeController(
                store = store,
                client =
                    SmartTubeLoungeClient(
                        HttpTransport { req ->
                            val chunk = if (req.body == "count=0") bindBody.get() else cmdBody.get()
                            HttpResponse(
                                200,
                                if (chunk.isEmpty()) "" else "${chunk.length}\n$chunk",
                            )
                        },
                        clockMs = { 10_000L },
                    ),
                scope = ctrlScope,
                onSaveVideoProgress = { _, _ -> },
            )
        val dev = PairedSmartTubeDevice("st-1", "TV", "scr-1", "tok", 9_000_000_000_000L)
        store.upsertDevice(dev)
        controller.state.first { it.devices.any { d -> d.id == dev.id } }
        controller.connect(dev.id)
        return controller
    }

    private fun sampleBoardStory(
        externalId: String,
        linkedEntryId: String? = "entry-1",
        linkedFeedId: String? = "feed-1",
        linkedFeedTitle: String? = "Systems Channel",
        seenAt: String? = null,
    ): BoardItemView =
        BoardItemView(
            boardId = "board-1",
            externalId = externalId,
            rank = 1,
            title = "Systems Talk",
            url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            discussionUrl = "https://news.ycombinator.com/item?id=101",
            author = "hn_user",
            domain = "youtube.com",
            publishedAt = "2026-06-01T00:00:00Z",
            score = 120,
            commentCount = 45,
            summary = null,
            selfTextHtml = null,
            linkedEntryId = linkedEntryId,
            linkedFeedId = linkedFeedId,
            linkedFeedTitle = linkedFeedTitle,
            seenAt = seenAt,
        )

    private fun sampleCatalogEntry(id: String, kind: EntryKind): CatalogEntryItem =
        CatalogEntryItem(
            id = id,
            kind = kind,
            title = "Catalog Video",
            creators = listOf("Creator"),
            url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            publishedAt = null,
            releaseYear = null,
            summary = null,
            thumbnailUrl = null,
            identifiers = emptyList(),
        )

    private fun sampleInboxEntry(id: String, readProgress: Double, duration: String): InboxEntry =
        InboxEntry(
            id = id,
            feedId = "feed-1",
            feedTitle = "Channel Name",
            title = "Catalog Video",
            url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            author = "Host",
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = ContentType.VIDEO,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-06-01T00:00:00Z",
            createdAt = "2026-06-01T00:00:00Z",
            readProgress = readProgress,
            thumbnailMediaId = null,
            duration = duration,
            tags = emptyList(),
            entryKind = EntryKind.VIDEO,
        )

    private fun sampleContextState(
        entry: CatalogEntryItem,
        isReadable: Boolean,
        readable: InboxEntry?,
    ): CatalogEntryContextState =
        CatalogEntryContextState(
            entry = entry,
            sourceCollectionId = null,
            sourceCollectionTitle = null,
            canModifySourceList = false,
            canRankInSourceList = false,
            rank = null,
            tier = null,
            isReadable = isReadable,
            readableEntry = readable,
            isSubscribedFeed = false,
            isStarred = false,
            isInWantQueue = false,
            isEnriching = false,
            canRefreshMetadata = false,
            wikiUrl = null,
            memberCollectionIds = emptySet(),
            moveTargetLists = emptyList(),
            addTargetLists = emptyList(),
        )
}
