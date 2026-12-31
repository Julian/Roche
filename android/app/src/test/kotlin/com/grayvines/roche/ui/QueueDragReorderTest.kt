package com.grayvines.roche.ui

import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.queue.QueueDragReorderCoordinator
import com.grayvines.roche.ui.queue.applyVisibleQueueReorder
import com.grayvines.roche.ui.queue.audioUpNextItemKey
import com.grayvines.roche.ui.queue.moveItemInList
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class QueueDragReorderTest {
    @Test
    fun `applyVisibleQueueReorder moves visible items while preserving hidden and concurrent entries`() {
        assertEquals(
            listOf("c", "a", "b"),
            applyVisibleQueueReorder(listOf("a", "b", "c"), listOf("c", "a", "b")),
        )
        assertEquals(
            listOf("b", "hidden", "a"),
            applyVisibleQueueReorder(listOf("a", "hidden", "b"), listOf("b", "a")),
        )
        assertEquals(
            listOf("b", "a", "added"),
            applyVisibleQueueReorder(listOf("a", "b", "added"), listOf("b", "a")),
        )
        assertEquals(
            listOf("c", "a"),
            applyVisibleQueueReorder(listOf("a", "c"), listOf("c", "removed", "a")),
        )
        assertEquals(
            listOf("a", "b"),
            applyVisibleQueueReorder(listOf("a", "b"), listOf("a", "a")),
        )
    }

    @Test
    fun `moveItemInList moves entries cleanly and clamps out-of-range targets`() {
        assertEquals(listOf("b", "c", "a"), moveItemInList(listOf("a", "b", "c"), 0, 2))
        assertEquals(listOf("c", "a", "b"), moveItemInList(listOf("a", "b", "c"), 2, 0))
        assertEquals(listOf("a", "c", "b"), moveItemInList(listOf("a", "b", "c"), 1, 99))
        assertEquals(listOf("a", "b", "c"), moveItemInList(listOf("a", "b", "c"), 1, 1))
        assertEquals(listOf("a", "b", "c"), moveItemInList(listOf("a", "b", "c"), -1, 1))
    }

    @Test
    fun `QueueDragReorderCoordinator tracks prefixed keys ignores non-queue items and commits on stop`() {
        val entries = listOf(queueEntry("a"), queueEntry("b"), queueEntry("c"))
        val commits = mutableListOf<List<String>>()
        var grabHaptics = 0
        var moveHaptics = 0
        val coordinator =
            QueueDragReorderCoordinator(
                getSourceEntries = { entries },
                onCommitReorder = { commits.add(it) },
                onHapticGrab = { grabHaptics++ },
                onHapticMove = { moveHaptics++ },
                keyForEntry = ::audioUpNextItemKey,
            )

        // Moves before onDragStarted are ignored.
        assertFalse(coordinator.onMoveKeys(audioUpNextItemKey("a"), audioUpNextItemKey("c")))
        assertEquals(0, moveHaptics)
        assertEquals(
            listOf("a", "b", "c"),
            coordinator.resolveDisplayEntries(entries).map { it.id },
        )

        coordinator.onDragStarted()
        assertEquals(1, grabHaptics)
        assertFalse(coordinator.onMoveKeys(audioUpNextItemKey("a"), "audio_up_next_head"))
        assertTrue(coordinator.onMoveKeys(audioUpNextItemKey("a"), audioUpNextItemKey("c")))
        assertEquals(1, moveHaptics)
        assertEquals(
            listOf("b", "c", "a"),
            coordinator.resolveDisplayEntries(entries).map { it.id },
        )
        // Duplicate onDragStarted while already dragging is a no-op and preserves initialOrderIds.
        coordinator.onDragStarted()
        assertEquals(1, grabHaptics)
        assertTrue(commits.isEmpty())

        coordinator.onDragStopped()
        assertEquals(listOf(listOf("b", "c", "a")), commits)
        // Moves after onDragStopped are ignored.
        assertFalse(coordinator.onMoveKeys(audioUpNextItemKey("b"), audioUpNextItemKey("a")))
        assertEquals(1, moveHaptics)
        // Optimistic order stays until external source catches up or diverges in membership.
        assertEquals(
            listOf("b", "c", "a"),
            coordinator.resolveDisplayEntries(entries).map { it.id },
        )
        val committedEntries = listOf(queueEntry("b"), queueEntry("c"), queueEntry("a"))
        coordinator.syncWithExternalEntries(committedEntries)
        assertEquals(
            listOf("a", "b", "c"),
            coordinator.resolveDisplayEntries(entries).map { it.id },
        )
    }

    private fun queueEntry(id: String): InboxEntry =
        InboxEntry(
            id = id,
            feedId = "feed-1",
            feedTitle = "Podcast",
            title = "Episode $id",
            url = "https://example.com/$id",
            author = null,
            summary = "",
            contentText = null,
            contentHtml = null,
            contentType = ContentType.AUDIO,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = null,
            createdAt = "2026-01-01T00:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
            tags = emptyList(),
        )
}
