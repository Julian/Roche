@file:Suppress("MagicNumber")

package com.grayvines.roche.ui.catalog

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.CollectionGeneratorState
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.components.CatalogCoverThumbnail
import com.grayvines.roche.ui.components.DeArrowUiResult
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheInlineActionCue
import com.grayvines.roche.ui.components.RocheSectionHeader
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.SkipDrawIcon
import com.grayvines.roche.ui.components.WikipediaIcon
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.components.rememberHighResImagePainter
import com.grayvines.roche.ui.shell.DrawNoteDialogMode
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

private const val VIEW_DETAILS_LABEL = "View details"

internal fun CollectionDrawSnapshot.isResolvingMusic(resolvingMusicEntryId: String?): Boolean =
    resolvingMusicEntryId != null && resolvingMusicEntryId == musicResolveKey()

private fun resolveDrawDetailAction(
    draw: CollectionDrawSnapshot,
    subscribedFeedIds: Set<String>,
    onAction: (MainAction) -> Unit,
): (() -> Unit)? =
    when {
        draw.kind == EntryKind.PODCAST && draw.entryId in subscribedFeedIds -> {
            { onAction(MainAction.FilterByFeed(draw.entryId)) }
        }
        draw.entryId.isNotBlank() -> {
            { onAction(MainAction.OpenCatalogDetailSheet(draw.entryId)) }
        }
        else -> null
    }

