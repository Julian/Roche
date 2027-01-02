package com.grayvines.roche.data

import com.grayvines.roche.core.ENTRY_KIND_BOOK
import com.grayvines.roche.core.ENTRY_KIND_PAPER
import com.grayvines.roche.core.LOCAL_EPUB_SCHEME
import com.grayvines.roche.core.LOCAL_PDF_SCHEME
import com.grayvines.roche.core.SCHEME_DOC_SHA256
import com.grayvines.roche.core.SCHEME_ISBN
import com.grayvines.roche.core.TEST_EPUB_COVER_PNG_BYTES
import com.grayvines.roche.core.TEST_EPUB_ISBN_NORMALIZED
import com.grayvines.roche.core.TEST_EPUB_TITLE
import com.grayvines.roche.core.TEST_MINIMAL_PDF_BYTES
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.buildCorruptNonEpubZipBytes
import com.grayvines.roche.core.buildMinimalTestEpubBytes
import com.grayvines.roche.data.feeds.EPUB_COVER_IMAGE_FILE_KEY
import com.grayvines.roche.data.feeds.LocalDocumentFormat
import com.grayvines.roche.data.feeds.MIME_TYPE_EPUB
import com.grayvines.roche.data.feeds.MIME_TYPE_PDF
import com.grayvines.roche.data.feeds.SharedDocumentCacheStore
import com.grayvines.roche.data.remote.ApiProtocolException
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.UploadedDocumentDto
import com.grayvines.roche.data.remote.parseUploadedDocumentJson
import com.grayvines.roche.media.MEDIA_TMP_SUFFIX
import com.grayvines.roche.media.MediaStorageLayout
import com.grayvines.roche.media.SHARED_EPUB_FILENAME
import com.grayvines.roche.media.SHARED_PDF_FILENAME
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val STATUS_OK = 200
private const val STATUS_CREATED = 201
private const val STATUS_PAYLOAD_TOO_LARGE = 413
private const val STATUS_UNPROCESSABLE = 422
private const val FIFTY_MIB = 50L * 1024L * 1024L
private const val HUNDRED_MIB = 100L * 1024L * 1024L
private const val SMALL_QUOTA_HEADROOM = 128L
private const val TINY_QUOTA_BYTES = 16L
private const val SHA256_ALG = "SHA-256"
private const val ITEM_PDF_ID = "item-pdf-1"
private const val ITEM_EPUB_ID = "item-epub-1"
private const val SERVER_ENTRY_ID = "server-epub-42"
private const val SERVER_TITLE = "Server Handbook"
private const val UPLOAD_ENDPOINT_PATH = "/api/v1/documents/upload"

class SharedDocumentCacheAndImportTest {
    @TempDir lateinit var tempDir: File

    private var envOrNull: TestRocheEnv? = null
    private val env: TestRocheEnv
        get() = checkNotNull(envOrNull)

