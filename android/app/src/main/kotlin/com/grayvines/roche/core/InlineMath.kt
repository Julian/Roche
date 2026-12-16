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
import uniffi.roche_core_ffi.htmlContainsReaderMarkup
import uniffi.roche_core_ffi.mathNormalizeFeedPlainText
import uniffi.roche_core_ffi.mathNormalizePlainParagraphs
import uniffi.roche_core_ffi.mathNormalizePlainText
import uniffi.roche_core_ffi.mathNormalizeTitleText
import uniffi.roche_core_ffi.mathRenderInlineStyledRuns
import uniffi.roche_core_ffi.mathShouldHealUnnormalizedTitle
import uniffi.roche_core_ffi.mathStripInlineDelimiters

private const val SCRIPT_FONT_SCALE = 0.78f

/**
 * Normalizes an entry/item title for storage: preserves canonical attribute-free
 * `<i>`/`<b>`/`<sub>`/`<sup>` tags, strips other known HTML/JATS tags, decodes entities, and
 * preserves non-HTML angle brackets (`Vec<T>`, `x < y`) and inline `$...$` math.
 */
internal fun normalizeTitleText(raw: String): String = mathNormalizeTitleText(raw)

/**
 * Normalizes plain-only metadata text (feed titles, authors, chapter titles, plain summaries):
 * strips all known HTML/JATS tags, decodes entities, preserves non-HTML angle brackets (`Vec<T>`,
 * `x < y`) and `$...$` math, and collapses whitespace.
 */
internal fun normalizePlainText(raw: String): String = mathNormalizePlainText(raw)

/**
 * Normalizes plain-only feed metadata (feed titles, descriptions, authors) that may contain one
 * layer of double-encoded balanced safe HTML tags.
 */
internal fun normalizeFeedPlainText(raw: String): String = mathNormalizeFeedPlainText(raw)

/**
 * Normalizes multi-paragraph plain text while preserving `\n\n` paragraph breaks: splits on blank
 * lines, normalizes each paragraph with [normalizePlainText], and rejoins with `"\n\n"`.
 */
internal fun normalizePlainParagraphs(raw: String): String = mathNormalizePlainParagraphs(raw)

/**
 * Returns `true` when an unedited existing title should be healed to [candidateTitle] (via
 * `roche-core` shared title-healing rules).
 */
internal fun shouldHealUnnormalizedTitle(existingTitle: String, candidateTitle: String): Boolean =
    mathShouldHealUnnormalizedTitle(existingTitle, candidateTitle)

/**
 * Returns `true` when [raw] contains genuine structural or rich HTML markup (blocks, links, images,
 * MathML) rather than plain text with generics (`Vec<P>`, `Box<TR>`), math inequalities, or simple
 * inline formatting.
 */
internal fun containsReaderHtmlMarkup(raw: String): Boolean =
    '<' in raw && htmlContainsReaderMarkup(raw)

/**
 * Strips inline `$...$` / `$$...$$` LaTeX delimiters and known HTML/JATS tags into clean Unicode
 * text, decoding HTML entities while preserving currency (`$5 and $10`) and generics (`Vec<T>`).
 */
internal fun stripInlineMathDelimiters(text: String): String =
    if ('$' !in text && '<' !in text && '&' !in text) text else mathStripInlineDelimiters(text)

/**
 * Renders inline `$...$` / `$$...$$` LaTeX segments and safe HTML/JATS inline formatting tags
 * (`<i>`/`<em>`/`<cite>`, `<b>`/`<strong>`, `<sub>`, `<sup>`) into a styled Compose
 * [AnnotatedString] while decoding HTML entities and preserving currency and generics.
 */
internal fun formatInlineMathAnnotated(text: String): AnnotatedString {
    if ('$' !in text && '<' !in text && '&' !in text) return AnnotatedString(text)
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
