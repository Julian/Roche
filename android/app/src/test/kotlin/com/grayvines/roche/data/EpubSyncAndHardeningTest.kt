package com.grayvines.roche.data

import com.grayvines.roche.core.ENTRY_KIND_BOOK
import com.grayvines.roche.core.ENTRY_KIND_PAPER
import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.core.extractEpubPosition
import com.grayvines.roche.core.writeEpubPositionIntoMetadata
import com.grayvines.roche.core.writeMinimalTestEpub
import com.grayvines.roche.data.catalog.UpdateCatalogEntryInput
import com.grayvines.roche.data.catalog.updateEntryInDao
import com.grayvines.roche.data.feeds.MIME_TYPE_EPUB
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.updateEpubReadingPositionInTx
import com.grayvines.roche.data.remote.ServerOkHttpTransport
import com.grayvines.roche.data.remote.SyncEntryContentDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.VpnTransportCheck
import com.grayvines.roche.data.remote.buildDocumentUploadRequest
import com.grayvines.roche.data.remote.shutdownOkHttpClient
import com.grayvines.roche.data.sync.SyncTransactionContext
import com.grayvines.roche.data.sync.buildMergedEntryContentEntity
import com.grayvines.roche.data.sync.buildMergedEntryOutcome
import com.grayvines.roche.media.isRequiredMediaCached
import com.grayvines.roche.model.EntryKind
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uniffi.roche_core.EditMergeAuthority
import uniffi.roche_core.EpubReadingPosition

private const val TS_T1 = "2026-06-01T10:00:00Z"
private const val TS_T2 = "2026-06-01T12:00:00Z"
private const val SYNC_NOW_MS = 1_780_315_200_000L
private const val ONE_MINUTE_MS = 60_000L
private const val THIRTY_MINUTES_MS = 30L * 60_000L
private const val PROGRESS_EPSILON = 1e-6
private const val MAX_UPLOAD_FILENAME = 255
private const val MAX_UPLOAD_TITLE = 512

class EpubSyncAndHardeningTest {
    @TempDir lateinit var tempDir: File

    private var envOrNull: TestRocheEnv? = null
    private val env: TestRocheEnv
        get() = checkNotNull(envOrNull)

