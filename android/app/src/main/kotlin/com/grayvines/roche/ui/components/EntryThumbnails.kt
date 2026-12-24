@file:Suppress("MagicNumber")

package com.grayvines.roche.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.decode.DataSource
import coil3.request.ImageRequest
import coil3.size.Precision
import coil3.size.Scale
import com.grayvines.roche.media.RocheImageEngine
import com.grayvines.roche.media.RocheImageModel
import com.grayvines.roche.media.TARGET_FAVICON_PX
import com.grayvines.roche.media.TARGET_GRID_COVER_PX
import com.grayvines.roche.media.TARGET_INLINE_IMAGE_PX
import com.grayvines.roche.media.TARGET_THUMBNAIL_PX
import com.grayvines.roche.media.buildEntryImageModels
import com.grayvines.roche.media.buildPublicImageModels
import com.grayvines.roche.media.normalizeFaviconCandidates
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheColors
import com.grayvines.roche.ui.theme.RocheShapes

val LocalRocheImageEngine = staticCompositionLocalOf<RocheImageEngine?> { null }

/**
 * Renders a rounded site favicon badge (`28.dp` on Feeds rows, `14.dp` inline in Inbox meta).
 * Attempts to load and cache the site's favicon via [rememberFaviconPainter] across ordered
 * [faviconCandidates], falling back to a crisp brand/domain emblem only when no image is loaded.
 */
@Composable
fun SiteFaviconBadge(
    faviconCandidates: List<String>,
    domain: String,
    title: String,
    modifier: Modifier = Modifier,
    feedType: FeedType? = null,
    size: Dp = 28.dp,
) {
    val colors = LocalRocheColors.current
    val shape = if (size >= 22.dp) RocheShapes.Micro else SMALL_FAVICON_SHAPE
    val painter = rememberFaviconPainter(faviconCandidates)
    val brandStyle =
        remember(domain, title, feedType) {
            resolveFaviconBrandStyle(domain = domain, title = title, feedType = feedType)
        }
    val containerBg =
        if (painter != null) {
            if (colors.isDark) DARK_FAVICON_LOADED_PLATE else Color.Transparent
        } else {
            brandStyle.backgroundColor
        }

    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .size(size)
                .clip(shape)
                .background(containerBg)
                .border(width = 0.75.dp, color = colors.border, shape = shape),
    ) {
        if (painter != null) {
            Image(
                painter = painter,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            SiteFaviconFallbackGlyph(brandStyle = brandStyle, size = size)
        }
    }
}

@Composable
fun SiteFaviconBadge(
    primaryFaviconUrl: String?,
    fallbackFaviconUrl: String?,
    domain: String,
    title: String,
    modifier: Modifier = Modifier,
    feedType: FeedType? = null,
    size: Dp = 28.dp,
) {
    val candidates =
        remember(primaryFaviconUrl, fallbackFaviconUrl) {
            listOfNotNull(primaryFaviconUrl, fallbackFaviconUrl)
        }
    SiteFaviconBadge(
        faviconCandidates = candidates,
        domain = domain,
        title = title,
        modifier = modifier,
        feedType = feedType,
        size = size,
    )
}

