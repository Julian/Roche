package com.grayvines.roche.ui

import com.grayvines.roche.ui.catalog.formatActiveDrawSubtitle
import com.grayvines.roche.ui.catalog.formatDrawReleaseYear
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ActiveDrawSubtitleTest {
    @Test
    fun `formats creator and four-digit ISO year with middle dot`() {
        assertEquals("Miles Davis · 1959", formatActiveDrawSubtitle("Miles Davis", "1959"))
        assertEquals("Radiohead · 2000", formatActiveDrawSubtitle("Radiohead", "2000-10-02"))
        assertEquals(
            "Boards of Canada · 1998",
            formatActiveDrawSubtitle("Boards of Canada", "1998/04"),
        )
    }

    @Test
    fun `preserves non-ISO decade and range release dates verbatim`() {
        assertEquals("2020s", formatDrawReleaseYear("2020s"))
        assertEquals("1984–1986", formatDrawReleaseYear("1984–1986"))
        assertEquals("c. 1968", formatDrawReleaseYear("c. 1968"))
        assertEquals("Various · 1960s", formatActiveDrawSubtitle("Various", "1960s"))
        assertEquals("Author · 1984–1986", formatActiveDrawSubtitle("Author", "1984–1986"))
        assertNull(formatDrawReleaseYear("   "))
    }

    @Test
    fun `handles missing creator or missing release date cleanly`() {
        assertEquals("1972", formatActiveDrawSubtitle("", "1972"))
        assertEquals("1959", formatActiveDrawSubtitle("   ", " 1959 "))
        assertEquals("The Beatles", formatActiveDrawSubtitle("The Beatles", ""))
        assertEquals("", formatActiveDrawSubtitle("   ", "  "))
    }

    @Test
    fun `strips inline math and markup delimiters from creator name`() {
        assertEquals("Alpha Band · 1995", formatActiveDrawSubtitle("\$Alpha\$ Band", "1995"))
        assertEquals(
            "Miles & Co. · 1959",
            formatActiveDrawSubtitle("<i>Miles</i> &amp; Co.", "1959"),
        )
        assertEquals("1995", formatActiveDrawSubtitle("<i>   </i>", "1995"))
    }
}
