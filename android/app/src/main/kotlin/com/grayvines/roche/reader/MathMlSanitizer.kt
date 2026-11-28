@file:Suppress("MatchingDeclarationName")

package com.grayvines.roche.reader

import java.util.Locale
import org.jsoup.nodes.Element
import org.jsoup.safety.Safelist

private const val TAG_MATH = "math"
private const val TAG_MO = "mo"
private const val TAG_MSPACE = "mspace"
private const val TAG_MFRAC = "mfrac"
private const val ATTR_MATHVARIANT = "mathvariant"
private const val ATTR_ACCENT = "accent"
private const val ATTR_ACCENTUNDER = "accentunder"
private const val ATTR_COLUMNALIGN = "columnalign"
private const val ATTR_ROWALIGN = "rowalign"
private const val ATTR_WIDTH = "width"
private const val ATTR_LSPACE = "lspace"
private const val ATTR_RSPACE = "rspace"
private const val ATTR_LINETHICKNESS = "linethickness"

private const val MAX_ALIGN_ATTR_LEN = 64
private const val MAX_LENGTH_ATTR_LEN = 16
private const val MAX_MATHML_SPAN = 32
private const val MIN_EM_LENGTH = -4.0f
private const val MAX_EM_LENGTH = 12.0f
private const val MIN_PX_LENGTH = -32.0f
private const val MAX_PX_LENGTH = 96.0f
private const val MAX_PCT_LENGTH = 300.0f

private val WHITESPACE_SPLIT = Regex("""\s+""")
private val ASCII_DECIMAL_REGEX = Regex("""^[+-]?(?:\d+(?:\.\d*)?|\.\d+)$""")

private val MATHML_ATTR_TAG_MARKERS =
    arrayOf(
        "<$TAG_MATH",
        "<mi",
        "<mn",
        "<$TAG_MO",
        "<mtext",
        "<mstyle",
        "<$TAG_MSPACE",
        "<$TAG_MFRAC",
        "<mover",
        "<munder",
        "<munderover",
        "<mtable",
        "<mtr",
        "<mtd",
    )

private val SAFE_MATHML_TAGS =
    arrayOf(
        TAG_MATH,
        "mi",
        "mn",
        TAG_MO,
        "mtext",
        TAG_MSPACE,
        "mrow",
        "msup",
        "msub",
        "msubsup",
        TAG_MFRAC,
        "msqrt",
        "mroot",
        "mover",
        "munder",
        "munderover",
        "mtable",
        "mtr",
        "mtd",
        "mstyle",
        "mpadded",
        "semantics",
    )

private val MATHML_ELEMENT_SELECTOR = SAFE_MATHML_TAGS.joinToString(", ")

private val VALID_DISPLAY_VALUES = setOf("block", "inline")
private val VALID_MATHVARIANTS =
    setOf(
        "normal",
        "bold",
        "italic",
        "bold-italic",
        "double-struck",
        "script",
        "fraktur",
        "sans-serif",
        "monospace",
    )
private val VALID_BOOL_ATTRS =
    setOf(
        "stretchy",
        "fence",
        "separator",
        ATTR_ACCENT,
        ATTR_ACCENTUNDER,
        "largeop",
        "movablelimits",
        "symmetric",
    )
private val VALID_BOOL_VALUES = setOf("true", "false")
private val VALID_COLUMNALIGN = setOf("left", "center", "right")
private val VALID_ROWALIGN = setOf("top", "bottom", "center", "baseline", "axis")
private val LENGTH_ATTRS = setOf(ATTR_WIDTH, ATTR_LSPACE, ATTR_RSPACE, ATTR_LINETHICKNESS)
private val LENGTH_ALLOWED_TAGS = setOf(TAG_MSPACE, TAG_MO, TAG_MFRAC)
private val NAMED_MATHML_LENGTHS =
    setOf(
        "thin",
        "medium",
        "thick",
        "verythinmathspace",
        "thinmathspace",
        "mediummathspace",
        "thickmathspace",
        "verythickmathspace",
        "0",
    )
private val MATHML_LENGTH_UNITS = listOf("em", "ex", "px", "pt", "%")

