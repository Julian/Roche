@file:Suppress("MagicNumber")

package com.grayvines.roche.ui.feeds

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedLinkViewModel
import com.grayvines.roche.model.FeedLinksOverviewState
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.simulcastTypeLabel
import com.grayvines.roche.ui.components.FeedListAvatar
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheDropdownMenu
import com.grayvines.roche.ui.components.RocheSelectMenuItem
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.SettingToggleRow
import com.grayvines.roche.ui.components.TrackUnsavedChanges
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import uniffi.roche_core_ffi.simulcastCanonicalLinkPair

internal fun eligibleFeedBCandidates(
    feedA: FeedItem?,
    availableFeeds: List<FeedItem>,
    activeLinks: List<FeedLinkViewModel>,
): List<FeedItem> {
    if (feedA == null) return emptyList()
    val linkedPairs =
        activeLinks.mapNotNullTo(HashSet(activeLinks.size)) { link ->
            simulcastCanonicalLinkPair(link.feedAId, link.feedBId)?.let {
                it.firstId to it.secondId
            }
        }
    return availableFeeds
        .filter { candidate ->
            val pair = simulcastCanonicalLinkPair(feedA.id, candidate.id)
            if (pair == null) {
                false
            } else {
                val pairKey = pair.firstId to pair.secondId
                pairKey !in linkedPairs
            }
        }
        .sortedBy { candidate -> candidate.feedType == feedA.feedType }
}

@Composable
internal fun ManualFeedLinkSection(
    overview: FeedLinksOverviewState,
    preselectedFeedId: String?,
    isBusy: Boolean = false,
    onLinkFeeds: (feedAId: String, feedBId: String, staticVideoFeedId: String?) -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FeedLinksSectionHeading(text = "LINK TWO FEEDS")
        if (overview.availableFeeds.size < 2) {
            Text(
                text = "Subscribe to at least two feeds to link them.",
                color = colors.textMuted,
                fontSize = 12.5.sp,
                modifier = Modifier.testTag("manual_feed_link_insufficient_feeds"),
            )
            return
        }
        ManualFeedLinkPickerCard(
            overview = overview,
            preselectedFeedId = preselectedFeedId,
            isBusy = isBusy,
            onLinkFeeds = onLinkFeeds,
        )
    }
}

private data class ManualFeedPickerSelection(
    val selectedFeedA: FeedItem?,
    val feedBCandidates: List<FeedItem>,
    val selectedFeedB: FeedItem?,
    val youtubeFeed: FeedItem?,
)

@Composable
private fun rememberManualFeedPickerSelection(
    selectedFeedAId: String?,
    selectedFeedBId: String?,
    overview: FeedLinksOverviewState,
): ManualFeedPickerSelection =
    remember(selectedFeedAId, selectedFeedBId, overview.availableFeeds, overview.links) {
        val feedA = overview.availableFeeds.firstOrNull { it.id == selectedFeedAId }
        val candidates = eligibleFeedBCandidates(feedA, overview.availableFeeds, overview.links)
        val feedB = candidates.firstOrNull { it.id == selectedFeedBId }
        val youtube =
            if (hasSingleYoutubeEndpoint(feedA, feedB)) {
                if (feedA?.feedType == FeedType.YOUTUBE) feedA else feedB
            } else {
                null
            }
        ManualFeedPickerSelection(feedA, candidates, feedB, youtube)
    }

internal fun hasManualFeedLinkUnsavedChanges(
    baselineFeedAId: String?,
    selectedFeedAId: String?,
    selectedFeedBId: String?,
    staticVideoChecked: Boolean,
): Boolean = selectedFeedAId != baselineFeedAId || selectedFeedBId != null || staticVideoChecked

