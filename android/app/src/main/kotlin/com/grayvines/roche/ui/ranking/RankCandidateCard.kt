package com.grayvines.roche.ui.ranking

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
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
import com.grayvines.roche.ranking.RankClusterCandidate
import com.grayvines.roche.ui.components.DeArrowUiResult
import com.grayvines.roche.ui.components.drawLeftAccentBar
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.components.rememberEntryThumbnailPainter
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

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
    onPlayMusic: (() -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    val deArrow = rememberDeArrowUi(candidate.url, candidate.title, candidate.thumbnailUrl)
    val canTie = itemIndexInBucket > 0 || bucketIndex > 0
    val isTiedWithAbove = itemIndexInBucket > 0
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
    val cardDragMod =
        if (allowDirectCardDrag) {
            Modifier.rankDirectDrag(candidate.entryId, dragController)
        } else {
            Modifier.rankLongPressDrag(candidate.entryId, dragController)
        }
    BoxWithConstraints(
        modifier =
            modifier
                .rankCardChrome(isFocused, isDraggingSource, colors)
                .reportCardBounds(candidate.entryId, dragController)
                .then(cardDragMod)
                .semantics { customActions = cardA11yActions }
                .testTag("rank_candidate_$flatIndex")
    ) {
        val stackControls = (canTie || canExclude) && (isCompactTied || maxWidth < 356.dp)
        RankCandidateCardBody(
            candidate = candidate,
            deArrow = deArrow,
            flatIndex = flatIndex,
            isFocused = isFocused,
            isCompactTied = isCompactTied,
            stackControls = stackControls,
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

@Composable
private fun RankCandidateCardBody(
    candidate: RankClusterCandidate,
    deArrow: DeArrowUiResult,
    flatIndex: Int,
    isFocused: Boolean,
    isCompactTied: Boolean,
    stackControls: Boolean,
    onPlayMusic: (() -> Unit)?,
    dragHandle: @Composable () -> Unit,
    trailingControls: @Composable () -> Unit,
) {
    val startPad = if (isCompactTied) 5.dp else 7.dp
    val endPad = if (isCompactTied) 7.dp else 9.dp
    val gap = if (isCompactTied) 7.dp else 9.dp
    val thumbSize = if (isCompactTied) 38.dp else 44.dp
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .padding(start = startPad, end = endPad, top = 9.dp, bottom = 9.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(gap),
        ) {
            dragHandle()
            RankCandidateContentRow(
                candidate = candidate,
                deArrow = deArrow,
                flatIndex = flatIndex,
                isFocused = isFocused,
                isCompactTied = isCompactTied,
                gap = gap,
                thumbSize = thumbSize,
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

@Composable
private fun RankCandidateContentRow(
    candidate: RankClusterCandidate,
    deArrow: DeArrowUiResult,
    flatIndex: Int,
    isFocused: Boolean,
    isCompactTied: Boolean,
    gap: Dp,
    thumbSize: Dp,
    onPlayMusic: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val cleanTitle =
        remember(deArrow.displayTitle) { stripInlineMathDelimiters(deArrow.displayTitle) }
    val contentClickModifier =
        if (onPlayMusic != null) {
            Modifier.minimumInteractiveComponentSize()
                .clip(RocheShapes.Control)
                .clickable(
                    role = Role.Button,
                    onClickLabel = "Play $cleanTitle in music app",
                    onClick = onPlayMusic,
                )
                .testTag("rank_candidate_play_$flatIndex")
        } else {
            Modifier
        }
    Row(
        modifier = modifier.then(contentClickModifier),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(gap),
    ) {
        RankCoverThumb(
            thumbnailUrl = deArrow.primaryThumbnailUrl,
            fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
            preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
            fallbackLabel = cleanTitle,
            size = thumbSize,
            showPlayBadge = onPlayMusic != null,
        )
        RankCandidateTextBlock(
            displayTitle = deArrow.displayTitle,
            subtitle = candidate.subtitle,
            isFocused = isFocused,
            isCompactTied = isCompactTied,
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
    Row(
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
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

private fun Modifier.rankCardChrome(
    isFocused: Boolean,
    isDraggingSource: Boolean,
    colors: RocheColors,
): Modifier {
    val shape = RocheShapes.Card
    val borderColor =
        when {
            isDraggingSource -> colors.accentBlue
            isFocused -> colors.accentBlue.copy(alpha = 0.65f)
            else -> colors.border
        }
    return alpha(if (isDraggingSource) DRAG_SOURCE_CARD_ALPHA else 1f)
        .clip(shape)
        .background(colors.background)
        .border(1.dp, borderColor, shape)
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
            Modifier.minimumInteractiveComponentSize()
                .rankDirectDrag(entryId, dragController)
                .clearAndSetSemantics { testTag = "rank_drag_handle_$entryId" },
    ) {
        Canvas(modifier = Modifier.size(width = 12.dp, height = 18.dp)) {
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

@Composable
private fun RankCandidateTextBlock(
    displayTitle: String,
    subtitle: String,
    isFocused: Boolean,
    isCompactTied: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val titleSize = if (isCompactTied) 13.5.sp else 14.5.sp
    val titleLineHeight = if (isCompactTied) 17.sp else 19.sp
    val titleMaxLines = 2
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = remember(displayTitle) { formatInlineMathAnnotated(displayTitle) },
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = titleSize,
                lineHeight = titleLineHeight,
                fontWeight = FontWeight.Normal,
                maxLines = titleMaxLines,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (isFocused) {
                PlacingPillBadge()
            }
        }
        if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                color = colors.textSecondary,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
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
                .padding(horizontal = 6.dp, vertical = 1.dp)
    ) {
        Text(
            text = "Placing",
            color = colors.accentBlue,
            fontFamily = FontFamily.Monospace,
            fontSize = 9.5.sp,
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
    val shape = RocheShapes.Control
    val bg = if (isTied) colors.accentEcru.copy(alpha = 0.16f) else Color.Transparent
    val border = if (isTied) colors.accentEcru.copy(alpha = 0.55f) else Color.Transparent
    val tint = if (isTied) colors.accentEcru else colors.textMuted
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
    val shape = RocheShapes.Control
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
            modifier = Modifier.size(32.dp).clip(shape),
        ) {
            Text(
                text = "×",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 16.sp,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

@Composable
internal fun FloatingDraggedRankCard(
    drag: ActiveRankDragState,
    boardOriginProvider: () -> Offset,
    isFocused: Boolean,
) {
    val colors = LocalRocheColors.current
    val density = LocalDensity.current
    val cardWidthDp = with(density) { drag.widthPx.toDp() }
    val shape = RocheShapes.Card
    val deArrow =
        rememberDeArrowUi(drag.candidate.url, drag.candidate.title, drag.candidate.thumbnailUrl)
    Row(
        modifier =
            Modifier.zIndex(10f)
                .width(cardWidthDp)
                .graphicsLayer {
                    val boardOrigin = boardOriginProvider()
                    translationX = drag.startLeftInRoot - boardOrigin.x + drag.deltaX
                    translationY = drag.startTopInRoot - boardOrigin.y + drag.deltaY
                    scaleX = 1.02f
                    scaleY = 1.02f
                    shadowElevation = 20f
                    alpha = 0.96f
                }
                .clip(shape)
                .background(colors.surfaceElevated)
                .border(1.5.dp, colors.accentBlue, shape)
                .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        RankCoverThumb(
            thumbnailUrl = deArrow.primaryThumbnailUrl,
            fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
            preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
            fallbackLabel = stripInlineMathDelimiters(deArrow.displayTitle),
            size = 44.dp,
        )
        RankCandidateTextBlock(
            displayTitle = deArrow.displayTitle,
            subtitle = drag.candidate.subtitle,
            isFocused = isFocused,
            isCompactTied = false,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
internal fun RankCoverThumb(
    thumbnailUrl: String?,
    fallbackLabel: String,
    size: Dp,
    showPlayBadge: Boolean = false,
    fallbackThumbnailUrl: String? = null,
    preferPrimaryPublicUrl: Boolean = false,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Small
    val painter =
        rememberEntryThumbnailPainter(
            thumbnailUrl = thumbnailUrl,
            fallbackThumbnailUrl = fallbackThumbnailUrl,
            preferPrimaryPublicUrl = preferPrimaryPublicUrl,
        )
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.size(size)
                .clip(shape)
                .background(colors.surfaceElevated)
                .border(1.dp, colors.border, shape),
    ) {
        if (painter != null) {
            Image(
                painter = painter,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(
                text = fallbackLabel.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "▪",
                color = colors.textMuted,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 15.sp,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
        if (showPlayBadge) {
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier.align(Alignment.BottomEnd)
                        .padding(3.dp)
                        .size(16.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.65f))
                        .clearAndSetSemantics {},
            ) {
                Text(text = "▶", color = Color.White, fontSize = 8.sp)
            }
        }
    }
}

private const val DRAG_SOURCE_CARD_ALPHA = 0.25f
