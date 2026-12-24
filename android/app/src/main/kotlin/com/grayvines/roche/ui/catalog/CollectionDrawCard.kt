@file:Suppress("MagicNumber")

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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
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
                    isResolvingMusic =
                        resolvingMusicEntryId != null &&
                            resolvingMusicEntryId == draw.musicResolveKey(),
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
    val openDrawDetail = {
        when {
            draw.kind == EntryKind.PODCAST && draw.entryId in subscribedFeedIds ->
                onAction(MainAction.FilterByFeed(draw.entryId))
            draw.entryId.isNotBlank() -> onAction(MainAction.OpenCatalogDetailSheet(draw.entryId))
            else -> onOpenCollectionDraw(draw)
        }
    }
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
    return remember(title, releaseDate, titleFontSize, colors, headlineFamily) {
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
            if (releaseDate.isNotBlank()) {
                append("  ")
                withStyle(
                    SpanStyle(
                        color = colors.textMuted,
                        fontFamily = FontFamily.SansSerif,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Normal,
                    )
                ) {
                    append(releaseDate)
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
                    .clickable(role = Role.Button, onClick = onOpenDetail)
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
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val genreText = remember(draw.tags) { buildCollectionDrawGenresLine(draw) }

    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(11.dp),
        verticalAlignment = Alignment.Top,
    ) {
        CollectionDrawCompactCover(
            draw = draw,
            deArrow = deArrow,
            isResolvingMusic = isResolvingMusic,
            onClick = onOpenCover,
        )
        Column(
            modifier = Modifier.weight(1f).heightIn(min = 74.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            val cleanCreator = remember(draw.creator) { stripInlineMathDelimiters(draw.creator) }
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = genreText,
                    color = colors.textMuted,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 6.dp),
                )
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
}

@Composable
private fun CollectionDrawWikiIconButton(
    title: String,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Control
    val cleanTitle = remember(title) { stripInlineMathDelimiters(title) }
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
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
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Small
    val painter =
        rememberHighResImagePainter(
            primaryKey = deArrow.primaryThumbnailUrl,
            fallbackKey = deArrow.fallbackThumbnailUrl ?: draw.imageUrl,
            secondaryFallbackKey = draw.thumbnailUrl,
            filterQuality = FilterQuality.Medium,
        )
    val cleanTitle =
        remember(deArrow.displayTitle) { stripInlineMathDelimiters(deArrow.displayTitle) }
    val cleanCreator = remember(draw.creator) { stripInlineMathDelimiters(draw.creator) }
    val desc =
        (if (cleanCreator.isNotBlank()) "$cleanTitle by $cleanCreator" else cleanTitle).ifBlank {
            "Open draw"
        }

    Box(
        modifier =
            Modifier.size(coverSize)
                .clip(shape)
                .background(colors.surfaceElevated)
                .border(1.dp, colors.border, shape)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    contentDescription = desc
                }
                .testTag("collection_draw_cover")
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
            isMusicKind = draw.isMusicKind,
            modifier = Modifier.align(Alignment.BottomEnd),
        )
    }
}

@Composable
private fun CollectionDrawCoverStatusOverlay(
    isResolvingMusic: Boolean,
    isMusicKind: Boolean,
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
    } else if (isMusicKind) {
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
        modifier = Modifier.fillMaxWidth().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = statusText,
            color = colors.textSecondary,
            fontSize = 12.5.sp,
            lineHeight = 17.sp,
        )
        HeaderActionButton(
            label = "View List",
            style = RocheButtonStyle.PRIMARY,
            onClick = onOpenList,
            modifier = Modifier.testTag("collection_draw_view_list_btn"),
        )
    }
}

private fun buildCollectionDrawGenresLine(draw: CollectionDrawSnapshot): String =
    draw.tags.take(3).joinToString(", ")

@Composable
internal fun ActiveCollectionDrawListCard(
    draw: CollectionDrawSnapshot,
    onAction: (MainAction) -> Unit,
    onOpen: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val headlineFamily = currentHeadlineFontFamily()
    val deArrow = rememberDeArrowUi(draw.url, draw.title, draw.thumbnailUrl ?: draw.imageUrl)
    val yearSuffix = draw.releaseDate.take(4).takeIf { it.length == 4 }?.let { "  $it" }.orEmpty()
    RocheSurfaceCard {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .testTag("companion_active_draw_card"),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ActiveDrawListHeaderRow(draw = draw, onAction = onAction)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CatalogCoverThumbnail(
                    thumbnailUrl = deArrow.primaryThumbnailUrl,
                    fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
                    preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
                    kind = draw.kind,
                    size = 44.dp,
                )
                val formattedDrawTitle =
                    remember(deArrow.displayTitle, yearSuffix) {
                        buildAnnotatedString {
                            append(formatInlineMathAnnotated(deArrow.displayTitle))
                            append(yearSuffix)
                        }
                    }
                val cleanCreator =
                    remember(draw.creator) { stripInlineMathDelimiters(draw.creator) }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = formattedDrawTitle,
                        color = colors.textPrimary,
                        fontFamily = headlineFamily,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (cleanCreator.isNotBlank()) {
                        Text(
                            text = cleanCreator,
                            color = colors.textSecondary,
                            fontSize = 11.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                ActiveDrawCardButtons(draw = draw, onOpen = onOpen, onAction = onAction)
            }
        }
    }
}

@Composable
private fun ActiveDrawCardButtons(
    draw: CollectionDrawSnapshot,
    onOpen: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    HeaderActionButton(
        label = if (draw.isMusicKind) "Play" else "Open",
        onClick = onOpen,
        horizontalPadding = 10.dp,
        modifier = Modifier.testTag("companion_draw_open_btn"),
    )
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
        horizontalPadding = 10.dp,
        modifier = Modifier.testTag("companion_draw_finish_btn"),
    )
}

@Composable
private fun ActiveDrawListHeaderRow(
    draw: CollectionDrawSnapshot,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "TODAY'S DRAW · #${draw.drawNumber} / ${formatIntegerCount(draw.totalCount)}",
            color = colors.accentVerdigris,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            letterSpacing = 0.6.sp,
        )
        RocheIconActionButton(
            contentDescription = "Skip draw",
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
    }
}
