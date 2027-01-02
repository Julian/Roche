package com.grayvines.roche.ui.catalog

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.catalog.inferForCollection
import com.grayvines.roche.model.CoverAspectBucket
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ViewModeOverride
import com.grayvines.roche.model.aspectBucketForKind
import com.grayvines.roche.model.computeArtworkCoverage
import com.grayvines.roche.model.listViewModeScopeKey
import com.grayvines.roche.model.resolveCatalogAspectBucket
import com.grayvines.roche.model.resolveCatalogDefaultViewConfig
import com.grayvines.roche.model.resolveCatalogDominantKind
import com.grayvines.roche.model.resolveViewModeConfig
import com.grayvines.roche.ui.components.AutoLoadMoreGridEffect
import com.grayvines.roche.ui.components.CatalogBookplateRankText
import com.grayvines.roche.ui.components.CatalogCoverBookplateTile
import com.grayvines.roche.ui.components.CatalogCoverGalleryTile
import com.grayvines.roche.ui.components.CatalogCoverTileSpec
import com.grayvines.roche.ui.components.CatalogGallerySleeveSpec
import com.grayvines.roche.ui.components.GALLERY_SECTION_H_PADDING
import com.grayvines.roche.ui.components.GalleryEditorialSectionHeader
import com.grayvines.roche.ui.components.LocalGridTileMetrics
import com.grayvines.roche.ui.components.RocheCoverLazyGrid
import com.grayvines.roche.ui.components.RocheLoadingMoreFooter
import com.grayvines.roche.ui.components.STACKED_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.TierBadgePill
import com.grayvines.roche.ui.components.ViewModePresentation
import com.grayvines.roche.ui.components.buildCatalogSleeveKicker
import com.grayvines.roche.ui.components.rocheAnimateItem
import com.grayvines.roche.ui.components.shouldIncludeLocalOfflineCover
import com.grayvines.roche.ui.inbox.resolveInboxCoverThumbnailUrls
import com.grayvines.roche.ui.shell.MainAction

private val GALLERY_TIER_ORDER: List<Char?> = listOf('S', 'A', 'B', 'C', 'D', null)
private val GALLERY_DRAW_V_PADDING = 8.dp

private data class RankedGridItemEnv(
    val activeList: CatalogListSummary,
    val canRankInList: Boolean,
    val collectionState: CatalogCollectionUiState,
    val presentation: ViewModePresentation,
    val readableIds: Set<String>,
    val entryById: Map<String, InboxEntry>,
    val subscribedFeedIds: Set<String>,
    val showQualityMeta: Boolean,
    val onAction: (MainAction) -> Unit,
    val onOpenExternalUrl: (String) -> Unit,
)

internal val RankedCatalogEntry.effectiveTier: Char?
    get() = tier?.uppercaseChar()?.takeUnless { isUnranked }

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
): ViewModePresentation {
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
    return ViewModePresentation(
        scopeKey = scopeKey,
        aspectBucket = aspectBucket,
        defaultConfig = defaultConfig,
        config = resolveViewModeConfig(defaultConfig, overrides[scopeKey]),
        dominantKind = effectiveDominantKind,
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
): ViewModePresentation? =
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
    presentation: ViewModePresentation,
    readableIds: Set<String>,
    entryById: Map<String, InboxEntry> = emptyMap(),
    subscribedFeedIds: Set<String>,
    isResolvingActiveDraw: Boolean = false,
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
            entryById = entryById,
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
        rankedGridDrawHeader(
            activeDraw = activeDraw,
            isGallery = isCoverWall,
            isResolvingActiveDraw = isResolvingActiveDraw,
            readableIds = readableIds,
            subscribedFeedIds = subscribedFeedIds,
            onAction = onAction,
            onOpenCollectionDraw = onOpenCollectionDraw,
        )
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
    isResolvingActiveDraw: Boolean,
    readableIds: Set<String>,
    subscribedFeedIds: Set<String>,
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
                isResolvingMusic = isResolvingActiveDraw,
                readableIds = readableIds,
                subscribedFeedIds = subscribedFeedIds,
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
        Box(modifier = Modifier.rocheAnimateItem(this)) {
            RankedCoverGridTileHost(
                item = item,
                activeList = env.activeList,
                canRankInList =
                    resolveRowCanRank(item, env.collectionState, env.activeList, env.canRankInList),
                selectedKind = env.collectionState.selectedKind,
                presentation = env.presentation,
                readableIds = env.readableIds,
                entryById = env.entryById,
                subscribedFeedIds = env.subscribedFeedIds,
                showQualityMeta = env.showQualityMeta,
                onAction = env.onAction,
                onOpenExternalUrl = env.onOpenExternalUrl,
            )
        }
    }
}

