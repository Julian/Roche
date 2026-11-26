package com.grayvines.roche.data

import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.ConsumptionStatus
import com.grayvines.roche.data.catalog.DiaryKindFilter
import com.grayvines.roche.data.catalog.EntryKind
import com.grayvines.roche.data.catalog.GlobalTierIndex
import com.grayvines.roche.data.catalog.loadDiaryPageFromDao
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.RocheDatabase
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

private const val DIARY_TEST_HLC = "001795500000000-0000-test"

class CatalogDiaryLoaderTest {
    private var managedDbOrNull: ManagedTestDatabase? = null
    private val database: RocheDatabase
        get() = (managedDbOrNull ?: ManagedTestDatabase().also { managedDbOrNull = it }).database

    @AfterEach
    fun tearDown() {
        managedDbOrNull?.close()
        managedDbOrNull = null
    }

    @Test
    fun `loadDiaryPageFromDao queries narrow DiaryDao across statuses and years`() = runTest {
        database.inWriteTx {
            database
                .catalogEntryDao()
                .upsertEntries(
                    listOf(
                        diaryEntry("e-book", EntryKind.BOOK, "Book Alpha"),
                        diaryEntry("e-film", EntryKind.MOVIE, "Film Beta"),
                    )
                )
            database
                .diaryDao()
                .insertConsumptionLogsIgnore(
                    listOf(
                        diaryLog("log-1", "e-book", "2025-03-15T10:00:00Z", "consumed"),
                        diaryLog("log-2", "e-film", "2026-04-20T12:00:00Z", "abandoned"),
                    )
                )
        }

        val narrowResult =
            loadDiaryPageFromDao(
                dao = database.diaryDao(),
                status = ConsumptionStatus.ABANDONED,
                year = "2026",
                kindFilter = DiaryKindFilter.DefaultNonSong,
                limit = 20,
                offset = 0,
                tiers = GlobalTierIndex(),
            )
        assertEquals(1, narrowResult.totalFilteredCount)
        assertEquals("log-2", narrowResult.entries.single().id)
        assertEquals(listOf("2026", "2025"), narrowResult.availableYears)

        val storeResult =
            CatalogStore(dao = database.dao(), writeLock = database.writeLock).loadDiaryPage()
        assertEquals(2, storeResult.totalFilteredCount)
        assertEquals(listOf("log-2", "log-1"), storeResult.entries.map { it.id })
    }
}

private fun diaryEntry(id: String, kind: EntryKind, title: String): EntryEntity =
    EntryEntity(
        id = id,
        kind = kind.wireValue,
        title = title,
        createdAt = "2025-01-01T00:00:00Z",
        updatedAt = "2025-01-01T00:00:00Z",
        hlc = DIARY_TEST_HLC,
    )

private fun diaryLog(
    id: String,
    entryId: String,
    ts: String,
    status: String,
): ConsumptionLogEntity =
    ConsumptionLogEntity(
        id = id,
        entryId = entryId,
        ts = ts,
        status = status,
        createdAt = ts,
        hlc = DIARY_TEST_HLC,
    )
