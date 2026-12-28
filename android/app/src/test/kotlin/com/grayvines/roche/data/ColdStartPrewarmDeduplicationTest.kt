package com.grayvines.roche.data

import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.RepositoryStampRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.upsertFeed
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ColdStartPrewarmDeduplicationTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `DomainStreams prewarmColdStart deduplicates initial home and shell loads one-shot and invalidates on mutation`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val dao = env.database.dao()
                seedUnreadItems(dao, listOf("e-cold-1", "e-cold-2"))

                env.repository.prewarmColdStart()
                val streams = env.repository.domainStreams
                assertNotNull(streams.latestHome)
                assertEquals(2, streams.latestHome?.inboxUnreadCount)
                assertEquals(2, streams.latestShellUnreadSnapshot?.count)
                assertFalse(streams.latestShellUnreadSnapshot!!.archiveStamp.isZero)

                // First collection of each stream consumes the prewarmed snapshot with 0 SQL loads.
                val (homeData, homeArchiveStamp) = streams.homeStamped.first()
                assertEquals(2, homeData.inboxUnreadCount)
                assertFalse(homeArchiveStamp.isZero)
                assertEquals(0, streams.homeLoadCount.get())

                val shellSnap = streams.shellUnreadSnapshot { emptySet() }.first()
                assertEquals(2, shellSnap.count)
                assertEquals(0, streams.shellUnreadLoadCount.get())

                // One-shot: subsequent collection with optimistic IDs executes live SQLite query.
                val optimisticShell = streams.shellUnreadSnapshot { setOf("e-cold-1") }.first()
                assertEquals(2, optimisticShell.count)
                assertEquals(setOf("e-cold-1"), optimisticShell.countedVisibleUnreadIds)
                assertEquals(1, streams.shellUnreadLoadCount.get())

                // After DB mutation, both streams load fresh state.
                dao.upsertEntryState(
                    EntryStateEntity(
                        entryId = "e-cold-1",
                        inboxState = "dismissed",
                        updatedAt = "2026-12-12T00:00:00Z",
                        hlc = TEST_HLC,
                    )
                )
                assertEquals(1, streams.homeStamped.first().first.inboxUnreadCount)
                assertEquals(1, streams.homeLoadCount.get())
                assertEquals(1, streams.shellUnreadSnapshot { emptySet() }.first().count)
                assertEquals(2, streams.shellUnreadLoadCount.get())
                assertTrue(streams.latestShellUnreadSnapshot?.count == 1)
            } finally {
                env.close()
            }
        }

    @Test
    fun `ColdStartPrewarmCache rejects epWarmupRevision bump and hasWarmEpCache transition`() {
        val stamp1 = sampleStamp(entriesStamp = 1L, statesStamp = 1L)
        val home1 = HomeDomainData(inboxUnreadCount = 5)

        val epRevCache = ColdStartPrewarmCache()
        epRevCache.recordPrewarm(
            loaded = HomeDomainLoadResult(home1, needsOutOfTxEpRefresh = false, stamp1),
            epRevBefore = 1L,
            epRevAfter = 1L,
            hadWarmEpCache = false,
        )
        assertNull(
            epRevCache.consumeMatchingHome(
                stamp = stamp1.toHomeStamp(),
                epWarmupRevision = 2L,
                hasWarmEpCacheNow = false,
                comparisonChanged = false,
            )
        )
        assertNull(
            epRevCache.consumeMatchingHome(
                stamp = stamp1.toHomeStamp(),
                epWarmupRevision = 1L,
                hasWarmEpCacheNow = false,
                comparisonChanged = false,
            )
        )

        val warmTransitionCache = ColdStartPrewarmCache()
        warmTransitionCache.recordPrewarm(
            loaded = HomeDomainLoadResult(home1, needsOutOfTxEpRefresh = false, stamp1),
            epRevBefore = 1L,
            epRevAfter = 1L,
            hadWarmEpCache = false,
        )
        assertNull(
            warmTransitionCache.consumeMatchingHome(
                stamp = stamp1.toHomeStamp(),
                epWarmupRevision = 1L,
                hasWarmEpCacheNow = true,
                comparisonChanged = false,
            )
        )
    }

    @Test
    fun `ColdStartPrewarmCache blocks late stale prewarm overwrite and skips misaligned latestHome`() {
        val stamp1 = sampleStamp(entriesStamp = 1L, statesStamp = 1L)
        val stamp2 = sampleStamp(entriesStamp = 2L, statesStamp = 2L)
        val home1 = HomeDomainData(inboxUnreadCount = 5)
        val home2 = HomeDomainData(inboxUnreadCount = 6)

        val raceCache = ColdStartPrewarmCache()
        raceCache.commitLiveHome(home2)
        raceCache.commitLiveShell(
            ShellUnreadSnapshot(count = 6, archiveStamp = stamp2.toArchiveRevisionStamp())
        )
        raceCache.recordPrewarm(
            loaded = HomeDomainLoadResult(home1, needsOutOfTxEpRefresh = false, stamp1),
            epRevBefore = 1L,
            epRevAfter = 1L,
            hadWarmEpCache = true,
        )
        assertEquals(6, raceCache.latestHome?.inboxUnreadCount)
        assertEquals(6, raceCache.latestShellUnreadSnapshot?.count)
        assertNull(
            raceCache.consumeMatchingHome(
                stamp = stamp1.toHomeStamp(),
                epWarmupRevision = 1L,
                hasWarmEpCacheNow = true,
                comparisonChanged = false,
            )
        )
        assertNull(raceCache.consumeMatchingShell(stamp1.toShellStamp(), hasOptimisticIds = false))

        val misalignedCache = ColdStartPrewarmCache()
        misalignedCache.recordPrewarm(
            loaded = HomeDomainLoadResult(home1, needsOutOfTxEpRefresh = true, stamp1),
            epRevBefore = 1L,
            epRevAfter = 1L,
            hadWarmEpCache = true,
        )
        assertNull(misalignedCache.latestHome)
        assertEquals(5, misalignedCache.latestShellUnreadSnapshot?.count)
    }

    private suspend fun seedUnreadItems(dao: RocheDao, ids: List<String>) {
        dao.upsertFeed(
            FeedRow(
                id = "feed-cold",
                title = "Cold Feed",
                url = "https://cold.example/rss",
                feedType = "podcast",
                showInInbox = true,
            )
        )
        for ((idx, id) in ids.withIndex()) {
            val ts = "2026-12-1${idx}T00:00:00Z"
            dao.upsertEntry(
                EntryEntity(
                    id = id,
                    kind = "podcast_episode",
                    title = "Item $id",
                    url = "https://example.com/$id",
                    publishedAt = ts,
                    createdAt = ts,
                    updatedAt = ts,
                    hlc = TEST_HLC,
                )
            )
            dao.upsertEntryContent(EntryContentEntity(entryId = id, contentType = "audio"))
            dao.upsertEntryState(
                EntryStateEntity(
                    entryId = id,
                    inboxState = "unread",
                    updatedAt = ts,
                    hlc = TEST_HLC,
                )
            )
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    collectionId = "feed-cold",
                    entryId = id,
                    addedAt = ts,
                    hlc = TEST_HLC,
                )
            )
        }
    }

    private fun sampleStamp(entriesStamp: Long, statesStamp: Long): RepositoryStampRow =
        RepositoryStampRow(
            entriesStamp = entriesStamp,
            identsStamp = 0L,
            specsStamp = 0L,
            membersStamp = 0L,
            generatorsStamp = 0L,
            logsStamp = 0L,
            comparisonsStamp = 0L,
            statesStamp = statesStamp,
            contentsStamp = 0L,
            feedsStamp = 0L,
        )

    private companion object {
        private const val TEST_HLC = "001796000001000-0000-peer"
    }
}
