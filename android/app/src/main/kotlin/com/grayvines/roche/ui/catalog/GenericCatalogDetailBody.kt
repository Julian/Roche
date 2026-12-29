package com.grayvines.roche.ui.catalog

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.toMusicTrackLaunchRequest
import com.grayvines.roche.model.CoverAspectBucket
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.aspectBucketForKind
import com.grayvines.roche.ui.components.CatalogCoverThumbnail
import com.grayvines.roche.ui.components.CoverArtworkFrame
import com.grayvines.roche.ui.components.DeArrowToggleButton
import com.grayvines.roche.ui.components.DeArrowUiResult
import com.grayvines.roche.ui.components.GridMonogramArtworkFallback
import com.grayvines.roche.ui.components.LocalOnOpenVideo
import com.grayvines.roche.ui.components.LocalSmartTubeConnected
import com.grayvines.roche.ui.components.rememberHighResImagePainter
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import java.time.ZoneOffset

@Suppress("LongParameterList")
@Composable
internal fun GenericCatalogDetailBody(
    model: CatalogDetailModel,
    deArrow: DeArrowUiResult,
    isWide: Boolean,
    availableWidth: Dp,
    callbacks: CatalogDetailCallbacks,
    onHeroTitleBottomChanged: (Float) -> Unit,
) {
    val entry = model.entry
    val onPlaySong =
        entry.toMusicTrackLaunchRequest()?.let { track ->
            { callbacks.onAction(MainAction.PlayMusicTrack(track)) }
        }
    GenericCatalogDetailHero(
        model = model,
        deArrow = deArrow,
        isWide = isWide,
        availableWidth = availableWidth,
        onPlaySong = onPlaySong,
        callbacks = callbacks,
        onHeroTitleBottomChanged = onHeroTitleBottomChanged,
    )
    CatalogSummaryCard(entryId = entry.id, summary = entry.summary)
    GenericCatalogDetailSections(
        model = model,
        isWide = isWide,
        callbacks = callbacks,
    )
}

@Composable
private fun GenericCatalogDetailSections(
    model: CatalogDetailModel,
    isWide: Boolean,
    callbacks: CatalogDetailCallbacks,
) {
    val entry = model.entry
    val showDiary = entry.kind.isDiaryVisibleKind || model.diaryLogs.isNotEmpty()
    val listsSection: @Composable () -> Unit = {
        CatalogListsSection(
            entryId = entry.id,
            appearances = model.appearances,
            removableManualListIds = model.removableManualListIds,
            onAction = callbacks.onAction,
        )
    }
    val diarySection: @Composable () -> Unit = {
        if (showDiary) {
            CatalogDiarySection(
                entry = entry,
                logs = model.diaryLogs,
                totalCount = model.diaryLogsTotalCount,
                isLoading = model.isLoadingDiaryLogs,
                onEditDiaryLog = callbacks.onEditDiaryLog,
            )
        }
    }
    if (isWide && model.appearances.isNotEmpty() && showDiary) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Box(modifier = Modifier.weight(1f)) { listsSection() }
            Box(modifier = Modifier.weight(1f)) { diarySection() }
        }
    } else {
        listsSection()
        diarySection()
    }
}

@Suppress("LongParameterList")
@Composable
private fun GenericCatalogDetailHero(
    model: CatalogDetailModel,
    deArrow: DeArrowUiResult,
    isWide: Boolean,
    availableWidth: Dp,
    onPlaySong: (() -> Unit)?,
    callbacks: CatalogDetailCallbacks,
    onHeroTitleBottomChanged: (Float) -> Unit,
) {
    val onOpenArtist =
        model.matchingArtistId?.let { id ->
            { callbacks.onAction(MainAction.OpenCatalogDetail(id)) }
        }
    CatalogDetailHeroLayout(
        isWide = isWide,
        artwork = {
            GenericCatalogHeroCover(
                model = model,
                deArrow = deArrow,
                isWide = isWide,
                availableWidth = availableWidth,
                onPlaySong = onPlaySong,
                callbacks = callbacks,
            )
        },
        meta = { metaModifier ->
            GenericCatalogHeroMetaColumn(
                model = model,
                deArrow = deArrow,
                centered = !isWide,
                onOpenArtist = onOpenArtist,
                onAction = callbacks.onAction,
                onOpenExternalUrl = callbacks.onOpenExternalUrl,
                onHeroTitleBottomChanged = onHeroTitleBottomChanged,
                modifier = metaModifier,
            )
        },
    )
}

