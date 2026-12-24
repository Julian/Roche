package com.grayvines.roche.ui.diary

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.DiaryKindFilter
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.CoverAspectBucket
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ViewModeOverride
import com.grayvines.roche.model.aspectBucketForKind
import com.grayvines.roche.model.defaultDiaryViewConfig
import com.grayvines.roche.model.diaryViewScopeKey as modelDiaryViewScopeKey
import com.grayvines.roche.model.resolveCatalogAspectBucket
import com.grayvines.roche.model.resolveCatalogDominantKind
import com.grayvines.roche.model.resolveViewModeConfig
import com.grayvines.roche.ui.catalog.resolveMatchedCoverUrls
import com.grayvines.roche.ui.components.AutoLoadMoreGridEffect
import com.grayvines.roche.ui.components.CatalogCoverBookplateTile
import com.grayvines.roche.ui.components.CatalogCoverGalleryTile
import com.grayvines.roche.ui.components.CatalogCoverTileSpec
import com.grayvines.roche.ui.components.CatalogGallerySleeveSpec
import com.grayvines.roche.ui.components.CoverViewPresentation
import com.grayvines.roche.ui.components.GALLERY_SECTION_H_PADDING
import com.grayvines.roche.ui.components.GalleryEditorialSectionHeader
import com.grayvines.roche.ui.components.LocalGridTileMetrics
import com.grayvines.roche.ui.components.RocheCoverLazyGrid
import com.grayvines.roche.ui.components.RocheLoadingMoreFooter
import com.grayvines.roche.ui.components.STACKED_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.resolveCatalogEntryOpenAction
import com.grayvines.roche.ui.components.resolveVideoOpenCallback
import com.grayvines.roche.ui.components.rocheAnimateItem
import com.grayvines.roche.ui.shell.DiaryScreenUiState
import com.grayvines.roche.ui.shell.MainAction

private const val DIARY_EDIT_LONG_CLICK_LABEL = "Edit diary entry"

internal fun diaryViewScopeKey(kindFilter: DiaryKindFilter): String =
    when (kindFilter) {
        DiaryKindFilter.DefaultNonSong -> modelDiaryViewScopeKey("default")
        DiaryKindFilter.All -> modelDiaryViewScopeKey("all")
        is DiaryKindFilter.Only -> modelDiaryViewScopeKey(kindFilter.kind.wireValue)
    }

private fun resolveDiaryKindCounts(
    entries: List<DiaryEntryItem>,
    kindFilter: DiaryKindFilter,
    nonSongKindCounts: List<Pair<EntryKind, Int>>,
): List<Pair<EntryKind, Int>> =
    if (kindFilter == DiaryKindFilter.DefaultNonSong && nonSongKindCounts.isNotEmpty()) {
        nonSongKindCounts
    } else {
        entries.groupingBy { it.kind }.eachCount().toList()
    }

private fun resolveDiaryKindAndAspect(
    entries: List<DiaryEntryItem>,
    kindFilter: DiaryKindFilter,
    nonSongKindCounts: List<Pair<EntryKind, Int>>,
): Pair<EntryKind?, CoverAspectBucket> {
    if (kindFilter is DiaryKindFilter.Only) {
        return kindFilter.kind to aspectBucketForKind(kindFilter.kind)
    }
    val effectiveKindCounts = resolveDiaryKindCounts(entries, kindFilter, nonSongKindCounts)
    val dominantKind =
        resolveCatalogDominantKind(
            slug = "",
            title = "",
            isDynamic = false,
            kindCounts = effectiveKindCounts,
            inferredEmptyKind = null,
        )
    val aspectBucket =
        resolveCatalogAspectBucket(kindCounts = effectiveKindCounts, dominantKind = dominantKind)
    return dominantKind to aspectBucket
}

internal fun resolveDiaryAspectBucket(
    entries: List<DiaryEntryItem>,
    kindFilter: DiaryKindFilter,
    nonSongKindCounts: List<Pair<EntryKind, Int>> = emptyList(),
): CoverAspectBucket = resolveDiaryKindAndAspect(entries, kindFilter, nonSongKindCounts).second

