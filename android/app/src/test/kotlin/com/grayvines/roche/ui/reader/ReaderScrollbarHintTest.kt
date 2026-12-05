package com.grayvines.roche.ui.reader

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ReaderScrollbarHintTest {

    @Test
    fun `returns null when content fits in viewport`() {
        assertNull(
            computeScrollbarThumbGeometry(
                trackHeightPx = 1000f,
                viewportHeightPx = 1000f,
                estimatedContentHeightPx = 1000f,
                scrollFraction = 0f,
                minThumbHeightPx = 56f,
                verticalInsetPx = 16f,
            )
        )
        assertNull(
            computeScrollbarThumbGeometry(
                trackHeightPx = 1000f,
                viewportHeightPx = 1000f,
                estimatedContentHeightPx = 600f,
                scrollFraction = 0.5f,
                minThumbHeightPx = 56f,
                verticalInsetPx = 16f,
            )
        )
    }

    @Test
    fun `positions thumb proportionally within vertical insets`() {
        val top =
            computeScrollbarThumbGeometry(
                trackHeightPx = 1032f,
                viewportHeightPx = 1000f,
                estimatedContentHeightPx = 4000f,
                scrollFraction = 0f,
                minThumbHeightPx = 56f,
                verticalInsetPx = 16f,
            )
        assertNotNull(top)
        assertEquals(250f, top!!.heightPx, 0.01f)
        assertEquals(16f, top.topPx, 0.01f)

        val mid =
            computeScrollbarThumbGeometry(
                trackHeightPx = 1032f,
                viewportHeightPx = 1000f,
                estimatedContentHeightPx = 4000f,
                scrollFraction = 0.5f,
                minThumbHeightPx = 56f,
                verticalInsetPx = 16f,
            )
        assertNotNull(mid)
        assertEquals(16f + 375f, mid!!.topPx, 0.01f)

        val bottom =
            computeScrollbarThumbGeometry(
                trackHeightPx = 1032f,
                viewportHeightPx = 1000f,
                estimatedContentHeightPx = 4000f,
                scrollFraction = 1f,
                minThumbHeightPx = 56f,
                verticalInsetPx = 16f,
            )
        assertNotNull(bottom)
        assertEquals(1032f - 16f, bottom!!.topPx + bottom.heightPx, 0.01f)
    }

    @Test
    fun `enforces minimum thumb height on very long articles and clamps fraction`() {
        val longBottom =
            computeScrollbarThumbGeometry(
                trackHeightPx = 1032f,
                viewportHeightPx = 1000f,
                estimatedContentHeightPx = 100_000f,
                scrollFraction = 1.5f,
                minThumbHeightPx = 56f,
                verticalInsetPx = 16f,
            )
        assertNotNull(longBottom)
        assertEquals(56f, longBottom!!.heightPx, 0.01f)
        assertEquals(1032f - 16f, longBottom.topPx + longBottom.heightPx, 0.01f)
    }
}
