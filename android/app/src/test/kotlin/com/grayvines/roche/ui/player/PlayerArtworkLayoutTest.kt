package com.grayvines.roche.ui.player

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.grayvines.roche.media.TARGET_INLINE_IMAGE_PX
import com.grayvines.roche.media.TARGET_THUMBNAIL_PX
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PlayerArtworkLayoutTest {
    @Test
    fun `portrait phones use full edge-to-edge width for square artwork`() {
        val pixel10Pro = computePlayerArtworkSpec(maxWidth = 412.dp, maxHeight = 723.dp)
        assertEquals(412.dp, pixel10Pro.size)
        assertTrue(pixel10Pro.isFullBleed)

        val pixel10ProCasting = computePlayerArtworkSpec(maxWidth = 412.dp, maxHeight = 675.dp)
        assertEquals(412.dp, pixel10ProCasting.size)
        assertTrue(pixel10ProCasting.isFullBleed)

        val standardPhone = computePlayerArtworkSpec(maxWidth = 393.dp, maxHeight = 657.dp)
        assertEquals(393.dp, standardPhone.size)
        assertTrue(standardPhone.isFullBleed)

        val narrowPhone = computePlayerArtworkSpec(maxWidth = 360.dp, maxHeight = 606.dp)
        assertEquals(360.dp, narrowPhone.size)
        assertTrue(narrowPhone.isFullBleed)

        val compactModernPhone = computePlayerArtworkSpec(maxWidth = 360.dp, maxHeight = 540.dp)
        assertEquals(360.dp, compactModernPhone.size)
        assertTrue(compactModernPhone.isFullBleed)
    }

    @Test
    fun `short portrait phones and split-screen viewports cap artwork by height fraction`() {
        val short16By9Phone = computePlayerArtworkSpec(maxWidth = 360.dp, maxHeight = 440.dp)
        assertEquals(299.2f, short16By9Phone.size.value, 0.01f)
        assertTrue(short16By9Phone.size < 360.dp)
        assertFalse(short16By9Phone.isFullBleed)

        val splitScreenPhone = computePlayerArtworkSpec(maxWidth = 412.dp, maxHeight = 460.dp)
        assertEquals(312.8f, splitScreenPhone.size.value, 0.01f)
        assertTrue(splitScreenPhone.size < 412.dp)
        assertFalse(splitScreenPhone.isFullBleed)

        val squareSplitViewport = computePlayerArtworkSpec(maxWidth = 412.dp, maxHeight = 412.dp)
        assertEquals(280.16f, squareSplitViewport.size.value, 0.01f)
        assertFalse(squareSplitViewport.isFullBleed)
    }

    @Test
    fun `landscape phones cap by landscape height fraction and enforce minimum size floor`() {
        val phoneLandscape = computePlayerArtworkSpec(maxWidth = 915.dp, maxHeight = 240.dp)
        assertEquals(PLAYER_ARTWORK_MIN_SIZE, phoneLandscape.size)
        assertFalse(phoneLandscape.isFullBleed)

        val tallerLandscapePhone = computePlayerArtworkSpec(maxWidth = 800.dp, maxHeight = 320.dp)
        assertEquals(179.2f, tallerLandscapePhone.size.value, 0.01f)
        assertFalse(tallerLandscapePhone.isFullBleed)

        val ultraNarrowWindow = computePlayerArtworkSpec(maxWidth = 120.dp, maxHeight = 300.dp)
        assertEquals(120.dp, ultraNarrowWindow.size)
        assertTrue(ultraNarrowWindow.isFullBleed)

        val ultraNarrowLandscape = computePlayerArtworkSpec(maxWidth = 120.dp, maxHeight = 100.dp)
        assertEquals(120.dp, ultraNarrowLandscape.size)
        assertFalse(ultraNarrowLandscape.isFullBleed)
    }

    @Test
    fun `wide tablets and unfolded foldables stay bounded below maximum tablet width`() {
        val portraitTablet = computePlayerArtworkSpec(maxWidth = 800.dp, maxHeight = 1086.dp)
        assertEquals(PLAYER_ARTWORK_MAX_TABLET_SIZE, portraitTablet.size)
        assertFalse(portraitTablet.isFullBleed)

        val boundaryFullBleed = computePlayerArtworkSpec(maxWidth = 560.dp, maxHeight = 900.dp)
        assertEquals(560.dp, boundaryFullBleed.size)
        assertTrue(boundaryFullBleed.isFullBleed)

        val boundaryTabletCap = computePlayerArtworkSpec(maxWidth = 561.dp, maxHeight = 900.dp)
        assertEquals(560.dp, boundaryTabletCap.size)
        assertFalse(boundaryTabletCap.isFullBleed)

        val unfoldedFoldable = computePlayerArtworkSpec(maxWidth = 700.dp, maxHeight = 646.dp)
        assertEquals(361.76f, unfoldedFoldable.size.value, 0.01f)
        assertFalse(unfoldedFoldable.isFullBleed)

        val landscapeTablet = computePlayerArtworkSpec(maxWidth = 1280.dp, maxHeight = 606.dp)
        assertEquals(339.36f, landscapeTablet.size.value, 0.01f)
        assertFalse(landscapeTablet.isFullBleed)
    }

    @Test
    fun `unspecified non-finite or non-positive constraints fall back safely`() {
        val unspecifiedBoth =
            computePlayerArtworkSpec(maxWidth = Dp.Unspecified, maxHeight = Dp.Unspecified)
        assertEquals(PLAYER_ARTWORK_FALLBACK_SIZE, unspecifiedBoth.size)
        assertFalse(unspecifiedBoth.isFullBleed)

        val infiniteWidth = computePlayerArtworkSpec(maxWidth = Dp.Infinity, maxHeight = 720.dp)
        assertEquals(PLAYER_ARTWORK_FALLBACK_SIZE, infiniteWidth.size)
        assertFalse(infiniteWidth.isFullBleed)

        val nanWidth = computePlayerArtworkSpec(maxWidth = Float.NaN.dp, maxHeight = 720.dp)
        assertEquals(PLAYER_ARTWORK_FALLBACK_SIZE, nanWidth.size)
        assertFalse(nanWidth.isFullBleed)

        val zeroWidth = computePlayerArtworkSpec(maxWidth = 0.dp, maxHeight = 720.dp)
        assertEquals(PLAYER_ARTWORK_FALLBACK_SIZE, zeroWidth.size)
        assertFalse(zeroWidth.isFullBleed)

        val negativeWidth = computePlayerArtworkSpec(maxWidth = (-16).dp, maxHeight = 720.dp)
        assertEquals(PLAYER_ARTWORK_FALLBACK_SIZE, negativeWidth.size)
        assertFalse(negativeWidth.isFullBleed)

        val phoneWithUnspecifiedHeight =
            computePlayerArtworkSpec(maxWidth = 412.dp, maxHeight = Dp.Unspecified)
        assertEquals(412.dp, phoneWithUnspecifiedHeight.size)
        assertTrue(phoneWithUnspecifiedHeight.isFullBleed)

        val tabletWithInfiniteHeight =
            computePlayerArtworkSpec(maxWidth = 800.dp, maxHeight = Dp.Infinity)
        assertEquals(PLAYER_ARTWORK_MAX_TABLET_SIZE, tabletWithInfiniteHeight.size)
        assertFalse(tabletWithInfiniteHeight.isFullBleed)
    }

    @Test
    fun `fullscreen player artwork decodes at full inline resolution instead of thumbnail size`() {
        assertEquals(TARGET_INLINE_IMAGE_PX, FULLSCREEN_ARTWORK_TARGET_PX)
        assertTrue(FULLSCREEN_ARTWORK_TARGET_PX > TARGET_THUMBNAIL_PX)
    }
}