internal fun addSafeMathMl(safelist: Safelist): Safelist =
    safelist
        .addTags(*SAFE_MATHML_TAGS)
        .addAttributes(TAG_MATH, "display")
        .addAttributes("mi", ATTR_MATHVARIANT)
        .addAttributes("mn", ATTR_MATHVARIANT)
        .addAttributes("mtext", ATTR_MATHVARIANT)
        .addAttributes("mstyle", ATTR_MATHVARIANT)
        .addAttributes(
            TAG_MO,
            ATTR_MATHVARIANT,
            "stretchy",
            ATTR_LSPACE,
            ATTR_RSPACE,
            "fence",
            "separator",
            ATTR_ACCENT,
            "largeop",
            "movablelimits",
            "symmetric",
        )
        .addAttributes(TAG_MSPACE, ATTR_WIDTH)
        .addAttributes(TAG_MFRAC, ATTR_LINETHICKNESS)
        .addAttributes("mover", ATTR_ACCENT)
        .addAttributes("munder", ATTR_ACCENTUNDER)
        .addAttributes("munderover", ATTR_ACCENT, ATTR_ACCENTUNDER)
        .addAttributes("mtable", ATTR_COLUMNALIGN, ATTR_ROWALIGN)
        .addAttributes("mtr", ATTR_COLUMNALIGN, ATTR_ROWALIGN)
        .addAttributes("mtd", ATTR_COLUMNALIGN, ATTR_ROWALIGN, "columnspan", "rowspan")

internal fun containsMathMlAttrTag(html: String): Boolean =
    html.contains("<m", ignoreCase = true) &&
        MATHML_ATTR_TAG_MARKERS.any { html.contains(it, ignoreCase = true) }

internal fun sanitizeMathMlAttributes(root: Element) {
    for (el in root.select(MATHML_ELEMENT_SELECTOR)) {
        sanitizeSingleMathMlElement(el)
    }
}

private fun sanitizeSingleMathMlElement(el: Element) {
    val tag = el.normalName()
    val attrs = el.attributes().asList()
    for (attr in attrs) {
        val key = attr.key.lowercase(Locale.ROOT)
        if (key == "id") continue
        val filtered = filterMathMlAttr(tag, key, attr.value)
        if (filtered != null) {
            el.attr(attr.key, filtered)
        } else {
            el.removeAttr(attr.key)
        }
    }
}

private fun filterMathMlAttr(tag: String, attrName: String, rawValue: String): String? {
    val trimmed = rawValue.trim()
    val lower = trimmed.lowercase(Locale.ROOT)
    return when {
        attrName == "display" && tag == TAG_MATH -> lower.takeIf { it in VALID_DISPLAY_VALUES }
        attrName == ATTR_MATHVARIANT -> lower.takeIf { it in VALID_MATHVARIANTS }
        attrName in VALID_BOOL_ATTRS -> lower.takeIf { it in VALID_BOOL_VALUES }
        attrName == ATTR_COLUMNALIGN -> filterAlignmentList(trimmed, VALID_COLUMNALIGN)
        attrName == ATTR_ROWALIGN -> filterAlignmentList(trimmed, VALID_ROWALIGN)
        attrName == "columnspan" || attrName == "rowspan" ->
            trimmed.toIntOrNull()?.takeIf { it in 1..MAX_MATHML_SPAN }?.toString()
        attrName in LENGTH_ATTRS -> filterMathMlLength(tag, trimmed)
        else -> null
    }
}

private fun filterAlignmentList(trimmed: String, allowed: Set<String>): String? {
    val validLength = trimmed.isNotEmpty() && trimmed.length <= MAX_ALIGN_ATTR_LEN
    val validTokens =
        validLength && trimmed.split(WHITESPACE_SPLIT).all { token -> token in allowed }
    return trimmed.takeIf { validTokens }
}

private fun filterMathMlLength(tag: String, trimmed: String): String? {
    if (tag !in LENGTH_ALLOWED_TAGS) return null
    val allowed = trimmed in NAMED_MATHML_LENGTHS || isSafeNumericMathMlLength(trimmed)
    return trimmed.takeIf { allowed }
}

private fun isSafeNumericMathMlLength(trimmed: String): Boolean {
    if (trimmed.isEmpty() || trimmed.length > MAX_LENGTH_ATTR_LEN) return false
    val unit = MATHML_LENGTH_UNITS.firstOrNull { trimmed.endsWith(it) } ?: return false
    val numStr = trimmed.dropLast(unit.length)
    val parsed = if (ASCII_DECIMAL_REGEX.matches(numStr)) numStr.toFloatOrNull() else null
    val finite = parsed != null && parsed.isFinite()
    return finite &&
        when (unit) {
            "em",
            "ex" -> parsed in MIN_EM_LENGTH..MAX_EM_LENGTH
            "px",
            "pt" -> parsed in MIN_PX_LENGTH..MAX_PX_LENGTH
            "%" -> parsed in 0.0f..MAX_PCT_LENGTH
            else -> false
        }
}
