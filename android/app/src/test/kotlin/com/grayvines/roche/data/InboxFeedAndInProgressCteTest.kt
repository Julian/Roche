package com.grayvines.roche.data

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryLinkEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.ItemTagRow
import com.grayvines.roche.data.local.RebroadcastLinkEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TagRow
import com.grayvines.roche.data.local.insertItemTag
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertRebroadcastLink
import com.grayvines.roche.data.local.upsertTag
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal const val CTE_TEST_FEED_POD = "feed-pod"
internal const val CTE_TEST_FEED_YT = "feed-yt"
private const val CTE_TEST_HLC = "001796000001000-0000-peer"

class InboxFeedAndInProgressCteTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `IN_PROGRESS_READER_ENTRY_IDS_SQL handles stateless rebroadcast inheritance, recency override, and has_updates`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val dao = env.database.dao()
                seedCteTestTwoFeeds(dao)

                // Stateless live entry (entry_content only, NO entry_state row) inheriting 0.45
                // progress via has_updates = 0 rebroadcast link.
                seedCteTestEntry(
                    dao,
                    "e-orig-ip",
                    CTE_TEST_FEED_POD,
                    "podcast_episode",
                    "2026-12-01T00:00:00Z",
                )
                setCteTestState(dao, "e-orig-ip", "unread", 0.45, "2026-12-05T10:00:00Z")
                seedStatelessContentEntry(
                    dao,
                    "e-stateless-reb",
                    CTE_TEST_FEED_POD,
                    "2026-12-06T00:00:00Z",
                )
                linkCteTestReb(dao, "e-orig-ip", "e-stateless-reb", hasUpdates = false)

                // Recency override: newer rebroadcast at 0.99 (T2 > T1) overrides older 0.50 on
                // both editions, excluding both from in-progress.
                seedCteTestEntry(
                    dao,
                    "e-rec-orig",
                    CTE_TEST_FEED_POD,
                    "podcast_episode",
                    "2026-12-02T00:00:00Z",
                )
                setCteTestState(dao, "e-rec-orig", "unread", 0.50, "2026-12-03T10:00:00Z")
                seedCteTestEntry(
                    dao,
                    "e-rec-reb",
                    CTE_TEST_FEED_POD,
                    "podcast_episode",
                    "2026-12-04T00:00:00Z",
                )
                setCteTestState(dao, "e-rec-reb", "unread", 0.99, "2026-12-07T10:00:00Z")
                linkCteTestReb(dao, "e-rec-orig", "e-rec-reb", hasUpdates = false)

                // has_updates = 1 must NOT inherit progress onto e-upd-reb.
                seedCteTestEntry(
                    dao,
                    "e-upd-orig",
                    CTE_TEST_FEED_POD,
                    "podcast_episode",
                    "2026-12-01T00:00:00Z",
                )
                setCteTestState(dao, "e-upd-orig", "unread", 0.40, "2026-12-04T10:00:00Z")
                seedCteTestEntry(
                    dao,
                    "e-upd-reb",
                    CTE_TEST_FEED_POD,
                    "podcast_episode",
                    "2026-12-08T00:00:00Z",
                )
                linkCteTestReb(dao, "e-upd-orig", "e-upd-reb", hasUpdates = true)

                assertEquals(
                    listOf("e-stateless-reb", "e-orig-ip", "e-upd-orig"),
                    dao.getInProgressReaderEntryIds(limit = 20),
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun `FEED_STATS primary-feed attribution handles ties, system collections, tags, and legacy feeds`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val dao = env.database.dao()
                seedPrimaryFeedAttributionFixture(dao)

                val allStats = dao.getFeedStats().associateBy { it.id }
                assertEquals(2, allStats["feed-a"]?.entryCount)
                assertEquals(1, allStats["feed-a"]?.unreadCount)
                assertEquals(1, allStats["feed-a"]?.consumedCount)
                assertEquals(1, allStats["feed-b"]?.entryCount)
                assertEquals(1, allStats["feed-b"]?.unreadCount)
                assertEquals(0, allStats["feed-b"]?.consumedCount)
                assertEquals(
                    allStats,
                    dao.getFeedStatsByIds(listOf("feed-a", "feed-b")).associateBy { it.id },
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun `VISIBLE_RECENT and tag-scoped rebroadcast CTEs match all status modes and tag shadow rules`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val dao = env.database.dao()
                seedCteTestTwoFeeds(dao)
                dao.upsertTag(TagRow(id = "tag-alpha", name = "Alpha"))

                seedCteTestEntry(
                    dao,
                    "e-u1",
                    CTE_TEST_FEED_POD,
                    "podcast_episode",
                    "2026-12-05T00:00:00Z",
                )
                seedCteTestEntry(
                    dao,
                    "e-d1",
                    CTE_TEST_FEED_POD,
                    "podcast_episode",
                    "2026-12-06T00:00:00Z",
                )
                setCteTestState(dao, "e-d1", inboxState = "dismissed")
                seedCteTestEntry(
                    dao,
                    "e-f1",
                    CTE_TEST_FEED_POD,
                    "podcast_episode",
                    "2026-12-07T00:00:00Z",
                )
                addCteTestLog(dao, "cl-f1", "e-f1", "consumed", "2026-12-08T00:00:00Z")
                addCteTestToCollection(dao, STARRED_COLLECTION_ID, "e-d1", "2026-12-08T00:00:00Z")

                seedCteTestEntry(
                    dao,
                    "e-orig",
                    CTE_TEST_FEED_POD,
                    "podcast_episode",
                    "2026-12-01T00:00:00Z",
                )
                seedCteTestEntry(
                    dao,
                    "e-reb",
                    CTE_TEST_FEED_POD,
                    "podcast_episode",
                    "2026-12-09T00:00:00Z",
                )
                linkCteTestReb(dao, "e-orig", "e-reb", hasUpdates = false)
                dao.insertItemTag(ItemTagRow("e-orig", "tag-alpha"))

                assertEquals(
                    listOf("e-reb", "e-f1", "e-d1", "e-u1", "e-orig"),
                    dao.getVisibleRecentInboxIds(statusMode = "all", limit = 20),
                )
                assertEquals(
                    listOf("e-reb", "e-u1"),
                    dao.getVisibleRecentInboxIds(statusMode = "unread", limit = 20),
                )
                assertEquals(
                    listOf("e-d1"),
                    dao.getVisibleRecentInboxIds(statusMode = "archived", limit = 20),
                )
                assertEquals(
                    listOf("e-f1"),
                    dao.getVisibleRecentInboxIds(statusMode = "finished", limit = 20),
                )
                assertEquals(
                    listOf("e-d1"),
                    dao.getVisibleRecentInboxIds(statusMode = "starred", limit = 20),
                )
                assertEquals(
                    listOf("e-orig"),
                    dao.getTagScopedInboxIds(tagName = "Alpha", statusMode = "unread", limit = 20),
                )

                dao.insertItemTag(ItemTagRow("e-reb", "tag-alpha"))
                assertEquals(
                    listOf("e-reb"),
                    dao.getTagScopedInboxIds(tagName = "Alpha", statusMode = "unread", limit = 20),
                )
                assertEquals(
                    1,
                    dao.getTagUnreadCounts().firstOrNull { it.id == "tag-alpha" }?.unreadCount,
                )
                assertEquals(
                    1,
                    dao.getTagScopedBatchDismissSummary(
                            tagName = "Alpha",
                            cutoff7dIso = "2026-12-20T00:00:00Z",
                            cutoff30dIso = "2026-11-01T00:00:00Z",
                        )
                        .dismissibleCount,
                )
            } finally {
                env.close()
            }
        }

    private suspend fun seedPrimaryFeedAttributionFixture(dao: RocheDao) {
        dao.upsertFeed(FeedRow(id = "feed-a", title = "Feed A", url = "https://a.example/rss"))
        dao.upsertFeed(FeedRow(id = "feed-b", title = "Feed B", url = "https://b.example/rss"))
        dao.upsertTag(TagRow(id = "tag-early", name = "EarlyTag"))
        dao.upsertEntry(
            EntryEntity(
                id = "legacy-feed",
                kind = "publication",
                title = "Legacy Feed",
                createdAt = "2026-01-01T00:00:00Z",
                updatedAt = "2026-01-01T00:00:00Z",
                hlc = CTE_TEST_HLC,
            )
        )
        dao.upsertCollectionSpec(CollectionSpecEntity(collectionId = "legacy-feed", role = "feed"))
        seedCteTestEntry(
            dao,
            "e-multi",
            "feed-a",
            "article",
            "2026-12-01T00:00:00Z",
            "2026-12-01T01:00:00Z",
        )
        addCteTestToCollection(dao, "feed-b", "e-multi", "2026-12-01T02:00:00Z")
        seedCteTestEntry(
            dao,
            "e-tie",
            "feed-b",
            "article",
            "2026-12-02T00:00:00Z",
            "2026-12-02T01:00:00Z",
        )
        addCteTestToCollection(dao, "feed-a", "e-tie", "2026-12-02T01:00:00Z")
        seedCteTestEntry(
            dao,
            "e-sys-tag",
            "feed-b",
            "article",
            "2026-12-03T00:00:00Z",
            "2026-12-03T05:00:00Z",
        )
        addCteTestToCollection(dao, STARRED_COLLECTION_ID, "e-sys-tag", "2026-12-03T01:00:00Z")
        addCteTestToCollection(dao, "tag-early", "e-sys-tag", "2026-12-03T02:00:00Z")
        seedCteTestEntry(
            dao,
            "e-legacy",
            "feed-b",
            "article",
            "2026-12-04T00:00:00Z",
            "2026-12-04T05:00:00Z",
        )
        addCteTestToCollection(dao, "legacy-feed", "e-legacy", "2026-12-04T01:00:00Z")
        addCteTestLog(dao, "cl-tie", "e-tie", "consumed", "2026-12-05T00:00:00Z")
    }

    private suspend fun seedStatelessContentEntry(
        dao: RocheDao,
        id: String,
        feedId: String,
        publishedAt: String,
    ) {
        dao.upsertEntry(
            EntryEntity(
                id = id,
                kind = "podcast_episode",
                title = "Stateless $id",
                url = "https://example.com/$id",
                publishedAt = publishedAt,
                createdAt = publishedAt,
                updatedAt = publishedAt,
                hlc = CTE_TEST_HLC,
            )
        )
        dao.upsertEntryContent(EntryContentEntity(entryId = id, contentType = "audio"))
        addCteTestToCollection(dao, feedId, id, publishedAt)
    }
}

