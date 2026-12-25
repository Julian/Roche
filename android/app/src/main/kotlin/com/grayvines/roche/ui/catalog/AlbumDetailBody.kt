package com.grayvines.roche.ui.catalog

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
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
import com.grayvines.roche.data.catalog.AlbumTrackItem
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.MusicTrackLaunchRequest
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.rememberHighResImagePainter
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RochePalette
import com.grayvines.roche.ui.theme.RocheShapes
import java.util.Locale

@Composable
internal fun AlbumDetailSheetBody(
    model: CatalogDetailModel,
    isWide: Boolean,
    refreshState: CatalogMetaRefreshState,
    onAction: (MainAction) -> Unit,
    onEditDiaryLog: (DiaryEntryItem) -> Unit,
    onPlayAlbum: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val openList: (String) -> Unit = { colId -> onAction(MainAction.OpenCatalogCollection(colId)) }
    val onPlayTrack: (MusicTrackLaunchRequest) -> Unit = { track ->
        onAction(MainAction.PlayMusicTrack(track))
    }
    AlbumDetailHero(
        model = model,
        onPlayAlbum = onPlayAlbum,
        onOpenArtist =
            model.matchingArtistId?.let { id ->
                { onAction(MainAction.OpenCatalogDetailSheet(id)) }
            },
        onRank = { startFocusedRank(model.primaryAppearance, model.entry.id, onAction) },
    )
    CatalogDetailActionStrip(model, refreshState, onAction)
    if (isWide) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(18.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Box(modifier = Modifier.weight(ALBUM_TRACKLIST_WEIGHT)) {
                AlbumTracklistSection(model.entry, model.tracks, onPlayAlbum, onPlayTrack)
            }
            Column(
                modifier = Modifier.weight(ALBUM_SIDE_WEIGHT),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                CatalogListsSection(
                    model.appearances,
                    model.wikiUrl,
                    null,
                    openList,
                    onOpenExternalUrl,
                )
                CatalogDiarySection(
                    entry = model.entry,
                    logs = model.diaryLogs,
                    totalCount = model.diaryLogsTotalCount,
                    isLoading = model.isLoadingDiaryLogs,
                    onAction = onAction,
                    onEditDiaryLog = onEditDiaryLog,
                )
            }
        }
    } else {
        AlbumTracklistSection(model.entry, model.tracks, onPlayAlbum, onPlayTrack)
        CatalogListsSection(model.appearances, model.wikiUrl, null, openList, onOpenExternalUrl)
        CatalogDiarySection(
            entry = model.entry,
            logs = model.diaryLogs,
            totalCount = model.diaryLogsTotalCount,
            isLoading = model.isLoadingDiaryLogs,
            onAction = onAction,
            onEditDiaryLog = onEditDiaryLog,
        )
    }
}

