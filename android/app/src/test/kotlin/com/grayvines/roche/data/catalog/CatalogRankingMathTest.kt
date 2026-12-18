package com.grayvines.roche.data.catalog

import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ranking.EpRankingEngine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CatalogRankingMathTest {
    @Test
    fun `empty compared lists produce empty bands for entries and stubs`() {
        val entryBands = splitComparedBands(emptyList(), emptyMap(), hasUncomparedEntries = true)
        val stubBands = splitComparedStubBands(emptyList(), emptyMap(), hasUncomparedEntries = true)

        assertTrue(entryBands.bandAbove.isEmpty())
        assertTrue(entryBands.bandZeroCompared.isEmpty())
        assertTrue(entryBands.bandBelow.isEmpty())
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
        val entryBands = splitComparedBands(entries, scores, hasUncomparedEntries = false)
        val stubBands = splitComparedStubBands(stubs, scores, hasUncomparedEntries = false)

        assertEquals(listOf("e-high-a", "e-high-z", "e-mid-1", "e-mid-2", "e-low"), expectedIds)
        assertEquals(expectedIds, entryBands.bandAbove.map { it.id })
        assertEquals(expectedIds, stubBands.bandAbove.map { it.id })
        assertTrue(entryBands.bandZeroCompared.isEmpty())
        assertTrue(entryBands.bandBelow.isEmpty())
        assertTrue(stubBands.bandZeroCompared.isEmpty())
        assertTrue(stubBands.bandBelow.isEmpty())
    }

    @Test
    fun `with uncompared entries entries and stubs partition identically across bands and ties`() {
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
        val entries = pairs.map { (id, title) -> entry(id, title) }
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

        val entryBands = splitComparedBands(entries, scores, hasUncomparedEntries = true)
        val stubBands = splitComparedStubBands(stubs, scores, hasUncomparedEntries = true)

        assertEquals(listOf("above-a", "above-z"), entryBands.bandAbove.map { it.id })
        assertEquals(
            listOf("zero-neg-eps", "zero-a", "zero-b"),
            entryBands.bandZeroCompared.map { it.id },
        )
        assertEquals(listOf("below-1", "below-2", "below-deep"), entryBands.bandBelow.map { it.id })
        assertBandParity(entryBands, stubBands)
    }

    @Test
    fun `ascending anchor split keeps bandZeroCompared aligned with defaultBucket`() {
        val pairs =
            listOf(
                "c00" to "Alpha",
                "c01" to "Beta",
                "c02" to "Gamma",
            )
        val entries = pairs.map { (id, title) -> entry(id, title) }
        val stubs = pairs.map { (id, title) -> ComparedMemberStub(id, EntryKind.SONG, title) }
        val scores =
            mapOf(
                "c00" to EpRankingEngine.Score(mean = 0.0, variance = 0.5),
                "c01" to EpRankingEngine.Score(mean = 5.77e-6, variance = 0.5),
                "c02" to EpRankingEngine.Score(mean = -9.30e-6, variance = 0.5),
            )

        val quantiles = computeQuantilesWithUncompared(scores, uncomparedCount = 10)
        val entryBands = splitComparedBands(entries, scores, hasUncomparedEntries = true)
        val stubBands = splitComparedStubBands(stubs, scores, hasUncomparedEntries = true)

        assertNotNull(quantiles.defaultBucket)
        assertEquals(listOf("c01"), entryBands.bandAbove.map { it.id })
        assertEquals(listOf("c00", "c02"), entryBands.bandZeroCompared.map { it.id })
        assertTrue(entryBands.bandBelow.isEmpty())
        for (zeroItem in entryBands.bandZeroCompared) {
            assertEquals(quantiles.defaultBucket, quantiles.bucketByComparedId[zeroItem.id])
        }
        assertBandParity(entryBands, stubBands)
    }

    @Test
    fun `single item and all zero compared inputs partition cleanly for entries and stubs`() {
        val singleEntry = listOf(entry("solo", "Solo"))
        val singleStub = listOf(ComparedMemberStub("solo", EntryKind.SONG, "Solo"))

        val aboveScores = mapOf("solo" to EpRankingEngine.Score(mean = 1.0, variance = 0.5))
        val aboveEntries = splitComparedBands(singleEntry, aboveScores, hasUncomparedEntries = true)
        val aboveStubs =
            splitComparedStubBands(singleStub, aboveScores, hasUncomparedEntries = true)
        assertEquals(listOf("solo"), aboveEntries.bandAbove.map { it.id })
        assertTrue(aboveEntries.bandZeroCompared.isEmpty())
        assertTrue(aboveEntries.bandBelow.isEmpty())
        assertBandParity(aboveEntries, aboveStubs)

        val zeroScores = mapOf("solo" to EpRankingEngine.Score(mean = 0.0, variance = 0.5))
        val zeroEntries = splitComparedBands(singleEntry, zeroScores, hasUncomparedEntries = true)
        val zeroStubs = splitComparedStubBands(singleStub, zeroScores, hasUncomparedEntries = true)
        assertTrue(zeroEntries.bandAbove.isEmpty())
        assertEquals(listOf("solo"), zeroEntries.bandZeroCompared.map { it.id })
        assertTrue(zeroEntries.bandBelow.isEmpty())
        assertBandParity(zeroEntries, zeroStubs)

        val belowScores = mapOf("solo" to EpRankingEngine.Score(mean = -1.0, variance = 0.5))
        val belowEntries = splitComparedBands(singleEntry, belowScores, hasUncomparedEntries = true)
        val belowStubs =
            splitComparedStubBands(singleStub, belowScores, hasUncomparedEntries = true)
        assertTrue(belowEntries.bandAbove.isEmpty())
        assertTrue(belowEntries.bandZeroCompared.isEmpty())
        assertEquals(listOf("solo"), belowEntries.bandBelow.map { it.id })
        assertBandParity(belowEntries, belowStubs)

        val allZeroPairs = listOf("z-2" to "Echo", "z-1" to "echo", "z-0" to "Alpha")
        val allZeroEntries = allZeroPairs.map { (id, title) -> entry(id, title) }
        val allZeroStubs = allZeroPairs.map { (id, title) ->
            ComparedMemberStub(id, EntryKind.SONG, title)
        }
        val allZeroScores = mapOf("z-2" to EpRankingEngine.Score(mean = 0.0, variance = 0.5))
        val allZeroEntryBands =
            splitComparedBands(allZeroEntries, allZeroScores, hasUncomparedEntries = true)
        val allZeroStubBands =
            splitComparedStubBands(allZeroStubs, allZeroScores, hasUncomparedEntries = true)
        assertTrue(allZeroEntryBands.bandAbove.isEmpty())
        assertEquals(listOf("z-0", "z-1", "z-2"), allZeroEntryBands.bandZeroCompared.map { it.id })
        assertTrue(allZeroEntryBands.bandBelow.isEmpty())
        assertBandParity(allZeroEntryBands, allZeroStubBands)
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
        val entryBands = splitComparedBands(entries, scores, hasUncomparedEntries = true)
        val stubBands = splitComparedStubBands(stubs, scores, hasUncomparedEntries = true)
        assertEquals(listOf("a", "b", "w", "z"), entryBands.bandZeroCompared.map { it.id })
        assertBandParity(entryBands, stubBands)
    }

    @Test
    fun `duplicate IDs, non-finite scores, and missing scores preserve every distinct element`() {
        val dupEntries = listOf(entry("dup", "<i>Zeta</i>"), entry("dup", "Alpha"))
        val sortedDups = sortEntriesByScoreAndTitle(dupEntries, emptyMap())
        assertEquals(listOf("Alpha", "<i>Zeta</i>"), sortedDups.map { it.title })

        val dupBands = splitComparedBands(dupEntries, emptyMap(), hasUncomparedEntries = true)
        assertEquals(listOf("Alpha", "<i>Zeta</i>"), dupBands.bandZeroCompared.map { it.title })
        assertTrue(dupBands.bandAbove.isEmpty())
        assertTrue(dupBands.bandBelow.isEmpty())

        val edgeEntries =
            listOf(
                entry("neg-inf", "NegInf"),
                entry("neg-zero", "NegZero"),
                entry("missing", "Missing"),
                entry("pos-inf", "PosInf"),
                entry("nan-item", "NaN"),
            )
        val edgeScores =
            mapOf(
                "neg-inf" to EpRankingEngine.Score(mean = Double.NEGATIVE_INFINITY, variance = 0.5),
                "neg-zero" to EpRankingEngine.Score(mean = -0.0, variance = 0.5),
                "pos-inf" to EpRankingEngine.Score(mean = Double.POSITIVE_INFINITY, variance = 0.5),
                "nan-item" to EpRankingEngine.Score(mean = Double.NaN, variance = 0.5),
            )
        val edgeBands = splitComparedBands(edgeEntries, edgeScores, hasUncomparedEntries = true)
        assertEquals(listOf("neg-inf"), edgeBands.bandBelow.map { it.id })
        assertEquals(listOf("missing", "neg-zero"), edgeBands.bandZeroCompared.map { it.id })
        assertEquals(2, edgeBands.bandAbove.size)
        assertEquals(
            edgeEntries.map { it.id }.toSet(),
            (edgeBands.bandAbove + edgeBands.bandZeroCompared + edgeBands.bandBelow)
                .map { it.id }
                .toSet(),
        )
    }

    private fun assertBandParity(entryBands: ComparedBands, stubBands: ComparedStubBands) {
        assertEquals(entryBands.bandAbove.map { it.id }, stubBands.bandAbove.map { it.id })
        assertEquals(
            entryBands.bandZeroCompared.map { it.id },
            stubBands.bandZeroCompared.map { it.id },
        )
        assertEquals(entryBands.bandBelow.map { it.id }, stubBands.bandBelow.map { it.id })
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