@Suppress("LongParameterList")
@Composable
private fun GenericCatalogHeroCover(
    model: CatalogDetailModel,
    deArrow: DeArrowUiResult,
    isWide: Boolean,
    availableWidth: Dp,
    onPlaySong: (() -> Unit)?,
    callbacks: CatalogDetailCallbacks,
) {
    val entry = model.entry
    val hasArtwork =
        !deArrow.primaryThumbnailUrl.isNullOrBlank() ||
            !deArrow.fallbackThumbnailUrl.isNullOrBlank()
    val bucket = aspectBucketForKind(entry.kind)
    when {
        onPlaySong != null ->
            PlayableCoverHero(
                entry = entry,
                size = resolveSongHeroCoverSize(isWide, availableWidth),
                isResolvingMusic = model.isResolvingMusic,
                onClick = onPlaySong,
                primaryThumbnailUrl = deArrow.primaryThumbnailUrl,
                fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
            )
        bucket == CoverAspectBucket.LANDSCAPE && (hasArtwork || entry.kind == EntryKind.VIDEO) ->
            GenericLandscapeHeroCover(
                model = model,
                deArrow = deArrow,
                width = resolveLandscapeHeroWidth(isWide, availableWidth),
                callbacks = callbacks,
            )
        bucket == CoverAspectBucket.PORTRAIT ->
            GenericPortraitHeroCover(
                entry = entry,
                deArrow = deArrow,
                width = resolvePortraitHeroWidth(hasArtwork, isWide),
            )
        hasArtwork ->
            GenericSquareHighResHeroCover(
                entry = entry,
                deArrow = deArrow,
                size = if (isWide) GENERIC_WIDE_COVER_SIZE else GENERIC_PORTRAIT_COVER_SIZE,
            )
        else ->
            CatalogCoverThumbnail(
                thumbnailUrl = null,
                kind = entry.kind,
                size = GENERIC_FALLBACK_COVER_SIZE,
            )
    }
}

private fun resolveSongHeroCoverSize(isWide: Boolean, availableWidth: Dp): Dp =
    if (isWide) {
        SONG_WIDE_COVER_SIZE
    } else {
        (availableWidth * SONG_PORTRAIT_WIDTH_FRACTION).coerceIn(
            SONG_MIN_COVER_SIZE,
            SONG_MAX_COVER_SIZE,
        )
    }

private fun resolveLandscapeHeroWidth(isWide: Boolean, availableWidth: Dp): Dp =
    if (isWide) LANDSCAPE_WIDE_WIDTH else availableWidth.coerceAtMost(LANDSCAPE_PORTRAIT_MAX_WIDTH)

private fun resolvePortraitHeroWidth(hasArtwork: Boolean, isWide: Boolean): Dp =
    when {
        !hasArtwork -> GENERIC_FALLBACK_COVER_SIZE
        isWide -> POSTER_WIDE_WIDTH
        else -> POSTER_PORTRAIT_WIDTH
    }

private data class LandscapeVideoTapSpec(
    val onClick: () -> Unit,
    val contentDescription: String,
)

@Composable
private fun rememberLandscapeVideoTapSpec(
    model: CatalogDetailModel,
    displayTitle: String,
    callbacks: CatalogDetailCallbacks,
): LandscapeVideoTapSpec? {
    val entry = model.entry
    if (entry.kind != EntryKind.VIDEO) return null
    val isSmartTubeConnected = LocalSmartTubeConnected.current
    val onOpenVideo = LocalOnOpenVideo.current
    val castRequest =
        remember(entry, model.isReadable, isSmartTubeConnected) {
            resolveCatalogEntryCastVideoRequest(
                entry = entry,
                isReadable = model.isReadable,
                isSmartTubeConnected = isSmartTubeConnected,
            )
        }
    val externalUrl = remember(entry.url) { resolveCatalogExternalUrl(entry.url) }
    val cleanTitle = remember(displayTitle) { stripInlineMathDelimiters(displayTitle) }
    return when {
        castRequest != null && onOpenVideo != null ->
            LandscapeVideoTapSpec(
                onClick = { onOpenVideo(castRequest) },
                contentDescription = "Cast $cleanTitle to TV",
            )
        model.isReadable ->
            LandscapeVideoTapSpec(
                onClick = { callbacks.onAction(MainAction.OpenReader(entry.id, push = true)) },
                contentDescription = "Watch $cleanTitle",
            )
        externalUrl != null ->
            LandscapeVideoTapSpec(
                onClick = { callbacks.onOpenExternalUrl(externalUrl) },
                contentDescription = "Watch $cleanTitle",
            )
        else -> null
    }
}

