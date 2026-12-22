package com.grayvines.roche.ui.catalog

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.catalog.inferForCollection
import com.grayvines.roche.model.CoverAspectBucket
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.aspectBucketForKind
import com.grayvines.roche.model.computeArtworkCoverage
import com.grayvines.roche.model.listViewModeScopeKey
import com.grayvines.roche.model.resolveCatalogAspectBucket
import com.grayvines.roche.model.resolveCatalogDefaultViewMode
import com.grayvines.roche.model.resolveCatalogDominantKind
import com.grayvines.roche.ui.components.ArchivalTypographicSleeve
import com.grayvines.roche.ui.components.AutoLoadMoreGridEffect
import com.grayvines.roche.ui.components.CoverArtworkFrame
import com.grayvines.roche.ui.components.GALLERY_SECTION_H_PADDING
import com.grayvines.roche.ui.components.GALLERY_TILE_SHAPE
import com.grayvines.roche.ui.components.GalleryEditorialSectionHeader
import com.grayvines.roche.ui.components.GridMonogramArtworkFallback
import com.grayvines.roche.ui.components.PORTRAIT_FOCAL_ALIGNMENT
import com.grayvines.roche.ui.components.RocheCoverLazyGrid
import com.grayvines.roche.ui.components.RocheLoadingMoreFooter
import com.grayvines.roche.ui.components.STACKED_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.TierBadgePill
import com.grayvines.roche.ui.components.rememberGridCoverPainter
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

private val GALLERY_TIER_ORDER: List<Char?> = listOf('S', 'A', 'B', 'C', 'D', null)
private val GALLERY_DRAW_V_PADDING = 8.dp

private data class RankedGridItemEnv(
    val activeList: CatalogListSummary,
    val canRankInList: Boolean,
    val collectionState: CatalogCollectionUiState,
    val presentation: CatalogListViewPresentation,
    val readableIds: Set<String>,
    val subscribedFeedIds: Set<String>,
    val showQualityMeta: Boolean,
    val onAction: (MainAction) -> Unit,
    val onOpenExternalUrl: (String) -> Unit,
)

internal val RankedCatalogEntry.effectiveTier: Char?
    get() = tier?.uppercaseChar()?.takeUnless { isUnranked }

internal data class CatalogListViewPresentation(
    val dominantKind: EntryKind?,
    val aspectBucket: CoverAspectBucket,
    val defaultMode: DisplayViewMode,
    val viewMode: DisplayViewMode,
    val hasOverride: Boolean,
)

internal data class GalleryTierSection(
    val tier: Char?,
    val items: List<RankedCatalogEntry>,
)

internal fun resolveEffectiveKindCounts(
    collectionState: CatalogCollectionUiState
): List<Pair<EntryKind, Int>> =
    if (collectionState.kindCounts.isNotEmpty()) {
        collectionState.kindCounts
    } else if (collectionState.entries.isNotEmpty()) {
        collectionState.entries.groupingBy { it.entry.kind }.eachCount().toList()
    } else {
        emptyList()
    }

internal fun resolveCatalogListViewPresentation(
    activeList: CatalogListSummary,
    collectionState: CatalogCollectionUiState,
    overrides: Map<String, DisplayViewMode>,
): CatalogListViewPresentation {
    val kindCounts = resolveEffectiveKindCounts(collectionState)
    val dominantKind =
        resolveCatalogDominantKind(
            slug = activeList.slug,
            title = activeList.title,
            isDynamic = activeList.isDynamic,
            kindCounts = kindCounts,
            singleRuleKind = activeList.singleRuleKind,
            inferredEmptyKind = EntryKind.inferForCollection(activeList),
        )
    val aspectBucket = resolveCatalogAspectBucket(kindCounts, dominantKind)
    val artworkCoverage =
        collectionState.baselineArtworkCoverage
            ?: if (collectionState.isLoaded && collectionState.entries.isNotEmpty()) {
                computeArtworkCoverage(collectionState.entries.map { it.entry.thumbnailUrl })
            } else {
                0f
            }
    val defaultMode = resolveCatalogDefaultViewMode(dominantKind, artworkCoverage)
    val savedOverride = overrides[listViewModeScopeKey(activeList.collectionId)]
    return CatalogListViewPresentation(
        dominantKind = dominantKind,
        aspectBucket = aspectBucket,
        defaultMode = defaultMode,
        viewMode = savedOverride ?: defaultMode,
        hasOverride = savedOverride != null,
    )
}

