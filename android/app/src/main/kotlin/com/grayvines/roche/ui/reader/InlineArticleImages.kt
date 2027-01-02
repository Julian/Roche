package com.grayvines.roche.ui.reader

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.size.Precision
import coil3.size.Scale
import coil3.toBitmap
import com.grayvines.roche.core.isYoutubeUrl
import com.grayvines.roche.media.RocheImageModel
import com.grayvines.roche.media.TARGET_INLINE_IMAGE_PX
import com.grayvines.roche.media.resolveImageModel
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.reader.ArticleBlock
import com.grayvines.roche.reader.resolveSafeAnchorHref
import com.grayvines.roche.ui.components.LocalOnOpenVideo
import com.grayvines.roche.ui.components.LocalRocheImageEngine
import com.grayvines.roche.ui.components.drawArticleImagePlaceholder
import com.grayvines.roche.ui.theme.LocalReaderFontScale
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import uniffi.roche_core_ffi.epubParseAssetPath

internal val LocalOfflineEntryId = staticCompositionLocalOf<String?> { null }

internal data class LocalEpubAssetSource(
    val canonicalPath: String,
    val fingerprint: String,
)

internal val LocalReaderEpubAssetSource = staticCompositionLocalOf<LocalEpubAssetSource?> { null }

internal sealed interface InlineImageLoadState {
    data object Loading : InlineImageLoadState

    data class Success(
        val painter: Painter,
        val widthPx: Int,
        val heightPx: Int,
        val extractBitmap: () -> ImageBitmap,
    ) : InlineImageLoadState

    data object Suppressed : InlineImageLoadState

    data object Error : InlineImageLoadState
}

internal fun isTrackingPixelSize(widthPx: Int, heightPx: Int): Boolean =
    widthPx < MIN_TRACKING_PIXEL_DIMENSION_PX || heightPx < MIN_TRACKING_PIXEL_DIMENSION_PX

@Composable
internal fun RenderImageBlock(
    block: ArticleBlock.ImageBlock,
    linkStyles: TextLinkStyles,
    baseUrl: String? = null,
    onOpenUrl: ((String) -> Unit)? = null,
    onLinkTap: ((TappedReaderLink) -> Unit)? = null,
    onZoomImage: ((ImageBitmap, ArticleBlock.ImageBlock) -> Unit)? = null,
) {
    val imageEngine = LocalRocheImageEngine.current
    val offlineEntryId = LocalOfflineEntryId.current
    val epubAssetSource = LocalReaderEpubAssetSource.current
    val effectiveOnLinkTap = onLinkTap ?: LocalOnReaderLinkTap.current
    var retryAttempt by
        remember(block.url, offlineEntryId, epubAssetSource) { mutableIntStateOf(0) }
    when (
        val state =
            rememberInlineImageState(
                imageUrl = block.url,
                offlineItemId = offlineEntryId,
                epubAssetSource = epubAssetSource,
                retryAttempt = retryAttempt,
            )
    ) {
        is InlineImageLoadState.Success ->
            RenderLoadedInlineImage(
                state = state,
                block = block,
                linkStyles = linkStyles,
                baseUrl = baseUrl,
                onOpenUrl = onOpenUrl,
                onLinkTap = effectiveOnLinkTap,
                onZoomImage = onZoomImage,
            )
        InlineImageLoadState.Loading ->
            RenderLoadingInlineImage(
                block = block,
                linkStyles = linkStyles,
                baseUrl = baseUrl,
                onOpenUrl = onOpenUrl,
            )
        InlineImageLoadState.Suppressed -> Unit
        InlineImageLoadState.Error ->
            RenderErrorInlineImage(
                block = block,
                linkStyles = linkStyles,
                baseUrl = baseUrl,
                onOpenUrl = onOpenUrl,
                onRetry = {
                    imageEngine?.clearFailedKey(block.url)
                    retryAttempt++
                },
            )
    }
}