@Composable
private fun ManualFeedLinkPickerCard(
    overview: FeedLinksOverviewState,
    preselectedFeedId: String?,
    isBusy: Boolean,
    onLinkFeeds: (feedAId: String, feedBId: String, staticVideoFeedId: String?) -> Unit,
) {
    var baselineFeedAId by rememberSaveable(preselectedFeedId) { mutableStateOf(preselectedFeedId) }
    var selectedFeedAId by rememberSaveable(preselectedFeedId) { mutableStateOf(preselectedFeedId) }
    var selectedFeedBId by rememberSaveable(preselectedFeedId) { mutableStateOf<String?>(null) }
    var staticVideoChecked by rememberSaveable(preselectedFeedId) { mutableStateOf(false) }
    val selection = rememberManualFeedPickerSelection(selectedFeedAId, selectedFeedBId, overview)
    val isDirty =
        hasManualFeedLinkUnsavedChanges(
            baselineFeedAId,
            selectedFeedAId,
            selectedFeedBId,
            staticVideoChecked,
        )
    TrackUnsavedChanges("manual_feed_link_${preselectedFeedId.orEmpty()}", isDirty)

    RocheSurfaceCard(modifier = Modifier.fillMaxWidth().testTag("manual_feed_link_card")) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ManualFeedPickerDropdowns(
                availableFeeds = overview.availableFeeds,
                selection = selection,
                isBusy = isBusy,
                onSelectFeedA = { chosen ->
                    selectedFeedAId = chosen.id
                    selectedFeedBId = null
                    staticVideoChecked = false
                },
                onSelectFeedB = { chosen ->
                    selectedFeedBId = chosen.id
                    if (!hasSingleYoutubeEndpoint(selection.selectedFeedA, chosen)) {
                        staticVideoChecked = false
                    }
                },
            )
            ManualStaticVideoToggleIfApplicable(
                selection = selection,
                checked = staticVideoChecked,
                isBusy = isBusy,
                onCheckedChange = { staticVideoChecked = it },
            )
            ManualLinkSubmitButton(
                selection = selection,
                isBusy = isBusy,
                onSubmit = {
                    val feedA = selection.selectedFeedA
                    val feedB = selection.selectedFeedB
                    if (feedA != null && feedB != null) {
                        val staticId = if (staticVideoChecked) selection.youtubeFeed?.id else null
                        onLinkFeeds(feedA.id, feedB.id, staticId)
                        baselineFeedAId = selectedFeedAId
                        selectedFeedBId = null
                        staticVideoChecked = false
                    }
                },
            )
        }
    }
}

private fun hasSingleYoutubeEndpoint(first: FeedItem?, second: FeedItem?): Boolean {
    if (first == null || second == null) return false
    return (first.feedType == FeedType.YOUTUBE) xor (second.feedType == FeedType.YOUTUBE)
}

@Composable
private fun ManualFeedPickerDropdowns(
    availableFeeds: List<FeedItem>,
    selection: ManualFeedPickerSelection,
    isBusy: Boolean,
    onSelectFeedA: (FeedItem) -> Unit,
    onSelectFeedB: (FeedItem) -> Unit,
) {
    FeedPickerDropdownField(
        fieldLabel = "FIRST FEED",
        placeholder = "Choose a feed…",
        selectedFeed = selection.selectedFeedA,
        options = availableFeeds,
        enabled = !isBusy && availableFeeds.isNotEmpty(),
        testTag = "manual_link_feed_a_picker",
        onSelect = onSelectFeedA,
    )
    val counterpartPlaceholder =
        when {
            selection.selectedFeedA == null -> "Select first feed first…"
            selection.feedBCandidates.isEmpty() -> "No eligible counterpart feeds"
            else -> "Choose counterpart feed…"
        }
    FeedPickerDropdownField(
        fieldLabel = "COUNTERPART FEED",
        placeholder = counterpartPlaceholder,
        selectedFeed = selection.selectedFeedB,
        options = selection.feedBCandidates,
        enabled =
            !isBusy && selection.selectedFeedA != null && selection.feedBCandidates.isNotEmpty(),
        testTag = "manual_link_feed_b_picker",
        onSelect = onSelectFeedB,
    )
}

@Composable
private fun ManualStaticVideoToggleIfApplicable(
    selection: ManualFeedPickerSelection,
    checked: Boolean,
    isBusy: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val selectedFeedA = selection.selectedFeedA
    val selectedFeedB = selection.selectedFeedB
    val youtubeFeed = selection.youtubeFeed
    if (selectedFeedA == null || selectedFeedB == null || youtubeFeed == null) return
    val ytTitle = stripInlineMathDelimiters(youtubeFeed.title)
    val counterpart = if (youtubeFeed.id == selectedFeedA.id) selectedFeedB else selectedFeedA
    val counterpartTitle = stripInlineMathDelimiters(counterpart.title)
    SettingToggleRow(
        title = "Static video image",
        subtitle = "Use a compact video strip for $ytTitle with $counterpartTitle",
        checked = checked,
        enabled = !isBusy,
        onCheckedChange = onCheckedChange,
        modifier =
            Modifier.semantics {
                    contentDescription = "Static video image for $ytTitle with $counterpartTitle"
                }
                .testTag("manual_link_static_video_toggle"),
    )
}

