package com.grayvines.roche.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.model.CoverAspectBucket
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

internal data class CatalogCoverTileSpec(
    val testTag: String,
    val title: String,
    val kind: EntryKind,
    val thumbnailUrl: String?,
    val accessibilityLabel: String,
    val url: String? = null,
    val fallbackThumbnailUrl: String? = null,
    val serverMediaId: String? = null,
    val offlineItemId: String? = null,
    val includeLocalOfflineCover: Boolean = false,
    val onLongClickLabel: String = DEFAULT_COVER_LONG_CLICK_LABEL,
)

internal data class CatalogGallerySleeveSpec(
    val kicker: String,
    val creator: String,
    val topPadding: Dp = 8.dp,
    val bottomPadding: Dp = 8.dp,
)

@Composable
internal fun CatalogCoverBookplateTile(
    spec: CatalogCoverTileSpec,
    subtitle: String,
    dominantKind: EntryKind?,
    aspectBucket: CoverAspectBucket,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    overlayContent: (@Composable BoxScope.() -> Unit)? = null,
    leadingMeta: (@Composable RowScope.(BookplateCaptionTypography) -> Unit)? = null,
    trailingMeta: (@Composable RowScope.(BookplateCaptionTypography) -> Unit)? = null,
) {
    val deArrow = rememberDeArrowUi(spec.url, spec.title, spec.thumbnailUrl)
    val effectiveAccessibilityLabel =
        replaceAccessibilityTitle(spec.accessibilityLabel, spec.title, deArrow.displayTitle)
    val style =
        resolveCatalogBookplateArtworkStyle(
            kind = spec.kind,
            dominantKind = dominantKind,
            aspectBucket = aspectBucket,
        )
    val imageState =
        rememberGridCoverState(
            serverMediaId = spec.serverMediaId,
            thumbnailUrl = deArrow.primaryThumbnailUrl,
            fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
            secondaryFallbackThumbnailUrl = spec.fallbackThumbnailUrl,
            preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
            offlineItemId = spec.offlineItemId,
            includeLocalOfflineCover = spec.includeLocalOfflineCover,
            contentScale = style.contentScale,
        )
    Column(
        horizontalAlignment =
            if (style.isCircularArtist) Alignment.CenterHorizontally else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(5.dp),
        modifier =
            Modifier.fillMaxWidth()
                .clip(RocheShapes.Control)
                .coverTileInteraction(
                    testTag = spec.testTag,
                    accessibilityLabel = effectiveAccessibilityLabel,
                    onClick = onClick,
                    onLongClick = onLongClick,
                    onLongClickLabel = spec.onLongClickLabel,
                ),
    ) {
        CoverArtworkFrame(
            aspectRatio = aspectBucket.ratio,
            painter = imageState.painter,
            skipFadeIn = imageState.skipFadeIn,
            shape = if (style.isCircularArtist) CircleShape else RocheShapes.Control,
            contentScale = style.contentScale,
            alignment = style.alignment,
            fallbackContent = {
                GridMonogramArtworkFallback(title = deArrow.displayTitle, kind = spec.kind)
            },
            overlayContent = overlayContent,
        )
        CatalogCoverBookplateCaptionBlock(
            title = deArrow.displayTitle,
            subtitle = subtitle,
            centered = style.isCircularArtist,
            leadingMeta = leadingMeta,
            trailingMeta = trailingMeta,
        )
    }
}

@Composable
private fun CatalogCoverBookplateCaptionBlock(
    title: String,
    subtitle: String,
    centered: Boolean,
    leadingMeta: (@Composable RowScope.(BookplateCaptionTypography) -> Unit)?,
    trailingMeta: (@Composable RowScope.(BookplateCaptionTypography) -> Unit)?,
) {
    val colors = LocalRocheColors.current
    val captionType = rememberBookplateCaptionTypography()
    val formattedTitle = remember(title) { formatInlineMathAnnotated(title) }
    val rowArrangement =
        if (centered) {
            Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally)
        } else {
            Arrangement.spacedBy(5.dp, Alignment.Start)
        }
    Column(
        horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
    ) {
        Text(
            text = formattedTitle,
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = captionType.titleFontSize,
            lineHeight = captionType.titleLineHeight,
            fontWeight = FontWeight.Normal,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = if (centered) TextAlign.Center else TextAlign.Start,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = rowArrangement,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            leadingMeta?.invoke(this, captionType)
            if (subtitle.isNotEmpty()) {
                Text(
                    text = subtitle,
                    color = colors.textMuted,
                    fontSize = captionType.metaFontSize,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            trailingMeta?.invoke(this, captionType)
        }
    }
}

@Composable
internal fun CatalogBookplateRankText(rank: Int, fontSize: TextUnit) {
    val colors = LocalRocheColors.current
    Text(
        text = "#$rank",
        color = colors.textMuted,
        fontFamily = FontFamily.Monospace,
        fontSize = fontSize,
        maxLines = 1,
        softWrap = false,
    )
}

@Composable
internal fun CatalogCoverGalleryTile(
    spec: CatalogCoverTileSpec,
    sleeve: CatalogGallerySleeveSpec,
    aspectRatio: Float,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    content: (@Composable BoxScope.() -> Unit)? = null,
) {
    val deArrow = rememberDeArrowUi(spec.url, spec.title, spec.thumbnailUrl)
    val effectiveAccessibilityLabel =
        replaceAccessibilityTitle(spec.accessibilityLabel, spec.title, deArrow.displayTitle)
    val alignment =
        if (usesPortraitFocalAlignment(spec.kind)) PORTRAIT_FOCAL_ALIGNMENT else Alignment.Center
    val imageState =
        rememberGridCoverState(
            serverMediaId = spec.serverMediaId,
            thumbnailUrl = deArrow.primaryThumbnailUrl,
            fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
            secondaryFallbackThumbnailUrl = spec.fallbackThumbnailUrl,
            preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
            offlineItemId = spec.offlineItemId,
            includeLocalOfflineCover = spec.includeLocalOfflineCover,
            contentScale = ContentScale.Crop,
        )
    CoverArtworkFrame(
        aspectRatio = aspectRatio,
        painter = imageState.painter,
        skipFadeIn = imageState.skipFadeIn,
        shape = GALLERY_TILE_SHAPE,
        contentScale = ContentScale.Crop,
        alignment = alignment,
        showBorderWhenLoaded = false,
        showBorderWhenFallback = true,
        modifier =
            Modifier.coverTileInteraction(
                testTag = spec.testTag,
                accessibilityLabel = effectiveAccessibilityLabel,
                onClick = onClick,
                onLongClick = onLongClick,
                onLongClickLabel = spec.onLongClickLabel,
            ),
        fallbackContent = {
            ArchivalTypographicSleeve(
                kicker = sleeve.kicker,
                title = deArrow.displayTitle,
                creator = sleeve.creator,
                topPadding = sleeve.topPadding,
                bottomPadding = sleeve.bottomPadding,
            )
        },
        overlayContent = content,
    )
}