@Composable
private fun RenderLoadedInlineImage(
    state: InlineImageLoadState.Success,
    block: ArticleBlock.ImageBlock,
    linkStyles: TextLinkStyles,
    baseUrl: String?,
    onOpenUrl: ((String) -> Unit)?,
    onLinkTap: ((TappedReaderLink) -> Unit)?,
    onZoomImage: ((ImageBitmap, ArticleBlock.ImageBlock) -> Unit)?,
) {
    val colors = LocalRocheColors.current
    val onOpenVideo = LocalOnOpenVideo.current
    val shape = RocheShapes.Card
    val videoLinkUrl = resolveInlineVideoLinkUrl(block, baseUrl)
    val aspectRatio =
        (state.widthPx.toFloat() / state.heightPx.toFloat().coerceAtLeast(1f)).coerceIn(
            MIN_INLINE_ASPECT_RATIO,
            MAX_INLINE_ASPECT_RATIO,
        )
    val sizeModifier =
        if (videoLinkUrl != null) {
            Modifier.fillMaxWidth().heightIn(max = 420.dp).aspectRatio(aspectRatio)
        } else {
            Modifier.fillMaxWidth().aspectRatio(aspectRatio)
        }
    Column(
        modifier = Modifier.fillMaxWidth().testTag(READER_INLINE_IMAGE_TAG),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                sizeModifier
                    .clip(shape)
                    .background(colors.surfaceElevated)
                    .border(width = 1.dp, color = colors.border, shape = shape)
                    .articleImageInteraction(
                        extractBitmap = state.extractBitmap,
                        block = block,
                        videoLinkUrl = videoLinkUrl,
                        onOpenVideo = onOpenVideo,
                        onOpenUrl = onOpenUrl,
                        onLinkTap = onLinkTap,
                        onZoomImage = onZoomImage,
                    ),
        ) {
            Image(
                painter = state.painter,
                contentDescription =
                    if (videoLinkUrl != null || onZoomImage != null) null else block.alt,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
            if (videoLinkUrl != null) {
                VideoEmbedPlayBadge()
            }
        }
        if (!block.captionHtml.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            RenderImageCaption(
                captionHtml = block.captionHtml,
                linkStyles = linkStyles,
                baseUrl = baseUrl,
                onOpenUrl = onOpenUrl,
            )
        }
    }
}

private fun Modifier.articleImageInteraction(
    extractBitmap: () -> ImageBitmap,
    block: ArticleBlock.ImageBlock,
    videoLinkUrl: String?,
    onOpenVideo: ((SmartTubeVideoRequest) -> Unit)?,
    onOpenUrl: ((String) -> Unit)?,
    onLinkTap: ((TappedReaderLink) -> Unit)?,
    onZoomImage: ((ImageBitmap, ArticleBlock.ImageBlock) -> Unit)?,
): Modifier =
    when {
        videoLinkUrl != null -> {
            val desc =
                block.alt?.takeIf { it.isNotBlank() }?.let { "$it. Tap for video options" }
                    ?: "Embedded video. Tap for video options"
            clickable {
                if (onLinkTap != null) {
                    onLinkTap(
                        TappedReaderLink(
                            url = videoLinkUrl,
                            anchorText = block.alt?.takeIf { it.isNotBlank() },
                        )
                    )
                } else if (isYoutubeUrl(videoLinkUrl) && onOpenVideo != null) {
                    onOpenVideo(
                        SmartTubeVideoRequest(
                            url = videoLinkUrl,
                            title = block.alt?.takeIf { it.isNotBlank() } ?: "Video",
                        )
                    )
                } else {
                    onOpenUrl?.invoke(videoLinkUrl)
                }
            }
                .semantics {
                    role = Role.Button
                    contentDescription = desc
                }
        }
        onZoomImage != null -> {
            val desc =
                block.alt?.takeIf { it.isNotBlank() }?.let { "$it. Tap to zoom" }
                    ?: "Article image. Tap to zoom"
            clickable { onZoomImage(extractBitmap(), block) }
                .semantics {
                    role = Role.Button
                    contentDescription = desc
                }
        }
        else -> {
            this
        }
    }

@Composable
private fun VideoEmbedPlayBadge() {
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.size(56.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.65f))
                .border(
                    width = 1.5.dp,
                    color = Color.White.copy(alpha = 0.85f),
                    shape = CircleShape,
                ),
    ) {
        Canvas(modifier = Modifier.size(22.dp)) {
            val triangle =
                Path().apply {
                    moveTo(size.width * 0.28f, size.height * 0.16f)
                    lineTo(size.width * 0.86f, size.height * 0.50f)
                    lineTo(size.width * 0.28f, size.height * 0.84f)
                    close()
                }
            drawPath(path = triangle, color = Color.White)
        }
    }
}

