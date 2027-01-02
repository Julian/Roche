package com.grayvines.roche.ui.reader

import androidx.compose.runtime.snapshots.Snapshot
import coil3.decode.DataSource
import com.grayvines.roche.core.MAX_NON_FINISH_EPUB_PROGRESS
import com.grayvines.roche.core.TEST_EPUB_COVER_PNG_BYTES
import com.grayvines.roche.core.TEST_EPUB_DIAGRAM_ARCHIVE_PATH
import com.grayvines.roche.core.TEST_EPUB_DIAGRAM_ASSET_URL
import com.grayvines.roche.core.TEST_EPUB_LINK_TO_CH2_HREF
import com.grayvines.roche.core.TEST_EPUB_TITLE
import com.grayvines.roche.core.isLocalDocumentUrl
import com.grayvines.roche.core.writeEncryptedDrmTestEpub
import com.grayvines.roche.core.writeMinimalTestEpub
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.feeds.EPUB_COVER_IMAGE_FILE_KEY
import com.grayvines.roche.data.feeds.persistExtractedEpubCover
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.tailnetServerApi
import com.grayvines.roche.media.EpubDocumentStore
import com.grayvines.roche.media.MediaStorageLayout
import com.grayvines.roche.media.RocheImageModel
import com.grayvines.roche.media.RocheImageSourcePipeline
import com.grayvines.roche.media.buildEntryImageModels
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.inbox.buildEntrySecondaryActions
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uniffi.roche_core.EpubReadingPosition

private const val BOOK_URL = "https://example.com/book.epub"
private const val HTTP_NOT_FOUND = 404
private const val CONDITION_TIMEOUT_MS = 5_000L
private const val POLL_INTERVAL_MS = 5L
private const val NANOS_PER_MS = 1_000_000L
private const val DEBOUNCE_ADVANCE_MS = 700L
private const val RETRY_GRACE_ADVANCE_MS = 500L
private const val NON_FINISH_PROGRESS_CEILING = 0.98
private const val PROGRESS_EPSILON = 1e-6
private const val BROKEN_CONTAINER_XML =
    """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>"""

private data class RecordedProgressUpdate(
    val entryId: String,
    val overallProgress: Double,
    val position: EpubReadingPosition,
    val markFinished: Boolean,
)

@OptIn(ExperimentalCoroutinesApi::class)
class EpubReaderControllerAndCoverTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `LocalOfflineCover and buildEntryImageModels only emit fallback cover when enabled and no other thumbnail exists`() {
        assertTrue(buildEntryImageModels(offlineItemId = "book-1").isEmpty())
        assertTrue(
            buildEntryImageModels(offlineItemId = "   ", includeLocalOfflineCover = true).isEmpty()
        )
        assertEquals(
            listOf(RocheImageModel.LocalOfflineCover(offlineItemId = "book-1")),
            buildEntryImageModels(offlineItemId = "book-1", includeLocalOfflineCover = true),
        )

        val withPublic =
            buildEntryImageModels(
                leadingPublicUrls = listOf("https://cdn.example.com/cover.png"),
                offlineItemId = "book-1",
                includeLocalOfflineCover = true,
            )
        assertEquals(2, withPublic.size)
        assertInstanceOf(RocheImageModel.PublicImage::class.java, withPublic[0])
        assertEquals(RocheImageModel.LocalOfflineCover(offlineItemId = "book-1"), withPublic[1])

        val withServerMedia =
            buildEntryImageModels(
                serverMediaId = "media-42",
                offlineItemId = "book-1",
                includeLocalOfflineCover = true,
            )
        assertEquals(2, withServerMedia.size)
        assertInstanceOf(RocheImageModel.ServerMediaImage::class.java, withServerMedia[0])
        assertEquals(
            RocheImageModel.LocalOfflineCover(offlineItemId = "book-1"),
            withServerMedia[1],
        )

