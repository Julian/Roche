package com.grayvines.roche.ui.diary

import com.grayvines.roche.data.catalog.DiaryEntryItem
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class DiaryDayGroup(
    val dayKey: String,
    val headerLabel: String,
    val entries: List<DiaryEntryItem>,
)

fun groupDiaryEntriesByDay(
    entries: List<DiaryEntryItem>,
    today: LocalDate = LocalDate.now(ZoneId.systemDefault()),
    zoneId: ZoneId = ZoneId.systemDefault(),
): List<DiaryDayGroup> {
    if (entries.isEmpty()) return emptyList()
    val grouped = LinkedHashMap<String, MutableDayBucket>()
    for (entry in entries) {
        val localDate = parseDiaryLocalDate(entry.ts, zoneId)
        val dayKey =
            localDate?.let(DateTimeFormatter.ISO_LOCAL_DATE::format) ?: fallbackDayKey(entry)
        val bucket =
            grouped.getOrPut(dayKey) {
                val label =
                    if (localDate != null) {
                        formatDiaryDayHeader(date = localDate, today = today)
                    } else {
                        dayKey
                    }
                MutableDayBucket(headerLabel = label)
            }
        bucket.entries.add(entry)
    }
    return grouped.map { (dayKey, bucket) ->
        DiaryDayGroup(
            dayKey = dayKey,
            headerLabel = bucket.headerLabel,
            entries = bucket.entries,
        )
    }
}

internal fun parseDiaryLocalDate(rawTs: String, zoneId: ZoneId): LocalDate? {
    val trimmed = rawTs.trim()
    if (trimmed.isEmpty()) return null
    return runCatching { Instant.parse(trimmed).atZone(zoneId).toLocalDate() }.getOrNull()
        ?: runCatching {
            OffsetDateTime.parse(trimmed).atZoneSameInstant(zoneId).toLocalDate()
        }
            .getOrNull()
        ?: runCatching { LocalDateTime.parse(trimmed).toLocalDate() }.getOrNull()
        ?: trimmed
            .takeIf { it.length >= ISO_DATE_LENGTH }
            ?.let { runCatching { LocalDate.parse(it.take(ISO_DATE_LENGTH)) }.getOrNull() }
}

internal fun formatDiaryDayHeader(date: LocalDate, today: LocalDate): String =
    when {
        date == today -> "Today"
        date == today.minusDays(YESTERDAY_OFFSET_DAYS) -> "Yesterday"
        date.year == today.year -> SAME_YEAR_DAY_HEADER_FMT.format(date)
        else -> OTHER_YEAR_DAY_HEADER_FMT.format(date)
    }

private fun fallbackDayKey(entry: DiaryEntryItem): String =
    entry.monthKey.trim().ifBlank { UNKNOWN_DAY_KEY }

private class MutableDayBucket(
    val headerLabel: String,
    val entries: MutableList<DiaryEntryItem> = mutableListOf(),
)

private const val ISO_DATE_LENGTH = 10
private const val YESTERDAY_OFFSET_DAYS = 1L
private const val UNKNOWN_DAY_KEY = "Unknown"

private val SAME_YEAR_DAY_HEADER_FMT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US)

private val OTHER_YEAR_DAY_HEADER_FMT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("EEE, MMM d, yyyy", Locale.US)