@Composable
private fun SiteFaviconFallbackGlyph(brandStyle: FaviconBrandStyle, size: Dp) {
    when (brandStyle.kind) {
        FaviconGlyphKind.ARXIV -> {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = this.size.width
                val h = this.size.height
                val stroke = Stroke(width = w * 0.12f, cap = StrokeCap.Round)
                drawLine(
                    brandStyle.foregroundColor,
                    Offset(w * 0.28f, h * 0.28f),
                    Offset(w * 0.72f, h * 0.72f),
                    stroke.width,
                    StrokeCap.Round,
                )
                drawLine(
                    brandStyle.foregroundColor,
                    Offset(w * 0.72f, h * 0.28f),
                    Offset(w * 0.28f, h * 0.72f),
                    stroke.width,
                    StrokeCap.Round,
                )
            }
        }
        FaviconGlyphKind.YOUTUBE -> {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = this.size.width
                val h = this.size.height
                val tri =
                    Path().apply {
                        moveTo(w * 0.38f, h * 0.30f)
                        lineTo(w * 0.70f, h * 0.50f)
                        lineTo(w * 0.38f, h * 0.70f)
                        close()
                    }
                drawPath(path = tri, color = brandStyle.foregroundColor)
            }
        }
        FaviconGlyphKind.MONOGRAM -> {
            val fontSize = if (size >= 22.dp) 11.sp else 8.sp
            Text(
                text = brandStyle.monogram,
                color = brandStyle.foregroundColor,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = fontSize,
                lineHeight = fontSize,
                softWrap = false,
                maxLines = 1,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

private enum class FaviconGlyphKind {
    ARXIV,
    YOUTUBE,
    MONOGRAM,
}

private data class FaviconBrandStyle(
    val kind: FaviconGlyphKind,
    val backgroundColor: Color,
    val foregroundColor: Color,
    val monogram: String,
)

private fun resolveFaviconBrandStyle(
    domain: String,
    title: String,
    feedType: FeedType?,
): FaviconBrandStyle {
    val cleanDomain = domain.lowercase()
    val monogram = extractDomainMonogram(cleanDomain.ifBlank { title })
    val defaultPaletteIndex =
        Math.floorMod(cleanDomain.ifBlank { title }.hashCode(), FAVICON_SWATCHES.size)
    val (defaultBg, defaultFg) = FAVICON_SWATCHES[defaultPaletteIndex]
    return when {
        feedType == FeedType.ARXIV || "arxiv" in cleanDomain ->
            FaviconBrandStyle(
                kind = FaviconGlyphKind.ARXIV,
                backgroundColor = ARXIV_BRAND_BG,
                foregroundColor = Color.White,
                monogram = "arX",
            )
        feedType == FeedType.YOUTUBE || "youtube" in cleanDomain || "youtu.be" in cleanDomain ->
            FaviconBrandStyle(
                kind = FaviconGlyphKind.YOUTUBE,
                backgroundColor = YOUTUBE_BRAND_BG,
                foregroundColor = Color.White,
                monogram = "YT",
            )
        feedType == FeedType.PODCAST ->
            FaviconBrandStyle(
                kind = FaviconGlyphKind.MONOGRAM,
                backgroundColor = PODCAST_BRAND_BG,
                foregroundColor = Color(0xFFE4DFDA),
                monogram = monogram,
            )
        "ycombinator" in cleanDomain || "hnrss" in cleanDomain ->
            FaviconBrandStyle(
                kind = FaviconGlyphKind.MONOGRAM,
                backgroundColor = HN_BRAND_BG,
                foregroundColor = Color.White,
                monogram = "Y",
            )
        else ->
            FaviconBrandStyle(
                kind = FaviconGlyphKind.MONOGRAM,
                backgroundColor = defaultBg,
                foregroundColor = defaultFg,
                monogram = monogram,
            )
    }
}

private val DARK_FAVICON_LOADED_PLATE = Color(0xE6FFFFFF)
private val ARXIV_BRAND_BG = Color(0xFFB31B1B)
private val YOUTUBE_BRAND_BG = Color(0xFFC13832)
private val PODCAST_BRAND_BG = Color(0xFF28485C)
private val HN_BRAND_BG = Color(0xFFFF6600)

private fun extractDomainMonogram(source: String): String {
    val token =
        source
            .trim()
            .removePrefix("https://")
            .removePrefix("http://")
            .removePrefix("www.")
            .substringBefore('.')
            .filter { it.isLetterOrDigit() }
    return when {
        token.length >= 2 -> token.take(2).lowercase()
        token.length == 1 -> token.uppercase()
        else -> "••"
    }
}

private val FAVICON_SWATCHES =
    listOf(
        Color(0xFF28485C) to Color(0xFFE4DFDA),
        Color(0xFF254D4B) to Color(0xFFE4DFDA),
        Color(0xFF4A3D2C) to Color(0xFFE4DFDA),
        Color(0xFF4E2D31) to Color(0xFFE4DFDA),
        Color(0xFF333B42) to Color(0xFFE4DFDA),
    )

internal fun DrawScope.drawPodcastArtworkCanvas(colors: RocheColors) {
    val w = size.width
    val h = size.height
    val barWidths = w * 0.08f
    val heights = listOf(0.28f, 0.56f, 0.74f, 0.44f, 0.62f, 0.32f)
    heights.forEachIndexed { idx, frac ->
        val x = w * (0.16f + idx * 0.125f)
        val barH = h * frac
        drawRoundRect(
            color = colors.accentBlue.copy(alpha = 0.72f),
            topLeft = Offset(x, (h - barH) * 0.5f),
            size = Size(barWidths, barH),
            cornerRadius = CornerRadius(barWidths * 0.5f, barWidths * 0.5f),
        )
    }
}

internal fun DrawScope.drawArticleImagePlaceholder(
    colors: RocheColors,
    landscape: Path,
) {
    val w = size.width
    val h = size.height
    drawCircle(
        color = colors.accentVerdigris.copy(alpha = ARTICLE_SUN_ALPHA),
        radius = w * ARTICLE_SUN_RADIUS,
        center = Offset(w * ARTICLE_SUN_CX, h * ARTICLE_SUN_CY),
    )
    landscape.rewind()
    landscape.moveTo(w * ARTICLE_MNT_X0, h * ARTICLE_MNT_BASE_Y)
    landscape.lineTo(w * ARTICLE_MNT_X1, h * ARTICLE_MNT_PEAK1_Y)
    landscape.lineTo(w * ARTICLE_MNT_X2, h * ARTICLE_MNT_VALLEY_Y)
    landscape.lineTo(w * ARTICLE_MNT_X3, h * ARTICLE_MNT_PEAK2_Y)
    landscape.lineTo(w * ARTICLE_MNT_X4, h * ARTICLE_MNT_BASE_Y)
    landscape.close()
    drawPath(
        path = landscape,
        color = colors.textMuted.copy(alpha = ARTICLE_MNT_ALPHA),
    )
}

@Composable
internal fun rememberFaviconPainter(candidates: List<String>): AsyncImagePainter? {
    val cleanCandidates = remember(candidates) { normalizeFaviconCandidates(candidates) }
    if (cleanCandidates.isEmpty()) return null
    val engine = LocalRocheImageEngine.current ?: return null
    val orderedCandidates =
        remember(cleanCandidates, engine) { engine.orderedFaviconCandidates(cleanCandidates) }
    var candidateIndex by remember(cleanCandidates, engine) { mutableIntStateOf(0) }
    val currentUrl = orderedCandidates[candidateIndex.coerceIn(0, orderedCandidates.lastIndex)]
    val currentModel = remember(currentUrl) { RocheImageModel.PublicImage(currentUrl) }
    val context = LocalPlatformContext.current
    val request =
        remember(context, currentModel) {
            ImageRequest.Builder(context)
                .data(currentModel)
                .size(TARGET_FAVICON_PX)
                .scale(Scale.FIT)
                .precision(Precision.INEXACT)
                .build()
        }
    val painter =
        rememberAsyncImagePainter(
            model = request,
            imageLoader = engine.imageLoader,
            contentScale = ContentScale.Fit,
        )
    val state by painter.state.collectAsState()
    val matchedSuccess =
        (state as? AsyncImagePainter.State.Success)?.result?.request?.data == currentModel
    val matchedError =
        (state as? AsyncImagePainter.State.Error)?.result?.request?.data == currentModel
    LaunchedEffect(matchedSuccess, matchedError, cleanCandidates, currentUrl, engine) {
        if (matchedSuccess) {
            engine.faviconWinners.rememberWinner(cleanCandidates, currentUrl)
        } else if (matchedError) {
            engine.faviconWinners.clearIfMatches(cleanCandidates, currentUrl)
            if (candidateIndex < orderedCandidates.lastIndex) {
                candidateIndex++
            }
        }
    }
    return if (matchedSuccess) painter else null
}

@Immutable
internal data class LoadedImageState(
    val painter: Painter? = null,
    val skipFadeIn: Boolean = false,
    val isLoading: Boolean = false,
)

@Composable
internal fun rememberImageFadeAlphaState(
    key: Any?,
    isLoaded: Boolean,
    skipFadeIn: Boolean,
): State<Float> {
    val alphaAnim = remember(key) { Animatable(if (isLoaded && skipFadeIn) 1f else 0f) }
    LaunchedEffect(key, isLoaded, skipFadeIn) {
        when {
            !isLoaded -> alphaAnim.snapTo(0f)
            skipFadeIn -> alphaAnim.snapTo(1f)
            alphaAnim.value < 1f ->
                alphaAnim.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = IMAGE_FADE_IN_MS),
                )
        }
    }
    return remember(alphaAnim, isLoaded, skipFadeIn) {
        derivedStateOf {
            when {
                !isLoaded -> 0f
                skipFadeIn -> 1f
                else -> alphaAnim.value
            }
        }
    }
}

