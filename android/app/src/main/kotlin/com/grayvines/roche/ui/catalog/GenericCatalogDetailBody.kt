package com.grayvines.roche.ui.catalog

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.MusicTrackLaunchRequest
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.components.CatalogCoverThumbnail
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import java.time.ZoneOffset

@Suppress("LongParameterList")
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
        buildSongPlayCallback(entry) { track -> onAction(MainAction.PlayMusicTrack(track)) }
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

@Suppress("LongParameterList")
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
            model.appearances,
            model.wikiUrl,
            entry.url,
            openList,
            onOpenExternalUrl,
        )
    }
    val diarySection: @Composable () -> Unit = {
        CatalogDiarySection(
            entry = entry,
            logs = model.diaryLogs,
            totalCount = model.diaryLogsTotalCount,
            hasMore = model.hasMoreDiaryLogs,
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

private fun buildSongPlayCallback(
    entry: CatalogEntryItem,
    onPlayMusicTrack: (MusicTrackLaunchRequest) -> Unit,
): (() -> Unit)? {
    if (entry.kind != EntryKind.SONG) return null
    val spotifyId =
        entry.identifiers.firstOrNull { it.scheme.equals("spotify", ignoreCase = true) }?.value
    return {
        onPlayMusicTrack(
            MusicTrackLaunchRequest(
                trackTitle = entry.title,
                albumTitle = "",
                artist = entry.primaryCreator,
                spotifyUri = spotifyId,
            )
        )
    }
}

@Composable
private fun GenericCatalogDetailHero(
    model: CatalogDetailModel,
    onAction: (MainAction) -> Unit,
    onPlaySong: (() -> Unit)? = null,
) {
    val entry = model.entry
    val genresLine = remember(model.genres) { model.genres.take(3).joinToString(" · ") }
    val formattedPubDate =
        remember(entry.publishedAt) {
            entry.publishedAt?.let {
                parseIsoInstant(it)?.let { inst ->
                    DIARY_FULL_DATE_FMT.format(inst.atZone(ZoneOffset.UTC))
                }
            }
        }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onPlaySong != null) {
            AlbumHeroCoverButton(entry = entry, onClick = onPlaySong)
        } else {
            CatalogCoverThumbnail(
                thumbnailUrl = entry.thumbnailUrl,
                kind = entry.kind,
                size = 72.dp,
            )
        }
        GenericCatalogHeroMetaColumn(
            entry = entry,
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
}

@Composable
private fun GenericCatalogHeroMetaColumn(
    entry: CatalogEntryItem,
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
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = entry.kind.displayLabel.uppercase(),
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            letterSpacing = 0.8.sp,
        )
        HeroTitleWithYear(
            title = entry.title,
            releaseYear = if (formattedPubDate == null) entry.releaseYear else null,
            onClick = onPlaySong,
            testTag = onPlaySong?.let { "catalog_detail_play_title" },
        )
        if (entry.creators.isNotEmpty()) {
            Text(
                text = entry.creators.joinToString(", "),
                color = colors.textSecondary,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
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
