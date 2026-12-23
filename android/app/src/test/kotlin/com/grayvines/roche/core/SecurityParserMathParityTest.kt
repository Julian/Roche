package com.grayvines.roche.core

import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.feeds.MAX_PARSED_FEED_ENTRIES
import com.grayvines.roche.data.feeds.extractWebPageSnapshot
import com.grayvines.roche.reader.parseHtmlArticleDocument
import com.grayvines.roche.reader.sanitizeRocheHtml
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import uniffi.roche_core_ffi.feedDiscoverMetadata

class SecurityParserMathParityTest {
    @Test
    fun `DiscussionLinks blocks private loopback tailnet credentialed and non-public URLs`() {
        val blocked =
            listOf(
                "http://127.0.0.1/item?id=1",
                "http://localhost:8080/thread",
                "http://169.254.169.254/latest/meta-data",
                "http://nas.local/discussion",
                "https://box.tail1234.ts.net/item",
                "https://user:pass@news.ycombinator.com/item?id=1",
                "https://news.ycombinator.com:6379/item?id=1",
            )
        for (url in blocked) {
            val merged = mergeDiscussionIntoMetadata(null, DiscussionLink("hacker_news", url))
            assertTrue(extractDiscussionsForEntry(merged).isEmpty(), "expected blocked: $url")
            val rawSyncedJson =
                """{"discussions":[{"source":"hacker_news","url":"$url"},""" +
                    """{"source":"hacker_news","url":"https://news.ycombinator.com/item?id=99"}]}"""
            assertEquals(
                listOf("https://news.ycombinator.com/item?id=99"),
                extractDiscussionsForEntry(rawSyncedJson).map { it.url },
            )
            val mergedSynced =
                mergeEntryMetadataJson(
                    "{}",
                    parseMetadataJsonObject(rawSyncedJson),
                    incomingWins = true,
                )
            assertEquals(
                listOf("https://news.ycombinator.com/item?id=99"),
                extractDiscussionsForEntry(mergedSynced).map { it.url },
            )
        }
    }

    @Test
    fun `LocalFeedPoller enforces SSRF checks and multi-author Atom parsing`() {
        val atomXml =
            listOf(
                    """<?xml version="1.0" encoding="utf-8"?>""",
                    """<feed xmlns="http://www.w3.org/2005/Atom">""",
                    "<title>Multi Author Paper Feed</title>",
                    "<entry><title>Blocked Loopback</title>",
                    """<link rel="alternate" href="http://127.0.0.1/secret"/>""",
                    "</entry>",
                    "<entry><title>Blocked Metadata</title>",
                    """<link rel="alternate" href="http://169.254.169.254/meta"/>""",
                    "</entry>",
                    "<entry><title>Blocked Local</title>",
                    """<link rel="alternate" href="https://nas.local/feed"/>""",
                    "</entry>",
                    "<entry><title>Blocked Credentialed</title>",
                    """<link rel="alternate" href="https://user:pass@example.com/a"/>""",
                    "</entry>",
                    "<entry><title>Joint Work</title>",
                    """<link rel="alternate" href="http://127.0.0.1/private-link"/>""",
                    """<link rel="alternate" href="https://example.org/paper/1"/>""",
                    "<author><name>Alice Smith</name></author>",
                    "<author><name>Bob Jones</name></author>",
                    "<author><name>Carol Lin</name></author>",
                    "<summary>Summary text</summary></entry></feed>",
                )
                .joinToString("\n")
        val atomItem =
            LocalFeedPoller.parseFeedXml(atomXml, "https://example.org/atom.xml", "rss")
                .items
                .single()
        assertEquals("https://example.org/paper/1", atomItem.url)
        assertEquals(listOf("Alice Smith", "Bob Jones", "Carol Lin"), atomItem.authors)
        assertEquals("Alice Smith, Bob Jones, Carol Lin", atomItem.author)
    }