@Composable
internal fun rememberShouldRenderImageFallback(
    imageAlphaState: State<Float>,
    isLoaded: Boolean,
    skipFadeIn: Boolean,
): Boolean {
    val showFallback by
        remember(imageAlphaState, isLoaded, skipFadeIn) {
            derivedStateOf { !isLoaded || !skipFadeIn && imageAlphaState.value < 1f }
        }
    return showFallback
}

@Composable
internal fun rememberEntryThumbnailState(
    serverMediaId: String? = null,
    thumbnailUrl: String? = null,
    fallbackThumbnailUrl: String? = null,
    secondaryFallbackThumbnailUrl: String? = null,
    preferPrimaryPublicUrl: Boolean = false,
    offlineItemId: String? = null,
    contentScale: ContentScale = ContentScale.Crop,
    filterQuality: FilterQuality = FilterQuality.Medium,
): LoadedImageState =
    rememberEntryImageState(
        serverMediaId = serverMediaId,
        thumbnailUrl = thumbnailUrl,
        fallbackThumbnailUrl = fallbackThumbnailUrl,
        secondaryFallbackThumbnailUrl = secondaryFallbackThumbnailUrl,
        preferPrimaryPublicUrl = preferPrimaryPublicUrl,
        offlineItemId = offlineItemId,
        targetSizePx = TARGET_THUMBNAIL_PX,
        contentScale = contentScale,
        filterQuality = filterQuality,
    )

