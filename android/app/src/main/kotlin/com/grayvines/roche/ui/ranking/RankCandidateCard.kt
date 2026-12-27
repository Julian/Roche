package com.grayvines.roche.ui.ranking

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ranking.RankClusterCandidate
import com.grayvines.roche.ui.components.DeArrowUiResult
import com.grayvines.roche.ui.components.EntryKindGlyphIcon
import com.grayvines.roche.ui.components.PORTRAIT_FOCAL_ALIGNMENT
import com.grayvines.roche.ui.components.drawLeftAccentBar
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.components.rememberGridCoverState
import com.grayvines.roche.ui.components.rememberImageFadeAlphaState
import com.grayvines.roche.ui.components.rememberShouldRenderImageFallback
import com.grayvines.roche.ui.components.usesPortraitFocalAlignment
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

internal enum class RankCardDensity {
    HERO_DUEL,
    SHOWCASE,
    STACK,
}

internal data class RankArtworkDimensions(
    val width: Dp,
    val height: Dp,
    val shape: Shape,
    val alignment: Alignment,
)

private enum class RankArtworkForm {
    CIRCULAR,
    POSTER,
    WIDE,
    SQUARE,
}

private fun resolveArtworkForm(kind: EntryKind): RankArtworkForm =
    when (kind) {
        EntryKind.ARTIST,
        EntryKind.CHANNEL -> RankArtworkForm.CIRCULAR
        EntryKind.MOVIE,
        EntryKind.TV,
        EntryKind.BOOK -> RankArtworkForm.POSTER
        EntryKind.VIDEO -> RankArtworkForm.WIDE
        else -> RankArtworkForm.SQUARE
    }

private fun resolveArtworkSize(
    form: RankArtworkForm,
    density: RankCardDensity,
    isCompactTied: Boolean,
    narrowCard: Boolean,
): Pair<Dp, Dp> {
    if (isCompactTied) return COMPACT_TIED_ART_DP to COMPACT_TIED_ART_DP
    return when (density) {
        RankCardDensity.HERO_DUEL -> resolveHeroDuelArtworkSize(form, narrowCard)
        RankCardDensity.SHOWCASE -> resolveShowcaseArtworkSize(form)
        RankCardDensity.STACK -> resolveStackArtworkSize(form)
    }
}

private fun resolveHeroDuelArtworkSize(form: RankArtworkForm, narrowCard: Boolean): Pair<Dp, Dp> {
    val squareSide = if (narrowCard) HERO_NARROW_SQUARE_ART_DP else HERO_SQUARE_ART_DP
    return when (form) {
        RankArtworkForm.POSTER ->
            if (narrowCard) {
                HERO_NARROW_POSTER_WIDTH_DP to HERO_NARROW_POSTER_HEIGHT_DP
            } else {
                HERO_POSTER_WIDTH_DP to HERO_POSTER_HEIGHT_DP
            }
        RankArtworkForm.WIDE ->
            if (narrowCard) {
                HERO_NARROW_WIDE_WIDTH_DP to HERO_NARROW_WIDE_HEIGHT_DP
            } else {
                HERO_WIDE_WIDTH_DP to HERO_WIDE_HEIGHT_DP
            }
        RankArtworkForm.CIRCULAR,
        RankArtworkForm.SQUARE -> squareSide to squareSide
    }
}

private fun resolveShowcaseArtworkSize(form: RankArtworkForm): Pair<Dp, Dp> =
    when (form) {
        RankArtworkForm.POSTER -> SHOWCASE_POSTER_WIDTH_DP to SHOWCASE_POSTER_HEIGHT_DP
        RankArtworkForm.WIDE -> SHOWCASE_WIDE_WIDTH_DP to SHOWCASE_WIDE_HEIGHT_DP
        RankArtworkForm.CIRCULAR,
        RankArtworkForm.SQUARE -> SHOWCASE_SQUARE_ART_DP to SHOWCASE_SQUARE_ART_DP
    }

private fun resolveStackArtworkSize(form: RankArtworkForm): Pair<Dp, Dp> =
    when (form) {
        RankArtworkForm.POSTER -> STACK_POSTER_WIDTH_DP to STACK_POSTER_HEIGHT_DP
        RankArtworkForm.WIDE -> STACK_WIDE_WIDTH_DP to STACK_WIDE_HEIGHT_DP
        RankArtworkForm.CIRCULAR,
        RankArtworkForm.SQUARE -> STACK_SQUARE_ART_DP to STACK_SQUARE_ART_DP
    }

internal fun resolveRankArtworkDimensions(
    kind: EntryKind,
    density: RankCardDensity,
    isCompactTied: Boolean,
    narrowCard: Boolean = false,
): RankArtworkDimensions {
    val form = resolveArtworkForm(kind)
    val alignment =
        if (usesPortraitFocalAlignment(kind)) PORTRAIT_FOCAL_ALIGNMENT else Alignment.Center
    val shape =
        when {
            form == RankArtworkForm.CIRCULAR -> CircleShape
            density == RankCardDensity.HERO_DUEL -> RocheShapes.Control
            else -> RocheShapes.Small
        }
    val (width, height) = resolveArtworkSize(form, density, isCompactTied, narrowCard)
    return RankArtworkDimensions(
        width = width,
        height = height,
        shape = shape,
        alignment = alignment,
    )
}

