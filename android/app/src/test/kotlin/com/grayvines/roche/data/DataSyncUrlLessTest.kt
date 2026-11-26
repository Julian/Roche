package com.grayvines.roche.data

import com.grayvines.roche.core.LOCAL_PDF_SCHEME
import com.grayvines.roche.data.catalog.ConsumptionStatus
import com.grayvines.roche.data.catalog.EntryKind
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.sync.PeerSyncRequestConfig
import com.grayvines.roche.data.sync.buildTrackedPeerSyncRequest
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val URLLESS_SYNC_NOW_ISO = "2026-11-25T12:00:00Z"
private const val URLLESS_SYNC_PEER = "android-peer-1"

class DataSyncUrlLessTest {
    private var managedDbOrNull: ManagedTestDatabase? = null
    private val database: RocheDatabase
        get() = (managedDbOrNull ?: ManagedTestDatabase().also { managedDbOrNull = it }).database

    @AfterEach
    fun tearDown() {
        managedDbOrNull?.close()
        managedDbOrNull = null
    }

    @Test
    fun `url-less catalog reader entry syncs state without infinite dirty loop`() = runTest {
        val dao = database.dao()
        val hlc = PersistedHlcClock.tick(dao, database.writeLock, URLLESS_SYNC_PEER)
        val docId = "doc-urlless-1"
        seedDirtyEntry(
            dao = dao,
            hlc = hlc,
            seed =
                DirtyEntrySeed(
                    id = docId,
                    kind = EntryKind.PAPER,
                    title = "Internal Technical Report",
                    url = null,
                    inboxState = "none",
                    progress = 0.65,
                    contentType = "pdf",
                ),
        )

        val batch = buildSyncBatch(dao)
        val wireDoc = batch.request.entries.single { it.id == docId }
        assertNull(wireDoc.url)
        assertNotNull(wireDoc.content)
        val wireState = checkNotNull(wireDoc.state)
        assertEquals("none", wireState.inboxState)
        assertEquals(0.65, wireState.progress, 1e-6)
        assertTrue(docId in batch.sentStateHlcById)

        reconcilePeerSyncResponse(
            dao = dao,
            writeLock = database.writeLock,
            response =
                PeerSyncResponseDto(serverPeerId = "server", syncTimestamp = URLLESS_SYNC_NOW_ISO),
            localPeerId = URLLESS_SYNC_PEER,
            sentBatch = batch,
        )
        assertEquals(false, dao.getEntryStateById(docId)?.isLocalDirty)
        assertEquals(false, dao.getEntryById(docId)?.isLocalDirty)
    }

    @Test
    fun `unsyncable localpdf credentialed urls and blank-url unread inbox entries stay excluded or stripped`() =
        runTest {
            val dao = database.dao()
            val hlc = PersistedHlcClock.tick(dao, database.writeLock, URLLESS_SYNC_PEER)
            val localPdfId = "doc-local-pdf-scheme"
            val credentialedUrlId = "doc-credentialed-url"
            val blankUnreadId = "doc-blank-unread"

            seedUnsyncableFixtures(dao, hlc, localPdfId, credentialedUrlId, blankUnreadId)

            val batch = buildSyncBatch(dao)
            assertTrue(batch.request.entries.none { it.id == localPdfId })
            val wireCredentialedUrl = batch.request.entries.single { it.id == credentialedUrlId }
            assertNull(wireCredentialedUrl.url)
            assertNull(wireCredentialedUrl.content)
            assertNull(wireCredentialedUrl.state)
            val wireBlankUnread = batch.request.entries.single { it.id == blankUnreadId }
            assertNull(wireBlankUnread.content)
            assertNull(wireBlankUnread.state)
        }
}

private suspend fun seedUnsyncableFixtures(
    dao: RocheDao,
    hlc: String,
    localPdfId: String,
    credentialedUrlId: String,
    blankUnreadId: String,
) {
    seedDirtyEntry(
        dao,
        hlc,
        DirtyEntrySeed(
            id = localPdfId,
            kind = EntryKind.PAPER,
            title = "Local Scheme PDF",
            url = "${LOCAL_PDF_SCHEME}abc",
            progress = 0.2,
        ),
    )
    seedDirtyEntry(
        dao,
        hlc,
        DirtyEntrySeed(
            id = credentialedUrlId,
            kind = EntryKind.PAPER,
            title = "Credentialed Private Doc",
            url = "http://user:pass@example.com/private",
            progress = 0.3,
            contentType = "pdf",
        ),
    )
    seedDirtyEntry(
        dao,
        hlc,
        DirtyEntrySeed(
            id = blankUnreadId,
            kind = EntryKind.ARTICLE,
            title = "Blank Unread",
            inboxState = "unread",
            contentType = "article",
        ),
    )
    dao.insertConsumptionLogIgnore(
        ConsumptionLogEntity(
            id = "log-blank-unread",
            entryId = blankUnreadId,
            ts = URLLESS_SYNC_NOW_ISO,
            status = ConsumptionStatus.CONSUMED.wireValue,
            createdAt = URLLESS_SYNC_NOW_ISO,
            hlc = hlc,
            isLocalDirty = true,
        )
    )
}

private data class DirtyEntrySeed(
    val id: String,
    val kind: EntryKind,
    val title: String,
    val url: String? = null,
    val inboxState: String = "none",
    val progress: Double = 0.0,
    val contentType: String? = null,
)

private suspend fun buildSyncBatch(dao: RocheDao) =
    buildTrackedPeerSyncRequest(
        dao = dao,
        config =
            PeerSyncRequestConfig(
                peerId = URLLESS_SYNC_PEER,
                deviceName = "Pixel",
                networkTier = NetworkTier.WIFI,
                sinceSeq = 0L,
            ),
    )

private suspend fun seedDirtyEntry(dao: RocheDao, hlc: String, seed: DirtyEntrySeed) {
    dao.upsertEntry(
        EntryEntity(
            id = seed.id,
            kind = seed.kind.wireValue,
            title = seed.title,
            url = seed.url,
            createdAt = URLLESS_SYNC_NOW_ISO,
            updatedAt = URLLESS_SYNC_NOW_ISO,
            hlc = hlc,
            isLocalDirty = true,
        )
    )
    if (seed.contentType != null) {
        dao.upsertEntryContent(
            EntryContentEntity(
                entryId = seed.id,
                contentType = seed.contentType,
                contentHtml = "<p>${seed.title} body</p>",
            )
        )
    }
    dao.upsertEntryState(
        EntryStateEntity(
            entryId = seed.id,
            inboxState = seed.inboxState,
            progress = seed.progress,
            updatedAt = URLLESS_SYNC_NOW_ISO,
            hlc = hlc,
            isLocalDirty = true,
        )
    )
}