    @BeforeEach
    fun setUp() {
        envOrNull = TestRocheEnv(tempDir, "epub_sync_hardening.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        envOrNull?.close()
        envOrNull = null
    }

    @Test
    fun `SyncDao getSyncableEntryIdsAfter excludes localpdf and localepub while keeping http and null urls`() =
        runTest {
            val urls =
                listOf(
                    "e-1-http" to "https://books.example.com/manual.epub",
                    "e-2-null" to null,
                    "e-3-localpdf" to "localpdf://e-3-localpdf",
                    "e-4-localepub" to "localepub://e-4-localepub",
                    "e-5-localepub-ws" to "  LOCALEPUB://e-5-localepub-ws  ",
                    "e-6-localpdf-upper" to "LOCALPDF://e-6-localpdf-upper",
                )
            for ((id, url) in urls) {
                seedEntry(id = id, url = url)
            }

            assertEquals(
                listOf("e-1-http", "e-2-null"),
                env.database.dao().getSyncableEntryIdsAfter("", 100),
            )
        }

    @Test
    fun `updateEpubReadingPositionInTx witnesses future epub_position HLC 30 minutes ahead without freezing`() =
        runTest {
            val dao = env.database.dao()
            val nowMs = System.currentTimeMillis()
            val futureHlc =
                HlcTimestamp.create(nowMs + THIRTY_MINUTES_MS, 7, "peer-remote").encode()
            val pastHlc = HlcTimestamp.create(nowMs - ONE_MINUTE_MS, 1, "peer-local").encode()
            val seededMeta =
                checkNotNull(
                    writeEpubPositionIntoMetadata(
                        metadataJson = "{}",
                        position = EpubReadingPosition(1u, 0.25, "sec-1", null),
                        hlc = futureHlc,
                    )
                )
            val entryId = "epub-skew-1"
            seedEntry(
                id = entryId,
                url = "https://books.example.com/skew.epub",
                hlc = pastHlc,
                metadataJson = seededMeta,
                inboxState = "none",
                progress = 0.25,
            )

            val updated =
                env.database.inWriteTx {
                    dao.updateEpubReadingPositionInTx(
                        entryId = entryId,
                        overallProgress = 0.6,
                        epubPosition = EpubReadingPosition(2u, 0.5, "sec-2", null),
                        nodeId = "peer-local",
                    )
                }

            assertTrue(updated)
            val reloadedEntry = checkNotNull(dao.getEntryById(entryId))
            val reloadedPos = checkNotNull(extractEpubPosition(reloadedEntry.metadataJson))
            assertEquals(2u, reloadedPos.spineIndex)
            assertEquals(0.5, reloadedPos.chapterProgress, PROGRESS_EPSILON)
            assertEquals("prose-sec-2", reloadedPos.fragment)
            assertTrue(compareHlc(reloadedPos.updatedHlc, futureHlc) > 0)
            assertTrue(compareHlc(reloadedEntry.hlc, futureHlc) > 0)
            assertTrue(reloadedEntry.isLocalDirty)
            assertEquals(
                0.6,
                checkNotNull(dao.getEntryStateById(entryId)).progress,
                PROGRESS_EPSILON,
            )
        }

    @Test
    fun `updateEpubReadingPositionInTx returns false for deleted merged and missing entries`() =
        runTest {
            val dao = env.database.dao()
            seedEntry(
                id = "epub-deleted",
                url = "https://books.example.com/deleted.epub",
                inboxState = "deleted",
                progress = 0.1,
            )
            seedEntry(id = "epub-canon", url = "https://books.example.com/canon.epub")
            seedEntry(
                id = "epub-merged",
                url = "https://books.example.com/dup.epub",
                mergedIntoId = "epub-canon",
                inboxState = "none",
                progress = 0.1,
            )

            val nextPos = EpubReadingPosition(3u, 0.8, "sec-3", null)
            val (deletedUpdated, mergedUpdated, missingUpdated) =
                env.database.inWriteTx {
                    Triple(
                        dao.updateEpubReadingPositionInTx("epub-deleted", 0.8, nextPos),
                        dao.updateEpubReadingPositionInTx("epub-merged", 0.8, nextPos),
                        dao.updateEpubReadingPositionInTx("epub-missing", 0.8, nextPos),
                    )
                }

            assertFalse(deletedUpdated)
            assertFalse(mergedUpdated)
            assertFalse(missingUpdated)
            assertNull(extractEpubPosition(dao.getEntryById("epub-deleted")?.metadataJson))
            assertNull(extractEpubPosition(dao.getEntryById("epub-merged")?.metadataJson))
            assertEquals(0.1, checkNotNull(dao.getEntryStateById("epub-deleted")).progress)
            assertEquals(0.1, checkNotNull(dao.getEntryStateById("epub-merged")).progress)
        }

    @Test
    fun `PeerSyncInEntryFields monotone article epub upgrade preserves epub both ways and keeps dirty when book wins`() =
        runTest {
            val olderHlc = HlcTimestamp.create(SYNC_NOW_MS - ONE_MINUTE_MS, 1, "peer-a").encode()
            val newerHlc = HlcTimestamp.create(SYNC_NOW_MS, 1, "peer-b").encode()
            val txCtx =
                SyncTransactionContext(
                    dao = env.database.dao(),
                    serverNode = "server",
                    localPeerId = "peer-local",
                    nowIso = TS_T2,
                    nowMs = SYNC_NOW_MS,
                )

            // Direction 1: older incoming unedited Book/epub over newer existing Article/article.
            val existingArticle =
                EntryEntity(
                    id = "e-art-to-epub",
                    kind = EntryKind.ARTICLE.wireValue,
                    title = "Extensionless Book",
                    url = "https://books.example.com/download/42",
                    createdAt = TS_T1,
                    updatedAt = TS_T2,
                    hlc = newerHlc,
                )
            val incomingOlderEpub =
                SyncEntryRecordDto(
                    id = "e-art-to-epub",
                    kind = EntryKind.BOOK.wireValue,
                    title = "Extensionless Book",
                    url = "https://books.example.com/download/42",
                    createdAt = TS_T1,
                    updatedAt = TS_T1,
                    hlc = olderHlc,
                    content = SyncEntryContentDto(contentType = "epub"),
                )
            val outcome1 =
                buildMergedEntryOutcome(
                    rec = incomingOlderEpub,
                    targetId = "e-art-to-epub",
                    resolvedKind = EntryKind.BOOK,
                    cleanTitle = "Extensionless Book",
                    entryHlc = olderHlc,
                    existing = existingArticle,
                    txCtx = txCtx,
                )
            assertEquals(EditMergeAuthority.UNEDITED, outcome1.authority)
            assertEquals(EntryKind.BOOK.wireValue, outcome1.entity.kind)
            val content1 =
                checkNotNull(
                    buildMergedEntryContentEntity(
                        targetId = "e-art-to-epub",
                        existingContent = EntryContentEntity("e-art-to-epub", "article"),
                        contentDto = incomingOlderEpub.content,
                        summary = null,
                        entryIncomingWins = outcome1.contentIncomingWins,
                        authority = outcome1.authority,
                    )
                )
            assertEquals("epub", content1.contentType)

            // Direction 2: newer incoming unedited Article/article over older existing Book/epub.
            val existingBook =
                EntryEntity(
                    id = "e-epub-stays-epub",
                    kind = EntryKind.BOOK.wireValue,
                    title = "Extensionless Book",
                    url = "https://books.example.com/download/99",
                    createdAt = TS_T1,
                    updatedAt = TS_T1,
                    hlc = olderHlc,
                )
            val incomingNewerArticle =
                SyncEntryRecordDto(
                    id = "e-epub-stays-epub",
                    kind = EntryKind.ARTICLE.wireValue,
                    title = "Extensionless Book",
                    url = "https://books.example.com/download/99",
                    createdAt = TS_T1,
                    updatedAt = TS_T2,
                    hlc = newerHlc,
                    content = SyncEntryContentDto(contentType = "article"),
                )
            val outcome2 =
                buildMergedEntryOutcome(
                    rec = incomingNewerArticle,
                    targetId = "e-epub-stays-epub",
                    resolvedKind = EntryKind.ARTICLE,
                    cleanTitle = "Extensionless Book",
                    entryHlc = newerHlc,
                    existing = existingBook,
                    txCtx = txCtx,
                )
            assertEquals(EditMergeAuthority.UNEDITED, outcome2.authority)
            assertEquals(EntryKind.BOOK.wireValue, outcome2.entity.kind)
            assertTrue(outcome2.entity.isLocalDirty)
            val content2 =
                checkNotNull(
                    buildMergedEntryContentEntity(
                        targetId = "e-epub-stays-epub",
                        existingContent = EntryContentEntity("e-epub-stays-epub", "epub"),
                        contentDto = incomingNewerArticle.content,
                        summary = null,
                        entryIncomingWins = outcome2.contentIncomingWins,
                        authority = outcome2.authority,
                    )
                )
            assertEquals("epub", content2.contentType)
        }

    @Test
    fun `InboxRepository unfinishFeedItem resets epub_position to spine zero alongside progress zero`() =
        runTest {
            val dao = env.database.dao()
            val entryId = "epub-unfinish-1"
            seedEntry(
                id = entryId,
                url = "https://books.example.com/finished.epub",
                contentType = "epub",
                inboxState = "none",
            )

            env.repository.inbox.updateEpubProgress(
                entryId = entryId,
                overallProgress = 1.0,
                epubPosition = EpubReadingPosition(4u, 0.99, "sec-end", null),
                markFinished = true,
            )
            val finishedPos =
                checkNotNull(extractEpubPosition(dao.getEntryById(entryId)?.metadataJson))
            assertEquals(4u, finishedPos.spineIndex)

            assertTrue(env.repository.inbox.unfinishFeedItem(entryId))

            val state = checkNotNull(dao.getEntryStateById(entryId))
            assertEquals(0.0, state.progress, PROGRESS_EPSILON)
            assertNull(state.readAt)
            val resetEntry = checkNotNull(dao.getEntryById(entryId))
            val resetPos = checkNotNull(extractEpubPosition(resetEntry.metadataJson))
            assertEquals(0u, resetPos.spineIndex)
            assertEquals(0.0, resetPos.chapterProgress, PROGRESS_EPSILON)
            assertNull(resetPos.fragment)
            assertTrue(compareHlc(resetPos.updatedHlc, finishedPos.updatedHlc) > 0)
            assertTrue(resetEntry.isLocalDirty)
        }

    @Test
    fun `CatalogEditOps refuses to clear or replace local document urls and preserves epub contentType across kind edits`() =
        runTest {
            val dao = env.database.dao()
            val localEpubId = "local-epub-edit-1"
            val localEpubUrl = "localepub://$localEpubId"
            val localPdfId = "local-pdf-edit-1"
            val localPdfUrl = "localpdf://$localPdfId"
            val remoteEpubId = "remote-epub-edit-1"

            seedEntry(id = localEpubId, url = localEpubUrl, contentType = "epub")
            seedEntry(
                id = localPdfId,
                kind = ENTRY_KIND_PAPER,
                url = localPdfUrl,
                contentType = "pdf",
            )
            seedEntry(
                id = remoteEpubId,
                url = "https://books.example.com/remote.epub",
                contentType = "epub",
            )

            env.database.inWriteTx {
                val clearedEpub =
                    updateEntryInDao(
                        dao,
                        localEpubId,
                        UpdateCatalogEntryInput(
                            title = "Renamed Local Book",
                            clearUrl = true,
                            kind = EntryKind.ARTICLE,
                        ),
                    )
                assertEquals(localEpubUrl, clearedEpub.url)
                assertEquals(EntryKind.ARTICLE, clearedEpub.kind)

                val replacedEpub =
                    updateEntryInDao(
                        dao,
                        localEpubId,
                        UpdateCatalogEntryInput(
                            url = "https://evil.example.com/hijack",
                            kind = EntryKind.VIDEO,
                        ),
                    )
                assertEquals(localEpubUrl, replacedEpub.url)

                val clearedPdf =
                    updateEntryInDao(dao, localPdfId, UpdateCatalogEntryInput(clearUrl = true))
                val replacedPdf =
                    updateEntryInDao(
                        dao,
                        localPdfId,
                        UpdateCatalogEntryInput(
                            url = "https://example.com/replaced.pdf",
                            kind = EntryKind.ARTICLE,
                        ),
                    )
                assertEquals(localPdfUrl, clearedPdf.url)
                assertEquals(localPdfUrl, replacedPdf.url)

                updateEntryInDao(dao, remoteEpubId, UpdateCatalogEntryInput(kind = EntryKind.PAPER))
            }

            assertFalse(checkNotNull(dao.getEntryById(localEpubId)).isLocalDirty)
            assertEquals("epub", dao.getEntryContentById(localEpubId)?.contentType)
            assertEquals("pdf", dao.getEntryContentById(localPdfId)?.contentType)
            assertEquals("epub", dao.getEntryContentById(remoteEpubId)?.contentType)
        }

    @Test
    fun `OfflineCacheSupport isRequiredMediaCached requires epubFileCached for epub even with primary media cached`() {
        assertFalse(
            isRequiredMediaCached(
                contentType = "epub",
                hasAudioUrl = false,
                audioEnclosureCached = false,
                cachedPrimaryMediaCount = 1,
                epubFileCached = false,
            )
        )
        assertFalse(
            isRequiredMediaCached(
                contentType = "epub",
                hasAudioUrl = false,
                audioEnclosureCached = false,
                cachedPrimaryMediaCount = 0,
                epubFileCached = false,
            )
        )
        assertTrue(
            isRequiredMediaCached(
                contentType = "epub",
                hasAudioUrl = false,
                audioEnclosureCached = false,
                cachedPrimaryMediaCount = 0,
                epubFileCached = true,
            )
        )
        assertTrue(
            isRequiredMediaCached(
                contentType = "pdf",
                hasAudioUrl = false,
                audioEnclosureCached = false,
                cachedPrimaryMediaCount = 1,
                epubFileCached = false,
            )
        )
    }

    @Test
    fun `buildDocumentUploadRequest caps filename and title and executeFileUpload refuses cross-origin 302 redirect`() =
        runTest {
            val request =
                buildDocumentUploadRequest(
                    baseUrl = "http://127.0.0.1:8080",
                    token = "secret-tok",
                    contentType = MIME_TYPE_EPUB,
                    filename = "  " + "a".repeat(340) + "  ",
                    title = "  " + "b".repeat(650) + "  ",
                    wantToRead = true,
                )
            val queryParams = parseQueryParams(request.url)
            assertEquals("a".repeat(MAX_UPLOAD_FILENAME), queryParams["filename"])
            assertEquals("b".repeat(MAX_UPLOAD_TITLE), queryParams["title"])
            assertEquals("true", queryParams["want_to_read"])
            assertEquals("Bearer secret-tok", request.headers["Authorization"])
            assertEquals(MIME_TYPE_EPUB, request.headers["Content-Type"])

            val serverHits = AtomicInteger(0)
            val publicHits = AtomicInteger(0)
            val mockServer =
                stubOkHttpClient(serverHits, code = 302, location = "https://cdn.example.com/steal")
            val mockPublic = stubOkHttpClient(publicHits, code = 200, body = "unexpected")
            val uploadFile = writeMinimalTestEpub(File(tempDir, "upload_redirect.epub"))
            val transport =
                ServerOkHttpTransport(
                    vpnCheck = VpnTransportCheck { true },
                    serverClient = mockServer,
                    publicClient = mockPublic,
                )
            try {
                val err = runCatching {
                    transport.executeFileUpload(request, uploadFile, MIME_TYPE_EPUB)
                }
                    .exceptionOrNull()
                assertInstanceOf(IOException::class.java, err)
                assertTrue(err?.message.orEmpty().contains("cross-origin", ignoreCase = true))
                assertEquals(1, serverHits.get())
                assertEquals(0, publicHits.get())
            } finally {
                transport.close()
                shutdownOkHttpClient(mockServer)
                shutdownOkHttpClient(mockPublic)
            }
        }

    private suspend fun seedEntry(
        id: String,
        kind: String = ENTRY_KIND_BOOK,
        url: String? = null,
        contentType: String? = null,
        inboxState: String? = null,
        progress: Double = 0.0,
        hlc: String = "",
        mergedIntoId: String? = null,
        metadataJson: String = "{}",
    ) {
        val dao = env.database.dao()
        dao.upsertEntry(
            EntryEntity(
                id = id,
                kind = kind,
                title = "Entry $id",
                url = url,
                mergedIntoId = mergedIntoId,
                createdAt = TS_T1,
                updatedAt = TS_T1,
                hlc = hlc,
                metadataJson = metadataJson,
            )
        )
        if (contentType != null) {
            dao.upsertEntryContent(EntryContentEntity(entryId = id, contentType = contentType))
        }
        if (inboxState != null) {
            dao.upsertEntryState(
                EntryStateEntity(
                    entryId = id,
                    inboxState = inboxState,
                    progress = progress,
                    updatedAt = TS_T1,
                    hlc = hlc,
                )
            )
        }
    }

    private fun stubOkHttpClient(
        hits: AtomicInteger,
        code: Int,
        location: String? = null,
        body: String = "",
    ): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                hits.incrementAndGet()
                val builder =
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(code)
                        .message(if (code == 302) "Found" else "OK")
                        .body(body.toResponseBody("text/plain".toMediaType()))
                if (location != null) {
                    builder.header("Location", location)
                }
                builder.build()
            }
            .build()

    private fun parseQueryParams(rawUrl: String): Map<String, String> =
        URI.create(rawUrl)
            .rawQuery
            .orEmpty()
            .split("&")
            .filter { it.isNotEmpty() }
            .associate { pair ->
                val key = URLDecoder.decode(pair.substringBefore('='), Charsets.UTF_8)
                val value = URLDecoder.decode(pair.substringAfter('=', ""), Charsets.UTF_8)
                key to value
            }
}
