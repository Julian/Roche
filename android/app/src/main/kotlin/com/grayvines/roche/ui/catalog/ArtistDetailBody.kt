package com.grayvines.roche.ui.catalog

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.SORT_TITLE_COMPARATOR
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.ArtistLibraryAlbum
import com.grayvines.roche.data.catalog.DiscographyAlbumItem
import com.grayvines.roche.data.catalog.extractArtistSubtitle
import com.grayvines.roche.data.catalog.extractReleaseType
import com.grayvines.roche.data.catalog.releaseTypeSortRank
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.components.CoverArtworkFrame
import com.grayvines.roche.ui.components.FilterChipPill
import com.grayvines.roche.ui.components.GridMonogramArtworkFallback
import com.grayvines.roche.ui.components.PORTRAIT_FOCAL_ALIGNMENT
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.TierBadgePill
import com.grayvines.roche.ui.components.rememberGridCoverState
import com.grayvines.roche.ui.components.rememberHighResImagePainter
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import java.util.Locale

@Composable
internal fun ArtistDetailBody(
    model: CatalogDetailModel,
    isWide: Boolean,
    callbacks: CatalogDetailCallbacks,
    onHeroTitleBottomChanged: (Float) -> Unit,
) {
    val portraitUrl =
        model.entry.thumbnailUrl
            ?: model.artistLibraryAlbums
                .firstOrNull { !it.entry.thumbnailUrl.isNullOrBlank() }
                ?.entry
                ?.thumbnailUrl
    ArtistDetailHero(
        model = model,
        portraitUrl = portraitUrl,
        isWide = isWide,
        onAction = callbacks.onAction,
        onHeroTitleBottomChanged = onHeroTitleBottomChanged,
    )
    CatalogSummaryCard(
        entryId = model.entry.id,
        summary = model.entry.summary,
        testTag = "catalog_artist_bio",
    )
    ArtistDiscographySection(
        artistId = model.entry.id,
        artistName = model.entry.title,
        inLibraryAlbums = model.artistLibraryAlbums,
        externalAlbums = model.artistExternalDiscography,
        columns = if (isWide) WIDE_DISCOG_COLUMNS else COMPACT_DISCOG_COLUMNS,
        onOpenAlbum = { albumId -> callbacks.onAction(MainAction.OpenCatalogDetail(albumId)) },
        onAddExternalAlbum = { ext ->
            callbacks.onAction(
                MainAction.OpenQuickLogSheet(
                    defaultToWant = false,
                    prefillKind = EntryKind.ALBUM,
                    prefillTitle = ext.title,
                    prefillCreators = model.entry.title,
                    prefillReleaseYear = ext.releaseYear,
                    prefillThumbnailUrl = ext.thumbnailUrl,
                    prefillAppleMusicId = ext.appleMusicId,
                    prefillReleaseType = ext.releaseType,
                )
            )
        },
    )
    CatalogListsSection(
        entryId = model.entry.id,
        appearances = model.appearances,
        removableManualListIds = model.removableManualListIds,
        onAction = callbacks.onAction,
    )
}

@Composable
private fun ArtistDetailHero(
    model: CatalogDetailModel,
    portraitUrl: String?,
    isWide: Boolean,
    onAction: (MainAction) -> Unit,
    onHeroTitleBottomChanged: (Float) -> Unit,
) {
    val avatarSize = if (isWide) ARTIST_WIDE_AVATAR_SIZE else ARTIST_PORTRAIT_AVATAR_SIZE
    CatalogDetailHeroLayout(
        isWide = isWide,
        artwork = {
            ArtistPortraitAvatar(
                entryTitle = model.entry.title,
                portraitUrl = portraitUrl,
                size = avatarSize,
            )
        },
        meta = { metaModifier ->
            ArtistHeroMetaColumn(
                model = model,
                centered = !isWide,
                onAction = onAction,
                onHeroTitleBottomChanged = onHeroTitleBottomChanged,
                modifier = metaModifier,
            )
        },
    )
}

