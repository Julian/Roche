package com.grayvines.roche.data.settings

import kotlin.math.roundToInt
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReaderFontScaleSettingsTest {

    @Test
    fun `default reader font scale is 125 percent`() {
        assertEquals(1.25f, Settings.DEFAULT_READER_FONT_SCALE, 0.0001f)
        assertEquals(Settings.DEFAULT_READER_FONT_SCALE, Settings().readerFontScale, 0.0001f)
    }

    @Test
    fun `clamped enforces widened bounds rounding and non-finite fallback`() {
        assertEquals(
            Settings.MIN_READER_FONT_SCALE,
            Settings(readerFontScale = 0.50f).clamped().readerFontScale,
            0.0001f,
        )
        assertEquals(
            Settings.MAX_READER_FONT_SCALE,
            Settings(readerFontScale = 3.00f).clamped().readerFontScale,
            0.0001f,
        )
        assertEquals(
            1.25f,
            Settings(readerFontScale = 1.249f).clamped().readerFontScale,
            0.0001f,
        )
        assertEquals(
            1.75f,
            Settings(readerFontScale = 1.75f).clamped().readerFontScale,
            0.0001f,
        )
        assertEquals(
            Settings.DEFAULT_READER_FONT_SCALE,
            Settings(readerFontScale = Float.NaN).clamped().readerFontScale,
            0.0001f,
        )
        assertEquals(
            Settings.DEFAULT_READER_FONT_SCALE,
            Settings(readerFontScale = Float.POSITIVE_INFINITY).clamped().readerFontScale,
            0.0001f,
        )
        assertEquals(
            Settings.DEFAULT_READER_FONT_SCALE,
            Settings(readerFontScale = Float.NEGATIVE_INFINITY).clamped().readerFontScale,
            0.0001f,
        )
    }

    @Test
    fun `stepping round-trips cleanly through 125 percent without drift`() {
        val upward = mutableListOf(Settings.MIN_READER_FONT_SCALE)
        while (canIncreaseReaderFontScale(upward.last())) {
            upward.add(stepReaderFontScale(upward.last(), increase = true))
        }
        assertEquals(Settings.MAX_READER_FONT_SCALE, upward.last(), 0.0001f)
        assertTrue(upward.any { (it * 100f).roundToInt() == 100 })
        assertTrue(upward.any { (it * 100f).roundToInt() == 125 })

        val downward = mutableListOf(Settings.MAX_READER_FONT_SCALE)
        while (canDecreaseReaderFontScale(downward.last())) {
            downward.add(stepReaderFontScale(downward.last(), increase = false))
        }
        assertEquals(Settings.MIN_READER_FONT_SCALE, downward.last(), 0.0001f)
        assertEquals(upward.reversed(), downward)

        var fromLegacyDefault = 1.00f
        repeat(5) { fromLegacyDefault = stepReaderFontScale(fromLegacyDefault, increase = true) }
        assertEquals(Settings.DEFAULT_READER_FONT_SCALE, fromLegacyDefault, 0.0001f)
    }

    @Test
    fun `boundary guards match min default and max`() {
        assertFalse(canDecreaseReaderFontScale(Settings.MIN_READER_FONT_SCALE))
        assertTrue(canIncreaseReaderFontScale(Settings.MIN_READER_FONT_SCALE))

        assertTrue(canDecreaseReaderFontScale(Settings.DEFAULT_READER_FONT_SCALE))
        assertTrue(canIncreaseReaderFontScale(Settings.DEFAULT_READER_FONT_SCALE))

        assertTrue(canDecreaseReaderFontScale(Settings.MAX_READER_FONT_SCALE))
        assertFalse(canIncreaseReaderFontScale(Settings.MAX_READER_FONT_SCALE))
    }
}
