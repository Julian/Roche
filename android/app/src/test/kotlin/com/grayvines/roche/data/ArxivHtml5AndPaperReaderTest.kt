package com.grayvines.roche.data

import com.grayvines.roche.core.arxivHtmlUrl
import com.grayvines.roche.core.extractEntryFetchError
import com.grayvines.roche.core.hasFullPaperReaderHtml
import com.grayvines.roche.core.isAbstractOnlyPaperHtml
import com.grayvines.roche.data.boards.BoardAdapterRegistry
import com.grayvines.roche.data.boards.BoardReaderHtmlCache
import com.grayvines.roche.data.boards.loadBoardItemReaderContent
import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.feeds.enrichWantToReadItemOnDevice
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.media.fetchFullArticleOnDevice
import com.grayvines.roche.media.hydrateReaderArticleOrArxivOnDevice
import com.grayvines.roche.media.isFetchableFullReaderUrl
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.boards.BoardFallbackKind
import com.grayvines.roche.ui.boards.resolveBoardFallbackModel
import com.grayvines.roche.ui.reader.hasFullReadableBodyForAutoTrack
import com.grayvines.roche.ui.reader.resolveEffectiveReaderProse
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ArxivHtml5AndPaperReaderTest {
    @Test
    fun `arxivHtmlUrl and abstract-only detection classify paper HTML accurately`() {
        assertEquals(
            "https://arxiv.org/html/2612.32252",
            arxivHtmlUrl("https://arxiv.org/abs/2612.32252"),
        )
        assertEquals(
            "https://arxiv.org/html/2612.32252v1",
            arxivHtmlUrl("https://arxiv.org/pdf/2612.32252v1.pdf"),
        )
        assertTrue(isFetchableFullReaderUrl("https://arxiv.org/abs/2612.32252", "paper"))
        assertFalse(isFetchableFullReaderUrl("https://dl.acm.org/doi/10.1145/12345", "paper"))

        val abstractHtml = "<p>$SAMPLE_ABSTRACT</p>"
        assertTrue(isAbstractOnlyPaperHtml(abstractHtml, SAMPLE_ABSTRACT))
        assertFalse(
            isAbstractOnlyPaperHtml(
                "<h2>1 Introduction</h2><p>$SAMPLE_ABSTRACT</p>",
                SAMPLE_ABSTRACT,
            )
        )
    }

    @Test
    fun `BoardReaderService falls back to Paper abstract card without scraping abs when HTML5 is absent`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val board = seedArxivBoard(dao)
                val requestedUrls = mutableListOf<String>()
                val fetcher = PublicWebFetcher { req ->
                    requestedUrls += req.url
                    when (req.url) {
                        ARXIV_HTML5_URL ->
                            HttpResponse(
                                200,
                                "<html><body>HTML is not available for this paper.</body></html>",
                            )
                        ARXIV_ATOM_URL -> HttpResponse(200, SAMPLE_ARXIV_ATOM)
                        else -> HttpResponse(404, "not found")
                    }
                }
                val loaded =
                    loadBoardItemReaderContent(
                        dao = dao,
                        publicWebFetcher = fetcher,
                        adapterRegistry = BoardAdapterRegistry.default(fetcher),
                        readerCache = BoardReaderHtmlCache(),
                        board = board,
                        externalId = "9001",
                        fallbackItem = null,
                    )!!

                assertNull(loaded.contentHtml)
                assertTrue(loaded.extractionFailed)
                assertNull(loaded.fetchError)
                assertTrue(loaded.extractedSummary.orEmpty().contains("17 million lines of Lean"))
                assertTrue(requestedUrls.none { it == ARXIV_ABS_URL })

                val fallback = resolveBoardFallbackModel(loaded.item, loaded.fetchError)
                assertEquals(BoardFallbackKind.PAPER_ABSTRACT, fallback.kind)
                assertEquals("Research paper", fallback.heading)
            }
        }

    @Test
    fun `on-device reader hydration and document enrichment upgrade abstract-only arXiv stub to HTML5`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val stubRow = samplePaperRow("arxiv-stub-1", "<p>$SAMPLE_ABSTRACT</p>")
                dao.upsertItem(stubRow, markDirty = false)

                val fetcher = PublicWebFetcher { req ->
                    when (req.url) {
                        ARXIV_HTML5_URL -> HttpResponse(200, SAMPLE_ARXIV_HTML5)
                        ARXIV_ATOM_URL -> HttpResponse(200, SAMPLE_ARXIV_ATOM)
                        else -> HttpResponse(404, "not found")
                    }
                }
                val hydrated =
                    hydrateReaderArticleOrArxivOnDevice(
                        dao = dao,
                        writeLock = managed.database.writeLock,
                        publicWebFetcher = fetcher,
                        item = stubRow,
                    )
                assertNotNull(hydrated)
                assertTrue(hydrated!!.contentHtml.orEmpty().contains("1 Introduction"))

                // Also verify enrichWantToReadItemOnDevice populates HTML5 on a fresh paper entry.
                val freshId = "arxiv-fresh-2"
                dao.upsertEntry(
                    EntryEntity(
                        id = freshId,
                        kind = EntryKind.PAPER.wireValue,
                        title = ARXIV_ABS_URL,
                        url = ARXIV_ABS_URL,
                        createdAt = "2026-12-28T04:05:00Z",
                        updatedAt = "2026-12-28T04:05:00Z",
                    )
                )
                dao.upsertEntryContent(
                    EntryContentEntity(
                        entryId = freshId,
                        contentType = "paper",
                        contentHtml = "<p>$SAMPLE_ABSTRACT</p>",
                    )
                )
                assertTrue(
                    enrichWantToReadItemOnDevice(
                        dao = dao,
                        publicWebFetcher = fetcher,
                        itemId = freshId,
                        url = ARXIV_ABS_URL,
                        hasUserTitleOverride = false,
                        writeLock = managed.database.writeLock,
                    )
                )
                val enrichedContent = dao.getEntryContentById(freshId)
                assertTrue(enrichedContent?.contentHtml.orEmpty().contains("1 Introduction"))
            }
        }

    @Test
    fun `paper auto-read tracking rejects abstract-only stubs and accepts full HTML5 or PDF pages`() {
        val basePaper =
            InboxEntry(
                id = "paper-auto-1",
                feedId = null,
                feedTitle = "",
                title = "Riemann-8K",
                url = ARXIV_ABS_URL,
                author = null,
                summary = SAMPLE_ABSTRACT,
                contentText = null,
                contentHtml = null,
                contentType = ContentType.PDF,
                status = ItemStatus.UNREAD,
                isFavorite = false,
                isCachedOffline = false,
                publishedAt = null,
                createdAt = "2026-12-28T04:00:00Z",
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = null,
                tags = emptyList(),
                entryKind = EntryKind.PAPER,
            )
        assertFalse(hasFullReadableBodyForAutoTrack(basePaper, pdfPageCount = 0))
        assertTrue(hasFullReadableBodyForAutoTrack(basePaper, pdfPageCount = 12))

        val abstractStubPaper = basePaper.copy(contentHtml = "<p>$SAMPLE_ABSTRACT</p>")
        assertFalse(hasFullReadableBodyForAutoTrack(abstractStubPaper, pdfPageCount = 0))
        assertNull(resolveEffectiveReaderProse(abstractStubPaper, null, null).html)

        val fullHtml5Paper =
            basePaper.copy(contentHtml = "<h2>1 Introduction</h2><p>$SAMPLE_ABSTRACT</p>")
        assertTrue(hasFullReadableBodyForAutoTrack(fullHtml5Paper, pdfPageCount = 0))
        assertTrue(hasFullPaperReaderHtml(fullHtml5Paper.contentHtml, fullHtml5Paper.summary))
        assertNotNull(resolveEffectiveReaderProse(fullHtml5Paper, null, null).html)

        // Demoting a legacy untruncated abstract stub when summary is truncated preserves full
        // text.
        val truncatedSummary = "${SAMPLE_ABSTRACT.take(60)}…"
        val legacyTruncated =
            basePaper.copy(
                contentType = ContentType.ARTICLE,
                entryKind = EntryKind.PAPER,
                summary = truncatedSummary,
                contentHtml = "<p>$LONG_ABSTRACT</p>",
            )
        val resolvedTruncated = resolveEffectiveReaderProse(legacyTruncated, null, null)
        assertNull(resolvedTruncated.html)
        assertTrue(resolvedTruncated.plainTextOverride.orEmpty().contains("tail marker"))
        assertFalse(hasFullReadableBodyForAutoTrack(legacyTruncated, pdfPageCount = 0))
    }

    @Test
    fun `arXiv abstracts over 500 chars are not truncated and 503 errors preserve retry semantics`() =
        runTest {
            val parsed =
                LocalFeedPoller.parseFeedXml(LONG_ARXIV_ATOM, ARXIV_ATOM_URL, "arxiv")
                    .items
                    .single()
            assertNull(parsed.contentHtml)
            assertTrue(
                parsed.summary.length > 520,
                "expected untruncated abstract, got ${parsed.summary.length}",
            )
            assertTrue(parsed.summary.contains("tail marker"))

            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val board = seedArxivBoard(dao)
                val outageFetcher = PublicWebFetcher { HttpResponse(503, "service unavailable") }
                val loaded =
                    loadBoardItemReaderContent(
                        dao = dao,
                        publicWebFetcher = outageFetcher,
                        adapterRegistry = BoardAdapterRegistry.default(outageFetcher),
                        readerCache = BoardReaderHtmlCache(),
                        board = board,
                        externalId = "9001",
                        fallbackItem = null,
                        writeLock = managed.database.writeLock,
                    )!!
                assertNotNull(loaded.fetchError)
                val fallback = resolveBoardFallbackModel(loaded.item, loaded.fetchError)
                assertEquals(BoardFallbackKind.FETCH_ERROR, fallback.kind)
                assertTrue(fallback.showRetryPrimary)

                val stubRow = samplePaperRow("arxiv-503-test", contentHtml = null)
                dao.upsertItem(stubRow, markDirty = false)
                val err = runCatching {
                    fetchFullArticleOnDevice(
                        dao = dao,
                        writeLock = managed.database.writeLock,
                        publicWebFetcher = outageFetcher,
                        item = stubRow,
                        throwOnFetchFailure = true,
                    )
                }
                    .exceptionOrNull()
                assertNotNull(err)
                assertFalse(
                    err!!.message.orEmpty().contains("Official arXiv HTML is not available")
                )
                val afterOutage = dao.getItemById("arxiv-503-test")!!
                assertNull(
                    extractEntryFetchError(afterOutage.metadataJson),
                    "transient arXiv 503 must not persist sticky fetch_error",
                )
            }
        }

    @Test
    fun `BoardReaderService heals stale abstract-only linked arXiv entry in SQLite`() = runTest {
        ManagedTestDatabase().use { managed ->
            val dao = managed.database.dao()
            val board = seedArxivBoard(dao)
            val linkedRow = samplePaperRow("arxiv-linked-heal", "<p>$SAMPLE_ABSTRACT</p>")
            dao.upsertItem(linkedRow, markDirty = false)

            val healFetcher = PublicWebFetcher { req ->
                when (req.url) {
                    ARXIV_HTML5_URL -> HttpResponse(200, SAMPLE_ARXIV_HTML5)
                    ARXIV_ATOM_URL -> HttpResponse(200, SAMPLE_ARXIV_ATOM)
                    else -> HttpResponse(404, "not found")
                }
            }
            val loaded =
                loadBoardItemReaderContent(
                    dao = dao,
                    publicWebFetcher = healFetcher,
                    adapterRegistry = BoardAdapterRegistry.default(healFetcher),
                    readerCache = BoardReaderHtmlCache(),
                    board = board,
                    externalId = "9001",
                    fallbackItem = null,
                    writeLock = managed.database.writeLock,
                )!!

            assertTrue(loaded.contentHtml.orEmpty().contains("1 Introduction"))
            val healed = dao.getItemById("arxiv-linked-heal")!!
            assertTrue(healed.contentHtml.orEmpty().contains("1 Introduction"))
            assertTrue(healed.contentText.orEmpty().contains("1 Introduction"))
        }
    }

    private fun samplePaperRow(id: String, contentHtml: String?): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = null,
            feedUrl = null,
            feedTitle = "",
            title = "Riemann-8K",
            url = ARXIV_ABS_URL,
            author = null,
            summary = SAMPLE_ABSTRACT,
            contentText = null,
            contentHtml = contentHtml,
            contentType = "paper",
            status = ItemStatus.UNREAD.wireValue,
            inboxState = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = null,
            createdAt = "2026-12-28T04:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
            readAt = null,
            thumbnailUrl = null,
            interactionUpdatedAt = null,
            audioUrl = null,
            videoUrl = null,
            metadataJson = "{}",
        )

    private suspend fun seedArxivBoard(dao: RocheDao): BoardEntity {
        val board =
            BoardEntity(
                id = "board-arxiv-test",
                adapterType = "hacker_news",
                sourceKey = "top",
                sourceUrl = "https://news.ycombinator.com/",
                title = "Hacker News",
                createdAt = "2026-12-28T00:00:00Z",
                updatedAt = "2026-12-28T00:00:00Z",
            )
        dao.upsertBoard(board)
        dao.insertBoardItems(
            listOf(
                BoardItemEntity(
                    boardId = board.id,
                    externalId = "9001",
                    rank = 1,
                    title = "Riemann-8K",
                    url = ARXIV_ABS_URL,
                    domain = "arxiv.org",
                    fetchedAt = "2026-12-28T00:00:00Z",
                )
            )
        )
        return board
    }

    private companion object {
        const val ARXIV_ABS_URL = "https://arxiv.org/abs/2612.32252"
        const val ARXIV_HTML5_URL = "https://arxiv.org/html/2612.32252"
        const val ARXIV_ATOM_URL = "https://export.arxiv.org/api/query?id_list=2612.32252"
        const val SAMPLE_ABSTRACT =
            "In November 2026, a formal proof library spanning more than 17 million lines of Lean was released. We turn intermediate proof steps into verified training demonstrations."
        const val LONG_ABSTRACT =
            "In November 2026, a formal proof library spanning more than 17 million lines of Lean was released. We turn intermediate proof steps into verified training demonstrations and evaluate multiple open-weight models across mathematical reasoning benchmarks with detailed ablations on proof search depth, premise selection, tactic synthesis, curriculum scheduling, and verification latency across hundreds of theorem families. This extended abstract intentionally exceeds five hundred characters so we verify full abstract preservation through the tail marker."
        const val LONG_ARXIV_ATOM =
            """<?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>ArXiv Query</title>
              <entry>
                <id>http://arxiv.org/abs/2612.32252v1</id>
                <title>Riemann-8K: Mining a Formalization</title>
                <summary>$LONG_ABSTRACT</summary>
                <author><name>Ada Lovelace</name></author>
                <link rel="alternate" href="https://arxiv.org/abs/2612.32252"/>
              </entry>
            </feed>"""
        const val SAMPLE_ARXIV_ATOM =
            """<?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>ArXiv Query</title>
              <entry>
                <id>http://arxiv.org/abs/2612.32252v1</id>
                <title>Riemann-8K: Mining a Formalization</title>
                <summary>$SAMPLE_ABSTRACT</summary>
                <author><name>Ada Lovelace</name></author>
                <link rel="alternate" href="https://arxiv.org/abs/2612.32252"/>
              </entry>
            </feed>"""
        const val SAMPLE_ARXIV_HTML5 =
            """<!doctype html><html><head><base href="/html/2612.32252v1/"></head><body>""" +
                """<article class="ltx_document"><h1>Riemann-8K: Mining a Formalization</h1>""" +
                "<section><h2>1 Introduction</h2>" +
                "<p>We introduce Riemann-8K, a formal reasoning benchmark derived from a massive Lean formalization library with thousands of verified intermediate goals and proof states.</p>" +
                "<p>Fine-tuned open-weight models achieve dramatic pass@1 and pass@4 gains across four public formal mathematics benchmarks compared to uncalibrated baselines.</p>" +
                "</section></article></body></html>"
    }
}
