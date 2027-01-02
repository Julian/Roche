package com.grayvines.roche.core

import com.grayvines.roche.data.remote.MAX_EPUB_MEDIA_BYTES
import com.grayvines.roche.data.remote.MAX_MEDIA_BYTES
import com.grayvines.roche.data.remote.maxMediaBytesForType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import uniffi.roche_core.EpubReadingPosition

private const val DELTA = 1e-6
private const val ZERO = 0.0
private const val HALF = 0.5
private const val ONE = 1.0
private const val WEIGHT_SHORT = 1_000.0
private const val WEIGHT_LONG = 3_000.0
private const val WEIGHT_ONE_MIN_CHARS = 1_150.0
private const val WEIGHT_TWO_MIN_CHARS = 2_300.0
private const val WEIGHT_TINY_CHARS = 100.0
private const val TOTAL_MINUTES_HUNDRED = 100
private const val EXPECTED_REMAINING_MINUTES = 38
private const val EXPECTED_THREE_MINUTES = 3
private const val EXPECTED_HUNDRED_MIB = 100L * 1024L * 1024L
private const val EXPECTED_FIFTY_MIB = 50L * 1024L * 1024L
private const val BASE_NOW_MS = 1_780_272_000_000L
private const val HLC_FIRST = "001780272000000-0001-peer-a"
private const val HLC_SECOND = "001780272001000-0001-peer-b"
private const val HLC_OLDER = "001780271999000-0001-peer-a"
private const val HLC_ROGUE_FUTURE = "009999999999999-0001-rogue"
private const val LOCAL_PEER_ID = "local-peer"
private const val FRAG_SEC_INTRO = "prose-sec-intro"
private const val FRAG_SEC_TWO = "prose-sec-2"
private const val PROGRESS_FINISH_BOUNDARY = 0.98
private const val PROGRESS_NEAR_END = 0.995
private const val PROGRESS_OVER = 2.5
private const val PROGRESS_NEGATIVE = -0.25
private const val PROGRESS_CHAPTER_MID = 0.42
private const val PROGRESS_CHAPTER_NEXT = 0.75
private const val PROGRESS_TENTH = 0.1
private const val PROGRESS_THREE_QUARTERS = 0.75
private const val EXPECTED_TOC_ROOT_CH2 = 2
private const val EXPECTED_TOC_SUB_CH2 = 3

class EpubPositionAndProgressTest {

    @Test
    fun `local epub and local document url predicates handle case whitespace and invalid schemes`() {
        assertEquals("localepub://", LOCAL_EPUB_SCHEME)

        assertTrue(isLocalEpubUrl("localepub://book-1"))
        assertTrue(isLocalEpubUrl("  LOCALEPUB://book-2/file.epub  "))
        assertTrue(isLocalEpubUrl("LocalEpub://book-3"))
        assertTrue(isLocalDocumentUrl("localepub://book-1"))
        assertTrue(isLocalDocumentUrl("  LOCALPDF://paper-1  "))

        assertFalse(isLocalEpubUrl("localpdf://paper-1"))
        assertFalse(isLocalEpubUrl("https://example.com/book.epub"))
        assertFalse(isLocalEpubUrl("localepub:/bad"))
        assertFalse(isLocalEpubUrl("local-epub://book-1"))
        assertFalse(isLocalEpubUrl(""))
        assertFalse(isLocalEpubUrl("   "))
        assertFalse(isLocalEpubUrl(null))

        assertFalse(isLocalDocumentUrl("https://example.com/book.epub"))
        assertFalse(isLocalDocumentUrl("localepub:/bad"))
        assertFalse(isLocalDocumentUrl(null))
    }

    @Test
    fun `clampNonFinishEpubProgress bounds finish threshold negatives and non-finite inputs`() {
        assertEquals(
            MAX_NON_FINISH_EPUB_PROGRESS,
            clampNonFinishEpubProgress(PROGRESS_FINISH_BOUNDARY),
            DELTA,
        )
        assertEquals(
            MAX_NON_FINISH_EPUB_PROGRESS,
            clampNonFinishEpubProgress(PROGRESS_NEAR_END),
            DELTA,
        )
        assertEquals(MAX_NON_FINISH_EPUB_PROGRESS, clampNonFinishEpubProgress(ONE), DELTA)
        assertEquals(MAX_NON_FINISH_EPUB_PROGRESS, clampNonFinishEpubProgress(PROGRESS_OVER), DELTA)
        assertEquals(HALF, clampNonFinishEpubProgress(HALF), DELTA)
        assertEquals(ZERO, clampNonFinishEpubProgress(ZERO), DELTA)
        assertEquals(ZERO, clampNonFinishEpubProgress(PROGRESS_NEGATIVE), DELTA)
        assertEquals(ZERO, clampNonFinishEpubProgress(Double.NaN), DELTA)
        assertEquals(ZERO, clampNonFinishEpubProgress(Double.POSITIVE_INFINITY), DELTA)
        assertEquals(ZERO, clampNonFinishEpubProgress(Double.NEGATIVE_INFINITY), DELTA)
    }

