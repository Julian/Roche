package com.grayvines.roche.ui.diary

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.DiaryKindFilter
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.CoverAspectBucket
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ViewModeConfig
import com.grayvines.roche.model.ViewModeOverride
import com.grayvines.roche.model.aspectBucketForKind
import com.grayvines.roche.model.defaultDiaryViewConfig
import com.grayvines.roche.model.diaryViewScopeKey as modelDiaryViewScopeKey
import com.grayvines.roche.model.resolveCatalogAspectBucket
import com.grayvines.roche.model.resolveCatalogDominantKind
import com.grayvines.roche.model.resolveViewModeConfig
import com.grayvines.roche.ui.components.ArchivalTypographicSleeve
import com.grayvines.roche.ui.components.AutoLoadMoreGridEffect
import com.grayvines.roche.ui.components.CoverArtworkFrame
import com.grayvines.roche.ui.components.GALLERY_SECTION_H_PADDING
import com.grayvines.roche.ui.components.GALLERY_TILE_SHAPE
import com.grayvines.roche.ui.components.GalleryEditorialSectionHeader
import com.grayvines.roche.ui.components.GridMonogramArtworkFallback
import com.grayvines.roche.ui.components.LocalGridTileMetrics
import com.grayvines.roche.ui.components.PORTRAIT_FOCAL_ALIGNMENT
import com.grayvines.roche.ui.components.RocheCoverLazyGrid
import com.grayvines.roche.ui.components.RocheLoadingMoreFooter
import com.grayvines.roche.ui.components.STACKED_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.coverTileInteraction
import com.grayvines.roche.ui.components.rememberBookplateCaptionTypography
import com.grayvines.roche.ui.components.rememberGridCoverPainter
import com.grayvines.roche.ui.components.resolveCatalogBookplateArtworkStyle
import com.grayvines.roche.ui.components.resolveCatalogEntryOpenAction
import com.grayvines.roche.ui.components.resolveVideoOpenCallback
import com.grayvines.roche.ui.components.usesPortraitFocalAlignment
import com.grayvines.roche.ui.shell.DiaryScreenUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

private const val DIARY_EDIT_LONG_CLICK_LABEL = "Edit diary entry"

