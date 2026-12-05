package com.grayvines.roche.ui.components

import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RocheSharedPrimitivesTest {
    @Test
    fun `formatIntegerCount formats counts with US thousands separators`() {
        assertEquals("0", formatIntegerCount(0))
        assertEquals("42", formatIntegerCount(42))
        assertEquals("1,234", formatIntegerCount(1234))
        assertEquals("1,000,000", formatIntegerCount(1_000_000))
    }

    @Test
    fun `formatRelativeTimeAgo formats elapsed buckets and handles invalid or future inputs`() {
        val now = Instant.parse("2026-11-27T12:00:00Z")
        assertEquals("Never", formatRelativeTimeAgo(null, fallback = "Never", now = now))
        assertEquals(
            "recently",
            formatRelativeTimeAgo("not-an-iso", fallback = "recently", now = now),
        )
        assertEquals("just now", formatRelativeTimeAgo("2026-11-27T12:05:00Z", "Never", now = now))
        assertEquals("just now", formatRelativeTimeAgo("2026-11-27T11:59:30Z", "Never", now = now))
        assertEquals("12m ago", formatRelativeTimeAgo("2026-11-27T11:48:00Z", "Never", now = now))
        assertEquals("3h ago", formatRelativeTimeAgo("2026-11-27T09:00:00Z", "Never", now = now))
        assertEquals("2d ago", formatRelativeTimeAgo("2026-11-25T11:00:00Z", "Never", now = now))
    }

    @Test
    fun `shouldAutoLoadMore triggers near end of list and respects loading and hasMore guards`() {
        assertFalse(
            shouldAutoLoadMore(-1, totalItemsCount = 0, hasMore = true, isLoadingMore = false)
        )
        assertFalse(
            shouldAutoLoadMore(-1, totalItemsCount = 10, hasMore = true, isLoadingMore = false)
        )
        assertFalse(
            shouldAutoLoadMore(19, totalItemsCount = 20, hasMore = false, isLoadingMore = false)
        )
        assertFalse(
            shouldAutoLoadMore(19, totalItemsCount = 20, hasMore = true, isLoadingMore = true)
        )
        assertFalse(
            shouldAutoLoadMore(
                13,
                totalItemsCount = 20,
                hasMore = true,
                isLoadingMore = false,
                prefetchThreshold = 5,
            )
        )
        assertTrue(
            shouldAutoLoadMore(
                14,
                totalItemsCount = 20,
                hasMore = true,
                isLoadingMore = false,
                prefetchThreshold = 5,
            )
        )
        assertTrue(
            shouldAutoLoadMore(
                2,
                totalItemsCount = 3,
                hasMore = true,
                isLoadingMore = false,
                prefetchThreshold = 5,
            )
        )
    }

    @Test
    fun `shouldAutoLoadMoreScroll handles unmeasured short viewport and threshold boundaries`() {
        assertFalse(
            shouldAutoLoadMoreScroll(
                scrollValue = 0,
                maxValue = Int.MAX_VALUE,
                hasMore = true,
                isLoadingMore = false,
            )
        )
        assertTrue(
            shouldAutoLoadMoreScroll(
                scrollValue = 0,
                maxValue = 0,
                hasMore = true,
                isLoadingMore = false,
            )
        )
        assertFalse(
            shouldAutoLoadMoreScroll(
                scrollValue = 759,
                maxValue = 1000,
                hasMore = true,
                isLoadingMore = false,
                prefetchThresholdPx = 240,
            )
        )
        assertTrue(
            shouldAutoLoadMoreScroll(
                scrollValue = 760,
                maxValue = 1000,
                hasMore = true,
                isLoadingMore = false,
                prefetchThresholdPx = 240,
            )
        )
        assertFalse(
            shouldAutoLoadMoreScroll(
                scrollValue = 1000,
                maxValue = 1000,
                hasMore = false,
                isLoadingMore = false,
            )
        )
    }
}