    @Test
    fun `computeWeightedEpubProgress handles weighted chapters zero fallback and clamping`() {
        assertEquals(ZERO, computeWeightedEpubProgress(emptyList(), 0, HALF), DELTA)

        val weights = listOf(WEIGHT_SHORT, WEIGHT_LONG, WEIGHT_SHORT)
        assertEquals(PROGRESS_TENTH, computeWeightedEpubProgress(weights, 0, HALF), DELTA)
        assertEquals(HALF, computeWeightedEpubProgress(weights, 1, HALF), DELTA)
        assertEquals(ONE, computeWeightedEpubProgress(weights, 2, ONE), DELTA)
        assertEquals(ZERO, computeWeightedEpubProgress(weights, 0, Double.NaN), DELTA)

        val invalidWeights = listOf(ZERO, Double.NaN)
        assertEquals(
            PROGRESS_THREE_QUARTERS,
            computeWeightedEpubProgress(invalidWeights, 1, HALF),
            DELTA,
        )
    }

    @Test
    fun `findLinearNeighbors and isLastLinearSpineIndex skip non-linear colophon items`() {
        val withTrailingColophon = listOf(true, true, false)
        assertEquals(null to 1, findLinearNeighbors(withTrailingColophon, 0))
        assertEquals(0 to null, findLinearNeighbors(withTrailingColophon, 1))
        assertEquals(1 to null, findLinearNeighbors(withTrailingColophon, 2))

        assertFalse(isLastLinearSpineIndex(withTrailingColophon, 0))
        assertTrue(isLastLinearSpineIndex(withTrailingColophon, 1))
        assertFalse(isLastLinearSpineIndex(withTrailingColophon, 2))

        val withMiddleNonLinear = listOf(true, false, true)
        assertEquals(null to 2, findLinearNeighbors(withMiddleNonLinear, 0))
        assertEquals(0 to null, findLinearNeighbors(withMiddleNonLinear, 2))

        assertEquals(null to null, findLinearNeighbors(emptyList(), 0))
        assertFalse(isLastLinearSpineIndex(emptyList(), 0))
        assertEquals(null to 1, findLinearNeighbors(listOf(false, false), 0))
    }

    @Test
    fun `findActiveTocIndex prefers exact fragment then chapter root then nearest preceding`() {
        val spineIndices = listOf<Int?>(0, 0, 1, 1, 2)
        val fragments = listOf(null, FRAG_SEC_INTRO, null, FRAG_SEC_TWO, null)

        assertEquals(
            EXPECTED_TOC_SUB_CH2,
            findActiveTocIndex(spineIndices, fragments, spineIndex = 1, activeFragment = "#sec-2"),
        )
        assertEquals(
            EXPECTED_TOC_SUB_CH2,
            findActiveTocIndex(
                spineIndices,
                fragments,
                spineIndex = 1,
                activeFragment = FRAG_SEC_TWO,
            ),
        )
        assertEquals(
            EXPECTED_TOC_ROOT_CH2,
            findActiveTocIndex(spineIndices, fragments, spineIndex = 1, activeFragment = null),
        )
        assertEquals(
            EXPECTED_TOC_ROOT_CH2,
            findActiveTocIndex(
                spineIndices,
                fragments,
                spineIndex = 1,
                activeFragment = "unmatched-anchor",
            ),
        )
        assertEquals(
            0,
            findActiveTocIndex(
                tocSpineIndices = listOf(0, 2),
                tocFragments = listOf(null, null),
                spineIndex = 1,
                activeFragment = null,
            ),
        )
        assertNull(
            findActiveTocIndex(emptyList(), emptyList(), spineIndex = 0, activeFragment = null)
        )
    }