@Composable
internal fun RankCandidateCard(
    candidate: RankClusterCandidate,
    bucketIndex: Int,
    itemIndexInBucket: Int,
    flatIndex: Int,
    bucketSize: Int,
    totalBuckets: Int,
    isFocused: Boolean,
    canExclude: Boolean,
    isCompactTied: Boolean,
    allowDirectCardDrag: Boolean,
    isDraggingSource: Boolean,
    dragController: RankBoardDragController,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onToggleTie: () -> Unit,
    onExclude: () -> Unit,
    modifier: Modifier = Modifier,
    hidePerCardTie: Boolean = false,
    onTapPromote: (() -> Unit)? = null,
    preferArtworkPlayTarget: Boolean = false,
    density: RankCardDensity = RankCardDensity.STACK,
    isEnriching: Boolean = false,
    onPlayMusic: (() -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    val deArrow = rememberDeArrowUi(candidate.url, candidate.title, candidate.thumbnailUrl)
    val canTie = !hidePerCardTie && (itemIndexInBucket > 0 || bucketIndex > 0)
    val isTiedWithAbove = itemIndexInBucket > 0
    val isLeader = bucketIndex == 0 && bucketSize == 1
    val cardA11yActions =
        rankCardA11yActions(
            canMoveUp = bucketSize > 1 || bucketIndex > 0,
            canMoveDown = bucketSize > 1 || bucketIndex + 1 < totalBuckets,
            canTie = canTie,
            isTiedWithAbove = isTiedWithAbove,
            canExclude = canExclude,
            onMoveUp = onMoveUp,
            onMoveDown = onMoveDown,
            onToggleTie = onToggleTie,
            onExclude = onExclude,
            onPlayMusic = onPlayMusic,
        )
    BoxWithConstraints(
        modifier =
            modifier
                .rankCardChrome(isFocused, isLeader, isDraggingSource, density, colors)
                .reportCardBounds(candidate.entryId, dragController)
                .rankCardDragInput(candidate.entryId, allowDirectCardDrag, dragController)
                .semantics { customActions = cardA11yActions }
                .testTag("rank_candidate_$flatIndex")
    ) {
        RankCandidateCardBody(
            candidate = candidate,
            deArrow = deArrow,
            flatIndex = flatIndex,
            isFocused = isFocused,
            isCompactTied = isCompactTied,
            maxWidth = maxWidth,
            density = density,
            isEnriching = isEnriching,
            canShowControls = canTie || canExclude,
            onTapPromote = onTapPromote,
            preferArtworkPlayTarget = preferArtworkPlayTarget,
            onPlayMusic = onPlayMusic,
            dragHandle = {
                RankDragGripHandle(candidate.entryId, isDraggingSource, dragController)
            },
            trailingControls = {
                RankCardTrailingControls(
                    title = deArrow.displayTitle,
                    flatIndex = flatIndex,
                    canTie = canTie,
                    isTiedWithAbove = isTiedWithAbove,
                    canExclude = canExclude,
                    onToggleTie = onToggleTie,
                    onExclude = onExclude,
                )
            },
        )
    }
}

private fun shouldStackRankControls(
    canShowControls: Boolean,
    isCompactTied: Boolean,
    density: RankCardDensity,
    maxWidth: Dp,
): Boolean {
    if (!canShowControls) return false
    val breakpoint =
        if (density == RankCardDensity.SHOWCASE) {
            SHOWCASE_STACK_CONTROLS_BREAKPOINT_DP
        } else {
            STACK_CONTROLS_BREAKPOINT_DP
        }
    return isCompactTied || maxWidth < breakpoint
}

private fun Modifier.rankCardDragInput(
    entryId: String,
    allowDirectCardDrag: Boolean,
    dragController: RankBoardDragController,
): Modifier =
    if (allowDirectCardDrag) {
        rankDirectDrag(entryId, dragController)
    } else {
        rankLongPressDrag(entryId, dragController)
    }

private data class RankCardSpacingSpec(
    val startPad: Dp,
    val endPad: Dp,
    val verticalPad: Dp,
    val gap: Dp,
    val bodySpacing: Dp,
)

private fun resolveRankCardSpacingSpec(
    density: RankCardDensity,
    isCompactTied: Boolean,
): RankCardSpacingSpec =
    when {
        isCompactTied ->
            RankCardSpacingSpec(
                startPad = 6.dp,
                endPad = 8.dp,
                verticalPad = 10.dp,
                gap = 8.dp,
                bodySpacing = 4.dp,
            )
        density == RankCardDensity.HERO_DUEL ->
            RankCardSpacingSpec(
                startPad = 8.dp,
                endPad = 14.dp,
                verticalPad = 16.dp,
                gap = 12.dp,
                bodySpacing = 8.dp,
            )
        density == RankCardDensity.SHOWCASE ->
            RankCardSpacingSpec(
                startPad = 7.dp,
                endPad = 10.dp,
                verticalPad = 12.dp,
                gap = 10.dp,
                bodySpacing = 4.dp,
            )
        else ->
            RankCardSpacingSpec(
                startPad = 6.dp,
                endPad = 8.dp,
                verticalPad = 9.dp,
                gap = 8.dp,
                bodySpacing = 4.dp,
            )
    }

@Composable
private fun RankCandidateCardBody(
    candidate: RankClusterCandidate,
    deArrow: DeArrowUiResult,
    flatIndex: Int,
    isFocused: Boolean,
    isCompactTied: Boolean,
    maxWidth: Dp,
    density: RankCardDensity,
    isEnriching: Boolean,
    canShowControls: Boolean,
    onTapPromote: (() -> Unit)?,
    preferArtworkPlayTarget: Boolean,
    onPlayMusic: (() -> Unit)?,
    dragHandle: @Composable () -> Unit,
    trailingControls: @Composable () -> Unit,
) {
    val narrowCard = maxWidth < NARROW_CARD_BREAKPOINT_DP
    val stackControls = shouldStackRankControls(canShowControls, isCompactTied, density, maxWidth)
    val spacing = resolveRankCardSpacingSpec(density, isCompactTied)
    val artDims = resolveRankArtworkDimensions(candidate.kind, density, isCompactTied, narrowCard)
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .padding(
                    start = spacing.startPad,
                    end = spacing.endPad,
                    top = spacing.verticalPad,
                    bottom = spacing.verticalPad,
                ),
        verticalArrangement = Arrangement.spacedBy(spacing.bodySpacing),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spacing.gap),
        ) {
            dragHandle()
            RankCandidateContentRow(
                candidate = candidate,
                deArrow = deArrow,
                flatIndex = flatIndex,
                isFocused = isFocused,
                isCompactTied = isCompactTied,
                density = density,
                isEnriching = isEnriching,
                gap = spacing.gap,
                artDims = artDims,
                onTapPromote = onTapPromote,
                preferArtworkPlayTarget = preferArtworkPlayTarget,
                onPlayMusic = onPlayMusic,
                modifier = Modifier.weight(1f),
            )
            if (!stackControls) {
                trailingControls()
            }
        }
        if (stackControls) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                trailingControls()
            }
        }
    }
}