    @BeforeEach
    fun setUp() {
        envOrNull = TestRocheEnv(tempDir, "shared_doc_import.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        envOrNull?.close()
        envOrNull = null
    }

    @Test
    fun `stageStream sniffs pdf and epub computes sha256 rejects invalid bytes and commits atomically`() =
        runTest {
            val cacheDir = File(tempDir, "doc_stage_basic")
            val store = SharedDocumentCacheStore(cacheDir)
            val epubBytes = buildMinimalTestEpubBytes()

            val stagedPdf =
                store.stageStream(ByteArrayInputStream(TEST_MINIMAL_PDF_BYTES)).getOrThrow()
            assertEquals(LocalDocumentFormat.PDF, stagedPdf.format)
            assertEquals(sha256Hex(TEST_MINIMAL_PDF_BYTES), stagedPdf.sha256)
            assertEquals(TEST_MINIMAL_PDF_BYTES.size.toLong(), stagedPdf.byteCount)
            val committedPdf = checkNotNull(store.commitStagedToItemDir(stagedPdf, ITEM_PDF_ID))
            assertEquals(SHARED_PDF_FILENAME, committedPdf.name)
            assertFalse(stagedPdf.tempFile.exists())
            assertArrayEquals(TEST_MINIMAL_PDF_BYTES, committedPdf.readBytes())

            val stagedEpub = store.stageStream(ByteArrayInputStream(epubBytes)).getOrThrow()
            assertEquals(LocalDocumentFormat.EPUB, stagedEpub.format)
            assertEquals(sha256Hex(epubBytes), stagedEpub.sha256)
            assertEquals(epubBytes.size.toLong(), stagedEpub.byteCount)
            val committedEpub = checkNotNull(store.commitStagedToItemDir(stagedEpub, ITEM_EPUB_ID))
            assertEquals(SHARED_EPUB_FILENAME, committedEpub.name)
            assertFalse(stagedEpub.tempFile.exists())
            assertArrayEquals(epubBytes, committedEpub.readBytes())

            val unknownErr =
                store.stageStream(
                    ByteArrayInputStream("<html>not a doc</html>".toByteArray(Charsets.UTF_8))
                )
            assertTrue(unknownErr.isFailure)
            val corruptZipErr =
                store.stageStream(ByteArrayInputStream(buildCorruptNonEpubZipBytes()))
            assertTrue(corruptZipErr.isFailure)
            assertTrue(cacheDir.listFiles().orEmpty().none { it.name.endsWith(MEDIA_TMP_SUFFIX) })
        }

    @Test
    fun `stageStream succeeds near quota while commitStagedToItemDir enforces combined quota without empty dirs`() =
        runTest {
            assertEquals(FIFTY_MIB, LocalDocumentFormat.PDF.maxFileBytes)
            assertEquals(HUNDRED_MIB, LocalDocumentFormat.EPUB.maxFileBytes)

            val epubBytes = buildMinimalTestEpubBytes()
            val cacheDir = File(tempDir, "doc_stage_quota")
            val layout = MediaStorageLayout(cacheDir)
            val tightQuota = epubBytes.size.toLong() + SMALL_QUOTA_HEADROOM
            val store = SharedDocumentCacheStore(cacheDir, maxTotalDocumentBytes = tightQuota)

            val first = store.stageStream(ByteArrayInputStream(epubBytes)).getOrThrow()
            assertNotNull(store.commitStagedToItemDir(first, ITEM_EPUB_ID))

            val secondItemId = "item-epub-over-quota"
            val second =
                store
                    .stageStream(ByteArrayInputStream(buildMinimalTestEpubBytes("Book 2")))
                    .getOrThrow()
            try {
                assertTrue(second.tempFile.isFile)
                assertNull(store.commitStagedToItemDir(second, secondItemId))
                assertFalse(File(layout.itemsDir, secondItemId).exists())
            } finally {
                second.tempFile.delete()
            }

            val tinyCacheDir = File(tempDir, "doc_stage_tiny")
            val tinyLayout = MediaStorageLayout(tinyCacheDir)
            val tinyStore =
                SharedDocumentCacheStore(tinyCacheDir, maxTotalDocumentBytes = TINY_QUOTA_BYTES)
            val stagedPdf =
                tinyStore.stageStream(ByteArrayInputStream(TEST_MINIMAL_PDF_BYTES)).getOrThrow()
            try {
                assertTrue(stagedPdf.tempFile.isFile)
                assertNull(tinyStore.commitStagedToItemDir(stagedPdf, ITEM_PDF_ID))
                assertFalse(File(tinyLayout.itemsDir, ITEM_PDF_ID).exists())
            } finally {
                stagedPdf.tempFile.delete()
            }
        }

    @Test
    fun `parseUploadedDocumentJson parses flattened and nested upload responses and rejects missing id`() {
        val flatCreated =
            parseUploadedDocumentJson(
                raw =
                    """{"id":"flat-1","title":"Flat Book","content_type":"epub","was_newly_inserted":true}""",
                statusCode = STATUS_OK,
            )
        assertEquals(
            UploadedDocumentDto(
                status = "created",
                entryId = "flat-1",
                title = "Flat Book",
                contentType = "epub",
            ),
            flatCreated,
        )

        val flatExisting =
            parseUploadedDocumentJson(
                raw =
                    """{"id":"flat-1","title":"Flat Book","content_type":"epub","was_newly_inserted":false}""",
                statusCode = STATUS_OK,
            )
        assertEquals("existing", flatExisting.status)

        val nestedDedup =
            parseUploadedDocumentJson(
                raw =
                    """{"status":"deduplicated","item":{"id":"nested-2","title":"Paper","content_type":"pdf"}}""",
                statusCode = STATUS_OK,
            )
        assertEquals(
            UploadedDocumentDto(
                status = "deduplicated",
                entryId = "nested-2",
                title = "Paper",
                contentType = "pdf",
            ),
            nestedDedup,
        )

        val nestedCreatedFromStatus =
            parseUploadedDocumentJson(
                raw = """{"item":{"id":"nested-3","title":"Fresh","content_type":"epub"}}""",
                statusCode = STATUS_CREATED,
            )
        assertEquals("created", nestedCreatedFromStatus.status)
        assertEquals("nested-3", nestedCreatedFromStatus.entryId)

        assertThrows(ApiProtocolException::class.java) {
            parseUploadedDocumentJson("""{"status":"created"}""", STATUS_CREATED)
        }
    }

    @Test
    fun `importDocument deduplicates locally by doc_sha256 and restores missing cached file`() =
        runTest {
            val cacheDir = File(tempDir, "coord_dedup")
            val layout = MediaStorageLayout(cacheDir)
            val coordinator =
                createCoordinator(
                    cacheDir = cacheDir,
                    transport = HttpTransport { HttpResponse(STATUS_OK, "{}") },
                    vpnActive = false,
                )
            val epubBytes = buildMinimalTestEpubBytes()

            val first =
                assertInstanceOf(
                    DocumentImportOutcome.Imported::class.java,
                    coordinator.importDocument(
                        stream = ByteArrayInputStream(epubBytes),
                        displayName = "handbook.epub",
                        hintedMimeType = MIME_TYPE_EPUB,
                    ),
                )
            assertFalse(first.deduplicated)
            assertFalse(first.uploadedToServer)
            val cachedFile = checkNotNull(layout.sharedEpubFile(first.entryId))
            assertTrue(cachedFile.delete())
            env.database.dao().updateItemCachedOffline(first.entryId, false)

            val second =
                assertInstanceOf(
                    DocumentImportOutcome.Imported::class.java,
                    coordinator.importDocument(
                        stream = ByteArrayInputStream(epubBytes),
                        displayName = "handbook-copy.epub",
                        hintedMimeType = MIME_TYPE_EPUB,
                    ),
                )
            assertTrue(second.deduplicated)
            assertEquals(first.entryId, second.entryId)
            assertTrue(cachedFile.isFile)
            assertTrue(env.database.dao().getEntryStateById(first.entryId)?.isCachedOffline == true)
        }

    @Test
    fun `importDocument uploads to paired server commits file under server entryId and schedules sync`() =
        runTest {
            pairSettings(env)
            val cacheDir = File(tempDir, "coord_upload_ok")
            val layout = MediaStorageLayout(cacheDir)
            val syncCalls = AtomicInteger(0)
            val seenPaths = mutableListOf<String>()
            val transport = HttpTransport { req ->
                seenPaths += req.url
                HttpResponse(
                    statusCode = STATUS_CREATED,
                    body =
                        """{"id":"$SERVER_ENTRY_ID","title":"$SERVER_TITLE","content_type":"epub","was_newly_inserted":true}""",
                )
            }
            val coordinator =
                createCoordinator(
                    cacheDir = cacheDir,
                    transport = transport,
                    vpnActive = true,
                    scheduleImmediateSync = { syncCalls.incrementAndGet() },
                )
            val epubBytes = buildMinimalTestEpubBytes()

            val outcome =
                assertInstanceOf(
                    DocumentImportOutcome.Imported::class.java,
                    coordinator.importDocument(
                        stream = ByteArrayInputStream(epubBytes),
                        displayName = "handbook.epub",
                        hintedMimeType = MIME_TYPE_EPUB,
                        wantToRead = true,
                    ),
                )
            assertEquals(SERVER_ENTRY_ID, outcome.entryId)
            assertEquals(SERVER_TITLE, outcome.title)
            assertEquals(LocalDocumentFormat.EPUB, outcome.format)
            assertTrue(outcome.uploadedToServer)
            assertFalse(outcome.deduplicated)
            assertEquals(1, syncCalls.get())
            assertTrue(seenPaths.any { url -> UPLOAD_ENDPOINT_PATH in url })

            val cachedFile = checkNotNull(layout.sharedEpubFile(SERVER_ENTRY_ID))
            assertArrayEquals(epubBytes, cachedFile.readBytes())
            val coverFile =
                checkNotNull(layout.itemImageFile(SERVER_ENTRY_ID, EPUB_COVER_IMAGE_FILE_KEY))
            assertArrayEquals(TEST_EPUB_COVER_PNG_BYTES, coverFile.readBytes())

            val dao = env.database.dao()
            assertEquals(SERVER_TITLE, dao.getEntryById(SERVER_ENTRY_ID)?.title)
            assertTrue(dao.getEntryStateById(SERVER_ENTRY_ID)?.isCachedOffline == true)
            assertEquals(
                SERVER_ENTRY_ID,
                dao.findLiveEntryIdByIdentifier(SCHEME_DOC_SHA256, sha256Hex(epubBytes)),
            )
            assertEquals(
                SERVER_ENTRY_ID,
                dao.findLiveEntryIdByIdentifier(SCHEME_ISBN, TEST_EPUB_ISBN_NORMALIZED),
            )
            assertTrue(dao.hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, SERVER_ENTRY_ID) > 0)
        }

