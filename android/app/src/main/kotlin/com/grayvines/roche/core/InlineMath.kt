package com.grayvines.roche.core

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import uniffi.roche_core_ffi.FfiMathScript
import uniffi.roche_core_ffi.FfiStyledMathRun
import uniffi.roche_core_ffi.mathRenderInlineStyledRuns
import uniffi.roche_core_ffi.mathStripInlineDelimiters

private const val SCRIPT_FONT_SCALE = 0.78f

/**
 * Strips inline `$...$` / `$$...$$` LaTeX delimiters and balanced attribute-free `<sub>`/`<sup>`
 * tags into clean Unicode text (safe for currency like `$5 and $10`).
 */
internal fun stripInlineMathDelimiters(text: String): String =
    if ('$' !in text && '<' !in text) text else mathStripInlineDelimiters(text)

/**
 * Renders inline `$...$` / `$$...$$` LaTeX segments and balanced attribute-free `<sub>`/`<sup>`
 * tags into a styled Compose [AnnotatedString] with italic math variables, upright operators,
 * Unicode symbols, and super/subscripts.
 */
internal fun formatInlineMathAnnotated(text: String): AnnotatedString {
    if ('$' !in text && '<' !in text) return AnnotatedString(text)
    return buildAnnotatedString {
        for (run in mathRenderInlineStyledRuns(text)) {
            if (run.text.isEmpty()) continue
            val style = run.toSpanStyle()
            if (style != null) {
                val start = length
                append(run.text)
                addStyle(style, start, length)
            } else {
                append(run.text)
            }
        }
    }
}

private fun FfiStyledMathRun.toSpanStyle(): SpanStyle? {
    val fontStyle = if (italic) FontStyle.Italic else null
    val fontWeight = if (bold) FontWeight.Bold else null
    val baselineShift =
        when (script) {
            FfiMathScript.NORMAL -> null
            FfiMathScript.SUBSCRIPT -> BaselineShift.Subscript
            FfiMathScript.SUPERSCRIPT -> BaselineShift.Superscript
        }
    if (fontStyle == null && fontWeight == null && baselineShift == null) return null
    return SpanStyle(
        fontSize = if (baselineShift != null) SCRIPT_FONT_SCALE.em else TextUnit.Unspecified,
        fontWeight = fontWeight,
        fontStyle = fontStyle,
        baselineShift = baselineShift,
    )
}
