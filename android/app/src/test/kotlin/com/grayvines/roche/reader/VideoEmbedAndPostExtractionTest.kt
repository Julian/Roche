package com.grayvines.roche.reader

import com.grayvines.roche.data.feeds.extractWebPageSnapshot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VideoEmbedAndPostExtractionTest {
    @Test
    fun `extractWebPageSnapshot selects single post preserves lite-youtube and strips chrome comments and modals`() {
        val pageUrl = "https://kottke.org/26/12/0050065-pulled-samples"
        val snapshot = extractWebPageSnapshot(KOTTKE_SINGLE_POST_FIXTURE, pageUrl)
        val body = snapshot.contentHtml.orEmpty()
        assertTrue(body.contains("Radiohead"))
        assertTrue(body.contains("""<figure class="video-embed">"""))
        assertTrue(body.contains("https://www.youtube.com/watch?v=vYV02ObXmlA"))
        assertTrue(body.contains("https://i.ytimg.com/vi/vYV02ObXmlA/oardefault.jpg"))
        assertTrue(body.contains("Watch on YouTube"))
        assertTrue(body.contains("The rare samples in Radiohead"))

        for (forbidden in KOTTKE_FORBIDDEN_SNIPPETS) {
            assertFalse(body.contains(forbidden), "Unexpected boilerplate '$forbidden' in: $body")
        }

        // Re-sanitization preserves <figure class="video-embed">, privacy/loading img attrs,
        // and semantic content idempotently (ignoring ammonia's HashMap order for injected img
        // metadata attributes).
        val reCleaned = sanitizeRocheHtml(body, pageUrl)
        assertEquals(
            normalizeHtmlWs(stripAmmoniaImgMeta(body)),
            normalizeHtmlWs(stripAmmoniaImgMeta(reCleaned)),
        )
        assertTrue("""referrerpolicy="no-referrer"""" in reCleaned)
        assertTrue("""loading="lazy"""" in reCleaned)
        assertTrue("""decoding="async"""" in reCleaned)
    }

    @Test
    fun `sanitizeRocheHtml converts video embeds and strips untrusted iframes`() {
        val baseUrl = "https://blog.example.org/posts/demo"
        val cleaned = sanitizeRocheHtml(MIXED_VIDEO_EMBEDS_FIXTURE, baseUrl)
        assertTrue(cleaned.contains("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertTrue(cleaned.contains("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"))
        assertTrue(cleaned.contains("Rick &amp; Roll &lt;HD&gt; · Watch on YouTube"))
        assertTrue(cleaned.contains("https://vimeo.com/123456789"))
        assertTrue(cleaned.contains("https://cdn.example.org/v.jpg"))
        assertTrue(cleaned.contains("Vimeo Film · Watch on Vimeo"))
        assertTrue(cleaned.contains("https://www.youtube.com/watch?v=aircAruvnKk"))
        assertTrue(cleaned.contains("https://www.youtube.com/watch?v=vYV02ObXmlA"))
        assertTrue(cleaned.contains("https://www.youtube.com/watch?v=9bZkp7q19f0"))
        assertTrue(cleaned.contains("https://vimeo.com/987654321"))
        assertTrue(cleaned.contains("Demo Talk · Watch on Vimeo"))

        for (forbidden in UNTRUSTED_EMBED_FORBIDDEN_SNIPPETS) {
            assertFalse(cleaned.contains(forbidden), "Unexpected '$forbidden' in: $cleaned")
        }
    }

    @Test
    fun `parseHtmlArticleDocument parses video-embed figure into clickable video ImageBlock`() {
        val blocks =
            parseHtmlArticleDocument(
                    VIDEO_EMBED_FIGURE_FIXTURE,
                    "https://kottke.org/26/12/0050065-pulled-samples",
                )
                .blocks
        val imageBlock = blocks.filterIsInstance<ArticleBlock.ImageBlock>().single()
        assertEquals("https://i.ytimg.com/vi/vYV02ObXmlA/oardefault.jpg", imageBlock.url)
        assertEquals("https://www.youtube.com/watch?v=vYV02ObXmlA", imageBlock.linkUrl)
        assertTrue(imageBlock.isVideoEmbed)
        assertTrue(imageBlock.captionHtml.orEmpty().contains("Watch on YouTube"))
    }

    @Test
    fun `extractWebPageSnapshot guards fallback containers and preserves lightbox article images`() {
        val pageUrl = "https://blog.example.org/compilers"
        val headingSnap = extractWebPageSnapshot(HEADING_ID_AND_LIGHTBOX_FIXTURE, pageUrl)
        val headingBody = headingSnap.contentHtml.orEmpty()
        assertTrue(headingBody.contains("machine instructions"))
        assertTrue(headingBody.contains("https://blog.example.org/diagram.png"))

        val longEssay =
            "Detailed technical analysis of compiler backends and register allocation. ".repeat(12)
        val promoHtml =
            """<!DOCTYPE html><html><body><div id="content"><p>$longEssay</p></div>""" +
                """<div class="promo"><div class="story">Short promo</div></div></body></html>"""
        val promoSnap = extractWebPageSnapshot(promoHtml, pageUrl)
        val promoBody = promoSnap.contentHtml.orEmpty()
        assertTrue(promoBody.contains("register allocation"))
        assertFalse(promoBody.contains("Short promo"))
    }

    @Test
    fun `sanitizeRocheHtml and extractWebPageSnapshot neutralize MathML and annotation-xml mXSS`() {
        val pageUrl = "https://blog.example.org/math-mxss"
        val payloads =
            listOf(
                "<math><mtext><table><mglyph><style><!--</style><img src=x onerror=alert(1)></math>",
                """<p class="math-mxss"><math><mtext><table><mglyph><style><!--</style><img src=x onerror=alert(1)></math></p>""",
                """<math><annotation-xml encoding="text/html"><img src=x onerror=alert(1)><script>alert(2)</script></annotation-xml></math>""",
                """<p class="math-mxss"><math><annotation-xml encoding="text/html"><img src=x onerror=alert(1)><script>alert(2)</script></annotation-xml></math></p>""",
            )
        for (payload in payloads) {
            val cleaned = sanitizeRocheHtml(payload, pageUrl)
            val extracted = extractWebPageSnapshot(payload, pageUrl).contentHtml.orEmpty()
            for (out in listOf(cleaned, extracted)) {
                val lower = out.lowercase()
                assertFalse("onerror" in lower, "onerror survived: $out")
                assertFalse("<script" in lower, "script survived: $out")
                assertFalse("alert(" in lower, "alert survived: $out")
                assertFalse("annotation-xml" in lower, "annotation-xml survived: $out")
            }
        }
    }

    @Test
    fun `parseHtmlArticleDocument preserves inline latex and emoji img classes and strips hidden images`() {
        val raw =
            """<p>Solve <img class="latex" src="https://blog.example.org/math/eq1.png" alt="x^2 + 1">.</p>""" +
                """<p>Hi <img class="wp-smiley" src="https://blog.example.org/assets/smile.png" alt="🙂"> """ +
                """<img class="emoji" src="https://blog.example.org/assets/wave.png" alt="👋"></p>""" +
                """<p><img class="hidden" src="https://blog.example.org/secret1.png" alt="h1">""" +
                """<img style="display:none" src="https://blog.example.org/secret2.png" alt="h2"></p>"""

        val blocks = parseHtmlArticleDocument(raw, "https://blog.example.org/posts/math").blocks
        assertTrue(blocks.filterIsInstance<ArticleBlock.ImageBlock>().isEmpty(), "blocks=$blocks")
        assertEquals(2, blocks.size, "blocks=$blocks")
        assertEquals(
            "Solve <i>x</i><sup>2</sup>+1.",
            (blocks[0] as ArticleBlock.Paragraph).html,
        )
        assertEquals("Hi 🙂 👋", (blocks[1] as ArticleBlock.Paragraph).html)

        val upperFigure =
            """<figure class="VIDEO-EMBED"><a href="https://www.youtube.com/watch?v=dQw4w9WgXcQ">""" +
                """<img src="https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg" alt="Demo"></a>""" +
                """<figcaption><a href="https://www.youtube.com/watch?v=dQw4w9WgXcQ">Watch on YouTube</a></figcaption></figure>"""
        val sanitized = sanitizeRocheHtml(upperFigure, "https://blog.example.org/posts/math")
        assertTrue("""<figure class="video-embed">""" in sanitized, "sanitized=$sanitized")
    }
}

private fun stripAmmoniaImgMeta(html: String): String =
    html
        .replace(""" referrerpolicy="no-referrer"""", "")
        .replace(""" loading="lazy"""", "")
        .replace(""" decoding="async"""", "")

private fun normalizeHtmlWs(html: String): String =
    html.replace(HTML_WS_REGEX, " ").replace("> <", "><").trim()

private val HTML_WS_REGEX = Regex("""\s+""")

private val KOTTKE_FORBIDDEN_SNIPPETS =
    listOf(
        "logo-colors",
        "circle-mask.png",
        "MENU",
        "Carbon Ads",
        "Socials",
        "19m ago",
        "Fave",
        "Copy link",
        "Comments 0",
        "goes against guidelines",
        "need to be a member",
        "login loop",
        "cannot comment",
        "<lite-youtube",
        "<iframe",
    )

private val UNTRUSTED_EMBED_FORBIDDEN_SNIPPETS =
    listOf(
        "<iframe",
        "<lite-youtube",
        "<lite-vimeo",
        "fallback_secret",
        "yt_inner",
        "lazy_inner",
        "placeholder_inner",
        "vimeo_inner",
        "playlist_inner",
        "videoseries",
        "evil.example",
        "iframe_secret",
        "127.0.0.1",
        "bad_yt",
        "YouTube video player",
    )

private const val KOTTKE_SINGLE_POST_FIXTURE =
    """<!DOCTYPE html><html lang="en"><head>""" +
        "<title>For their track Idioteque on Kid A, Radiohead pulled samples...</title>" +
        """<meta name="description" content="For their track Idioteque on Kid A, Radiohead pulled samples from a 1976 album." />""" +
        """</head><body><div class="grid-container">""" +
        """<div class="grid-item" id="logo-container"><div class="logo-grid">""" +
        """<div aria-hidden="true" class="logo-grid-item"><a href="/"><img src="/images/2024/logo-colors/color-26.jpg" alt="go to homepage"></a></div>""" +
        """<div class="logo-grid-item"><img src="/images/2024/logo-colors/circle-mask.png" alt="go to homepage"></div>""" +
        "</div></div>" +
        """<div class="grid-item" id="menu-container"><label id="menu-label"><div id="burger">MENU</div></label>""" +
        """<nav><ul><li><a href="/">Home</a></li></ul></nav></div>""" +
        """<div class="grid-item" id="boring-container"><div class="boring-title">Advertise here with Carbon Ads</div></div>""" +
        """<div class="grid-item" id="extras-container"><div id="socials"><h3>Socials &amp; More</h3></div></div>""" +
        """<div class="grid-item" id="content-container">""" +
        """<div id="video-lightbox" class="lightbox hidden"><iframe id="lightbox-iframe" src=""></iframe></div>""" +
        """<div class="post">""" +
        """<div class="post-meta">posted <time datetime="2026-12-10T15:40:00Z">19m ago</time> by Jason Kottke</div>""" +
        """<p>For their track Idioteque on Kid A, Radiohead <a href="https://www.youtube.com/shorts/vYV02ObXmlA">pulled samples</a> from <a href="https://www.youtube.com/playlist?list=OLAK5uy_k9CXKTNKZW6CEOSH1KgXz1B8sw0eAQdfs">a 1976 album</a>.</p>""" +
        """<div class="url-card"><div><lite-youtube videoid="vYV02ObXmlA" posterquality="maxresdefault" short poster="https://i.ytimg.com/vi/vYV02ObXmlA/oardefault.jpg"></lite-youtube></div>""" +
        """<a href="https://www.youtube.com/watch?v=vYV02ObXmlA" target="_blank" style="text-decoration: none;" aria-hidden="true"><div class="url-card-content">""" +
        """<div class="url-card-title">The rare samples in Radiohead’s “Idioteque”<span class="url-card-url"> · youtube.com</span></div></div></a></div>""" +
        """<div class="post-actions"><a href="#" class="fave">Fave · 0</a>""" +
        """<div class="share-menu"><div class="share-dropdown"><a href="/copy">Copy link</a></div></div></div>""" +
        "</div>" +
        """<div class="post-tabs"><div class="rcmt-tabs"><button type="button">Comments 0</button><button type="button">Related Posts 5</button></div>""" +
        """<div id="rcmt-tab1"><div id="comment-section"><h3>Comments 0</h3>""" +
        """<div id="modal4" class="modal"><p>If you feel like this comment goes against guidelines.</p></div>""" +
        """<div class="thread-end-disclaimer"><p>In order to comment or fave, you need to be a member.</p></div>""" +
        "</div></div></div>" +
        "</div></div>" +
        """<div id="modal1" class="modal"><p>Neverending login loop of death</p></div>""" +
        """<div id="modal3" class="modal"><p>You cannot comment or reply to this thread.</p></div>""" +
        "</body></html>"

private const val MIXED_VIDEO_EMBEDS_FIXTURE =
    """<lite-youtube videoid="dQw4w9WgXcQ" title="Rick &amp; Roll &lt;HD&gt;">fallback_secret</lite-youtube>""" +
        """<lite-vimeo videoid="123456789" poster="https://cdn.example.org/v.jpg" title="Vimeo Film"></lite-vimeo>""" +
        """<iframe src="https://www.youtube-nocookie.com/embed/aircAruvnKk" title="YouTube video player">yt_inner</iframe>""" +
        """<iframe src="about:blank" data-src="//www.youtube.com/embed/vYV02ObXmlA">lazy_inner</iframe>""" +
        """<iframe src="data:image/gif;base64,R0lGODlhAQABAAAAACw=" data-src="https://www.youtube.com/embed/9bZkp7q19f0">placeholder_inner</iframe>""" +
        """<iframe src="https://player.vimeo.com/video/987654321" title="Demo Talk">vimeo_inner</iframe>""" +
        """<iframe src="https://www.youtube.com/embed/videoseries?list=PL123">playlist_inner</iframe>""" +
        """<iframe src="https://evil.example/embed/1">iframe_secret</iframe>""" +
        """<lite-youtube videoid="bad/id" poster="http://127.0.0.1/p.jpg">bad_yt</lite-youtube>"""

private const val VIDEO_EMBED_FIGURE_FIXTURE =
    "<p>Intro paragraph.</p>" +
        """<figure class="video-embed">""" +
        """<a href="https://www.youtube.com/watch?v=vYV02ObXmlA">""" +
        """<img src="https://i.ytimg.com/vi/vYV02ObXmlA/oardefault.jpg" alt="Watch on YouTube">""" +
        "</a>" +
        """<figcaption><a href="https://www.youtube.com/watch?v=vYV02ObXmlA">Watch on YouTube</a></figcaption>""" +
        "</figure>"

private const val HEADING_ID_AND_LIGHTBOX_FIXTURE =
    "<!DOCTYPE html><html><body>" +
        """<h1 id="content">How Compilers Work</h1>""" +
        "<p>Compilers translate source programs into machine instructions through lexing, parsing, and optimization.</p>" +
        """<a class="lightbox" href="https://blog.example.org/diagram-full.png"><img src="https://blog.example.org/diagram.png" alt="Pipeline"></a>""" +
        "</body></html>"
