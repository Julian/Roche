package com.grayvines.roche.ui.queue

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.ui.components.DragHandleIcon
import com.grayvines.roche.ui.theme.LocalRocheColors
import sh.calvin.reorderable.ReorderableCollectionItemScope
import sh.calvin.reorderable.ReorderableLazyListState
import sh.calvin.reorderable.rememberReorderableLazyListState

internal fun moveItemInList(ids: List<String>, fromIndex: Int, toIndex: Int): List<String> {
    if (ids.size <= 1) return ids
    if (fromIndex !in ids.indices) return ids
    val clampedTarget = toIndex.coerceIn(0, ids.lastIndex)
    if (fromIndex == clampedTarget) return ids
    val next = ids.toMutableList()
    val moved = next.removeAt(fromIndex)
    next.add(clampedTarget, moved)
    return next
}

internal class QueueDragReorderCoordinator(
    private val getSourceEntries: () -> List<InboxEntry>,
    private val onCommitReorder: (List<String>) -> Unit,
    private val onHapticGrab: () -> Unit,
    private val onHapticMove: () -> Unit,
    private val keyForEntry: (String) -> Any = { it },
) {
    private var isDragging by mutableStateOf(false)
    private var workingOrderIds by mutableStateOf<List<String>?>(null)
    private var initialOrderIds: List<String>? = null

    fun resolveDisplayEntries(sourceEntries: List<InboxEntry>): List<InboxEntry> {
        val activeOrder = workingOrderIds ?: return sourceEntries
        val byId = sourceEntries.associateBy { it.id }
        val ordered = activeOrder.mapNotNull { byId[it] }
        return if (ordered.size == sourceEntries.size) ordered else sourceEntries
    }

    fun syncWithExternalEntries(sourceEntries: List<InboxEntry>) {
        if (isDragging) return
        val pending = workingOrderIds ?: return
        val sourceIds = sourceEntries.map { it.id }
        if (sourceIds == pending || sourceIds.toSet() != pending.toSet()) {
            workingOrderIds = null
        }
    }

    fun onDragStarted() {
        if (isDragging) return
        val currentIds = resolveDisplayEntries(getSourceEntries()).map { it.id }
        if (currentIds.size < 2) return
        isDragging = true
        initialOrderIds = currentIds
        workingOrderIds = currentIds
        onHapticGrab()
    }

    fun onMoveKeys(fromKey: Any, toKey: Any): Boolean {
        if (!isDragging) return false
        val order = workingOrderIds ?: resolveDisplayEntries(getSourceEntries()).map { it.id }
        val fromIndex = order.indexOfFirst { keyForEntry(it) == fromKey }
        val toIndex = order.indexOfFirst { keyForEntry(it) == toKey }
        if (fromIndex < 0 || toIndex < 0 || fromIndex == toIndex) return false
        workingOrderIds = moveItemInList(order, fromIndex, toIndex)
        onHapticMove()
        return true
    }

    fun onDragStopped() {
        if (!isDragging) return
        val finalOrder = workingOrderIds
        val startOrder = initialOrderIds
        isDragging = false
        initialOrderIds = null
        if (finalOrder != null && startOrder != null && finalOrder != startOrder) {
            onCommitReorder(finalOrder)
        } else {
            workingOrderIds = null
        }
    }

    fun reset() {
        isDragging = false
        initialOrderIds = null
        workingOrderIds = null
    }
}

internal class QueueDragReorderState(
    val reorderableState: ReorderableLazyListState,
    private val coordinator: QueueDragReorderCoordinator,
) {
    fun resolveDisplayEntries(sourceEntries: List<InboxEntry>): List<InboxEntry> =
        coordinator.resolveDisplayEntries(sourceEntries)

    fun onDragStarted() = coordinator.onDragStarted()

    fun onDragStopped() = coordinator.onDragStopped()
}

@Composable
internal fun rememberQueueDragReorderState(
    listState: LazyListState,
    entries: List<InboxEntry>,
    onCommitReorder: (List<String>) -> Unit,
    keyForEntry: (String) -> Any = { it },
): QueueDragReorderState {
    val haptic = LocalHapticFeedback.current
    val currentEntries by rememberUpdatedState(entries)
    val currentOnCommit by rememberUpdatedState(onCommitReorder)
    val currentKeyForEntry by rememberUpdatedState(keyForEntry)
    val coordinator =
        remember(listState, haptic) {
            QueueDragReorderCoordinator(
                getSourceEntries = { currentEntries },
                onCommitReorder = { orderedIds -> currentOnCommit(orderedIds) },
                onHapticGrab = { haptic.performHapticFeedback(HapticFeedbackType.LongPress) },
                onHapticMove = { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) },
                keyForEntry = { entryId -> currentKeyForEntry(entryId) },
            )
        }
    val reorderableState =
        rememberReorderableLazyListState(lazyListState = listState) { from, to ->
            coordinator.onMoveKeys(from.key, to.key)
        }
    LaunchedEffect(entries) { coordinator.syncWithExternalEntries(entries) }
    DisposableEffect(coordinator) { onDispose { coordinator.reset() } }
    return remember(reorderableState, coordinator) {
        QueueDragReorderState(reorderableState = reorderableState, coordinator = coordinator)
    }
}

@Composable
internal fun ReorderableCollectionItemScope.QueueDragGripHandle(
    entryId: String,
    isDragging: Boolean,
    dragState: QueueDragReorderState,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val currentDragState by rememberUpdatedState(dragState)
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .minimumInteractiveComponentSize()
                .draggableHandle(
                    onDragStarted = { currentDragState.onDragStarted() },
                    onDragStopped = { currentDragState.onDragStopped() },
                )
                .clearAndSetSemantics {}
                .testTag("queue_drag_handle_$entryId"),
    ) {
        DragHandleIcon(
            tint = if (isDragging) colors.accentBlue else colors.textMuted,
            size = 18.dp,
        )
    }
}
