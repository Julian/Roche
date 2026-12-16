package com.grayvines.roche.core

import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class InlineMathTest {
    @Test
    fun `stripInlineMathDelimiters formats latex cleanly and preserves currency`() {
        val paperTitle =
            """On the recently proposed ${'$'}o(n \log n)${'$'} integer multiplication algorithm"""
        assertEquals(
            "On the recently proposed o(n log n) integer multiplication algorithm",
            stripInlineMathDelimiters(paperTitle),
        )
        val currency = """Costs ${'$'}5 and ${'$'}10 per seat"""
        assertEquals(currency, stripInlineMathDelimiters(currency))
        val bounds = """Bounds ${'$'}x \in \mathbb{R}${'$'} and ${'$'}p \geq 17${'$'}"""
        assertEquals("Bounds x ∈ ℝ and p ≥ 17", stripInlineMathDelimiters(bounds))
    }

    @Test
    fun `formatInlineMathAnnotated italicizes math variables and strips dollars`() {
        val annotated =
            formatInlineMathAnnotated("""Proposed ${'$'}o(n \log n)${'$'} multiplication""")
        assertEquals("Proposed o(n log n) multiplication", annotated.text)
        assertTrue(annotated.spanStyles.any { it.item.fontStyle == FontStyle.Italic })
    }

    @Test
    fun `inline math handles escaped dollars, fractions, accents, fences, and bare operators`() {
        // Escaped \$ must not pair with a later $x$
        val escaped = formatInlineMathAnnotated("""Price \${'$'}5 and ${'$'}x${'$'}""")
        assertEquals("Price \$5 and x", escaped.text)
        assertTrue(
            escaped.spanStyles.any {
                it.item.fontStyle == FontStyle.Italic &&
                    escaped.text.substring(it.start, it.end) == "x"
            }
        )

        // Fractions, accents, fences
        assertEquals(
            "Ratio a+1/b and ⟨x̃,n̂⟩",
            stripInlineMathDelimiters(
                """Ratio ${'$'}\frac{a+1}{b}${'$'} and ${'$'}\langle\tilde{x}, \hat{n}\rangle${'$'}"""
            ),
        )
        assertEquals(
            "⌊n/2⌋",
            stripInlineMathDelimiters("""${'$'}\lfloor\frac{n}{2}\rfloor${'$'}"""),
        )

        // Bare named operator `log` renders upright while variables stay italic
        val bareOp = formatInlineMathAnnotated("""${'$'}o(n log n)${'$'}""")
        assertEquals("o(n log n)", bareOp.text)
        val italicSlices =
            bareOp.spanStyles
                .filter { it.item.fontStyle == FontStyle.Italic }
                .map { bareOp.text.substring(it.start, it.end) }
        assertTrue("o" in italicSlices)
        assertTrue("n" in italicSlices)
        assertTrue(italicSlices.none { "log" in it })
    }

    @Test
    fun `named operator spacing handles accented bases and tight binary operators`() {
        assertEquals(
            "x\u0302 log n and y\u0303 log n and z\u0304 log n and v\u20D7 log n",
            stripInlineMathDelimiters(
                """${'$'}\hat{x}\log n${'$'} and ${'$'}\tilde{y}\log n${'$'} and """ +
                    """${'$'}\bar{z}\log n${'$'} and ${'$'}\vec{v}\log n${'$'}"""
            ),
        )
        assertEquals(
            "sgn(x)+rank(A)+tr(B)",
            stripInlineMathDelimiters("""${'$'}\sgn(x)+\rank(A)+\tr(B)${'$'}"""),
        )
    }

    @Test
    fun `inline sub and sup tags render as styled scripts and strip cleanly`() {
        val title = "Measuring CO<sub>2</sub> and 10<sup>6</sup> stars"
        val annotated = formatInlineMathAnnotated(title)
        assertEquals("Measuring CO2 and 106 stars", annotated.text)
        assertTrue(
            annotated.spanStyles.any {
                it.item.baselineShift == BaselineShift.Subscript &&
                    annotated.text.substring(it.start, it.end) == "2"
            }
        )
        assertTrue(
            annotated.spanStyles.any {
                it.item.baselineShift == BaselineShift.Superscript &&
                    annotated.text.substring(it.start, it.end) == "6"
            }
        )
        assertEquals("Measuring CO2 and 106 stars", stripInlineMathDelimiters(title))

        // Attributed known tags render styled scripts, unclosed known tags strip, and unknown tags
        // stay literal.
        val mixed = formatInlineMathAnnotated("""<sub class="x">2</sub> <sub>unclosed <Markup>""")
        assertEquals("2 unclosed <Markup>", mixed.text)
        assertTrue(
            mixed.spanStyles.any {
                it.item.baselineShift == BaselineShift.Subscript &&
                    mixed.text.substring(it.start, it.end) == "2"
            }
        )
    }

    @Test
    fun `formatInlineMathAnnotated preserves combined latex scripts, italic, and bold styles`() {
        val annotated =
            formatInlineMathAnnotated(
                """Field ${'$'}\mathbb{F}_2^m${'$'} and ${'$'}\mathbf{v}${'$'}"""
            )
        assertEquals("Field 𝔽2m and v", annotated.text)
        assertTrue(
            annotated.spanStyles.any {
                it.item.baselineShift == BaselineShift.Subscript &&
                    annotated.text.substring(it.start, it.end) == "2"
            }
        )
        assertTrue(
            annotated.spanStyles.any {
                it.item.baselineShift == BaselineShift.Superscript &&
                    it.item.fontStyle == FontStyle.Italic &&
                    annotated.text.substring(it.start, it.end) == "m"
            }
        )
        assertTrue(
            annotated.spanStyles.any {
                it.item.fontWeight == FontWeight.Bold &&
                    annotated.text.substring(it.start, it.end) == "v"
            }
        )
    }

    @Test
    fun `formatInlineMathAnnotated spaces normal-script commas, binary ops, and escaped dollars in scripts`() {
        assertEquals(
            "⟨x̃, n̂⟩ and lcm(a, b)",
            formatInlineMathAnnotated(
                    """${'$'}\langle\tilde{x}, \hat{n}\rangle${'$'} and ${'$'}\lcm(a, b)${'$'}"""
                )
                .text,
        )
        assertEquals(
            "a × b and c ± d",
            formatInlineMathAnnotated("""${'$'}a \times b${'$'} and ${'$'}c \pm d${'$'}""").text,
        )
        assertEquals("ai,j", formatInlineMathAnnotated("""${'$'}a_{i,j}${'$'}""").text)

        val subDollar = formatInlineMathAnnotated("""Price <sub>\${'$'}5</sub>""")
        assertEquals("Price \$5", subDollar.text)
        assertTrue(
            subDollar.spanStyles.any {
                it.item.baselineShift == BaselineShift.Subscript &&
                    subDollar.text.substring(it.start, it.end) == "\$5"
            }
        )
    }
}
