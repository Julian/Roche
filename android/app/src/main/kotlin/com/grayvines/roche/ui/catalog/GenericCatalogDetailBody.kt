package com.grayvines.roche.ui.catalog

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.toMusicTrackLaunchRequest
import com.grayvines.roche.model.CoverAspectBucket
import com.grayvines.roche.model.aspectBucketForKind
import com.grayvines.roche.ui.components.CatalogCoverThumbnail
import com.grayvines.roche.ui.components.CoverArtworkFrame
import com.grayvines.roche.ui.components.DeArrowToggleButton
import com.grayvines.roche.ui.components.DeArrowUiResult
import com.grayvines.roche.ui.components.GridMonogramArtworkFallback
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.components.rememberGridCoverState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import java.time.ZoneOffset

@Composable
internal fun GenericCatalogDetailBody(
    model: CatalogDetailModel,
    isWide: Boolean,
    refreshState: CatalogMetaRefreshState,
    onAction: (MainAction) -> Unit,
    onEditDiaryLog: (DiaryEntryItem) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val entry = model.entry
    val openList: (String) -> Unit = { colId -> onAction(MainAction.OpenCatalogCollection(colId)) }
    val onPlaySong =
        entry.toMusicTrackLaunchRequest()?.let { track ->
            { onAction(MainAction.PlayMusicTrack(track)) }
        }
    GenericCatalogDetailHero(model = model, onAction = onAction, onPlaySong = onPlaySong)
    CatalogDetailActionStrip(model, refreshState, onAction)
    if (!entry.summary.isNullOrBlank()) {
        RocheSurfaceCard {
            Text(
                text = remember(entry.summary) { formatInlineMathAnnotated(entry.summary) },
                color = colors.textSecondary,
                fontSize = 13.sp,
                lineHeight = 19.sp,
                modifier = Modifier.padding(14.dp),
            )
        }
    }
    GenericCatalogDetailSections(
        model = model,
        isWide = isWide,
        openList = openList,
        onAction = onAction,
        onEditDiaryLog = onEditDiaryLog,
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

@Composable
private fun GenericCatalogDetailSections(
    model: CatalogDetailModel,
    isWide: Boolean,
    openList: (String) -> Unit,
    onAction: (MainAction) -> Unit,
    onEditDiaryLog: (DiaryEntryItem) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val entry = model.entry
    val listsSection: @Composable () -> Unit = {
        CatalogListsSection(
            appearances = model.appearances,
            wikiUrl = model.wikiUrl,
            externalUrl = entry.url,
            onOpenList = openList,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
    val diarySection: @Composable () -> Unit = {
        CatalogDiarySection(
            entry = entry,
            logs = model.diaryLogs,
            totalCount = model.diaryLogsTotalCount,
            isLoading = model.isLoadingDiaryLogs,
            onAction = onAction,
            onEditDiaryLog = onEditDiaryLog,
        )
    }
    if (isWide) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(18.dp),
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

@Composable
private fun GenericCatalogDetailHero(
    model: CatalogDetailModel,
    onAction: (MainAction) -> Unit,
    onPlaySong: (() -> Unit)? = null,
) {
    val entry = model.entry
    val deArrow =
        rememberDeArrowUi(
            url = entry.url,
            originalTitle = entry.title,
            originalThumbnailUrl = entry.thumbnailUrl,
        )
    val genresLine = remember(model.genres) { model.genres.take(3).joinToString(" · ") }
    val formattedPubDate =
        remember(entry.publishedAt) {
            entry.publishedAt?.let {
                parseIsoInstant(it)?.let { inst ->
                    DIARY_FULL_DATE_FMT.format(inst.atZone(ZoneOffset.UTC))
                }
            }
        }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GenericCatalogHeroCover(entry = entry, deArrow = deArrow, onPlaySong = onPlaySong)
            GenericCatalogHeroMetaColumn(
                entry = entry,
                displayTitle = deArrow.displayTitle,
                genresLine = genresLine,
                formattedPubDate = formattedPubDate,
                onPlaySong = onPlaySong,
                modifier = Modifier.weight(1f),
            )
            HeroCompactRankBadge(
                appearance = model.primaryAppearance,
                onClick = { startFocusedRank(model.primaryAppearance, entry.id, onAction) },
            )
        }
        deArrow.onToggleShowOriginal?.let { toggle ->
            DeArrowToggleButton(
                isShowingOriginal = deArrow.isShowingOriginal,
                onToggle = toggle,
                testTag = "catalog_detail_dearrow_toggle_btn",
            )
        }
    }
}

@Composable
private fun GenericCatalogHeroCover(
    entry: CatalogEntryItem,
    deArrow: DeArrowUiResult,
    onPlaySong: (() -> Unit)?,
) {
    when {
        onPlaySong != null -> {
            AlbumHeroCoverButton(
                entry = entry,
                onClick = onPlaySong,
                primaryThumbnailUrl = deArrow.primaryThumbnailUrl,
                fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
            )
        }
        aspectBucketForKind(entry.kind) == CoverAspectBucket.PORTRAIT -> {
            GenericPortraitHeroCover(entry = entry, deArrow = deArrow)
        }
        else -> {
            CatalogCoverThumbnail(
                thumbnailUrl = deArrow.primaryThumbnailUrl,
                fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
                preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
                kind = entry.kind,
                size = 72.dp,
            )
        }
    }
}

@Composable
private fun GenericPortraitHeroCover(entry: CatalogEntryItem, deArrow: DeArrowUiResult) {
    val painter =
        rememberGridCoverState(
                thumbnailUrl = deArrow.primaryThumbnailUrl,
                fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
                preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
                contentScale = ContentScale.Crop,
            )
            .painter
    CoverArtworkFrame(
        aspectRatio = CoverAspectBucket.PORTRAIT.ratio,
        painter = painter,
        shape = RocheShapes.Card,
        contentScale = ContentScale.Crop,
        modifier = Modifier.width(64.dp).testTag("catalog_detail_portrait_cover"),
        fallbackContent = {
            GridMonogramArtworkFallback(title = deArrow.displayTitle, kind = entry.kind)
        },
    )
}

@Composable
private fun GenericCatalogHeroMetaColumn(
    entry: CatalogEntryItem,
    displayTitle: String,
    genresLine: String,
    formattedPubDate: String?,
    onPlaySong: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val metaSubLine =
        remember(formattedPubDate, genresLine) {
            listOfNotNull(
                    formattedPubDate?.takeIf { it.isNotBlank() },
                    genresLine.takeIf { it.isNotBlank() },
                )
                .joinToString(" · ")
        }
    val playMod =
        if (onPlaySong != null) {
            Modifier.heightIn(min = 48.dp)
                .clip(RocheShapes.Small)
                .clickable(role = Role.Button, onClickLabel = "Play", onClick = onPlaySong)
                .padding(horizontal = 4.dp, vertical = 2.dp)
                .testTag("catalog_detail_play_title")
        } else {
            Modifier
        }
    Column(modifier = modifier.then(playMod), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = entry.kind.displayLabel.uppercase(),
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            letterSpacing = 0.8.sp,
        )
        HeroTitleWithYear(
            title = displayTitle,
            releaseYear = if (formattedPubDate == null) entry.releaseYear else null,
        )
        GenericCatalogHeroCreatorsText(creators = entry.creators)
        if (metaSubLine.isNotBlank()) {
            Text(
                text = metaSubLine,
                color = colors.textMuted,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun GenericCatalogHeroCreatorsText(creators: List<String>) {
    if (creators.isEmpty()) return
    val colors = LocalRocheColors.current
    val cleanCreators =
        remember(creators) {
            creators.map(::stripInlineMathDelimiters).filter { it.isNotEmpty() }.joinToString(", ")
        }
    if (cleanCreators.isNotBlank()) {
        Text(
            text = cleanCreators,
            color = colors.textSecondary,
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
