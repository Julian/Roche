@file:Suppress("StringLiteralDuplication", "MagicNumber")

package com.grayvines.roche.core

import com.grayvines.roche.model.PodcastFeedSettings
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PodcastEpisodeFilterTest {
    @Test
    fun `parsePodcastFilterTerms handles whitespace quotes commas newlines and dedup`() {
        assertEquals(emptyList<String>(), parsePodcastFilterTerms(""))
        assertEquals(emptyList<String>(), parsePodcastFilterTerms("   \t\n  "))
        assertEquals(
            listOf("deep dive", "interview", "bonus"),
            parsePodcastFilterTerms(""" "Deep Dive"  Interview  bonus  "deep dive" """),
        )
        assertEquals(
            listOf("alpha", "unclosed trailing phrase"),
            parsePodcastFilterTerms("""alpha "unclosed trailing phrase"""),
        )
        val delimitedInput =
            listOf("""Trailer, "Bonus Episode",""", "Mailbag\r", "  , " + '"' + '"')
                .joinToString("\n")
        assertEquals(
            listOf("trailer", "bonus episode", "mailbag"),
            parsePodcastFilterTerms(delimitedInput),
        )
    }

    @Test
    fun `matchesPodcastEpisodeFilter enforces include OR exclude priority and min duration`() {
        val defaultSettings = PodcastFeedSettings()
        assertTrue(matchesPodcastEpisodeFilter(defaultSettings, "Anything", null))
        assertTrue(matchesPodcastEpisodeFilter(defaultSettings, "Short", 10L))

        val includeSettings = PodcastFeedSettings(includeFilter = """"Deep Dive" interview""")
        assertTrue(
            matchesPodcastEpisodeFilter(includeSettings, "Episode 4: DEEP DIVE on SQLite", 1800L)
        )
        assertTrue(matchesPodcastEpisodeFilter(includeSettings, "Special Interview Guest", 900L))
        assertFalse(matchesPodcastEpisodeFilter(includeSettings, "Weekly News Roundup", 1800L))

        // Exclude overrides include
        val includeAndExclude =
            PodcastFeedSettings(
                includeFilter = "interview, deep dive",
                excludeFilter = "trailer, \"bonus feed\"",
            )
        assertFalse(matchesPodcastEpisodeFilter(includeAndExclude, "Interview Trailer", 120L))
        assertFalse(matchesPodcastEpisodeFilter(includeAndExclude, "Deep Dive (Bonus Feed)", 2400L))
        assertTrue(matchesPodcastEpisodeFilter(includeAndExclude, "Deep Dive: Full Episode", 2400L))

        // Min duration: shorter rejected; equal, longer, and unknown/zero allowed
        val minDurSettings = PodcastFeedSettings(minDurationSecs = 300)
        assertFalse(matchesPodcastEpisodeFilter(minDurSettings, "Promo", 299L))
        assertTrue(matchesPodcastEpisodeFilter(minDurSettings, "Exact", 300L))
        assertTrue(matchesPodcastEpisodeFilter(minDurSettings, "Long", 301L))
        assertTrue(matchesPodcastEpisodeFilter(minDurSettings, "Unknown duration", null))
        assertTrue(matchesPodcastEpisodeFilter(minDurSettings, "Zero duration", 0L))
    }
}
