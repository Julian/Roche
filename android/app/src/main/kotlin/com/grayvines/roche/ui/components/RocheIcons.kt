package com.grayvines.roche.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.grayvines.roche.R
import com.grayvines.roche.model.AppTab

/** Renders the custom vector icon corresponding to each bottom navigation [AppTab]. */
@Composable
fun BottomTabIcon(
    tab: AppTab,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
) {
    val drawableRes =
        when (tab) {
            AppTab.INBOX -> R.drawable.ic_tab_inbox
            AppTab.QUEUE -> R.drawable.ic_tab_queue
            AppTab.STARRED -> R.drawable.ic_star
            AppTab.HOME -> R.drawable.ic_tab_home
            AppTab.FEEDS -> R.drawable.ic_tab_feeds
            AppTab.BOARDS -> R.drawable.ic_tab_boards
            AppTab.LISTS -> R.drawable.ic_tab_lists
            AppTab.DIARY -> R.drawable.ic_tab_diary
            AppTab.OFFLINE -> R.drawable.ic_download_tray
            AppTab.SETTINGS -> R.drawable.ic_tab_settings
        }
    RocheVectorIcon(drawableRes = drawableRes, tint = tint, modifier = modifier, size = size)
}

/** Crisp speech-bubble icon for external discussion / Hacker News comment links. */
@Composable
fun CommentBubbleIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 15.dp,
) {
    RocheVectorIcon(R.drawable.ic_comment_bubble, tint = tint, modifier = modifier, size = size)
}

/** Crisp magnifying glass icon for the floating Search overlay button and search bar. */
@Composable
fun SearchIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
) {
    RocheVectorIcon(R.drawable.ic_search, tint = tint, modifier = modifier, size = size)
}

/**
 * Custom 5-pointed star icon for primary row actions, reader toolbar, and context sheet header.
 * Renders filled when `isStarred = true` and stroked when `isStarred = false`.
 */
@Composable
fun StarIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    isStarred: Boolean = false,
    size: Dp = 18.dp,
) {
    val drawableRes = if (isStarred) R.drawable.ic_star_filled else R.drawable.ic_star
    RocheVectorIcon(drawableRes = drawableRes, tint = tint, modifier = modifier, size = size)
}

/** Crisp plus (`+`) icon for the floating action button. */
@Composable
fun PlusIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
) {
    RocheVectorIcon(R.drawable.ic_plus, tint = tint, modifier = modifier, size = size)
}

/**
 * Crisp dismiss (`×`) icon for clearing entries without logging Finished, plus an upward-tray
 * restore icon when viewing Dismissed entries.
 */
@Composable
fun DismissIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    isDismissed: Boolean = false,
    size: Dp = 18.dp,
) {
    val drawableRes = if (isDismissed) R.drawable.ic_restore_tray else R.drawable.ic_dismiss
    RocheVectorIcon(drawableRes = drawableRes, tint = tint, modifier = modifier, size = size)
}

/** Crisp funnel icon for toggling the filter & tag drawer in Feeds and Inbox headers. */
@Composable
internal fun FilterFunnelIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
) {
    RocheVectorIcon(R.drawable.ic_filter_funnel, tint = tint, modifier = modifier, size = size)
}

/** Dual-blade server rack icon for the Server & Sync settings card. */
@Composable
internal fun ServerRackIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
) {
    RocheVectorIcon(R.drawable.ic_server_rack, tint = tint, modifier = modifier, size = size)
}

/** Document outline icon for OPML import/export actions in Settings. */
@Composable
internal fun DocumentOpmlIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
) {
    RocheVectorIcon(R.drawable.ic_document_opml, tint = tint, modifier = modifier, size = size)
}

/** Downward arrow into tray icon for 1-tap offline download on podcast episode rows. */
@Composable
fun DownloadTrayIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
) {
    RocheVectorIcon(R.drawable.ic_download_tray, tint = tint, modifier = modifier, size = size)
}

/** Standard double-triangle Rewind (`◀◀`) icon without any embedded numbers. */
@Composable
fun RewindIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
) {
    RocheVectorIcon(R.drawable.ic_rewind, tint = tint, modifier = modifier, size = size)
}

/** Standard double-triangle Fast-Forward (`▶▶`) icon without any embedded numbers. */
@Composable
fun FastForwardIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
) {
    RocheVectorIcon(R.drawable.ic_fast_forward, tint = tint, modifier = modifier, size = size)
}

