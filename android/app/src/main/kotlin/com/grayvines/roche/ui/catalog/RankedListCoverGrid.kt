package com.grayvines.roche.ui.catalog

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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.catalog.inferForCollection
import com.grayvines.roche.model.CoverAspectBucket
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ViewModeConfig
import com.grayvines.roche.model.ViewModeOverride
import com.grayvines.roche.model.aspectBucketForKind
import com.grayvines.roche.model.computeArtworkCoverage
import com.grayvines.roche.model.listViewModeScopeKey
import com.grayvines.roche.model.resolveCatalogAspectBucket
import com.grayvines.roche.model.resolveCatalogDefaultViewConfig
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
import com.grayvines.roche.ui.components.TierBadgePill
import com.grayvines.roche.ui.components.buildCatalogSleeveKicker
import com.grayvines.roche.ui.components.coverTileInteraction
import com.grayvines.roche.ui.components.rememberBookplateCaptionTypography
import com.grayvines.roche.ui.components.rememberGridCoverPainter
import com.grayvines.roche.ui.components.resolveCatalogBookplateArtworkStyle
import com.grayvines.roche.ui.components.usesPortraitFocalAlignment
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
    overrides: Map<String, ViewModeOverride>,
): CatalogListViewPresentation {
    val selectedKind = collectionState.selectedKind
    val kindCounts = resolveEffectiveKindCounts(collectionState)
    val baseDominantKind =
        resolveCatalogDominantKind(
            slug = activeList.slug,
            title = activeList.title,
            isDynamic = activeList.isDynamic,
            kindCounts = kindCounts,
            singleRuleKind = activeList.singleRuleKind,
            inferredEmptyKind = EntryKind.inferForCollection(activeList),
        )
    val effectiveDominantKind = selectedKind ?: baseDominantKind
    val aspectBucket =
        selectedKind?.let(::aspectBucketForKind)
            ?: resolveCatalogAspectBucket(kindCounts, effectiveDominantKind)
    val artworkCoverage =
        collectionState.baselineArtworkCoverage
            ?: if (collectionState.isLoaded && collectionState.entries.isNotEmpty()) {
                computeArtworkCoverage(collectionState.entries.map { it.entry.thumbnailUrl })
            } else {
                0f
            }
    val defaultConfig = resolveCatalogDefaultViewConfig(effectiveDominantKind, artworkCoverage)
    val scopeKey = listViewModeScopeKey(activeList.collectionId, selectedKind)
    val savedOverride = overrides[scopeKey]
    return CatalogListViewPresentation(
        scopeKey = scopeKey,
        dominantKind = effectiveDominantKind,
        aspectBucket = aspectBucket,
        defaultConfig = defaultConfig,
        config = resolveViewModeConfig(defaultConfig, savedOverride),
        savedOverride = savedOverride,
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
    overrides: Map<String, ViewModeOverride>,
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
    val isCoverWall = presentation.config.isCoverWall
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
        config = presentation.config,
        aspectBucket = presentation.aspectBucket,
        gridState = gridState,
        bottomPadding = STACKED_FAB_LIST_BOTTOM_PADDING,
        testTag = if (isCoverWall) "ranked_gallery_grid" else "ranked_cover_grid",
    ) {
        rankedGridDrawHeader(activeDraw, isCoverWall, onAction, onOpenCollectionDraw)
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
        val horizontalPad =
            if (isGallery) {
                GALLERY_SECTION_H_PADDING
            } else {
                LocalGridTileMetrics.current.fullWidthChromeExtraPadding
            }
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
    val isCoverWall = env.presentation.config.isCoverWall
    if (tierSections.isNotEmpty()) {
        tierSections.forEachIndexed { sectionIndex, section ->
            val sectionKey = section.tier?.toString() ?: "unranked"
            val sectionCount = resolveTierSectionCount(section, env.collectionState)
            item(
                key = "gallery_tier_header_$sectionKey",
                span = { GridItemSpan(maxLineSpan) },
            ) {
                val headerHorizontalPadding =
                    if (isCoverWall) {
                        GALLERY_SECTION_H_PADDING
                    } else {
                        LocalGridTileMetrics.current.fullWidthChromeExtraPadding
                    }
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
    if (presentation.config.isCoverWall) {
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

@Composable
private fun RankedBookplateGridTile(
    item: RankedCatalogEntry,
    presentation: CatalogListViewPresentation,
    showQualityMeta: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val entry = item.entry
    val style =
        resolveCatalogBookplateArtworkStyle(
            kind = entry.kind,
            dominantKind = presentation.dominantKind,
            aspectBucket = presentation.aspectBucket,
        )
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
                .coverTileInteraction(
                    testTag = "ranked_entry_tile_${entry.id}",
                    accessibilityLabel = accessibilityLabel,
                    onClick = onClick,
                    onLongClick = onLongClick,
                ),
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
    val captionType = rememberBookplateCaptionTypography()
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
            fontSize = captionType.titleFontSize,
            lineHeight = captionType.titleLineHeight,
            fontWeight = FontWeight.Normal,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = if (centered) TextAlign.Center else TextAlign.Start,
            modifier = Modifier.fillMaxWidth(),
        )
        RankedBookplateMetaRow(
            item = item,
            showQualityMeta = showQualityMeta,
            centered = centered,
            metaFontSize = captionType.metaFontSize,
            isMicroWidth = captionType.isMicroWidth,
        )
    }
}

@Composable
private fun RankedBookplateMetaRow(
    item: RankedCatalogEntry,
    showQualityMeta: Boolean,
    centered: Boolean,
    metaFontSize: TextUnit,
    isMicroWidth: Boolean,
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
        if (showQualityMeta && !item.isUnranked && !isMicroWidth) {
            Text(
                text = "#${item.rank}",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = metaFontSize,
                maxLines = 1,
                softWrap = false,
            )
        }
        Text(
            text = subtitle,
            color = colors.textMuted,
            fontSize = metaFontSize,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (showQualityMeta && effectiveTier != null) {
            TierBadgePill(tier = effectiveTier)
        }
    }
}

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
    val sleeveKicker =
        remember(entry.kind, entry.releaseYear) {
            buildCatalogSleeveKicker(entry.kind, entry.releaseYear)
        }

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
                testTag = "ranked_entry_tile_${entry.id}",
                accessibilityLabel = accessibilityLabel,
                onClick = onClick,
                onLongClick = onLongClick,
            ),
        fallbackContent = {
            ArchivalTypographicSleeve(
                kicker = sleeveKicker,
                title = entry.title,
                creator = entry.primaryCreator,
            )
        },
    )
}
