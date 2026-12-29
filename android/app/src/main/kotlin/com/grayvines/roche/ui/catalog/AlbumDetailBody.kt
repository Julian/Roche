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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.AlbumTrackItem
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.MusicTrackLaunchRequest
import com.grayvines.roche.data.catalog.extractReleaseType
import com.grayvines.roche.data.catalog.toMusicLaunchSnapshot
import com.grayvines.roche.ui.components.PlayPauseIcon
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.rememberHighResImagePainter
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import java.util.Locale

@Suppress("LongParameterList")
@Composable
internal fun AlbumDetailBody(
    model: CatalogDetailModel,
    isWide: Boolean,
    availableWidth: Dp,
    refreshState: CatalogMetaRefreshState,
    callbacks: CatalogDetailCallbacks,
    onHeroTitleBottomChanged: (Float) -> Unit,
) {
    val onPlayAlbum = { callbacks.onOpenCollectionDraw(model.entry.toMusicLaunchSnapshot()) }
    val onPlayTrack: (MusicTrackLaunchRequest) -> Unit = { track ->
        callbacks.onAction(MainAction.PlayMusicTrack(track))
    }
    AlbumDetailHero(
        model = model,
        isWide = isWide,
        availableWidth = availableWidth,
        onPlayAlbum = onPlayAlbum,
        onOpenArtist =
            model.matchingArtistId?.let { id ->
                { callbacks.onAction(MainAction.OpenCatalogDetail(id)) }
            },
        onAction = callbacks.onAction,
        onOpenExternalUrl = callbacks.onOpenExternalUrl,
        onHeroTitleBottomChanged = onHeroTitleBottomChanged,
    )
    CatalogSummaryCard(entryId = model.entry.id, summary = model.entry.summary)
    if (isWide) {
        AlbumDetailWideBody(
            model = model,
            refreshState = refreshState,
            onPlayTrack = onPlayTrack,
            callbacks = callbacks,
        )
    } else {
        AlbumTracklistSection(
            entry = model.entry,
            tracks = model.tracks,
            refreshState = refreshState,
            onPlayMusicTrack = onPlayTrack,
            onRefreshMetadata = {
                callbacks.onAction(MainAction.RefreshCatalogEntryMetadata(model.entry.id))
            },
        )
        CatalogListsSection(
            entryId = model.entry.id,
            appearances = model.appearances,
            removableManualListIds = model.removableManualListIds,
            onAction = callbacks.onAction,
        )
        CatalogDiarySection(
            entry = model.entry,
            logs = model.diaryLogs,
            totalCount = model.diaryLogsTotalCount,
            isLoading = model.isLoadingDiaryLogs,
            onEditDiaryLog = callbacks.onEditDiaryLog,
        )
    }
}