internal fun resolveDiaryViewPresentation(
    entries: List<DiaryEntryItem>,
    kindFilter: DiaryKindFilter,
    overrides: Map<String, ViewModeOverride>,
    nonSongKindCounts: List<Pair<EntryKind, Int>> = emptyList(),
): CoverViewPresentation {
    val scopeKey = diaryViewScopeKey(kindFilter)
    val defaultConfig = defaultDiaryViewConfig()
    val savedOverride = overrides[scopeKey]
    val (dominantKind, aspectBucket) =
        resolveDiaryKindAndAspect(entries, kindFilter, nonSongKindCounts)
    return CoverViewPresentation(
        scopeKey = scopeKey,
        dominantKind = dominantKind,
        aspectBucket = aspectBucket,
        defaultConfig = defaultConfig,
        config = resolveViewModeConfig(defaultConfig, savedOverride),
        savedOverride = savedOverride,
    )
}

internal fun buildDiaryTileContentDescription(
    diary: DiaryEntryItem,
    shortDate: String = formatDiaryShortDate(diary),
): String = buildList {
    val cleanTitle = stripInlineMathDelimiters(diary.title)
    if (cleanTitle.isNotEmpty()) add(cleanTitle)
    val cleanCreators = diary.creators.map(::stripInlineMathDelimiters).filter { it.isNotEmpty() }
    if (cleanCreators.isNotEmpty()) {
        add(cleanCreators.joinToString(", "))
    } else {
        add(diary.kind.displayLabel)
    }
    if (shortDate.isNotBlank()) add(shortDate)
    when {
        diary.status == ConsumptionStatus.CONSUMED && diary.tier != null ->
            add("${diary.tier.uppercaseChar()} tier")
        diary.status != ConsumptionStatus.CONSUMED -> add(diary.status.displayLabel)
    }
}
    .joinToString(", ")

@Composable
internal fun DiaryCoverGrid(
    state: DiaryScreenUiState,
    diaryEntries: List<DiaryEntryItem>,
    presentation: CoverViewPresentation,
    hasMore: Boolean,
    isLoadingMore: Boolean,
    gridState: LazyGridState,
    onAction: (MainAction) -> Unit,
    onEditLog: (DiaryEntryItem) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val monthGroups = remember(diaryEntries) { groupDiaryEntriesByMonth(diaryEntries) }
    val isCoverWall = presentation.config.isCoverWall
    AutoLoadMoreGridEffect(
        gridState = gridState,
        loadedCount = diaryEntries.size,
        hasMore = hasMore,
        isLoadingMore = isLoadingMore,
        onLoadMore = { onAction(MainAction.LoadMoreDiary) },
    )
    RocheCoverLazyGrid(
        config = presentation.config,
        aspectBucket = presentation.aspectBucket,
        gridState = gridState,
        bottomPadding = STACKED_FAB_LIST_BOTTOM_PADDING,
        testTag = if (isCoverWall) "diary_gallery_grid" else "diary_cover_grid",
    ) {
        monthGroups.forEachIndexed { groupIdx, monthGroup ->
            item(
                key = "diary_month_head_${groupIdx}_${monthGroup.monthKey}",
                span = { GridItemSpan(maxLineSpan) },
            ) {
                val headerHorizontalPadding =
                    if (isCoverWall) {
                        GALLERY_SECTION_H_PADDING
                    } else {
                        LocalGridTileMetrics.current.fullWidthChromeExtraPadding
                    }
                GalleryEditorialSectionHeader(
                    label = monthGroup.headerLabel,
                    count = monthGroup.entries.size,
                    isFirst = groupIdx == 0,
                    horizontalPadding = headerHorizontalPadding,
                    modifier = Modifier.testTag("diary_month_header_${monthGroup.monthKey}"),
                )
            }
            items(items = monthGroup.entries, key = { diary -> diary.id }) { diary ->
                Box(modifier = Modifier.rocheAnimateItem(this)) {
                    DiaryCoverTileHost(
                        diary = diary,
                        state = state,
                        presentation = presentation,
                        onAction = onAction,
                        onEditLog = onEditLog,
                        onOpenExternalUrl = onOpenExternalUrl,
                    )
                }
            }
        }
        if (isLoadingMore) {
            item(key = "diary_grid_loading_more", span = { GridItemSpan(maxLineSpan) }) {
                RocheLoadingMoreFooter(isLoadingMore = true)
            }
        }
    }
}