    @Test
    fun `LocalFeedPoller enforces RSS SSRF fallbacks and multi-author dc creator fallback`() {
        val rssXml =
            listOf(
                    """<?xml version="1.0" encoding="UTF-8"?>""",
                    """<rss version="2.0" xmlns:dc="http://purl.org/dc/elements/1.1/" """ +
                        """xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd" """ +
                        """xmlns:media="http://search.yahoo.com/mrss/">""",
                    "<channel><title>RSS Multi Author</title>",
                    "<item><title>Multi Creator</title>",
                    "<link>http://127.0.0.1/ssrf</link>",
                    "<guid>https://example.org/rss/1</guid>",
                    "<dc:creator>Ada Lovelace</dc:creator>",
                    "<dc:creator>Grace Hopper</dc:creator></item>",
                    "<item><title>Empty Creator Fallback</title>",
                    "<link>https://example.org/rss/2</link>",
                    "<dc:creator>   </dc:creator>",
                    "<itunes:author>Host Name</itunes:author></item>",
                    "<item><title>Media Content Fallback</title>",
                    """<media:content url="http://127.0.0.1/private.mp4" medium="video"/>""",
                    """<media:content url="https://example.org/public.mp4" medium="video"/>""",
                    "</item>",
                    "</channel></rss>",
                )
                .joinToString("\n")
        val rssItems =
            LocalFeedPoller.parseFeedXml(rssXml, "https://example.org/rss.xml", "rss").items
        assertEquals(3, rssItems.size)
        assertEquals("https://example.org/rss/1", rssItems[0].url)
        assertEquals(listOf("Ada Lovelace", "Grace Hopper"), rssItems[0].authors)
        assertEquals(listOf("Host Name"), rssItems[1].authors)
        assertEquals("https://example.org/public.mp4", rssItems[2].url)
    }

    @Test
    fun `LocalFeedPoller caps parsed RSS and Atom entries at MAX_PARSED_FEED_ENTRIES`() {
        val total = MAX_PARSED_FEED_ENTRIES + 50
        val rssXml = buildString {
            append("""<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel>""")
            append("<title>Huge Feed</title>")
            for (i in 0 until total) {
                append("<item><title>Item $i</title><link>https://example.com/$i</link></item>")
            }
            append("</channel></rss>")
        }
        val rssBatch = LocalFeedPoller.parseFeedXml(rssXml, "https://example.com/rss.xml", "rss")
        assertEquals(MAX_PARSED_FEED_ENTRIES, rssBatch.items.size)
        assertEquals("Item 0", rssBatch.items.first().title)

        val atomXml = buildString {
            append("""<?xml version="1.0" encoding="UTF-8"?>""")
            append("""<feed xmlns="http://www.w3.org/2005/Atom"><title>Huge Atom</title>""")
            for (i in 0 until total) {
                append("<entry><title>Atom $i</title>")
                append("""<link rel="alternate" href="https://example.com/atom/$i"/></entry>""")
            }
            append("</feed>")
        }
        val atomBatch = LocalFeedPoller.parseFeedXml(atomXml, "https://example.com/atom.xml", "rss")
        assertEquals(MAX_PARSED_FEED_ENTRIES, atomBatch.items.size)
        assertEquals("Atom 0", atomBatch.items.first().title)
    }

    @Test
    fun `FeedDiscovery filters non-public feed candidates and og image thumbnails`() {
        val html =
            listOf(
                    "<html><head><title>Test Article</title>",
                    """<link rel="alternate" type="application/rss+xml" href="http://127.0.0.1/feed.xml"/>""",
                    """<link rel="alternate" type="application/rss+xml" href="http://nas.local/rss.xml"/>""",
                    """<link rel="alternate" type="application/rss+xml" href="https://example.org/rss.xml"/>""",
                    """<meta property="og:image" content="http://169.254.169.254/latest/meta-data"/>""",
                    "</head><body><article><p>Hello public web.</p></article></body></html>",
                )
                .joinToString("\n")
        val candidates = feedDiscoverMetadata(html, "https://example.org/post").candidates
        assertTrue("https://example.org/rss.xml" in candidates)
        assertTrue(candidates.none { "127.0.0.1" in it || "nas.local" in it })

        val snapshot = extractWebPageSnapshot(html, "https://example.org/post")
        assertNull(snapshot.thumbnailUrl)
    }