@Composable
private fun AlbumDetailWideBody(
    model: CatalogDetailModel,
    refreshState: CatalogMetaRefreshState,
    onPlayTrack: (MusicTrackLaunchRequest) -> Unit,
    callbacks: CatalogDetailCallbacks,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(WIDE_COLUMN_SPACING),
        verticalAlignment = Alignment.Top,
    ) {
        Box(modifier = Modifier.weight(ALBUM_TRACKLIST_WEIGHT)) {
            AlbumTracklistSection(
                entry = model.entry,
                tracks = model.tracks,
                refreshState = refreshState,
                onPlayMusicTrack = onPlayTrack,
                onRefreshMetadata = {
                    callbacks.onAction(MainAction.RefreshCatalogEntryMetadata(model.entry.id))
                },
            )
        }
        Column(
            modifier = Modifier.weight(ALBUM_SIDE_WEIGHT),
            verticalArrangement = Arrangement.spacedBy(WIDE_COLUMN_SPACING),
        ) {
            CatalogListsSection(
                entryId = model.entry.id,
                appearances = model.appearances,
                removableManualListIds = model.removableManualListIds,
                onAction = callbacks.onAction,
            )
            CatalogDiarySection(
                entry = model.entry,
                logs = model.diaryLogs,
                totalCount = model.diaryLogsTotalCount,
                isLoading = model.isLoadingDiaryLogs,
                onEditDiaryLog = callbacks.onEditDiaryLog,
            )
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun AlbumDetailHero(
    model: CatalogDetailModel,
    isWide: Boolean,
    availableWidth: Dp,
    onPlayAlbum: () -> Unit,
    onOpenArtist: (() -> Unit)?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onHeroTitleBottomChanged: (Float) -> Unit,
) {
    val coverSize =
        if (isWide) {
            ALBUM_HERO_WIDE_COVER_SIZE
        } else {
            (availableWidth * ALBUM_HERO_PORTRAIT_WIDTH_FRACTION).coerceIn(
                ALBUM_HERO_MIN_COVER_SIZE,
                ALBUM_HERO_MAX_COVER_SIZE,
            )
        }
    CatalogDetailHeroLayout(
        isWide = isWide,
        artwork = {
            PlayableCoverHero(
                entry = model.entry,
                size = coverSize,
                isResolvingMusic = model.isResolvingMusic,
                onClick = onPlayAlbum,
            )
        },
        meta = { metaModifier ->
            AlbumHeroMetaColumn(
                model = model,
                centered = !isWide,
                onOpenArtist = onOpenArtist,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
                onHeroTitleBottomChanged = onHeroTitleBottomChanged,
                modifier = metaModifier,
            )
        },
    )
}

@Suppress("LongParameterList")
@Composable
private fun AlbumHeroMetaColumn(
    model: CatalogDetailModel,
    centered: Boolean,
    onOpenArtist: (() -> Unit)?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onHeroTitleBottomChanged: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val alignment = if (centered) Alignment.CenterHorizontally else Alignment.Start
    Column(
        modifier = modifier,
        horizontalAlignment = alignment,
        verticalArrangement = Arrangement.spacedBy(HERO_META_ROW_SPACING),
    ) {
        AlbumHeroTextStack(
            model = model,
            centered = centered,
            onOpenArtist = onOpenArtist,
            onHeroTitleBottomChanged = onHeroTitleBottomChanged,
        )
        CatalogStandingPill(
            appearance = model.primaryAppearance,
            onClick = { startFocusedRank(model.primaryAppearance, model.entry.id, onAction) },
        )
        CatalogDetailActionBar(
            model = model,
            centered = centered,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
}

@Composable
private fun AlbumHeroTextStack(
    model: CatalogDetailModel,
    centered: Boolean,
    onOpenArtist: (() -> Unit)?,
    onHeroTitleBottomChanged: (Float) -> Unit,
) {
    val colors = LocalRocheColors.current
    val entry = model.entry
    val metaLine =
        remember(
            entry.metadataJson,
            entry.title,
            entry.releaseYear,
            model.tracks,
            model.diaryLogsTotalCount,
        ) {
            buildAlbumHeroMetaLine(
                entry = entry,
                tracks = model.tracks,
                diaryCount = model.diaryLogsTotalCount,
            )
        }
    val genresLine =
        remember(model.genres) { model.genres.take(MAX_HERO_GENRES).joinToString(" · ") }
    val alignment = if (centered) Alignment.CenterHorizontally else Alignment.Start
    val textAlign = if (centered) TextAlign.Center else TextAlign.Start

    Column(horizontalAlignment = alignment, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        CatalogHeroTitle(
            title = entry.title,
            centered = centered,
            onBottomChanged = onHeroTitleBottomChanged,
        )
        AlbumHeroCreatorsBlock(entry = entry, centered = centered, onOpenArtist = onOpenArtist)
    }
    if (metaLine.isNotBlank()) {
        Text(
            text = metaLine,
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            textAlign = textAlign,
            modifier = Modifier.testTag("catalog_detail_meta_line"),
        )
    }
    if (genresLine.isNotBlank()) {
        Text(
            text = genresLine,
            color = colors.textSecondary,
            fontSize = 12.5.sp,
            textAlign = textAlign,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AlbumHeroCreatorsBlock(
    entry: CatalogEntryItem,
    centered: Boolean,
    onOpenArtist: (() -> Unit)?,
) {
    if (entry.primaryCreator.isBlank()) return
    val cleanCreators = remember(entry.creators) { formatCatalogCreatorsLabel(entry.creators) }
    if (cleanCreators.isNotBlank()) {
        CatalogHeroArtistLine(
            artistName = cleanCreators,
            centered = centered,
            onOpenArtist = onOpenArtist,
        )
    }
}

@Composable
internal fun PlayableCoverHero(
    entry: CatalogEntryItem,
    size: Dp,
    onClick: () -> Unit,
    isResolvingMusic: Boolean = false,
    primaryThumbnailUrl: String? = entry.thumbnailUrl,
    fallbackThumbnailUrl: String? = null,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Card
    val painter =
        rememberHighResImagePainter(
            primaryKey = primaryThumbnailUrl,
            fallbackKey = fallbackThumbnailUrl,
            filterQuality = FilterQuality.High,
        )
    val cleanTitle = remember(entry.title) { stripInlineMathDelimiters(entry.title) }
    val playBadgeSize =
        if (size >= LARGE_COVER_THRESHOLD) LARGE_PLAY_BADGE_SIZE else SMALL_PLAY_BADGE_SIZE
    val playIconSize =
        if (size >= LARGE_COVER_THRESHOLD) LARGE_PLAY_ICON_SIZE else SMALL_PLAY_ICON_SIZE

    Box(
        modifier =
            Modifier.size(size)
                .shadow(elevation = COVER_SHADOW_ELEVATION, shape = shape, clip = false)
                .clip(shape)
                .background(colors.surfaceElevated)
                .border(0.75.dp, colors.border.copy(alpha = 0.7f), shape)
                .clickable(enabled = !isResolvingMusic, onClick = onClick)
                .semantics {
                    role = Role.Button
                    contentDescription = "Play $cleanTitle in music app"
                    if (isResolvingMusic) {
                        stateDescription = "Opening music app"
                    }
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
        HeroPlayOverlayBadge(
            badgeSize = playBadgeSize,
            iconSize = playIconSize,
            isResolving = isResolvingMusic,
            modifier = Modifier.align(Alignment.BottomEnd).padding(PLAY_BADGE_INSET),
        )
    }
}

@Composable
internal fun HeroPlayOverlayBadge(
    badgeSize: Dp,
    iconSize: Dp,
    modifier: Modifier = Modifier,
    isResolving: Boolean = false,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .size(badgeSize)
                .shadow(elevation = PLAY_BADGE_SHADOW, shape = CircleShape, clip = false)
                .clip(CircleShape)
                .background(PLAY_BADGE_SCRIM)
                .border(1.5.dp, PLAY_BADGE_ACCENT, CircleShape),
    ) {
        if (isResolving) {
            CircularProgressIndicator(
                color = PLAY_BADGE_ACCENT,
                strokeWidth = 2.dp,
                modifier =
                    Modifier.size(iconSize).testTag("catalog_detail_cover_resolving_spinner"),
            )
        } else {
            PlayPauseIcon(
                isPlaying = false,
                tint = PLAY_BADGE_ACCENT,
                size = iconSize,
            )
        }
    }
}

internal fun computeCollapsedTrackCount(tracks: List<AlbumTrackItem>): Int {
    if (tracks.size <= ALBUM_TRACKLIST_COLLAPSE_THRESHOLD) return tracks.size
    val distinctDiscs = tracks.map { it.disc }.distinct()
    if (distinctDiscs.size > 1) {
        val firstDisc = distinctDiscs.first()
        val firstDiscCount = tracks.takeWhile { it.disc == firstDisc }.size
        if (firstDiscCount in MULTI_DISC_MIN_PREVIEW..ALBUM_TRACKLIST_COLLAPSE_THRESHOLD) {
            return firstDiscCount
        }
    }
    return ALBUM_TRACKLIST_COLLAPSE_PREVIEW_COUNT
}

@Composable
private fun AlbumTracklistSection(
    entry: CatalogEntryItem,
    tracks: List<AlbumTrackItem>,
    refreshState: CatalogMetaRefreshState,
    onPlayMusicTrack: (MusicTrackLaunchRequest) -> Unit,
    onRefreshMetadata: () -> Unit,
) {
    val discCount = remember(tracks) { tracks.map { it.disc }.distinct().size }
    val isMultiDisc = discCount > 1
    val headerNote = if (isMultiDisc) "$discCount discs" else ""
    val canRefresh =
        remember(entry, refreshState.canRefreshOnline) {
            canRefreshCatalogMetadata(entry, hasBearerToken = refreshState.canRefreshOnline)
        }
    var showAllTracks by rememberSaveable(entry.id) { mutableStateOf(false) }
    val collapsedCount = remember(tracks) { computeCollapsedTrackCount(tracks) }
    val isCollapsible = collapsedCount < tracks.size
    val displayedTracks =
        remember(tracks, showAllTracks, isCollapsible, collapsedCount) {
            if (isCollapsible && !showAllTracks) tracks.take(collapsedCount) else tracks
        }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DetailSectionHeaderRow(title = "Tracklist", trailingNote = headerNote)
        RocheSurfaceCard {
            if (tracks.isEmpty()) {
                AlbumTracklistEmptyFallback(
                    isEnriching = refreshState.isEnriching,
                    canRefresh = canRefresh,
                    canRefreshOnline = refreshState.canRefreshOnline,
                    onRefreshMetadata = onRefreshMetadata,
                )
            } else {
                AlbumTracklistRows(
                    entry = entry,
                    tracks = displayedTracks,
                    isMultiDisc = isMultiDisc,
                    onPlayMusicTrack = onPlayMusicTrack,
                )
                if (isCollapsible) {
                    AlbumTracklistToggleRow(
                        totalTrackCount = tracks.size,
                        discCount = discCount,
                        expanded = showAllTracks,
                        onToggle = { showAllTracks = !showAllTracks },
                    )
                }
            }
        }
    }
}

@Composable
private fun AlbumTracklistToggleRow(
    totalTrackCount: Int,
    discCount: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val expandLabel =
        if (discCount > 1) {
            "Show all $totalTrackCount tracks · $discCount discs"
        } else {
            "Show all $totalTrackCount tracks"
        }
    HorizontalDivider(color = colors.border, thickness = 1.dp)
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(onClick = onToggle)
                .semantics { role = Role.Button }
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .testTag("catalog_tracklist_toggle_btn"),
    ) {
        Text(
            text = if (expanded) "Show fewer tracks" else expandLabel,
            color = colors.accentBlue,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

internal fun albumTracklistEmptyStatusText(
    isEnriching: Boolean,
    canRefresh: Boolean,
    canRefreshOnline: Boolean,
): String =
    when {
        isEnriching -> "Fetching tracklist from server…"
        canRefresh -> "No tracklist cached yet."
        canRefreshOnline -> "No tracklist available for this album."
        else -> "No tracklist cached locally. Connect to a Roche server to enrich album tracklists."
    }

@Composable
private fun AlbumTracklistEmptyFallback(
    isEnriching: Boolean,
    canRefresh: Boolean,
    canRefreshOnline: Boolean,
    onRefreshMetadata: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val statusText =
        albumTracklistEmptyStatusText(
            isEnriching = isEnriching,
            canRefresh = canRefresh,
            canRefreshOnline = canRefreshOnline,
        )
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = statusText,
            color = colors.textMuted,
            fontSize = 12.5.sp,
            lineHeight = 18.sp,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
        )
        if (canRefresh && !isEnriching) {
            HorizontalDivider(color = colors.border, thickness = 1.dp)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier =
                    Modifier.fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clickable(onClick = onRefreshMetadata)
                        .semantics { role = Role.Button }
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                        .testTag("catalog_detail_fetch_tracklist_btn"),
            ) {
                Text(
                    text = "Fetch tracklist",
                    color = colors.accentBlue,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
private fun AlbumTracklistRows(
    entry: CatalogEntryItem,
    tracks: List<AlbumTrackItem>,
    isMultiDisc: Boolean,
    onPlayMusicTrack: (MusicTrackLaunchRequest) -> Unit,
) {
    val colors = LocalRocheColors.current
    tracks.forEachIndexed { idx, track ->
        val isNewDisc = isMultiDisc && (idx == 0 || tracks[idx - 1].disc != track.disc)
        if (idx > 0) {
            HorizontalDivider(color = colors.border, thickness = 1.dp)
        }
        if (isNewDisc) {
            Box(
                modifier =
                    Modifier.fillMaxWidth()
                        .background(colors.surfaceElevated)
                        .padding(horizontal = 14.dp, vertical = 6.dp)
            ) {
                Text(
                    text = "DISC ${track.disc}",
                    color = colors.textMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    letterSpacing = 0.8.sp,
                )
            }
            HorizontalDivider(color = colors.border, thickness = 1.dp)
        }
        val distinctArtists =
            remember(track.artists, entry.creators) {
                resolveDistinctTrackArtists(track.artists, entry.creators)
            }
        AlbumTrackRow(
            track = track,
            distinctArtistsLabel = distinctArtists,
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
    distinctArtistsLabel: String,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val duration = remember(track.durationMs) { formatTrackDuration(track.durationMs) }
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(
                    role = Role.Button,
                    onClickLabel = "Play",
                    onClick = onClick,
                )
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
            maxLines = 1,
            softWrap = false,
            textAlign = TextAlign.End,
            modifier = Modifier.widthIn(min = 24.dp),
        )
        AlbumTrackTitleColumn(
            track = track,
            distinctArtistsLabel = distinctArtistsLabel,
            modifier = Modifier.weight(1f),
        )
        if (duration.isNotEmpty()) {
            Text(
                text = duration,
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun AlbumTrackTitleColumn(
    track: AlbumTrackItem,
    distinctArtistsLabel: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val formattedTrackTitle = remember(track.title) { formatInlineMathAnnotated(track.title) }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = formattedTrackTitle,
            color = colors.textPrimary,
            fontSize = 13.5.sp,
            lineHeight = 18.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (distinctArtistsLabel.isNotBlank()) {
            Text(
                text = distinctArtistsLabel,
                color = colors.textMuted,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("catalog_track_artists_${track.disc}_${track.number}"),
            )
        }
    }
}

internal fun resolveDistinctTrackArtists(
    trackArtists: List<String>,
    albumCreators: List<String>,
): String {
    val cleanTrack =
        trackArtists.map { stripInlineMathDelimiters(it).trim() }.filter { it.isNotEmpty() }
    if (cleanTrack.isEmpty()) return ""
    val normalizedAlbum =
        albumCreators
            .map { stripInlineMathDelimiters(it).trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .toSet()
    val normalizedTrack = cleanTrack.map { it.lowercase(Locale.ROOT) }.toSet()
    if (normalizedTrack == normalizedAlbum) return ""
    return cleanTrack.joinToString(", ")
}

internal fun buildAlbumHeroMetaLine(
    entry: CatalogEntryItem,
    tracks: List<AlbumTrackItem>,
    diaryCount: Int,
): String {
    val releaseTypeLabel =
        formatReleaseTypeLabel(extractReleaseType(entry.metadataJson, entry.title))
    val parts = buildList {
        add(releaseTypeLabel)
        entry.releaseYear?.takeIf { it > 0 }?.let { add(it.toString()) }
        if (tracks.isNotEmpty()) {
            val noun = if (tracks.size == 1) "track" else "tracks"
            add("${tracks.size} $noun")
            val totalMinutes = (tracks.mapNotNull { it.durationMs }.sum() / MS_PER_MINUTE).toInt()
            if (totalMinutes > 0) {
                add("$totalMinutes min")
            }
        }
        formatLoggedCountLabel(entry.kind, diaryCount)?.let(::add)
    }
    return parts.joinToString(" · ")
}

private fun formatTrackDuration(durationMs: Long?): String {
    if (durationMs == null || durationMs <= 0L) return ""
    val totalSec = durationMs / MS_PER_SECOND
    val min = totalSec / SECONDS_PER_MINUTE
    val sec = totalSec % SECONDS_PER_MINUTE
    return "%d:%02d".format(Locale.US, min, sec)
}

private val PLAY_BADGE_SCRIM = Color(0xEB141413)
internal val PLAY_BADGE_ACCENT = Color(0xFF54B8B5)
private val PLAY_BADGE_SHADOW = 4.dp
private val ALBUM_HERO_WIDE_COVER_SIZE = 188.dp
private val ALBUM_HERO_MIN_COVER_SIZE = 196.dp
private val ALBUM_HERO_MAX_COVER_SIZE = 236.dp
private const val ALBUM_HERO_PORTRAIT_WIDTH_FRACTION = 0.62f
private val LARGE_COVER_THRESHOLD = 160.dp
private val LARGE_PLAY_BADGE_SIZE = 44.dp
private val SMALL_PLAY_BADGE_SIZE = 32.dp
private val LARGE_PLAY_ICON_SIZE = 18.dp
private val SMALL_PLAY_ICON_SIZE = 14.dp
private val PLAY_BADGE_INSET = 10.dp
private val COVER_SHADOW_ELEVATION = 6.dp
private val HERO_META_ROW_SPACING = 4.dp
private val WIDE_COLUMN_SPACING = 20.dp
private const val MAX_HERO_GENRES = 3
private const val ALBUM_TRACKLIST_COLLAPSE_THRESHOLD = 14
private const val ALBUM_TRACKLIST_COLLAPSE_PREVIEW_COUNT = 12
private const val MULTI_DISC_MIN_PREVIEW = 4
private const val ALBUM_TRACKLIST_WEIGHT = 1.55f
private const val ALBUM_SIDE_WEIGHT = 1f
private const val MS_PER_SECOND = 1_000L
private const val SECONDS_PER_MINUTE = 60L
private const val MS_PER_MINUTE = 60_000L