    @Test
    fun `importDocument propagates 4xx server rejection without creating local fallback`() =
        runTest {
            pairSettings(env)
            val cacheDir = File(tempDir, "coord_4xx")
            val layout = MediaStorageLayout(cacheDir)
            for (statusCode in listOf(STATUS_PAYLOAD_TOO_LARGE, STATUS_UNPROCESSABLE)) {
                val transport = HttpTransport {
                    HttpResponse(
                        statusCode = statusCode,
                        body =
                            """{"title":"Rejected upload","detail":"Unsupported file ($statusCode)"}""",
                    )
                }
                val coordinator =
                    createCoordinator(cacheDir = cacheDir, transport = transport, vpnActive = true)

                val outcome =
                    coordinator.importDocument(
                        stream = ByteArrayInputStream(buildMinimalTestEpubBytes()),
                        displayName = "too-large.epub",
                        hintedMimeType = MIME_TYPE_EPUB,
                    )
                val failed = assertInstanceOf(DocumentImportOutcome.Failed::class.java, outcome)
                assertTrue(failed.message.isNotBlank())
            }
            assertTrue(env.database.dao().getAllEntries().isEmpty())
            assertNull(layout.itemsDir?.listFiles()?.firstOrNull())
        }

    @Test
    fun `importDocument falls back to localepub and localpdf entries when server is unreachable`() =
        runTest {
            pairSettings(env)
            val cacheDir = File(tempDir, "coord_offline_fallback")
            val layout = MediaStorageLayout(cacheDir)
            val transport = HttpTransport { throw IOException("Simulated offline tailnet") }
            val coordinator =
                createCoordinator(cacheDir = cacheDir, transport = transport, vpnActive = true)

            val epubOutcome =
                assertInstanceOf(
                    DocumentImportOutcome.Imported::class.java,
                    coordinator.importDocument(
                        stream = ByteArrayInputStream(buildMinimalTestEpubBytes()),
                        displayName = "offline.epub",
                        hintedMimeType = MIME_TYPE_EPUB,
                    ),
                )
            assertFalse(epubOutcome.uploadedToServer)
            assertEquals(TEST_EPUB_TITLE, epubOutcome.title)
            val epubEntry = checkNotNull(env.database.dao().getEntryById(epubOutcome.entryId))
            assertEquals("$LOCAL_EPUB_SCHEME${epubOutcome.entryId}", epubEntry.url)
            assertEquals(ENTRY_KIND_BOOK, epubEntry.kind)
            assertTrue(checkNotNull(layout.sharedEpubFile(epubOutcome.entryId)).isFile)

            val pdfOutcome =
                assertInstanceOf(
                    DocumentImportOutcome.Imported::class.java,
                    coordinator.importDocument(
                        stream = ByteArrayInputStream(TEST_MINIMAL_PDF_BYTES),
                        displayName = "Lecture_Notes.pdf",
                        hintedMimeType = MIME_TYPE_PDF,
                    ),
                )
            assertFalse(pdfOutcome.uploadedToServer)
            assertEquals("Lecture_Notes", pdfOutcome.title)
            val pdfEntry = checkNotNull(env.database.dao().getEntryById(pdfOutcome.entryId))
            assertEquals("$LOCAL_PDF_SCHEME${pdfOutcome.entryId}", pdfEntry.url)
            assertEquals(ENTRY_KIND_PAPER, pdfEntry.kind)
            assertTrue(checkNotNull(layout.sharedPdfFile(pdfOutcome.entryId)).isFile)
        }

    private fun createCoordinator(
        cacheDir: File,
        transport: HttpTransport,
        vpnActive: Boolean,
        scheduleImmediateSync: () -> Unit = {},
    ): DocumentImportCoordinator =
        DocumentImportCoordinator(
            database = env.database,
            repository =
                pairedRepository(env, transport, cacheDir = cacheDir, vpnActive = vpnActive),
            serverApi = tailnetServerApi(transport),
            settings = env.settings,
            sharedDocumentCacheStore = SharedDocumentCacheStore(cacheDir),
            mediaStorageLayout = MediaStorageLayout(cacheDir),
            scheduleImmediateSync = scheduleImmediateSync,
        )

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance(SHA256_ALG).digest(bytes).toHexString()
}