internal fun buildGalleryTierSections(entries: List<RankedCatalogEntry>): List<GalleryTierSection> {
    if (entries.isEmpty()) return emptyList()
    val grouped = LinkedHashMap<Char?, MutableList<RankedCatalogEntry>>()
    GALLERY_TIER_ORDER.forEach { tier -> grouped[tier] = ArrayList() }
    entries.forEach { item ->
        val normalizedTier = item.effectiveTier?.takeIf { it in GALLERY_TIER_ORDER }
        grouped.getOrPut(normalizedTier) { ArrayList() }.add(item)
    }
    return grouped.entries.mapNotNull { (tier, list) ->
        list.takeIf { it.isNotEmpty() }?.let { GalleryTierSection(tier = tier, items = it) }
    }
}

internal fun buildCatalogTileContentDescription(
    item: RankedCatalogEntry,
    showQualityMeta: Boolean,
): String = buildList {
    if (showQualityMeta && !item.isUnranked) {
        add("#${item.rank}")
    }
    val tier = item.effectiveTier
    if (showQualityMeta && tier != null) {
        add("$tier tier")
    }
    val cleanTitle = stripInlineMathDelimiters(item.entry.title)
    if (cleanTitle.isNotEmpty()) add(cleanTitle)
    val cleanCreators =
        item.entry.creators.map(::stripInlineMathDelimiters).filter { it.isNotEmpty() }
    if (cleanCreators.isNotEmpty()) add(cleanCreators.joinToString(", "))
    item.entry.releaseYear?.takeIf { it > 0 }?.let { add(it.toString()) }
}
    .joinToString(", ")

@Composable
internal fun rememberCatalogListViewPresentation(
    activeList: CatalogListSummary?,
    activeCollection: CatalogCollectionUiState,
    overrides: Map<String, DisplayViewMode>,
): CatalogListViewPresentation? =
    remember(activeList, activeCollection, overrides) {
        activeList?.let { list ->
            resolveCatalogListViewPresentation(
                activeList = list,
                collectionState = activeCollection,
                overrides = overrides,
            )
        }
    }