@Composable
internal fun rememberEntryThumbnailPainter(
    serverMediaId: String? = null,
    thumbnailUrl: String? = null,
    fallbackThumbnailUrl: String? = null,
    secondaryFallbackThumbnailUrl: String? = null,
    preferPrimaryPublicUrl: Boolean = false,
    offlineItemId: String? = null,
    contentScale: ContentScale = ContentScale.Crop,
    filterQuality: FilterQuality = FilterQuality.Medium,
): Painter? =
    rememberEntryThumbnailState(
            serverMediaId = serverMediaId,
            thumbnailUrl = thumbnailUrl,
            fallbackThumbnailUrl = fallbackThumbnailUrl,
            secondaryFallbackThumbnailUrl = secondaryFallbackThumbnailUrl,
            preferPrimaryPublicUrl = preferPrimaryPublicUrl,
            offlineItemId = offlineItemId,
            contentScale = contentScale,
            filterQuality = filterQuality,
        )
        .painter

@Composable
internal fun rememberGridCoverState(
    serverMediaId: String? = null,
    thumbnailUrl: String? = null,
    fallbackThumbnailUrl: String? = null,
    secondaryFallbackThumbnailUrl: String? = null,
    preferPrimaryPublicUrl: Boolean = false,
    offlineItemId: String? = null,
    contentScale: ContentScale = ContentScale.Crop,
    filterQuality: FilterQuality = FilterQuality.Medium,
): LoadedImageState =
    rememberEntryImageState(
        serverMediaId = serverMediaId,
        thumbnailUrl = thumbnailUrl,
        fallbackThumbnailUrl = fallbackThumbnailUrl,
        secondaryFallbackThumbnailUrl = secondaryFallbackThumbnailUrl,
        preferPrimaryPublicUrl = preferPrimaryPublicUrl,
        offlineItemId = offlineItemId,
        targetSizePx = TARGET_GRID_COVER_PX,
        contentScale = contentScale,
        filterQuality = filterQuality,
    )