@Composable
private fun AlbumDetailHero(
    model: CatalogDetailModel,
    onPlayAlbum: () -> Unit,
    onOpenArtist: (() -> Unit)?,
    onRank: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val entry = model.entry
    val genresLine = remember(model.genres) { model.genres.take(3).joinToString(" · ") }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AlbumHeroCoverButton(entry = entry, onClick = onPlayAlbum)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                HeroTitleWithYear(
                    title = entry.title,
                    releaseYear = entry.releaseYear,
                    onClick = onPlayAlbum,
                    onClickLabel = "Play in music app",
                    contentAlignment =
                        if (onOpenArtist != null) Alignment.BottomStart else Alignment.CenterStart,
                    testTag = "catalog_detail_play_title",
                )
                AlbumHeroCreatorsBlock(entry = entry, onOpenArtist = onOpenArtist)
            }
            HeroCompactRankBadge(
                appearance = model.primaryAppearance,
                onClick = onRank,
            )
        }
        if (genresLine.isNotBlank()) {
            Text(
                text = genresLine,
                color = colors.textSecondary,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun AlbumHeroCreatorsBlock(
    entry: CatalogEntryItem,
    onOpenArtist: (() -> Unit)?,
) {
    if (entry.primaryCreator.isBlank()) return
    val cleanCreators =
        remember(entry.creators) {
            entry.creators
                .map(::stripInlineMathDelimiters)
                .filter { it.isNotEmpty() }
                .joinToString(", ")
        }
    if (cleanCreators.isNotBlank()) {
        AlbumHeroArtistLine(
            artistName = cleanCreators,
            onOpenArtist = onOpenArtist,
        )
    }
}

@Composable
internal fun AlbumHeroCoverButton(
    entry: CatalogEntryItem,
    onClick: () -> Unit,
    primaryThumbnailUrl: String? = entry.thumbnailUrl,
    fallbackThumbnailUrl: String? = null,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Control
    val painter =
        rememberHighResImagePainter(
            primaryKey = primaryThumbnailUrl,
            fallbackKey = fallbackThumbnailUrl,
            filterQuality = FilterQuality.Medium,
        )
    val cleanTitle = remember(entry.title) { stripInlineMathDelimiters(entry.title) }
    Box(
        modifier =
            Modifier.size(78.dp)
                .clip(shape)
                .background(colors.surfaceElevated)
                .border(0.75.dp, colors.border.copy(alpha = 0.7f), shape)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    contentDescription = "Play $cleanTitle in music app"
                }
                .testTag("catalog_detail_album_cover")
    ) {
        if (painter != null) {
            Image(
                painter = painter,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Canvas(modifier = Modifier.fillMaxSize()) { drawVinylSleeveArtwork(colors) }
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.align(Alignment.BottomEnd)
                    .padding(5.dp)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(Color(0xD6141413))
                    .border(1.dp, Color.White.copy(alpha = 0.22f), CircleShape),
        ) {
            Canvas(modifier = Modifier.size(9.dp)) {
                val w = size.width
                val h = size.height
                val tri =
                    Path().apply {
                        moveTo(w * 0.26f, h * 0.14f)
                        lineTo(w * 0.88f, h * 0.50f)
                        lineTo(w * 0.26f, h * 0.86f)
                        close()
                    }
                drawPath(path = tri, color = RochePalette.Timberwolf)
            }
        }
    }
}

@Composable
private fun AlbumHeroArtistLine(
    artistName: String,
    onOpenArtist: (() -> Unit)?,
) {
    val colors = LocalRocheColors.current
    if (onOpenArtist != null) {
        Row(
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier =
                Modifier.fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RocheShapes.Small)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = "Open artist",
                        onClick = onOpenArtist,
                    )
                    .padding(horizontal = 4.dp, vertical = 2.dp)
                    .testTag("catalog_detail_artist_link"),
        ) {
            Text(
                text = artistName,
                color = colors.accentBlue,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Text(
                text = "→",
                color = colors.accentBlue,
                fontSize = 13.5.sp,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    } else {
        Text(
            text = artistName,
            color = colors.textSecondary,
            fontSize = 13.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
}

@Composable
private fun AlbumTracklistSection(
    entry: CatalogEntryItem,
    tracks: List<AlbumTrackItem>,
    onPlayAlbum: () -> Unit,
    onPlayMusicTrack: (MusicTrackLaunchRequest) -> Unit,
) {
    val summaryNote = remember(tracks) { formatTracklistSummary(tracks) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SheetSectionHeaderRow(title = "Tracklist", trailingNote = summaryNote)
        RocheSurfaceCard {
            if (tracks.isEmpty()) {
                AlbumTracklistEmptyFallback(onPlayAlbum = onPlayAlbum)
            } else {
                AlbumTracklistRows(
                    entry = entry,
                    tracks = tracks,
                    onPlayMusicTrack = onPlayMusicTrack,
                )
            }
        }
    }
}

@Composable
private fun AlbumTracklistEmptyFallback(onPlayAlbum: () -> Unit) {
    val colors = LocalRocheColors.current
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .clickable(onClick = onPlayAlbum)
                .semantics { role = Role.Button }
                .padding(horizontal = 14.dp, vertical = 14.dp)
                .testTag("catalog_detail_play_album_fallback"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = "Open album in your music app",
            color = colors.accentBlue,
            fontSize = 13.5.sp,
        )
        Text(
            text = "Tracklist appears automatically once album metadata is enriched.",
            color = colors.textMuted,
            fontSize = 11.5.sp,
            lineHeight = 16.sp,
        )
    }
}

@Composable
private fun AlbumTracklistRows(
    entry: CatalogEntryItem,
    tracks: List<AlbumTrackItem>,
    onPlayMusicTrack: (MusicTrackLaunchRequest) -> Unit,
) {
    val colors = LocalRocheColors.current
    val multiDisc = remember(tracks) { tracks.any { it.disc > 1 } }
    tracks.forEachIndexed { idx, track ->
        val isNewDisc = multiDisc && (idx == 0 || tracks[idx - 1].disc != track.disc)
        if (idx > 0) {
            HorizontalDivider(color = colors.border, thickness = 1.dp)
        }
        if (isNewDisc) {
            Text(
                text = "DISC ${track.disc}",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                letterSpacing = 0.8.sp,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
            )
        }
        AlbumTrackRow(
            track = track,
            onClick = {
                onPlayMusicTrack(
                    MusicTrackLaunchRequest(
                        trackTitle = track.title,
                        albumTitle = entry.title,
                        artist = track.artists.firstOrNull() ?: entry.primaryCreator,
                        spotifyUri = track.spotifyUri,
                    )
                )
            },
        )
    }
}

@Composable
private fun AlbumTrackRow(
    track: AlbumTrackItem,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val duration = remember(track.durationMs) { formatTrackDuration(track.durationMs) }
    val cleanTrackTitle = remember(track.title) { stripInlineMathDelimiters(track.title) }
    val formattedTrackTitle = remember(track.title) { formatInlineMathAnnotated(track.title) }
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 44.dp)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    contentDescription = "Play $cleanTrackTitle"
                }
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .testTag("catalog_track_${track.disc}_${track.number}"),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = track.number.toString(),
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            textAlign = TextAlign.End,
            modifier = Modifier.width(22.dp),
        )
        Text(
            text = formattedTrackTitle,
            color = colors.textPrimary,
            fontSize = 13.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (duration.isNotEmpty()) {
            Text(
                text = duration,
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
            )
        }
    }
}

private fun formatTracklistSummary(tracks: List<AlbumTrackItem>): String {
    if (tracks.isEmpty()) return ""
    val songWord = if (tracks.size == 1) "song" else "songs"
    val totalMs = tracks.mapNotNull { it.durationMs }.sum()
    val totalMinutes = (totalMs / MS_PER_MINUTE).toInt()
    return if (totalMinutes > 0) {
        "${tracks.size} $songWord · $totalMinutes min"
    } else {
        "${tracks.size} $songWord"
    }
}

private fun formatTrackDuration(durationMs: Long?): String {
    if (durationMs == null || durationMs <= 0L) return ""
    val totalSec = durationMs / MS_PER_SECOND
    val min = totalSec / SECONDS_PER_MINUTE
    val sec = totalSec % SECONDS_PER_MINUTE
    return "%d:%02d".format(Locale.US, min, sec)
}

@Composable
private fun SheetSectionHeaderRow(title: String, trailingNote: String = "") {
    val colors = LocalRocheColors.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title.uppercase(),
            color = colors.textMuted,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.8.sp,
            modifier = Modifier.semantics { heading() },
        )
        if (trailingNote.isNotBlank()) {
            Text(
                text = trailingNote,
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
        }
    }
}

private const val ALBUM_TRACKLIST_WEIGHT = 1.55f
private const val ALBUM_SIDE_WEIGHT = 1f
private const val MS_PER_SECOND = 1_000L
private const val SECONDS_PER_MINUTE = 60L
private const val MS_PER_MINUTE = 60_000L