/** Play (`▶`) or Pause (`⏸`) transport icon. */
@Composable
fun PlayPauseIcon(
    isPlaying: Boolean,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
) {
    val drawableRes = if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
    RocheVectorIcon(drawableRes = drawableRes, tint = tint, modifier = modifier, size = size)
}

/** Skip to Previous / Restart Track (`⏮`) icon with a vertical bar and backward triangle. */
@Composable
internal fun SkipPreviousIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
) {
    RocheVectorIcon(R.drawable.ic_skip_previous, tint = tint, modifier = modifier, size = size)
}

/** Skip to Next Episode (`⏭`) icon with a forward triangle and vertical bar. */
@Composable
fun SkipNextIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
) {
    RocheVectorIcon(R.drawable.ic_skip_next, tint = tint, modifier = modifier, size = size)
}

/** Speedometer gauge icon for playback speed controls. */
@Composable
internal fun SpeedometerIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
) {
    RocheVectorIcon(R.drawable.ic_speedometer, tint = tint, modifier = modifier, size = size)
}

/** Three-dot horizontal overflow (`•••`) icon for quiet toolbar menus. */
@Composable
fun MoreDotsIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
) {
    RocheVectorIcon(R.drawable.ic_more_dots, tint = tint, modifier = modifier, size = size)
}

/** Six-dot grip handle (`⋮⋮`) indicating a row can be dragged to reorder. */
@Composable
fun DragHandleIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
) {
    RocheVectorIcon(R.drawable.ic_drag_handle, tint = tint, modifier = modifier, size = size)
}

/** Downward chevron (`⌄`) icon for collapsing fullscreen overlays and players. */
@Composable
fun ChevronDownIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
) {
    RocheVectorIcon(R.drawable.ic_chevron_down, tint = tint, modifier = modifier, size = size)
}

/** Opposing vertical arrows (`⇅`) icon for list sort menus. */
@Composable
fun SortArrowsIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 16.dp,
) {
    RocheVectorIcon(R.drawable.ic_sort_arrows, tint = tint, modifier = modifier, size = size)
}

/** Editorial horizontal rows icon representing `List` view mode. */
@Composable
internal fun ListViewIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 16.dp,
) {
    RocheVectorIcon(R.drawable.ic_view_list, tint = tint, modifier = modifier, size = size)
}

/** 2×2 bookplate tiles icon representing `Grid` view mode. */
@Composable
internal fun GridViewIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 16.dp,
) {
    RocheVectorIcon(R.drawable.ic_view_grid, tint = tint, modifier = modifier, size = size)
}

/** 3×3 dense mosaic tiles icon representing cover-wall `Grid` (labels hidden). */
@Composable
internal fun GalleryViewIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 16.dp,
) {
    RocheVectorIcon(R.drawable.ic_view_gallery, tint = tint, modifier = modifier, size = size)
}

/** Crescent moon icon for the podcast player sleep timer. */
@Composable
fun MoonSleepIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
) {
    RocheVectorIcon(R.drawable.ic_moon_sleep, tint = tint, modifier = modifier, size = size)
}

/** Quiet stroked Skip (`⏭`) icon for skipping a daily collection draw. */
@Composable
fun SkipDrawIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 15.dp,
) {
    RocheVectorIcon(R.drawable.ic_skip_draw, tint = tint, modifier = modifier, size = size)
}

/** Crisp crossed-serif Wikipedia `W` outline icon for album/entry lookup buttons. */
@Composable
fun WikipediaIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 15.dp,
) {
    RocheVectorIcon(R.drawable.ic_wikipedia, tint = tint, modifier = modifier, size = size)
}

/** Cast / TV screen icon with broadcast arcs; fills screen area when [isConnected] is true. */
@Composable
fun CastIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    isConnected: Boolean = false,
    size: Dp = 18.dp,
) {
    val drawableRes = if (isConnected) R.drawable.ic_cast_connected else R.drawable.ic_cast
    RocheVectorIcon(drawableRes = drawableRes, tint = tint, modifier = modifier, size = size)
}

@Composable
fun CastConnectedIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
) {
    CastIcon(tint = tint, modifier = modifier, isConnected = true, size = size)
}

@Composable
private fun RocheVectorIcon(
    @DrawableRes drawableRes: Int,
    tint: Color,
    modifier: Modifier,
    size: Dp,
) {
    Icon(
        painter = painterResource(drawableRes),
        contentDescription = null,
        tint = tint,
        modifier = modifier.size(size),
    )
}
