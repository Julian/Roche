package com.grayvines.roche.media

import android.content.Context
import android.content.ContextWrapper
import coil3.decode.DataSource
import coil3.request.Options
import com.grayvines.roche.core.TEST_EPUB_COVER_PNG_BYTES
import com.grayvines.roche.core.TEST_EPUB_CREATOR
import com.grayvines.roche.core.TEST_EPUB_DIAGRAM_ARCHIVE_PATH
import com.grayvines.roche.core.TEST_EPUB_DIAGRAM_ASSET_URL
import com.grayvines.roche.core.TEST_EPUB_DIAGRAM_PNG_BYTES
import com.grayvines.roche.core.TEST_EPUB_ISBN_NORMALIZED
import com.grayvines.roche.core.TEST_EPUB_LINK_TO_CH2_HREF
import com.grayvines.roche.core.TEST_EPUB_RELEASE_YEAR
import com.grayvines.roche.core.TEST_EPUB_SEARCH_TERM_CH1
import com.grayvines.roche.core.TEST_EPUB_SEARCH_TERM_CH2
import com.grayvines.roche.core.TEST_EPUB_SPOOFED_PNG_ARCHIVE_PATH
import com.grayvines.roche.core.TEST_EPUB_SUMMARY
import com.grayvines.roche.core.TEST_EPUB_SVG_ARCHIVE_PATH
import com.grayvines.roche.core.TEST_EPUB_TITLE
import com.grayvines.roche.core.writeCorruptNonEpubZip
import com.grayvines.roche.core.writeEncryptedDrmTestEpub
import com.grayvines.roche.core.writeMinimalTestEpub
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.feeds.EPUB_COVER_IMAGE_FILE_KEY
import com.grayvines.roche.data.feeds.extractEpubMetadataResultOnDevice
import com.grayvines.roche.data.feeds.persistExtractedEpubCover
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.tailnetServerApi
import com.grayvines.roche.reader.ArticleBlock
import java.io.File
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uniffi.roche_core.EpubException

private const val ENTRY_ID_PREF = "epub-pref-1"
private const val ENTRY_ID_SESSION = "epub-session-1"
private const val ENTRY_ID_COVER = "epub-cover-1"
private const val ENTRY_ID_FETCH = "epub-fetch-1"
private const val EXPECTED_SPINE_COUNT = 3
private const val MIN_TOC_COUNT = 4
private const val MIME_IMAGE_PNG = "image/png"
private const val FINGERPRINT_ONE = "1024_1700000000"
private const val FINGERPRINT_TWO = "2048_1700000999"
private const val HTTP_NOT_FOUND = 404
private const val FAKE_EPUB_PATH = "/cache/items/book-1/shared_document.epub"
private const val ALT_ARCHIVE_PATH = "OEBPS/cover.png"

private class MediaStubContext : ContextWrapper(null) {
    override fun getApplicationContext(): Context = this
}

class EpubDocumentStoreAndImageFetcherTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `findCachedEpub prefers shared then direct epub ignores tmp and corrupt files and blocks traversal`() {
        val cacheRoot = File(tempDir, "epub_store_pref")
        val layout = MediaStorageLayout(cacheRoot)
        val store = EpubDocumentStore(cacheRoot)
        val itemDir = checkNotNull(layout.strictItemDir(ENTRY_ID_PREF, create = true))

        assertNull(store.findCachedEpub(ENTRY_ID_PREF))
        assertNull(store.findCachedEpub("../escape"))

        writeMinimalTestEpub(File(itemDir, "staging.epub$MEDIA_TMP_SUFFIX"))
        writeCorruptNonEpubZip(File(itemDir, SHARED_EPUB_FILENAME))
        File(itemDir, "garbage.epub").writeText("not a zip")
        assertNull(store.findCachedEpub(ENTRY_ID_PREF))

        val directFile = writeMinimalTestEpub(File(itemDir, DIRECT_EPUB_FILENAME), title = "Direct")
        assertEquals(directFile.canonicalPath, store.findCachedEpub(ENTRY_ID_PREF)?.canonicalPath)

