package com.grayvines.roche.reader

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import com.grayvines.roche.core.cleanSearchSnippetText
import com.grayvines.roche.data.sanitizeSnippetExcerpt
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.reader.resolveReaderHtmlBody
import com.grayvines.roche.ui.reader.splitPlainTextParagraphs
import com.grayvines.roche.ui.search.FTS_HIGHLIGHT_END
import com.grayvines.roche.ui.search.FTS_HIGHLIGHT_START
import com.grayvines.roche.ui.search.buildHighlightedSearchSnippet
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReaderHtmlMathAndSnippetTest {
    @Test
    fun `resolveReaderHtmlBody keeps plain math, generics, and entities out of HTML pipeline`() {
        assertNull(resolveReaderHtmlBody(sampleEntry(summary = "\$x < y\$ and \$z > w\$")))
        assertNull(resolveReaderHtmlBody(sampleEntry(summary = "Using Vec<T> and Option<U>")))
        assertNull(
            resolveReaderHtmlBody(sampleEntry(summary = "Generics Vec<P>, Box<TR>, Arc<UL>"))
        )
        assertNull(resolveReaderHtmlBody(sampleEntry(summary = "R&D report &mdash; 2026")))
        assertNull(resolveReaderHtmlBody(sampleEntry(summary = "In <i>Nature</i>, H<sub>2</sub>O")))

        assertEquals(
            "<p>Hello</p>",
            resolveReaderHtmlBody(sampleEntry(summary = "<p>Hello</p>")),
        )
        assertNotNull(
            resolveReaderHtmlBody(
                sampleEntry(summary = """Read <a href="https://example.org">more</a>""")
            )
        )
        assertNotNull(
            resolveReaderHtmlBody(
                sampleEntry(summary = "<math><mfrac><mi>x</mi><mn>2</mn></mfrac></math>")
            )
        )
        assertNotNull(
            resolveReaderHtmlBody(
                sampleEntry(
                    summary =
                        """<figure class="paper-equation"><math display="block"><mi>x</mi></math></figure>"""
                )
            )
        )
    }

    @Test
    fun `reader HTML preprocessor renders inline and block Presentation MathML cleanly`() {
        val inlineHtml =
            "<p>Value <math><mfrac><msup><mi>x</mi><mn>2</mn></msup><mn>2</mn></mfrac></math> here.</p>"
        val blocks =
            parseHtmlArticleDocument(inlineHtml, baseUrl = "https://example.org/paper").blocks
        val paragraph = blocks.filterIsInstance<ArticleBlock.Paragraph>().single()
        assertFalse("x22" in paragraph.html, "MathML should not crush to x22: ${paragraph.html}")
        assertFalse("<math" in paragraph.html, "MathML tag should be rendered: ${paragraph.html}")
        assertTrue("<i>x</i>" in paragraph.html, "Expected italic variable: ${paragraph.html}")
        assertTrue("<sup>2</sup>" in paragraph.html, "Expected superscript: ${paragraph.html}")
        assertTrue("/" in paragraph.html, "Expected fraction slash: ${paragraph.html}")

        val blockHtml =
            "<p>Before</p>" +
                """<math display="block"><semantics><mrow><mi>E</mi><mo>=</mo><mi>m</mi>""" +
                """<msup><mi>c</mi><mn>2</mn></msup></mrow>""" +
                """<annotation encoding="application/x-tex">E = mc^2</annotation>""" +
                "</semantics></math><p>After</p>"
        val blockResult =
            parseHtmlArticleDocument(blockHtml, baseUrl = "https://example.org/paper").blocks
        val paragraphs = blockResult.filterIsInstance<ArticleBlock.Paragraph>()
        assertEquals(3, paragraphs.size)
        val eqHtml = paragraphs[1].html
        assertTrue("<i>E</i>" in eqHtml && "<sup>2</sup>" in eqHtml, "eqHtml=$eqHtml")
        assertFalse("application/x-tex" in eqHtml, "Annotation must be stripped: $eqHtml")
        assertFalse("mc^2" in eqHtml, "TeX annotation text must be stripped: $eqHtml")

        // MathML operator/mtext characters `<`, `>`, `&`, and `<script>` are HTML-escaped cleanly.
        val escapedMath =
            "<p>Check <math><mi>x</mi><mo>&lt;</mo><mi>y</mi><mo>&amp;</mo><mi>z</mi><mo>&gt;</mo><mn>0</mn>" +
                "<mtext>&lt;script&gt;alert(1)&lt;/script&gt;</mtext></math></p>"
        val escapedParagraph =
            parseHtmlArticleDocument(escapedMath, baseUrl = "https://example.org/paper")
                .blocks
                .filterIsInstance<ArticleBlock.Paragraph>()
                .single()
        assertFalse(
            "<script>" in escapedParagraph.html,
            "Unescaped script: ${escapedParagraph.html}",
        )
        assertTrue(
            "&lt;" in escapedParagraph.html && "&gt;" in escapedParagraph.html,
            escapedParagraph.html,
        )
        assertTrue("&amp;" in escapedParagraph.html, escapedParagraph.html)
    }

    @Test
    fun `duplicate heading removal strips inline tags and math`() {
        val blocksPlainMatchItalic =
            parseHtmlArticleDocument(
                    rawHtml = "<h1>Review of Nature</h1><p>Body paragraph.</p>",
                    articleTitle = "Review of <i>Nature</i>",
                )
                .blocks
        assertEquals(1, blocksPlainMatchItalic.size)
        assertTrue(blocksPlainMatchItalic.single() is ArticleBlock.Paragraph)

        val blocksPlainMatchSub =
            parseHtmlArticleDocument(
                    rawHtml = "<h1>H2O</h1><p>Water details.</p>",
                    articleTitle = "H<sub>2</sub>O",
                )
                .blocks
        assertEquals(1, blocksPlainMatchSub.size)
        assertTrue(blocksPlainMatchSub.single() is ArticleBlock.Paragraph)

        val blocksPlainMatchMath =
            parseHtmlArticleDocument(
                    rawHtml = "<h1>On o(n log n)</h1><p>Proof.</p>",
                    articleTitle = """On ${'$'}o(n \log n)${'$'}""",
                )
                .blocks
        assertEquals(1, blocksPlainMatchMath.size)
        assertTrue(blocksPlainMatchMath.single() is ArticleBlock.Paragraph)

        val blocksItalic =
            parseHtmlArticleDocument(
                    rawHtml = "<h1>Review of <em>Nature</em></h1><p>Body paragraph.</p>",
                    articleTitle = "Review of <i>Nature</i>",
                )
                .blocks
        assertEquals(1, blocksItalic.size)
        assertTrue(blocksItalic.single() is ArticleBlock.Paragraph)

        val blocksSub =
            parseHtmlArticleDocument(
                    rawHtml = "<h1>H<sub>2</sub>O Properties</h1><p>Water details.</p>",
                    articleTitle = "H<sub>2</sub>O Properties",
                )
                .blocks
        assertEquals(1, blocksSub.size)
        assertTrue(blocksSub.single() is ArticleBlock.Paragraph)

        val blocksMath =
            parseHtmlArticleDocument(
                    rawHtml = """<h1>On ${'$'}o(n \log n)${'$'}</h1><p>Proof.</p>""",
                    articleTitle = """On ${'$'}o(n \log n)${'$'}""",
                )
                .blocks
        assertEquals(1, blocksMath.size)
        assertTrue(blocksMath.single() is ArticleBlock.Paragraph)
    }

    @Test
    fun `search snippet cleaner strips HTML while preserving FTS highlight markers and queries`() {
        val rawWithSentinels =
            "<p>In <i>${FTS_HIGHLIGHT_START}Nature${FTS_HIGHLIGHT_END}</i> &mdash; Vec<T>…</p>"
        val highlightedSentinels =
            buildHighlightedSearchSnippet(
                rawSnippet = rawWithSentinels,
                rawQuery = "nature",
                highlightColor = Color.Blue,
            )
        assertEquals("In Nature — Vec<T>…", highlightedSentinels.text)
        assertTrue(
            highlightedSentinels.spanStyles.any {
                it.item.color == Color.Blue &&
                    it.item.fontWeight == FontWeight.Medium &&
                    highlightedSentinels.text.substring(it.start, it.end) == "Nature"
            }
        )

        val truncatedHtmlSnippet =
            """…href="https://example.org/p">In <b>Nature</b></a> &alpha; <a href="https://ex…"""
        val cleanedTruncated = sanitizeSnippetExcerpt(truncatedHtmlSnippet)
        assertFalse(
            "<" in cleanedTruncated || "href" in cleanedTruncated,
            "cleaned=$cleanedTruncated",
        )
        assertTrue(
            "Nature" in cleanedTruncated && "α" in cleanedTruncated,
            "cleaned=$cleanedTruncated",
        )
        assertTrue(cleanedTruncated.startsWith("…") && cleanedTruncated.endsWith("…"))

        // Prose containing `=`, quotes, and `>` is NEVER deleted by truncated-tag trimming.
        val proseEqGt = """…setting mode = "fast" yields x > 0 in the benchmark…"""
        assertEquals(proseEqGt, cleanSearchSnippetText(proseEqGt))
        val proseSingleQuotes = """…a = 'b' and c > d"""
        assertEquals(proseSingleQuotes, cleanSearchSnippetText(proseSingleQuotes))

        // Single-pass decoding preserves unpaired entity-encoded tags literally.
        assertEquals("Using <i>foo", cleanSearchSnippetText("Using &lt;i&gt;foo"))
        assertEquals("Use <br> here", cleanSearchSnippetText("Use &lt;br&gt; here"))

        // Nested stray FTS_HIGHLIGHT_START inside a highlighted span is stripped cleanly.
        val nestedSentinel =
            buildHighlightedSearchSnippet(
                rawSnippet =
                    "See ${FTS_HIGHLIGHT_START}Na${FTS_HIGHLIGHT_START}ture${FTS_HIGHLIGHT_END} now",
                rawQuery = "nature",
                highlightColor = Color.Blue,
            )
        assertEquals("See Nature now", nestedSentinel.text)

        val queryHighlighted =
            buildHighlightedSearchSnippet(
                rawSnippet = "…<p>Studying <em>synuclein</em> in Vec<T></p>…",
                rawQuery = "synuclein",
                highlightColor = Color.Cyan,
            )
        assertEquals("… Studying synuclein in Vec<T> …", queryHighlighted.text)
        assertTrue(
            queryHighlighted.spanStyles.any {
                it.item.color == Color.Cyan &&
                    queryHighlighted.text.substring(it.start, it.end) == "synuclein"
            }
        )
    }

    @Test
    fun `splitPlainTextParagraphs normalizes CRLF and splits on whitespace-only blank lines`() {
        val raw =
            listOf("First para", "   \t  ", "Second para", "", "Third para")
                .joinToString(separator = "\r\n")
        assertEquals(
            listOf("First para", "Second para", "Third para"),
            splitPlainTextParagraphs(raw),
        )
    }

    private fun sampleEntry(
        summary: String? = null,
        contentHtml: String? = null,
    ): InboxEntry =
        InboxEntry(
            id = "entry-1",
            feedId = "feed-1",
            feedTitle = "Journal",
            title = "Sample",
            url = "https://example.org/post",
            author = null,
            summary = summary,
            contentText = null,
            contentHtml = contentHtml,
            contentType = ContentType.ARTICLE,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = null,
            createdAt = "2026-01-01T00:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
            tags = emptyList(),
        )
}
