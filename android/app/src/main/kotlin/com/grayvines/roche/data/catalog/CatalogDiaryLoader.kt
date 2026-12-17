package com.grayvines.roche.data.catalog

import com.grayvines.roche.data.local.DiaryDao
import com.grayvines.roche.data.local.DiaryLogRow
import com.grayvines.roche.data.local.DiaryMonthCountRow
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind

private val FEED_VOLUME_DIARY_KINDS: Set<EntryKind> =
    setOf(EntryKind.PODCAST_EPISODE, EntryKind.ARTICLE, EntryKind.VIDEO, EntryKind.PAPER)

internal suspend fun loadDiaryLogSliceFromDao(
    dao: DiaryDao,
    status: ConsumptionStatus?,
    year: String?,
    kindFilter: DiaryKindFilter,
    limit: Int,
    offset: Int,
    tiers: GlobalTierIndex,
): List<DiaryEntryItem> {
    val (minTs, maxTs) = resolveDiaryYearBounds(year)
    return loadDiaryLogRowsForFilter(dao, status, kindFilter, minTs, maxTs, limit, offset).map {
        toDiaryEntryItem(it, tiers)
    }
}

internal suspend fun loadDiaryPageFromDao(
    dao: DiaryDao,
    status: ConsumptionStatus?,
    year: String?,
    kindFilter: DiaryKindFilter,
    limit: Int,
    offset: Int,
    tiers: GlobalTierIndex,
): DiaryPageResult {
    val yearCounts = loadDiaryYearCountsForFilter(dao, kindFilter)
    val availableYears = yearCounts.map { it.year }
    val effectiveYear = year?.takeIf { it in availableYears }
    val (minTs, maxTs) = resolveDiaryYearBounds(effectiveYear)

    val monthRows = loadDiaryMonthCountsForFilter(dao, status, kindFilter, minTs, maxTs)
    val totalFiltered = monthRows.sumOf { it.count }
    val rows = loadDiaryLogRowsForFilter(dao, status, kindFilter, minTs, maxTs, limit, offset)

    val nonSongKindRows = dao.getDiaryNonSongKindCounts(status?.wireValue, minTs, maxTs)
    val nonSongKindCounts = coalesceKindCounts(nonSongKindRows)
    val hasSongLogs = dao.hasAnyDiarySongLogs()
    val hasAnyEntries =
        yearCounts.isNotEmpty() ||
            totalFiltered > 0 ||
            nonSongKindCounts.isNotEmpty() ||
            hasSongLogs ||
            dao.hasAnyDiaryLogs()
    return DiaryPageResult(
        entries = rows.map { toDiaryEntryItem(it, tiers) },
        availableYears = availableYears,
        nonSongKindCounts = nonSongKindCounts,
        hasSongLogs = hasSongLogs,
        kindFilter = kindFilter,
        totalFilteredCount = totalFiltered,
        hasAnyEntries = hasAnyEntries,
        effectiveYear = effectiveYear,
        hasMore = offset + rows.size < totalFiltered,
    )
}

private suspend fun loadDiaryYearCountsForFilter(dao: DiaryDao, kindFilter: DiaryKindFilter) =
    when (kindFilter) {
        DiaryKindFilter.DefaultNonSong -> dao.getDiaryYearCountsNonSong()
        DiaryKindFilter.All -> dao.getDiaryYearCounts()
        is DiaryKindFilter.Only ->
            if (kindFilter.kind in FEED_VOLUME_DIARY_KINDS) {
                dao.getDiaryYearCountsForLoggedKind(kindFilter.kind.wireValue)
            } else {
                dao.getDiaryYearCountsForKind(kindFilter.kind.wireValue)
            }
    }

private suspend fun loadDiaryMonthCountsForFilter(
    dao: DiaryDao,
    status: ConsumptionStatus?,
    kindFilter: DiaryKindFilter,
    minTs: String,
    maxTs: String,
): List<DiaryMonthCountRow> =
    when (kindFilter) {
        DiaryKindFilter.DefaultNonSong ->
            dao.getDiaryMonthCountsNonSong(status?.wireValue, minTs, maxTs)
        DiaryKindFilter.All ->
            when (status) {
                null -> dao.getDiaryMonthCounts(minTs, maxTs)
                ConsumptionStatus.CONSUMED -> dao.getDiaryMonthCountsConsumed(minTs, maxTs)
                else -> dao.getDiaryMonthCountsByStatus(status.wireValue, minTs, maxTs)
            }
        is DiaryKindFilter.Only ->
            loadDiaryMonthCountsForSingleKind(dao, kindFilter.kind, status, minTs, maxTs)
    }

private suspend fun loadDiaryMonthCountsForSingleKind(
    dao: DiaryDao,
    kind: EntryKind,
    status: ConsumptionStatus?,
    minTs: String,
    maxTs: String,
): List<DiaryMonthCountRow> =
    when {
        kind == EntryKind.SONG && status != null && status != ConsumptionStatus.CONSUMED ->
            dao.getDiaryMonthSongStatus(status.wireValue, minTs, maxTs)
        kind in FEED_VOLUME_DIARY_KINDS ->
            dao.getDiaryMonthCountsForLoggedKind(kind.wireValue, status?.wireValue, minTs, maxTs)
        else -> dao.getDiaryMonthCountsForKind(kind.wireValue, status?.wireValue, minTs, maxTs)
    }

private suspend fun loadDiaryLogRowsForFilter(
    dao: DiaryDao,
    status: ConsumptionStatus?,
    kindFilter: DiaryKindFilter,
    minTs: String,
    maxTs: String,
    limit: Int,
    offset: Int,
): List<DiaryLogRow> =
    when (kindFilter) {
        DiaryKindFilter.DefaultNonSong ->
            dao.getDiaryLogPageNonSong(status?.wireValue, minTs, maxTs, limit, offset)
        DiaryKindFilter.All ->
            if (status == null) {
                dao.getDiaryLogPage(minTs, maxTs, limit, offset)
            } else {
                dao.getDiaryLogPageByStatus(status.wireValue, minTs, maxTs, limit, offset)
            }
        is DiaryKindFilter.Only ->
            loadDiaryLogRowsForSingleKind(dao, kindFilter.kind, status, minTs, maxTs, limit, offset)
    }

private suspend fun loadDiaryLogRowsForSingleKind(
    dao: DiaryDao,
    kind: EntryKind,
    status: ConsumptionStatus?,
    minTs: String,
    maxTs: String,
    limit: Int,
    offset: Int,
): List<DiaryLogRow> =
    when {
        kind == EntryKind.SONG && status == null ->
            dao.getDiaryLogPageForSong(minTs, maxTs, limit, offset)
        kind == EntryKind.SONG && status != null ->
            dao.getDiaryLogPageForSongByStatus(status.wireValue, minTs, maxTs, limit, offset)
        kind in FEED_VOLUME_DIARY_KINDS ->
            dao.getDiaryLogPageForLoggedKind(
                kind = kind.wireValue,
                status = status?.wireValue,
                minTs = minTs,
                maxTs = maxTs,
                limit = limit,
                offset = offset,
            )
        else ->
            dao.getDiaryLogPageForKind(
                kind = kind.wireValue,
                status = status?.wireValue,
                minTs = minTs,
                maxTs = maxTs,
                limit = limit,
                offset = offset,
            )
    }