    @Test
    fun `DocumentHeuristics preserves Smith and Dmitri authors while matching true affiliations`() {
        assertEquals(listOf("Alice Smith"), splitAuthorNames("Alice Smith"))
        assertEquals(listOf("Dmitri Ivanov"), splitAuthorNames("Dmitri Ivanov"))
        assertEquals(listOf("Margaret Hamilton"), splitAuthorNames("Margaret Hamilton"))
        assertEquals(emptyList<String>(), splitAuthorNames("MIT"))
        assertEquals(listOf("Alice Smith"), splitAuthorNames("Alice Smith, MIT"))
        assertEquals(emptyList<String>(), splitAuthorNames("University of Sydney"))

        assertEquals(
            listOf("Alice Smith", "Dmitri Ivanov"),
            splitAuthorNames("Alice Smith and Dmitri Ivanov"),
        )
        assertEquals(emptyList<String>(), splitAuthorNames("MIT Computer Science Laboratory"))

        val plainText =
            listOf(
                    "Fast Algorithms for Modular Arithmetic",
                    "Alice Smith and Margaret Hamilton",
                    "MIT Computer Science Laboratory",
                    "October 20, 2026",
                    "Abstract",
                    "We present fast modular algorithms that run in near-linear time.",
                )
                .joinToString("\n")
        val meta = extractMetadataFromPlainText(plainText)
        assertEquals(listOf("Alice Smith", "Margaret Hamilton"), meta.authors)
    }

    @Test
    fun `DocumentMetadata DOI and arXiv scanning match Rust stop chars ordering and Unicode`() {
        assertEquals(
            "10.1145/123456",
            extractDoiFromText("bad 10.0/invalid,10.1145/123456; trailing"),
        )
        assertEquals(
            "10.1000/valid.doi",
            extractDoiFromText("See 10.12/bad;10.1000/valid.doi,2026."),
        )
        assertEquals(
            "2301.07041v2",
            extractArxivIdFromText(
                "PDF at https://arxiv.org/pdf/2301.07041v2.PDF and arXiv:2401.00001"
            ),
        )
        assertNull(extractArxivIdFromText("\u0130 arXiv:"))
        assertEquals("2301.07041", extractArxivIdFromText("\u0130brahim, arXiv:2301.07041"))
        assertNull(extractArxivIdFromText("arXiv:2301.07041vfoo"))
        assertEquals("2301.07041V2", extractArxivIdFromText("arXiv:2301.07041V2.PDF"))
    }