@Composable
private fun ArtistHeroMetaColumn(
    model: CatalogDetailModel,
    centered: Boolean,
    onAction: (MainAction) -> Unit,
    onHeroTitleBottomChanged: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val entry = model.entry
    val inLibraryCount = model.artistLibraryAlbums.size
    val hasAnyReleases = inLibraryCount > 0 || model.artistExternalDiscography.isNotEmpty()
    val countLabel =
        if (inLibraryCount == 1) "1 release in library" else "$inLibraryCount releases in library"
    val artistSubtitle =
        remember(entry.metadataJson) {
            extractArtistSubtitle(entry.metadataJson)?.let(::stripInlineMathDelimiters)
        }
    val alignment = if (centered) Alignment.CenterHorizontally else Alignment.Start
    val textAlign = if (centered) TextAlign.Center else TextAlign.Start

    Column(
        modifier = modifier,
        horizontalAlignment = alignment,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = "ARTIST",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            letterSpacing = 0.8.sp,
        )
        CatalogHeroTitle(
            title = entry.title,
            centered = centered,
            onBottomChanged = onHeroTitleBottomChanged,
        )
        if (!artistSubtitle.isNullOrBlank()) {
            Text(
                text = artistSubtitle,
                color = colors.textSecondary,
                fontSize = 13.sp,
                textAlign = textAlign,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("artist_detail_subtitle"),
            )
        }
        if (hasAnyReleases) {
            Text(
                text = countLabel,
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                textAlign = textAlign,
            )
        }
        CatalogStandingPill(
            appearance = model.primaryAppearance,
            onClick = { startFocusedRank(model.primaryAppearance, entry.id, onAction) },
        )
        CatalogDetailActionBar(model = model, centered = centered, onAction = onAction)
    }
}

@Composable
private fun ArtistPortraitAvatar(entryTitle: String, portraitUrl: String?, size: Dp) {
    val painter =
        rememberHighResImagePainter(
            primaryKey = portraitUrl,
            contentScale = ContentScale.Crop,
            filterQuality = FilterQuality.High,
        )
    CoverArtworkFrame(
        aspectRatio = 1f,
        painter = painter,
        shape = CircleShape,
        contentScale = ContentScale.Crop,
        alignment = PORTRAIT_FOCAL_ALIGNMENT,
        modifier = Modifier.size(size).testTag("artist_detail_portrait_avatar"),
        fallbackContent = {
            GridMonogramArtworkFallback(title = entryTitle, kind = EntryKind.ARTIST)
        },
    )
}

private sealed interface DiscographyTile {
    data class InLibrary(val item: ArtistLibraryAlbum) : DiscographyTile

    data class External(val item: DiscographyAlbumItem) : DiscographyTile
}

private fun buildSortedDiscographyTiles(
    inLibraryAlbums: List<ArtistLibraryAlbum>,
    externalAlbums: List<DiscographyAlbumItem>,
): List<DiscographyTile> =
    (inLibraryAlbums.map(DiscographyTile::InLibrary) +
            externalAlbums.map(DiscographyTile::External))
        .sortedWith(
            compareByDescending<DiscographyTile> { it.sortYear ?: Int.MIN_VALUE }
                .thenBy { releaseTypeSortRank(it.sortReleaseType) }
                .thenBy(SORT_TITLE_COMPARATOR) { it.sortTitle }
        )

private fun computeDiscographyReleaseTypeCounts(
    tiles: List<DiscographyTile>
): List<Pair<String, Int>> =
    tiles
        .groupingBy { it.sortReleaseType.lowercase(Locale.ROOT) }
        .eachCount()
        .entries
        .sortedBy { releaseTypeSortRank(it.key) }
        .map { it.key to it.value }

@Suppress("LongParameterList")
@Composable
private fun ArtistDiscographySection(
    artistId: String,
    artistName: String,
    inLibraryAlbums: List<ArtistLibraryAlbum>,
    externalAlbums: List<DiscographyAlbumItem>,
    columns: Int,
    onOpenAlbum: (String) -> Unit,
    onAddExternalAlbum: (DiscographyAlbumItem) -> Unit,
) {
    val tiles =
        remember(inLibraryAlbums, externalAlbums) {
            buildSortedDiscographyTiles(inLibraryAlbums, externalAlbums)
        }
    val releaseTypeCounts = remember(tiles) { computeDiscographyReleaseTypeCounts(tiles) }
    var selectedReleaseType by rememberSaveable(artistId) { mutableStateOf<String?>(null) }
    var showAllDiscog by rememberSaveable(artistId, selectedReleaseType) { mutableStateOf(false) }
    val activeReleaseType = selectedReleaseType?.takeIf { sel ->
        releaseTypeCounts.any { it.first == sel }
    }
    val filteredTiles =
        remember(tiles, activeReleaseType) { filterDiscographyTiles(tiles, activeReleaseType) }
    val note = formatDiscographyHeaderNote(inLibraryAlbums.size, tiles.size, externalAlbums.size)

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        DetailSectionHeaderRow(title = "Discography", trailingNote = note)
        if (releaseTypeCounts.size >= 2) {
            ArtistDiscographyReleaseFilterStrip(
                totalCount = tiles.size,
                releaseTypeCounts = releaseTypeCounts,
                selectedReleaseType = activeReleaseType,
                onSelectReleaseType = { selectedReleaseType = it },
            )
        }
        ArtistDiscographyBody(
            artistName = artistName,
            filteredTiles = filteredTiles,
            columns = columns,
            showAllDiscog = showAllDiscog,
            onToggleShowAll = { showAllDiscog = !showAllDiscog },
            onOpenAlbum = onOpenAlbum,
            onAddExternalAlbum = onAddExternalAlbum,
        )
    }
}

