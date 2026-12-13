package com.grayvines.roche.ui.queue

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheMetaPill
import com.grayvines.roche.ui.components.lazyGroupedCardRow
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheColors

internal const val AUDIO_UP_NEXT_KEY_PREFIX = "audio_up_next_"
private val HEADER_BOTTOM_SPACER = 8.dp
private val SECTION_BOTTOM_SPACER = 16.dp

internal fun audioUpNextItemKey(entryId: String): String = "$AUDIO_UP_NEXT_KEY_PREFIX$entryId"

@Suppress("LongParameterList")
internal fun LazyListScope.audioUpNextSectionItems(
    entries: List<InboxEntry>,
    activeAudioEntryId: String?,
    isAudioPlaying: Boolean,
    dragState: QueueDragReorderState,
    onAction: (MainAction) -> Unit,
    onRequestClear: () -> Unit,
    colors: RocheColors,
) {
    val displayEntries = dragState.resolveDisplayEntries(entries)
    val currentIds = displayEntries.map { it.id }
    val remainingLabel = formatQueueRemainingLabel(displayEntries)
    val playTargetId =
        activeAudioEntryId?.takeIf { id -> displayEntries.any { it.id == id } }
            ?: displayEntries.first().id

    item(key = "audio_up_next_head") {
        AudioUpNextSectionHeader(
            count = displayEntries.size,
            remainingLabel = remainingLabel,
            onPlay = {
                onAction(MainAction.PlayAudioEntry(entryId = playTargetId, openFullscreen = true))
            },
            onRequestClear = onRequestClear,
        )
        Spacer(modifier = Modifier.height(HEADER_BOTTOM_SPACER))
    }
    itemsIndexed(items = displayEntries, key = { _, item -> audioUpNextItemKey(item.id) }) {
        idx,
        item ->
        val isDragging = dragState.draggedEntryId == item.id
        AudioUpNextGroupedRow(
            index = idx,
            lastIndex = displayEntries.lastIndex,
            item = item,
            currentIds = currentIds,
            isActive = item.id == activeAudioEntryId,
            isAudioPlaying = isAudioPlaying,
            isDragging = isDragging,
            dragState = dragState,
            colors = colors,
            onAction = onAction,
            modifier =
                Modifier.fillMaxWidth()
                    .animateItem(
                        placementSpec =
                            if (isDragging) {
                                null
                            } else {
                                spring<IntOffset>(stiffness = Spring.StiffnessMediumLow)
                            }
                    ),
        )
    }
    item(key = "audio_up_next_spacer") { Spacer(modifier = Modifier.height(SECTION_BOTTOM_SPACER)) }
}

@Composable
@Suppress("LongParameterList")
private fun AudioUpNextGroupedRow(
    index: Int,
    lastIndex: Int,
    item: InboxEntry,
    currentIds: List<String>,
    isActive: Boolean,
    isAudioPlaying: Boolean,
    isDragging: Boolean,
    dragState: QueueDragReorderState,
    colors: RocheColors,
    onAction: (MainAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier =
            modifier
                .zIndex(if (isDragging) 1f else 0f)
                .graphicsLayer {
                    if (isDragging) {
                        translationY = dragState.dragOffsetY
                        shadowElevation = 8.dp.toPx()
                    }
                }
                .lazyGroupedCardRow(
                    isFirst = index == 0,
                    isLast = index == lastIndex,
                    surfaceColor = colors.surface,
                    borderColor = colors.border,
                )
    ) {
        if (index > 0) HorizontalDivider(color = colors.border, thickness = 1.dp)
        AudioUpNextEpisodeRow(
            position = index + 1,
            entry = item,
            isActive = isActive,
            isAudioPlaying = isAudioPlaying,
            canReorder = currentIds.size > 1,
            canMoveUp = index > 0,
            canMoveDown = index < lastIndex,
            isDragging = isDragging,
            dragState = dragState,
            rowTestTag = "queue_audio_up_next_row_${item.id}",
            moreTestTag = "queue_audio_up_next_more_${item.id}",
            onPlay = {
                onAction(MainAction.PlayAudioEntry(entryId = item.id, openFullscreen = true))
            },
            onMoveToTop = { onAction(MainAction.MoveQueueItemToTop(item.id)) },
            onMoveToEnd = { onAction(MainAction.MoveQueueItemToEnd(item.id)) },
            onMoveUp = {
                onAction(MainAction.ReorderQueue(moveItemInList(currentIds, index, index - 1)))
            },
            onMoveDown = {
                onAction(MainAction.ReorderQueue(moveItemInList(currentIds, index, index + 1)))
            },
            onRemove = { onAction(MainAction.RemoveFromQueue(item.id)) },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun AudioUpNextSectionHeader(
    count: Int,
    remainingLabel: String?,
    onPlay: () -> Unit,
    onRequestClear: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().testTag("audio_up_next_header"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AudioUpNextHeaderMeta(
            count = count,
            remainingLabel = remainingLabel,
            modifier = Modifier.weight(1f),
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HeaderActionButton(
                label = "Play",
                contentDescription = "Play Audio Up Next",
                style = RocheButtonStyle.PRIMARY,
                horizontalPadding = 12.dp,
                onClick = onPlay,
                modifier = Modifier.testTag("audio_up_next_play_btn"),
            )
            HeaderActionButton(
                label = "Clear",
                contentDescription = "Clear Audio Up Next",
                style = RocheButtonStyle.SECONDARY,
                horizontalPadding = 10.dp,
                onClick = onRequestClear,
                modifier = Modifier.testTag("audio_up_next_clear_btn"),
            )
        }
    }
}

@Composable
private fun AudioUpNextHeaderMeta(
    count: Int,
    remainingLabel: String?,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "AUDIO UP NEXT",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.8.sp,
                modifier = Modifier.semantics { heading() },
            )
            RocheMetaPill(text = count.toString(), textColor = colors.textSecondary)
        }
        if (remainingLabel != null) {
            Text(
                text = remainingLabel,
                color = colors.textSecondary,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                modifier = Modifier.testTag("audio_up_next_remaining_label"),
            )
        }
    }
}

@Composable
internal fun AudioUpNextClearConfirmDialog(
    episodeCount: Int,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val noun = if (episodeCount == 1) "episode" else "episodes"
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        title = {
            Text(
                text = "Clear Audio Up Next?",
                color = colors.textPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Text(
                text =
                    "Remove all $episodeCount queued $noun from Audio Up Next? " +
                        "You can undo right after clearing.",
                color = colors.textSecondary,
                fontSize = 13.5.sp,
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.testTag("audio_up_next_clear_confirm_btn"),
            ) {
                Text("Clear", color = colors.accentIndianRed, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("audio_up_next_clear_cancel_btn"),
            ) {
                Text("Cancel", color = colors.textSecondary)
            }
        },
    )
}
