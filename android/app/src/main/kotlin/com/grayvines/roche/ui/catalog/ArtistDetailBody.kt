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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.SORT_TITLE_COMPARATOR
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.ArtistLibraryAlbum
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListAppearance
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
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import java.util.Locale

@Composable
internal fun ArtistDetailSheetBody(
    model: CatalogDetailModel,
    isWide: Boolean,
    refreshState: CatalogMetaRefreshState,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val portraitUrl =
        model.entry.thumbnailUrl
            ?: model.artistLibraryAlbums
                .firstOrNull { !it.entry.thumbnailUrl.isNullOrBlank() }
                ?.entry
                ?.thumbnailUrl
    ArtistDetailHero(
        entry = model.entry,
        portraitUrl = portraitUrl,
        inLibraryCount = model.artistLibraryAlbums.size,
        primaryAppearance = model.primaryAppearance,
        onRank = { startFocusedRank(model.primaryAppearance, model.entry.id, onAction) },
    )
    CatalogDetailActionStrip(model, refreshState, onAction)
    val bio = model.entry.summary?.trim()
    if (!bio.isNullOrEmpty()) {
        ArtistBioCard(entryId = model.entry.id, bio = bio)
    }
    ArtistDiscographySection(
        artistId = model.entry.id,
        artistName = model.entry.title,
        inLibraryAlbums = model.artistLibraryAlbums,
        externalAlbums = model.artistExternalDiscography,
        columns = if (isWide) 3 else 2,
        wikiUrl = model.wikiUrl,
        onOpenAlbum = { albumId -> onAction(MainAction.OpenCatalogDetailSheet(albumId)) },
        onAddExternalAlbum = { ext ->
            onAction(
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
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

@Composable
private fun ArtistDetailHero(
    entry: CatalogEntryItem,
    portraitUrl: String?,
    inLibraryCount: Int,
    primaryAppearance: CatalogListAppearance?,
    onRank: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val headlineFamily = currentHeadlineFontFamily()
    val countLabel =
        if (inLibraryCount == 1) "1 release in library" else "$inLibraryCount releases in library"
    val artistSubtitle =
        remember(entry.metadataJson) {
            extractArtistSubtitle(entry.metadataJson)?.let(::stripInlineMathDelimiters)
        }
    val formattedTitle = remember(entry.title) { formatInlineMathAnnotated(entry.title) }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ArtistPortraitAvatar(entryTitle = entry.title, portraitUrl = portraitUrl)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = "ARTIST",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                letterSpacing = 0.8.sp,
            )
            Text(
                text = formattedTitle,
                color = colors.textPrimary,
                fontFamily = headlineFamily,
                fontSize = 21.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!artistSubtitle.isNullOrBlank()) {
                Text(
                    text = artistSubtitle,
                    color = colors.textSecondary,
                    fontSize = 12.5.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("artist_detail_subtitle"),
                )
            }
            Text(text = countLabel, color = colors.textMuted, fontSize = 11.5.sp)
        }
        HeroCompactRankBadge(appearance = primaryAppearance, onClick = onRank)
    }
}

@Composable
private fun ArtistPortraitAvatar(entryTitle: String, portraitUrl: String?) {
    val painter =
        rememberGridCoverState(thumbnailUrl = portraitUrl, contentScale = ContentScale.Crop).painter
    CoverArtworkFrame(
        aspectRatio = 1f,
        painter = painter,
        shape = CircleShape,
        contentScale = ContentScale.Crop,
        alignment = PORTRAIT_FOCAL_ALIGNMENT,
        modifier = Modifier.size(70.dp).testTag("artist_detail_portrait_avatar"),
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

@Composable
private fun ArtistDiscographySection(
    artistId: String,
    artistName: String,
    inLibraryAlbums: List<ArtistLibraryAlbum>,
    externalAlbums: List<DiscographyAlbumItem>,
    columns: Int,
    wikiUrl: String?,
    onOpenAlbum: (String) -> Unit,
    onAddExternalAlbum: (DiscographyAlbumItem) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val tiles =
        remember(inLibraryAlbums, externalAlbums) {
            buildSortedDiscographyTiles(inLibraryAlbums, externalAlbums)
        }
    val releaseTypeCounts = remember(tiles) { computeDiscographyReleaseTypeCounts(tiles) }
    var selectedReleaseType by rememberSaveable(artistId) { mutableStateOf<String?>(null) }
    val activeReleaseType = selectedReleaseType?.takeIf { sel ->
        releaseTypeCounts.any { it.first == sel }
    }
    val filteredTiles =
        remember(tiles, activeReleaseType) {
            if (activeReleaseType == null) {
                tiles
            } else {
                tiles.filter { it.sortReleaseType.equals(activeReleaseType, ignoreCase = true) }
            }
        }
    val note =
        if (externalAlbums.isNotEmpty()) {
            "${inLibraryAlbums.size} of ${tiles.size} in library"
        } else {
            "${inLibraryAlbums.size} in library"
        }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ArtistDiscographyHeader(note, wikiUrl, onOpenExternalUrl)
        if (releaseTypeCounts.size >= 2) {
            ArtistDiscographyReleaseFilterStrip(
                totalCount = tiles.size,
                releaseTypeCounts = releaseTypeCounts,
                selectedReleaseType = activeReleaseType,
                onSelectReleaseType = { selectedReleaseType = it },
            )
        }
        if (filteredTiles.isEmpty()) {
            val cleanArtistName = remember(artistName) { stripInlineMathDelimiters(artistName) }
            RocheSurfaceCard {
                Text(
                    text = "No albums for $cleanArtistName in your library yet.",
                    color = colors.textMuted,
                    fontSize = 12.5.sp,
                    modifier = Modifier.padding(14.dp),
                )
            }
        } else {
            ArtistDiscographyGrid(filteredTiles, columns, onOpenAlbum, onAddExternalAlbum)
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
private fun ArtistDiscographyHeader(
    note: String,
    wikiUrl: String?,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "DISCOGRAPHY",
            color = colors.textMuted,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.8.sp,
            modifier = Modifier.semantics { heading() },
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = note,
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
            if (wikiUrl != null) {
                QuietWikiButton(onClick = { onOpenExternalUrl(wikiUrl) })
            }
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
        artworkAlpha = 0.45f,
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

@Composable
private fun ArtistBioCard(entryId: String, bio: String) {
    var expanded by rememberSaveable(entryId) { mutableStateOf(false) }
    val formattedBio = remember(bio) { formatInlineMathAnnotated(bio) }
    val isLong = formattedBio.length > ARTIST_BIO_COLLAPSE_CHARS
    RocheSurfaceCard {
        ArtistBioCardBody(
            formattedBio = formattedBio,
            isLong = isLong,
            expanded = expanded,
            onToggleExpanded = { expanded = !expanded },
        )
    }
}

@Composable
private fun ArtistBioCardBody(
    formattedBio: AnnotatedString,
    isLong: Boolean,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val actionLabel = if (expanded) "Show less" else "Read more"
    val stateLabel = if (expanded) "Expanded" else "Collapsed"
    val toggleModifier =
        if (isLong) {
            Modifier.clickable(
                    role = Role.Button,
                    onClickLabel = actionLabel,
                    onClick = onToggleExpanded,
                )
                .semantics { stateDescription = stateLabel }
        } else {
            Modifier
        }
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .then(toggleModifier)
                .padding(14.dp)
                .testTag("catalog_artist_bio"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = formattedBio,
            color = colors.textSecondary,
            fontSize = 13.sp,
            lineHeight = 19.sp,
            maxLines = if (expanded || !isLong) Int.MAX_VALUE else 4,
            overflow = TextOverflow.Ellipsis,
        )
        if (isLong) {
            Text(
                text = actionLabel,
                color = colors.accentBlue,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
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
    val label =
        when (releaseType.lowercase(Locale.ROOT)) {
            "ep" -> "EP"
            "single" -> "Single"
            "live" -> "Live"
            "compilation" -> "Compilation"
            else -> "Album"
        }
    return if (year != null && year > 0) "$label · $year" else label
}

private const val ARTIST_BIO_COLLAPSE_CHARS = 220
