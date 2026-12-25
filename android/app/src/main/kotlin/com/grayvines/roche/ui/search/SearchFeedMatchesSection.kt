@file:Suppress("MagicNumber")

package com.grayvines.roche.ui.search

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.ui.components.FeedListAvatar
import com.grayvines.roche.ui.components.PausedFeedBadge
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.components.lazyGroupedCardRow
import com.grayvines.roche.ui.components.rocheAnimateItem
import com.grayvines.roche.ui.feeds.formatFeedRowSubtitle
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

private const val SEARCH_FEED_SUBTITLE_SEPARATOR = " · "

internal fun LazyListScope.searchFeedMatchItems(
    feeds: List<FeedItem>,
    totalCount: Int,
    showSeeAllFooter: Boolean,
    surfaceColor: Color,
    borderColor: Color,
    onSelectFeed: (FeedItem) -> Unit,
    onOpenFeedMenu: (FeedItem) -> Unit,
    onSeeAllFeeds: () -> Unit,
) {
    val isTruncated = totalCount > feeds.size
    val countLabel =
        if (isTruncated) "Showing ${feeds.size} of $totalCount" else totalCount.toString()
    item(key = "search_feeds_head") {
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 7.dp)
                    .testTag("search_feeds_section")
        ) {
            SearchSectionLabelRow(
                title = "Feeds",
                countLabel = countLabel,
                horizontalPadding = 0.dp,
            )
        }
    }
    itemsIndexed(items = feeds, key = { _, feed -> "search_feed_${feed.id}" }) { idx, feed ->
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .rocheAnimateItem(this)
                    .padding(horizontal = 14.dp)
                    .lazyGroupedCardRow(
                        isFirst = idx == 0,
                        isLast = idx == feeds.lastIndex && !showSeeAllFooter,
                        surfaceColor = surfaceColor,
                        borderColor = borderColor,
                    )
        ) {
            if (idx > 0) HorizontalDivider(color = borderColor, thickness = 1.dp)
            SearchFeedMatchRow(
                feed = feed,
                onClick = { onSelectFeed(feed) },
                onLongClick = { onOpenFeedMenu(feed) },
            )
        }
    }
    if (showSeeAllFooter) {
        searchFeedsSeeAllItem(totalCount, surfaceColor, borderColor, onSeeAllFeeds)
    }
}

private fun LazyListScope.searchFeedsSeeAllItem(
    totalCount: Int,
    surfaceColor: Color,
    borderColor: Color,
    onSeeAllFeeds: () -> Unit,
) {
    item(key = "search_feeds_see_all") {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .rocheAnimateItem(this)
                    .padding(horizontal = 14.dp)
                    .lazyGroupedCardRow(
                        isFirst = false,
                        isLast = true,
                        surfaceColor = surfaceColor,
                        borderColor = borderColor,
                    )
        ) {
            HorizontalDivider(color = borderColor, thickness = 1.dp)
            SearchFeedsSeeAllRow(totalCount = totalCount, onClick = onSeeAllFeeds)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SearchFeedMatchRow(
    feed: FeedItem,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val cleanTitle = remember(feed.title) { stripInlineMathDelimiters(feed.title) }
    val subtitle = remember(feed) { formatSearchFeedSubtitle(feed) }
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 52.dp)
                .combinedClickable(
                    role = Role.Button,
                    onClick = {
                        keyboardController?.hide()
                        onClick()
                    },
                    onClickLabel = "Open feed $cleanTitle",
                    onLongClick = {
                        keyboardController?.hide()
                        onLongClick()
                    },
                    onLongClickLabel = "Feed options for $cleanTitle",
                )
                .padding(horizontal = 12.dp, vertical = 9.dp)
                .testTag("search_feed_match_${feed.id}"),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FeedListAvatar(
            feed = feed,
            coverSize = 36.dp,
            fallbackFaviconSize = 28.dp,
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = remember(feed.title) { formatInlineMathAnnotated(feed.title) },
                color = if (feed.isActive) colors.textPrimary else colors.textSecondary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 14.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    color = colors.textMuted,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (!feed.isActive) {
            PausedFeedBadge(modifier = Modifier.testTag("search_feed_paused_${feed.id}"))
        }
    }
}

@Composable
private fun SearchFeedsSeeAllRow(
    totalCount: Int,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val label = "See all ${formatIntegerCount(totalCount)} feeds"
    Box(
        contentAlignment = Alignment.CenterStart,
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(
                    role = Role.Button,
                    onClick = {
                        keyboardController?.hide()
                        onClick()
                    },
                )
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .testTag("search_feeds_see_all"),
    ) {
        Text(
            text = "$label →",
            color = colors.accentBlue,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal fun formatSearchFeedSubtitle(feed: FeedItem): String =
    listOf(
            formatFeedRowSubtitle(feed, includeUnread = true),
            searchFeedTypeLabel(feed.feedType),
        )
        .filter { it.isNotBlank() }
        .joinToString(SEARCH_FEED_SUBTITLE_SEPARATOR)

internal fun searchFeedTypeLabel(feedType: FeedType): String =
    when (feedType) {
        FeedType.RSS -> "RSS"
        FeedType.PODCAST -> "Podcast"
        FeedType.YOUTUBE -> "YouTube"
        FeedType.ARXIV -> "arXiv"
        FeedType.SAVED -> "Saved"
    }