        val sharedFile = writeMinimalTestEpub(File(itemDir, SHARED_EPUB_FILENAME), title = "Shared")
        assertEquals(sharedFile.canonicalPath, store.findCachedEpub(ENTRY_ID_PREF)?.canonicalPath)
    }

    @Test
    fun `openSession loads package weights chapter blocks inline assets and search hits`() {
        val cacheRoot = File(tempDir, "epub_store_session")
        val layout = MediaStorageLayout(cacheRoot)
        val store = EpubDocumentStore(cacheRoot)
        val sharedFile = checkNotNull(layout.sharedEpubFile(ENTRY_ID_SESSION, createParent = true))
        writeMinimalTestEpub(sharedFile)

        val candidate = checkNotNull(store.findCachedEpub(ENTRY_ID_SESSION))
        checkNotNull(store.openSession(candidate)).use { session ->
            assertFalse(session.isClosed)
            val pkg = checkNotNull(session.loadPackage())
            assertEquals(TEST_EPUB_TITLE, pkg.metadata.title)
            assertEquals(EXPECTED_SPINE_COUNT, pkg.spine.size)
            assertTrue(pkg.spine[0].linear && pkg.spine[1].linear && !pkg.spine[2].linear)
            assertTrue(pkg.toc.size >= MIN_TOC_COUNT)
            assertTrue(pkg.toc.any { entry -> entry.depth == 1u && entry.fragment != null })

            val weights = session.computeSpineWeights()
            assertEquals(EXPECTED_SPINE_COUNT, weights.size)
            assertTrue(weights.all { weight -> weight > 0.0 })

            val ch0 = checkNotNull(session.renderChapter(0))
            assertEquals(0, ch0.spineIndex)
            assertTrue(ch0.document.blocks.isNotEmpty())
            assertTrue(
                ch0.document.blocks.any { block ->
                    block is ArticleBlock.ImageBlock && block.url == TEST_EPUB_DIAGRAM_ASSET_URL
                }
            )
            assertTrue(
                ch0.document.blocks.any { block ->
                    block is ArticleBlock.Paragraph && TEST_EPUB_LINK_TO_CH2_HREF in block.html
                }
            )

            val activeImg =
                checkNotNull(
                    store.readImageResource(candidate.canonicalPath, TEST_EPUB_DIAGRAM_ARCHIVE_PATH)
                )
            assertEquals(MIME_IMAGE_PNG, activeImg.mediaType)
            assertArrayEquals(TEST_EPUB_DIAGRAM_PNG_BYTES, activeImg.bytes)
            assertTrue(session.searchText(TEST_EPUB_SEARCH_TERM_CH1).any { it.spineIndex == 0u })
            assertTrue(session.searchText(TEST_EPUB_SEARCH_TERM_CH2).any { it.spineIndex == 1u })
        }
    }

    @Test
    fun `openSession double close is safe post-close calls return empty and store falls back for images`() {
        val cacheRoot = File(tempDir, "epub_store_close")
        val layout = MediaStorageLayout(cacheRoot)
        val store = EpubDocumentStore(cacheRoot)
        val sharedFile = checkNotNull(layout.sharedEpubFile(ENTRY_ID_SESSION, createParent = true))
        writeMinimalTestEpub(sharedFile)

        val candidate = checkNotNull(store.findCachedEpub(ENTRY_ID_SESSION))
        val session = checkNotNull(store.openSession(candidate))
        session.close()
        session.close()

        assertTrue(session.isClosed)
        assertNull(session.loadPackage())
        assertTrue(session.computeSpineWeights().isEmpty())
        assertNull(session.renderChapter(0))
        assertNull(session.readImageResource(TEST_EPUB_DIAGRAM_ARCHIVE_PATH))
        assertTrue(session.searchText(TEST_EPUB_SEARCH_TERM_CH1).isEmpty())

        val fallbackImg =
            checkNotNull(
                store.readImageResource(candidate.canonicalPath, TEST_EPUB_DIAGRAM_ARCHIVE_PATH)
            )
        assertArrayEquals(TEST_EPUB_DIAGRAM_PNG_BYTES, fallbackImg.bytes)
    }

    @Test
    fun `extractEpubMetadataResultOnDevice extracts fields and cover and rejects drm or corrupt archives`() =
        runTest {
            val validFile = writeMinimalTestEpub(File(tempDir, "valid_meta.epub"))
            val metadata = extractEpubMetadataResultOnDevice(validFile).getOrThrow()
            assertEquals(TEST_EPUB_TITLE, metadata.title)
            assertEquals(listOf(TEST_EPUB_CREATOR), metadata.creators)
            assertEquals(TEST_EPUB_SUMMARY, metadata.summary)
            assertEquals(TEST_EPUB_ISBN_NORMALIZED, metadata.isbn)
            assertEquals(TEST_EPUB_RELEASE_YEAR, metadata.releaseYear)
            assertEquals(MIME_IMAGE_PNG, metadata.coverMimeType)
            assertArrayEquals(TEST_EPUB_COVER_PNG_BYTES, metadata.coverBytes)

            val drmFile = writeEncryptedDrmTestEpub(File(tempDir, "drm_meta.epub"))
            val drmResult = extractEpubMetadataResultOnDevice(drmFile)
            assertTrue(drmResult.isFailure)
            val drmErr =
                assertInstanceOf(IllegalArgumentException::class.java, drmResult.exceptionOrNull())
            assertTrue(drmErr.message.orEmpty().contains("DRM"))
            assertInstanceOf(EpubException.EncryptedDrm::class.java, drmErr.cause)

            val corruptFile = writeCorruptNonEpubZip(File(tempDir, "corrupt_meta.epub"))
            val corruptResult = extractEpubMetadataResultOnDevice(corruptFile)
            assertTrue(corruptResult.isFailure)
            val corruptErr =
                assertInstanceOf(
                    IllegalArgumentException::class.java,
                    corruptResult.exceptionOrNull(),
                )
            assertTrue(corruptErr.message.orEmpty().contains("Invalid"))
        }

    @Test
    fun `persistExtractedEpubCover writes valid png and rejects html svg or empty bytes`() {
        val layout = MediaStorageLayout(File(tempDir, "epub_cover_persist"))
        val htmlBytes = "<!DOCTYPE html><html><body>cover</body></html>".toByteArray(Charsets.UTF_8)
        val svgBytes = "<svg xmlns=\"http://www.w3.org/2000/svg\"/>".toByteArray(Charsets.UTF_8)

        assertNull(persistExtractedEpubCover(layout, ENTRY_ID_COVER, htmlBytes))
        assertNull(persistExtractedEpubCover(layout, ENTRY_ID_COVER, svgBytes))
        assertNull(persistExtractedEpubCover(layout, ENTRY_ID_COVER, ByteArray(0)))
        assertNull(layout.itemImageFile(ENTRY_ID_COVER, EPUB_COVER_IMAGE_FILE_KEY))

        val persisted =
            checkNotNull(
                persistExtractedEpubCover(layout, ENTRY_ID_COVER, TEST_EPUB_COVER_PNG_BYTES)
            )
        assertTrue(persisted.isFile)
        assertArrayEquals(TEST_EPUB_COVER_PNG_BYTES, persisted.readBytes())
    }

    @Test
    fun `EpubAssetImage keyer produces stable distinct keys with fingerprint archivePath and retryAttempt`() {
        val keyer = RocheImageKeyer()
        val options = Options(MediaStubContext())
        val base =
            RocheImageModel.EpubAssetImage(
                epubFilePath = FAKE_EPUB_PATH,
                archivePath = TEST_EPUB_DIAGRAM_ARCHIVE_PATH,
                epubFingerprint = FINGERPRINT_ONE,
                offlineItemId = ENTRY_ID_FETCH,
            )
        val same = base.copy()
        val diffFingerprint = base.copy(epubFingerprint = FINGERPRINT_TWO)
        val diffArchive = base.copy(archivePath = ALT_ARCHIVE_PATH)
        val retried = base.copy(retryAttempt = 1)

        val baseKey = keyer.key(base, options)
        assertEquals(baseKey, keyer.key(same, options))
        assertTrue(FINGERPRINT_ONE in baseKey)
        assertTrue(TEST_EPUB_DIAGRAM_ARCHIVE_PATH in baseKey)

        assertNotEquals(baseKey, keyer.key(diffFingerprint, options))
        assertNotEquals(baseKey, keyer.key(diffArchive, options))
        assertNotEquals(baseKey, keyer.key(retried, options))
        assertEquals(base.cooldownKey, retried.cooldownKey)
        assertEquals(base, validateRocheImageRequestData(base))
    }

    @Test
    fun `fetchEpubAsset loads contained png with zero temp files and rejects traversal sibling dir and markup`() =
        runTest {
            val env = TestRocheEnv(tempDir, "epub_asset_fetcher.preferences_pb")
            val cacheRoot = File(tempDir, "offline_media_epub")
            val layout = MediaStorageLayout(cacheRoot)
            val containedEpub =
                checkNotNull(layout.sharedEpubFile(ENTRY_ID_FETCH, createParent = true))
            writeMinimalTestEpub(containedEpub, includeMaliciousAssets = true)
            val siblingEpub =
                writeMinimalTestEpub(File(cacheRoot, "${ITEMS_SUBDIR}_sibling/outside.epub"))
            val parentOutsideEpub = writeMinimalTestEpub(File(cacheRoot, "outside.epub"))
            val pipeline = createTestImagePipeline(env, layout)

            try {
                val filesBefore = snapshotRegularFiles(cacheRoot)
                val validModel =
                    RocheImageModel.EpubAssetImage(
                        epubFilePath = containedEpub.canonicalPath,
                        archivePath = TEST_EPUB_DIAGRAM_ARCHIVE_PATH,
                        epubFingerprint = FINGERPRINT_ONE,
                        offlineItemId = ENTRY_ID_FETCH,
                    )
                val result = pipeline.fetchEpubAsset(validModel)
                assertEquals(DataSource.DISK, result.dataSource)
                assertEquals(MIME_IMAGE_PNG, result.mimeType)
                assertArrayEquals(
                    TEST_EPUB_DIAGRAM_PNG_BYTES,
                    result.source.use { source -> source.source().readByteArray() },
                )
                assertEquals(filesBefore, snapshotRegularFiles(cacheRoot))

                val traversalPath =
                    "${checkNotNull(layout.itemsDir).path}/$ENTRY_ID_FETCH/../../outside.epub"
                val rejectedModels =
                    listOf(
                        validModel.copy(epubFilePath = siblingEpub.canonicalPath),
                        validModel.copy(epubFilePath = parentOutsideEpub.canonicalPath),
                        validModel.copy(epubFilePath = traversalPath),
                        validModel.copy(archivePath = TEST_EPUB_SVG_ARCHIVE_PATH),
                        validModel.copy(archivePath = TEST_EPUB_SPOOFED_PNG_ARCHIVE_PATH),
                    )
                for (badModel in rejectedModels) {
                    val failure = runCatching {
                        pipeline.fetchEpubAsset(badModel)
                    }
                        .exceptionOrNull()
                    assertInstanceOf(IOException::class.java, failure)
                }
            } finally {
                env.close()
            }
        }

    private fun createTestImagePipeline(
        env: TestRocheEnv,
        layout: MediaStorageLayout,
    ): RocheImageSourcePipeline =
        RocheImageSourcePipeline(
            mediaStorageLayout = layout,
            serverApi =
                tailnetServerApi(
                    HttpTransport { HttpResponse(statusCode = HTTP_NOT_FOUND, body = "") }
                ),
            settings = env.settings,
            epubDocumentStore = EpubDocumentStore(layout.rootDir),
        )

    private fun snapshotRegularFiles(root: File): Set<String> =
        root.walkTopDown().filter(File::isFile).map { file -> file.canonicalPath }.toSet()
}
