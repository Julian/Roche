@file:Suppress("MagicNumber")

package com.grayvines.roche.ui.reader

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.LinkCandidate
import com.grayvines.roche.ui.components.RocheActionPillVisual
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheModalBottomSheet
import com.grayvines.roche.ui.components.RocheOutlinedTextField
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.SettingToggleRow
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.shell.LinkEntrySheetMode
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LinkEntryBottomSheet(
    sourceEntryTitle: String,
    query: String,
    candidates: List<LinkCandidate>,
    onQueryChange: (String) -> Unit,
    onLinkTarget: (String) -> Unit,
    onDismiss: () -> Unit,
    sourceEntryUrl: String? = null,
    mode: LinkEntrySheetMode = LinkEntrySheetMode.SIMULCAST,
    hasUpdates: Boolean = false,
    onHasUpdatesChange: (Boolean) -> Unit = {},
    isLoading: Boolean = false,
    errorMessage: String? = null,
) {
    val colors = LocalRocheColors.current
    val sourceDeArrow = rememberDeArrowUi(sourceEntryUrl, sourceEntryTitle, null)
    val cleanSourceTitle =
        remember(sourceDeArrow.displayTitle) {
            stripInlineMathDelimiters(sourceDeArrow.displayTitle)
        }
    val isRebroadcast = mode == LinkEntrySheetMode.REBROADCAST
    val searchPlaceholder =
        if (isRebroadcast) {
            "Search episodes in this feed…"
        } else {
            "Search podcasts, videos, or articles…"
        }
    RocheModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .imePadding()
                    .padding(horizontal = 20.dp, vertical = 10.dp)
                    .testTag("link_entry_bottom_sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            LinkEntrySheetHeader(
                isRebroadcast = isRebroadcast,
                cleanSourceTitle = cleanSourceTitle,
                hasUpdates = hasUpdates,
                onHasUpdatesChange = onHasUpdatesChange,
            )
            RocheOutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = { Text(searchPlaceholder, fontSize = 13.sp) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("link_entry_search_input"),
            )
            Column(
                modifier =
                    Modifier.fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                LinkEntryCandidatesContent(
                    candidates = candidates,
                    isLoading = isLoading,
                    errorMessage = errorMessage,
                    onLinkTarget = onLinkTarget,
                )
                Spacer(modifier = Modifier.height(14.dp))
            }
        }
    }
}

@Composable
private fun LinkEntrySheetHeader(
    isRebroadcast: Boolean,
    cleanSourceTitle: String,
    hasUpdates: Boolean,
    onHasUpdatesChange: (Boolean) -> Unit,
) {
    val colors = LocalRocheColors.current
    Text(
        text = if (isRebroadcast) "Link as rebroadcast" else "Link counterpart",
        color = colors.textPrimary,
        fontFamily = currentHeadlineFontFamily(),
        fontSize = 18.sp,
        fontWeight = FontWeight.Normal,
        modifier = Modifier.semantics { heading() },
    )
    if (cleanSourceTitle.isNotBlank()) {
        Text(
            text = cleanSourceTitle,
            color = colors.textMuted,
            fontSize = 12.5.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (isRebroadcast) {
        SettingToggleRow(
            title = "Newer edition has updates",
            subtitle = "Surface in Inbox even if the earlier edition was finished",
            checked = hasUpdates,
            onCheckedChange = onHasUpdatesChange,
            modifier = Modifier.testTag("link_rebroadcast_has_updates_toggle"),
        )
    }
}

@Composable
private fun LinkEntryCandidatesContent(
    candidates: List<LinkCandidate>,
    isLoading: Boolean,
    errorMessage: String?,
    onLinkTarget: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    when {
        isLoading && candidates.isEmpty() ->
            Text(
                text = "Searching…",
                color = colors.textMuted,
                fontSize = 13.sp,
                modifier = Modifier.padding(vertical = 8.dp).testTag("link_entry_loading"),
            )
        errorMessage != null ->
            Text(
                text = errorMessage,
                color = colors.accentIndianRed,
                fontSize = 13.sp,
                modifier = Modifier.padding(vertical = 8.dp).testTag("link_entry_error"),
            )
        candidates.isEmpty() ->
            Text(
                text = "No matching entries found.",
                color = colors.textMuted,
                fontSize = 13.sp,
                modifier = Modifier.padding(vertical = 8.dp),
            )
        else ->
            candidates.forEach { candidate ->
                LinkCandidateRow(
                    candidate = candidate,
                    onLink = { onLinkTarget(candidate.entryId) },
                )
            }
    }
}

@Composable
private fun LinkCandidateRow(
    candidate: LinkCandidate,
    onLink: () -> Unit,
) {
    val baseThumb =
        resolveSimulcastBaseThumbnail(
            thumbnailUrl = candidate.thumbnailUrl,
            feedThumbnailUrl = candidate.feedThumbnailUrl,
            entryKind = candidate.entryKind,
            feedType = candidate.feedType,
        )
    val deArrow = rememberDeArrowUi(candidate.url, candidate.title, baseThumb)
    val cleanTitle =
        remember(deArrow.displayTitle) { stripInlineMathDelimiters(deArrow.displayTitle) }
    val cleanFeed =
        remember(candidate.feedTitle) {
            candidate.feedTitle?.let(::stripInlineMathDelimiters).orEmpty()
        }
    val meta = remember(candidate, cleanFeed) { formatLinkCandidateMeta(candidate, cleanFeed) }
    RocheSurfaceCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = "Link $cleanTitle",
                        onClick = onLink,
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .testTag("link_candidate_btn_${candidate.entryId}"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SimulcastRowLeadingThumbnail(
                deArrow = deArrow,
                entryKind = candidate.entryKind,
                feedType = candidate.feedType,
                faviconCandidates = candidate.faviconCandidates,
                url = candidate.url,
                feedTitle = cleanFeed.ifBlank { cleanTitle },
                offlineItemId = candidate.entryId,
            )
            SimulcastRowTextColumn(
                cleanTitle = cleanTitle,
                meta = meta,
                modifier = Modifier.weight(1f),
            )
            RocheActionPillVisual(
                label = "Link",
                style = RocheButtonStyle.PRIMARY,
                horizontalPadding = 12.dp,
                clearSemantics = true,
            )
        }
    }
}

private fun formatLinkCandidateMeta(candidate: LinkCandidate, cleanFeed: String): String =
    listOfNotNull(
            cleanFeed.takeIf { it.isNotBlank() },
            candidateKindLabel(candidate),
            candidate.duration?.takeIf { it.isNotBlank() },
        )
        .joinToString(" · ")

private fun candidateKindLabel(candidate: LinkCandidate): String =
    when {
        candidate.feedType == FeedType.YOUTUBE || candidate.entryKind == EntryKind.VIDEO ->
            "YouTube"
        candidate.feedType == FeedType.PODCAST ||
            candidate.entryKind == EntryKind.PODCAST_EPISODE -> "Podcast"
        candidate.entryKind == EntryKind.PAPER -> "Paper"
        else -> "Article"
    }
