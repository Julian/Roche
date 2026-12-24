package com.grayvines.roche.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.diary.groupDiaryEntriesByDay
import com.grayvines.roche.ui.theme.RocheCornerRadius
import com.grayvines.roche.ui.theme.RocheMaterialShapes
import com.grayvines.roche.ui.theme.RocheShapes
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DiaryDayGroupingAndShapesTest {

    @Test
    fun `groupDiaryEntriesByDay returns empty list for empty input`() {
        assertEquals(emptyList<Any>(), groupDiaryEntriesByDay(emptyList(), today = FIXED_TODAY))
    }

    @Test
    fun `groupDiaryEntriesByDay formats Today Yesterday same-year and prior-year headers`() {
        val entries =
            listOf(
                sampleDiaryEntry(id = "e-today", ts = "2026-12-05T18:10:00Z"),
                sampleDiaryEntry(id = "e-yesterday", ts = "2026-12-04T09:00:00Z"),
                sampleDiaryEntry(id = "e-same-year", ts = "2026-12-02T14:30:00Z"),
                sampleDiaryEntry(id = "e-prior-year", ts = "2025-12-04T20:00:00Z"),
            )

        val groups =
            groupDiaryEntriesByDay(
                entries = entries,
                today = FIXED_TODAY,
                zoneId = ZoneOffset.UTC,
            )

        assertEquals(
            listOf("2026-12-05", "2026-12-04", "2026-12-02", "2025-12-04"),
            groups.map { it.dayKey },
        )
        assertEquals(
            listOf("Today", "Yesterday", "Wed, Dec 2", "Thu, Dec 4, 2025"),
            groups.map { it.headerLabel },
        )
    }

    @Test
    fun `groupDiaryEntriesByDay groups multi-entry days and preserves entry order`() {
        val entries =
            listOf(
                sampleDiaryEntry(id = "first-today", ts = "2026-12-05T21:00:00Z"),
                sampleDiaryEntry(id = "second-today", ts = "2026-12-05T11:15:00Z"),
                sampleDiaryEntry(id = "first-prev", ts = "2026-12-04T22:00:00Z"),
                sampleDiaryEntry(id = "second-prev", ts = "2026-12-04T07:45:00Z"),
            )

        val groups =
            groupDiaryEntriesByDay(
                entries = entries,
                today = FIXED_TODAY,
                zoneId = ZoneOffset.UTC,
            )

        assertEquals(2, groups.size)
        assertEquals(listOf("first-today", "second-today"), groups[0].entries.map { it.id })
        assertEquals(listOf("first-prev", "second-prev"), groups[1].entries.map { it.id })
    }

    @Test
    fun `groupDiaryEntriesByDay converts UTC timestamps into local calendar day`() {
        val nyZone = ZoneId.of("America/New_York")
        val entries =
            listOf(
                sampleDiaryEntry(id = "utc-early-sat", ts = "2026-12-05T01:30:00Z"),
                sampleDiaryEntry(id = "utc-noon-sat", ts = "2026-12-05T15:00:00Z"),
            )

        val groups =
            groupDiaryEntriesByDay(
                entries = entries,
                today = FIXED_TODAY,
                zoneId = nyZone,
            )

        assertEquals(listOf("2026-12-04", "2026-12-05"), groups.map { it.dayKey })
        assertEquals(listOf("Yesterday", "Today"), groups.map { it.headerLabel })
    }

    @Test
    fun `groupDiaryEntriesByDay falls back gracefully for unparseable timestamps`() {
        val entries =
            listOf(
                sampleDiaryEntry(id = "raw-ts", ts = "approx-2026-fall", monthKey = "2026-10"),
                sampleDiaryEntry(id = "blank-ts", ts = "   ", monthKey = FALLBACK_MONTH_KEY),
                sampleDiaryEntry(id = "unknown-ts", ts = "bad-date", monthKey = "  "),
            )

        val groups =
            groupDiaryEntriesByDay(
                entries = entries,
                today = FIXED_TODAY,
                zoneId = ZoneOffset.UTC,
            )

        assertEquals(listOf("2026-10", FALLBACK_MONTH_KEY, "Unknown"), groups.map { it.dayKey })
        assertEquals(
            listOf("2026-10", FALLBACK_MONTH_KEY, "Unknown"),
            groups.map { it.headerLabel },
        )
    }

    @Test
    fun `corner radius scale stays monotonic and uses native Android proportions`() {
        assertEquals(EXPECTED_MICRO_DP, RocheCornerRadius.Micro)
        assertEquals(EXPECTED_SMALL_DP, RocheCornerRadius.Small)
        assertEquals(EXPECTED_CONTROL_DP, RocheCornerRadius.Control)
        assertEquals(EXPECTED_CARD_DP, RocheCornerRadius.Card)
        assertEquals(EXPECTED_ARTWORK_DP, RocheCornerRadius.Artwork)
        assertEquals(EXPECTED_SHEET_DP, RocheCornerRadius.Sheet)

        val ordered =
            listOf(
                RocheCornerRadius.Micro,
                RocheCornerRadius.Small,
                RocheCornerRadius.Control,
                RocheCornerRadius.Card,
                RocheCornerRadius.Artwork,
                RocheCornerRadius.Sheet,
            )
        assertTrue(ordered.all { it > 0.dp && it <= EXPECTED_SHEET_DP })
        assertTrue(ordered.zipWithNext().all { (smaller, larger) -> smaller < larger })
    }

    @Test
    fun `RocheShapes and RocheMaterialShapes stay wired to RocheCornerRadius tokens`() {
        assertEquals(RoundedCornerShape(percent = EXPECTED_PILL_PERCENT), RocheShapes.Pill)
        assertEquals(RoundedCornerShape(RocheCornerRadius.Micro), RocheShapes.Micro)
        assertEquals(RoundedCornerShape(RocheCornerRadius.Small), RocheShapes.Small)
        assertEquals(RoundedCornerShape(RocheCornerRadius.Control), RocheShapes.Control)
        assertEquals(RoundedCornerShape(RocheCornerRadius.Card), RocheShapes.Card)
        assertEquals(RoundedCornerShape(RocheCornerRadius.Artwork), RocheShapes.Artwork)
        assertEquals(RoundedCornerShape(RocheCornerRadius.Sheet), RocheShapes.Sheet)
        assertEquals(
            RoundedCornerShape(
                topStart = RocheCornerRadius.Sheet,
                topEnd = RocheCornerRadius.Sheet,
            ),
            RocheShapes.SheetTop,
        )
        assertEquals(RoundedCornerShape(RocheCornerRadius.Sheet), RocheShapes.Dialog)

        assertEquals(RocheShapes.Small, RocheMaterialShapes.extraSmall)
        assertEquals(RocheShapes.Control, RocheMaterialShapes.small)
        assertEquals(RocheShapes.Card, RocheMaterialShapes.medium)
        assertEquals(RocheShapes.Artwork, RocheMaterialShapes.large)
        assertEquals(RocheShapes.Sheet, RocheMaterialShapes.extraLarge)
    }

    private fun sampleDiaryEntry(
        id: String,
        ts: String,
        monthKey: String = DEFAULT_MONTH_KEY,
    ): DiaryEntryItem =
        DiaryEntryItem(
            id = id,
            entryId = "entry-$id",
            kind = EntryKind.ARTICLE,
            title = "Sample Entry $id",
            creators = emptyList(),
            releaseYear = null,
            ts = ts,
            monthKey = monthKey,
            dateLabel = "Dec 5",
            status = ConsumptionStatus.CONSUMED,
            notes = null,
            tier = null,
        )

    private companion object {
        val FIXED_TODAY: LocalDate = LocalDate.of(2026, 12, 5)
        const val EXPECTED_PILL_PERCENT = 50
        val EXPECTED_MICRO_DP = 6.dp
        val EXPECTED_SMALL_DP = 10.dp
        val EXPECTED_CONTROL_DP = 12.dp
        val EXPECTED_CARD_DP = 16.dp
        val EXPECTED_ARTWORK_DP = 20.dp
        val EXPECTED_SHEET_DP = 28.dp
        const val DEFAULT_MONTH_KEY = "2026-12"
        const val FALLBACK_MONTH_KEY = "2026-09"
    }
}