@Composable
private fun ManualLinkSubmitButton(
    selection: ManualFeedPickerSelection,
    isBusy: Boolean,
    onSubmit: () -> Unit,
) {
    val selectedFeedA = selection.selectedFeedA
    val selectedFeedB = selection.selectedFeedB
    val canSubmit = !isBusy && selectedFeedA != null && selectedFeedB != null
    val description =
        if (selectedFeedA != null && selectedFeedB != null) {
            "Link ${stripInlineMathDelimiters(selectedFeedA.title)} and " +
                stripInlineMathDelimiters(selectedFeedB.title)
        } else {
            "Link selected feeds"
        }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        HeaderActionButton(
            label = "Link",
            contentDescription = description,
            style = RocheButtonStyle.PRIMARY,
            enabled = canSubmit,
            onClick = onSubmit,
            modifier = Modifier.testTag("manual_link_feeds_submit_btn"),
        )
    }
}

@Composable
private fun FeedPickerDropdownField(
    fieldLabel: String,
    placeholder: String,
    selectedFeed: FeedItem?,
    options: List<FeedItem>,
    enabled: Boolean,
    testTag: String,
    onSelect: (FeedItem) -> Unit,
) {
    val colors = LocalRocheColors.current
    var expanded by rememberSaveable(testTag) { mutableStateOf(false) }
    val displayText = selectedFeed?.let(::formatFeedPickerLabel) ?: placeholder
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = fieldLabel,
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
        )
        Box(modifier = Modifier.fillMaxWidth()) {
            FeedPickerTriggerRow(
                fieldLabel = fieldLabel,
                displayText = displayText,
                selectedFeed = selectedFeed,
                enabled = enabled,
                testTag = testTag,
                onClick = { expanded = true },
            )
            RocheDropdownMenu(
                expanded = expanded && enabled,
                onDismissRequest = { expanded = false },
            ) {
                options.forEach { option ->
                    RocheSelectMenuItem(
                        label = formatFeedPickerLabel(option),
                        selected = selectedFeed?.id == option.id,
                        fontSize = 13.sp,
                        leadingIcon = {
                            FeedListAvatar(
                                feed = option,
                                coverSize = 22.dp,
                                fallbackFaviconSize = 18.dp,
                            )
                        },
                        onClick = {
                            expanded = false
                            onSelect(option)
                        },
                        modifier = Modifier.testTag("${testTag}_option_${option.id}"),
                    )
                }
            }
        }
    }
}

@Composable
private fun FeedPickerTriggerRow(
    fieldLabel: String,
    displayText: String,
    selectedFeed: FeedItem?,
    enabled: Boolean,
    testTag: String,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Control
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(shape)
                .background(colors.surfaceElevated)
                .border(1.dp, colors.border, shape)
                .clickable(enabled = enabled, onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .semantics {
                    role = Role.DropdownList
                    contentDescription = "$fieldLabel: $displayText"
                }
                .testTag(testTag),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selectedFeed != null) {
            FeedListAvatar(
                feed = selectedFeed,
                coverSize = 22.dp,
                fallbackFaviconSize = 18.dp,
            )
        }
        Text(
            text = displayText,
            color = if (selectedFeed != null) colors.textPrimary else colors.textMuted,
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "▾",
            color = if (enabled) colors.textSecondary else colors.textMuted,
            fontSize = 13.sp,
        )
    }
}

private fun formatFeedPickerLabel(feed: FeedItem): String {
    val cleanTitle = stripInlineMathDelimiters(feed.title)
    val typeLabel = feed.feedType.simulcastTypeLabel()
    val suffix = if (feed.isPaused) " · Paused" else ""
    return "$cleanTitle ($typeLabel$suffix)"
}