        val withFallback =
            buildEntryImageModels(
                fallbackPublicUrls = listOf("https://cdn.example.com/fallback.png"),
                offlineItemId = "book-1",
                includeLocalOfflineCover = true,
            )
        assertEquals(2, withFallback.size)
        assertInstanceOf(RocheImageModel.PublicImage::class.java, withFallback[0])
        assertEquals(RocheImageModel.LocalOfflineCover(offlineItemId = "book-1"), withFallback[1])

        assertThrows(IllegalArgumentException::class.java) {
            RocheImageModel.LocalOfflineCover(offlineItemId = "   ")
        }
        assertThrows(IllegalArgumentException::class.java) {
            RocheImageModel.LocalOfflineCover(offlineItemId = "book-1", fileKey = "../secret")
        }
    }

    @Test
    fun `RocheImageSourcePipeline fetchLocalOfflineCover loads valid epub_cover png and rejects missing traversal and html`() =
        runTest {
            val env = TestRocheEnv(tempDir, "local_offline_cover.preferences_pb")
            val cacheRoot = File(tempDir, "offline_cover_root")
            val layout = MediaStorageLayout(cacheRoot)
            val pipeline =
                RocheImageSourcePipeline(
                    mediaStorageLayout = layout,
                    serverApi =
                        tailnetServerApi(
                            HttpTransport { HttpResponse(statusCode = HTTP_NOT_FOUND, body = "") }
                        ),
                    settings = env.settings,
                    epubDocumentStore = EpubDocumentStore(layout.rootDir),
                )
            try {
                assertNotNull(
                    persistExtractedEpubCover(layout, "book-valid", TEST_EPUB_COVER_PNG_BYTES)
                )
                val fetched =
                    pipeline.fetchLocalOfflineCover(
                        RocheImageModel.LocalOfflineCover(offlineItemId = "book-valid")
                    )
                assertEquals(DataSource.DISK, fetched.dataSource)
                assertArrayEquals(
                    TEST_EPUB_COVER_PNG_BYTES,
                    fetched.source.use { src -> src.source().readByteArray() },
                )

                val outsideCover = File(cacheRoot, "escape/images/$EPUB_COVER_IMAGE_FILE_KEY")
                outsideCover.parentFile?.mkdirs()
                outsideCover.writeBytes(TEST_EPUB_COVER_PNG_BYTES)
                val htmlCover =
                    checkNotNull(layout.itemImageFile("book-html", EPUB_COVER_IMAGE_FILE_KEY, true))
                htmlCover.writeText("<!DOCTYPE html><html><body>not a png</body></html>")

                val rejected =
                    listOf(
                        RocheImageModel.LocalOfflineCover("book-missing"),
                        RocheImageModel.LocalOfflineCover("../escape"),
                        RocheImageModel.LocalOfflineCover("book-html"),
                    )
                for (badModel in rejected) {
                    assertNull(pipeline.findOfflineFile(badModel))
                    val err = runCatching {
                        pipeline.fetchLocalOfflineCover(badModel)
                    }
                        .exceptionOrNull()
                    assertInstanceOf(IOException::class.java, err)
                }
            } finally {
                env.close()
            }
        }

    @Test
    fun `resolveInlineImageModel fails closed for external trackers when epubAssetSource is set and resolves epub-asset`() {
        val epubSource =
            LocalEpubAssetSource("/cache/items/book-1/shared_document.epub", "2048_1700000000")
        assertNull(resolveInlineImageModel("https://tracker.example/pixel.png", epubSource, "b1"))
        assertNull(resolveInlineImageModel("epub-asset://../secret.png", epubSource, "b1"))
        assertEquals(
            RocheImageModel.EpubAssetImage(
                epubFilePath = epubSource.canonicalPath,
                archivePath = TEST_EPUB_DIAGRAM_ARCHIVE_PATH,
                epubFingerprint = epubSource.fingerprint,
                offlineItemId = "b1",
                retryAttempt = 2,
            ),
            resolveInlineImageModel(
                TEST_EPUB_DIAGRAM_ASSET_URL,
                epubSource,
                "b1",
                retryAttempt = 2,
            ),
        )
        assertNull(resolveInlineImageModel(TEST_EPUB_DIAGRAM_ASSET_URL, null, "b1"))
        assertEquals(
            RocheImageModel.PublicImage("https://cdn.example.com/diagram.png", "art-1"),
            resolveInlineImageModel("https://cdn.example.com/diagram.png", null, "art-1"),
        )
    }

    @Test
    fun `resolveReaderEndCardModel and buildEntrySecondaryActions hide Share CTA for blank and local document urls`() {
        val hiddenEntries =
            listOf(
                testBookEntry("doc-server-1", url = ""),
                testBookEntry("doc-local-epub", url = "localepub://doc-local-epub"),
                testBookEntry("doc-local-pdf", url = "localpdf://doc-local-pdf"),
            )
        for (entry in hiddenEntries) {
            val isLocalDoc = isLocalDocumentUrl(entry.url)
            val endCard = resolveReaderEndCardModel(entry, isLocalPdf = isLocalDoc)
            assertFalse(endCard.showShareCta)
            assertNull(endCard.externalUrl)

            val labels = secondaryActionLabels(entry, isLocalDoc)
            assertFalse("Share…" in labels)
            assertFalse("Open Original URL ↗" in labels)
        }

        val remoteEntry = testBookEntry("doc-remote-epub", url = BOOK_URL)
        val remoteEndCard = resolveReaderEndCardModel(remoteEntry, isLocalPdf = false)
        assertTrue(remoteEndCard.showShareCta)
        assertEquals(BOOK_URL, remoteEndCard.externalUrl)

        val remoteLabels = secondaryActionLabels(remoteEntry, isLocalDoc = false)
        assertTrue("Share…" in remoteLabels)
        assertTrue("Open Original URL ↗" in remoteLabels)
    }

    @Test
    fun `ReaderEpubController syncSession opens package computes weights renders chapter 0 navigates to chapter 1 and goes back`() =
        runTest {
            val (store, entryId) = createCachedMinimalEpub("ctrl_nav", "ctrl-nav-1")
            val updates = CopyOnWriteArrayList<RecordedProgressUpdate>()
            val controller = createController(entryId, store, updates)
            try {
                controller.syncSession(store, BOOK_URL, isDownloadingOffline = false, null)
                assertEquals(EpubReaderPhase.Ready, controller.phase)
                assertEquals(TEST_EPUB_TITLE, controller.epubPackage?.metadata?.title)
                assertEquals(3, controller.spineCount)
                assertNotNull(controller.assetSource)

                awaitChapterReady(controller, spineIndex = 0, waitForWeights = true)
                controller.markRestoreApplied(checkNotNull(controller.pendingRestore), 0.0, true)
                Snapshot.sendApplyNotifications()
                assertEquals(0, controller.roundedProgressPercent)
                assertTrue(controller.isReadyForScrollTracking)

                controller.navigateToChapter(spineIndex = 1, pushHistory = true)
                assertEquals(1, controller.currentSpineIndex)
                assertTrue(controller.canGoBack)
                assertEquals(0, controller.jumpHistory.single().spineIndex)
                assertEquals(1u, checkNotNull(updates.lastOrNull()).position.spineIndex)

                awaitChapterReady(controller, spineIndex = 1)
                controller.markRestoreApplied(checkNotNull(controller.pendingRestore), 0.0, true)
                Snapshot.sendApplyNotifications()
                assertNotEquals(33, controller.roundedProgressPercent)
                assertTrue(controller.roundedProgressPercent in 35..80)

                controller.goBack()
                assertEquals(0, controller.currentSpineIndex)
                assertFalse(controller.canGoBack)
                awaitChapterReady(controller, spineIndex = 0)
                assertEquals(0, controller.currentChapter?.spineIndex)
            } finally {
                controller.close()
            }
        }

    @Test
    fun `ReaderEpubController handleAnchorNavigation jumps to valid spine anchor and ignores unresolved fragments`() =
        runTest {
            val (store, entryId) = createCachedMinimalEpub("ctrl_anchor", "ctrl-anchor-1")
            val controller = createController(entryId, store)
            try {
                controller.syncSession(store, BOOK_URL, isDownloadingOffline = false, null)
                awaitChapterReady(controller, spineIndex = 0)
                controller.markRestoreApplied(checkNotNull(controller.pendingRestore), 0.0, true)

                controller.handleAnchorNavigation("#prose-does-not-exist")
                assertEquals(0, controller.currentSpineIndex)
                assertTrue(controller.jumpHistory.isEmpty())
                assertNull(controller.pendingRestore)

                controller.handleAnchorNavigation(TEST_EPUB_LINK_TO_CH2_HREF)
                assertEquals(1, controller.currentSpineIndex)
                assertEquals("prose-sec-2", controller.currentActiveFragment)
                assertEquals(0, controller.jumpHistory.single().spineIndex)

                awaitChapterReady(controller, spineIndex = 1)
                assertEquals("prose-sec-2", controller.pendingRestore?.fragment)
            } finally {
                controller.close()
            }
        }

    @Test
    fun `ReaderEpubController onScrollObserved clears null fragment clamps non-finish progress and guards auto-finish`() =
        runTest {
            val (store, entryId) = createCachedMinimalEpub("ctrl_scroll", "ctrl-scroll-1")
            val updates = CopyOnWriteArrayList<RecordedProgressUpdate>()
            val controller = createController(entryId, store, updates, initialProgress = 0.1)
            try {
                controller.syncSession(
                    store = store,
                    url = BOOK_URL,
                    isDownloadingOffline = false,
                    savedPosition = EpubReadingPosition(0u, 0.1, "sec-intro", null),
                )
                awaitChapterReady(controller, spineIndex = 0, waitForWeights = true)
                controller.markRestoreApplied(checkNotNull(controller.pendingRestore), 0.1, true)
                assertEquals("sec-intro", controller.currentActiveFragment)

                controller.onScrollObserved(0.4, null, false, true, false, false)
                assertNull(controller.currentActiveFragment)

                // Non-linear spine 2 at 100% yields raw weighted 1.0, clamped strictly < 0.98.
                controller.navigateToChapter(spineIndex = 2, targetProgress = 0.5)
                awaitChapterReady(controller, spineIndex = 2)
                controller.markRestoreApplied(checkNotNull(controller.pendingRestore), 0.5, true)
                updates.clear()
                controller.onScrollObserved(1.0, null, true, true, false, false)
                advanceTimeBy(DEBOUNCE_ADVANCE_MS)
                runCurrent()
                val clamped = checkNotNull(updates.lastOrNull())
                assertEquals(entryId, clamped.entryId)
                assertFalse(clamped.markFinished)
                assertTrue(clamped.overallProgress < NON_FINISH_PROGRESS_CEILING)
                assertEquals(
                    MAX_NON_FINISH_EPUB_PROGRESS,
                    clamped.overallProgress,
                    PROGRESS_EPSILON,
                )

                // Last linear chapter (spine 1) respects suppressAutoFinish = true.
                controller.navigateToChapter(spineIndex = 1, targetProgress = 0.5)
                awaitChapterReady(controller, spineIndex = 1)
                controller.markRestoreApplied(checkNotNull(controller.pendingRestore), 0.5, true)
                controller.onScrollObserved(
                    0.99,
                    null,
                    true,
                    true,
                    false,
                    suppressAutoFinish = true,
                )
                assertFalse(controller.hasAutoFinishedThisSession)
            } finally {
                controller.close()
            }

            // Reopening at the end of the last linear chapter suppresses auto-finish until
            // scrolling
            // back below reset threshold, then triggers auto-finish when allowed.
            val endUpdates = CopyOnWriteArrayList<RecordedProgressUpdate>()
            val endController = createController(entryId, store, endUpdates, initialProgress = 0.95)
            try {
                endController.syncSession(
                    store = store,
                    url = BOOK_URL,
                    isDownloadingOffline = false,
                    savedPosition = EpubReadingPosition(1u, 0.98, null, null),
                )
                awaitChapterReady(endController, spineIndex = 1)
                endController.markRestoreApplied(
                    checkNotNull(endController.pendingRestore),
                    0.98,
                    true,
                )
                assertTrue(endController.startedAtEndOfLastChapter)

                endController.onScrollObserved(0.99, null, true, true, false, false)
                assertFalse(endController.hasAutoFinishedThisSession)

                endController.onScrollObserved(0.5, null, false, true, false, false)
                assertFalse(endController.startedAtEndOfLastChapter)

                endController.onScrollObserved(0.98, null, true, true, false, false)
                assertTrue(endController.hasAutoFinishedThisSession)
                val finishUpdate = checkNotNull(endUpdates.lastOrNull())
                assertEquals(entryId, finishUpdate.entryId)
                assertTrue(finishUpdate.markFinished)
                assertEquals(1.0, finishUpdate.overallProgress, PROGRESS_EPSILON)
                assertEquals(1u, finishUpdate.position.spineIndex)
            } finally {
                endController.close()
            }
        }

    @Test
    fun `ReaderEpubController handles DRM and corrupt remote EPUB and retryDownload evicts broken file before recaching`() =
        runTest {
            val cacheRoot = File(tempDir, "ctrl_error_cache")
            val layout = MediaStorageLayout(cacheRoot)
            val store = EpubDocumentStore(cacheRoot)

            val drmFile = checkNotNull(layout.sharedEpubFile("ctrl-drm-1", createParent = true))
            writeEncryptedDrmTestEpub(drmFile)
            val drmCacheCalls = AtomicInteger(0)
            val drmController =
                createController(
                    "ctrl-drm-1",
                    store,
                    onCacheOffline = { drmCacheCalls.incrementAndGet() },
                )
            try {
                drmController.syncSession(store, BOOK_URL, isDownloadingOffline = false, null)
                val drmPhase =
                    assertInstanceOf(EpubReaderPhase.Unavailable::class.java, drmController.phase)
                assertFalse(drmPhase.canRetryDownload)
                drmController.retryDownload()
                assertEquals(0, drmCacheCalls.get())
                assertTrue(drmFile.isFile)
            } finally {
                drmController.close()
            }

            val corruptFile =
                checkNotNull(layout.sharedEpubFile("ctrl-corrupt-1", createParent = true))
            writeBrokenOpfTestEpub(corruptFile)
            val fileExistedAtCallback = AtomicBoolean(true)
            val retryCacheCalls = AtomicInteger(0)
            val corruptController =
                createController(
                    entryId = "ctrl-corrupt-1",
                    store = store,
                    onCacheOffline = {
                        fileExistedAtCallback.set(corruptFile.exists())
                        retryCacheCalls.incrementAndGet()
                    },
                )
            try {
                corruptController.syncSession(store, BOOK_URL, isDownloadingOffline = false, null)
                val corruptPhase =
                    assertInstanceOf(
                        EpubReaderPhase.Unavailable::class.java,
                        corruptController.phase,
                    )
                assertTrue(corruptPhase.canRetryDownload)

                corruptController.retryDownload()
                assertEquals(EpubReaderPhase.Downloading, corruptController.phase)
                awaitControllerCondition { retryCacheCalls.get() == 1 }
                assertFalse(fileExistedAtCallback.get())
                assertFalse(corruptFile.exists())

                advanceTimeBy(RETRY_GRACE_ADVANCE_MS)
                runCurrent()
                assertEquals(1, corruptController.reloadTick)
            } finally {
                corruptController.close()
            }
        }

    @Test
    fun `ReaderEpubController markRestoreApplied after pre-restore navigation sets hasRestoredInitialPosition true`() =
        runTest {
            val (store, entryId) = createCachedMinimalEpub("ctrl_prerestore", "ctrl-prerestore-1")
            val controller = createController(entryId, store)
            try {
                controller.syncSession(store, BOOK_URL, isDownloadingOffline = false, null)
                assertFalse(controller.hasRestoredInitialPosition)

                // Navigate to chapter 1 BEFORE initial chapter 0 restore is applied.
                controller.navigateToChapter(spineIndex = 1)
                awaitChapterReady(controller, spineIndex = 1)
                val restore = checkNotNull(controller.pendingRestore)
                assertFalse(restore.isInitialRestore)
                assertFalse(controller.hasRestoredInitialPosition)

                controller.markRestoreApplied(restore, settledProgress = 0.0, canScroll = true)
                assertTrue(controller.hasRestoredInitialPosition)
                assertTrue(controller.isReadyForScrollTracking)

                controller.onScrollObserved(0.35, "sec-2", false, true, false, false)
                assertEquals(0.35, controller.currentChapterProgress, PROGRESS_EPSILON)
                assertEquals("sec-2", controller.currentActiveFragment)
            } finally {
                controller.close()
            }
        }

    private fun createCachedMinimalEpub(
        dirName: String,
        entryId: String,
    ): Pair<EpubDocumentStore, String> {
        val cacheRoot = File(tempDir, dirName)
        val layout = MediaStorageLayout(cacheRoot)
        writeMinimalTestEpub(checkNotNull(layout.sharedEpubFile(entryId, createParent = true)))
        return EpubDocumentStore(cacheRoot) to entryId
    }

    private fun TestScope.createController(
        entryId: String,
        store: EpubDocumentStore,
        updates: MutableList<RecordedProgressUpdate>? = null,
        initialProgress: Double = 0.0,
        onCacheOffline: () -> Unit = {},
    ): ReaderEpubController =
        ReaderEpubController(
            entryId = entryId,
            initialEntryProgress = initialProgress,
            initialEntryFinished = false,
            scope = backgroundScope,
            store = store,
            onUpdateEpubProgress = { id, progress, pos, finished ->
                updates?.add(RecordedProgressUpdate(id, progress, pos, finished))
            },
            onCacheOffline = onCacheOffline,
        )

    private suspend fun TestScope.awaitChapterReady(
        controller: ReaderEpubController,
        spineIndex: Int,
        waitForWeights: Boolean = false,
    ) {
        awaitControllerCondition {
            controller.currentChapter?.spineIndex == spineIndex &&
                !controller.isChapterLoading &&
                controller.pendingRestore != null &&
                (!waitForWeights || controller.remainingMinutes != null)
        }
    }

    private suspend fun TestScope.awaitControllerCondition(
        timeoutMs: Long = CONDITION_TIMEOUT_MS,
        predicate: () -> Boolean,
    ) {
        val deadlineNanos = System.nanoTime() + timeoutMs * NANOS_PER_MS
        while (System.nanoTime() < deadlineNanos) {
            runCurrent()
            Snapshot.sendApplyNotifications()
            if (predicate()) return
            withContext(Dispatchers.IO) { Thread.sleep(POLL_INTERVAL_MS) }
        }
        runCurrent()
        Snapshot.sendApplyNotifications()
        assertTrue(
            predicate(),
            "Timed out after ${timeoutMs}ms waiting for ReaderEpubController condition",
        )
    }

    private fun secondaryActionLabels(entry: InboxEntry, isLocalDoc: Boolean): List<String> =
        buildEntrySecondaryActions(
                entry = entry,
                isLocalPdf = isLocalDoc,
                hasFeedSettings = false,
                foundInLinks = emptyList(),
                onAction = {},
                onDismissAndAction = {},
                onShare = {},
                onOpenExternalUrl = {},
            )
            .map { it.label }

    private fun testBookEntry(id: String, url: String): InboxEntry =
        InboxEntry(
            id = id,
            feedId = null,
            feedTitle = "Books",
            title = TEST_EPUB_TITLE,
            url = url,
            author = "Ada Lovelace",
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = ContentType.EPUB,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = true,
            publishedAt = null,
            createdAt = "2026-06-01T10:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
            tags = emptyList(),
            entryKind = EntryKind.BOOK,
        )

    private fun writeBrokenOpfTestEpub(targetFile: File): File {
        targetFile.parentFile?.mkdirs()
        ZipOutputStream(targetFile.outputStream()).use { zip ->
            val entries =
                listOf(
                    "mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII),
                    "META-INF/container.xml" to BROKEN_CONTAINER_XML.toByteArray(Charsets.UTF_8),
                    "OEBPS/content.opf" to "<<<corrupt opf xml>>>".toByteArray(Charsets.UTF_8),
                )
            for ((name, data) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return targetFile
    }
}