@Composable
private fun GenericLandscapeHeroCover(
    model: CatalogDetailModel,
    deArrow: DeArrowUiResult,
    width: Dp,
    callbacks: CatalogDetailCallbacks,
) {
    val entry = model.entry
    val tapSpec = rememberLandscapeVideoTapSpec(model, deArrow.displayTitle, callbacks)
    val painter =
        rememberHighResImagePainter(
            primaryKey = deArrow.primaryThumbnailUrl,
            fallbackKey = deArrow.fallbackThumbnailUrl,
            contentScale = ContentScale.Crop,
            filterQuality = FilterQuality.High,
        )
    val tapMod =
        if (tapSpec != null) {
            Modifier.clip(RocheShapes.Card).clickable(onClick = tapSpec.onClick).semantics {
                role = Role.Button
                contentDescription = tapSpec.contentDescription
            }
        } else {
            Modifier
        }
    Box(
        modifier =
            Modifier.width(width)
                .shadow(elevation = POSTER_SHADOW_ELEVATION, shape = RocheShapes.Card, clip = false)
                .then(tapMod)
                .testTag("catalog_detail_landscape_cover")
    ) {
        CoverArtworkFrame(
            aspectRatio = CoverAspectBucket.LANDSCAPE.ratio,
            painter = painter,
            shape = RocheShapes.Card,
            contentScale = ContentScale.Crop,
            fallbackContent = {
                GridMonogramArtworkFallback(title = deArrow.displayTitle, kind = entry.kind)
            },
        )
        if (tapSpec != null) {
            HeroPlayOverlayBadge(
                badgeSize = LANDSCAPE_PLAY_BADGE_SIZE,
                iconSize = LANDSCAPE_PLAY_ICON_SIZE,
                modifier = Modifier.align(Alignment.BottomEnd).padding(LANDSCAPE_PLAY_BADGE_INSET),
            )
        }
    }
}

@Composable
private fun GenericSquareHighResHeroCover(
    entry: CatalogEntryItem,
    deArrow: DeArrowUiResult,
    size: Dp,
) {
    val painter =
        rememberHighResImagePainter(
            primaryKey = deArrow.primaryThumbnailUrl,
            fallbackKey = deArrow.fallbackThumbnailUrl,
            contentScale = ContentScale.Crop,
            filterQuality = FilterQuality.High,
        )
    CoverArtworkFrame(
        aspectRatio = 1f,
        painter = painter,
        shape = RocheShapes.Card,
        contentScale = ContentScale.Crop,
        modifier =
            Modifier.size(size)
                .shadow(elevation = POSTER_SHADOW_ELEVATION, shape = RocheShapes.Card, clip = false)
                .testTag("catalog_detail_square_cover"),
        fallbackContent = {
            GridMonogramArtworkFallback(title = deArrow.displayTitle, kind = entry.kind)
        },
    )
}

@Composable
private fun GenericPortraitHeroCover(
    entry: CatalogEntryItem,
    deArrow: DeArrowUiResult,
    width: Dp,
) {
    val painter =
        rememberHighResImagePainter(
            primaryKey = deArrow.primaryThumbnailUrl,
            fallbackKey = deArrow.fallbackThumbnailUrl,
            contentScale = ContentScale.Crop,
            filterQuality = FilterQuality.High,
        )
    CoverArtworkFrame(
        aspectRatio = CoverAspectBucket.PORTRAIT.ratio,
        painter = painter,
        shape = RocheShapes.Card,
        contentScale = ContentScale.Crop,
        modifier =
            Modifier.width(width)
                .shadow(elevation = POSTER_SHADOW_ELEVATION, shape = RocheShapes.Card, clip = false)
                .testTag("catalog_detail_portrait_cover"),
        fallbackContent = {
            GridMonogramArtworkFallback(title = deArrow.displayTitle, kind = entry.kind)
        },
    )
}

