package com.grayvines.roche.data.settings

import kotlin.math.round

fun clampReaderFontScale(raw: Float): Float =
    if (!raw.isFinite()) {
        Settings.DEFAULT_READER_FONT_SCALE
    } else {
        (round(raw * READER_FONT_SCALE_STEPS_PER_UNIT) / READER_FONT_SCALE_STEPS_PER_UNIT).coerceIn(
            Settings.MIN_READER_FONT_SCALE,
            Settings.MAX_READER_FONT_SCALE,
        )
    }

fun stepReaderFontScale(current: Float, increase: Boolean): Float {
    val base = clampReaderFontScale(current)
    val delta = if (increase) Settings.READER_FONT_SCALE_STEP else -Settings.READER_FONT_SCALE_STEP
    return clampReaderFontScale(base + delta)
}

fun canDecreaseReaderFontScale(current: Float): Boolean =
    clampReaderFontScale(current) > Settings.MIN_READER_FONT_SCALE + READER_FONT_SCALE_EPSILON

fun canIncreaseReaderFontScale(current: Float): Boolean =
    clampReaderFontScale(current) < Settings.MAX_READER_FONT_SCALE - READER_FONT_SCALE_EPSILON

private const val READER_FONT_SCALE_STEPS_PER_UNIT = 20f
private const val READER_FONT_SCALE_EPSILON = 0.001f