internal data class DiaryViewPresentation(
    val scopeKey: String,
    val dominantKind: EntryKind?,
    val aspectBucket: CoverAspectBucket,
    val defaultConfig: ViewModeConfig,
    val config: ViewModeConfig,
    val savedOverride: ViewModeOverride?,
) {
    val viewMode: DisplayViewMode
        get() = config.mode

    val showLabels: Boolean
        get() = config.showLabels

    val hasOverride: Boolean
        get() = savedOverride != null
}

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
): DiaryViewPresentation {
    val scopeKey = diaryViewScopeKey(kindFilter)
    val defaultConfig = defaultDiaryViewConfig()
    val savedOverride = overrides[scopeKey]
    val (dominantKind, aspectBucket) =
        resolveDiaryKindAndAspect(entries, kindFilter, nonSongKindCounts)
    return DiaryViewPresentation(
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
    presentation: DiaryViewPresentation,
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
    presentation: DiaryViewPresentation,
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
    if (presentation.config.isCoverWall) {
        DiaryGalleryTile(
            diary = diary,
            aspectRatio = presentation.aspectBucket.ratio,
            onClick = onOpen,
            onLongClick = onEdit,
        )
    } else {
        DiaryBookplateTile(
            diary = diary,
            presentation = presentation,
            onClick = onOpen,
            onLongClick = onEdit,
        )
    }
}

@Composable
private fun DiaryBookplateTile(
    diary: DiaryEntryItem,
    presentation: DiaryViewPresentation,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val style =
        resolveCatalogBookplateArtworkStyle(
            kind = diary.kind,
            dominantKind = presentation.dominantKind,
            aspectBucket = presentation.aspectBucket,
        )
    val painter =
        rememberGridCoverPainter(
            thumbnailUrl = diary.thumbnailUrl,
            contentScale = style.contentScale,
        )
    val shortDate = remember(diary.dateLabel, diary.ts) { formatDiaryShortDate(diary) }
    val accessibilityLabel =
        remember(diary, shortDate) { buildDiaryTileContentDescription(diary, shortDate) }
    Column(
        horizontalAlignment =
            if (style.isCircularArtist) Alignment.CenterHorizontally else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(5.dp),
        modifier =
            Modifier.fillMaxWidth()
                .clip(RocheShapes.Card)
                .coverTileInteraction(
                    testTag = "diary_tile_${diary.id}",
                    accessibilityLabel = accessibilityLabel,
                    onClick = onClick,
                    onLongClick = onLongClick,
                    onLongClickLabel = DIARY_EDIT_LONG_CLICK_LABEL,
                ),
    ) {
        CoverArtworkFrame(
            aspectRatio = presentation.aspectBucket.ratio,
            painter = painter,
            shape = if (style.isCircularArtist) CircleShape else RocheShapes.Card,
            contentScale = style.contentScale,
            alignment = style.alignment,
            fallbackContent = { GridMonogramArtworkFallback(diary.title, kind = diary.kind) },
        )
        DiaryBookplateCaptionBlock(
            diary = diary,
            shortDate = shortDate,
            centered = style.isCircularArtist,
        )
    }
}

private fun shouldShowDiaryBookplateBadge(diary: DiaryEntryItem, isMicroWidth: Boolean): Boolean =
    !isMicroWidth || diary.status == ConsumptionStatus.CONSUMED && diary.tier != null

@Composable
private fun DiaryBookplateCaptionBlock(
    diary: DiaryEntryItem,
    shortDate: String,
    centered: Boolean,
) {
    val colors = LocalRocheColors.current
    val captionType = rememberBookplateCaptionTypography()
    val formattedTitle = remember(diary.title) { formatInlineMathAnnotated(diary.title) }
    val metaText = remember(shortDate, diary.creators) { formatDiaryGridMeta(shortDate, diary) }
    val rowArrangement =
        if (centered) {
            Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally)
        } else {
            Arrangement.spacedBy(5.dp, Alignment.Start)
        }
    Column(
        horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
    ) {
        Text(
            text = formattedTitle,
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = captionType.titleFontSize,
            lineHeight = captionType.titleLineHeight,
            fontWeight = FontWeight.Normal,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = if (centered) TextAlign.Center else TextAlign.Start,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = rowArrangement,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (metaText.isNotEmpty()) {
                Text(
                    text = metaText,
                    color = colors.textMuted,
                    fontSize = captionType.metaFontSize,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            if (shouldShowDiaryBookplateBadge(diary, captionType.isMicroWidth)) {
                DiaryTrailingBadge(diary = diary)
            }
        }
    }
}

@Composable
private fun DiaryGalleryTile(
    diary: DiaryEntryItem,
    aspectRatio: Float,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val alignment =
        if (usesPortraitFocalAlignment(diary.kind)) PORTRAIT_FOCAL_ALIGNMENT else Alignment.Center
    val painter =
        rememberGridCoverPainter(
            thumbnailUrl = diary.thumbnailUrl,
            contentScale = ContentScale.Crop,
        )
    val shortDate = remember(diary.dateLabel, diary.ts) { formatDiaryShortDate(diary) }
    val accessibilityLabel =
        remember(diary, shortDate) { buildDiaryTileContentDescription(diary, shortDate) }
    val sleeveKicker =
        remember(shortDate, diary.kind) { buildDiarySleeveKicker(shortDate, diary.kind) }
    CoverArtworkFrame(
        aspectRatio = aspectRatio,
        painter = painter,
        shape = GALLERY_TILE_SHAPE,
        contentScale = ContentScale.Crop,
        alignment = alignment,
        showBorderWhenLoaded = false,
        showBorderWhenFallback = true,
        modifier =
            Modifier.coverTileInteraction(
                testTag = "diary_tile_${diary.id}",
                accessibilityLabel = accessibilityLabel,
                onClick = onClick,
                onLongClick = onLongClick,
                onLongClickLabel = DIARY_EDIT_LONG_CLICK_LABEL,
            ),
        fallbackContent = {
            ArchivalTypographicSleeve(
                kicker = sleeveKicker,
                title = diary.title,
                creator = diary.creators.firstOrNull().orEmpty(),
            )
        },
    )
}

internal fun formatDiaryGridMeta(shortDate: String, diary: DiaryEntryItem): String = buildList {
    if (shortDate.isNotBlank()) add(shortDate)
    val cleanCreators = diary.creators.map(::stripInlineMathDelimiters).filter { it.isNotEmpty() }
    if (cleanCreators.isNotEmpty()) add(cleanCreators.joinToString(", "))
}
    .joinToString(" · ")

internal fun buildDiarySleeveKicker(shortDate: String, kind: EntryKind): String =
    if (shortDate.isNotBlank()) "$shortDate · ${kind.displayLabel}" else kind.displayLabel
