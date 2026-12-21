package com.grayvines.roche.core

import com.grayvines.roche.data.local.BOARD_SORT_TITLE_EXPR
import com.grayvines.roche.data.local.ENTRY_SORT_TITLE_EXPR
import com.grayvines.roche.data.local.sqlSortTitleExpr
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SortUtilsTest {
    @Test
    fun `stripLeadingSortArticle strips a single English leading article only when remainder is non-empty`() {
        assertEquals("Beatles", stripLeadingSortArticle("The Beatles"))
        assertEquals("Beatles", stripLeadingSortArticle("Beatles"))
        assertEquals("Strokes", stripLeadingSortArticle("  The   Strokes "))
        assertEquals("VELVET UNDERGROUND", stripLeadingSortArticle("THE VELVET UNDERGROUND"))
        assertEquals("Clockwork Orange", stripLeadingSortArticle("A Clockwork Orange"))
        assertEquals("American Tail", stripLeadingSortArticle("An American Tail"))
        assertEquals("The", stripLeadingSortArticle("The"))
        assertEquals("The", stripLeadingSortArticle("The   "))
        assertEquals("A", stripLeadingSortArticle("A"))
        assertEquals("An", stripLeadingSortArticle("An"))
        assertEquals("There Will Be Blood", stripLeadingSortArticle("There Will Be Blood"))
        assertEquals("Ant-Man", stripLeadingSortArticle("Ant-Man"))
        assertEquals("A-ha", stripLeadingSortArticle("A-ha"))
        assertEquals("The", stripLeadingSortArticle("The The"))
        assertEquals("A", stripLeadingSortArticle("A A"))
        assertEquals("A Team", stripLeadingSortArticle("The A Team"))
        assertEquals("Die Hard", stripLeadingSortArticle("Die Hard"))
        assertEquals("La La Land", stripLeadingSortArticle("La La Land"))
        assertEquals("Los Angeles", stripLeadingSortArticle("Los Angeles"))
        assertEquals("El Camino", stripLeadingSortArticle("El Camino"))
        assertEquals("", stripLeadingSortArticle(""))
        assertEquals("", stripLeadingSortArticle("   "))
    }

    @Test
    fun `sortTitleKey and comparator produce deterministic article-ignoring total order`() {
        assertEquals("beatles", sortTitleKey("The Beatles"))
        assertEquals("beatles", sortTitleKey("Beatles"))
        assertEquals("strokes", sortTitleKey("  The   Strokes "))
        assertEquals("clockwork orange", sortTitleKey("A Clockwork Orange"))
        assertEquals("american tail", sortTitleKey("An American Tail"))
        assertEquals("the", sortTitleKey("The"))
        assertEquals("a", sortTitleKey("A"))
        assertEquals("an", sortTitleKey("An"))
        assertEquals("there will be blood", sortTitleKey("There Will Be Blood"))
        assertEquals("ant-man", sortTitleKey("Ant-Man"))
        assertEquals("a-ha", sortTitleKey("A-ha"))

        assertTrue(compareTitlesIgnoringArticles("Beatles", "The Beatles") < 0)
        assertTrue(compareTitlesIgnoringArticles("The Beatles", "Beatles") > 0)
        assertTrue(compareTitlesIgnoringArticles("The Web", "Web") < 0)
        assertEquals(0, compareTitlesIgnoringArticles("The Beatles", "the beatles"))

        val titles =
            listOf(
                "The Strokes",
                "There Will Be Blood",
                "The Beatles",
                "Beatles",
                "A-ha",
                "An American Tail",
                "Ant-Man",
                "A Clockwork Orange",
                "The",
                "A",
                "An",
                "Die Hard",
                "La La Land",
            )
        assertEquals(
            listOf(
                "A",
                "A-ha",
                "An American Tail",
                "An",
                "Ant-Man",
                "Beatles",
                "The Beatles",
                "A Clockwork Orange",
                "Die Hard",
                "La La Land",
                "The Strokes",
                "The",
                "There Will Be Blood",
            ),
            titles.sortedWith(SORT_TITLE_COMPARATOR),
        )
    }

    @Test
    fun `DAO SQL sort constants stay in lockstep with sqlSortTitleExpr helper`() {
        assertEquals(sqlSortTitleExpr("e.title"), ENTRY_SORT_TITLE_EXPR)
        assertEquals(sqlSortTitleExpr("title"), BOARD_SORT_TITLE_EXPR)
    }
}
