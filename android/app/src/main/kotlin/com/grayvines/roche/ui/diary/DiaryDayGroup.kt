package com.grayvines.roche.ui.diary

import com.grayvines.roche.data.catalog.DiaryEntryItem
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class DiaryDayGroup(
    val dayKey: String,
    val headerLabel: String,
    val entries: List<DiaryEntryItem>,
)

data class DiaryMonthGroup(
    val monthKey: String,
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

fun groupDiaryEntriesByMonth(
    entries: List<DiaryEntryItem>,
    zoneId: ZoneId = ZoneId.systemDefault(),
): List<DiaryMonthGroup> {
    if (entries.isEmpty()) return emptyList()
    val grouped = LinkedHashMap<String, MutableDayBucket>()
    for (entry in entries) {
        val (monthKey, label) = resolveDiaryMonthKeyAndLabel(entry, zoneId)
        val bucket = grouped.getOrPut(monthKey) { MutableDayBucket(headerLabel = label) }
        bucket.entries.add(entry)
    }
    return grouped.map { (monthKey, bucket) ->
        DiaryMonthGroup(
            monthKey = monthKey,
            headerLabel = bucket.headerLabel,
            entries = bucket.entries,
        )
    }
}

internal fun formatDiaryShortDate(
    entry: DiaryEntryItem,
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    val explicit = entry.dateLabel.trim()
    if (explicit.isNotEmpty()) return explicit
    val parsed = parseDiaryLocalDate(entry.ts, zoneId)
    return if (parsed != null) SHORT_DATE_FMT.format(parsed) else ""
}

private fun resolveDiaryMonthKeyAndLabel(
    entry: DiaryEntryItem,
    zoneId: ZoneId,
): Pair<String, String> {
    val parsedYearMonth =
        parseDiaryLocalDate(entry.ts, zoneId)?.let(YearMonth::from)
            ?: entry.monthKey
                .trim()
                .takeIf { it.isNotEmpty() }
                ?.let { raw -> runCatching { YearMonth.parse(raw) }.getOrNull() }
    if (parsedYearMonth != null) {
        return YEAR_MONTH_KEY_FMT.format(parsedYearMonth) to
            MONTH_HEADER_FMT.format(parsedYearMonth)
    }
    val fallback = fallbackDayKey(entry)
    return fallback to fallback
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

private val YEAR_MONTH_KEY_FMT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM", Locale.US)

private val MONTH_HEADER_FMT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MMMM yyyy", Locale.US)

private val SHORT_DATE_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d", Locale.US)
