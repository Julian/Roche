package com.grayvines.roche.ui.queue

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatAudioDurationEstimate
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.ui.components.MoreDotsIcon
import com.grayvines.roche.ui.components.PodcastArtworkBox
import com.grayvines.roche.ui.components.RocheDropdownMenu
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheCornerRadius
import com.grayvines.roche.ui.theme.RocheShapes
import kotlin.math.roundToLong
import sh.calvin.reorderable.ReorderableCollectionItemScope

private const val SECONDS_PER_MINUTE = 60L
private const val MINUTES_PER_HOUR = 60L
private const val HALF_MINUTE_SECONDS = 30L
private const val COMPLETED_PROGRESS_THRESHOLD = 0.98
private val ROW_MIN_HEIGHT = 56.dp
private val ROW_START_PADDING = 10.dp
private val ROW_END_PADDING = 2.dp
private val ROW_VERTICAL_PADDING = 6.dp

internal fun computeEpisodeRemainingSeconds(entry: InboxEntry): Long? {
    val totalSeconds = parseDurationToSecondsLong(entry.duration) ?: return null
    val progress = entry.readProgress.coerceIn(0.0, 1.0)
    return if (entry.isFinished || progress >= COMPLETED_PROGRESS_THRESHOLD) {
        0L
    } else {
        (totalSeconds * (1.0 - progress)).roundToLong().coerceAtLeast(0L)
    }
}

internal fun formatQueueRemainingLabel(entries: List<InboxEntry>): String? {
    val remainingList = entries.mapNotNull(::computeEpisodeRemainingSeconds)
    if (remainingList.isEmpty()) return null
    val totalSeconds = remainingList.sum()
    return when {
        totalSeconds <= 0L -> "0m left"
        totalSeconds < SECONDS_PER_MINUTE -> "< 1m left"
        else -> "${formatMinutesAndHours(totalSeconds)} left"
    }
}

internal fun formatEpisodeQueueSubtitle(entry: InboxEntry): String {
    val remainingSecs = computeEpisodeRemainingSeconds(entry)
    val durationLabel =
        if (entry.readProgress > 0.0 && remainingSecs != null) {
            if (remainingSecs < SECONDS_PER_MINUTE) {
                "< 1m left"
            } else {
                "${formatMinutesAndHours(remainingSecs)} left"
            }
        } else {
            formatAudioDurationEstimate(entry.duration)
                ?: entry.duration?.trim()?.takeIf { it.isNotEmpty() }
        }
    return listOfNotNull(
            stripInlineMathDelimiters(entry.feedTitle).takeIf { it.isNotBlank() },
            durationLabel,
        )
        .joinToString(" · ")
}

private fun formatMinutesAndHours(totalSeconds: Long): String {
    val totalMinutes = (totalSeconds + HALF_MINUTE_SECONDS) / SECONDS_PER_MINUTE
    return if (totalMinutes >= MINUTES_PER_HOUR) {
        val hours = totalMinutes / MINUTES_PER_HOUR
        val mins = totalMinutes % MINUTES_PER_HOUR
        if (mins == 0L) "${hours}h" else "${hours}h ${mins}m"
    } else {
        "${totalMinutes}m"
    }
}

@Composable
internal fun AudioUpNextEpisodeRow(
    position: Int,
    entry: InboxEntry,
    isActive: Boolean,
    isAudioPlaying: Boolean,
    canReorder: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    isDragging: Boolean,
    dragState: QueueDragReorderState?,
    rowTestTag: String,
    moreTestTag: String,
    onPlay: () -> Unit,
    onMoveToTop: () -> Unit,
    onMoveToEnd: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    reorderScope: ReorderableCollectionItemScope? = null,
) {
    val colors = LocalRocheColors.current
    val subtitle = formatEpisodeQueueSubtitle(entry)
    val a11yActions =
        buildAudioUpNextA11yActions(
            canMoveUp,
            canMoveDown,
            onMoveUp,
            onMoveDown,
            onMoveToTop,
            onMoveToEnd,
            onRemove,
        )
    Row(
        modifier =
            modifier.audioUpNextRowModifier(
                isActive = isActive,
                isAudioPlaying = isAudioPlaying,
                isDragging = isDragging,
                dragBg = colors.surfaceElevated,
                a11yActions = a11yActions,
                rowTestTag = rowTestTag,
                onPlay = onPlay,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AudioUpNextLeadContent(
            position = position,
            entry = entry,
            subtitle = subtitle,
            isActive = isActive,
            isAudioPlaying = isAudioPlaying,
            modifier =
                Modifier.weight(1f).queueRowLongPressModifier(canReorder, dragState, reorderScope),
        )
        if (canReorder && dragState != null && reorderScope != null) {
            with(reorderScope) { QueueDragGripHandle(entry.id, isDragging, dragState) }
        }
        AudioUpNextRowOverflowMenu(
            entryId = entry.id,
            entryTitle = entry.title,
            moreTestTag = moreTestTag,
            canMoveUp = canMoveUp,
            canMoveDown = canMoveDown,
            showStepMoves = canReorder && dragState == null,
            onPlay = onPlay,
            onMoveUp = onMoveUp,
            onMoveDown = onMoveDown,
            onMoveToTop = onMoveToTop,
            onMoveToEnd = onMoveToEnd,
            onRemove = onRemove,
        )
    }
}

@Composable
private fun AudioUpNextLeadContent(
    position: Int,
    entry: InboxEntry,
    subtitle: String,
    isActive: Boolean,
    isAudioPlaying: Boolean,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AudioUpNextPositionBadge(position, isActive, isAudioPlaying)
        PodcastArtworkBox(entry = entry, size = 40.dp, cornerRadius = RocheCornerRadius.Micro)
        AudioUpNextTitleColumn(entry.title, subtitle, isActive, Modifier.weight(1f))
    }
}

