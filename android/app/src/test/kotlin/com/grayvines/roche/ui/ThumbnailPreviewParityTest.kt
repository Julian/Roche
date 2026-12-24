package com.grayvines.roche.ui

import com.grayvines.roche.data.ManagedTestDatabase
import com.grayvines.roche.data.boards.BoardAdapterRegistry
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardPromoteAction
import com.grayvines.roche.data.boards.BoardPromoteParams
import com.grayvines.roche.data.boards.BoardReaderHtmlCache
import com.grayvines.roche.data.boards.loadBoardItemReaderContent
import com.grayvines.roche.data.boards.promoteBoardItemInTx
import com.grayvines.roche.data.catalog.MAX_EDITABLE_THUMBNAIL_URL_LEN
import com.grayvines.roche.data.catalog.UpdateCatalogEntryInput
import com.grayvines.roche.data.catalog.updateEntryInDao
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.catalog.parseOptionalEditThumbnailUrl
import com.grayvines.roche.ui.catalog.resolveEditedThumbnailPatch
import com.grayvines.roche.ui.catalog.resolveMatchedCoverUrls
import com.grayvines.roche.ui.inbox.hasThumbnailSource
import com.grayvines.roche.ui.reader.resolveSimulcastBaseThumbnail
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ThumbnailPreviewParityTest {

    @Test
    fun `parseOptionalEditThumbnailUrl matches server parity for public http https icons and length`() {
        assertNull(parseOptionalEditThumbnailUrl(""))
        assertNull(parseOptionalEditThumbnailUrl("   "))
        assertEquals(
            "https://cdn.example.com/cover.jpg",
            parseOptionalEditThumbnailUrl("  https://cdn.example.com/cover.jpg  "),
        )
        assertEquals(
            "http://cdn.example.com/cover.jpg",
            parseOptionalEditThumbnailUrl("http://cdn.example.com/cover.jpg"),
        )
        assertThrows(IllegalArgumentException::class.java) {
            parseOptionalEditThumbnailUrl("https://127.0.0.1/cover.jpg")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseOptionalEditThumbnailUrl("javascript:alert(1)")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseOptionalEditThumbnailUrl("https://cdn.example.com/logo.svg")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseOptionalEditThumbnailUrl("https://cdn.example.com/favicon.ico")
        }
        val oversized = "https://cdn.example.com/" + "a".repeat(MAX_EDITABLE_THUMBNAIL_URL_LEN)
        assertThrows(IllegalArgumentException::class.java) {
            parseOptionalEditThumbnailUrl(oversized)
        }

        // Untouched existing http:// thumbnail produces no-op patch (null, clear = false).
        assertEquals(
            null to false,
            resolveEditedThumbnailPatch(
                currentRaw = " http://legacy.example.com/cover.jpg ",
                initialRaw = "http://legacy.example.com/cover.jpg",
            ),
        )
        assertEquals(
            null to true,
            resolveEditedThumbnailPatch(
                currentRaw = "",
                initialRaw = "http://legacy.example.com/cover.jpg",
            ),
        )
    }

    @Test
    fun `updateEntryInDao preserves untouched http thumbnail and saves valid new http or https`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                dao.upsertEntry(
                    EntryEntity(
                        id = "entry-1",
                        kind = EntryKind.BOOK.wireValue,
                        title = "Dune",
                        creatorsJson = """["Frank Herbert"]""",
                        url = "https://example.com/dune",
                        thumbnailUrl = "http://legacy.example.com/old.jpg",
                        createdAt = "2026-01-01T00:00:00Z",
                        updatedAt = "2026-01-01T00:00:00Z",
                    )
                )
                dao.upsertEntryContent(
                    EntryContentEntity(
                        entryId = "entry-1",
                        contentType = ContentType.ARTICLE.wireValue,
                        thumbnailMediaId = "media-old-1",
                    )
                )

                // Editing an unrelated field preserves untouched http:// thumbnail and mediaId.
                val titleEdited =
                    updateEntryInDao(
                        dao = dao,
                        entryId = "entry-1",
                        input = UpdateCatalogEntryInput(title = "Dune (1965)"),
                    )
                assertEquals("http://legacy.example.com/old.jpg", titleEdited.thumbnailUrl)
                assertEquals("media-old-1", dao.getEntryContentById("entry-1")?.thumbnailMediaId)

                // Saving a valid public http:// cover updates thumbnailUrl and clears stale
                // mediaId.
                val httpUpdated =
                    updateEntryInDao(
                        dao = dao,
                        entryId = "entry-1",
                        input =
                            UpdateCatalogEntryInput(
                                thumbnailUrl = "http://cdn.example.com/public-http.jpg"
                            ),
                    )
                assertEquals("http://cdn.example.com/public-http.jpg", httpUpdated.thumbnailUrl)
                assertNull(dao.getEntryContentById("entry-1")?.thumbnailMediaId)

                val cleared =
                    updateEntryInDao(
                        dao = dao,
                        entryId = "entry-1",
                        input = UpdateCatalogEntryInput(clearThumbnailUrl = true),
                    )
                assertNull(cleared.thumbnailUrl)
                assertNull(dao.getEntryById("entry-1")?.thumbnailUrl)
            }
        }

    @Test
    fun `hasThumbnailSource includes podcast feed artwork and excludes RSS site icon`() {
        val podcastWithFeedArt =
            InboxEntry(
                id = "pod-1",
                feedId = "feed-pod-1",
                url = "https://podcasts.example.com/ep1",
                title = "Episode 1",
                author = null,
                summary = null,
                contentText = null,
                contentHtml = null,
                feedTitle = "Show",
                feedThumbnailUrl = "https://cdn.example.com/show.jpg",
                contentType = ContentType.AUDIO,
                entryKind = EntryKind.PODCAST_EPISODE,
                status = ItemStatus.UNREAD,
                isFavorite = false,
                isCachedOffline = false,
                publishedAt = null,
                createdAt = "2026-01-01T00:00:00Z",
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = null,
                tags = emptyList(),
            )
        assertTrue(podcastWithFeedArt.hasThumbnailSource())

        val articleWithFeedIconOnly =
            podcastWithFeedArt.copy(
                id = "art-1",
                contentType = ContentType.ARTICLE,
                entryKind = EntryKind.ARTICLE,
            )
        assertFalse(articleWithFeedIconOnly.hasThumbnailSource())

        // Non-podcast RSS audio article and invalid/insecure podcast feed art must NOT reserve
        // slot.
        val audioArticleWithFeedIcon =
            podcastWithFeedArt.copy(
                id = "aud-1",
                contentType = ContentType.AUDIO,
                entryKind = EntryKind.ARTICLE,
            )
        assertFalse(audioArticleWithFeedIcon.hasThumbnailSource())
        assertFalse(
            podcastWithFeedArt
                .copy(feedThumbnailUrl = "http://cdn.example.com/show.jpg")
                .hasThumbnailSource()
        )
        assertFalse(
            podcastWithFeedArt
                .copy(feedThumbnailUrl = "https://cdn.example.com/favicon.ico")
                .hasThumbnailSource()
        )

        // Simulcast base thumbnail skips blank and non-thumbnail URLs before podcast fallback.
        assertEquals(
            "https://cdn.example.com/show.jpg",
            resolveSimulcastBaseThumbnail(
                thumbnailUrl = "   ",
                feedThumbnailUrl = "https://cdn.example.com/show.jpg",
                entryKind = EntryKind.PODCAST_EPISODE,
                feedType = FeedType.PODCAST,
            ),
        )
        assertEquals(
            "https://cdn.example.com/show.jpg",
            resolveSimulcastBaseThumbnail(
                thumbnailUrl = "https://cdn.example.com/pixel.svg",
                feedThumbnailUrl = "https://cdn.example.com/show.jpg",
                entryKind = EntryKind.PODCAST_EPISODE,
                feedType = FeedType.PODCAST,
            ),
        )

        assertEquals(
            "https://cdn.example.com/show.jpg" to null,
            resolveMatchedCoverUrls(null, podcastWithFeedArt),
        )
        assertEquals(
            "https://cdn.example.com/custom.jpg" to "https://cdn.example.com/show.jpg",
            resolveMatchedCoverUrls("https://cdn.example.com/custom.jpg", podcastWithFeedArt),
        )
    }

    @Test
    fun `board reader and promote inherit linked video and preview thumbnails`() = runTest {
        ManagedTestDatabase().use { managed ->
            val dao = managed.database.dao()
            val board =
                BoardEntity(
                    id = "board-hn",
                    adapterType = "hacker_news",
                    sourceKey = "top",
                    sourceUrl = "https://news.ycombinator.com/",
                    sourceConfigJson = """{"section":"top"}""",
                    title = "Hacker News",
                    orderMode = "ranked",
                    pollInterval = 30,
                    isActive = true,
                    createdAt = "2026-01-01T00:00:00Z",
                    updatedAt = "2026-01-01T00:00:00Z",
                )
            dao.upsertBoard(board)

            // 1. Linked entry with existing contentHtml populates extractedThumbnailUrl
            dao.upsertEntry(
                EntryEntity(
                    id = "linked-1",
                    kind = EntryKind.ARTICLE.wireValue,
                    title = "Linked Story",
                    url = "https://example.com/linked",
                    thumbnailUrl = "https://cdn.example.com/linked-hero.jpg",
                    createdAt = "2026-01-01T00:00:00Z",
                    updatedAt = "2026-01-01T00:00:00Z",
                )
            )
            dao.upsertEntryContent(
                EntryContentEntity(
                    entryId = "linked-1",
                    contentType = ContentType.ARTICLE.wireValue,
                    contentHtml = "<p>Hello linked reader</p>",
                )
            )
            dao.upsertEntryState(
                EntryStateEntity(
                    entryId = "linked-1",
                    inboxState = "unread",
                    updatedAt = "2026-01-01T00:00:00Z",
                )
            )
            dao.insertEntryIdentifiersIgnore(
                listOf(EntryIdentifierEntity("url", "https://example.com/linked", "linked-1"))
            )
            dao.replaceBoardItemsDirect(
                boardId = board.id,
                items =
                    listOf(
                        BoardItemEntity(
                            boardId = board.id,
                            externalId = "1001",
                            rank = 1,
                            title = "Linked Story",
                            url = "https://example.com/linked",
                            discussionUrl = "https://news.ycombinator.com/item?id=1001",
                            author = "alice",
                            domain = "example.com",
                            publishedAt = "2026-01-01T00:00:00Z",
                            score = 42,
                            commentCount = 10,
                            summary = null,
                            selfTextHtml = null,
                            fetchedAt = "2026-01-01T00:00:00Z",
                        ),
                        BoardItemEntity(
                            boardId = board.id,
                            externalId = "1002",
                            rank = 2,
                            title = "YouTube Talk",
                            url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                            discussionUrl = "https://news.ycombinator.com/item?id=1002",
                            author = "bob",
                            domain = "youtube.com",
                            publishedAt = "2026-01-01T00:00:00Z",
                            score = 99,
                            commentCount = 15,
                            summary = null,
                            selfTextHtml = null,
                            fetchedAt = "2026-01-01T00:00:00Z",
                        ),
                    ),
                snapshotFetchedAt = "2026-01-01T00:00:00Z",
            )

            val fetcher = PublicWebFetcher { HttpResponse(statusCode = 404, body = "") }
            val registry = BoardAdapterRegistry.default(fetcher)
            val cache = BoardReaderHtmlCache()

            val linkedReader =
                loadBoardItemReaderContent(
                    dao = dao,
                    publicWebFetcher = fetcher,
                    adapterRegistry = registry,
                    readerCache = cache,
                    board = board,
                    externalId = "1001",
                    fallbackItem = null,
                )
            assertNotNull(linkedReader)
            assertEquals(
                "https://cdn.example.com/linked-hero.jpg",
                linkedReader!!.extractedThumbnailUrl,
            )

            // 2. Non-extractable YouTube board story populates deterministic YouTube thumbnail
            val ytReader =
                loadBoardItemReaderContent(
                    dao = dao,
                    publicWebFetcher = fetcher,
                    adapterRegistry = registry,
                    readerCache = cache,
                    board = board,
                    externalId = "1002",
                    fallbackItem = null,
                )
            assertNotNull(ytReader)
            assertEquals(
                "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg",
                ytReader!!.extractedThumbnailUrl,
            )

            // 3. Promoting a board item inherits previewThumbnailUrl fallback
            val promoteItem =
                BoardItemView(
                    boardId = board.id,
                    externalId = "1003",
                    rank = 3,
                    title = "Preview Story",
                    url = "https://example.com/preview-story",
                    discussionUrl = "https://news.ycombinator.com/item?id=1003",
                    author = "carol",
                    domain = "example.com",
                    publishedAt = "2026-01-01T00:00:00Z",
                    score = 12,
                    commentCount = 2,
                    summary = null,
                    selfTextHtml = null,
                )
            val promoted =
                dao.promoteBoardItemInTx(
                    BoardPromoteParams(
                        board = board,
                        item = promoteItem,
                        action = BoardPromoteAction.STAR,
                        previewThumbnailUrl = "https://cdn.example.com/preview-og.jpg",
                    )
                )
            assertEquals(
                "https://cdn.example.com/preview-og.jpg",
                dao.getEntryById(promoted.result.entryId)?.thumbnailUrl,
            )
        }
    }
}
