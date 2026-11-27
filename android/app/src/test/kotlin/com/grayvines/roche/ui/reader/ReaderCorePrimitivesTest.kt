package com.grayvines.roche.ui.reader

import androidx.compose.ui.unit.dp
import com.grayvines.roche.reader.ArticleBlock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ReaderCorePrimitivesTest {
    @Test
    fun `splitPlainTextParagraphs trims blanks and splits on double newlines`() {
        assertEquals(emptyList<String>(), splitPlainTextParagraphs(null))
        assertEquals(emptyList<String>(), splitPlainTextParagraphs("   \n\n  "))
        val raw =
            listOf("  First paragraph. ", "", " Second paragraph.\nLine two.  ")
                .joinToString(separator = "\n\n")
        assertEquals(
            listOf("First paragraph.", "Second paragraph.\nLine two."),
            splitPlainTextParagraphs(raw),
        )
    }

    @Test
    fun `resolveReaderAnchorBlockIndex resolves exact anchors and prose prefix fallback`() {
        val parsed =
            ParsedArticleBlocksState(
                blocks = emptyList(),
                isParsing = false,
                anchorBlockIndices = mapOf("fn-1" to 4, "section-two" to 9),
            )
        assertEquals(4, resolveReaderAnchorBlockIndex("fn-1", parsed))
        assertEquals(9, resolveReaderAnchorBlockIndex("prose-section-two", parsed))
        assertNull(resolveReaderAnchorBlockIndex("missing", parsed))
    }

    @Test
    fun `resolveInlineImageCaption prefers plain caption and strips html fallback`() {
        val plainBlock =
            ArticleBlock.ImageBlock(
                url = "https://example.com/a.png",
                alt = "Diagram",
                captionPlainText = "Plain caption",
                captionHtml = "<em>Ignored</em>",
            )
        val htmlBlock =
            ArticleBlock.ImageBlock(
                url = "https://example.com/b.png",
                alt = "Chart",
                captionPlainText = null,
                captionHtml = "Figure <strong>2</strong> &amp; notes",
            )
        val emptyBlock =
            ArticleBlock.ImageBlock(
                url = "https://example.com/c.png",
                alt = null,
                captionPlainText = null,
                captionHtml = null,
            )
        assertEquals("Plain caption", resolveInlineImageCaption(plainBlock))
        assertEquals("Figure 2 & notes", resolveInlineImageCaption(htmlBlock))
        assertNull(resolveInlineImageCaption(emptyBlock))
    }

    @Test
    fun `resolveReaderHorizontalPadding adapts prose and pdf margins across widths`() {
        assertEquals(18.dp, resolveReaderHorizontalPadding(maxWidth = 390.dp, isPdf = false))
        assertEquals(28.dp, resolveReaderHorizontalPadding(maxWidth = 510.dp, isPdf = false))
        assertEquals(24.dp, resolveReaderHorizontalPadding(maxWidth = 530.dp, isPdf = false))
        assertEquals(140.dp, resolveReaderHorizontalPadding(maxWidth = 800.dp, isPdf = false))
        assertEquals(8.dp, resolveReaderHorizontalPadding(maxWidth = 390.dp, isPdf = true))
        assertEquals(16.dp, resolveReaderHorizontalPadding(maxWidth = 600.dp, isPdf = true))
        assertEquals(24.dp, resolveReaderHorizontalPadding(maxWidth = 730.dp, isPdf = true))
        assertEquals(40.dp, resolveReaderHorizontalPadding(maxWidth = 800.dp, isPdf = true))
    }
}