private fun Modifier.queueRowLongPressModifier(
    canReorder: Boolean,
    dragState: QueueDragReorderState?,
    reorderScope: ReorderableCollectionItemScope?,
): Modifier =
    if (canReorder && dragState != null && reorderScope != null) {
        with(reorderScope) {
            longPressDraggableHandle(
                onDragStarted = { dragState.onDragStarted() },
                onDragStopped = { dragState.onDragStopped() },
            )
        }
    } else {
        this
    }

private fun Modifier.audioUpNextRowModifier(
    isActive: Boolean,
    isAudioPlaying: Boolean,
    isDragging: Boolean,
    dragBg: Color,
    a11yActions: List<CustomAccessibilityAction>,
    rowTestTag: String,
    onPlay: () -> Unit,
): Modifier {
    val activeStateDesc = if (isAudioPlaying) "Currently playing" else "Paused in player"
    return heightIn(min = ROW_MIN_HEIGHT)
        .clip(RocheShapes.Control)
        .background(if (isDragging) dragBg else Color.Transparent)
        .clickable(onClick = onPlay)
        .semantics {
            role = Role.Button
            if (isActive) {
                stateDescription = activeStateDesc
            }
            customActions = a11yActions
        }
        .padding(
            start = ROW_START_PADDING,
            end = ROW_END_PADDING,
            top = ROW_VERTICAL_PADDING,
            bottom = ROW_VERTICAL_PADDING,
        )
        .testTag(rowTestTag)
}

@Composable
private fun AudioUpNextTitleColumn(
    title: String,
    subtitle: String,
    isActive: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = remember(title) { formatInlineMathAnnotated(title) },
            color = if (isActive) colors.accentBlue else colors.textPrimary,
            fontSize = 13.5.sp,
            fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (subtitle.isNotEmpty()) {
            Text(
                text = subtitle,
                color = colors.textMuted,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun AudioUpNextPositionBadge(
    position: Int,
    isActive: Boolean,
    isAudioPlaying: Boolean,
) {
    val colors = LocalRocheColors.current
    if (isActive) {
        Text(
            text = if (isAudioPlaying) "▶" else "❚❚",
            color = colors.accentBlue,
            fontSize = 11.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(min = 18.dp).clearAndSetSemantics {},
        )
    } else {
        Text(
            text = "$position",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(min = 18.dp),
        )
    }
}

@Composable
private fun AudioUpNextRowOverflowMenu(
    entryId: String,
    entryTitle: String,
    moreTestTag: String,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    showStepMoves: Boolean,
    onPlay: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onMoveToTop: () -> Unit,
    onMoveToEnd: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = LocalRocheColors.current
    var showMenu by rememberSaveable(entryId) { mutableStateOf(false) }
    Box {
        RocheIconActionButton(
            contentDescription =
                "Episode queue options for ${stripInlineMathDelimiters(entryTitle)}",
            outlined = false,
            onClick = { showMenu = true },
            modifier = Modifier.testTag(moreTestTag),
        ) {
            MoreDotsIcon(tint = colors.textSecondary, size = 16.dp)
        }
        RocheDropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
            DropdownMenuItem(
                text = { Text("Play Now") },
                onClick = {
                    showMenu = false
                    onPlay()
                },
            )
            AudioUpNextMoveMenuItems(
                canMoveUp = canMoveUp,
                canMoveDown = canMoveDown,
                showStepMoves = showStepMoves,
                onDismiss = { showMenu = false },
                onMoveUp = onMoveUp,
                onMoveDown = onMoveDown,
                onMoveToTop = onMoveToTop,
                onMoveToEnd = onMoveToEnd,
            )
            DropdownMenuItem(
                text = { Text("Remove from Up Next", color = colors.accentIndianRed) },
                onClick = {
                    showMenu = false
                    onRemove()
                },
            )
        }
    }
}

@Composable
private fun AudioUpNextMoveMenuItems(
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    showStepMoves: Boolean,
    onDismiss: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onMoveToTop: () -> Unit,
    onMoveToEnd: () -> Unit,
) {
    if (showStepMoves && canMoveUp) {
        DropdownMenuItem(
            text = { Text("Move Up") },
            onClick = {
                onDismiss()
                onMoveUp()
            },
        )
    }
    if (showStepMoves && canMoveDown) {
        DropdownMenuItem(
            text = { Text("Move Down") },
            onClick = {
                onDismiss()
                onMoveDown()
            },
        )
    }
    if (canMoveUp) {
        DropdownMenuItem(
            text = { Text("Move to Top") },
            onClick = {
                onDismiss()
                onMoveToTop()
            },
        )
    }
    if (canMoveDown) {
        DropdownMenuItem(
            text = { Text("Move to End") },
            onClick = {
                onDismiss()
                onMoveToEnd()
            },
        )
    }
}

private fun buildAudioUpNextA11yActions(
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onMoveToTop: () -> Unit,
    onMoveToEnd: () -> Unit,
    onRemove: () -> Unit,
): List<CustomAccessibilityAction> = buildList {
    if (canMoveUp) {
        add(
            CustomAccessibilityAction("Move up in Up Next") {
                onMoveUp()
                true
            }
        )
        add(
            CustomAccessibilityAction("Move to top of Up Next") {
                onMoveToTop()
                true
            }
        )
    }
    if (canMoveDown) {
        add(
            CustomAccessibilityAction("Move down in Up Next") {
                onMoveDown()
                true
            }
        )
        add(
            CustomAccessibilityAction("Move to end of Up Next") {
                onMoveToEnd()
                true
            }
        )
    }
    add(
        CustomAccessibilityAction("Remove from Up Next") {
            onRemove()
            true
        }
    )
}