@Composable
private fun RenderLoadingInlineImage(
    block: ArticleBlock.ImageBlock,
    linkStyles: TextLinkStyles,
    baseUrl: String?,
    onOpenUrl: ((String) -> Unit)?,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Card
    val landscapePath = remember { Path() }
    val placeholderRatio = resolvePlaceholderAspectRatio(block.width, block.height)
    Column(
        modifier = Modifier.fillMaxWidth().testTag(READER_INLINE_IMAGE_TAG),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .aspectRatio(placeholderRatio)
                    .clip(shape)
                    .background(colors.surfaceElevated)
                    .border(width = 1.dp, color = colors.border, shape = shape)
        ) {
            Canvas(modifier = Modifier.matchParentSize()) {
                drawArticleImagePlaceholder(colors = colors, landscape = landscapePath)
            }
        }
        if (!block.captionHtml.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            RenderImageCaption(
                captionHtml = block.captionHtml,
                linkStyles = linkStyles,
                baseUrl = baseUrl,
                onOpenUrl = onOpenUrl,
            )
        }
    }
}

@Composable
private fun RenderErrorInlineImage(
    block: ArticleBlock.ImageBlock,
    linkStyles: TextLinkStyles,
    baseUrl: String?,
    onOpenUrl: ((String) -> Unit)?,
    onRetry: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val scale = LocalReaderFontScale.current
    val shape = RocheShapes.Card
    val fallbackLabel = block.alt?.takeIf { it.isNotBlank() } ?: "Image unavailable"
    Column(modifier = Modifier.fillMaxWidth().testTag(READER_INLINE_IMAGE_TAG)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier =
                Modifier.fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(shape)
                    .background(colors.surfaceElevated)
                    .border(width = 1.dp, color = colors.border, shape = shape)
                    .clickable(onClick = onRetry)
                    .semantics {
                        role = Role.Button
                        contentDescription = "$fallbackLabel. Tap to retry loading image"
                    }
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .testTag("reader_inline_image_retry_btn"),
        ) {
            Text(
                text = fallbackLabel,
                color = colors.textMuted,
                fontFamily = FontFamily.SansSerif,
                fontSize = (12.5f * scale).sp,
                lineHeight = (18f * scale).sp,
                modifier = Modifier.weight(1f).padding(end = 10.dp),
            )
            Text(
                text = "Tap to retry",
                color = colors.accentBlue,
                fontFamily = FontFamily.SansSerif,
                fontSize = (12f * scale).sp,
                fontWeight = FontWeight.Medium,
            )
        }
        if (!block.captionHtml.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            RenderImageCaption(
                captionHtml = block.captionHtml,
                linkStyles = linkStyles,
                baseUrl = baseUrl,
                onOpenUrl = onOpenUrl,
            )
        }
    }
}

private fun resolvePlaceholderAspectRatio(width: Int?, height: Int?): Float {
    val w = width?.takeIf { it > 0 }
    val h = height?.takeIf { it > 0 }
    return if (w != null && h != null) {
        (w.toFloat() / h.toFloat()).coerceIn(MIN_INLINE_ASPECT_RATIO, MAX_INLINE_ASPECT_RATIO)
    } else {
        DEFAULT_INLINE_ASPECT_RATIO
    }
}

@Composable
private fun RenderImageCaption(
    captionHtml: String,
    linkStyles: TextLinkStyles,
    baseUrl: String?,
    onOpenUrl: ((String) -> Unit)?,
) {
    val colors = LocalRocheColors.current
    val scale = LocalReaderFontScale.current
    val annotated =
        rememberRichHtmlText(
            html = captionHtml,
            linkStyles = linkStyles,
            codeBackground = colors.surfaceElevated,
            baseUrl = baseUrl,
            onOpenUrl = onOpenUrl,
            invertItalics = true,
        )
    Text(
        text = annotated,
        color = colors.textSecondary,
        fontFamily = currentHeadlineFontFamily(),
        fontStyle = FontStyle.Italic,
        fontSize = (13f * scale).sp,
        lineHeight = (19f * scale).sp,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
    )
}

