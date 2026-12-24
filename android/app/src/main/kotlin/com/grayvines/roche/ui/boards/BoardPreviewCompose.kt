package com.grayvines.roche.ui.boards

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.grayvines.roche.core.youtubeThumbnailUrl
import com.grayvines.roche.data.boards.BoardPreviewRepository
import com.grayvines.roche.data.boards.validateUsablePreviewThumbnail

val LocalBoardPreviewRepository = staticCompositionLocalOf<BoardPreviewRepository?> { null }

@Composable
internal fun rememberBoardPreviewThumbnail(
    url: String?,
    existingThumbnailUrl: String?,
): String? {
    val cleanExisting =
        remember(existingThumbnailUrl) { validateUsablePreviewThumbnail(existingThumbnailUrl) }
    if (cleanExisting != null) return cleanExisting
    val cleanUrl = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val deterministicYt = remember(cleanUrl) { youtubeThumbnailUrl(cleanUrl) }
    if (deterministicYt != null) return deterministicYt
    val repo = LocalBoardPreviewRepository.current ?: return null
    LaunchedEffect(repo, cleanUrl) { repo.requestPreview(cleanUrl) }
    val previewUrl by
        key(repo, cleanUrl) {
            val flow = remember(repo, cleanUrl) { repo.observeThumbnail(cleanUrl) }
            val initial = remember(repo, cleanUrl) { repo.currentThumbnail(cleanUrl) }
            flow.collectAsStateWithLifecycle(initialValue = initial)
        }
    return previewUrl
}