private fun Modifier.rankRowTapModifier(
    cleanTitle: String,
    flatIndex: Int,
    onTapPromote: (() -> Unit)?,
    onPlayMusic: (() -> Unit)?,
): Modifier =
    when {
        onTapPromote != null ->
            clip(RocheShapes.Control)
                .clickable(
                    role = Role.Button,
                    onClickLabel = "Move $cleanTitle to #1",
                    onClick = onTapPromote,
                )
        onPlayMusic != null ->
            minimumInteractiveComponentSize()
                .clip(RocheShapes.Control)
                .clickable(
                    role = Role.Button,
                    onClickLabel = "Play $cleanTitle in music app",
                    onClick = onPlayMusic,
                )
                .testTag("rank_candidate_play_$flatIndex")
        else -> this
    }

private fun Modifier.rankArtworkPlayModifier(
    cleanTitle: String,
    flatIndex: Int,
    shape: Shape,
    onPlayMusic: (() -> Unit)?,
): Modifier =
    if (onPlayMusic != null) {
        minimumInteractiveComponentSize()
            .clip(shape)
            .clickable(
                role = Role.Button,
                onClickLabel = "Play $cleanTitle in music app",
                onClick = onPlayMusic,
            )
            .testTag("rank_candidate_play_$flatIndex")
    } else {
        this
    }

