package com.grayvines.roche.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PodcastFeedSettingsParityTest {
    @Test
    fun `sanitizePodcastPlaybackSpeed matches Rust FFI normalization across edge cases`() {
        val inputs: List<Float?> =
            listOf(
                null,
                Float.NaN,
                Float.POSITIVE_INFINITY,
                Float.NEGATIVE_INFINITY,
                -0.0f,
                0.0f,
                -2.0f,
                0.49f,
                0.5f,
                0.625f,
                0.875f,
                1.0f,
                1.005f,
                1.125f,
                1.255f,
                1.5f,
                2.345f,
                3.495f,
                3.5f,
                3.51f,
                100.0f,
            )

        for (raw in inputs) {
            val expected =
                PodcastFeedSettings(customPlaybackSpeed = raw).normalized().customPlaybackSpeed
            assertEquals(expected, sanitizePodcastPlaybackSpeed(raw), "speed mismatch for $raw")
        }
    }

    @Test
    fun `sanitizePodcastSkipSeconds matches Rust FFI normalization across bounds`() {
        val inputs = listOf(Int.MIN_VALUE, -100, -1, 0, 1, 30, 3_599, 3_600, 3_601, Int.MAX_VALUE)

        for (raw in inputs) {
            val expected = PodcastFeedSettings(skipIntroSecs = raw).normalized().skipIntroSecs
            assertEquals(expected, sanitizePodcastSkipSeconds(raw), "skip mismatch for $raw")
        }
    }

    @Test
    fun `sanitizePodcastMinDuration matches Rust FFI normalization across bounds`() {
        val inputs: List<Int?> =
            listOf(null, Int.MIN_VALUE, -10, -1, 0, 1, 60, 86_399, 86_400, 86_401, Int.MAX_VALUE)

        for (raw in inputs) {
            val expected = PodcastFeedSettings(minDurationSecs = raw).normalized().minDurationSecs
            assertEquals(expected, sanitizePodcastMinDuration(raw), "minDuration mismatch for $raw")
        }
    }

    @Test
    fun `sanitizePodcastFilter matches Rust FFI normalization for Unicode whitespace and length`() {
        val rustWhitespaceChars =
            listOf(
                '\u0009',
                '\u000A',
                '\u000B',
                '\u000C',
                '\u000D',
                '\u0020',
                '\u0085',
                '\u00A0',
                '\u1680',
                '\u2000',
                '\u2001',
                '\u2002',
                '\u2003',
                '\u2004',
                '\u2005',
                '\u2006',
                '\u2007',
                '\u2008',
                '\u2009',
                '\u200A',
                '\u2028',
                '\u2029',
                '\u202F',
                '\u205F',
                '\u3000',
            )
        val nonWhitespaceControls = listOf('\u0000', '\u0008', '\u001F', '\u200B', '\uFEFF')

        val inputs =
            buildList<String?> {
                add(null)
                add("")
                add("   ")
                add(rustWhitespaceChars.joinToString(""))
                for (ws in rustWhitespaceChars) {
                    add("${ws}bonus${ws}")
                }
                for (ch in nonWhitespaceControls) {
                    add("${ch}bonus${ch}")
                }
                add("a".repeat(MAX_PODCAST_FILTER_LENGTH))
                add("a".repeat(MAX_PODCAST_FILTER_LENGTH + 25))
                // Supplementary Unicode code points (2 UTF-16 code units each) straddling the 1,024
                // limit.
                add("😀".repeat(MAX_PODCAST_FILTER_LENGTH))
                add("😀".repeat(MAX_PODCAST_FILTER_LENGTH + 10))
                add("a".repeat(MAX_PODCAST_FILTER_LENGTH - 1) + "😀tail")
                add("  " + "😀".repeat(MAX_PODCAST_FILTER_LENGTH + 5) + "\u3000")
            }

        for (raw in inputs) {
            val expected =
                PodcastFeedSettings(includeFilter = raw.orEmpty()).normalized().includeFilter
            assertEquals(
                expected,
                sanitizePodcastFilter(raw),
                "filter mismatch for len=${raw?.length}",
            )
        }
    }
}