@Composable
private fun RankedCoverGridTileHost(
    item: RankedCatalogEntry,
    activeList: CatalogListSummary,
    canRankInList: Boolean,
    selectedKind: EntryKind?,
    presentation: ViewModePresentation,
    readableIds: Set<String>,
    entryById: Map<String, InboxEntry>,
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
            selectedKind = selectedKind,
        )
    val onTap = actions.onOpen ?: actions.onOpenContextSheet
    val entry = item.entry
    val matchedEntry = entryById[entry.id]
    val tileSpec =
        rememberRankedCoverTileSpec(
            item = item,
            matchedEntry = matchedEntry,
            isReadable = entry.id in readableIds,
            showQualityMeta = showQualityMeta,
        )
    if (presentation.config.isCoverWall) {
        val sleeveKicker =
            remember(entry.kind, entry.releaseYear) {
                buildCatalogSleeveKicker(entry.kind, entry.releaseYear)
            }
        CatalogCoverGalleryTile(
            spec = tileSpec,
            sleeve =
                CatalogGallerySleeveSpec(kicker = sleeveKicker, creator = entry.primaryCreator),
            aspectRatio = presentation.aspectBucket.ratio,
            onClick = onTap,
            onLongClick = actions.onOpenContextSheet,
        )
    } else {
        RankedBookplateTile(
            item = item,
            tileSpec = tileSpec,
            dominantKind = presentation.dominantKind,
            aspectBucket = presentation.aspectBucket,
            showQualityMeta = showQualityMeta,
            onClick = onTap,
            onLongClick = actions.onOpenContextSheet,
        )
    }
}

@Composable
private fun RankedBookplateTile(
    item: RankedCatalogEntry,
    tileSpec: CatalogCoverTileSpec,
    dominantKind: EntryKind?,
    aspectBucket: CoverAspectBucket,
    showQualityMeta: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val entry = item.entry
    val effectiveTier = item.effectiveTier
    CatalogCoverBookplateTile(
        spec = tileSpec,
        subtitle = entry.subtitleLine.ifBlank { entry.kind.displayLabel },
        dominantKind = dominantKind,
        aspectBucket = aspectBucket,
        onClick = onClick,
        onLongClick = onLongClick,
        leadingMeta =
            if (showQualityMeta && !item.isUnranked) {
                { captionType ->
                    if (!captionType.isMicroWidth) {
                        CatalogBookplateRankText(
                            rank = item.rank,
                            fontSize = captionType.metaFontSize,
                        )
                    }
                }
            } else {
                null
            },
        trailingMeta =
            if (showQualityMeta && effectiveTier != null) {
                { TierBadgePill(tier = effectiveTier) }
            } else {
                null
            },
    )
}

@Composable
private fun rememberRankedCoverTileSpec(
    item: RankedCatalogEntry,
    matchedEntry: InboxEntry?,
    isReadable: Boolean,
    showQualityMeta: Boolean,
): CatalogCoverTileSpec {
    val entry = item.entry
    val (primaryThumb, fallbackThumb) =
        remember(entry.thumbnailUrl, matchedEntry) {
            resolveMatchedCoverUrls(entry.thumbnailUrl, matchedEntry)
        }
    val accessibilityLabel =
        remember(item, showQualityMeta) {
            buildCatalogTileContentDescription(item, showQualityMeta)
        }
    val offlineItemId = matchedEntry?.id ?: entry.id.takeIf { isReadable }
    val includeLocalOfflineCover =
        shouldIncludeLocalOfflineCover(matchedEntry, isReadable, entry.kind)
    return CatalogCoverTileSpec(
        testTag = "ranked_entry_tile_${entry.id}",
        title = entry.title,
        kind = entry.kind,
        thumbnailUrl = primaryThumb,
        fallbackThumbnailUrl = fallbackThumb,
        serverMediaId = matchedEntry?.thumbnailMediaId,
        offlineItemId = offlineItemId,
        includeLocalOfflineCover = includeLocalOfflineCover,
        accessibilityLabel = accessibilityLabel,
        url = entry.url,
    )
}

internal fun resolveMatchedCoverUrls(
    catalogThumbnailUrl: String?,
    matchedEntry: InboxEntry?,
): Pair<String?, String?> {
    val inboxUrls = matchedEntry?.let(::resolveInboxCoverThumbnailUrls)
    val inboxPrimary = inboxUrls?.first
    val inboxFallback = inboxUrls?.second
    val catalogThumb = catalogThumbnailUrl?.trim()?.takeIf { it.isNotEmpty() }
    val primary = catalogThumb ?: inboxPrimary
    val fallback =
        if (primary == inboxPrimary) {
            inboxFallback
        } else {
            inboxPrimary ?: inboxFallback
        }
    return primary to fallback
}
