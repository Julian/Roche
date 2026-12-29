package com.grayvines.roche.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.core.youtubeThumbnailUrlForVideoId
import com.grayvines.roche.data.dearrow.DeArrowRepository
import com.grayvines.roche.data.dearrow.DeArrowVideoState
import com.grayvines.roche.model.InboxEntry
import uniffi.roche_core.DeArrowThumbnailSource
import uniffi.roche_core.DeArrowTitleSource
import uniffi.roche_core_ffi.dearrowExtractVideoId
import uniffi.roche_core_ffi.dearrowIsValidVideoId
import uniffi.roche_core_ffi.dearrowResolveVideoPresentation

val LocalDeArrowRepository = staticCompositionLocalOf<DeArrowRepository?> { null }

internal data class DeArrowUiResult(
    val videoId: String?,
    val displayTitle: String,
    val primaryThumbnailUrl: String?,
    val fallbackThumbnailUrl: String?,
    val hasTitleOverride: Boolean,
    val hasThumbnailOverride: Boolean,
    val isDeArrowThumbnail: Boolean,
    val hasOverride: Boolean,
    val isShowingOriginal: Boolean,
    val onToggleShowOriginal: (() -> Unit)?,
)

@Composable
internal fun rememberDeArrowEnabled(): Boolean {
    val repo = LocalDeArrowRepository.current
    val enabled by
        repo?.enabled?.collectAsStateWithLifecycle() ?: remember { mutableStateOf(false) }
    return enabled
}

@Composable
internal fun rememberDeArrowUi(
    url: String?,
    originalTitle: String,
    originalThumbnailUrl: String?,
    enabledOverride: Boolean? = null,
): DeArrowUiResult {
    val repo = LocalDeArrowRepository.current
    val enabled = enabledOverride ?: rememberDeArrowEnabled()
    val videoId =
        remember(url) {
            if (!url.isNullOrBlank() && url.contains("youtu", ignoreCase = true)) {
                dearrowExtractVideoId(url)
            } else {
                null
            }
        }
    return rememberDeArrowUiForVideoId(
        repo = repo,
        enabled = enabled,
        videoId = videoId,
        originalTitle = originalTitle,
        originalThumbnailUrl = originalThumbnailUrl,
    )
}

@Composable
internal fun rememberInboxEntryDeArrow(
    entry: InboxEntry,
    enabledOverride: Boolean? = null,
): DeArrowUiResult {
    val effectiveThumbnail =
        remember(entry.thumbnailUrl, entry.contentHtml, entry.url) { entry.effectiveThumbnailUrl }
    return rememberDeArrowUi(
        url = entry.url,
        originalTitle = entry.title,
        originalThumbnailUrl = effectiveThumbnail,
        enabledOverride = enabledOverride,
    )
}

@Composable
internal fun rememberDeArrowUiByVideoId(
    videoId: String?,
    originalTitle: String,
    originalThumbnailUrl: String? = null,
): DeArrowUiResult {
    val repo = LocalDeArrowRepository.current
    val enabled by
        repo?.enabled?.collectAsStateWithLifecycle() ?: remember { mutableStateOf(false) }
    val validId =
        remember(videoId) {
            val clean = videoId?.trim()
            if (!clean.isNullOrEmpty() && dearrowIsValidVideoId(clean)) clean else null
        }
    return rememberDeArrowUiForVideoId(
        repo = repo,
        enabled = enabled,
        videoId = validId,
        originalTitle = originalTitle,
        originalThumbnailUrl = originalThumbnailUrl,
    )
}

@Composable
private fun rememberDeArrowUiForVideoId(
    repo: DeArrowRepository?,
    enabled: Boolean,
    videoId: String?,
    originalTitle: String,
    originalThumbnailUrl: String?,
): DeArrowUiResult {
    LaunchedEffect(repo, enabled, videoId) {
        if (repo != null && enabled && videoId != null) {
            repo.requestVideoId(videoId)
        }
    }
    return if (repo == null || !enabled || videoId == null) {
        remember(videoId, originalTitle, originalThumbnailUrl) {
            inactiveDeArrowUiResult(videoId, originalTitle, originalThumbnailUrl)
        }
    } else {
        rememberActiveDeArrowUi(
            repo = repo,
            videoId = videoId,
            originalTitle = originalTitle,
            originalThumbnailUrl = originalThumbnailUrl,
        )
    }
}

internal fun inactiveDeArrowUiResult(
    videoId: String?,
    originalTitle: String,
    originalThumbnailUrl: String?,
): DeArrowUiResult {
    val cleanOriginal = originalThumbnailUrl?.trim()?.takeIf { it.isNotEmpty() }
    val ytFallback = youtubeThumbnailUrlForVideoId(videoId)
    val primaryThumb = cleanOriginal ?: ytFallback
    val fallbackThumb =
        if (cleanOriginal != null && ytFallback != null && cleanOriginal != ytFallback) {
            ytFallback
        } else {
            null
        }
    return DeArrowUiResult(
        videoId = null,
        displayTitle = originalTitle,
        primaryThumbnailUrl = primaryThumb,
        fallbackThumbnailUrl = fallbackThumb,
        hasTitleOverride = false,
        hasThumbnailOverride = false,
        isDeArrowThumbnail = false,
        hasOverride = false,
        isShowingOriginal = false,
        onToggleShowOriginal = null,
    )
}