@Suppress("LongParameterList")
@Composable
private fun GenericCatalogHeroMetaColumn(
    model: CatalogDetailModel,
    deArrow: DeArrowUiResult,
    centered: Boolean,
    onOpenArtist: (() -> Unit)?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onHeroTitleBottomChanged: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val entry = model.entry
    val alignment = if (centered) Alignment.CenterHorizontally else Alignment.Start
    Column(
        modifier = modifier,
        horizontalAlignment = alignment,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        GenericHeroTextMeta(
            model = model,
            deArrow = deArrow,
            centered = centered,
            onOpenArtist = onOpenArtist,
            onHeroTitleBottomChanged = onHeroTitleBottomChanged,
        )
        deArrow.onToggleShowOriginal?.let { toggle ->
            DeArrowToggleButton(
                isShowingOriginal = deArrow.isShowingOriginal,
                onToggle = toggle,
                testTag = "catalog_detail_dearrow_toggle_btn",
            )
        }
        CatalogIdentifiersRow(
            identifiers = entry.identifiers,
            onOpenExternalUrl = onOpenExternalUrl,
            centered = centered,
        )
        CatalogStandingPill(
            appearance = model.primaryAppearance,
            onClick = { startFocusedRank(model.primaryAppearance, entry.id, onAction) },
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
private fun GenericHeroTextMeta(
    model: CatalogDetailModel,
    deArrow: DeArrowUiResult,
    centered: Boolean,
    onOpenArtist: (() -> Unit)?,
    onHeroTitleBottomChanged: (Float) -> Unit,
) {
    val colors = LocalRocheColors.current
    val entry = model.entry
    val metaSubLine =
        remember(
            entry.publishedAt,
            entry.releaseYear,
            entry.kind,
            model.genres,
            model.diaryLogsTotalCount,
        ) {
            buildGenericHeroMetaLine(
                entry = entry,
                genres = model.genres,
                diaryCount = model.diaryLogsTotalCount,
            )
        }
    Text(
        text = entry.kind.displayLabel.uppercase(),
        color = colors.textMuted,
        fontFamily = FontFamily.Monospace,
        fontSize = 10.sp,
        letterSpacing = 0.8.sp,
    )
    CatalogHeroTitle(
        title = deArrow.displayTitle,
        centered = centered,
        onBottomChanged = onHeroTitleBottomChanged,
    )
    GenericCatalogHeroCreatorsText(
        creators = entry.creators,
        centered = centered,
        onOpenArtist = onOpenArtist,
    )
    if (metaSubLine.isNotBlank()) {
        Text(
            text = metaSubLine,
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            textAlign = if (centered) TextAlign.Center else TextAlign.Start,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun GenericCatalogHeroCreatorsText(
    creators: List<String>,
    centered: Boolean,
    onOpenArtist: (() -> Unit)?,
) {
    if (creators.isEmpty()) return
    val cleanCreators = remember(creators) { formatCatalogCreatorsLabel(creators) }
    if (cleanCreators.isNotBlank()) {
        CatalogHeroArtistLine(
            artistName = cleanCreators,
            centered = centered,
            onOpenArtist = onOpenArtist,
        )
    }
}

private fun buildGenericHeroMetaLine(
    entry: CatalogEntryItem,
    genres: List<String>,
    diaryCount: Int,
): String {
    val formattedPubDate =
        entry.publishedAt?.let {
            parseIsoInstant(it)?.let { inst ->
                DIARY_FULL_DATE_FMT.format(inst.atZone(ZoneOffset.UTC))
            }
        }
    val parts = buildList {
        when {
            !formattedPubDate.isNullOrBlank() -> add(formattedPubDate)
            entry.releaseYear != null && entry.releaseYear > 0 -> add(entry.releaseYear.toString())
        }
        genres
            .take(MAX_GENERIC_GENRES)
            .takeIf { it.isNotEmpty() }
            ?.let { add(it.joinToString(", ")) }
        formatLoggedCountLabel(entry.kind, diaryCount)?.let(::add)
    }
    return parts.joinToString(" · ")
}

private val POSTER_PORTRAIT_WIDTH = 152.dp
private val POSTER_WIDE_WIDTH = 132.dp
private val POSTER_SHADOW_ELEVATION = 6.dp
private val LANDSCAPE_WIDE_WIDTH = 224.dp
private val LANDSCAPE_PORTRAIT_MAX_WIDTH = 320.dp
private val LANDSCAPE_PLAY_BADGE_SIZE = 42.dp
private val LANDSCAPE_PLAY_ICON_SIZE = 18.dp
private val LANDSCAPE_PLAY_BADGE_INSET = 10.dp
private val SONG_WIDE_COVER_SIZE = 180.dp
private val SONG_MIN_COVER_SIZE = 184.dp
private val SONG_MAX_COVER_SIZE = 220.dp
private const val SONG_PORTRAIT_WIDTH_FRACTION = 0.58f
private val GENERIC_PORTRAIT_COVER_SIZE = 156.dp
private val GENERIC_WIDE_COVER_SIZE = 140.dp
private val GENERIC_FALLBACK_COVER_SIZE = 88.dp
private const val MAX_GENERIC_GENRES = 3