@Composable
internal fun HomeCollectionDrawWidget(
    generator: CollectionGeneratorState,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    modifier: Modifier = Modifier,
    resolvingMusicEntryId: String? = null,
    isCompactColumn: Boolean = false,
    subscribedFeedIds: Set<String> = emptySet(),
) {
    val draw = generator.currentDraw
    val openCollectionList = { onAction(MainAction.OpenCatalogCollection(generator.collectionId)) }
    Column(
        modifier = modifier.fillMaxWidth().testTag("home_widget_collection_draw"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        RocheSectionHeader(
            label = generator.collectionTitle,
            actionLabel = "List →",
            actionTestTag = "collection_draw_header_open_list_btn",
            onActionClick = openCollectionList,
        )
        RocheSurfaceCard {
            if (draw != null) {
                CollectionDrawCardBody(
                    generator = generator,
                    draw = draw,
                    isResolvingMusic = draw.isResolvingMusic(resolvingMusicEntryId),
                    isCompactColumn = isCompactColumn,
                    subscribedFeedIds = subscribedFeedIds,
                    onAction = onAction,
                    onOpenExternalUrl = onOpenExternalUrl,
                    onOpenCollectionDraw = onOpenCollectionDraw,
                )
            } else {
                CollectionDrawPlaceholderBody(
                    collectionTitle = generator.collectionTitle,
                    completedCount = generator.completedCount,
                    totalCount = generator.totalCount,
                    onOpenList = openCollectionList,
                )
            }
        }
    }
}

@Composable
private fun CollectionDrawCardBody(
    generator: CollectionGeneratorState,
    draw: CollectionDrawSnapshot,
    isResolvingMusic: Boolean,
    isCompactColumn: Boolean,
    subscribedFeedIds: Set<String>,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
) {
    val colors = LocalRocheColors.current
    val openDrawDetail =
        resolveDrawDetailAction(draw, subscribedFeedIds, onAction) ?: { onOpenCollectionDraw(draw) }
    Column(
        modifier = Modifier.fillMaxWidth().padding(bottom = if (isCompactColumn) 8.dp else 11.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        CollectionDrawUpperBody(
            draw = draw,
            isResolvingMusic = isResolvingMusic,
            isCompactColumn = isCompactColumn,
            onOpenCover = { onOpenCollectionDraw(draw) },
            onOpenDetail = openDrawDetail,
            onSkip = {
                onAction(
                    MainAction.OpenDrawNoteDialog(
                        generator.collectionId,
                        DrawNoteDialogMode.ABANDON,
                    )
                )
            },
            onOpenExternalUrl = onOpenExternalUrl,
        )
        HorizontalDivider(
            color = colors.border,
            thickness = 1.dp,
            modifier =
                Modifier.padding(
                    horizontal = if (isCompactColumn) 10.dp else 12.dp,
                    vertical = if (isCompactColumn) 0.dp else 2.dp,
                ),
        )
        CollectionDrawFooterRow(
            generator = generator,
            draw = draw,
            isCompactColumn = isCompactColumn,
            onRank = {
                onAction(
                    MainAction.OpenDrawNoteDialog(
                        generator.collectionId,
                        DrawNoteDialogMode.FINISH_AND_RANK,
                    )
                )
            },
        )
    }
}

@Composable
private fun CollectionDrawUpperBody(
    draw: CollectionDrawSnapshot,
    isResolvingMusic: Boolean,
    isCompactColumn: Boolean,
    onOpenCover: () -> Unit,
    onOpenDetail: () -> Unit,
    onSkip: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val deArrow = rememberDeArrowUi(draw.url, draw.title, draw.imageUrl ?: draw.thumbnailUrl)
    if (isCompactColumn) {
        CollectionDrawCompactHeader(
            draw = draw,
            deArrow = deArrow,
            isResolvingMusic = isResolvingMusic,
            onOpenCover = onOpenCover,
            onSkip = onSkip,
            onOpenExternalUrl = onOpenExternalUrl,
        )
        CollectionDrawCompactMeta(draw = draw, deArrow = deArrow, onOpenDetail = onOpenDetail)
    } else {
        CollectionDrawTitleRow(
            draw = draw,
            deArrow = deArrow,
            onOpenDetail = onOpenDetail,
            onSkip = onSkip,
        )
        CollectionDrawMediaRow(
            draw = draw,
            deArrow = deArrow,
            isResolvingMusic = isResolvingMusic,
            onOpenCover = onOpenCover,
            onOpenDetail = onOpenDetail,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
}

@Composable
private fun CollectionDrawCompactHeader(
    draw: CollectionDrawSnapshot,
    deArrow: DeArrowUiResult,
    isResolvingMusic: Boolean,
    onOpenCover: () -> Unit,
    onSkip: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 2.dp, top = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) {
        CollectionDrawCompactCover(
            draw = draw,
            deArrow = deArrow,
            isResolvingMusic = isResolvingMusic,
            coverSize = 84.dp,
            onClick = onOpenCover,
        )
        Column(horizontalAlignment = Alignment.End) {
            CollectionDrawSkipButton(title = deArrow.displayTitle, onClick = onSkip)
            val wikiUrl = draw.wikipediaUrl
            if (!wikiUrl.isNullOrBlank()) {
                CollectionDrawWikiIconButton(
                    title = deArrow.displayTitle,
                    onClick = { onOpenExternalUrl(wikiUrl) },
                )
            }
        }
    }
}

@Composable
private fun CollectionDrawCompactMeta(
    draw: CollectionDrawSnapshot,
    deArrow: DeArrowUiResult,
    onOpenDetail: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val titleText =
        rememberDrawTitleText(
            title = deArrow.displayTitle,
            releaseDate = draw.releaseDate,
            titleFontSize = 15.sp,
        )
    val genreText = remember(draw.tags) { buildCollectionDrawGenresLine(draw) }
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClick = onOpenDetail)
                .padding(horizontal = 10.dp, vertical = 2.dp)
                .testTag("collection_draw_meta"),
        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
    ) {
        Text(
            text = titleText,
            lineHeight = 19.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        val cleanCreator = remember(draw.creator) { stripInlineMathDelimiters(draw.creator) }
        if (cleanCreator.isNotBlank()) {
            Text(
                text = cleanCreator,
                color = colors.textSecondary,
                fontSize = 12.5.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (genreText.isNotBlank()) {
            Text(
                text = genreText,
                color = colors.textMuted,
                fontSize = 11.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun CollectionDrawSkipButton(
    title: String,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val cleanTitle = remember(title) { stripInlineMathDelimiters(title) }
    RocheIconActionButton(
        contentDescription = "Skip $cleanTitle",
        outlined = false,
        onClick = onClick,
        modifier = Modifier.testTag("collection_draw_skip_btn"),
    ) {
        SkipDrawIcon(tint = colors.textMuted, size = 15.dp)
    }
}

@Composable
private fun rememberDrawTitleText(
    title: String,
    releaseDate: String,
    titleFontSize: TextUnit,
): AnnotatedString {
    val colors = LocalRocheColors.current
    val headlineFamily = currentHeadlineFontFamily()
    val formattedYear = formatDrawReleaseYear(releaseDate)
    return remember(title, formattedYear, titleFontSize, colors, headlineFamily) {
        buildAnnotatedString {
            withStyle(
                SpanStyle(
                    color = colors.textPrimary,
                    fontFamily = headlineFamily,
                    fontSize = titleFontSize,
                    fontWeight = FontWeight.Medium,
                )
            ) {
                append(formatInlineMathAnnotated(title))
            }
            if (formattedYear != null) {
                append("  ")
                withStyle(
                    SpanStyle(
                        color = colors.textMuted,
                        fontFamily = FontFamily.SansSerif,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Normal,
                    )
                ) {
                    append(formattedYear)
                }
            }
        }
    }
}

@Composable
private fun CollectionDrawTitleRow(
    draw: CollectionDrawSnapshot,
    deArrow: DeArrowUiResult,
    onOpenDetail: () -> Unit,
    onSkip: () -> Unit,
) {
    val titleText =
        rememberDrawTitleText(
            title = deArrow.displayTitle,
            releaseDate = draw.releaseDate,
            titleFontSize = 16.5.sp,
        )

    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, top = 4.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            contentAlignment = Alignment.CenterStart,
            modifier =
                Modifier.weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(RocheShapes.Small)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = VIEW_DETAILS_LABEL,
                        onClick = onOpenDetail,
                    )
                    .padding(vertical = 4.dp)
                    .testTag("collection_draw_meta"),
        ) {
            Text(
                text = titleText,
                lineHeight = 21.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        CollectionDrawSkipButton(title = deArrow.displayTitle, onClick = onSkip)
    }
}

@Composable
private fun CollectionDrawMediaRow(
    draw: CollectionDrawSnapshot,
    deArrow: DeArrowUiResult,
    isResolvingMusic: Boolean,
    onOpenCover: () -> Unit,
    onOpenDetail: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val genreText = remember(draw.tags) { buildCollectionDrawGenresLine(draw) }
    val cleanCreator = remember(draw.creator) { stripInlineMathDelimiters(draw.creator) }
    val wikiUrl = draw.wikipediaUrl?.takeIf { it.isNotBlank() }

    Row(
        modifier =
            Modifier.fillMaxWidth()
                .padding(start = 12.dp, end = if (wikiUrl != null) 2.dp else 12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        CollectionDrawCompactCover(
            draw = draw,
            deArrow = deArrow,
            isResolvingMusic = isResolvingMusic,
            onClick = onOpenCover,
        )
        CollectionDrawMediaMetaColumn(
            cleanCreator = cleanCreator,
            genreText = genreText,
            bottomPadding = if (wikiUrl != null) 10.dp else 2.dp,
            onOpenDetail = onOpenDetail,
            modifier =
                Modifier.weight(1f)
                    .padding(start = 11.dp, end = if (wikiUrl != null) 2.dp else 0.dp),
        )
        if (wikiUrl != null) {
            CollectionDrawWikiIconButton(
                title = deArrow.displayTitle,
                onClick = { onOpenExternalUrl(wikiUrl) },
                modifier = Modifier.align(Alignment.Bottom),
            )
        }
    }
}

@Composable
private fun CollectionDrawMediaMetaColumn(
    cleanCreator: String,
    genreText: String,
    bottomPadding: Dp,
    onOpenDetail: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val hasMeta = cleanCreator.isNotBlank() || genreText.isNotBlank()
    val clickMod =
        if (hasMeta) {
            Modifier.clip(RocheShapes.Small)
                .clickable(
                    role = Role.Button,
                    onClickLabel = VIEW_DETAILS_LABEL,
                    onClick = onOpenDetail,
                )
        } else {
            Modifier
        }
    Column(
        modifier =
            modifier
                .heightIn(min = 74.dp)
                .then(clickMod)
                .padding(top = 2.dp, bottom = bottomPadding)
                .testTag("collection_draw_media_meta"),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        if (cleanCreator.isNotBlank()) {
            Text(
                text = cleanCreator,
                color = colors.textSecondary,
                fontSize = 13.sp,
                lineHeight = 17.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().padding(top = 1.dp),
            )
        } else {
            Spacer(modifier = Modifier.height(1.dp))
        }
        if (genreText.isNotBlank()) {
            Text(
                text = genreText,
                color = colors.textMuted,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun CollectionDrawWikiIconButton(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Control
    val cleanTitle = remember(title) { stripInlineMathDelimiters(title) }
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .clip(shape)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    contentDescription = "Open Wikipedia for $cleanTitle"
                }
                .testTag("collection_draw_wiki_btn"),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.size(width = 30.dp, height = 28.dp)
                    .clip(shape)
                    .border(1.dp, colors.border, shape)
                    .clearAndSetSemantics {},
        ) {
            WikipediaIcon(tint = colors.textSecondary, size = 14.dp)
        }
    }
}

@Composable
private fun CollectionDrawFooterRow(
    generator: CollectionGeneratorState,
    draw: CollectionDrawSnapshot,
    isCompactColumn: Boolean,
    onRank: () -> Unit,
) {
    val totalCount = generator.totalCount.coerceAtLeast(draw.totalCount)
    val completedCount =
        if (generator.completedCount > 0) {
            generator.completedCount
        } else {
            (draw.drawNumber - 1).coerceAtLeast(0)
        }
    val progressFraction =
        if (totalCount > 0) {
            (completedCount.toFloat() / totalCount.toFloat()).coerceIn(0.02f, 1f)
        } else {
            0.05f
        }
    val progressLabel = formatDrawProgressLabel(draw.drawNumber, completedCount, totalCount)

    if (isCompactColumn) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CollectionDrawProgressMeter(
                leadingLabel = null,
                progressLabel = progressLabel,
                progressFraction = progressFraction,
                modifier = Modifier.fillMaxWidth(),
            )
            CompactRankButton(
                onClick = onRank,
                modifier = Modifier.testTag("collection_draw_rank_btn"),
            )
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CompactRankButton(
                onClick = onRank,
                modifier = Modifier.testTag("collection_draw_rank_btn"),
            )
            CollectionDrawProgressMeter(
                leadingLabel = "Collection Draw",
                progressLabel = progressLabel,
                progressFraction = progressFraction,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun CollectionDrawProgressMeter(
    leadingLabel: String?,
    progressLabel: String,
    progressFraction: Float,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val barShape = CircleShape
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement =
                if (leadingLabel != null) Arrangement.SpaceBetween else Arrangement.Start,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (leadingLabel != null) {
                Text(
                    text = leadingLabel,
                    color = colors.textMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false).padding(end = 6.dp),
                )
            }
            Text(
                text = progressLabel,
                color = colors.textMuted,
                fontSize = 11.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            modifier = Modifier.fillMaxWidth().height(4.dp).clip(barShape).background(colors.border)
        ) {
            Box(
                modifier =
                    Modifier.fillMaxWidth(progressFraction)
                        .height(4.dp)
                        .clip(barShape)
                        .background(colors.accentBlue)
            )
        }
    }
}

private fun formatDrawProgressLabel(drawNumber: Int, completedCount: Int, totalCount: Int): String =
    when {
        totalCount > 0 && drawNumber > 0 -> "#$drawNumber / ${formatIntegerCount(totalCount)}"
        totalCount > 0 ->
            "${formatIntegerCount(completedCount)} / ${formatIntegerCount(totalCount)}"
        else -> "#$drawNumber"
    }

@Composable
private fun CompactRankButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Control
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .minimumInteractiveComponentSize()
                .clip(shape)
                .clickable(onClick = onClick)
                .semantics { role = Role.Button },
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.heightIn(min = 32.dp)
                    .clip(shape)
                    .background(colors.accentBlueFilled)
                    .padding(horizontal = 13.dp, vertical = 6.dp),
        ) {
            Text(
                text = "Finish & Rank",
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun CollectionDrawCompactCover(
    draw: CollectionDrawSnapshot,
    deArrow: DeArrowUiResult,
    isResolvingMusic: Boolean,
    onClick: () -> Unit,
    coverSize: Dp = 74.dp,
) {
    val cleanTitle =
        remember(deArrow.displayTitle) { stripInlineMathDelimiters(deArrow.displayTitle) }
    val cleanCreator = remember(draw.creator) { stripInlineMathDelimiters(draw.creator) }
    val desc =
        (if (cleanCreator.isNotBlank()) "$cleanTitle by $cleanCreator" else cleanTitle).ifBlank {
            "Open draw"
        }
    val openLabel = if (draw.isMusicKind) "Play" else "Open"
    CollectionDrawCoverArtwork(
        draw = draw,
        deArrow = deArrow,
        isResolvingMusic = isResolvingMusic,
        coverSize = coverSize,
        modifier =
            Modifier.clip(RocheShapes.Small)
                .clickable(
                    enabled = !isResolvingMusic,
                    role = Role.Button,
                    onClickLabel = openLabel,
                    onClick = onClick,
                )
                .semantics {
                    contentDescription = desc
                    if (isResolvingMusic) {
                        stateDescription = "Opening music app"
                    }
                }
                .testTag("collection_draw_cover"),
    )
}

@Composable
private fun CollectionDrawCoverArtwork(
    draw: CollectionDrawSnapshot,
    deArrow: DeArrowUiResult,
    isResolvingMusic: Boolean,
    coverSize: Dp,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Small
    if (draw.isMusicKind) {
        val painter =
            rememberHighResImagePainter(
                primaryKey = deArrow.primaryThumbnailUrl,
                fallbackKey = deArrow.fallbackThumbnailUrl ?: draw.imageUrl,
                secondaryFallbackKey = draw.thumbnailUrl,
                filterQuality = FilterQuality.Medium,
            )
        Box(
            modifier =
                modifier
                    .size(coverSize)
                    .clip(shape)
                    .background(colors.surfaceElevated)
                    .border(1.dp, colors.border, shape)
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
            CollectionDrawCoverStatusOverlay(
                isResolvingMusic = isResolvingMusic,
                modifier = Modifier.align(Alignment.BottomEnd),
            )
        }
    } else {
        CatalogCoverThumbnail(
            thumbnailUrl = deArrow.primaryThumbnailUrl ?: draw.imageUrl ?: draw.thumbnailUrl,
            fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl ?: draw.thumbnailUrl,
            preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
            kind = draw.kind,
            size = coverSize,
            modifier = modifier,
        )
    }
}

@Composable
private fun CollectionDrawCoverStatusOverlay(
    isResolvingMusic: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    if (isResolvingMusic) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.fillMaxSize()
                    .background(Color(0x99141413))
                    .testTag("collection_draw_resolving_spinner"),
        ) {
            CircularProgressIndicator(
                color = colors.accentVerdigris,
                strokeWidth = 2.dp,
                modifier = Modifier.size(22.dp),
            )
        }
    } else {
        AlbumCoverPlayBadge(
            accentColor = colors.accentVerdigris,
            modifier = modifier.padding(4.dp),
        )
    }
}

@Composable
private fun AlbumCoverPlayBadge(
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(Color(0xDC141413))
                .border(width = 1.dp, color = accentColor.copy(alpha = 0.85f), shape = CircleShape),
    ) {
        Canvas(modifier = Modifier.size(9.dp)) {
            val w = size.width
            val h = size.height
            val tri =
                Path().apply {
                    moveTo(w * 0.24f, h * 0.14f)
                    lineTo(w * 0.88f, h * 0.50f)
                    lineTo(w * 0.24f, h * 0.86f)
                    close()
                }
            drawPath(path = tri, color = accentColor)
        }
    }
}

internal fun DrawScope.drawVinylSleeveArtwork(colors: RocheColors) {
    val center = Offset(size.width * 0.5f, size.height * 0.5f)
    val outerRadius = size.minDimension * 0.40f

    drawRect(color = if (colors.isDark) Color(0xFF1E1D1B) else Color(0xFFDCD6CE))
    drawCircle(color = Color(0xFF141413), radius = outerRadius, center = center)
    drawCircle(
        color = Color(0xFF2E2C29),
        radius = outerRadius,
        center = center,
        style = Stroke(width = 2f),
    )
    listOf(0.84f, 0.66f, 0.48f).forEach { ringFrac ->
        drawCircle(
            color = Color(0xFF292825),
            radius = outerRadius * ringFrac,
            center = center,
            style = Stroke(width = 1.2f),
        )
    }
    val sheenDiameter = outerRadius * 1.64f
    drawArc(
        color = Color(0x24E4DFDA),
        startAngle = 212f,
        sweepAngle = 42f,
        useCenter = false,
        topLeft = Offset(center.x - sheenDiameter * 0.5f, center.y - sheenDiameter * 0.5f),
        size = Size(sheenDiameter, sheenDiameter),
        style = Stroke(width = outerRadius * 0.14f, cap = StrokeCap.Round),
    )
    drawCircle(color = colors.accentEcru, radius = outerRadius * 0.30f, center = center)
    drawCircle(color = colors.accentVerdigris, radius = outerRadius * 0.12f, center = center)
    drawCircle(color = Color(0xFF141413), radius = outerRadius * 0.05f, center = center)
}

@Composable
private fun CollectionDrawPlaceholderBody(
    collectionTitle: String,
    completedCount: Int,
    totalCount: Int,
    onOpenList: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val cleanCollectionTitle =
        remember(collectionTitle) { stripInlineMathDelimiters(collectionTitle) }
    val statusText =
        if (totalCount > 0 && completedCount >= totalCount) {
            "All $totalCount entries in $cleanCollectionTitle completed."
        } else {
            "Add unconsumed entries to $cleanCollectionTitle to draw your next item."
        }
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 56.dp)
                .clickable(role = Role.Button, onClickLabel = "View list", onClick = onOpenList)
                .padding(12.dp)
                .testTag("collection_draw_view_list_btn"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = statusText,
            color = colors.textSecondary,
            fontSize = 12.5.sp,
            lineHeight = 17.sp,
        )
        RocheInlineActionCue(label = "View List →", clearSemantics = true)
    }
}

private fun buildCollectionDrawGenresLine(draw: CollectionDrawSnapshot): String =
    draw.tags.take(3).joinToString(", ")

internal fun formatDrawReleaseYear(releaseDate: String): String? {
    val rawDate = releaseDate.trim()
    if (rawDate.isEmpty()) return null
    val isIsoYearPrefix =
        rawDate.length >= 4 &&
            rawDate.take(4).all(Char::isDigit) &&
            (rawDate.length == 4 || rawDate[4] == '-' || rawDate[4] == '/')
    return if (isIsoYearPrefix) rawDate.take(4) else rawDate
}

internal fun formatActiveDrawSubtitle(creator: String, releaseDate: String): String {
    val cleanCreator = stripInlineMathDelimiters(creator).trim()
    val year = formatDrawReleaseYear(releaseDate)
    return listOfNotNull(cleanCreator.takeIf { it.isNotEmpty() }, year).joinToString(" · ")
}

private fun hasDirectDrawLaunchTarget(
    draw: CollectionDrawSnapshot,
    readableIds: Set<String>,
    subscribedFeedIds: Set<String>,
): Boolean =
    draw.isMusicKind ||
        !draw.primaryExternalUrl.isNullOrBlank() ||
        draw.entryId in readableIds ||
        draw.kind == EntryKind.PODCAST && draw.entryId in subscribedFeedIds

@Composable
internal fun ActiveCollectionDrawListCard(
    draw: CollectionDrawSnapshot,
    onAction: (MainAction) -> Unit,
    onOpen: () -> Unit,
    isResolvingMusic: Boolean = false,
    readableIds: Set<String> = emptySet(),
    subscribedFeedIds: Set<String> = emptySet(),
) {
    val deArrow = rememberDeArrowUi(draw.url, draw.title, draw.imageUrl ?: draw.thumbnailUrl)
    val openDetail = resolveDrawDetailAction(draw, subscribedFeedIds, onAction)
    val isSubscribedPodcast = draw.kind == EntryKind.PODCAST && draw.entryId in subscribedFeedIds
    val canDirectLaunch = hasDirectDrawLaunchTarget(draw, readableIds, subscribedFeedIds)
    val effectiveOpen = if (canDirectLaunch || openDetail == null) onOpen else openDetail
    RocheSurfaceCard {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .height(IntrinsicSize.Min)
                    .testTag("companion_active_draw_card"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ActiveDrawOpenContent(
                draw = draw,
                deArrow = deArrow,
                isResolvingMusic = isResolvingMusic,
                onOpen = effectiveOpen,
                onLongPressDetail = openDetail.takeIf { canDirectLaunch && !isSubscribedPodcast },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            ActiveDrawTrailingControls(
                draw = draw,
                displayTitle = deArrow.displayTitle,
                onAction = onAction,
                modifier = Modifier.fillMaxHeight(),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
private fun Modifier.activeDrawOpenClick(
    isMusicKind: Boolean,
    isResolvingMusic: Boolean,
    onOpen: () -> Unit,
    onLongPressDetail: (() -> Unit)?,
): Modifier {
    val openLabel = if (isMusicKind) "Play" else "Open"
    val clickModifier =
        if (onLongPressDetail != null) {
            combinedClickable(
                enabled = !isResolvingMusic,
                role = Role.Button,
                onClickLabel = openLabel,
                onClick = onOpen,
                onLongClickLabel = VIEW_DETAILS_LABEL,
                onLongClick = onLongPressDetail,
            )
        } else {
            clickable(
                enabled = !isResolvingMusic,
                role = Role.Button,
                onClickLabel = openLabel,
                onClick = onOpen,
            )
        }
    return if (isResolvingMusic) {
        clickModifier.semantics { stateDescription = "Opening music app" }
    } else {
        clickModifier
    }
}

@Composable
private fun ActiveDrawOpenContent(
    draw: CollectionDrawSnapshot,
    deArrow: DeArrowUiResult,
    isResolvingMusic: Boolean,
    onOpen: () -> Unit,
    onLongPressDetail: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    Column(
        modifier =
            modifier
                .heightIn(min = 96.dp)
                .activeDrawOpenClick(
                    isMusicKind = draw.isMusicKind,
                    isResolvingMusic = isResolvingMusic,
                    onOpen = onOpen,
                    onLongPressDetail = onLongPressDetail,
                )
                .padding(start = 12.dp, top = 10.dp, bottom = 10.dp, end = 6.dp)
                .testTag("companion_draw_open_area"),
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
    ) {
        Text(
            text = "TODAY'S DRAW · #${draw.drawNumber} / ${formatIntegerCount(draw.totalCount)}",
            color = colors.accentVerdigris,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            letterSpacing = 0.6.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CollectionDrawCoverArtwork(
                draw = draw,
                deArrow = deArrow,
                isResolvingMusic = isResolvingMusic,
                coverSize = 52.dp,
            )
            ActiveDrawTitleMetaColumn(
                title = deArrow.displayTitle,
                creator = draw.creator,
                releaseDate = draw.releaseDate,
                modifier = Modifier.weight(1f),
            )
            if (!draw.isMusicKind) {
                Text(
                    text = "›",
                    color = colors.textMuted,
                    fontSize = 18.sp,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
        }
    }
}

@Composable
private fun ActiveDrawTitleMetaColumn(
    title: String,
    creator: String,
    releaseDate: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val headlineFamily = currentHeadlineFontFamily()
    val formattedTitle = remember(title) { formatInlineMathAnnotated(title) }
    val subtitle = remember(creator, releaseDate) { formatActiveDrawSubtitle(creator, releaseDate) }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = formattedTitle,
            color = colors.textPrimary,
            fontFamily = headlineFamily,
            fontSize = 15.sp,
            lineHeight = 19.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                color = colors.textSecondary,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ActiveDrawTrailingControls(
    draw: CollectionDrawSnapshot,
    displayTitle: String,
    onAction: (MainAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val cleanTitle = remember(displayTitle) { stripInlineMathDelimiters(displayTitle) }
    val skipDesc = if (cleanTitle.isNotBlank()) "Skip $cleanTitle" else "Skip draw"
    Column(
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.SpaceBetween,
        modifier = modifier.padding(top = 2.dp, bottom = 6.dp, end = 8.dp),
    ) {
        RocheIconActionButton(
            contentDescription = skipDesc,
            outlined = false,
            onClick = {
                onAction(
                    MainAction.OpenDrawNoteDialog(draw.collectionId, DrawNoteDialogMode.ABANDON)
                )
            },
            modifier = Modifier.testTag("companion_draw_abandon_btn"),
        ) {
            SkipDrawIcon(tint = colors.textMuted, size = 15.dp)
        }
        HeaderActionButton(
            label = "Rank",
            style = RocheButtonStyle.PRIMARY,
            onClick = {
                onAction(
                    MainAction.OpenDrawNoteDialog(
                        draw.collectionId,
                        DrawNoteDialogMode.FINISH_AND_RANK,
                    )
                )
            },
            horizontalPadding = 12.dp,
            modifier = Modifier.testTag("companion_draw_finish_btn"),
        )
    }
}
