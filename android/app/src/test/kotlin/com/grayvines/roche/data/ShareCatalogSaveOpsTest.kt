package com.grayvines.roche.data

import com.grayvines.roche.ShareCatalogSubmission
import com.grayvines.roche.buildCatalogShareSaveRequest
import com.grayvines.roche.core.SCHEME_ARXIV
import com.grayvines.roche.core.SCHEME_DOI
import com.grayvines.roche.core.SCHEME_WIKIPEDIA
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.data.feeds.enrichDocumentEntryOnDevice
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ShareCatalogSaveOpsTest {

    @Test
    fun `saveCatalogShareRequest persists queued wikipedia book and diary movie log`() =
        runBlocking {
            withShareEnv { env ->
                val bookOutcome =
                    saveSubmission(
                            env,
                            ShareCatalogSubmission(
                                kind = EntryKind.BOOK,
                                title = "Piranesi",
                                creatorsCsv = "Susanna Clarke",
                                releaseYear = 2020,
                                addToWant = true,
                                attachUrl = true,
                                urlInput = "https://en.wikipedia.org/wiki/Piranesi_(novel)",
                            ),
                        )
                        .getOrThrow()
                assertEquals("Want: Books", bookOutcome.queueTitle)
                assertTrue(bookOutcome.shouldAutoEnrich)
                val bookId = requireNotNull(bookOutcome.entryId)
                val savedBook = env.database.dao().getEntryById(bookId)
                assertEquals(EntryKind.BOOK.wireValue, savedBook?.kind)
                assertEquals("Piranesi", savedBook?.title)
                assertNull(savedBook?.url)
                assertTrue(
                    env.database.dao().getIdentifiersForEntry(bookId).any {
                        it.scheme == SCHEME_WIKIPEDIA && it.value == "Piranesi_(novel)"
                    }
                )
                val wantBooksSpec = env.database.dao().getCollectionSpecBySlug("want:books")
                assertEquals(
                    1,
                    env.database
                        .dao()
                        .hasCollectionMembership(wantBooksSpec!!.collectionId, bookId),
                )

                val movieOutcome =
                    saveSubmission(
                            env,
                            ShareCatalogSubmission(
                                kind = EntryKind.MOVIE,
                                title = "Stalker",
                                creatorsCsv = "Andrei Tarkovsky",
                                releaseYear = 1979,
                                addToWant = false,
                                status = ConsumptionStatus.CONSUMED,
                                notes = "Recommended on a film blog",
                                attachUrl = false,
                                urlInput = "https://someblog.example.com/stalker-essay",
                            ),
                        )
                        .getOrThrow()
                val movieId = requireNotNull(movieOutcome.entryId)
                val logs = env.database.dao().getConsumptionLogsForEntry(movieId)
                assertEquals(1, logs.size)
                assertEquals("Recommended on a film blog", logs.first().notes)

                val songOutcome =
                    saveSubmission(
                            env,
                            ShareCatalogSubmission(
                                kind = EntryKind.SONG,
                                title = "Weird Fishes",
                                creatorsCsv = "Radiohead",
                                addToWant = true,
                            ),
                        )
                        .getOrThrow()
                assertFalse(songOutcome.shouldAutoEnrich)
            }
        }

    @Test
    fun `doi and arxiv html papers retain identifiers and youtube as paper stays in want to read`() =
        runBlocking {
            withShareEnv { env ->
                val doiOutcome =
                    saveSubmission(
                            env,
                            ShareCatalogSubmission(
                                kind = EntryKind.PAPER,
                                title = "MapReduce",
                                addToWant = true,
                                attachUrl = true,
                                urlInput = "https://doi.org/10.1145/1327452.1327492",
                            ),
                        )
                        .getOrThrow()
                val doiEntryId = requireNotNull(doiOutcome.entryId)
                assertTrue(
                    env.database.dao().getIdentifiersForEntry(doiEntryId).any {
                        it.scheme == SCHEME_DOI && it.value == "10.1145/1327452.1327492"
                    }
                )

                val arxivHtmlOutcome =
                    saveSubmission(
                            env,
                            ShareCatalogSubmission(
                                kind = EntryKind.PAPER,
                                title = "HTML5 Paper",
                                addToWant = true,
                                attachUrl = true,
                                urlInput = "https://arxiv.org/html/2401.12345v2",
                            ),
                        )
                        .getOrThrow()
                val arxivHtmlId = requireNotNull(arxivHtmlOutcome.entryId)
                assertTrue(
                    env.database.dao().getIdentifiersForEntry(arxivHtmlId).any {
                        it.scheme == SCHEME_ARXIV && it.value == "2401.12345"
                    }
                )

                val ytPaperOutcome =
                    saveSubmission(
                            env,
                            ShareCatalogSubmission(
                                kind = EntryKind.PAPER,
                                title = "Talk Companion",
                                addToWant = true,
                                attachUrl = true,
                                urlInput = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                            ),
                        )
                        .getOrThrow()
                val ytPaperId = requireNotNull(ytPaperOutcome.entryId)
                assertEquals("Want to Read", ytPaperOutcome.queueTitle)
                assertEquals(
                    1,
                    env.database
                        .dao()
                        .hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, ytPaperId),
                )
            }
        }

    @Test
    fun `logging then queuing same article or short youtube url reuses single entry without duplicating`() =
        runBlocking {
            withShareEnv { env ->
                val articleUrl = "https://example.com/posts/local-first"
                val logged =
                    saveSubmission(
                            env,
                            ShareCatalogSubmission(
                                kind = EntryKind.ARTICLE,
                                title = "Local-First Software",
                                addToWant = false,
                                status = ConsumptionStatus.STARTED,
                                attachUrl = true,
                                urlInput = articleUrl,
                            ),
                        )
                        .getOrThrow()
                val loggedId = requireNotNull(logged.entryId)

                val queued =
                    saveSubmission(
                            env,
                            ShareCatalogSubmission(
                                kind = EntryKind.ARTICLE,
                                title = "Local-First Software",
                                addToWant = true,
                                attachUrl = true,
                                urlInput = articleUrl,
                            ),
                        )
                        .getOrThrow()
                assertEquals(loggedId, queued.entryId)
                assertEquals(
                    1,
                    env.database
                        .dao()
                        .hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, loggedId),
                )

                val loggedVideo =
                    saveSubmission(
                            env,
                            ShareCatalogSubmission(
                                kind = EntryKind.VIDEO,
                                title = "Systems Talk",
                                addToWant = false,
                                status = ConsumptionStatus.STARTED,
                                attachUrl = true,
                                urlInput = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                            ),
                        )
                        .getOrThrow()
                val loggedVideoId = requireNotNull(loggedVideo.entryId)
                val queuedShortVideo =
                    saveSubmission(
                            env,
                            ShareCatalogSubmission(
                                kind = EntryKind.VIDEO,
                                title = "Systems Talk",
                                addToWant = true,
                                attachUrl = true,
                                urlInput = "https://youtu.be/dQw4w9WgXcQ",
                            ),
                        )
                        .getOrThrow()
                assertEquals(loggedVideoId, queuedShortVideo.entryId)
            }
        }

    @Test
    fun `auto enrichment skips book url html scraping and preserves user title while populating article content`() =
        runBlocking {
            val fetchedUrls = mutableListOf<String>()
            val htmlFetcher =
                PublicWebFetcher(
                    object : HttpTransport {
                        override suspend fun execute(request: HttpRequest): HttpResponse {
                            fetchedUrls.add(request.url)
                            return HttpResponse(
                                statusCode = 200,
                                body =
                                    "<html><head><title>Scraped Site Title | Blog</title></head>" +
                                        "<body><article><p>" +
                                        "Substantive body text ".repeat(30) +
                                        "</p></article></body></html>",
                                headers = mapOf("Content-Type" to "text/html; charset=utf-8"),
                            )
                        }
                    }
                )
            withShareEnv { env ->
                val bookOutcome =
                    saveSubmission(
                            env,
                            ShareCatalogSubmission(
                                kind = EntryKind.BOOK,
                                title = "Piranesi",
                                addToWant = true,
                                attachUrl = true,
                                urlInput = "https://www.goodreads.com/book/show/50202953-piranesi",
                            ),
                        )
                        .getOrThrow()
                val bookId = requireNotNull(bookOutcome.entryId)
                val bookEnriched =
                    enrichDocumentEntryOnDevice(
                        dao = env.database.dao(),
                        publicWebFetcher = htmlFetcher,
                        entryId = bookId,
                        writeLock = env.database.writeLock,
                        forceRefresh = false,
                    )
                assertFalse(bookEnriched)
                assertTrue(fetchedUrls.isEmpty())
                assertEquals("Piranesi", env.database.dao().getEntryById(bookId)?.title)

                val articleOutcome =
                    saveSubmission(
                            env,
                            ShareCatalogSubmission(
                                kind = EntryKind.ARTICLE,
                                title = "My Clean Article Title",
                                creatorsCsv = "Ada Lovelace",
                                addToWant = true,
                                attachUrl = true,
                                urlInput = "https://example.com/articles/clean",
                            ),
                        )
                        .getOrThrow()
                val articleId = requireNotNull(articleOutcome.entryId)
                val articleEnriched =
                    enrichDocumentEntryOnDevice(
                        dao = env.database.dao(),
                        publicWebFetcher = htmlFetcher,
                        entryId = articleId,
                        writeLock = env.database.writeLock,
                        forceRefresh = false,
                    )
                assertTrue(articleEnriched)
                assertEquals(
                    "My Clean Article Title",
                    env.database.dao().getEntryById(articleId)?.title,
                )
                val content = env.database.dao().getEntryContentById(articleId)
                assertNotNull(content)
                assertTrue(content?.contentHtml?.contains("Substantive body text") == true)
            }
        }

    private suspend fun saveSubmission(
        env: TestRocheEnv,
        submission: ShareCatalogSubmission,
    ): Result<CatalogShareSaveOutcome> {
        val request =
            buildCatalogShareSaveRequest(submission).getOrElse {
                return Result.failure(it)
            }
        return saveCatalogShareRequest(env.repository.catalog, env.repository.feeds, request)
    }

    private suspend fun withShareEnv(block: suspend (TestRocheEnv) -> Unit) {
        val tempDir =
            File.createTempFile("roche_share_test", "").apply {
                delete()
                mkdirs()
            }
        val env = TestRocheEnv(tempDir = tempDir)
        try {
            block(env)
        } finally {
            env.close()
            tempDir.deleteRecursively()
        }
    }
}