@Composable
private fun DiaryCoverTileHost(
    diary: DiaryEntryItem,
    state: DiaryScreenUiState,
    presentation: CoverViewPresentation,
    onAction: (MainAction) -> Unit,
    onEditLog: (DiaryEntryItem) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val onOpenVideo = resolveVideoOpenCallback(onOpenExternalUrl)
    val onEdit = { onEditLog(diary) }
    val onOpen =
        resolveCatalogEntryOpenAction(
            entryId = diary.entryId,
            externalUrl = diary.url,
            readableIds = state.readableEntryIds,
            onOpenReader = { onAction(MainAction.OpenReader(it)) },
            onOpenExternalUrl = onOpenExternalUrl,
            entryKind = diary.kind,
            onOpenCatalogDetail = { onAction(MainAction.OpenCatalogDetailSheet(it)) },
            title = stripInlineMathDelimiters(diary.title),
            channel = diary.creators.firstOrNull(),
            onOpenVideo = onOpenVideo,
            subscribedFeedIds = state.subscribedFeedIds,
            onOpenFeed = { onAction(MainAction.FilterByFeed(it)) },
        ) ?: onEdit
    DiaryCoverTile(
        diary = diary,
        matchedEntry = state.entryById[diary.entryId],
        isReadable = diary.entryId in state.readableEntryIds,
        presentation = presentation,
        onClick = onOpen,
        onLongClick = onEdit,
    )
}

@Composable
private fun DiaryCoverTile(
    diary: DiaryEntryItem,
    matchedEntry: InboxEntry?,
    isReadable: Boolean,
    presentation: CoverViewPresentation,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val shortDate = remember(diary.dateLabel, diary.ts) { formatDiaryShortDate(diary) }
    val (primaryThumb, fallbackThumb) =
        remember(diary.thumbnailUrl, matchedEntry) {
            resolveMatchedCoverUrls(diary.thumbnailUrl, matchedEntry)
        }
    val accessibilityLabel =
        remember(diary, shortDate) { buildDiaryTileContentDescription(diary, shortDate) }
    val tileSpec =
        CatalogCoverTileSpec(
            testTag = "diary_tile_${diary.id}",
            title = diary.title,
            kind = diary.kind,
            thumbnailUrl = primaryThumb,
            fallbackThumbnailUrl = fallbackThumb,
            serverMediaId = matchedEntry?.thumbnailMediaId,
            offlineItemId = matchedEntry?.id ?: diary.entryId.takeIf { isReadable },
            accessibilityLabel = accessibilityLabel,
            url = diary.url,
            onLongClickLabel = DIARY_EDIT_LONG_CLICK_LABEL,
        )
    if (presentation.config.isCoverWall) {
        val sleeveKicker =
            remember(shortDate, diary.kind) { buildDiarySleeveKicker(shortDate, diary.kind) }
        CatalogCoverGalleryTile(
            spec = tileSpec,
            sleeve =
                CatalogGallerySleeveSpec(
                    kicker = sleeveKicker,
                    creator = diary.creators.firstOrNull().orEmpty(),
                ),
            aspectRatio = presentation.aspectBucket.ratio,
            onClick = onClick,
            onLongClick = onLongClick,
        )
    } else {
        val metaText = remember(shortDate, diary.creators) { formatDiaryGridMeta(shortDate, diary) }
        CatalogCoverBookplateTile(
            spec = tileSpec,
            subtitle = metaText,
            dominantKind = presentation.dominantKind,
            aspectBucket = presentation.aspectBucket,
            onClick = onClick,
            onLongClick = onLongClick,
            trailingMeta = { captionType ->
                if (shouldShowDiaryBookplateBadge(diary, captionType.isMicroWidth)) {
                    DiaryTrailingBadge(diary = diary)
                }
            },
        )
    }
}

private fun shouldShowDiaryBookplateBadge(diary: DiaryEntryItem, isMicroWidth: Boolean): Boolean =
    !isMicroWidth || diary.status == ConsumptionStatus.CONSUMED && diary.tier != null

internal fun formatDiaryGridMeta(shortDate: String, diary: DiaryEntryItem): String = buildList {
    if (shortDate.isNotBlank()) add(shortDate)
    val cleanCreators = diary.creators.map(::stripInlineMathDelimiters).filter { it.isNotEmpty() }
    if (cleanCreators.isNotEmpty()) add(cleanCreators.joinToString(", "))
}
    .joinToString(" · ")

internal fun buildDiarySleeveKicker(shortDate: String, kind: EntryKind): String =
    if (shortDate.isNotBlank()) "$shortDate · ${kind.displayLabel}" else kind.displayLabel
