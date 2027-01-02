@file:Suppress("MagicNumber")

package com.grayvines.roche.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheColors
import com.grayvines.roche.ui.theme.RocheCornerRadius
import com.grayvines.roche.ui.theme.RocheShapes
import java.text.NumberFormat
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val SEGMENT_INNER_CORNER_RADIUS = 9.dp

private fun Modifier.drawStripTabUnderline(
    accent: Color,
    progressProvider: () -> Float,
): Modifier = drawBehind {
    val indicatorProgress = progressProvider()
    if (indicatorProgress > 0.01f) {
        val barHeight = 2.dp.toPx()
        val horizontalInset = 10.dp.toPx()
        val fullWidth =
            (size.width - horizontalInset * 2f).coerceAtLeast(14.dp.toPx()).coerceIn(0f, size.width)
        val barWidth = fullWidth * indicatorProgress
        val left = (size.width - barWidth) / 2f
        drawRoundRect(
            color = accent.copy(alpha = indicatorProgress.coerceIn(0f, 1f)),
            topLeft = Offset(left, size.height - barHeight),
            size = Size(barWidth, barHeight),
            cornerRadius = CornerRadius(barHeight / 2f, barHeight / 2f),
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun RocheStripTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    warning: Boolean = false,
) {
    val colors = LocalRocheColors.current
    val haptic = LocalHapticFeedback.current
    val motion = MaterialTheme.motionScheme
    val accent = if (warning) colors.accentIndianRed else colors.accentBlue
    val textColor by
        animateColorAsState(
            targetValue =
                when {
                    selected -> accent
                    warning -> colors.accentIndianRed
                    else -> colors.textSecondary
                },
            animationSpec = motion.fastEffectsSpec(),
            label = "strip_tab_text",
        )
    val indicatorProgressState =
        animateFloatAsState(
            targetValue = if (selected) 1f else 0f,
            animationSpec = motion.fastSpatialSpec(),
            label = "strip_tab_indicator",
        )
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .minimumInteractiveComponentSize()
                .drawStripTabUnderline(
                    accent = accent,
                    progressProvider = { indicatorProgressState.value },
                )
                .clip(RocheShapes.Small)
                .clickable {
                    if (!selected) {
                        haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                    }
                    onClick()
                }
                .semantics {
                    role = Role.Tab
                    this.selected = selected
                }
                .padding(horizontal = 10.dp, vertical = 10.dp),
    ) {
        Text(
            text = label,
            color = textColor,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun RocheSegmentedTrack(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = RocheCornerRadius.Control,
    innerPadding: Dp = 3.dp,
    spacing: Dp = 3.dp,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = LocalRocheColors.current
    val shape = RoundedCornerShape(cornerRadius)
    Row(
        modifier =
            modifier
                .clip(shape)
                .background(colors.background)
                .border(0.75.dp, colors.border, shape)
                .padding(innerPadding),
        horizontalArrangement = Arrangement.spacedBy(spacing),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun RocheSegmentedOption(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    semanticRole: Role = Role.RadioButton,
    cornerRadius: Dp = SEGMENT_INNER_CORNER_RADIUS,
    fontSize: TextUnit = 12.5.sp,
    fontFamily: FontFamily = FontFamily.SansSerif,
    swatchColor: Color? = null,
) {
    val colors = LocalRocheColors.current
    val haptic = LocalHapticFeedback.current
    val shape = RoundedCornerShape(cornerRadius)
    val bgState =
        animateColorAsState(
            targetValue =
                if (selected) colors.accentBlue.copy(alpha = 0.16f) else Color.Transparent,
            animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
            label = "segmented_option_bg",
        )

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        modifier =
            modifier
                .heightIn(min = 48.dp)
                .clip(shape)
                .drawBehind { drawRect(bgState.value) }
                .clickable(enabled = enabled) {
                    if (semanticRole != Role.RadioButton || !selected) {
                        haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                    }
                    onClick()
                }
                .semantics {
                    role = semanticRole
                    if (semanticRole == Role.RadioButton) {
                        this.selected = selected
                    }
                    if (!enabled) {
                        disabled()
                    }
                }
                .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        if (swatchColor != null) {
            Box(
                modifier =
                    Modifier.size(9.dp)
                        .clip(CircleShape)
                        .background(swatchColor)
                        .border(0.75.dp, colors.controlOutline, CircleShape)
            )
            Spacer(modifier = Modifier.size(6.dp))
        }
        SegmentedOptionLabel(
            label = label,
            selected = selected,
            enabled = enabled,
            fontSize = fontSize,
            fontFamily = fontFamily,
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun RocheCompactSegmentedOption(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = SEGMENT_INNER_CORNER_RADIUS,
    fontSize: TextUnit = 12.sp,
    fontFamily: FontFamily = FontFamily.SansSerif,
) {
    val colors = LocalRocheColors.current
    val haptic = LocalHapticFeedback.current
    val shape = RoundedCornerShape(cornerRadius)
    val bgState =
        animateColorAsState(
            targetValue =
                if (selected) colors.accentBlue.copy(alpha = 0.16f) else Color.Transparent,
            animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
            label = "compact_segmented_bg",
        )

    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .minimumInteractiveComponentSize()
                .clip(shape)
                .clickable {
                    if (!selected) {
                        haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                    }
                    onClick()
                }
                .semantics {
                    role = Role.RadioButton
                    this.selected = selected
                },
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.heightIn(min = 32.dp)
                    .clip(shape)
                    .drawBehind { drawRect(bgState.value) }
                    .padding(horizontal = 10.dp, vertical = 4.dp),
        ) {
            SegmentedOptionLabel(
                label = label,
                selected = selected,
                fontSize = fontSize,
                fontFamily = fontFamily,
            )
        }
    }
}

@Composable
private fun SegmentedOptionLabel(
    label: String,
    selected: Boolean,
    fontSize: TextUnit,
    fontFamily: FontFamily,
    enabled: Boolean = true,
) {
    val colors = LocalRocheColors.current
    val textColor =
        when {
            !enabled -> colors.textMuted.copy(alpha = 0.45f)
            selected -> colors.accentBlue
            else -> colors.textSecondary
        }
    Text(
        text = label,
        color = textColor,
        fontFamily = fontFamily,
        fontSize = fontSize,
        fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun RocheMetaPill(
    text: String,
    textColor: Color,
    modifier: Modifier = Modifier,
    backgroundColor: Color = textColor.copy(alpha = 0.14f),
    borderColor: Color = textColor.copy(alpha = 0.45f),
    cornerRadius: Dp = RocheCornerRadius.Micro,
    horizontalPadding: Dp = 6.dp,
    verticalPadding: Dp = 2.dp,
) {
    RocheMetaPill(
        textColor = textColor,
        modifier = modifier,
        backgroundColor = backgroundColor,
        borderColor = borderColor,
        cornerRadius = cornerRadius,
        horizontalPadding = horizontalPadding,
        verticalPadding = verticalPadding,
    ) {
        RocheMetaPillLabel(text = text, textColor = textColor)
    }
}

@Composable
internal fun RocheMetaPill(
    textColor: Color,
    modifier: Modifier = Modifier,
    backgroundColor: Color = textColor.copy(alpha = 0.14f),
    borderColor: Color = textColor.copy(alpha = 0.45f),
    cornerRadius: Dp = RocheCornerRadius.Micro,
    horizontalPadding: Dp = 6.dp,
    verticalPadding: Dp = 2.dp,
    content: @Composable RowScope.() -> Unit,
) {
    val shape = RoundedCornerShape(cornerRadius)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier =
            modifier
                .clip(shape)
                .background(backgroundColor)
                .border(1.dp, borderColor, shape)
                .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        content = content,
    )
}

@Composable
internal fun RocheMetaPillLabel(text: String, textColor: Color) {
    Text(
        text = text,
        color = textColor,
        style = MaterialTheme.typography.labelSmall,
        fontSize = 10.5.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun TierBadgePill(
    tier: Char,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val badgeColor = resolveTierColor(tier, colors)
    val shape = RocheShapes.Pill
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .clip(shape)
                .background(badgeColor.copy(alpha = 0.16f))
                .border(1.dp, badgeColor.copy(alpha = 0.55f), shape)
                .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(
            text = tier.toString(),
            color = badgeColor,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

internal fun resolveTierColor(tier: Char, colors: RocheColors): Color =
    when (tier.uppercaseChar()) {
        'S' -> colors.tierSGold
        'A' -> colors.accentVerdigris
        'B' -> colors.accentBlue
        'C' -> colors.accentEcru
        else -> colors.accentIndianRed
    }

private fun resolveThumbnailCornerRadius(size: Dp, cornerRadius: Dp?): Dp =
    cornerRadius
        ?: when {
            size <= 28.dp -> 4.dp
            size <= 44.dp -> RocheCornerRadius.Micro
            else -> RocheCornerRadius.Small
        }

private fun resolveThumbnailGlyphSize(size: Dp): Dp =
    when {
        size <= 26.dp -> 13.dp
        size <= 40.dp -> 16.dp
        else -> 20.dp
    }

internal fun shouldIncludeLocalOfflineCover(
    matchedEntry: com.grayvines.roche.model.InboxEntry?,
    isReadable: Boolean,
    entryKind: EntryKind,
): Boolean =
    matchedEntry?.contentType == com.grayvines.roche.model.ContentType.EPUB ||
        matchedEntry == null && isReadable && entryKind == EntryKind.BOOK

private fun resolveCatalogCoverFadeKey(
    thumbnailUrl: String?,
    fallbackThumbnailUrl: String?,
    serverMediaId: String?,
    offlineItemId: String?,
    includeLocalOfflineCover: Boolean,
    kind: EntryKind,
): Any =
    thumbnailUrl
        ?: fallbackThumbnailUrl
        ?: serverMediaId
        ?: offlineItemId.takeIf { includeLocalOfflineCover }
        ?: kind

@Composable
internal fun CatalogCoverThumbnail(
    thumbnailUrl: String?,
    kind: EntryKind,
    size: Dp,
    modifier: Modifier = Modifier,
    cornerRadius: Dp? = null,
    fallbackThumbnailUrl: String? = null,
    preferPrimaryPublicUrl: Boolean = false,
    serverMediaId: String? = null,
    offlineItemId: String? = null,
    includeLocalOfflineCover: Boolean = false,
) {
    val shape = RoundedCornerShape(resolveThumbnailCornerRadius(size, cornerRadius))
    val imageState =
        rememberEntryThumbnailState(
            serverMediaId = serverMediaId,
            thumbnailUrl = thumbnailUrl,
            fallbackThumbnailUrl = fallbackThumbnailUrl,
            preferPrimaryPublicUrl = preferPrimaryPublicUrl,
            offlineItemId = offlineItemId,
            includeLocalOfflineCover = includeLocalOfflineCover,
        )
    val imageAlphaState =
        rememberImageFadeAlphaState(
            key =
                resolveCatalogCoverFadeKey(
                    thumbnailUrl,
                    fallbackThumbnailUrl,
                    serverMediaId,
                    offlineItemId,
                    includeLocalOfflineCover,
                    kind,
                ),
            isLoaded = imageState.painter != null,
            skipFadeIn = imageState.skipFadeIn,
        )
    val showFallback =
        rememberShouldRenderImageFallback(
            imageAlphaState = imageAlphaState,
            isLoaded = imageState.painter != null,
            skipFadeIn = imageState.skipFadeIn,
        )
    CatalogCoverThumbnailBox(
        size = size,
        shape = shape,
        kind = kind,
        showFallback = showFallback,
        imageAlphaState = imageAlphaState,
        loadedPainter = imageState.painter,
        modifier = modifier,
    )
}

@Composable
private fun CatalogCoverThumbnailBox(
    size: Dp,
    shape: RoundedCornerShape,
    kind: EntryKind,
    showFallback: Boolean,
    imageAlphaState: androidx.compose.runtime.State<Float>,
    loadedPainter: androidx.compose.ui.graphics.painter.Painter?,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .size(size)
                .clip(shape)
                .background(colors.surfaceElevated)
                .border(0.75.dp, colors.border.copy(alpha = 0.7f), shape),
    ) {
        if (showFallback) {
            EntryKindGlyphIcon(
                kind = kind,
                tint = colors.textMuted,
                size = resolveThumbnailGlyphSize(size),
                modifier =
                    Modifier.graphicsLayer {
                            alpha = (1f - imageAlphaState.value).coerceIn(0f, 1f)
                        }
                        .clearAndSetSemantics {},
            )
        }
        if (loadedPainter != null) {
            Image(
                painter = loadedPainter,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().graphicsLayer { alpha = imageAlphaState.value },
            )
        }
    }
}

@Composable
internal fun UnpinnedTabBackButton(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    contentDescription: String = "Back to Home",
) {
    val colors = LocalRocheColors.current
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .clip(RocheShapes.Control)
                .clickable(onClick = onBack)
                .semantics {
                    role = Role.Button
                    this.contentDescription = contentDescription
                }
                .testTag("unpinned_tab_back_btn"),
    ) {
        BackArrowIcon(
            tint = colors.textSecondary,
            size = 19.dp,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

@Composable
internal fun RocheStepperButton(
    label: String,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 13.sp,
    fontWeight: FontWeight = FontWeight.Normal,
    fontFamily: FontFamily? = null,
) {
    val colors = LocalRocheColors.current
    val labelColor = if (enabled) colors.textPrimary else colors.textMuted.copy(alpha = 0.45f)
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .clip(RocheShapes.Small)
                .clickable(enabled = enabled, onClick = onClick)
                .semantics {
                    role = Role.Button
                    this.contentDescription = contentDescription
                },
    ) {
        Text(
            text = label,
            color = labelColor,
            fontFamily = fontFamily,
            fontSize = fontSize,
            fontWeight = fontWeight,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun RocheVerticalRevealVisibility(
    visible: Boolean,
    modifier: Modifier = Modifier,
    edge: Alignment.Vertical = Alignment.Top,
    content: @Composable () -> Unit,
) {
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter =
            expandVertically(animationSpec = motion.fastSpatialSpec(), expandFrom = edge) +
                fadeIn(animationSpec = motion.fastEffectsSpec()),
        exit =
            shrinkVertically(animationSpec = motion.fastSpatialSpec(), shrinkTowards = edge) +
                fadeOut(animationSpec = motion.fastEffectsSpec()),
    ) {
        content()
    }
}

@Composable
internal fun RocheTappablePill(
    onClick: () -> Unit,
    backgroundColor: Color,
    modifier: Modifier = Modifier,
    borderColor: Color? = null,
    shape: Shape = RocheShapes.Small,
    enabled: Boolean = true,
    contentDescription: String? = null,
    contentAlignment: Alignment = Alignment.Center,
    minHeight: Dp = 28.dp,
    contentPadding: PaddingValues = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
    horizontalSpacing: Dp = 4.dp,
    content: @Composable RowScope.() -> Unit,
) {
    val touchTargetMod =
        if (contentAlignment == Alignment.Center) {
            Modifier.minimumInteractiveComponentSize()
        } else {
            Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
        }
    val borderMod = if (borderColor != null) Modifier.border(1.dp, borderColor, shape) else Modifier
    val innerSemMod = if (contentDescription != null) Modifier.clearAndSetSemantics {} else Modifier
    val minHeightMod = if (minHeight > 0.dp) Modifier.heightIn(min = minHeight) else Modifier
    Box(
        contentAlignment = contentAlignment,
        modifier =
            modifier
                .then(touchTargetMod)
                .clip(shape)
                .clickable(enabled = enabled, onClick = onClick)
                .semantics {
                    role = Role.Button
                    if (contentDescription != null) {
                        this.contentDescription = contentDescription
                    }
                    if (!enabled) {
                        disabled()
                    }
                },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(horizontalSpacing),
            modifier =
                minHeightMod
                    .clip(shape)
                    .background(backgroundColor)
                    .then(borderMod)
                    .padding(contentPadding)
                    .then(innerSemMod),
            content = content,
        )
    }
}

@Composable
internal fun RocheInlineFilterBar(
    query: String,
    placeholder: String,
    inputTestTag: String,
    clearTestTag: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    onClear: () -> Unit = { onQueryChange("") },
    shape: Shape = RocheShapes.Control,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        RocheOutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = { Text(placeholder, fontSize = 13.sp) },
            singleLine = true,
            shape = shape,
            modifier = Modifier.weight(1f).testTag(inputTestTag),
        )
        if (query.isNotEmpty()) {
            HeaderActionButton(
                label = "Clear",
                onClick = onClear,
                modifier = Modifier.testTag(clearTestTag),
            )
        }
    }
}

internal fun Modifier.lazyGroupedCardRow(
    isFirst: Boolean,
    isLast: Boolean,
    surfaceColor: Color,
    borderColor: Color,
    cornerRadius: Dp = RocheCornerRadius.Card,
): Modifier {
    val topR = if (isFirst) cornerRadius else 0.dp
    val bottomR = if (isLast) cornerRadius else 0.dp
    val shape = RoundedCornerShape(topR, topR, bottomR, bottomR)
    val softenedBorder = borderColor.copy(alpha = 0.7f)
    val borderMod =
        if (isFirst && isLast) {
            Modifier.border(0.75.dp, softenedBorder, shape)
        } else {
            Modifier.drawGroupedCardBorders(isFirst, isLast, softenedBorder, cornerRadius)
        }
    return clip(shape).background(surfaceColor).then(borderMod)
}

private fun Modifier.drawGroupedCardBorders(
    isFirst: Boolean,
    isLast: Boolean,
    borderColor: Color,
    cornerRadius: Dp,
): Modifier = drawWithContent {
    drawContent()
    val stroke = 0.75.dp.toPx()
    val half = stroke * 0.5f
    val left = half
    val right = size.width - half
    val maxR = minOf((size.width - stroke) * 0.5f, size.height - half).coerceAtLeast(0f)
    val r = (cornerRadius.toPx() - half).coerceIn(0f, maxR)
    val style = Stroke(width = stroke)
    when {
        isFirst -> {
            val top = half
            val path =
                Path().apply {
                    moveTo(left, size.height)
                    lineTo(left, top + r)
                    arcTo(Rect(left, top, left + 2f * r, top + 2f * r), 180f, 90f, false)
                    lineTo(right - r, top)
                    arcTo(Rect(right - 2f * r, top, right, top + 2f * r), 270f, 90f, false)
                    lineTo(right, size.height)
                }
            drawPath(path = path, color = borderColor, style = style)
        }
        isLast -> {
            val bottom = size.height - half
            val path =
                Path().apply {
                    moveTo(left, 0f)
                    lineTo(left, bottom - r)
                    arcTo(Rect(left, bottom - 2f * r, left + 2f * r, bottom), 180f, -90f, false)
                    lineTo(right - r, bottom)
                    arcTo(Rect(right - 2f * r, bottom - 2f * r, right, bottom), 90f, -90f, false)
                    lineTo(right, 0f)
                }
            drawPath(path = path, color = borderColor, style = style)
        }
        else -> {
            drawLine(borderColor, Offset(left, 0f), Offset(left, size.height), stroke)
            drawLine(borderColor, Offset(right, 0f), Offset(right, size.height), stroke)
        }
    }
}

internal fun formatHumanByteSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1_024.0
    val mb = kb * 1_024.0
    val gb = mb * 1_024.0
    return when {
        bytes >= gb -> "%.1f GB".format(Locale.US, bytes / gb)
        bytes >= mb -> "%.1f MB".format(Locale.US, bytes / mb)
        bytes >= kb -> "%.0f KB".format(Locale.US, bytes / kb)
        else -> "$bytes B"
    }
}

internal fun Modifier.drawLeftAccentBar(accentColor: Color?, width: Dp = 3.dp): Modifier =
    if (accentColor == null) {
        this
    } else {
        drawWithContent {
            drawContent()
            val barWidth = width.toPx()
            val insetX = 2.dp.toPx()
            val barX =
                if (layoutDirection == LayoutDirection.Rtl) {
                    size.width - insetX - barWidth
                } else {
                    insetX
                }
            val verticalInset = minOf(8.dp.toPx(), size.height * 0.2f)
            val barHeight = (size.height - verticalInset * 2f).coerceAtLeast(barWidth)
            drawRoundRect(
                color = accentColor,
                topLeft = Offset(x = barX, y = verticalInset),
                size = Size(width = barWidth, height = barHeight),
                cornerRadius = CornerRadius(barWidth * 0.5f, barWidth * 0.5f),
            )
        }
    }

internal fun Modifier.dashedRoundBorder(
    color: Color,
    radius: Dp,
    strokeWidth: Dp = 1.2.dp,
    dashPx: Float = 14f,
    gapPx: Float = 8f,
): Modifier = drawBehind {
    val px = radius.toPx()
    drawRoundRect(
        color = color,
        cornerRadius = CornerRadius(px, px),
        style =
            Stroke(
                width = strokeWidth.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(dashPx, gapPx)),
            ),
    )
}

@Composable
internal fun RocheFallbackPreviewImage(
    painter: Painter,
    aspectRatio: Float,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    clickDescription: String = "Open original link",
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Control
    val clickMod =
        if (onClick != null) {
            Modifier.clickable(role = Role.Button, onClick = onClick).semantics {
                contentDescription = clickDescription
            }
        } else {
            Modifier
        }
    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .aspectRatio(aspectRatio)
                .clip(shape)
                .background(colors.surfaceElevated)
                .border(0.75.dp, colors.border.copy(alpha = 0.7f), shape)
                .then(clickMod)
    ) {
        Image(
            painter = painter,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        if (onClick != null) {
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier.align(Alignment.BottomEnd)
                        .padding(8.dp)
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(FALLBACK_PREVIEW_BADGE_SCRIM)
                        .border(0.75.dp, Color.White.copy(alpha = 0.25f), CircleShape)
                        .clearAndSetSemantics {},
            ) {
                Text(
                    text = "↗",
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

private val FALLBACK_PREVIEW_BADGE_SCRIM = Color(0xCC141413)

internal fun formatIntegerCount(value: Int): String =
    NumberFormat.getIntegerInstance(Locale.US).format(value)

internal fun formatRelativeTimeAgo(
    isoTimestamp: String?,
    fallback: String,
    now: Instant = Instant.now(),
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    val parsed = parseIsoInstant(isoTimestamp) ?: return fallback
    val elapsedSecs = Duration.between(parsed, now).seconds.coerceAtLeast(0L)
    return when {
        elapsedSecs < SECONDS_PER_MINUTE -> "just now"
        elapsedSecs < SECONDS_PER_HOUR -> "${elapsedSecs / SECONDS_PER_MINUTE}m ago"
        elapsedSecs < SECONDS_PER_DAY -> "${elapsedSecs / SECONDS_PER_HOUR}h ago"
        elapsedSecs < SECONDS_PER_THIRTY_DAYS -> "${elapsedSecs / SECONDS_PER_DAY}d ago"
        else -> formatCalendarCutoffDate(parsed, now, zoneId)
    }
}

private fun formatCalendarCutoffDate(
    parsed: Instant,
    now: Instant,
    zoneId: ZoneId,
): String {
    val zoned = parsed.atZone(zoneId)
    val nowZoned = now.atZone(zoneId)
    val formatter =
        if (zoned.year == nowZoned.year) {
            SAME_YEAR_DATE_FORMATTER
        } else {
            PRIOR_YEAR_DATE_FORMATTER
        }
    return formatter.format(zoned)
}

private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3_600L
private const val SECONDS_PER_DAY = 86_400L
private const val SECONDS_PER_THIRTY_DAYS = 30L * SECONDS_PER_DAY
private val SAME_YEAR_DATE_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MMM d", Locale.US)
private val PRIOR_YEAR_DATE_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)
