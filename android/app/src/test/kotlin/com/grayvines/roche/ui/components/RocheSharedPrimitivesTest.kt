package com.grayvines.roche.ui.components

import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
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
    fun `formatLoadMoreLabel formats loading, remaining count, and plain fallback`() {
        assertEquals(
            "Loading…",
            formatLoadMoreLabel("Load More", remaining = 15, isLoadingMore = true),
        )
        assertEquals(
            "Load More (15 remaining)",
            formatLoadMoreLabel("Load More", remaining = 15, isLoadingMore = false),
        )
        assertEquals(
            "Show more (3 remaining)",
            formatLoadMoreLabel("Show more", remaining = 3, isLoadingMore = false),
        )
        assertEquals(
            "Load More",
            formatLoadMoreLabel("Load More", remaining = 0, isLoadingMore = false),
        )
    }
}
