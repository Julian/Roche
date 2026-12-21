package com.grayvines.roche.data

import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

private const val ARTICLE_TEST_NOW = "2026-12-21T12:00:00Z"
private const val ARTICLE_TEST_HLC = "001795500000000-0000-test"

class ArticleSortDaoTest {
    private var managedDbOrNull: ManagedTestDatabase? = null
    private val database: RocheDatabase
        get() = (managedDbOrNull ?: ManagedTestDatabase().also { managedDbOrNull = it }).database

    @AfterEach
    fun tearDown() {
        managedDbOrNull?.close()
        managedDbOrNull = null
    }

    @Test
    fun `ListStatusDao pagination, before counts, and prev-next neighbors ignore leading articles`() =
        runTest {
            val entries =
                listOf(
                    articleEntry("e-blood", "artist", "There Will Be Blood"),
                    articleEntry("e-the-beatles", "artist", "The Beatles"),
                    articleEntry("e-beatles", "artist", "Beatles"),
                    articleEntry("e-tribe", "artist", "A Tribe Called Quest"),
                    articleEntry("e-awesome", "artist", "An Awesome Wave"),
                    articleEntry("e-the", "artist", "The"),
                    articleEntry("e-strokes", "artist", "  The   Strokes "),
                )
            database.inWriteTx {
                database
                    .catalogEntryDao()
                    .upsertEntry(articleEntry("col-a", "collection", "Test List"))
                database
                    .collectionDao()
                    .upsertCollectionSpec(
                        CollectionSpecEntity(
                            collectionId = "col-a",
                            slug = "test-list",
                            role = CollectionRole.LIST.wireValue,
                        )
                    )
                database.catalogEntryDao().upsertEntries(entries)
                entries.forEach { entry ->
                    database
                        .collectionDao()
                        .upsertCollectionEntry(
                            CollectionEntryEntity(
                                collectionId = "col-a",
                                entryId = entry.id,
                                addedAt = ARTICLE_TEST_NOW,
                                hlc = ARTICLE_TEST_HLC,
                            )
                        )
                    database
                        .diaryDao()
                        .insertConsumptionLogIgnore(
                            ConsumptionLogEntity(
                                id = "log-${entry.id}",
                                entryId = entry.id,
                                ts = ARTICLE_TEST_NOW,
                                status = ConsumptionStatus.CONSUMED.wireValue,
                                createdAt = ARTICLE_TEST_NOW,
                                hlc = ARTICLE_TEST_HLC,
                            )
                        )
                }
            }

            val expectedIds =
                listOf(
                    "e-awesome",
                    "e-beatles",
                    "e-the-beatles",
                    "e-strokes",
                    "e-the",
                    "e-blood",
                    "e-tribe",
                )
            val listStatus = database.listStatusDao()
            assertEquals(
                expectedIds,
                database.catalogEntryDao().getActiveConsumedEntriesByKind("artist").map { it.id },
            )
            assertEquals(
                expectedIds,
                listStatus.getKindEntriesPageByStatus("artist", "consumed", null, null, 20, 0).map {
                    it.id
                },
            )
            assertEquals(
                expectedIds,
                listStatus.getColPageByStatus("col-a", "consumed", null, null, null, 20, 0).map {
                    it.id
                },
            )

            val byId = entries.associateBy { it.id }
            expectedIds.forEachIndexed { idx, id ->
                val title = byId.getValue(id).title
                assertEquals(
                    idx,
                    listStatus.countKindBeforeByStatus("artist", title, id, "consumed", null, null),
                )
                assertEquals(
                    idx,
                    listStatus.countColBeforeByStatus("col-a", title, id, "consumed", null, null),
                )
                val expectedPrev = expectedIds.getOrNull(idx - 1)
                val expectedNext = expectedIds.getOrNull(idx + 1)
                assertEquals(
                    expectedPrev,
                    listStatus.getKindPrevByStatus("artist", title, id, "consumed", null, null)?.id,
                )
                assertEquals(
                    expectedNext,
                    listStatus.getKindNextByStatus("artist", title, id, "consumed", null, null)?.id,
                )
                assertEquals(
                    expectedPrev,
                    listStatus.getColPrevByStatus("col-a", title, id, "consumed", null, null)?.id,
                )
                assertEquals(
                    expectedNext,
                    listStatus.getColNextByStatus("col-a", title, id, "consumed", null, null)?.id,
                )
            }
            assertNull(
                listStatus.getKindPrevByStatus(
                    "artist",
                    "An Awesome Wave",
                    "e-awesome",
                    "consumed",
                    null,
                    null,
                )
            )
            assertNull(
                listStatus.getKindNextByStatus(
                    "artist",
                    "A Tribe Called Quest",
                    "e-tribe",
                    "consumed",
                    null,
                    null,
                )
            )
        }