private fun filterDiscographyTiles(
    tiles: List<DiscographyTile>,
    activeReleaseType: String?,
): List<DiscographyTile> =
    if (activeReleaseType == null) {
        tiles
    } else {
        tiles.filter { it.sortReleaseType.equals(activeReleaseType, ignoreCase = true) }
    }

private fun formatDiscographyHeaderNote(
    inLibraryCount: Int,
    totalTileCount: Int,
    externalCount: Int,
): String =
    when {
        totalTileCount == 0 -> ""
        externalCount > 0 -> "$inLibraryCount of $totalTileCount in library"
        else -> "$inLibraryCount in library"
    }

@Suppress("LongParameterList")
@Composable
private fun ArtistDiscographyBody(
    artistName: String,
    filteredTiles: List<DiscographyTile>,
    columns: Int,
    showAllDiscog: Boolean,
    onToggleShowAll: () -> Unit,
    onOpenAlbum: (String) -> Unit,
    onAddExternalAlbum: (DiscographyAlbumItem) -> Unit,
) {
    val colors = LocalRocheColors.current
    if (filteredTiles.isEmpty()) {
        val cleanArtistName = remember(artistName) { stripInlineMathDelimiters(artistName) }
        RocheSurfaceCard {
            Text(
                text = "No releases for $cleanArtistName in your library yet.",
                color = colors.textMuted,
                fontSize = 12.5.sp,
                modifier = Modifier.padding(14.dp),
            )
        }
        return
    }
    val isCollapsible = filteredTiles.size > DISCOG_COLLAPSE_THRESHOLD
    val displayedTiles =
        remember(filteredTiles, showAllDiscog, isCollapsible) {
            if (isCollapsible && !showAllDiscog) {
                filteredTiles.take(DISCOG_COLLAPSE_PREVIEW_COUNT)
            } else {
                filteredTiles
            }
        }
    ArtistDiscographyGrid(displayedTiles, columns, onOpenAlbum, onAddExternalAlbum)
    if (isCollapsible) {
        ArtistDiscographyToggleCard(
            totalCount = filteredTiles.size,
            expanded = showAllDiscog,
            onToggle = onToggleShowAll,
        )
    }
}