@Composable
private fun RankCandidateContentRow(
    candidate: RankClusterCandidate,
    deArrow: DeArrowUiResult,
    flatIndex: Int,
    isFocused: Boolean,
    isCompactTied: Boolean,
    density: RankCardDensity,
    isEnriching: Boolean,
    gap: Dp,
    artDims: RankArtworkDimensions,
    onTapPromote: (() -> Unit)?,
    preferArtworkPlayTarget: Boolean,
    onPlayMusic: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val cleanTitle =
        remember(deArrow.displayTitle) { stripInlineMathDelimiters(deArrow.displayTitle) }
    val useArtworkPlayTarget = preferArtworkPlayTarget || onTapPromote != null
    val rowPlayMusic = if (useArtworkPlayTarget) null else onPlayMusic
    val artworkPlayMusic = if (useArtworkPlayTarget) onPlayMusic else null
    Row(
        modifier = modifier.rankRowTapModifier(cleanTitle, flatIndex, onTapPromote, rowPlayMusic),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(gap),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.rankArtworkPlayModifier(
                    cleanTitle,
                    flatIndex,
                    artDims.shape,
                    artworkPlayMusic,
                ),
        ) {
            RankCoverArtwork(
                thumbnailUrl = deArrow.primaryThumbnailUrl,
                fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
                preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
                kind = candidate.kind,
                fallbackLabel = cleanTitle,
                width = artDims.width,
                height = artDims.height,
                shape = artDims.shape,
                alignment = artDims.alignment,
                isEnriching = isEnriching,
                showPlayBadge = onPlayMusic != null,
            )
        }
        RankCandidateTextBlock(
            displayTitle = deArrow.displayTitle,
            subtitle = candidate.subtitle,
            kind = candidate.kind,
            summary = candidate.summary,
            isFocused = isFocused,
            isCompactTied = isCompactTied,
            density = density,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun RankCardTrailingControls(
    title: String,
    flatIndex: Int,
    canTie: Boolean,
    isTiedWithAbove: Boolean,
    canExclude: Boolean,
    onToggleTie: () -> Unit,
    onExclude: () -> Unit,
) {
    if (!canTie && !canExclude) return
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (canTie) {
            RankQuickTieButton(isTiedWithAbove, title, onToggleTie, "rank_tie_toggle_$flatIndex")
        }
        if (canExclude) {
            RankQuickExcludeButton(
                title = title,
                onClick = onExclude,
                testTag = "rank_exclude_$flatIndex",
            )
        }
    }
}

private fun resolveRankCardBorderColor(
    isFocused: Boolean,
    isLeader: Boolean,
    isDraggingSource: Boolean,
    colors: RocheColors,
): Color =
    when {
        isDraggingSource -> colors.accentBlue
        isFocused -> colors.accentBlue.copy(alpha = FOCUSED_BORDER_ALPHA)
        isLeader -> colors.accentVerdigris.copy(alpha = LEADER_BORDER_ALPHA)
        colors.isDark -> DARK_CARD_BORDER
        else -> colors.border.copy(alpha = DEFAULT_BORDER_ALPHA)
    }

private fun resolveRankCardElevation(
    isFocused: Boolean,
    isDraggingSource: Boolean,
    density: RankCardDensity,
): Dp =
    when {
        isDraggingSource -> 0.dp
        isFocused -> FOCUSED_CARD_ELEVATION_DP
        density == RankCardDensity.HERO_DUEL -> HERO_CARD_ELEVATION_DP
        else -> DEFAULT_CARD_ELEVATION_DP
    }

private fun Modifier.drawTopCardSpecularRim(
    enabled: Boolean,
    rimColor: Color,
    borderWidth: Dp,
): Modifier =
    if (!enabled) {
        this
    } else {
        drawWithContent {
            drawContent()
            val inset = CARD_RIM_INSET_DP.toPx()
            val y = borderWidth.toPx() + 0.5.dp.toPx()
            if (size.width > inset * 2f) {
                drawLine(
                    color = rimColor,
                    start = Offset(inset, y),
                    end = Offset(size.width - inset, y),
                    strokeWidth = 1.dp.toPx(),
                )
            }
        }
    }

private fun Modifier.rankCardChrome(
    isFocused: Boolean,
    isLeader: Boolean,
    isDraggingSource: Boolean,
    density: RankCardDensity,
    colors: RocheColors,
): Modifier {
    val shape = RocheShapes.Card
    val surfaceBrush = elevatedCardSurfaceBrush(colors, isFocused)
    val elevation = resolveRankCardElevation(isFocused, isDraggingSource, density)
    val borderColor = resolveRankCardBorderColor(isFocused, isLeader, isDraggingSource, colors)
    val borderWidth = if (isFocused) FOCUSED_BORDER_WIDTH_DP else DEFAULT_BORDER_WIDTH_DP
    val shadowAmbient = if (colors.isDark) DARK_AMBIENT_SHADOW_ALPHA else LIGHT_AMBIENT_SHADOW_ALPHA
    val shadowSpot = if (colors.isDark) DARK_SPOT_SHADOW_ALPHA else LIGHT_SPOT_SHADOW_ALPHA
    val topRimColor =
        Color.White.copy(alpha = if (colors.isDark) DARK_TOP_RIM_ALPHA else LIGHT_TOP_RIM_ALPHA)
    return alpha(if (isDraggingSource) DRAG_SOURCE_CARD_ALPHA else 1f)
        .shadow(
            elevation = elevation,
            shape = shape,
            ambientColor = Color.Black.copy(alpha = shadowAmbient),
            spotColor = Color.Black.copy(alpha = shadowSpot),
        )
        .clip(shape)
        .background(surfaceBrush)
        .border(borderWidth, borderColor, shape)
        .drawTopCardSpecularRim(
            enabled = !isDraggingSource,
            rimColor = topRimColor,
            borderWidth = borderWidth,
        )
        .drawLeftAccentBar(if (isFocused && !isDraggingSource) colors.accentBlue else null)
}

private fun rankCardA11yActions(
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    canTie: Boolean,
    isTiedWithAbove: Boolean,
    canExclude: Boolean,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onToggleTie: () -> Unit,
    onExclude: () -> Unit,
    onPlayMusic: (() -> Unit)? = null,
): List<CustomAccessibilityAction> = buildList {
    if (onPlayMusic != null) {
        add(
            CustomAccessibilityAction("Play in music app") {
                onPlayMusic()
                true
            }
        )
    }
    if (canMoveUp) {
        add(
            CustomAccessibilityAction("Move up") {
                onMoveUp()
                true
            }
        )
    }
    if (canMoveDown) {
        add(
            CustomAccessibilityAction("Move down") {
                onMoveDown()
                true
            }
        )
    }
    if (canTie) {
        val label = if (isTiedWithAbove) "Untie" else "Tie with above"
        add(
            CustomAccessibilityAction(label) {
                onToggleTie()
                true
            }
        )
    }
    if (canExclude) {
        add(
            CustomAccessibilityAction("Exclude from comparison") {
                onExclude()
                true
            }
        )
    }
}

private fun Modifier.reportCardBounds(
    entryId: String,
    dragController: RankBoardDragController,
): Modifier = onGloballyPositioned { coords ->
    val pos = coords.positionInRoot()
    dragController.reportCardBounds(
        entryId,
        CardRootBounds(pos.x, pos.y, coords.size.width, coords.size.height),
    )
}

@Composable
private fun RankDragGripHandle(
    entryId: String,
    isDragging: Boolean,
    dragController: RankBoardDragController,
) {
    val colors = LocalRocheColors.current
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.width(GRIP_HANDLE_WIDTH_DP)
                .heightIn(min = GRIP_HANDLE_MIN_HEIGHT_DP)
                .rankDirectDrag(entryId, dragController)
                .clearAndSetSemantics { testTag = "rank_drag_handle_$entryId" },
    ) {
        Canvas(modifier = Modifier.size(width = 10.dp, height = 18.dp)) {
            val r = 1.4.dp.toPx()
            val xs = listOf(size.width * 0.25f, size.width * 0.75f)
            val ys = listOf(size.height * 0.2f, size.height * 0.5f, size.height * 0.8f)
            val dotColor =
                if (isDragging) colors.accentBlue else colors.textMuted.copy(alpha = 0.85f)
            for (y in ys) {
                for (x in xs) {
                    drawCircle(color = dotColor, radius = r, center = Offset(x, y))
                }
            }
        }
    }
}

