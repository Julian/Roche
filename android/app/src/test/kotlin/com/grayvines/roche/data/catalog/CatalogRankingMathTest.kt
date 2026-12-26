package com.grayvines.roche.data.catalog

import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ranking.EpRankingEngine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CatalogRankingMathTest {
    @Test
    fun `empty compared lists produce empty stub bands`() {
        val stubBands = splitComparedStubBands(emptyList(), emptyMap(), hasUncomparedEntries = true)

        assertTrue(stubBands.bandAbove.isEmpty())
        assertTrue(stubBands.bandZeroCompared.isEmpty())
        assertTrue(stubBands.bandBelow.isEmpty())
    }

    @Test
    fun `without uncompared entries all items land in bandAbove in score order`() {
        val pairs =
            listOf(
                "e-high-z" to "zeta",
                "e-high-a" to "Alpha",
                "e-mid-2" to "Beta",
                "e-mid-1" to "beta",
                "e-low" to "Gamma",
            )
        val entries = pairs.map { (id, title) -> entry(id, title) }
        val stubs = pairs.map { (id, title) -> ComparedMemberStub(id, EntryKind.SONG, title) }
        val scores =
            mapOf(
                "e-high-z" to EpRankingEngine.Score(mean = 1.5 + 1e-6, variance = 0.5),
                "e-high-a" to EpRankingEngine.Score(mean = 1.5, variance = 0.5),
                "e-mid-2" to EpRankingEngine.Score(mean = 0.0, variance = 0.5),
                "e-mid-1" to EpRankingEngine.Score(mean = 0.0, variance = 0.5),
                "e-low" to EpRankingEngine.Score(mean = -1.2, variance = 0.5),
            )

        val expectedIds = sortEntriesByScoreAndTitle(entries, scores).map { it.id }
        val stubBands = splitComparedStubBands(stubs, scores, hasUncomparedEntries = false)

        assertEquals(listOf("e-high-a", "e-high-z", "e-mid-1", "e-mid-2", "e-low"), expectedIds)
        assertEquals(expectedIds, stubBands.bandAbove.map { it.id })
        assertTrue(stubBands.bandZeroCompared.isEmpty())
        assertTrue(stubBands.bandBelow.isEmpty())
    }

    @Test
    fun `with uncompared entries stubs partition cleanly across bands and ties`() {
        val pairs =
            listOf(
                "above-z" to "Zebra",
                "above-a" to "apple",
                "zero-b" to "Middle B",
                "zero-a" to "middle a",
                "zero-neg-eps" to "Anchor",
                "below-2" to "Same",
                "below-1" to "same",
                "below-deep" to "Deep",
            )
        val stubs = pairs.map { (id, title) -> ComparedMemberStub(id, EntryKind.SONG, title) }
        val scores =
            mapOf(
                "above-z" to EpRankingEngine.Score(mean = 2.0 + 1e-6, variance = 0.5),
                "above-a" to EpRankingEngine.Score(mean = 2.0, variance = 0.5),
                "zero-b" to EpRankingEngine.Score(mean = 4e-6, variance = 0.5),
                "zero-a" to EpRankingEngine.Score(mean = 0.0, variance = 0.5),
                "zero-neg-eps" to EpRankingEngine.Score(mean = -4e-6, variance = 0.5),
                "below-2" to EpRankingEngine.Score(mean = -0.5, variance = 0.5),
                "below-1" to EpRankingEngine.Score(mean = -0.5 - 1e-6, variance = 0.5),
                "below-deep" to EpRankingEngine.Score(mean = -2.0, variance = 0.5),
            )

        val stubBands = splitComparedStubBands(stubs, scores, hasUncomparedEntries = true)

        assertEquals(listOf("above-a", "above-z"), stubBands.bandAbove.map { it.id })
        assertEquals(
            listOf("zero-neg-eps", "zero-a", "zero-b"),
            stubBands.bandZeroCompared.map { it.id },
        )
        assertEquals(listOf("below-1", "below-2", "below-deep"), stubBands.bandBelow.map { it.id })
    }

    @Test
    fun `ascending anchor split keeps bandZeroCompared aligned with defaultBucket`() {
        val pairs =
            listOf(
                "c00" to "Alpha",
                "c01" to "Beta",
                "c02" to "Gamma",
            )
        val stubs = pairs.map { (id, title) -> ComparedMemberStub(id, EntryKind.SONG, title) }
        val scores =
            mapOf(
                "c00" to EpRankingEngine.Score(mean = 0.0, variance = 0.5),
                "c01" to EpRankingEngine.Score(mean = 5.77e-6, variance = 0.5),
                "c02" to EpRankingEngine.Score(mean = -9.30e-6, variance = 0.5),
            )

        val quantiles = computeQuantilesWithUncompared(scores, uncomparedCount = 10)
        val stubBands = splitComparedStubBands(stubs, scores, hasUncomparedEntries = true)

        assertNotNull(quantiles.defaultBucket)
        assertEquals(listOf("c01"), stubBands.bandAbove.map { it.id })
        assertEquals(listOf("c00", "c02"), stubBands.bandZeroCompared.map { it.id })
        assertTrue(stubBands.bandBelow.isEmpty())
        for (zeroItem in stubBands.bandZeroCompared) {
            assertEquals(quantiles.defaultBucket, quantiles.bucketByComparedId[zeroItem.id])
        }
    }

    @Test
    fun `single item and all zero compared inputs partition cleanly for stubs`() {
        val singleStub = listOf(ComparedMemberStub("solo", EntryKind.SONG, "Solo"))

        val aboveScores = mapOf("solo" to EpRankingEngine.Score(mean = 1.0, variance = 0.5))
        val aboveStubs =
            splitComparedStubBands(singleStub, aboveScores, hasUncomparedEntries = true)
        assertEquals(listOf("solo"), aboveStubs.bandAbove.map { it.id })
        assertTrue(aboveStubs.bandZeroCompared.isEmpty())
        assertTrue(aboveStubs.bandBelow.isEmpty())

        val zeroScores = mapOf("solo" to EpRankingEngine.Score(mean = 0.0, variance = 0.5))
        val zeroStubs = splitComparedStubBands(singleStub, zeroScores, hasUncomparedEntries = true)
        assertTrue(zeroStubs.bandAbove.isEmpty())
        assertEquals(listOf("solo"), zeroStubs.bandZeroCompared.map { it.id })
        assertTrue(zeroStubs.bandBelow.isEmpty())

        val belowScores = mapOf("solo" to EpRankingEngine.Score(mean = -1.0, variance = 0.5))
        val belowStubs =
            splitComparedStubBands(singleStub, belowScores, hasUncomparedEntries = true)
        assertTrue(belowStubs.bandAbove.isEmpty())
        assertTrue(belowStubs.bandZeroCompared.isEmpty())
        assertEquals(listOf("solo"), belowStubs.bandBelow.map { it.id })

        val allZeroPairs = listOf("z-2" to "Echo", "z-1" to "echo", "z-0" to "Alpha")
        val allZeroStubs = allZeroPairs.map { (id, title) ->
            ComparedMemberStub(id, EntryKind.SONG, title)
        }
        val allZeroScores = mapOf("z-2" to EpRankingEngine.Score(mean = 0.0, variance = 0.5))
        val allZeroStubBands =
            splitComparedStubBands(allZeroStubs, allZeroScores, hasUncomparedEntries = true)
        assertTrue(allZeroStubBands.bandAbove.isEmpty())
        assertEquals(listOf("z-0", "z-1", "z-2"), allZeroStubBands.bandZeroCompared.map { it.id })
        assertTrue(allZeroStubBands.bandBelow.isEmpty())
    }

    @Test
    fun `tie breaking strips inline math and HTML tags identically for sorting and band splits`() {
        val pairs =
            listOf(
                "z" to "<i>Zebra</i>",
                "b" to "Banana",
                "a" to "<i>Aardvark</i>",
                "w" to "H<sub>2</sub>O",
            )
        val entries = pairs.map { (id, title) -> entry(id, title) }
        val stubs = pairs.map { (id, title) -> ComparedMemberStub(id, EntryKind.BOOK, title) }
        val scores = pairs.associate { (id, _) ->
            id to EpRankingEngine.Score(mean = 0.0, variance = 0.5)
        }

        assertEquals(
            listOf("a", "b", "w", "z"),
            sortEntriesByScoreAndTitle(entries, scores).map { it.id },
        )
        val stubBands = splitComparedStubBands(stubs, scores, hasUncomparedEntries = true)
        assertEquals(listOf("a", "b", "w", "z"), stubBands.bandZeroCompared.map { it.id })
    }

    @Test
    fun `duplicate IDs, non-finite scores, and missing scores preserve every distinct element`() {
        val dupEntries = listOf(entry("dup", "<i>Zeta</i>"), entry("dup", "Alpha"))
        val sortedDups = sortEntriesByScoreAndTitle(dupEntries, emptyMap())
        assertEquals(listOf("Alpha", "<i>Zeta</i>"), sortedDups.map { it.title })

        val dupStubs =
            listOf(
                ComparedMemberStub("dup", EntryKind.SONG, "<i>Zeta</i>"),
                ComparedMemberStub("dup", EntryKind.SONG, "Alpha"),
            )
        val dupBands = splitComparedStubBands(dupStubs, emptyMap(), hasUncomparedEntries = true)
        assertEquals(listOf("Alpha", "<i>Zeta</i>"), dupBands.bandZeroCompared.map { it.title })
        assertTrue(dupBands.bandAbove.isEmpty())
        assertTrue(dupBands.bandBelow.isEmpty())

        val edgeStubs =
            listOf(
                ComparedMemberStub("neg-inf", EntryKind.SONG, "NegInf"),
                ComparedMemberStub("neg-zero", EntryKind.SONG, "NegZero"),
                ComparedMemberStub("missing", EntryKind.SONG, "Missing"),
                ComparedMemberStub("pos-inf", EntryKind.SONG, "PosInf"),
                ComparedMemberStub("nan-item", EntryKind.SONG, "NaN"),
            )
        val edgeScores =
            mapOf(
                "neg-inf" to EpRankingEngine.Score(mean = Double.NEGATIVE_INFINITY, variance = 0.5),
                "neg-zero" to EpRankingEngine.Score(mean = -0.0, variance = 0.5),
                "pos-inf" to EpRankingEngine.Score(mean = Double.POSITIVE_INFINITY, variance = 0.5),
                "nan-item" to EpRankingEngine.Score(mean = Double.NaN, variance = 0.5),
            )
        val edgeBands = splitComparedStubBands(edgeStubs, edgeScores, hasUncomparedEntries = true)
        assertEquals(listOf("neg-inf"), edgeBands.bandBelow.map { it.id })
        assertEquals(listOf("missing", "neg-zero"), edgeBands.bandZeroCompared.map { it.id })
        assertEquals(2, edgeBands.bandAbove.size)
        assertEquals(
            edgeStubs.map { it.id }.toSet(),
            (edgeBands.bandAbove + edgeBands.bandZeroCompared + edgeBands.bandBelow)
                .map { it.id }
                .toSet(),
        )
    }

    private fun entry(id: String, title: String): CatalogEntryItem =
        CatalogEntryItem(
            id = id,
            kind = EntryKind.SONG,
            title = title,
            creators = emptyList(),
            url = null,
            publishedAt = null,
            releaseYear = null,
            summary = null,
            thumbnailUrl = null,
            identifiers = emptyList(),
        )
}
