package com.grayvines.roche.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FoundInLinksTest {
    @Test
    fun `mayContainFoundInKey fast-path handles empty plain escaped and present keys`() {
        assertFalse(mayContainFoundInKey(null))
        assertFalse(mayContainFoundInKey(""))
        assertFalse(mayContainFoundInKey("{}"))
        assertFalse(mayContainFoundInKey("""{"edited_hlc":"123"}"""))
        assertTrue(mayContainFoundInKey("""{"found_in":[]}"""))
        assertTrue(mayContainFoundInKey("""{"\u0066ound_in":[]}"""))
        assertEquals(emptyList<FoundInSource>(), extractFoundInSources("""{"other":1}"""))
    }

    @Test
    fun `merge and extract round-trip preserves unrelated keys and coalesces board story promotion`() {
        val boardStory =
            FoundInSource(
                entryId = null,
                title = "Why Software Takes So Long",
                url = "http://www.example.com/software-takes-so-long/?utm_source=hn",
                sourceName = "Hacker News",
                savedAt = "2026-12-28T16:25:00Z",
            )
        val promoted =
            FoundInSource(
                entryId = "entry-42",
                title = "Why Software Takes So Long",
                url = "https://example.com/software-takes-so-long",
                sourceName = null,
                savedAt = "2026-12-28T16:20:00Z",
            )

        val meta1 = mergeFoundInIntoMetadata("""{"edited_hlc":"hlc-1"}""", boardStory)
        val meta2 = mergeFoundInIntoMetadata(meta1, promoted)

        assertTrue(meta2.contains("edited_hlc"))
        val extracted = extractFoundInSources(meta2)
        assertEquals(1, extracted.size)
        assertEquals("entry-42", extracted[0].entryId)
        assertEquals("https://example.com/software-takes-so-long", extracted[0].url)
        assertEquals("Hacker News", extracted[0].sourceName)
        assertEquals("2026-12-28T16:20:00Z", extracted[0].savedAt)
    }

    @Test
    fun `isSelfFoundInReference matches entry id and falls back to canonical url only when id absent`() {
        val source =
            FoundInSource(
                entryId = "entry-1",
                title = "Source Article",
                url = "https://example.com/article",
            )
        assertTrue(isSelfFoundInReference(source, "entry-1", "https://other.org/x"))
        // Distinct non-empty entryIds sharing a URL (e.g. podcast episodes sharing a show
        // homepage URL) must NOT be treated as self-references.
        assertFalse(
            isSelfFoundInReference(
                source,
                "entry-2",
                "http://www.example.com/article/?utm_source=rss#top",
            )
        )
        // When either entryId is absent, canonical URL variants still match.
        assertTrue(
            isSelfFoundInReference(
                source.copy(entryId = null),
                "entry-2",
                "http://www.example.com/article/?utm_source=rss#top",
            )
        )
        assertTrue(
            isSelfFoundInReference(
                source,
                null,
                "http://www.example.com/article/?utm_source=rss#top",
            )
        )
        assertFalse(isSelfFoundInReference(source, "entry-2", "https://example.com/different"))
    }

    @Test
    fun `buildFoundInSource strips inline math omits localpdf and rejects invalid records`() {
        val mathBuilt =
            buildFoundInSource(
                entryId = "  pdf-1  ",
                title = "On \$O(n \\log n)\$ Sorting",
                url = "localpdf://doc-99",
                sourceName = "Journal of \$\\Lambda\$ Calculus",
                savedAt = "2026-12-28T12:00:00Z",
            )
        assertNotNull(mathBuilt)
        assertEquals("pdf-1", mathBuilt?.entryId)
        assertFalse(mathBuilt?.title.orEmpty().contains("$"))
        assertNull(mathBuilt?.url)
        assertFalse(mathBuilt?.sourceName.orEmpty().contains("$"))
        assertEquals("2026-12-28T12:00:00Z", mathBuilt?.savedAt)

        // Blank title rejected.
        assertNull(buildFoundInSource("e1", "   ", "https://example.com/a", null))
        // Neither entryId nor public URL -> rejected.
        assertNull(buildFoundInSource(null, "Local Doc", "localpdf://doc-1", null))
        assertNull(buildFoundInSource(null, "Private Doc", "http://127.0.0.1/post", null))

        // Public URL without entryId (unpromoted board story) is valid.
        val boardBuilt =
            buildFoundInSource(
                entryId = null,
                title = "HN Story",
                url = "https://news.example.com/story",
                sourceName = "Hacker News",
            )
        assertNotNull(boardBuilt)
        assertNull(boardBuilt?.entryId)
        assertEquals("https://news.example.com/story", boardBuilt?.url)
    }

    @Test
    fun `containsFoundInSource distinguishes distinct entry ids sharing show url`() {
        val ep1 =
            FoundInSource(
                entryId = "ep-1",
                title = "Episode 1",
                url = "https://podcast.example.com/",
            )
        val ep2 =
            FoundInSource(
                entryId = "ep-2",
                title = "Episode 2",
                url = "https://podcast.example.com/",
            )
        val boardUrlOnly =
            FoundInSource(
                entryId = null,
                title = "Homepage",
                url = "http://www.podcast.example.com/?utm_source=hn",
            )

        assertTrue(listOf(ep1).containsFoundInSource(ep1))
        assertFalse(listOf(ep1).containsFoundInSource(ep2))
        assertTrue(listOf(ep1).containsFoundInSource(boardUrlOnly))
        assertTrue(listOf(boardUrlOnly).containsFoundInSource(ep1))
    }
}
