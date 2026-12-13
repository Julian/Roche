package com.grayvines.roche.ui

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.catalog.CatalogEntryContextMembership
import com.grayvines.roche.ui.catalog.CatalogEntryContextTarget
import com.grayvines.roche.ui.catalog.buildEntryContextState
import com.grayvines.roche.ui.catalog.validateNewListTargetTitle
import com.grayvines.roche.ui.shell.ModalUiState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CatalogEntryContextPresentationTest {
    @Test
    fun `buildEntryContextState excludes generator, dynamic, and starred lists and resolves live state`() {
        val listA = sampleList("col-a", "Sci-Fi", entryCount = 3)
        val listB = sampleList("col-b", "Summer", entryCount = 5)
        val drawList = sampleList("col-draw", "1001 Albums", entryCount = 20, hasGenerator = true)
        val dynamicList = sampleList("col-books", "Books", entryCount = 50, isDynamic = true)
        val starredList = sampleList(STARRED_COLLECTION_ID, "Starred", entryCount = 4)
        val entry = sampleBook("book-1", "Dune")
        val updatedEntry = entry.copy(title = "Dune (Revised)")
        val target =
            CatalogEntryContextTarget(
                entry = entry,
                sourceCollectionId = listA.collectionId,
                sourceCollectionTitle = "Old Title",
                canModifySourceList = true,
                canRankInSourceList = true,
                rank = 3,
                tier = 'B',
            )
        val state =
            ModalUiState(
                catalog =
                    CatalogSnapshot(
                        lists = listOf(listA, listB, drawList, dynamicList, starredList),
                        starredEntryIds = emptySet(),
                    ),
                activeCollection =
                    CatalogCollectionUiState(
                        collectionId = listA.collectionId,
                        entries = listOf(RankedCatalogEntry(updatedEntry, 1, 1.0, 0.2, 9.5, 'S')),
                        totalCount = 1,
                        isLoaded = true,
                    ),
                catalogEntryContextMembership =
                    CatalogEntryContextMembership(
                        entryId = entry.id,
                        collectionIds = setOf(listA.collectionId, listB.collectionId),
                    ),
            )

        val presentation = buildEntryContextState(target, state)
        assertEquals("Dune (Revised)", presentation.entry.title)
        assertEquals("Sci-Fi", presentation.sourceCollectionTitle)
        assertEquals(1, presentation.rank)
        assertEquals('S', presentation.tier)
        assertFalse(presentation.canRankInSourceList)
        assertEquals(listOf("col-b"), presentation.moveTargetLists.map { it.collectionId })
        assertTrue(presentation.addTargetLists.isEmpty())

        // Enabling a generator on the source list live-disables modification.
        val genState =
            state.copy(
                catalog =
                    state.catalog.copy(
                        lists = listOf(listA.copy(hasGenerator = true), listB, drawList)
                    )
            )
        assertFalse(buildEntryContextState(target, genState).canModifySourceList)
    }

    @Test
    fun `buildEntryContextState prefers live reader favorite over stale membership set`() {
        val entry = sampleBook("art-1", "Essay").copy(kind = EntryKind.ARTICLE)
        val readerItem =
            InboxEntry(
                id = "art-1",
                feedId = null,
                feedTitle = "Saved",
                title = "Essay",
                url = "https://example.com/essay",
                author = null,
                summary = null,
                contentText = null,
                contentHtml = null,
                contentType = ContentType.ARTICLE,
                status = ItemStatus.UNREAD,
                isFavorite = false,
                isCachedOffline = false,
                publishedAt = null,
                createdAt = "2026-06-01T00:00:00Z",
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = null,
                tags = emptyList(),
            )
        val target = CatalogEntryContextTarget(entry = entry)
        val state =
            ModalUiState(
                entryById = mapOf(readerItem.id to readerItem),
                catalog = CatalogSnapshot(starredEntryIds = setOf("art-1")),
                catalogEntryContextMembership =
                    CatalogEntryContextMembership("art-1", setOf(STARRED_COLLECTION_ID)),
            )

        val presentation = buildEntryContextState(target, state)
        assertTrue(presentation.isReadable)
        assertFalse(presentation.isStarred)
    }

    @Test
    fun `validateNewListTargetTitle rejects invalid, reserved, draw, and duplicate list names`() {
        val listA = sampleList("col-a", "Sci-Fi Canon", slug = "sci_fi_canon")
        val listB = sampleList("col-b", "Summer Reads", slug = "summer_reads")
        val drawList =
            sampleList("col-draw", "Daily Albums", slug = "daily_albums", hasGenerator = true)
        val dynamicBooks = sampleList("col-books", "Books", slug = "books", isDynamic = true)
        val allLists = listOf(listA, listB, drawList, dynamicBooks)
        val members = setOf(listA.collectionId, listB.collectionId)

        assertNull(validateNewListTargetTitle("", true, listA.collectionId, members, allLists))
        listOf("!!!", "Up Next", "Starred", "Books", "Daily Albums").forEach { bad ->
            assertNotNull(
                validateNewListTargetTitle(bad, true, listA.collectionId, emptySet(), allLists)
            )
        }
        assertNotNull(
            validateNewListTargetTitle("Sci-Fi Canon", true, listA.collectionId, members, allLists)
        )
        assertNotNull(
            validateNewListTargetTitle("Summer Reads", false, listA.collectionId, members, allLists)
        )
        assertNull(
            validateNewListTargetTitle("Weekend Picks", true, listA.collectionId, members, allLists)
        )
    }

    private fun sampleList(
        id: String,
        title: String,
        slug: String = id,
        entryCount: Int = 2,
        isDynamic: Boolean = false,
        hasGenerator: Boolean = false,
    ): CatalogListSummary =
        CatalogListSummary(
            collectionId = id,
            slug = slug,
            title = title,
            isDynamic = isDynamic,
            role = CollectionRole.LIST,
            entryCount = entryCount,
            isPriorityScoped = false,
            hasGenerator = hasGenerator,
        )

    private fun sampleBook(id: String, title: String): CatalogEntryItem =
        CatalogEntryItem(
            id = id,
            kind = EntryKind.BOOK,
            title = title,
            creators = listOf("Frank Herbert"),
            url = null,
            publishedAt = null,
            releaseYear = 1965,
            summary = null,
            thumbnailUrl = null,
            identifiers = emptyList(),
        )
}
