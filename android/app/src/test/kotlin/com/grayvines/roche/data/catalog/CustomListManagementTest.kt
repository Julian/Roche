package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_GENERATOR
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.catalog.canManageCustomList
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class CustomListManagementTest {

    @Test
    fun `renameCustomList updates title preserves slug advances hlc and rejects invalid targets`(
        @TempDir tempDir: File
    ) = runTest {
        val env = TestRocheEnv(tempDir)
        try {
            val store = env.repository.catalog
            val dao = env.database.dao()

            val listId = store.createCustomList("Sci-Fi Canon")
            val beforeEntry = dao.getEntryById(listId)!!
            val beforeSlug = dao.getCollectionSpecById(listId)!!.slug

            val renamed = store.renameCustomList(listId, "  Speculative Classics  ")
            assertEquals("Speculative Classics", renamed)

            val afterEntry = dao.getEntryById(listId)!!
            assertEquals("Speculative Classics", afterEntry.title)
            assertEquals(beforeSlug, dao.getCollectionSpecById(listId)!!.slug)
            assertNotEquals(beforeEntry.hlc, afterEntry.hlc)
            assertTrue(afterEntry.isLocalDirty)

            assertThrows(IllegalArgumentException::class.java) {
                kotlinx.coroutines.runBlocking { store.renameCustomList(listId, "   ") }
            }
            assertThrows(IllegalArgumentException::class.java) {
                kotlinx.coroutines.runBlocking {
                    store.renameCustomList(STARRED_COLLECTION_ID, "Favorites")
                }
            }
            assertThrows(IllegalArgumentException::class.java) {
                kotlinx.coroutines.runBlocking {
                    store.renameCustomList(UP_NEXT_COLLECTION_ID, "Queue")
                }
            }
            assertThrows(IllegalArgumentException::class.java) {
                kotlinx.coroutines.runBlocking {
                    store.renameCustomList(WANT_TO_READ_COLLECTION_ID, "Reading")
                }
            }
            val dynamicBookList = dao.getCollectionSpecBySlug("books")!!
            assertThrows(IllegalArgumentException::class.java) {
                kotlinx.coroutines.runBlocking {
                    store.renameCustomList(dynamicBookList.collectionId, "My Books")
                }
            }
        } finally {
            env.close()
        }
    }

    @Test
    fun `deleteCustomList removes list and generator writes tombstones preserves entries and allows recreate`(
        @TempDir tempDir: File
    ) = runTest {
        val env = TestRocheEnv(tempDir)
        try {
            val store = env.repository.catalog
            val dao = env.database.dao()

            val listId = store.createCustomList("Weekend Queue")
            val entryId =
                store.upsertEntry(
                    UpsertCatalogEntryInput(
                        kind = EntryKind.BOOK,
                        title = "Dune",
                        creators = listOf("Frank Herbert"),
                        releaseYear = 1965,
                    )
                )
            store.addCollectionEntry(listId, entryId)
            store.setCollectionGeneratorEnabled(listId, enabled = true)
            assertNotNull(dao.getCollectionGenerator(listId))

            val deletedTitle = store.deleteCustomList(listId)
            assertEquals("Weekend Queue", deletedTitle)
            assertNull(dao.getEntryById(listId))
            assertNull(dao.getCollectionSpecById(listId))
            assertNull(dao.getCollectionGenerator(listId))
            assertTrue(dao.getCollectionMemberships(listId).isEmpty())
            assertNotNull(dao.getEntryById(entryId))

            val entryTombstone = dao.getTombstone(TOMBSTONE_ENTITY_ENTRY, listId)
            assertNotNull(entryTombstone)
            assertTrue(entryTombstone!!.isLocalDirty)

            val genTombstone = dao.getTombstone(TOMBSTONE_ENTITY_COLLECTION_GENERATOR, listId)
            assertNotNull(genTombstone)
            assertTrue(genTombstone!!.isLocalDirty)

            assertThrows(IllegalArgumentException::class.java) {
                kotlinx.coroutines.runBlocking { store.deleteCustomList(STARRED_COLLECTION_ID) }
            }

            val recreatedId = store.createCustomList("Weekend Queue")
            assertEquals(listId, recreatedId)
            assertNotNull(dao.getEntryById(recreatedId))
            assertNull(dao.getTombstone(TOMBSTONE_ENTITY_ENTRY, recreatedId))
        } finally {
            env.close()
        }
    }

    @Test
    fun `canManageCustomList allows only non-protected manual list collections`() {
        val custom =
            CatalogListSummary(
                collectionId = "col-custom-1",
                slug = "sci-fi",
                title = "Sci-Fi",
                role = CollectionRole.LIST,
                isDynamic = false,
                isPriorityScoped = false,
                entryCount = 3,
            )
        val starred = custom.copy(collectionId = STARRED_COLLECTION_ID, slug = "starred")
        val dynamic = custom.copy(collectionId = "col-dyn", isDynamic = true)
        val want = custom.copy(collectionId = "col-want", role = CollectionRole.WANT)
        val priority = custom.copy(collectionId = "col-prio", isPriorityScoped = true)

        assertTrue(canManageCustomList(custom))
        assertFalse(canManageCustomList(starred))
        assertFalse(canManageCustomList(dynamic))
        assertFalse(canManageCustomList(want))
        assertFalse(canManageCustomList(priority))
    }
}