    @Test
    fun `estimateRemainingEpubMinutes supports total reading minutes and char weight fallback`() {
        val weights = listOf(WEIGHT_SHORT, WEIGHT_LONG)
        assertEquals(
            TOTAL_MINUTES_HUNDRED,
            estimateRemainingEpubMinutes(weights, 0, ZERO, TOTAL_MINUTES_HUNDRED),
        )
        assertEquals(
            EXPECTED_REMAINING_MINUTES,
            estimateRemainingEpubMinutes(weights, 1, HALF, TOTAL_MINUTES_HUNDRED),
        )
        assertEquals(0, estimateRemainingEpubMinutes(weights, 1, ONE, TOTAL_MINUTES_HUNDRED))
        assertNull(estimateRemainingEpubMinutes(weights, 0, ZERO, 0))

        val charWeights = listOf(WEIGHT_ONE_MIN_CHARS, WEIGHT_TWO_MIN_CHARS)
        assertEquals(
            EXPECTED_THREE_MINUTES,
            estimateRemainingEpubMinutes(charWeights, 0, ZERO, null),
        )
        assertEquals(1, estimateRemainingEpubMinutes(charWeights, 1, HALF, null))
        assertEquals(0, estimateRemainingEpubMinutes(charWeights, 1, ONE, null))
        assertNull(estimateRemainingEpubMinutes(listOf(WEIGHT_TINY_CHARS), 0, ZERO, null))
        assertNull(estimateRemainingEpubMinutes(emptyList(), 0, ZERO, null))
    }

    @Test
    fun `epub position metadata roundtrips via UniFFI is idempotent rejects regressions and clamps rogue HLC`() {
        assertFalse(mayContainEpubPositionKey(null))
        assertFalse(mayContainEpubPositionKey("{}"))
        assertNull(extractEpubPosition("{}"))

        val initialPos =
            EpubReadingPosition(
                spineIndex = 2u,
                chapterProgress = PROGRESS_CHAPTER_MID,
                fragment = "#$FRAG_SEC_TWO",
                updatedHlc = null,
            )
        val written = checkNotNull(writeEpubPositionIntoMetadata(null, initialPos, HLC_FIRST))
        assertTrue(mayContainEpubPositionKey(written))

        val extracted = checkNotNull(extractEpubPosition(written))
        assertEquals(2u, extracted.spineIndex)
        assertEquals(PROGRESS_CHAPTER_MID, extracted.chapterProgress, DELTA)
        assertEquals(FRAG_SEC_TWO, extracted.fragment)
        assertEquals(HLC_FIRST, extracted.updatedHlc)

        assertNull(writeEpubPositionIntoMetadata(written, initialPos, HLC_SECOND))

        val regressedPos =
            EpubReadingPosition(
                spineIndex = 0u,
                chapterProgress = PROGRESS_TENTH,
                fragment = null,
                updatedHlc = null,
            )
        assertNull(writeEpubPositionIntoMetadata(written, regressedPos, HLC_OLDER))

        val advancedPos =
            EpubReadingPosition(
                spineIndex = 2u,
                chapterProgress = PROGRESS_CHAPTER_NEXT,
                fragment = null,
                updatedHlc = null,
            )
        val updated = checkNotNull(writeEpubPositionIntoMetadata(written, advancedPos, HLC_SECOND))
        val extractedUpdated = checkNotNull(extractEpubPosition(updated))
        assertEquals(PROGRESS_CHAPTER_NEXT, extractedUpdated.chapterProgress, DELTA)
        assertEquals(HLC_SECOND, extractedUpdated.updatedHlc)

        val rogueMetadata =
            """{"epub_position":{"spine_index":1,"chapter_progress":0.5,"updated_hlc":"$HLC_ROGUE_FUTURE"}}"""
        val clampedJson =
            checkNotNull(
                clampEntryEpubPositionHlc(
                    metadataJson = rogueMetadata,
                    fallbackHlc = HLC_FIRST,
                    nowMs = BASE_NOW_MS,
                    peerId = LOCAL_PEER_ID,
                )
            )
        val clampedPos = checkNotNull(extractEpubPosition(clampedJson))
        assertEquals(1u, clampedPos.spineIndex)
        assertEquals(HALF, clampedPos.chapterProgress, DELTA)
        val clampedHlc = checkNotNull(clampedPos.updatedHlc)
        assertTrue(compareHlc(clampedHlc, HLC_ROGUE_FUTURE) < 0)
    }

    @Test
    fun `maxMediaBytesForType returns 100 MiB for epub and 50 MiB otherwise`() {
        assertEquals(EXPECTED_HUNDRED_MIB, MAX_EPUB_MEDIA_BYTES.toLong())
        assertEquals(EXPECTED_FIFTY_MIB, MAX_MEDIA_BYTES.toLong())
        assertEquals(EXPECTED_HUNDRED_MIB, maxMediaBytesForType("epub"))
        assertEquals(EXPECTED_HUNDRED_MIB, maxMediaBytesForType("EPUB"))
        assertEquals(EXPECTED_FIFTY_MIB, maxMediaBytesForType("pdf"))
        assertEquals(EXPECTED_FIFTY_MIB, maxMediaBytesForType("image"))
        assertEquals(EXPECTED_FIFTY_MIB, maxMediaBytesForType(null))
        assertEquals(EXPECTED_FIFTY_MIB, maxMediaBytesForType(""))
    }
}