@Composable
internal fun rememberGridCoverPainter(
    serverMediaId: String? = null,
    thumbnailUrl: String? = null,
    fallbackThumbnailUrl: String? = null,
    secondaryFallbackThumbnailUrl: String? = null,
    preferPrimaryPublicUrl: Boolean = false,
    offlineItemId: String? = null,
    contentScale: ContentScale = ContentScale.Crop,
    filterQuality: FilterQuality = FilterQuality.Medium,
): Painter? =
    rememberGridCoverState(
            serverMediaId = serverMediaId,
            thumbnailUrl = thumbnailUrl,
            fallbackThumbnailUrl = fallbackThumbnailUrl,
            secondaryFallbackThumbnailUrl = secondaryFallbackThumbnailUrl,
            preferPrimaryPublicUrl = preferPrimaryPublicUrl,
            offlineItemId = offlineItemId,
            contentScale = contentScale,
            filterQuality = filterQuality,
        )
        .painter

@Composable
private fun rememberEntryImageState(
    serverMediaId: String?,
    thumbnailUrl: String?,
    fallbackThumbnailUrl: String?,
    secondaryFallbackThumbnailUrl: String?,
    preferPrimaryPublicUrl: Boolean,
    offlineItemId: String?,
    targetSizePx: Int,
    contentScale: ContentScale,
    filterQuality: FilterQuality,
): LoadedImageState {
    val models =
        remember(
            serverMediaId,
            thumbnailUrl,
            fallbackThumbnailUrl,
            secondaryFallbackThumbnailUrl,
            preferPrimaryPublicUrl,
            offlineItemId,
        ) {
            buildEntryImageModels(
                leadingPublicUrls =
                    if (preferPrimaryPublicUrl) listOf(thumbnailUrl) else emptyList(),
                serverMediaId = serverMediaId,
                fallbackPublicUrls =
                    if (preferPrimaryPublicUrl) {
                        listOf(fallbackThumbnailUrl, secondaryFallbackThumbnailUrl)
                    } else {
                        listOf(thumbnailUrl, fallbackThumbnailUrl, secondaryFallbackThumbnailUrl)
                    },
                offlineItemId = offlineItemId,
            )
        }
    return rememberFallbackImageState(
        models = models,
        targetSizePx = targetSizePx,
        contentScale = contentScale,
        filterQuality = filterQuality,
    )
}

@Composable
internal fun rememberHighResImagePainter(
    primaryKey: String?,
    fallbackKey: String? = null,
    secondaryFallbackKey: String? = null,
    offlineItemId: String? = null,
    contentScale: ContentScale = ContentScale.Crop,
    filterQuality: FilterQuality = FilterQuality.Medium,
): Painter? {
    val models =
        remember(primaryKey, fallbackKey, secondaryFallbackKey, offlineItemId) {
            buildPublicImageModels(
                urls = listOf(primaryKey, fallbackKey, secondaryFallbackKey),
                offlineItemId = offlineItemId,
            )
        }
    return rememberFallbackImageState(
            models = models,
            targetSizePx = TARGET_INLINE_IMAGE_PX,
            contentScale = contentScale,
            filterQuality = filterQuality,
        )
        .painter
}

