package com.grayvines.roche.data

import com.grayvines.roche.core.ENTRY_KIND_ARTICLE
import com.grayvines.roche.core.TEST_MINIMAL_PDF_BYTES
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.buildMinimalTestEpubBytes
import com.grayvines.roche.data.feeds.MIME_TYPE_EPUB
import com.grayvines.roche.data.feeds.MIME_TYPE_PDF
import com.grayvines.roche.data.feeds.STALE_STAGING_MAX_AGE_MS
import com.grayvines.roche.data.feeds.SharedDocumentCacheStore
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.media.MEDIA_TMP_SUFFIX
import com.grayvines.roche.media.MediaStorageLayout
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val HTTP_OK = 200
private const val HTTP_CREATED = 201
private const val SEEDED_TIMESTAMP = "2026-06-01T10:00:00Z"
private const val SEEDED_HLC = "001780308000000-0001-peer-a"
private const val SWEEP_NOW_MS = 1_700_000_000_000L
private const val ONE_MINUTE_MS = 60_000L
private const val TEN_SECONDS_MS = 10_000L

class DocumentImportHardeningTest {
    @TempDir lateinit var tempDir: File

    private var envOrNull: TestRocheEnv? = null
    private val env: TestRocheEnv
        get() = checkNotNull(envOrNull)

    @BeforeEach
    fun setUp() {
        envOrNull = TestRocheEnv(tempDir, "doc_import_hardening.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        envOrNull?.close()
        envOrNull = null
    }

    @Test
    fun `importDocument serializes commits through withItemFileWrite updating disk tracker and resisting stale eviction`() =
        runTest {
            pairSettings(env)
            val cacheDir = File(tempDir, "coord_lock_epoch")
            val layout = MediaStorageLayout(cacheDir)
            val serverEntryId = "server-epub-epoch-1"
            val transport = HttpTransport {
                HttpResponse(
                    statusCode = HTTP_CREATED,
                    body =
                        """{"id":"$serverEntryId","title":"Locked Handbook","content_type":"epub","was_newly_inserted":true}""",
                )
            }
            val repository = pairedRepository(env, transport, cacheDir = cacheDir, vpnActive = true)
            val coordinator =
                DocumentImportCoordinator(
                    database = env.database,
                    repository = repository,
                    serverApi = tailnetServerApi(transport),
                    settings = env.settings,
                    sharedDocumentCacheStore = SharedDocumentCacheStore(cacheDir),
                    mediaStorageLayout = layout,
                )

            // Prime OfflineDiskUsageTracker before import so incremental refreshItem() is exercised
            assertTrue(repository.offlineCacheManager.cachedBytesByEntryId().isEmpty())
            val staleEpoch = repository.offlineCacheManager.prepareDeferredEviction(serverEntryId)

            val epubBytes = buildMinimalTestEpubBytes()
            val outcome =
                assertInstanceOf(
                    DocumentImportOutcome.Imported::class.java,
                    coordinator.importDocument(
                        stream = ByteArrayInputStream(epubBytes),
                        displayName = "handbook.epub",
                        hintedMimeType = MIME_TYPE_EPUB,
                    ),
                )
            assertEquals(serverEntryId, outcome.entryId)
            val trackedBytes =
                repository.offlineCacheManager.cachedBytesByEntryId()[serverEntryId] ?: 0L
            assertTrue(trackedBytes >= epubBytes.size.toLong())

            // Even if DB flag were cleared, a stale deferred eviction epoch must skip newly
            // committed files because withItemFileWrite advanced the item's cache epoch.
            env.database.dao().updateItemCachedOffline(serverEntryId, false)
            repository.offlineCacheManager.evictFilesIfEpochUnchanged(serverEntryId, staleEpoch)

            val cachedFile = checkNotNull(layout.sharedEpubFile(serverEntryId))
            assertTrue(cachedFile.isFile)
            val updatedTrackedBytes =
                repository.offlineCacheManager.cachedBytesByEntryId()[serverEntryId] ?: 0L
            assertTrue(updatedTrackedBytes >= epubBytes.size.toLong())
        }

    @Test
    fun `importDocument existing server upload upgrades article contentType to epub and revives deleted inboxState`() =
        runTest {
            pairSettings(env)
            val cacheDir = File(tempDir, "coord_existing_revive")
            val layout = MediaStorageLayout(cacheDir)
            val entryId = "server-existing-epub-1"
            val dao = env.database.dao()
            dao.upsertEntry(
                EntryEntity(
                    id = entryId,
                    kind = ENTRY_KIND_ARTICLE,
                    title = "Old Article Stub",
                    url = "https://books.example.com/manual",
                    createdAt = SEEDED_TIMESTAMP,
                    updatedAt = SEEDED_TIMESTAMP,
                    hlc = SEEDED_HLC,
                )
            )
            dao.upsertEntryContent(EntryContentEntity(entryId = entryId, contentType = "article"))
            dao.upsertEntryState(
                EntryStateEntity(
                    entryId = entryId,
                    inboxState = "deleted",
                    updatedAt = SEEDED_TIMESTAMP,
                    isCachedOffline = false,
                    hlc = SEEDED_HLC,
                    isLocalDirty = true,
                )
            )

            val transport = HttpTransport {
                HttpResponse(
                    statusCode = HTTP_OK,
                    body =
                        """{"id":"$entryId","title":"Upgraded Handbook","content_type":"epub","was_newly_inserted":false}""",
                )
            }
            val coordinator =
                DocumentImportCoordinator(
                    database = env.database,
                    repository =
                        pairedRepository(env, transport, cacheDir = cacheDir, vpnActive = true),
                    serverApi = tailnetServerApi(transport),
                    settings = env.settings,
                    sharedDocumentCacheStore = SharedDocumentCacheStore(cacheDir),
                    mediaStorageLayout = layout,
                )

            val outcome =
                assertInstanceOf(
                    DocumentImportOutcome.Imported::class.java,
                    coordinator.importDocument(
                        stream = ByteArrayInputStream(buildMinimalTestEpubBytes()),
                        displayName = "manual.epub",
                        hintedMimeType = MIME_TYPE_EPUB,
                        wantToRead = true,
                    ),
                )
            assertEquals(entryId, outcome.entryId)
            assertTrue(outcome.uploadedToServer)
            assertTrue(outcome.deduplicated)

            val content = checkNotNull(dao.getEntryContentById(entryId))
            assertEquals("epub", content.contentType)
            val state = checkNotNull(dao.getEntryStateById(entryId))
            assertEquals("none", state.inboxState)
            assertTrue(state.isCachedOffline)
            assertEquals("", state.hlc)
            assertFalse(state.isLocalDirty)
            assertTrue(dao.hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, entryId) > 0)
            assertTrue(checkNotNull(layout.sharedEpubFile(entryId)).isFile)
        }

