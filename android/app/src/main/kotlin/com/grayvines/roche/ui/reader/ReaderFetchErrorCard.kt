package com.grayvines.roche.ui.reader

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.MAX_HTTP_STATUS
import com.grayvines.roche.core.MIN_HTTP_STATUS
import com.grayvines.roche.media.TARGET_INLINE_IMAGE_PX
import com.grayvines.roche.media.buildEntryImageModels
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.rememberFallbackImagePainter
import com.grayvines.roche.ui.components.rememberInboxEntryDeArrow
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import uniffi.roche_core.ArticleFetchError as CoreArticleFetchError
import uniffi.roche_core.ArticleFetchErrorKind as CoreArticleFetchErrorKind

private const val READER_FALLBACK_PREVIEW_ASPECT_RATIO = 16f / 9f

internal data class ReaderFetchErrorPresentation(
    val heading: String,
    val explanation: String,
    val isBotChallenge: Boolean,
)

internal fun resolveReaderFetchErrorPresentation(
    error: CoreArticleFetchError?
): ReaderFetchErrorPresentation? {
    if (error == null) return null
    val explanation = error.message.trim().takeIf { it.isNotEmpty() } ?: return null
    val heading =
        when (error.kind) {
            CoreArticleFetchErrorKind.BOT_CHALLENGE -> formatBotChallengeHeading(error.provider)
            CoreArticleFetchErrorKind.HTTP_STATUS -> formatHttpStatusHeading(error.status?.toInt())
            CoreArticleFetchErrorKind.TIMEOUT -> "Timed out fetching article"
            CoreArticleFetchErrorKind.UNEXTRACTABLE -> "Readable text unavailable"
            CoreArticleFetchErrorKind.NETWORK -> "Couldn't fetch article"
        }
    return ReaderFetchErrorPresentation(
        heading = heading,
        explanation = explanation,
        isBotChallenge = error.kind == CoreArticleFetchErrorKind.BOT_CHALLENGE,
    )
}

private fun formatBotChallengeHeading(provider: String?): String {
    val cleanProvider = provider?.trim()?.takeIf { it.isNotEmpty() }
    return if (cleanProvider != null) {
        "Blocked by $cleanProvider anti-bot challenge"
    } else {
        "Blocked by anti-bot challenge"
    }
}

private fun formatHttpStatusHeading(statusCode: Int?): String =
    if (statusCode != null && statusCode in MIN_HTTP_STATUS..MAX_HTTP_STATUS) {
        "Couldn't fetch article (HTTP $statusCode)"
    } else {
        "Couldn't fetch article"
    }

@Composable
internal fun ReaderFallbackPreviewImage(
    entry: InboxEntry,
    testTag: String,
    modifier: Modifier = Modifier,
) {
    if (entry.isVideo) return
    val colors = LocalRocheColors.current
    val deArrow = rememberInboxEntryDeArrow(entry)
    val primaryUrl = deArrow.primaryThumbnailUrl ?: entry.effectiveThumbnailUrl
    val models =
        remember(
            entry.thumbnailMediaId,
            primaryUrl,
            deArrow.fallbackThumbnailUrl,
            deArrow.isDeArrowThumbnail,
            entry.id,
        ) {
            buildEntryImageModels(
                leadingPublicUrls =
                    if (deArrow.isDeArrowThumbnail) listOf(primaryUrl) else emptyList(),
                serverMediaId = entry.thumbnailMediaId,
                fallbackPublicUrls =
                    if (deArrow.isDeArrowThumbnail) {
                        listOf(deArrow.fallbackThumbnailUrl)
                    } else {
                        listOf(primaryUrl, deArrow.fallbackThumbnailUrl)
                    },
                offlineItemId = entry.id,
            )
        }
    val painter =
        rememberFallbackImagePainter(models = models, targetSizePx = TARGET_INLINE_IMAGE_PX)
    if (painter != null) {
        Image(
            painter = painter,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier =
                modifier
                    .fillMaxWidth()
                    .aspectRatio(READER_FALLBACK_PREVIEW_ASPECT_RATIO)
                    .clip(RocheShapes.Control)
                    .background(colors.surfaceElevated)
                    .border(0.75.dp, colors.border.copy(alpha = 0.7f), RocheShapes.Control)
                    .testTag(testTag),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReaderFetchErrorCard(
    error: CoreArticleFetchError,
    externalUrl: String?,
    canRetryFetch: Boolean,
    onOpenExternalUrl: (String) -> Unit,
    onRetryFetch: () -> Unit,
    modifier: Modifier = Modifier,
    entry: InboxEntry? = null,
) {
    val presentation = remember(error) { resolveReaderFetchErrorPresentation(error) } ?: return
    val colors = LocalRocheColors.current

    RocheSurfaceCard(modifier = modifier.testTag("reader_fetch_error_card")) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            entry?.let {
                ReaderFallbackPreviewImage(entry = it, testTag = "reader_fetch_error_preview_img")
            }
            Text(
                text = presentation.heading,
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 17.5.sp,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = presentation.explanation,
                color = colors.textSecondary,
                fontSize = 13.5.sp,
                lineHeight = 19.5.sp,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!externalUrl.isNullOrBlank()) {
                    HeaderActionButton(
                        label = "Open Original ↗",
                        style = RocheButtonStyle.PRIMARY,
                        onClick = { onOpenExternalUrl(externalUrl) },
                        modifier = Modifier.testTag("reader_fetch_error_open_btn"),
                    )
                }
                if (canRetryFetch) {
                    HeaderActionButton(
                        label = "Retry Fetch",
                        style = RocheButtonStyle.SECONDARY,
                        onClick = onRetryFetch,
                        modifier = Modifier.testTag("reader_fetch_error_retry_btn"),
                    )
                }
            }
        }
    }
}