    @Test
    fun `BoardDao and FeedDao order boards and tags ignoring leading articles`() = runTest {
        database.inWriteTx {
            database
                .boardDao()
                .upsertBoard(
                    BoardEntity(
                        id = "b-the-verge",
                        adapterType = "hacker_news",
                        sourceKey = "top",
                        sourceUrl = "https://example.com/1",
                        title = "The Verge",
                        createdAt = ARTICLE_TEST_NOW,
                        updatedAt = ARTICLE_TEST_NOW,
                        hlc = ARTICLE_TEST_HLC,
                    )
                )
            database
                .boardDao()
                .upsertBoard(
                    BoardEntity(
                        id = "b-atlantic",
                        adapterType = "hacker_news",
                        sourceKey = "best",
                        sourceUrl = "https://example.com/2",
                        title = "The Atlantic",
                        createdAt = ARTICLE_TEST_NOW,
                        updatedAt = ARTICLE_TEST_NOW,
                        hlc = ARTICLE_TEST_HLC,
                    )
                )
            database
                .boardDao()
                .upsertBoard(
                    BoardEntity(
                        id = "b-hn",
                        adapterType = "hacker_news",
                        sourceKey = "new",
                        sourceUrl = "https://example.com/3",
                        title = "Hacker News",
                        createdAt = ARTICLE_TEST_NOW,
                        updatedAt = ARTICLE_TEST_NOW,
                        hlc = ARTICLE_TEST_HLC,
                    )
                )
        }
        assertEquals(
            listOf("b-atlantic", "b-hn", "b-the-verge"),
            database.boardDao().getAllBoards().map { it.id },
        )

        database.inWriteTx {
            database
                .catalogEntryDao()
                .upsertEntries(
                    listOf(
                        articleEntry("item-1", "article", "Sample"),
                        articleEntry("tag-the-web", "collection", "The Web"),
                        articleEntry("tag-web", "collection", "Web"),
                        articleEntry("tag-the-art", "collection", "The Art"),
                        articleEntry("tag-art", "collection", "Art"),
                        articleEntry("tag-an-essay", "collection", "An Essay"),
                        articleEntry("tag-a-guide", "collection", "A Guide"),
                    )
                )
            listOf(
                    "tag-the-web",
                    "tag-web",
                    "tag-the-art",
                    "tag-art",
                    "tag-an-essay",
                    "tag-a-guide",
                )
                .forEach { tagId ->
                    database
                        .collectionDao()
                        .upsertCollectionSpec(
                            CollectionSpecEntity(
                                collectionId = tagId,
                                slug = tagId,
                                role = CollectionRole.TAG.wireValue,
                            )
                        )
                    database
                        .collectionDao()
                        .upsertCollectionEntry(
                            CollectionEntryEntity(
                                collectionId = tagId,
                                entryId = "item-1",
                                addedAt = ARTICLE_TEST_NOW,
                                hlc = ARTICLE_TEST_HLC,
                            )
                        )
                }
        }
        // Full-lowercased tie-break: "art" < "the art" ('a' < 't'), "the web" < "web" ('t' < 'w').
        assertEquals(
            listOf("Art", "The Art", "An Essay", "A Guide", "The Web", "Web"),
            database.feedDao().getTagNamesForItem("item-1"),
        )
        assertEquals(
            listOf("Art", "The Art", "An Essay", "A Guide", "The Web", "Web"),
            database.feedDao().getTagNamesForItems(listOf("item-1")).map { it.name },
        )

        database.inWriteTx {
            database
                .catalogEntryDao()
                .upsertEntries(
                    listOf(
                        articleEntry("col-the-classics", "collection", "The Classics"),
                        articleEntry("col-classics", "collection", "Classics"),
                        articleEntry("col-a-brief", "collection", "A Brief Classics"),
                    )
                )
            listOf("col-the-classics", "col-classics", "col-a-brief").forEach { colId ->
                database
                    .collectionDao()
                    .upsertCollectionSpec(
                        CollectionSpecEntity(
                            collectionId = colId,
                            slug = colId,
                            role = CollectionRole.LIST.wireValue,
                        )
                    )
            }
        }
        assertEquals(
            listOf("col-a-brief", "col-classics", "col-the-classics"),
            database.collectionDao().searchCollectionIdsByTitle("%Classics%"),
        )
    }
}

private fun articleEntry(id: String, kind: String, title: String): EntryEntity =
    EntryEntity(
        id = id,
        kind = kind,
        title = title,
        createdAt = ARTICLE_TEST_NOW,
        updatedAt = ARTICLE_TEST_NOW,
        hlc = ARTICLE_TEST_HLC,
    )
