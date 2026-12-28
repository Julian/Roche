package com.grayvines.roche.ui.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.FoundInSource
import com.grayvines.roche.core.ResolvedFoundInLink
import com.grayvines.roche.core.sanitizeFoundInExternalUrl
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.ui.components.RocheTappablePill
import com.grayvines.roche.ui.theme.LocalRocheColors

internal fun formatFoundInQueueSummary(sources: List<FoundInSource>): String? {
    val cleanTitles = sources.mapNotNull { source ->
        stripInlineMathDelimiters(source.title).trim().takeIf { it.isNotEmpty() }
    }
    val firstTitle = cleanTitles.firstOrNull() ?: return null
    return if (cleanTitles.size > 1) {
        "↳ via $firstTitle +${cleanTitles.size - 1}"
    } else {
        "↳ via $firstTitle"
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReaderFoundInStrip(
    links: List<ResolvedFoundInLink>,
    onOpenSource: (ResolvedFoundInLink) -> Unit,
    modifier: Modifier = Modifier,
) {
    val validEntries =
        remember(links) {
            links.mapNotNull { link ->
                val cleanTitle = stripInlineMathDelimiters(link.source.title).trim()
                if (cleanTitle.isEmpty()) null else link to cleanTitle
            }
        }
    if (validEntries.isEmpty()) return
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = modifier.fillMaxWidth().testTag("reader_found_in_strip"),
    ) {
        validEntries.forEachIndexed { idx, (link, cleanTitle) ->
            ReaderFoundInPill(
                idx = idx,
                link = link,
                cleanTitle = cleanTitle,
                onOpenSource = onOpenSource,
            )
        }
    }
}

@Composable
private fun ReaderFoundInPill(
    idx: Int,
    link: ResolvedFoundInLink,
    cleanTitle: String,
    onOpenSource: (ResolvedFoundInLink) -> Unit,
) {
    val colors = LocalRocheColors.current
    val hasInternal = link.targetEntryId != null
    val hasExternal = sanitizeFoundInExternalUrl(link.source.url) != null
    val canOpen = hasInternal || hasExternal
    val suffix = if (!hasInternal && hasExternal) " ↗" else ""
    val a11yDescription =
        when {
            hasInternal -> "Found in $cleanTitle, opens in reader"
            hasExternal -> "Found in $cleanTitle, opens in browser"
            else -> "Found in $cleanTitle"
        }
    RocheTappablePill(
        onClick = { onOpenSource(link) },
        enabled = canOpen,
        backgroundColor = colors.surfaceElevated,
        borderColor = colors.border,
        contentDescription = a11yDescription,
        minHeight = 0.dp,
        contentPadding = PaddingValues(horizontal = 7.dp, vertical = 3.dp),
        modifier = Modifier.testTag("reader_found_in_pill_$idx"),
    ) {
        Text(
            text = "Found in $cleanTitle$suffix",
            color = if (canOpen) colors.textSecondary else colors.textMuted,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