@Composable
private fun ArtistDiscographyToggleCard(
    totalCount: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val colors = LocalRocheColors.current
    RocheSurfaceCard {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable(onClick = onToggle)
                    .semantics { role = Role.Button }
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                    .testTag("artist_discog_toggle_btn"),
        ) {
            Text(
                text = if (expanded) "Show fewer releases" else "Show all $totalCount releases",
                color = colors.accentBlue,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
private fun ArtistDiscographyReleaseFilterStrip(
    totalCount: Int,
    releaseTypeCounts: List<Pair<String, Int>>,
    selectedReleaseType: String?,
    onSelectReleaseType: (String?) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilterChipPill(
            label = "All ($totalCount)",
            selected = selectedReleaseType == null,
            onClick = { onSelectReleaseType(null) },
            modifier = Modifier.testTag("artist_discog_filter_all"),
        )
        releaseTypeCounts.forEach { (releaseType, count) ->
            FilterChipPill(
                label = "${formatDiscogFilterLabel(releaseType)} ($count)",
                selected = selectedReleaseType == releaseType,
                onClick = { onSelectReleaseType(releaseType) },
                modifier = Modifier.testTag("artist_discog_filter_$releaseType"),
            )
        }
    }
}

@Composable
private fun ArtistDiscographyGrid(
    tiles: List<DiscographyTile>,
    columns: Int,
    onOpenAlbum: (String) -> Unit,
    onAddExternalAlbum: (DiscographyAlbumItem) -> Unit,
) {
    val rows = remember(tiles, columns) { tiles.chunked(columns) }
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        rows.forEach { rowTiles ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                rowTiles.forEach { tile ->
                    Box(modifier = Modifier.weight(1f)) {
                        when (tile) {
                            is DiscographyTile.InLibrary ->
                                DiscographyLibraryCard(
                                    album = tile.item,
                                    onClick = { onOpenAlbum(tile.item.entry.id) },
                                )
                            is DiscographyTile.External ->
                                DiscographyExternalCard(
                                    album = tile.item,
                                    onClick = { onAddExternalAlbum(tile.item) },
                                )
                        }
                    }
                }
                repeat(columns - rowTiles.size) { Spacer(modifier = Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun DiscographyLibraryArt(title: String, thumbnailUrl: String?) {
    val painter =
        rememberGridCoverState(thumbnailUrl = thumbnailUrl, contentScale = ContentScale.Crop)
            .painter
    CoverArtworkFrame(
        aspectRatio = 1f,
        painter = painter,
        shape = RocheShapes.Card,
        contentScale = ContentScale.Crop,
        fallbackContent = { GridMonogramArtworkFallback(title = title, kind = EntryKind.ALBUM) },
    )
}

@Composable
private fun DiscographyLibraryCard(album: ArtistLibraryAlbum, onClick: () -> Unit) {
    val colors = LocalRocheColors.current
    val metaText =
        formatDiscogMeta(
            releaseType = extractReleaseType(album.entry.metadataJson, album.entry.title),
            year = album.entry.releaseYear?.takeIf { it > 0 },
        )
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .clip(RocheShapes.Card)
                .clickable(onClick = onClick)
                .semantics { role = Role.Button }
                .testTag("artist_discog_album_${album.entry.id}"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val formattedAlbumTitle =
            remember(album.entry.title) { formatInlineMathAnnotated(album.entry.title) }
        DiscographyLibraryArt(title = album.entry.title, thumbnailUrl = album.entry.thumbnailUrl)
        Text(
            text = formattedAlbumTitle,
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 13.5.sp,
            lineHeight = 17.5.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.Start),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = metaText,
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            album.tier?.let { TierBadgePill(tier = it) }
        }
    }
}

@Composable
private fun DiscographyExternalArt(title: String, thumbnailUrl: String?) {
    val colors = LocalRocheColors.current
    val pillShape = RocheShapes.Control
    val painter =
        rememberGridCoverState(thumbnailUrl = thumbnailUrl, contentScale = ContentScale.Crop)
            .painter
    CoverArtworkFrame(
        aspectRatio = 1f,
        painter = painter,
        shape = RocheShapes.Card,
        contentScale = ContentScale.Crop,
        artworkAlpha = EXTERNAL_ARTWORK_ALPHA,
        fallbackContent = { GridMonogramArtworkFallback(title = title, kind = EntryKind.ALBUM) },
        overlayContent = {
            Box(
                modifier =
                    Modifier.clip(pillShape)
                        .background(colors.surface.copy(alpha = 0.88f))
                        .border(1.dp, colors.border, pillShape)
                        .padding(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(
                    "+ Add",
                    color = colors.accentBlue,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        },
    )
}

@Composable
private fun DiscographyExternalCard(album: DiscographyAlbumItem, onClick: () -> Unit) {
    val colors = LocalRocheColors.current
    Column(
        modifier =
            Modifier.fillMaxWidth().clip(RocheShapes.Card).clickable(onClick = onClick).semantics {
                role = Role.Button
            },
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val formattedExternalTitle =
            remember(album.title) { formatInlineMathAnnotated(album.title) }
        DiscographyExternalArt(title = album.title, thumbnailUrl = album.thumbnailUrl)
        Text(
            text = formattedExternalTitle,
            color = colors.textSecondary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 13.5.sp,
            lineHeight = 17.5.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = formatDiscogMeta(releaseType = album.releaseType, year = album.releaseYear),
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private val DiscographyTile.sortYear: Int?
    get() =
        when (this) {
            is DiscographyTile.InLibrary -> item.entry.releaseYear?.takeIf { it > 0 }
            is DiscographyTile.External -> item.releaseYear?.takeIf { it > 0 }
        }

private val DiscographyTile.sortReleaseType: String
    get() =
        when (this) {
            is DiscographyTile.InLibrary ->
                extractReleaseType(item.entry.metadataJson, item.entry.title)
            is DiscographyTile.External -> item.releaseType
        }

private val DiscographyTile.sortTitle: String
    get() =
        when (this) {
            is DiscographyTile.InLibrary -> stripInlineMathDelimiters(item.entry.title)
            is DiscographyTile.External -> stripInlineMathDelimiters(item.title)
        }

private fun formatDiscogFilterLabel(releaseType: String): String =
    when (releaseType.lowercase(Locale.ROOT)) {
        "ep" -> "EPs"
        "single" -> "Singles"
        "live" -> "Live"
        "compilation" -> "Compilations"
        else -> "Albums"
    }

private fun formatDiscogMeta(releaseType: String, year: Int?): String {
    val label = formatReleaseTypeLabel(releaseType)
    return if (year != null && year > 0) "$label · $year" else label
}

private val ARTIST_PORTRAIT_AVATAR_SIZE = 128.dp
private val ARTIST_WIDE_AVATAR_SIZE = 116.dp
private const val COMPACT_DISCOG_COLUMNS = 2
private const val WIDE_DISCOG_COLUMNS = 3
private const val DISCOG_COLLAPSE_THRESHOLD = 24
private const val DISCOG_COLLAPSE_PREVIEW_COUNT = 18
private const val EXTERNAL_ARTWORK_ALPHA = 0.45f
