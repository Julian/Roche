package com.grayvines.roche.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class UrlMatchKeyTest {

    @Test
    fun `normalizes scheme www trailing slash tracking query params and fragments`() {
        assertEquals(
            "https://example.com/2026/post",
            canonicalizeUrlMatchKey(
                "http://www.Example.com/2026/post/?utm_source=rss&utm_medium=feed&ref=hn#comments"
            ),
        )
        assertEquals(
            "https://example.com/2026/post",
            canonicalizeUrlMatchKey("https://example.com/2026/post"),
        )
        assertEquals("https://example.com/", canonicalizeUrlMatchKey("https://example.com"))
        assertEquals("https://example.com/", canonicalizeUrlMatchKey("http://www.example.com:80/"))
        assertEquals("https://www.com/page", canonicalizeUrlMatchKey("https://www.com/page/"))
    }

    @Test
    fun `preserves non-default port path case meaningful query params and git ref`() {
        assertEquals(
            "https://example.com:8080/CasePath?a=1&b=2",
            canonicalizeUrlMatchKey(
                "http://example.com:8080/CasePath/?b=2&utm_campaign=x&a=1&fbclid=zzz"
            ),
        )
        assertEquals(
            "https://github.com/org/repo?ref=main",
            canonicalizeUrlMatchKey("https://github.com/org/repo?ref=main"),
        )
        assertEquals(
            "https://blog.example.com/post",
            canonicalizeUrlMatchKey("https://blog.example.com/post?ref=rss"),
        )
        assertEquals(
            "https://news.ycombinator.com/item?id=42001",
            canonicalizeUrlMatchKey("https://news.ycombinator.com/item?id=42001"),
        )
    }

    @Test
    fun `collapses arxiv and youtube variants`() {
        val arxivVariants =
            listOf(
                "http://arxiv.org/abs/2301.07041v2",
                "https://arxiv.org/pdf/2301.07041v3.pdf",
                "https://arxiv.org/html/2301.07041v1/",
                "https://export.arxiv.org/abs/2301.07041",
            )
        for (url in arxivVariants) {
            assertEquals("https://arxiv.org/abs/2301.07041", canonicalizeUrlMatchKey(url))
        }

        val ytVariants =
            listOf(
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                "https://youtu.be/dQw4w9WgXcQ?si=abc&t=42",
                "https://m.youtube.com/watch?v=dQw4w9WgXcQ&feature=share",
                "https://www.youtube.com/shorts/dQw4w9WgXcQ",
                "https://www.youtube.com/embed/dQw4w9WgXcQ",
            )
        for (url in ytVariants) {
            assertEquals("https://youtube.com/watch?v=dQw4w9WgXcQ", canonicalizeUrlMatchKey(url))
        }
    }

    @Test
    fun `rejects non-http credentialed and invalid urls`() {
        assertNull(canonicalizeUrlMatchKey("localpdf://abc"))
        assertNull(canonicalizeUrlMatchKey("https://user:pass@example.com/post"))
        assertNull(canonicalizeUrlMatchKey("https://user:@example.com/post"))
        assertNull(canonicalizeUrlMatchKey("https://:pass@example.com/post"))
        assertNull(canonicalizeUrlMatchKey("not a url"))
        assertNull(canonicalizeUrlMatchKey(""))
    }

    @Test
    fun `matches rust parity edge cases for userinfo ports ipv6 query encoding and youtube`() {
        assertEquals(
            "https://example.com/post",
            canonicalizeUrlMatchKey("https://@example.com/post"),
        )
        assertEquals(
            "https://example.com/post",
            canonicalizeUrlMatchKey("https://:@example.com/post"),
        )
        assertEquals(
            "https://example.com/post",
            canonicalizeUrlMatchKey("https://example.com:443/post"),
        )
        assertEquals(
            "https://example.com:0/post",
            canonicalizeUrlMatchKey("http://example.com:0/post"),
        )
        assertEquals(
            "https://[2001:db8::1]/post",
            canonicalizeUrlMatchKey("http://[2001:0db8::1]:80/post/"),
        )
        assertEquals(
            "https://arxiv.org/abs/2301.07041",
            canonicalizeUrlMatchKey("https://arxiv.org/pdf/2301.07041V2.PDF"),
        )
        assertEquals(
            "https://example.com/search?f=[1]|{2}^`\\&q=a%27b",
            canonicalizeUrlMatchKey("https://example.com/search?q=a'b&f=[1]|{2}^`\\"),
        )
        assertEquals(
            "https://youtube.com/watch?v=dQw4w9WgXcQ",
            canonicalizeUrlMatchKey("https://youtu.be/dQw4w9WgXcQ?si=a|b#[frag]"),
        )
        assertEquals(
            "https://youtube.com/watch?v=dQw4w9WgXcQ",
            canonicalizeUrlMatchKey("https://www.youtube.com/a/../watch?v=dQw4w9WgXcQ&t=42"),
        )
        assertEquals(
            "https://youtube.com/watch?v=dQw4w9WgXcQ",
            canonicalizeUrlMatchKey("https://www.youtube.com/watch?v=&v=dQw4w9WgXcQ"),
        )
        assertEquals(
            "https://youtu.be//dQw4w9WgXcQ",
            canonicalizeUrlMatchKey("https://youtu.be//dQw4w9WgXcQ"),
        )
        assertEquals(
            "https://youtube.com//shorts/dQw4w9WgXcQ",
            canonicalizeUrlMatchKey("https://www.youtube.com//shorts/dQw4w9WgXcQ"),
        )
    }
}