internal suspend fun seedCteTestTwoFeeds(dao: RocheDao) {
    dao.upsertFeed(
        FeedRow(
            id = CTE_TEST_FEED_POD,
            title = "Pod Feed",
            url = "https://pod.example/rss",
            feedType = "podcast",
            showInInbox = true,
        )
    )
    dao.upsertFeed(
        FeedRow(
            id = CTE_TEST_FEED_YT,
            title = "YT Feed",
            url = "https://yt.example/rss",
            feedType = "youtube",
            showInInbox = true,
        )
    )
}

internal suspend fun seedCteTestEntry(
    dao: RocheDao,
    id: String,
    feedId: String,
    kind: String,
    publishedAt: String,
    addedAt: String = publishedAt,
) {
    dao.upsertEntry(
        EntryEntity(
            id = id,
            kind = kind,
            title = "Title $id",
            url = "https://example.com/$id",
            publishedAt = publishedAt,
            createdAt = publishedAt,
            updatedAt = publishedAt,
            hlc = CTE_TEST_HLC,
        )
    )
    dao.upsertEntryContent(
        EntryContentEntity(
            entryId = id,
            contentType =
                when (kind) {
                    "podcast_episode" -> "audio"
                    "video" -> "video"
                    else -> "article"
                },
        )
    )
    dao.upsertEntryState(
        EntryStateEntity(
            entryId = id,
            inboxState = "unread",
            updatedAt = publishedAt,
            hlc = CTE_TEST_HLC,
        )
    )
    addCteTestToCollection(dao, feedId, id, addedAt)
}