@Composable
internal fun rememberFallbackImagePainter(
    models: List<RocheImageModel>,
    targetSizePx: Int = TARGET_THUMBNAIL_PX,
    contentScale: ContentScale = ContentScale.Crop,
    filterQuality: FilterQuality = FilterQuality.Medium,
): Painter? =
    rememberFallbackImageState(
            models = models,
            targetSizePx = targetSizePx,
            contentScale = contentScale,
            filterQuality = filterQuality,
        )
        .painter

private data class RetainedLoadedImage(
    val model: RocheImageModel,
    val painter: Painter,
)

@Composable
internal fun rememberFallbackImageState(
    models: List<RocheImageModel>,
    targetSizePx: Int = TARGET_THUMBNAIL_PX,
    contentScale: ContentScale = ContentScale.Crop,
    filterQuality: FilterQuality = FilterQuality.Medium,
): LoadedImageState {
    if (models.isEmpty()) return LoadedImageState()
    val engine = LocalRocheImageEngine.current ?: return LoadedImageState()
    var modelIndex by remember(models, engine) { mutableIntStateOf(0) }
    var retainedSuccess by remember(engine) { mutableStateOf<RetainedLoadedImage?>(null) }
    val currentModel = models[modelIndex.coerceIn(0, models.lastIndex)]
    val context = LocalPlatformContext.current
    val request =
        remember(context, currentModel, targetSizePx) {
            ImageRequest.Builder(context)
                .data(currentModel)
                .size(targetSizePx)
                .scale(Scale.FIT)
                .precision(Precision.INEXACT)
                .build()
        }
    val painter =
        rememberAsyncImagePainter(
            model = request,
            imageLoader = engine.imageLoader,
            contentScale = contentScale,
            filterQuality = filterQuality,
        )
    val state by painter.state.collectAsState()
    val matchedSuccess =
        (state as? AsyncImagePainter.State.Success)?.takeIf {
            it.result.request.data == currentModel
        }
    val matchedError =
        (state as? AsyncImagePainter.State.Error)?.result?.request?.data == currentModel
    LaunchedEffect(matchedSuccess, matchedError, modelIndex, currentModel, models) {
        if (matchedSuccess != null) {
            retainedSuccess = RetainedLoadedImage(currentModel, matchedSuccess.painter)
        } else if (retainedSuccess?.model !in models) {
            retainedSuccess = null
        }
        if (matchedError) {
            if (modelIndex < models.lastIndex) {
                modelIndex++
            } else {
                retainedSuccess = null
            }
        }
    }
    val allFailed = matchedError && modelIndex >= models.lastIndex
    return when {
        matchedSuccess != null ->
            LoadedImageState(
                painter = matchedSuccess.painter,
                skipFadeIn = matchedSuccess.result.dataSource == DataSource.MEMORY_CACHE,
            )
        retainedSuccess?.model in models ->
            LoadedImageState(painter = retainedSuccess?.painter, skipFadeIn = true)
        else -> LoadedImageState(isLoading = !allFailed)
    }
}

private const val IMAGE_FADE_IN_MS = 160
private val SMALL_FAVICON_SHAPE = RoundedCornerShape(4.dp)
private const val ARTICLE_SUN_ALPHA = 0.35f
private const val ARTICLE_SUN_RADIUS = 0.11f
private const val ARTICLE_SUN_CX = 0.32f
private const val ARTICLE_SUN_CY = 0.34f
private const val ARTICLE_MNT_X0 = 0.14f
private const val ARTICLE_MNT_X1 = 0.42f
private const val ARTICLE_MNT_X2 = 0.58f
private const val ARTICLE_MNT_X3 = 0.72f
private const val ARTICLE_MNT_X4 = 0.88f
private const val ARTICLE_MNT_BASE_Y = 0.76f
private const val ARTICLE_MNT_PEAK1_Y = 0.48f
private const val ARTICLE_MNT_VALLEY_Y = 0.64f
private const val ARTICLE_MNT_PEAK2_Y = 0.50f
private const val ARTICLE_MNT_ALPHA = 0.25f