@Composable
private fun rememberActiveDeArrowUi(
    repo: DeArrowRepository,
    videoId: String,
    originalTitle: String,
    originalThumbnailUrl: String?,
): DeArrowUiResult {
    val videoState: DeArrowVideoState =
        key(repo, videoId) {
            val videoStateFlow = remember(repo, videoId) { repo.observeVideoState(videoId) }
            val initialState = remember(repo, videoId) { repo.currentVideoState(videoId) }
            videoStateFlow.collectAsStateWithLifecycle(initialValue = initialState).value
        }
    return remember(repo, videoId, originalTitle, originalThumbnailUrl, videoState) {
        buildActiveDeArrowUiResult(
            videoId = videoId,
            originalTitle = originalTitle,
            originalThumbnailUrl = originalThumbnailUrl,
            videoState = videoState,
            onToggleShowOriginal = { repo.toggleShowOriginal(videoId) },
        )
    }
}

internal fun buildActiveDeArrowUiResult(
    videoId: String,
    originalTitle: String,
    originalThumbnailUrl: String?,
    videoState: DeArrowVideoState,
    onToggleShowOriginal: () -> Unit = {},
): DeArrowUiResult {
    val activePresentation =
        dearrowResolveVideoPresentation(
            videoId = videoId,
            originalTitle = originalTitle,
            originalThumbnailUrl = originalThumbnailUrl,
            brandingLoaded = videoState.brandingLoaded,
            branding = videoState.branding,
            showOriginal = false,
        )
    val presentation =
        if (videoState.showOriginal) {
            dearrowResolveVideoPresentation(
                videoId = videoId,
                originalTitle = originalTitle,
                originalThumbnailUrl = originalThumbnailUrl,
                brandingLoaded = videoState.brandingLoaded,
                branding = videoState.branding,
                showOriginal = true,
            )
        } else {
            activePresentation
        }
    val hasTitleOverride =
        activePresentation.titleSource != DeArrowTitleSource.ORIGINAL &&
            activePresentation.displayTitle != originalTitle
    val hasThumbnailOverride =
        activePresentation.thumbnailSource != DeArrowThumbnailSource.ORIGINAL &&
            activePresentation.primaryThumbnailUrl != null
    val isShowingOriginal = videoState.showOriginal && presentation.hasOverride
    return DeArrowUiResult(
        videoId = videoId,
        displayTitle = presentation.displayTitle,
        primaryThumbnailUrl = presentation.primaryThumbnailUrl,
        fallbackThumbnailUrl = presentation.fallbackThumbnailUrl,
        hasTitleOverride = hasTitleOverride,
        hasThumbnailOverride = hasThumbnailOverride,
        isDeArrowThumbnail = hasThumbnailOverride && !isShowingOriginal,
        hasOverride = presentation.hasOverride,
        isShowingOriginal = isShowingOriginal,
        onToggleShowOriginal = if (presentation.hasOverride) onToggleShowOriginal else null,
    )
}

@Composable
internal fun DeArrowToggleButton(
    isShowingOriginal: Boolean,
    onToggle: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier,
) {
    HeaderActionButton(
        label = if (isShowingOriginal) "Show DeArrow" else "Show original",
        style = RocheButtonStyle.SECONDARY,
        onClick = onToggle,
        modifier = modifier.testTag(testTag),
    )
}

internal fun replaceAccessibilityTitle(
    accessibilityLabel: String,
    originalTitle: String,
    displayTitle: String,
): String {
    if (displayTitle == originalTitle || originalTitle.isBlank()) {
        return accessibilityLabel
    }
    val cleanOriginal = stripInlineMathDelimiters(originalTitle)
    val cleanDisplay = stripInlineMathDelimiters(displayTitle)
    if (cleanOriginal == cleanDisplay || cleanOriginal.isBlank()) {
        return accessibilityLabel
    }
    val segments = accessibilityLabel.split(", ")
    val exactIdx = segments.indexOfFirst { it == cleanOriginal || it == originalTitle }
    if (exactIdx >= 0) {
        return segments
            .mapIndexed { idx, segment -> if (idx == exactIdx) cleanDisplay else segment }
            .joinToString(", ")
    }
    return when {
        accessibilityLabel.contains(cleanOriginal) ->
            accessibilityLabel.replaceFirst(cleanOriginal, cleanDisplay)
        accessibilityLabel.contains(originalTitle) ->
            accessibilityLabel.replaceFirst(originalTitle, cleanDisplay)
        else -> accessibilityLabel
    }
}