@Composable
internal fun RankedDetailCoverGrid(
    activeList: CatalogListSummary,
    activeDraw: CollectionDrawSnapshot?,
    canRankInList: Boolean,
    collectionState: CatalogCollectionUiState,
    presentation: CatalogListViewPresentation,
    readableIds: Set<String>,
    subscribedFeedIds: Set<String>,
    gridState: LazyGridState,
    onAction: (MainAction) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val rankedEntries = collectionState.entries
    val isGallery = presentation.viewMode == DisplayViewMode.GALLERY
    val showQualityMeta = !activeList.isPriorityScoped
    val showTierSections =
        showQualityMeta &&
            collectionState.selectedTier == null &&
            rankedEntries.any { it.effectiveTier != null }
    val tierSections =
        remember(showTierSections, rankedEntries) {
            if (showTierSections) buildGalleryTierSections(rankedEntries) else emptyList()
        }
    AutoLoadMoreGridEffect(
        gridState = gridState,
        loadedCount = rankedEntries.size,
        hasMore = collectionState.hasMore,
        isLoadingMore = collectionState.isLoadingMore,
        onLoadMore = { onAction(MainAction.LoadMoreCatalogCollection) },
    )
    val itemEnv =
        RankedGridItemEnv(
            activeList = activeList,
            canRankInList = canRankInList,
            collectionState = collectionState,
            presentation = presentation,
            readableIds = readableIds,
            subscribedFeedIds = subscribedFeedIds,
            showQualityMeta = showQualityMeta,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    RocheCoverLazyGrid(
        viewMode = presentation.viewMode,
        aspectBucket = presentation.aspectBucket,
        gridState = gridState,
        bottomPadding = STACKED_FAB_LIST_BOTTOM_PADDING,
        testTag = if (isGallery) "ranked_gallery_grid" else "ranked_cover_grid",
    ) {
        rankedGridDrawHeader(activeDraw, isGallery, onAction, onOpenCollectionDraw)
        rankedGridEntriesBlock(env = itemEnv, tierSections = tierSections)
        if (collectionState.isLoadingMore) {
            item(key = "lists_grid_loading_more", span = { GridItemSpan(maxLineSpan) }) {
                RocheLoadingMoreFooter(isLoadingMore = true)
            }
        }
    }
}

private fun LazyGridScope.rankedGridDrawHeader(
    activeDraw: CollectionDrawSnapshot?,
    isGallery: Boolean,
    onAction: (MainAction) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
) {
    if (activeDraw == null) return
    item(
        key = "active_draw_${activeDraw.collectionId}_${activeDraw.entryId}",
        span = { GridItemSpan(maxLineSpan) },
    ) {
        val horizontalPad = if (isGallery) GALLERY_SECTION_H_PADDING else 0.dp
        val verticalPad = if (isGallery) GALLERY_DRAW_V_PADDING else 0.dp
        Column(modifier = Modifier.padding(horizontal = horizontalPad, vertical = verticalPad)) {
            ActiveCollectionDrawListCard(
                draw = activeDraw,
                onAction = onAction,
                onOpen = { onOpenCollectionDraw(activeDraw) },
            )
        }
    }
}

private fun LazyGridScope.rankedGridEntriesBlock(
    env: RankedGridItemEnv,
    tierSections: List<GalleryTierSection>,
) {
    val isGallery = env.presentation.viewMode == DisplayViewMode.GALLERY
    val headerHorizontalPadding = if (isGallery) GALLERY_SECTION_H_PADDING else 0.dp
    if (tierSections.isNotEmpty()) {
        tierSections.forEachIndexed { sectionIndex, section ->
            val sectionKey = section.tier?.toString() ?: "unranked"
            val sectionCount = resolveTierSectionCount(section, env.collectionState)
            item(
                key = "gallery_tier_header_$sectionKey",
                span = { GridItemSpan(maxLineSpan) },
            ) {
                GalleryEditorialSectionHeader(
                    label = "Unranked",
                    count = sectionCount,
                    tier = section.tier,
                    isFirst = sectionIndex == 0,
                    horizontalPadding = headerHorizontalPadding,
                    modifier = Modifier.testTag("gallery_tier_header_$sectionKey"),
                )
            }
            rankedGridItems(items = section.items, env = env)
        }
    } else {
        rankedGridItems(items = env.collectionState.entries, env = env)
    }
}

internal fun resolveTierSectionCount(
    section: GalleryTierSection,
    collectionState: CatalogCollectionUiState,
): Int =
    if (collectionState.selectedKind == null && section.tier != null) {
        collectionState.tierCounts[section.tier] ?: section.items.size
    } else {
        section.items.size
    }

private fun LazyGridScope.rankedGridItems(
    items: List<RankedCatalogEntry>,
    env: RankedGridItemEnv,
) {
    items(
        items = items,
        key = { item -> "${env.activeList.collectionId}_${item.entry.id}" },
    ) { item ->
        RankedCoverGridTileHost(
            item = item,
            activeList = env.activeList,
            canRankInList =
                resolveRowCanRank(item, env.collectionState, env.activeList, env.canRankInList),
            presentation = env.presentation,
            readableIds = env.readableIds,
            subscribedFeedIds = env.subscribedFeedIds,
            showQualityMeta = env.showQualityMeta,
            onAction = env.onAction,
            onOpenExternalUrl = env.onOpenExternalUrl,
        )
    }
}

@Composable
private fun RankedCoverGridTileHost(
    item: RankedCatalogEntry,
    activeList: CatalogListSummary,
    canRankInList: Boolean,
    presentation: CatalogListViewPresentation,
    readableIds: Set<String>,
    subscribedFeedIds: Set<String>,
    showQualityMeta: Boolean,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val actions =
        resolveRankedEntryItemActions(
            item = item,
            activeList = activeList,
            canRankInList = canRankInList,
            readableIds = readableIds,
            subscribedFeedIds = subscribedFeedIds,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    val onTap = actions.onOpen ?: actions.onOpenContextSheet
    if (presentation.viewMode == DisplayViewMode.GALLERY) {
        RankedGalleryTile(
            item = item,
            aspectRatio = presentation.aspectBucket.ratio,
            showQualityMeta = showQualityMeta,
            onClick = onTap,
            onLongClick = actions.onOpenContextSheet,
        )
    } else {
        RankedBookplateGridTile(
            item = item,
            presentation = presentation,
            showQualityMeta = showQualityMeta,
            onClick = onTap,
            onLongClick = actions.onOpenContextSheet,
        )
    }
}

private data class BookplateArtworkStyle(
    val isCircularArtist: Boolean,
    val contentScale: ContentScale,
    val alignment: Alignment,
)

private fun usesPortraitFocalAlignment(kind: EntryKind): Boolean =
    kind == EntryKind.ARTIST || kind == EntryKind.CHANNEL

private fun resolveBookplateArtworkStyle(
    entry: CatalogEntryItem,
    presentation: CatalogListViewPresentation,
): BookplateArtworkStyle {
    val isCircularArtist =
        presentation.dominantKind == EntryKind.ARTIST && entry.kind == EntryKind.ARTIST
    val needsMatteFit =
        !isCircularArtist && aspectBucketForKind(entry.kind) != presentation.aspectBucket
    return BookplateArtworkStyle(
        isCircularArtist = isCircularArtist,
        contentScale = if (needsMatteFit) ContentScale.Fit else ContentScale.Crop,
        alignment =
            if (!needsMatteFit && usesPortraitFocalAlignment(entry.kind)) {
                PORTRAIT_FOCAL_ALIGNMENT
            } else {
                Alignment.Center
            },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RankedBookplateGridTile(
    item: RankedCatalogEntry,
    presentation: CatalogListViewPresentation,
    showQualityMeta: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val entry = item.entry
    val style = resolveBookplateArtworkStyle(entry, presentation)
    val painter =
        rememberGridCoverPainter(
            thumbnailUrl = entry.thumbnailUrl,
            contentScale = style.contentScale,
        )
    val accessibilityLabel =
        remember(item, showQualityMeta) {
            buildCatalogTileContentDescription(item, showQualityMeta)
        }

    Column(
        horizontalAlignment =
            if (style.isCircularArtist) Alignment.CenterHorizontally else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(5.dp),
        modifier =
            Modifier.fillMaxWidth()
                .clip(RocheShapes.Card)
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = onLongClick,
                    onLongClickLabel = "More entry actions",
                )
                .semantics {
                    role = Role.Button
                    contentDescription = accessibilityLabel
                }
                .testTag("ranked_entry_tile_${entry.id}"),
    ) {
        CoverArtworkFrame(
            aspectRatio = presentation.aspectBucket.ratio,
            painter = painter,
            shape = if (style.isCircularArtist) CircleShape else RocheShapes.Card,
            contentScale = style.contentScale,
            alignment = style.alignment,
            fallbackContent = {
                GridMonogramArtworkFallback(title = entry.title, kind = entry.kind)
            },
        )
        RankedBookplateCaptionBlock(
            item = item,
            showQualityMeta = showQualityMeta,
            centered = style.isCircularArtist,
        )
    }
}

@Composable
private fun RankedBookplateCaptionBlock(
    item: RankedCatalogEntry,
    showQualityMeta: Boolean,
    centered: Boolean,
) {
    val colors = LocalRocheColors.current
    val formattedTitle = remember(item.entry.title) { formatInlineMathAnnotated(item.entry.title) }
    Column(
        horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
    ) {
        Text(
            text = formattedTitle,
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 13.5.sp,
            lineHeight = 17.5.sp,
            fontWeight = FontWeight.Normal,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = if (centered) TextAlign.Center else TextAlign.Start,
            modifier = Modifier.fillMaxWidth(),
        )
        RankedBookplateMetaRow(item, showQualityMeta, centered = centered)
    }
}

@Composable
private fun RankedBookplateMetaRow(
    item: RankedCatalogEntry,
    showQualityMeta: Boolean,
    centered: Boolean,
) {
    val colors = LocalRocheColors.current
    val subtitle = item.entry.subtitleLine.ifBlank { item.entry.kind.displayLabel }
    val effectiveTier = item.effectiveTier
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement =
            if (centered) {
                Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally)
            } else {
                Arrangement.spacedBy(5.dp, Alignment.Start)
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showQualityMeta && !item.isUnranked) {
            Text(
                text = "#${item.rank}",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.5.sp,
                maxLines = 1,
                softWrap = false,
            )
        }
        Text(
            text = subtitle,
            color = colors.textMuted,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (showQualityMeta && effectiveTier != null) {
            TierBadgePill(tier = effectiveTier)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RankedGalleryTile(
    item: RankedCatalogEntry,
    aspectRatio: Float,
    showQualityMeta: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val entry = item.entry
    val alignment =
        if (usesPortraitFocalAlignment(entry.kind)) PORTRAIT_FOCAL_ALIGNMENT else Alignment.Center
    val painter =
        rememberGridCoverPainter(
            thumbnailUrl = entry.thumbnailUrl,
            contentScale = ContentScale.Crop,
        )
    val accessibilityLabel =
        remember(item, showQualityMeta) {
            buildCatalogTileContentDescription(item, showQualityMeta)
        }
    val sleeveKicker = remember(entry.kind, entry.releaseYear) { buildCatalogSleeveKicker(entry) }

    CoverArtworkFrame(
        aspectRatio = aspectRatio,
        painter = painter,
        shape = GALLERY_TILE_SHAPE,
        contentScale = ContentScale.Crop,
        alignment = alignment,
        showBorderWhenLoaded = false,
        showBorderWhenFallback = true,
        modifier =
            Modifier.combinedClickable(
                    onClick = onClick,
                    onLongClick = onLongClick,
                    onLongClickLabel = "More entry actions",
                )
                .semantics {
                    role = Role.Button
                    contentDescription = accessibilityLabel
                }
                .testTag("ranked_entry_tile_${entry.id}"),
        fallbackContent = {
            ArchivalTypographicSleeve(
                kicker = sleeveKicker,
                title = entry.title,
                creator = entry.primaryCreator,
            )
        },
    )
}

private fun buildCatalogSleeveKicker(entry: CatalogEntryItem): String {
    val year = entry.releaseYear?.takeIf { it > 0 }?.toString()
    return if (year != null) {
        "${entry.kind.displayLabel} · $year"
    } else {
        entry.kind.displayLabel
    }
}
