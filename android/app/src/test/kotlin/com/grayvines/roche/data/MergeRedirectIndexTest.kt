package com.grayvines.roche.data

import com.grayvines.roche.data.catalog.EntryKind
import com.grayvines.roche.data.catalog.toCatalogEntryItem
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.MergeRedirectRow
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.followMergedIdInDao
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

private const val REDIRECT_TEST_NOW = "2026-11-26T12:00:00Z"
private const val REDIRECT_TEST_HLC = "001795500000000-0000-test"

class MergeRedirectIndexTest {
    private var managedDbOrNull: ManagedTestDatabase? = null
    private val database: RocheDatabase
        get() = (managedDbOrNull ?: ManagedTestDatabase().also { managedDbOrNull = it }).database

    @AfterEach
    fun tearDown() {
        managedDbOrNull?.close()
        managedDbOrNull = null
    }

    @Test
    fun `MergeRedirectIndex follows chains breaks cycles filters self redirects and merges indexes`() {
        val index =
            MergeRedirectIndex.fromRows(
                listOf(
                    MergeRedirectRow(id = "a", mergedIntoId = " b "),
                    MergeRedirectRow(id = "b", mergedIntoId = "c"),
                    MergeRedirectRow(id = "self", mergedIntoId = "self"),
                    MergeRedirectRow(id = "blank", mergedIntoId = "  "),
                    MergeRedirectRow(id = "cyc-1", mergedIntoId = "cyc-2"),
                    MergeRedirectRow(id = "cyc-2", mergedIntoId = "cyc-1"),
                )
            )

        assertEquals("c", index.resolve("a"))
        assertEquals("c", index.resolve(" b "))
        assertEquals("unmerged", index.resolve("unmerged"))
        assertEquals("self", index.resolve("self"))
        assertEquals("blank", index.resolve("blank"))
        assertEquals("cyc-1", index.resolve("cyc-1"))

        val merged =
            index.mergedWith(
                MergeRedirectIndex.fromRows(
                    listOf(
                        MergeRedirectRow(id = "c", mergedIntoId = "d"),
                        MergeRedirectRow(id = "x", mergedIntoId = "y"),
                    )
                )
            )
        assertEquals("d", merged.resolve("a"))
        assertEquals("y", merged.resolve("x"))
    }

    @Test
    fun `followMergedIdInDao and EntryEntity toCatalogEntryItem normalize merged ids and blank fields`() =
        runTest {
            val entries = database.catalogEntryDao()
            database.inWriteTx {
                entries.upsertEntries(
                    listOf(
                        redirectEntry("dup-1", mergedIntoId = "dup-2"),
                        redirectEntry("dup-2", mergedIntoId = "canon-1"),
                        redirectEntry("canon-1", mergedIntoId = null, url = "   ", summary = ""),
                        redirectEntry("loop-1", mergedIntoId = "loop-2"),
                        redirectEntry("loop-2", mergedIntoId = "loop-1"),
                    )
                )
            }

            assertEquals("canon-1", followMergedIdInDao(entries, "dup-1"))
            assertEquals("canon-1", followMergedIdInDao(entries, "canon-1"))
            assertNull(followMergedIdInDao(entries, "loop-1"))
            assertNull(followMergedIdInDao(entries, "missing"))

            val loadedIndex = MergeRedirectIndex.load(entries)
            assertEquals("canon-1", loadedIndex.resolve("dup-1"))

            val domain =
                checkNotNull(entries.getEntryById("canon-1")).toCatalogEntryItem(emptyList())
            assertNull(domain.url)
            assertNull(domain.summary)
            assertEquals(EntryKind.BOOK, domain.kind)
        }
}

private fun redirectEntry(
    id: String,
    mergedIntoId: String?,
    url: String? = null,
    summary: String? = null,
): EntryEntity =
    EntryEntity(
        id = id,
        kind = EntryKind.BOOK.wireValue,
        title = "Title $id",
        url = url,
        summary = summary,
        mergedIntoId = mergedIntoId,
        createdAt = REDIRECT_TEST_NOW,
        updatedAt = REDIRECT_TEST_NOW,
        hlc = REDIRECT_TEST_HLC,
    )