internal fun resolveInlineImageModel(
    imageUrl: String,
    epubAssetSource: LocalEpubAssetSource?,
    offlineItemId: String?,
    retryAttempt: Int = 0,
): RocheImageModel? {
    val trimmed = imageUrl.trim()
    return when {
        epubAssetSource != null ->
            epubParseAssetPath(trimmed)?.let { archivePath ->
                RocheImageModel.EpubAssetImage(
                    epubFilePath = epubAssetSource.canonicalPath,
                    archivePath = archivePath,
                    epubFingerprint = epubAssetSource.fingerprint,
                    offlineItemId = offlineItemId,
                    retryAttempt = retryAttempt,
                )
            }
        trimmed.startsWith(EPUB_ASSET_URL_PREFIX, ignoreCase = true) -> null
        else ->
            resolveImageModel(
                rawKey = trimmed,
                allowServerMedia = false,
                offlineItemId = offlineItemId,
                retryAttempt = retryAttempt,
            )
    }
}

@Composable
private fun rememberInlineImageState(
    imageUrl: String,
    offlineItemId: String?,
    epubAssetSource: LocalEpubAssetSource?,
    retryAttempt: Int = 0,
): InlineImageLoadState {
    val imageEngine = LocalRocheImageEngine.current ?: return InlineImageLoadState.Error
    val model =
        remember(imageUrl, epubAssetSource, offlineItemId, retryAttempt) {
            resolveInlineImageModel(
                imageUrl = imageUrl,
                epubAssetSource = epubAssetSource,
                offlineItemId = offlineItemId,
                retryAttempt = retryAttempt,
            )
        } ?: return InlineImageLoadState.Error
    val context = LocalPlatformContext.current
    val request =
        remember(context, model) {
            ImageRequest.Builder(context)
                .data(model)
                .size(TARGET_INLINE_IMAGE_PX)
                .scale(Scale.FIT)
                .precision(Precision.INEXACT)
                .apply {
                    if (model is RocheImageModel.EpubAssetImage) {
                        diskCachePolicy(CachePolicy.DISABLED)
                    }
                    if (retryAttempt > 0) {
                        memoryCachePolicy(CachePolicy.WRITE_ONLY)
                    }
                }
                .build()
        }
    val painter =
        key(retryAttempt) {
            rememberAsyncImagePainter(
                model = request,
                imageLoader = imageEngine.imageLoader,
                contentScale = ContentScale.Fit,
            )
        }
    val painterState by painter.state.collectAsState()
    return remember(painterState, model) { mapInlinePainterState(painterState, painter, model) }
}

private fun mapInlinePainterState(
    painterState: AsyncImagePainter.State,
    painter: Painter,
    model: RocheImageModel,
): InlineImageLoadState =
    when (painterState) {
        is AsyncImagePainter.State.Success -> {
            val image = painterState.result.image
            when {
                painterState.result.request.data != model -> InlineImageLoadState.Loading
                isTrackingPixelSize(image.width, image.height) -> InlineImageLoadState.Suppressed
                else ->
                    InlineImageLoadState.Success(
                        painter = painter,
                        widthPx = image.width,
                        heightPx = image.height,
                        extractBitmap = { image.toBitmap().asImageBitmap() },
                    )
            }
        }
        is AsyncImagePainter.State.Error -> {
            if (painterState.result.request.data == model) {
                InlineImageLoadState.Error
            } else {
                InlineImageLoadState.Loading
            }
        }
        is AsyncImagePainter.State.Loading,
        is AsyncImagePainter.State.Empty -> {
            InlineImageLoadState.Loading
        }
    }

private fun resolveInlineVideoLinkUrl(block: ArticleBlock.ImageBlock, baseUrl: String?): String? =
    block.linkUrl?.takeIf { block.isVideoEmbed }?.let { raw -> resolveSafeAnchorHref(raw, baseUrl) }

private const val MIN_TRACKING_PIXEL_DIMENSION_PX = 16
private const val MIN_INLINE_ASPECT_RATIO = 0.25f
private const val MAX_INLINE_ASPECT_RATIO = 5.0f
private const val DEFAULT_INLINE_ASPECT_RATIO = 1.777f
private const val READER_INLINE_IMAGE_TAG = "reader_inline_image"
private const val EPUB_ASSET_URL_PREFIX = "epub-asset://"
