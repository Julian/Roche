package com.grayvines.roche.ui.catalog

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.data.catalog.ArtistLibraryAlbum
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListAppearance
import com.grayvines.roche.data.catalog.DiscographyAlbumItem
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.TierBadgePill
import com.grayvines.roche.ui.components.rememberEntryThumbnailBitmap
import com.grayvines.roche.ui.components.rememberHighResImageBitmap
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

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
    val bitmap = rememberHighResImageBitmap(primaryKey = portraitUrl, fallbackKey = null)
    val countLabel =
        if (inLibraryCount == 1) "1 album in library" else "$inLibraryCount albums in library"
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.size(70.dp)
                    .clip(CircleShape)
                    .background(colors.surfaceElevated)
                    .border(1.dp, colors.border, CircleShape),
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Text(
                    text = entry.title.take(1).uppercase(),
                    color = colors.textMuted,
                    fontFamily = headlineFamily,
                    fontSize = 24.sp,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = "ARTIST",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                letterSpacing = 0.8.sp,
            )
            Text(
                text = entry.title,
                color = colors.textPrimary,
                fontFamily = headlineFamily,
                fontSize = 21.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(text = countLabel, color = colors.textSecondary, fontSize = 12.sp)
        }
        HeroCompactRankBadge(appearance = primaryAppearance, onClick = onRank)
    }
}

private sealed interface DiscographyTile {
    data class InLibrary(val item: ArtistLibraryAlbum) : DiscographyTile

    data class External(val item: DiscographyAlbumItem) : DiscographyTile
}

@Suppress("LongParameterList")
@Composable
private fun ArtistDiscographySection(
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
            inLibraryAlbums.map(DiscographyTile::InLibrary) +
                externalAlbums.map(DiscographyTile::External)
        }
    val note =
        if (externalAlbums.isNotEmpty()) {
            "${inLibraryAlbums.size} of ${tiles.size} in library"
        } else {
            "${inLibraryAlbums.size} in library"
        }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ArtistDiscographyHeader(
            note = note,
            wikiUrl = wikiUrl,
            onOpenExternalUrl = onOpenExternalUrl,
        )
        if (tiles.isEmpty()) {
            RocheSurfaceCard {
                Text(
                    text = "No albums for $artistName in your library yet.",
                    color = colors.textMuted,
                    fontSize = 12.5.sp,
                    modifier = Modifier.padding(14.dp),
                )
            }
        } else {
            ArtistDiscographyGrid(
                tiles = tiles,
                columns = columns,
                onOpenAlbum = onOpenAlbum,
                onAddExternalAlbum = onAddExternalAlbum,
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
private fun DiscographyLibraryCard(album: ArtistLibraryAlbum, onClick: () -> Unit) {
    val colors = LocalRocheColors.current
    val shape = RoundedCornerShape(9.dp)
    val bitmap = rememberEntryThumbnailBitmap(null, album.entry.thumbnailUrl)
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .clip(shape)
                .clickable(onClick = onClick)
                .semantics { role = Role.Button }
                .testTag("artist_discog_album_${album.entry.id}"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(shape)
                    .background(colors.background)
                    .border(1.dp, colors.border, shape),
        ) {
            if (bitmap != null) {
                Image(
                    bitmap,
                    null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Text(text = "♪", color = colors.textMuted, fontSize = 18.sp)
            }
        }
        Text(
            text = album.entry.title,
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 13.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = album.entry.releaseYear?.takeIf { it > 0 }?.toString().orEmpty(),
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
            if (album.tier != null) {
                TierBadgePill(tier = album.tier)
            }
        }
    }
}

@Composable
private fun DiscographyExternalCard(album: DiscographyAlbumItem, onClick: () -> Unit) {
    val colors = LocalRocheColors.current
    val shape = RoundedCornerShape(9.dp)
    val pillShape = RoundedCornerShape(999.dp)
    val bitmap = rememberEntryThumbnailBitmap(null, album.thumbnailUrl)
    Column(
        modifier =
            Modifier.fillMaxWidth().clip(shape).clickable(onClick = onClick).semantics {
                role = Role.Button
            },
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(shape)
                    .background(colors.background)
                    .border(1.dp, colors.border, shape),
        ) {
            if (bitmap != null) {
                Image(
                    bitmap,
                    null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().alpha(0.45f),
                )
            }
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
        }
        Text(
            text = album.title,
            color = colors.textSecondary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 13.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = album.releaseYear?.toString() ?: "Album",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
        )
    }
}

@Composable
private fun ArtistBioCard(entryId: String, bio: String) {
    val colors = LocalRocheColors.current
    var expanded by rememberSaveable(entryId) { mutableStateOf(false) }
    val isLong = bio.length > ARTIST_BIO_COLLAPSE_CHARS
    RocheSurfaceCard {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp).testTag("catalog_artist_bio"),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = bio,
                color = colors.textSecondary,
                fontSize = 13.sp,
                lineHeight = 19.sp,
                maxLines = if (expanded || !isLong) Int.MAX_VALUE else 4,
                overflow = TextOverflow.Ellipsis,
            )
            if (isLong) {
                Box(
                    contentAlignment = Alignment.CenterStart,
                    modifier =
                        Modifier.minimumInteractiveComponentSize()
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { expanded = !expanded }
                            .semantics { role = Role.Button }
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = if (expanded) "Show less" else "Read more",
                        color = colors.accentBlue,
                        fontSize = 12.sp,
                    )
                }
            }
        }
    }
}

private const val ARTIST_BIO_COLLAPSE_CHARS = 220