private data class RankCardTypographySpec(
    val titleSizeSp: Float,
    val titleLineHeightSp: Float,
    val titleMaxLines: Int,
    val subtitleSizeSp: Float,
    val itemSpacing: Dp,
    val showKindKicker: Boolean,
    val showSummary: Boolean,
)

private fun resolveRankCardTypographySpec(
    density: RankCardDensity,
    isCompactTied: Boolean,
): RankCardTypographySpec =
    when {
        isCompactTied -> COMPACT_TYPOGRAPHY
        density == RankCardDensity.HERO_DUEL -> HERO_DUEL_TYPOGRAPHY
        density == RankCardDensity.SHOWCASE -> SHOWCASE_TYPOGRAPHY
        else -> STACK_TYPOGRAPHY
    }

private fun formatCleanCandidateSummary(summary: String?): String? =
    summary
        ?.takeIf { it.isNotBlank() }
        ?.let(::stripInlineMathDelimiters)
        ?.replace(WHITESPACE_REGEX, " ")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

@Composable
private fun RankCandidateTextBlock(
    displayTitle: String,
    subtitle: String,
    kind: EntryKind,
    summary: String?,
    isFocused: Boolean,
    isCompactTied: Boolean,
    density: RankCardDensity,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val spec = resolveRankCardTypographySpec(density, isCompactTied)
    val cleanSummary =
        remember(summary, spec.showSummary) {
            if (spec.showSummary) formatCleanCandidateSummary(summary) else null
        }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(spec.itemSpacing)) {
        if (spec.showKindKicker) {
            RankCandidateKindKickerRow(kind = kind, isFocused = isFocused)
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = remember(displayTitle) { formatInlineMathAnnotated(displayTitle) },
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = spec.titleSizeSp.sp,
                lineHeight = spec.titleLineHeightSp.sp,
                fontWeight = FontWeight.Normal,
                maxLines = spec.titleMaxLines,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (isFocused && !spec.showKindKicker) {
                PlacingPillBadge()
            }
        }
        if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                color = colors.textSecondary,
                fontSize = spec.subtitleSizeSp.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (cleanSummary != null) {
            Text(
                text = cleanSummary,
                color = colors.textMuted,
                fontSize = 12.sp,
                lineHeight = 16.5.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun RankCandidateKindKickerRow(kind: EntryKind, isFocused: Boolean) {
    val colors = LocalRocheColors.current
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = kind.displayLabel.uppercase(),
            color = colors.accentVerdigris,
            fontFamily = FontFamily.Monospace,
            fontSize = 9.5.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.8.sp,
        )
        if (isFocused) {
            PlacingPillBadge()
        }
    }
}

@Composable
private fun PlacingPillBadge() {
    val colors = LocalRocheColors.current
    Box(
        modifier =
            Modifier.clip(RocheShapes.Pill)
                .background(colors.accentBlue.copy(alpha = 0.16f))
                .border(0.75.dp, colors.accentBlue.copy(alpha = 0.45f), RocheShapes.Pill)
                .padding(horizontal = 6.dp, vertical = 1.dp)
    ) {
        Text(
            text = "Placing",
            color = colors.accentBlue,
            fontFamily = FontFamily.Monospace,
            fontSize = 9.5.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun RankQuickTieButton(
    isTied: Boolean,
    title: String,
    onClick: () -> Unit,
    testTag: String,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Small
    val bg =
        if (isTied) {
            colors.accentEcru.copy(alpha = 0.18f)
        } else {
            colors.surfaceElevated.copy(alpha = 0.7f)
        }
    val border = if (isTied) colors.accentEcru.copy(alpha = 0.65f) else colors.border
    val tint = if (isTied) colors.accentEcru else colors.textSecondary
    val cleanTitle = remember(title) { stripInlineMathDelimiters(title) }
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.minimumInteractiveComponentSize()
                .clip(shape)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    contentDescription =
                        if (isTied) "Untie $cleanTitle" else "Tie $cleanTitle with above"
                }
                .testTag(testTag),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(34.dp).clip(shape).background(bg).border(1.dp, border, shape),
        ) {
            Text(
                text = "=",
                color = tint,
                fontFamily = FontFamily.Monospace,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

@Composable
private fun RankQuickExcludeButton(
    title: String,
    onClick: () -> Unit,
    testTag: String,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Small
    val cleanTitle = remember(title) { stripInlineMathDelimiters(title) }
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.minimumInteractiveComponentSize()
                .clip(shape)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    contentDescription = "Exclude $cleanTitle from comparison"
                }
                .testTag(testTag),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.size(32.dp)
                    .clip(shape)
                    .background(colors.surfaceElevated.copy(alpha = 0.5f))
                    .border(0.75.dp, colors.border.copy(alpha = 0.7f), shape),
        ) {
            Text(
                text = "×",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 15.sp,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

private fun Modifier.floatingDraggedCardModifier(
    drag: ActiveRankDragState,
    cardWidthDp: Dp,
    cardHeightDp: Dp,
    spacing: RankCardSpacingSpec,
    boardOriginProvider: () -> Offset,
    isFocused: Boolean,
    colors: RocheColors,
): Modifier {
    val shape = RocheShapes.Card
    return zIndex(FLOATING_CARD_Z_INDEX)
        .width(cardWidthDp)
        .heightIn(min = cardHeightDp)
        .graphicsLayer {
            val boardOrigin = boardOriginProvider()
            translationX = drag.startLeftInRoot - boardOrigin.x + drag.deltaX
            translationY = drag.startTopInRoot - boardOrigin.y + drag.deltaY
            scaleX = FLOATING_CARD_SCALE
            scaleY = FLOATING_CARD_SCALE
            shadowElevation = FLOATING_CARD_SHADOW_ELEVATION
            alpha = FLOATING_CARD_ALPHA
        }
        .clip(shape)
        .background(elevatedCardSurfaceBrush(colors, isFocused))
        .border(1.5.dp, colors.accentBlue, shape)
        .padding(
            start = spacing.startPad + GRIP_HANDLE_WIDTH_DP + spacing.gap,
            end = spacing.endPad,
            top = spacing.verticalPad,
            bottom = spacing.verticalPad,
        )
}

@Composable
internal fun FloatingDraggedRankCard(
    drag: ActiveRankDragState,
    boardOriginProvider: () -> Offset,
    isFocused: Boolean,
    density: RankCardDensity = RankCardDensity.STACK,
) {
    val colors = LocalRocheColors.current
    val localDensity = LocalDensity.current
    val cardWidthDp = with(localDensity) { drag.widthPx.toDp() }
    val cardHeightDp = with(localDensity) { drag.heightPx.toDp() }
    val spacing = resolveRankCardSpacingSpec(density, isCompactTied = false)
    val deArrow =
        rememberDeArrowUi(drag.candidate.url, drag.candidate.title, drag.candidate.thumbnailUrl)
    val artDims =
        resolveRankArtworkDimensions(
            kind = drag.candidate.kind,
            density = density,
            isCompactTied = false,
            narrowCard = cardWidthDp < NARROW_CARD_BREAKPOINT_DP,
        )
    Row(
        modifier =
            Modifier.floatingDraggedCardModifier(
                drag = drag,
                cardWidthDp = cardWidthDp,
                cardHeightDp = cardHeightDp,
                spacing = spacing,
                boardOriginProvider = boardOriginProvider,
                isFocused = isFocused,
                colors = colors,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing.gap),
    ) {
        RankCoverArtwork(
            thumbnailUrl = deArrow.primaryThumbnailUrl,
            fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
            preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
            kind = drag.candidate.kind,
            fallbackLabel = stripInlineMathDelimiters(deArrow.displayTitle),
            width = artDims.width,
            height = artDims.height,
            shape = artDims.shape,
            alignment = artDims.alignment,
            isEnriching = false,
            showPlayBadge = false,
        )
        RankCandidateTextBlock(
            displayTitle = deArrow.displayTitle,
            subtitle = drag.candidate.subtitle,
            kind = drag.candidate.kind,
            summary = drag.candidate.summary,
            isFocused = isFocused,
            isCompactTied = false,
            density = density,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
internal fun RankCoverArtwork(
    thumbnailUrl: String?,
    fallbackLabel: String,
    width: Dp,
    height: Dp,
    shape: Shape = RocheShapes.Small,
    kind: EntryKind = EntryKind.ARTICLE,
    alignment: Alignment = Alignment.Center,
    isEnriching: Boolean = false,
    showPlayBadge: Boolean = false,
    fallbackThumbnailUrl: String? = null,
    preferPrimaryPublicUrl: Boolean = false,
) {
    val colors = LocalRocheColors.current
    val imageState =
        rememberGridCoverState(
            thumbnailUrl = thumbnailUrl,
            fallbackThumbnailUrl = fallbackThumbnailUrl,
            preferPrimaryPublicUrl = preferPrimaryPublicUrl,
            contentScale = ContentScale.Crop,
        )
    val imageAlphaState =
        rememberImageFadeAlphaState(
            key = thumbnailUrl ?: fallbackThumbnailUrl ?: fallbackLabel,
            isLoaded = imageState.painter != null,
            skipFadeIn = imageState.skipFadeIn,
        )
    val showFallback =
        rememberShouldRenderImageFallback(
            imageAlphaState = imageAlphaState,
            isLoaded = imageState.painter != null,
            skipFadeIn = imageState.skipFadeIn,
        )
    RankCoverArtworkFrame(
        width = width,
        height = height,
        shape = shape,
        hasLoadedImage = imageState.painter != null,
        surfaceColor = colors.surfaceElevated,
        borderColor = colors.border.copy(alpha = 0.85f),
    ) {
        if (showFallback) {
            RankArtworkFallbackSlot(
                showShimmer = isEnriching || imageState.isLoading,
                kind = kind,
                fallbackLabel = fallbackLabel,
                isLarge = width >= 72.dp,
                alphaProvider = { (1f - imageAlphaState.value).coerceIn(0f, 1f) },
            )
        }
        val loadedPainter = imageState.painter
        if (loadedPainter != null) {
            Image(
                painter = loadedPainter,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alignment = alignment,
                modifier = Modifier.fillMaxSize().graphicsLayer { alpha = imageAlphaState.value },
            )
        }
        if (showPlayBadge) {
            RankArtworkPlayBadge(
                isLarge = width >= 72.dp,
                modifier = Modifier.align(Alignment.BottomEnd),
            )
        }
    }
}

@Composable
private fun RankCoverArtworkFrame(
    width: Dp,
    height: Dp,
    shape: Shape,
    hasLoadedImage: Boolean,
    surfaceColor: Color,
    borderColor: Color,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.size(width = width, height = height)
                .shadow(
                    elevation = if (hasLoadedImage) 3.dp else 0.dp,
                    shape = shape,
                    ambientColor = Color.Black.copy(alpha = 0.25f),
                    spotColor = Color.Black.copy(alpha = 0.30f),
                )
                .clip(shape)
                .background(surfaceColor)
                .border(0.85.dp, borderColor, shape),
        content = content,
    )
}

@Composable
private fun RankArtworkFallbackSlot(
    showShimmer: Boolean,
    kind: EntryKind,
    fallbackLabel: String,
    isLarge: Boolean,
    alphaProvider: () -> Float,
) {
    if (showShimmer) {
        ArtworkLoadingShimmer(modifier = Modifier.fillMaxSize())
    } else {
        RankArtworkFallbackPlate(
            kind = kind,
            fallbackLabel = fallbackLabel,
            isLarge = isLarge,
            alphaProvider = alphaProvider,
        )
    }
}

@Composable
private fun RankArtworkPlayBadge(isLarge: Boolean, modifier: Modifier = Modifier) {
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .padding(4.dp)
                .size(if (isLarge) 22.dp else 18.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.72f))
                .border(0.75.dp, Color.White.copy(alpha = 0.35f), CircleShape)
                .clearAndSetSemantics {},
    ) {
        Text(
            text = "▶",
            color = Color.White,
            fontSize = if (isLarge) 9.sp else 8.sp,
        )
    }
}

@Composable
private fun ArtworkLoadingShimmer(modifier: Modifier = Modifier) {
    val colors = LocalRocheColors.current
    val transition = rememberInfiniteTransition(label = "rank_art_shimmer")
    val progress by
        transition.animateFloat(
            initialValue = -0.6f,
            targetValue = 1.6f,
            animationSpec =
                infiniteRepeatable(
                    animation = tween(durationMillis = SHIMMER_DURATION_MS, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
            label = "rank_art_shimmer_x",
        )
    val base = colors.surfaceElevated
    val highlight =
        if (colors.isDark) {
            colors.textMuted.copy(alpha = 0.16f)
        } else {
            Color.White.copy(alpha = 0.72f)
        }
    Box(
        modifier =
            modifier.drawBehind {
                val band = size.width.coerceAtLeast(1f) * SHIMMER_BAND_FRACTION
                val centerX = progress * size.width
                drawRect(
                    brush =
                        Brush.linearGradient(
                            colors = listOf(base, highlight, base),
                            start = Offset(centerX - band, 0f),
                            end = Offset(centerX + band, size.height),
                        )
                )
            }
    )
}

@Composable
private fun RankArtworkFallbackPlate(
    kind: EntryKind,
    fallbackLabel: String,
    isLarge: Boolean,
    alphaProvider: () -> Float,
) {
    val colors = LocalRocheColors.current
    val monogram =
        remember(fallbackLabel) {
            fallbackLabel.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "▪"
        }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
        modifier =
            Modifier.fillMaxSize()
                .graphicsLayer { alpha = alphaProvider() }
                .background(
                    Brush.verticalGradient(
                        listOf(
                            colors.surfaceElevated,
                            colors.background.copy(alpha = 0.85f),
                        )
                    )
                )
                .clearAndSetSemantics {},
    ) {
        EntryKindGlyphIcon(
            kind = kind,
            tint = colors.textMuted.copy(alpha = 0.8f),
            size = if (isLarge) 24.dp else 16.dp,
        )
        if (isLarge) {
            Text(
                text = monogram,
                color = colors.textMuted,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 13.sp,
            )
        }
    }
}

@Composable
internal fun RankCoverThumb(
    thumbnailUrl: String?,
    fallbackLabel: String,
    size: Dp,
    kind: EntryKind = EntryKind.ARTICLE,
    isEnriching: Boolean = false,
    showPlayBadge: Boolean = false,
    fallbackThumbnailUrl: String? = null,
    preferPrimaryPublicUrl: Boolean = false,
) {
    val isCircular = kind == EntryKind.ARTIST || kind == EntryKind.CHANNEL
    val alignment =
        if (usesPortraitFocalAlignment(kind)) PORTRAIT_FOCAL_ALIGNMENT else Alignment.Center
    RankCoverArtwork(
        thumbnailUrl = thumbnailUrl,
        fallbackLabel = fallbackLabel,
        width = size,
        height = size,
        shape = if (isCircular) CircleShape else RocheShapes.Small,
        kind = kind,
        alignment = alignment,
        isEnriching = isEnriching,
        showPlayBadge = showPlayBadge,
        fallbackThumbnailUrl = fallbackThumbnailUrl,
        preferPrimaryPublicUrl = preferPrimaryPublicUrl,
    )
}

private const val DRAG_SOURCE_CARD_ALPHA = 0.25f
private const val FLOATING_CARD_Z_INDEX = 10f
private const val FLOATING_CARD_SCALE = 1.02f
private const val FLOATING_CARD_SHADOW_ELEVATION = 28f
private const val FLOATING_CARD_ALPHA = 0.98f
private const val SHIMMER_DURATION_MS = 1_150
private const val SHIMMER_BAND_FRACTION = 0.45f
private const val FOCUSED_BORDER_ALPHA = 0.72f
private const val LEADER_BORDER_ALPHA = 0.48f
private const val DEFAULT_BORDER_ALPHA = 0.92f
private const val DARK_AMBIENT_SHADOW_ALPHA = 0.45f
private const val LIGHT_AMBIENT_SHADOW_ALPHA = 0.16f
private const val DARK_SPOT_SHADOW_ALPHA = 0.55f
private const val LIGHT_SPOT_SHADOW_ALPHA = 0.20f
private const val DARK_TOP_RIM_ALPHA = 0.11f
private const val LIGHT_TOP_RIM_ALPHA = 0.65f
private val DARK_CARD_BORDER = Color(0xFF393631)
private val GRIP_HANDLE_WIDTH_DP = 24.dp
private val GRIP_HANDLE_MIN_HEIGHT_DP = 44.dp
private val NARROW_CARD_BREAKPOINT_DP = 310.dp
private val STACK_CONTROLS_BREAKPOINT_DP = 310.dp
private val SHOWCASE_STACK_CONTROLS_BREAKPOINT_DP = 360.dp
private val COMPACT_TIED_ART_DP = 42.dp
private val HERO_POSTER_WIDTH_DP = 84.dp
private val HERO_POSTER_HEIGHT_DP = 118.dp
private val HERO_NARROW_POSTER_WIDTH_DP = 68.dp
private val HERO_NARROW_POSTER_HEIGHT_DP = 96.dp
private val HERO_WIDE_WIDTH_DP = 118.dp
private val HERO_WIDE_HEIGHT_DP = 78.dp
private val HERO_NARROW_WIDE_WIDTH_DP = 96.dp
private val HERO_NARROW_WIDE_HEIGHT_DP = 64.dp
private val HERO_SQUARE_ART_DP = 102.dp
private val HERO_NARROW_SQUARE_ART_DP = 84.dp
private val SHOWCASE_POSTER_WIDTH_DP = 58.dp
private val SHOWCASE_POSTER_HEIGHT_DP = 82.dp
private val SHOWCASE_WIDE_WIDTH_DP = 92.dp
private val SHOWCASE_WIDE_HEIGHT_DP = 64.dp
private val SHOWCASE_SQUARE_ART_DP = 76.dp
private val STACK_POSTER_WIDTH_DP = 44.dp
private val STACK_POSTER_HEIGHT_DP = 62.dp
private val STACK_WIDE_WIDTH_DP = 58.dp
private val STACK_WIDE_HEIGHT_DP = 40.dp
private val STACK_SQUARE_ART_DP = 54.dp
private val FOCUSED_CARD_ELEVATION_DP = 8.dp
private val HERO_CARD_ELEVATION_DP = 6.dp
private val DEFAULT_CARD_ELEVATION_DP = 4.dp
private val FOCUSED_BORDER_WIDTH_DP = 1.25.dp
private val DEFAULT_BORDER_WIDTH_DP = 1.dp
private val CARD_RIM_INSET_DP = 12.dp
private val WHITESPACE_REGEX = Regex("\\s+")
private val COMPACT_TYPOGRAPHY =
    RankCardTypographySpec(
        titleSizeSp = 13.5f,
        titleLineHeightSp = 17f,
        titleMaxLines = 2,
        subtitleSizeSp = 11.5f,
        itemSpacing = 2.dp,
        showKindKicker = false,
        showSummary = false,
    )
private val HERO_DUEL_TYPOGRAPHY =
    RankCardTypographySpec(
        titleSizeSp = 18.5f,
        titleLineHeightSp = 23f,
        titleMaxLines = 3,
        subtitleSizeSp = 13f,
        itemSpacing = 4.dp,
        showKindKicker = true,
        showSummary = true,
    )
private val SHOWCASE_TYPOGRAPHY =
    RankCardTypographySpec(
        titleSizeSp = 16f,
        titleLineHeightSp = 20.5f,
        titleMaxLines = 2,
        subtitleSizeSp = 12f,
        itemSpacing = 2.dp,
        showKindKicker = true,
        showSummary = false,
    )
private val STACK_TYPOGRAPHY =
    RankCardTypographySpec(
        titleSizeSp = 14.5f,
        titleLineHeightSp = 19f,
        titleMaxLines = 2,
        subtitleSizeSp = 12f,
        itemSpacing = 2.dp,
        showKindKicker = false,
        showSummary = false,
    )