    @Test
    fun `sanitizeRocheHtml preserves safe MathML and strips annotations bare tags and bad lengths`() {
        val raw =
            listOf(
                    "<p>Formula:",
                    """<math display="BLOCK" onclick="alert(1)">""",
                    "<semantics><mrow>",
                    """<mi mathvariant="BOLD">x</mi>""",
                    """<mspace width="9999em"></mspace>""",
                    """<mspace width="1fem"></mspace>""",
                    """<mspace width="1 em"></mspace>""",
                    "<mspace width=\"1\u0000em\"></mspace>",
                    """<mspace width="0x1p1em"></mspace>""",
                    """<mspace width="0.167em"></mspace>""",
                    """<mo stretchy="true">≤</mo><mn>2</mn>""",
                    "</mrow>",
                    """<annotation encoding="application/x-tex">x \le 2</annotation>""",
                    """<annotation-xml encoding="application/xhtml+xml"><span>injected</span></annotation-xml>""",
                    """<annotation-xml encoding="MathML-Content"><ci>secret_content</ci></annotation-xml>""",
                    "</semantics></math>",
                    "<textarea>secret</textarea><xmp>secret2</xmp></p>",
                )
                .joinToString("")
        val cleaned = sanitizeRocheHtml(raw, "https://example.org/paper")
        assertTrue("<math display=\"block\">" in cleaned, "cleaned=$cleaned")
        assertTrue("<mi mathvariant=\"bold\">x</mi>" in cleaned, "cleaned=$cleaned")
        val keptWidths = Regex("""width="[^"]*"""").findAll(cleaned).map { it.value }.toList()
        assertEquals(listOf("""width="0.167em""""), keptWidths, "cleaned=$cleaned")
        for (bad in listOf("onclick", "annotation", "secret", "injected")) {
            assertFalse(bad in cleaned, "unexpected '$bad' in cleaned=$cleaned")
        }

        val bareMath =
            """<p><mspace width="99999em"></mspace><mi mathvariant="evil">x</mi>""" +
                """<mtd columnspan="9999">y</mtd></p>"""
        val cleanedBare = sanitizeRocheHtml(bareMath, "https://example.org/paper")
        assertFalse("99999em" in cleanedBare, "cleanedBare=$cleanedBare")
        assertFalse("evil" in cleanedBare, "cleanedBare=$cleanedBare")
        assertFalse("9999" in cleanedBare, "cleanedBare=$cleanedBare")
    }

    @Test
    fun `sanitizeRocheHtml strips annotation-xml in div and neutralizes HTML5 p breakout mXSS`() {
        val divAnnotation =
            "<div><math><semantics><mi>x</mi>" +
                """<annotation-xml encoding="application/xhtml+xml"><p>injected</p></annotation-xml>""" +
                "</semantics></math></div>"
        val cleanedDiv = sanitizeRocheHtml(divAnnotation, "https://example.org/paper")
        assertFalse("annotation" in cleanedDiv || "injected" in cleanedDiv, "cleaned=$cleanedDiv")

        val breakoutMxss =
            "<p>Formula:<math><semantics><mi>x</mi>" +
                """<annotation-xml encoding="application/xhtml+xml">""" +
                "<p><img src=x onerror=alert(1)><script>alert(2)</script></p>" +
                "</annotation-xml></semantics></math></p>"
        val cleanedBreakout = sanitizeRocheHtml(breakoutMxss, "https://example.org/paper")
        for (bad in listOf("onerror", "<script", "alert(", "annotation-xml")) {
            assertFalse(bad in cleanedBreakout.lowercase(), "unexpected '$bad' in $cleanedBreakout")
        }

        val upperAnnotation =
            "<div><math><semantics><mi>x</mi>" +
                """<ANNOTATION-XML encoding="application/xhtml+xml"><p>upper_injected</p><script>alert(3)</script></ANNOTATION-XML>""" +
                "</semantics></math></div>"
        val cleanedUpper = sanitizeRocheHtml(upperAnnotation, "https://example.org/paper")
        val parsedUpper =
            parseHtmlArticleDocument(upperAnnotation, "https://example.org/paper")
                .blocks
                .joinToString("\n")
        for (out in listOf(cleanedUpper, parsedUpper)) {
            val lower = out.lowercase()
            assertFalse("annotation-xml" in lower, "upper annotation-xml survived: $out")
            assertFalse("upper_injected" in lower, "upper annotation content survived: $out")
            assertFalse("<script" in lower || "alert(" in lower, "script survived: $out")
        }
    }

    @Test
    fun `InlineMath handles lcm limsup liminf bmod pmod ll and gg consistently with Rust`() {
        assertEquals(
            "lcm(a,b) and a ≪ b ≫ c",
            stripInlineMathDelimiters("""${'$'}\lcm(a, b)${'$'} and ${'$'}a \ll b \gg c${'$'}"""),
        )
        assertEquals(
            "x lim sup n, y lim inf n, a mod p, b mod q",
            stripInlineMathDelimiters(
                """${'$'}x \limsup n${'$'}, ${'$'}y \liminf n${'$'}, """ +
                    """${'$'}a \bmod p${'$'}, ${'$'}b \pmod q${'$'}"""
            ),
        )
    }
}