internal suspend fun setCteTestState(
    dao: RocheDao,
    id: String,
    inboxState: String,
    progress: Double = 0.0,
    interactionUpdatedAt: String? = null,
) {
    dao.upsertEntryState(
        EntryStateEntity(
            entryId = id,
            inboxState = inboxState,
            progress = progress,
            interactionUpdatedAt = interactionUpdatedAt,
            updatedAt = "2026-12-12T00:00:00Z",
            hlc = CTE_TEST_HLC,
        )
    )
}

internal suspend fun addCteTestLog(
    dao: RocheDao,
    logId: String,
    entryId: String,
    status: String,
    ts: String,
) {
    dao.upsertConsumptionLog(
        ConsumptionLogEntity(
            id = logId,
            entryId = entryId,
            ts = ts,
            status = status,
            createdAt = ts,
            hlc = CTE_TEST_HLC,
        )
    )
}

internal suspend fun addCteTestToCollection(
    dao: RocheDao,
    collectionId: String,
    entryId: String,
    addedAt: String,
) {
    if (collectionId == STARRED_COLLECTION_ID || collectionId == UP_NEXT_COLLECTION_ID) {
        dao.insertEntryIgnore(
            EntryEntity(
                id = collectionId,
                kind = "collection",
                title = collectionId,
                createdAt = "2026-01-01T00:00:00Z",
                updatedAt = "2026-01-01T00:00:00Z",
                hlc = CTE_TEST_HLC,
            )
        )
    }
    dao.upsertCollectionEntry(
        CollectionEntryEntity(
            collectionId = collectionId,
            entryId = entryId,
            addedAt = addedAt,
            hlc = CTE_TEST_HLC,
        )
    )
}

internal suspend fun linkCteTestSim(dao: RocheDao, a: String, b: String) {
    val (first, second) = if (a < b) a to b else b to a
    dao.upsertEntryLink(
        EntryLinkEntity(
            entryAId = first,
            entryBId = second,
            status = "linked",
            origin = "manual",
            createdAt = "2026-12-01T00:00:00Z",
            updatedAt = "2026-12-01T00:00:00Z",
            hlc = CTE_TEST_HLC,
        )
    )
}

internal suspend fun linkCteTestReb(
    dao: RocheDao,
    originalId: String,
    rebroadcastId: String,
    hasUpdates: Boolean,
) {
    dao.upsertRebroadcastLink(
        RebroadcastLinkEntity(
            originalEntryId = originalId,
            rebroadcastEntryId = rebroadcastId,
            status = "linked",
            origin = "auto_match",
            hasUpdates = hasUpdates,
            createdAt = "2026-12-10T00:00:00Z",
            updatedAt = "2026-12-10T00:00:00Z",
            hlc = CTE_TEST_HLC,
        )
    )
}
