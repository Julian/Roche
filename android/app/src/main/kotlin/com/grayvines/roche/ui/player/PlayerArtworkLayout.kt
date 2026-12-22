package com.grayvines.roche.ui.player

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import com.grayvines.roche.media.TARGET_INLINE_IMAGE_PX

internal data class PlayerArtworkSpec(
    val size: Dp,
    val isFullBleed: Boolean,
)

/**
 * Computes responsive square artwork bounds for [FullscreenPodcastPlayer] given the available
 * player body viewport between the top bar and bottom drawer bar.
 *
 * Portrait phones receive full edge-to-edge width (`size == maxWidth`, `isFullBleed = true`). Short
 * portrait viewports, landscape screens, and wide tablets cap the square so metadata and transport
 * controls remain comfortably reachable.
 */
internal fun computePlayerArtworkSpec(
    maxWidth: Dp,
    maxHeight: Dp,
): PlayerArtworkSpec {
    if (!maxWidth.isFinitePositive()) {
        return PlayerArtworkSpec(
            size = PLAYER_ARTWORK_FALLBACK_SIZE,
            isFullBleed = false,
        )
    }
    val widthCap = maxWidth.coerceAtMost(PLAYER_ARTWORK_MAX_TABLET_SIZE)
    val hasValidHeight = maxHeight.isFinitePositive()
    val isLandscape = hasValidHeight && maxWidth > maxHeight
    val resolvedSize =
        if (hasValidHeight) {
            val heightFraction =
                if (isLandscape) {
                    PLAYER_ARTWORK_LANDSCAPE_HEIGHT_FRACTION
                } else {
                    PLAYER_ARTWORK_PORTRAIT_HEIGHT_FRACTION
                }
            val heightCap =
                (maxHeight.value * heightFraction).dp.coerceAtLeast(PLAYER_ARTWORK_MIN_SIZE)
            widthCap.coerceAtMost(heightCap)
        } else {
            widthCap
        }
    return PlayerArtworkSpec(
        size = resolvedSize,
        isFullBleed = !isLandscape && resolvedSize >= maxWidth,
    )
}

private fun Dp.isFinitePositive(): Boolean = isSpecified && value.isFinite() && value > 0f

internal const val FULLSCREEN_ARTWORK_TARGET_PX = TARGET_INLINE_IMAGE_PX
internal val FULLSCREEN_PLAYER_HORIZONTAL_PADDING = 20.dp
internal val FULLSCREEN_PLAYER_VERTICAL_PADDING = 10.dp
internal val FULLSCREEN_PLAYER_CONTROLS_MAX_WIDTH = 420.dp
internal val FULLSCREEN_PLAYER_BODY_TOP_PADDING = 8.dp
internal val FULLSCREEN_PLAYER_BODY_BOTTOM_PADDING = 8.dp
internal val FULLSCREEN_PLAYER_ARTWORK_META_GAP = 10.dp
internal val FULLSCREEN_PLAYER_CONTROLS_SPACING = 14.dp
internal val FULLSCREEN_PLAYER_DRAWER_TOP_PADDING = 6.dp
internal val FULLSCREEN_ARTWORK_BADGE_PADDING = 12.dp
internal val FULLSCREEN_ARTWORK_BADGE_SIZE = 32.dp
internal val FULLSCREEN_ARTWORK_BADGE_ICON_SIZE = 14.dp
internal val FULLSCREEN_ARTWORK_BADGE_SCRIM = Color(0xB8101418)

internal val PLAYER_ARTWORK_MAX_TABLET_SIZE = 560.dp
internal val PLAYER_ARTWORK_MIN_SIZE = 160.dp
internal val PLAYER_ARTWORK_FALLBACK_SIZE = 360.dp
private const val PLAYER_ARTWORK_PORTRAIT_HEIGHT_FRACTION = 0.68f
private const val PLAYER_ARTWORK_LANDSCAPE_HEIGHT_FRACTION = 0.56f