    @Test
    fun `offline fallback marks public sourceUrl entries dirty for sync while keeping localonly schemes clean`() =
        runTest {
            pairSettings(env)
            val cacheDir = File(tempDir, "coord_public_source_dirty")
            val transport = HttpTransport { throw IOException("Server offline") }
            val repository = pairedRepository(env, transport, cacheDir = cacheDir, vpnActive = true)
            val coordinator =
                DocumentImportCoordinator(
                    database = env.database,
                    repository = repository,
                    serverApi = tailnetServerApi(transport),
                    settings = env.settings,
                    sharedDocumentCacheStore = SharedDocumentCacheStore(cacheDir),
                    mediaStorageLayout = MediaStorageLayout(cacheDir),
                )

            val publicUrl = "https://arxiv.org/pdf/2401.12345"
            val publicOutcome =
                coordinator.importDocument(
                    stream = ByteArrayInputStream(TEST_MINIMAL_PDF_BYTES),
                    displayName = "2401.12345.pdf",
                    hintedMimeType = MIME_TYPE_PDF,
                    wantToRead = true,
                    sourceUrl = publicUrl,
                )
            val publicImported =
                assertInstanceOf(DocumentImportOutcome.Imported::class.java, publicOutcome)
            assertFalse(publicImported.uploadedToServer)

            val dao = env.database.dao()
            val publicEntry = checkNotNull(dao.getEntryById(publicImported.entryId))
            assertEquals(publicUrl, publicEntry.url)
            assertTrue(publicEntry.isLocalDirty)
            assertTrue(checkNotNull(dao.getEntryStateById(publicImported.entryId)).isLocalDirty)
            val publicMembership =
                dao.getCollectionEntriesForEntry(publicImported.entryId).first {
                    it.collectionId == WANT_TO_READ_COLLECTION_ID
                }
            assertTrue(publicMembership.isLocalDirty)

            val localOutcome =
                coordinator.importDocument(
                    stream = ByteArrayInputStream(buildMinimalTestEpubBytes()),
                    displayName = "private-book.epub",
                    hintedMimeType = MIME_TYPE_EPUB,
                    wantToRead = true,
                    sourceUrl = null,
                )
            val localImported =
                assertInstanceOf(DocumentImportOutcome.Imported::class.java, localOutcome)
            assertFalse(checkNotNull(dao.getEntryById(localImported.entryId)).isLocalDirty)
            assertFalse(checkNotNull(dao.getEntryStateById(localImported.entryId)).isLocalDirty)
            val localMembership =
                dao.getCollectionEntriesForEntry(localImported.entryId).first {
                    it.collectionId == WANT_TO_READ_COLLECTION_ID
                }
            assertFalse(localMembership.isLocalDirty)
        }

    @Test
    fun `sweepStaleStagingFiles deletes expired stage_doc tmp files while keeping fresh and unrelated files`() {
        val cacheDir = File(tempDir, "sweep_staging")
        cacheDir.mkdirs()
        val staleTs = SWEEP_NOW_MS - STALE_STAGING_MAX_AGE_MS - ONE_MINUTE_MS
        val staleStage =
            createTimedFile(cacheDir, "stage_doc_old_1$MEDIA_TMP_SUFFIX", "stale", staleTs)
        val freshStage =
            createTimedFile(
                cacheDir,
                "stage_doc_fresh_2$MEDIA_TMP_SUFFIX",
                "fresh",
                SWEEP_NOW_MS - TEN_SECONDS_MS,
            )
        val unrelatedTmp =
            createTimedFile(cacheDir, "other_cache$MEDIA_TMP_SUFFIX", "keep", staleTs)
        val unrelatedEpub = createTimedFile(cacheDir, "stage_doc_old.epub", "keep-epub", staleTs)

        val store = SharedDocumentCacheStore(cacheDir)
        val deleted = store.sweepStaleStagingFiles(STALE_STAGING_MAX_AGE_MS, nowMs = SWEEP_NOW_MS)

        assertEquals(1, deleted)
        assertFalse(staleStage.exists())
        assertTrue(freshStage.isFile)
        assertTrue(unrelatedTmp.isFile)
        assertTrue(unrelatedEpub.isFile)
        assertEquals(0, SharedDocumentCacheStore(null).sweepStaleStagingFiles(nowMs = SWEEP_NOW_MS))
    }

    private fun createTimedFile(dir: File, name: String, text: String, modifiedMs: Long): File {
        val file = File(dir, name)
        file.writeText(text)
        file.setLastModified(modifiedMs)
        return file
    }
}
