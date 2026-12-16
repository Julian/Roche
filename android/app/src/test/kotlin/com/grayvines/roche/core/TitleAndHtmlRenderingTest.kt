package com.grayvines.roche.core

import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.feeds.ParsedFeedCandidateItem
import com.grayvines.roche.data.feeds.mergePolledCandidate
import com.grayvines.roche.data.feeds.plainTextExcerpt
import com.grayvines.roche.data.feeds.resolveHealedLegacyFeedTitle
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.playback.AudioPlaybackMetadata
import com.grayvines.roche.playback.buildMedia3Metadata
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TitleAndHtmlRenderingTest {
    @Test
    fun `formatInlineMathAnnotated handles italic, nested sub, generics, currency, and entities`() {
        val italic = formatInlineMathAnnotated("Review of <i>Nature</i>")
        assertEquals("Review of Nature", italic.text)
        assertTrue(
            italic.spanStyles.any {
                it.item.fontStyle == FontStyle.Italic &&
                    italic.text.substring(it.start, it.end) == "Nature"
            }
        )
        assertEquals("Review of Nature", stripInlineMathDelimiters("Review of <i>Nature</i>"))

        val nested = formatInlineMathAnnotated("Formula <i>H<sub>2</sub>O</i> and <b>bold</b>")
        assertEquals("Formula H2O and bold", nested.text)
        assertTrue(
            nested.spanStyles.any {
                it.item.fontStyle == FontStyle.Italic &&
                    it.item.baselineShift == BaselineShift.Subscript &&
                    nested.text.substring(it.start, it.end) == "2"
            }
        )
        assertTrue(
            nested.spanStyles.any {
                it.item.fontWeight == FontWeight.Bold &&
                    nested.text.substring(it.start, it.end) == "bold"
            }
        )
        assertEquals(
            "Formula H2O and bold",
            stripInlineMathDelimiters("Formula <i>H<sub>2</sub>O</i> and <b>bold</b>"),
        )

        assertEquals("Vec<T>", formatInlineMathAnnotated("Vec<T>").text)
        assertEquals("Vec<T>", stripInlineMathDelimiters("Vec<T>"))

        val currency = "Costs \$5 and \$10"
        assertEquals(currency, formatInlineMathAnnotated(currency).text)
        assertEquals(currency, stripInlineMathDelimiters(currency))

        val entitiesOnly = "It&#8217;s &alpha;-synuclein &mdash; &beta; &amp; &gamma;"
        assertEquals("It’s α-synuclein — β & γ", formatInlineMathAnnotated(entitiesOnly).text)
        assertEquals("It’s α-synuclein — β & γ", stripInlineMathDelimiters(entitiesOnly))
    }

    @Test
    fun `plainTextExcerpt and stripHtmlTags strip HTML, preserve generics, and truncate by codepoints`() {
        assertEquals("Nature", plainTextExcerpt("<i>Nature</i>"))
        assertEquals("Nature", stripHtmlTags("<i>Nature</i>"))

        assertEquals("Vec<T> & Option<U>", plainTextExcerpt("Vec<T> &amp; Option<U>"))
        assertEquals("Vec<T> & Option<U>", stripHtmlTags("Vec<T> &amp; Option<U>"))

        val withScriptAndMath = "<script>evil()</script><p>In <i>Nature</i>, \$x < y\$</p>"
        assertEquals("In Nature, \$x < y\$", plainTextExcerpt(withScriptAndMath))
        assertEquals("In Nature, \$x < y\$", stripHtmlTags(withScriptAndMath))

        // Codepoint-safe truncation never splits UTF-16 surrogate pairs (e.g. mathematical
        // double-struck X).
        val surrogate = "Space \uD835\uDD4F and \uD83C\uDF89"
        val truncated = plainTextExcerpt(surrogate, maxChars = 7)
        assertEquals("Space \uD835\uDD4F…", truncated)
        assertFalse(Character.isHighSurrogate(truncated[truncated.length - 2]))
    }

    @Test
    fun `LocalFeedPoller normalizes feed titles, item titles, and double-encoded excerpts`() {
        val rssXml =
            listOf(
                    """<?xml version="1.0" encoding="UTF-8"?>""",
                    """<rss version="2.0"><channel>""",
                    "<title>&lt;i&gt;Nature&lt;/i&gt; &amp; Science</title>",
                    "<description>&lt;p&gt;Latest &amp;alpha;-synuclein notes for Vec&lt;T&gt;&lt;/p&gt;</description>",
                    "<item>",
                    "<title>&lt;span class=&quot;j&quot;&gt;&lt;em&gt;Nature&lt;/em&gt;&lt;/span&gt;: H&lt;sub&gt;2&lt;/sub&gt;O &amp;mdash; Vec&lt;T&gt;</title>",
                    "<link>https://example.org/post/1</link>",
                    "<description>&lt;p&gt;See &lt;i&gt;Nature&lt;/i&gt; on Vec&lt;T&gt;&lt;/p&gt;</description>",
                    "</item>",
                    "</channel></rss>",
                )
                .joinToString("\n")
        val batch = LocalFeedPoller.parseFeedXml(rssXml, "https://example.org/rss.xml", "rss")
        assertEquals("Nature & Science", batch.title)
        val item = batch.items.single()
        assertEquals("<i>Nature</i>: H<sub>2</sub>O — Vec<T>", item.title)
        assertEquals("See Nature on Vec<T>", item.summary)
    }

    @Test
    fun `mergePolledCandidate heals unnormalized titles while respecting user edits`() {
        val feed =
            FeedRow(
                id = "feed-1",
                title = "<i>Nature</i> Feed",
                url = "https://example.org/rss.xml",
            )
        val existingUnnormalized =
            sampleInboxRow(
                title = """<span class="j"><i>Nature</i></span> &mdash; Study""",
                feedTitle = "<i>Nature</i> Feed",
            )
        val normalizedCandidate = sampleCandidate(title = "<i>Nature</i> — Study")

        assertTrue(
            shouldHealUnnormalizedTitle(
                existingUnnormalized.title,
                normalizedCandidate.title,
            )
        )
        val healed =
            mergePolledCandidate(
                existing = existingUnnormalized,
                feed = feed,
                candidate = normalizedCandidate,
                isUserEdited = false,
            )
        assertEquals("<i>Nature</i> — Study", healed.title)
        assertEquals("Nature Feed", healed.feedTitle)

        // Plain title upgrades when candidate adds canonical inline formatting for exact same text.
        val existingPlain = sampleInboxRow(title = "Review in Nature")
        val formattedCandidate = sampleCandidate(title = "Review in <i>Nature</i>")
        val upgraded =
            mergePolledCandidate(
                existing = existingPlain,
                feed = feed,
                candidate = formattedCandidate,
                isUserEdited = false,
            )
        assertEquals("Review in <i>Nature</i>", upgraded.title)

        // User-edited titles are never overwritten, even if unnormalized.
        val keptUserEdit =
            mergePolledCandidate(
                existing = existingUnnormalized,
                feed = feed,
                candidate = normalizedCandidate,
                isUserEdited = true,
            )
        assertEquals(existingUnnormalized.title, keptUserEdit.title)

        // Unrelated already-normalized existing title is preserved.
        val distinctExisting = sampleInboxRow(title = "Original Headline")
        val distinctCandidate = sampleCandidate(title = "Completely Different Headline")
        assertFalse(shouldHealUnnormalizedTitle(distinctExisting.title, distinctCandidate.title))
        val preserved =
            mergePolledCandidate(
                existing = distinctExisting,
                feed = feed,
                candidate = distinctCandidate,
                isUserEdited = false,
            )
        assertEquals("Original Headline", preserved.title)

        // Handles math, generics, whitespace-heavy legacy titles, legacy double-encoded tags, and
        // non-downgrade.
        assertTrue(
            shouldHealUnnormalizedTitle(
                """On ${'$'}o(n \log n)${'$'} in   Vec<T> and Nature""",
                """On ${'$'}o(n \log n)${'$'} in Vec<T> and <i>Nature</i>""",
            )
        )
        assertTrue(
            shouldHealUnnormalizedTitle(
                "Review of &lt;i&gt;Nature&lt;/i&gt;",
                "Review of <i>Nature</i>",
            )
        )
        assertTrue(
            shouldHealUnnormalizedTitle(
                "Vec<I> in Nature",
                "Vec<I> in <i>Nature</i>",
            )
        )
        assertTrue(
            shouldHealUnnormalizedTitle(
                "Review of &#60;i&#62;Nature&#60;/i&#62;",
                "Review of <i>Nature</i>",
            )
        )
        assertFalse(
            shouldHealUnnormalizedTitle(
                "XSS via &lt;script&gt;alert(1)&lt;/script&gt; in JS",
                "XSS via in JS",
            )
        )
        assertFalse(
            shouldHealUnnormalizedTitle(
                "Review of <i>Nature</i>",
                "Review of Nature",
            )
        )
        assertFalse(
            shouldHealUnnormalizedTitle(
                "Using Vec<T>",
                "Using Vec<U>",
            )
        )

        // Legacy double-encoded feed titles heal to plain normalized feed title on re-poll.
        assertEquals(
            "Nature Feed",
            resolveHealedLegacyFeedTitle("&lt;i&gt;Nature&lt;/i&gt; Feed", "Nature Feed"),
        )
        assertEquals(
            null,
            resolveHealedLegacyFeedTitle("My Custom Feed Name", "Nature Feed"),
        )
    }

    @Test
    fun `buildMedia3Metadata strips inline HTML and math from episode and podcast titles`() {
        val metadata =
            buildMedia3Metadata(
                AudioPlaybackMetadata(
                    entryId = "ep-math",
                    episodeTitle = """Ep 42: <i>Nature</i> &amp; ${'$'}o(n \log n)${'$'}""",
                    podcastTitle = "<i>Science</i> &mdash; Weekly",
                    artworkUrl = null,
                    durationMs = 120_000L,
                ),
                null,
            )
        assertEquals("Ep 42: Nature & o(n log n)", metadata.title?.toString())
        assertEquals("Science — Weekly", metadata.artist?.toString())
        assertEquals("Science — Weekly", metadata.albumTitle?.toString())
    }

    private fun sampleInboxRow(title: String, feedTitle: String = "Journal"): InboxItemRow =
        InboxItemRow(
            id = "entry-1",
            feedId = "feed-1",
            feedTitle = feedTitle,
            title = title,
            url = "https://example.org/article/1",
            author = "Ada",
            summary = "Summary",
            contentText = null,
            contentHtml = null,
            contentType = "article",
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-01-01T00:00:00Z",
            createdAt = "2026-01-01T00:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
            feedUrl = "https://example.org/rss.xml",
        )

    private fun sampleCandidate(title: String): ParsedFeedCandidateItem =
        ParsedFeedCandidateItem(
            title = title,
            url = "https://example.org/article/1",
            author = "Ada",
            publishedAt = "2026-01-01T00:00:00Z",
            summary = "Summary",
            contentHtml = null,
            thumbnailUrl = null,
            contentType = "article",
        )
}
