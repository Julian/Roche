@file:Suppress("MagicNumber")

package com.grayvines.roche.ui.reader

import android.content.ClipData
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.fromHtml
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.playback.smarttube.shouldCastVideoToSmartTube
import com.grayvines.roche.reader.ArticleBlock
import com.grayvines.roche.reader.applyMarkBackgroundHex
import com.grayvines.roche.reader.prepareInlineHtmlForCompose
import com.grayvines.roche.reader.resolveSafeAnchorHref
import com.grayvines.roche.reader.stripInlineHtmlToPlainText
import com.grayvines.roche.ui.components.LocalOnOpenVideo
import com.grayvines.roche.ui.components.LocalSmartTubeConnected
import com.grayvines.roche.ui.theme.LocalReaderFontScale
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal val LocalReaderAnchorNavigator = staticCompositionLocalOf<((String) -> Unit)?> { null }

internal fun readerMarkHighlightColor(isDark: Boolean): Color =
    if (isDark) Color(0xFF3D3424) else Color(0xFFE8D8B8)

private fun Color.toHexRgbString(): String {
    val r = (red * 255f).toInt().coerceIn(0, 255)
    val g = (green * 255f).toInt().coerceIn(0, 255)
    val b = (blue * 255f).toInt().coerceIn(0, 255)
    return "#%02X%02X%02X".format(Locale.US, r, g, b)
}

internal fun htmlToComposeAnnotatedString(
    html: String,
    linkStyles: TextLinkStyles,
    codeBackground: Color,
    baseUrl: String? = null,
    linkInteractionListener: LinkInteractionListener? = null,
    isPreNormalized: Boolean = false,
    markBackground: Color = Color.Unspecified,
    invertItalics: Boolean = false,
): AnnotatedString {
    val markHex = markBackground.takeIf { it != Color.Unspecified }?.toHexRgbString()
    val prepared =
        if (isPreNormalized) {
            if (markHex != null && html.contains("<mark", ignoreCase = true)) {
                applyMarkBackgroundHex(html, markHex)
            } else {
                html
            }
        } else {
            prepareInlineHtmlForCompose(
                htmlFragment = html,
                baseUrl = baseUrl,
                markBackgroundHex = markHex,
            )
        }
    val base =
        AnnotatedString.fromHtml(
            htmlString = prepared,
            linkStyles = linkStyles,
            linkInteractionListener = linkInteractionListener,
        )
    val needsCustomSpans =
        base.spanStyles.any {
            it.item.fontFamily == FontFamily.Monospace ||
                isSubOrSuperscript(it.item) ||
                invertItalics && it.item.fontStyle == FontStyle.Italic
        }
    return if (!needsCustomSpans) {
        base
    } else {
        applyRichInlineSpanStyles(base, codeBackground, invertItalics)
    }
}

private class AnnotatedStringRef(var value: AnnotatedString? = null)

internal fun extractAnchorTextForLink(
    annotated: AnnotatedString?,
    link: LinkAnnotation,
): String? {
    if (annotated == null || annotated.isEmpty()) return null
    val annotations = annotated.getLinkAnnotations(0, annotated.length)
    val range =
        annotations.firstOrNull { it.item === link }
            ?: annotations.firstOrNull { it.item == link }
            ?: return null
    val start = range.start.coerceIn(0, annotated.length)
    val end = range.end.coerceIn(0, annotated.length)
    if (start >= end) return null
    return annotated.substring(start, end).replace(LINK_WHITESPACE_REGEX, " ").trim().takeIf {
        it.isNotEmpty()
    }
}

private val LINK_WHITESPACE_REGEX = Regex("""\s+""")

@Composable
internal fun rememberRichHtmlText(
    html: String,
    linkStyles: TextLinkStyles,
    codeBackground: Color,
    baseUrl: String? = null,
    onOpenUrl: ((String) -> Unit)? = null,
    onLinkTap: ((TappedReaderLink) -> Unit)? = null,
    isPreNormalized: Boolean = true,
    invertItalics: Boolean = false,
): AnnotatedString {
    val markBackground = readerMarkHighlightColor(LocalRocheColors.current.isDark)
    val uriHandler = LocalUriHandler.current
    val currentAnchorNavigator by rememberUpdatedState(LocalReaderAnchorNavigator.current)
    val currentOnOpenUrl by rememberUpdatedState(onOpenUrl)
    val currentOnLinkTap by rememberUpdatedState(onLinkTap ?: LocalOnReaderLinkTap.current)
    val currentOnOpenVideo by rememberUpdatedState(LocalOnOpenVideo.current)
    val currentIsSmartTubeConnected by rememberUpdatedState(LocalSmartTubeConnected.current)
    val currentUriHandler by rememberUpdatedState(uriHandler)
    val renderedTextRef = remember(baseUrl) { AnnotatedStringRef() }
    val linkListener =
        remember(baseUrl, renderedTextRef) {
            LinkInteractionListener { link ->
                handleRichHtmlLinkClick(
                    link = link,
                    baseUrl = baseUrl,
                    isSmartTubeConnected = currentIsSmartTubeConnected,
                    onOpenVideo = currentOnOpenVideo,
                    onOpenUrl = currentOnOpenUrl,
                    onJumpToAnchor = currentAnchorNavigator,
                    fallbackOpenUri = { url -> currentUriHandler.openUri(url) },
                    onLinkTap = currentOnLinkTap,
                    anchorText = extractAnchorTextForLink(renderedTextRef.value, link),
                )
            }
        }
    return remember(
        html,
        linkStyles,
        codeBackground,
        markBackground,
        baseUrl,
        linkListener,
        isPreNormalized,
        invertItalics,
    ) {
        htmlToComposeAnnotatedString(
                html = html,
                linkStyles = linkStyles,
                codeBackground = codeBackground,
                baseUrl = baseUrl,
                linkInteractionListener = linkListener,
                isPreNormalized = isPreNormalized,
                markBackground = markBackground,
                invertItalics = invertItalics,
            )
            .also { renderedTextRef.value = it }
    }
}

internal fun handleRichHtmlLinkClick(
    link: LinkAnnotation,
    baseUrl: String?,
    isSmartTubeConnected: Boolean = false,
    onOpenVideo: ((SmartTubeVideoRequest) -> Unit)? = null,
    onOpenUrl: ((String) -> Unit)?,
    onJumpToAnchor: ((String) -> Unit)?,
    fallbackOpenUri: (String) -> Unit,
    onLinkTap: ((TappedReaderLink) -> Unit)? = null,
    anchorText: String? = null,
) {
    val rawUrl = (link as? LinkAnnotation.Url)?.url ?: return
    if (rawUrl.startsWith("#")) {
        val anchorId = rawUrl.removePrefix("#").trim()
        if (anchorId.isNotEmpty()) {
            onJumpToAnchor?.invoke(anchorId)
        }
        return
    }
    val safeUrl = resolveSafeAnchorHref(rawUrl, baseUrl) ?: return
    when {
        onLinkTap != null ->
            runCatchingIgnoring {
                onLinkTap(TappedReaderLink(url = safeUrl, anchorText = anchorText))
            }
        shouldCastVideoToSmartTube(isSmartTubeConnected, safeUrl) && onOpenVideo != null ->
            runCatchingIgnoring {
                onOpenVideo(SmartTubeVideoRequest(url = safeUrl, title = ""))
            }
        onOpenUrl != null -> runCatchingIgnoring { onOpenUrl(safeUrl) }
        else -> runCatchingIgnoring { fallbackOpenUri(safeUrl) }
    }
}

private fun isSubOrSuperscript(style: SpanStyle): Boolean =
    style.baselineShift == BaselineShift.Superscript ||
        style.baselineShift == BaselineShift.Subscript

internal fun applyRichInlineSpanStyles(
    base: AnnotatedString,
    codeBackground: Color,
    invertItalics: Boolean = false,
): AnnotatedString = buildAnnotatedString {
    append(base)
    for (span in base.spanStyles) {
        if (span.item.fontFamily == FontFamily.Monospace) {
            addStyle(
                SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    background = codeBackground,
                    fontSize = INLINE_CODE_FONT_EM.em,
                ),
                span.start,
                span.end,
            )
        }
        if (isSubOrSuperscript(span.item)) {
            addStyle(SpanStyle(fontSize = SUB_SUPER_FONT_EM.em), span.start, span.end)
        }
        if (invertItalics && span.item.fontStyle == FontStyle.Italic) {
            addStyle(SpanStyle(fontStyle = FontStyle.Normal), span.start, span.end)
        }
    }
}

internal fun computeTableColumnWidthsDp(block: ArticleBlock.TableBlock): List<Int> {
    val maxCharsByColumn =
        if (block.columnMaxChars.isNotEmpty()) {
            block.columnMaxChars
        } else {
            fallbackColumnMaxChars(block)
        }
    return maxCharsByColumn.map { maxChars ->
        (maxChars * TABLE_CHAR_WIDTH_DP + TABLE_CELL_PADDING_DP).coerceIn(
            MIN_TABLE_COL_WIDTH_DP,
            MAX_TABLE_COL_WIDTH_DP,
        )
    }
}

private fun fallbackColumnMaxChars(block: ArticleBlock.TableBlock): List<Int> {
    val columnCount =
        maxOf(
            block.headers.size,
            block.rows.maxOfOrNull { it.size } ?: 0,
        )
    if (columnCount == 0) return emptyList()
    return (0 until columnCount).map { colIndex ->
        val headerLen = plainCellLineLength(block.headers.getOrNull(colIndex))
        val maxRowLen = block.rows.maxOfOrNull { plainCellLineLength(it.getOrNull(colIndex)) } ?: 0
        maxOf(headerLen, maxRowLen)
    }
}

private fun plainCellLineLength(cellHtml: String?): Int {
    if (cellHtml.isNullOrBlank()) return 0
    return cellHtml.split("<br/>", "<br>", ignoreCase = true).maxOfOrNull { segment ->
        stripInlineHtmlToPlainText(segment).length
    } ?: 0
}

@Composable
internal fun rememberReaderLinkStyles(): TextLinkStyles {
    val accentBlue = LocalRocheColors.current.accentBlue
    return remember(accentBlue) {
        TextLinkStyles(
            style =
                SpanStyle(
                    color = accentBlue,
                    textDecoration = TextDecoration.Underline,
                )
        )
    }
}

@Composable
internal fun StructuredHtmlArticleContent(
    blocks: List<ArticleBlock>,
    baseUrl: String? = null,
    onOpenUrl: ((String) -> Unit)? = null,
    onLinkTap: ((TappedReaderLink) -> Unit)? = null,
    onZoomImage: ((ImageBitmap, ArticleBlock.ImageBlock) -> Unit)? = null,
) {
    val linkStyles = rememberReaderLinkStyles()
    val effectiveOnLinkTap = onLinkTap ?: LocalOnReaderLinkTap.current

    CompositionLocalProvider(LocalOnReaderLinkTap provides effectiveOnLinkTap) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            blocks.forEach { block ->
                RenderArticleBlock(
                    block = block,
                    linkStyles = linkStyles,
                    baseUrl = baseUrl,
                    onOpenUrl = onOpenUrl,
                    onZoomImage = onZoomImage,
                )
            }
        }
    }
}

@Composable
internal fun RenderArticleBlock(
    block: ArticleBlock,
    linkStyles: TextLinkStyles,
    baseUrl: String?,
    onOpenUrl: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
    onLinkTap: ((TappedReaderLink) -> Unit)? = null,
    onZoomImage: ((ImageBitmap, ArticleBlock.ImageBlock) -> Unit)? = null,
) {
    val effectiveOnLinkTap = onLinkTap ?: LocalOnReaderLinkTap.current
    CompositionLocalProvider(LocalOnReaderLinkTap provides effectiveOnLinkTap) {
        RenderArticleBlockBody(
            block = block,
            linkStyles = linkStyles,
            baseUrl = baseUrl,
            onOpenUrl = onOpenUrl,
            modifier = modifier,
            onZoomImage = onZoomImage,
        )
    }
}

@Composable
private fun RenderArticleBlockBody(
    block: ArticleBlock,
    linkStyles: TextLinkStyles,
    baseUrl: String?,
    onOpenUrl: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
    onZoomImage: ((ImageBitmap, ArticleBlock.ImageBlock) -> Unit)? = null,
) {
    when (block) {
        is ArticleBlock.Heading ->
            RenderHeadingBlock(
                block = block,
                linkStyles = linkStyles,
                modifier = modifier,
                baseUrl = baseUrl,
                onOpenUrl = onOpenUrl,
            )
        is ArticleBlock.CodeBlock -> RenderCodeBlock(code = block.code)
        is ArticleBlock.Blockquote ->
            RenderBlockquoteBlock(
                block = block,
                linkStyles = linkStyles,
                baseUrl = baseUrl,
                onOpenUrl = onOpenUrl,
            )
        is ArticleBlock.ListBlock ->
            RenderListBlock(
                block = block,
                linkStyles = linkStyles,
                baseUrl = baseUrl,
                onOpenUrl = onOpenUrl,
            )
        ArticleBlock.HorizontalRule ->
            HorizontalDivider(
                color = LocalRocheColors.current.border,
                thickness = 1.dp,
                modifier = Modifier.padding(vertical = 4.dp),
            )
        is ArticleBlock.Paragraph ->
            RenderParagraphBlock(
                html = block.html,
                linkStyles = linkStyles,
                baseUrl = baseUrl,
                onOpenUrl = onOpenUrl,
            )
        is ArticleBlock.TableBlock ->
            RenderTableBlock(
                block = block,
                linkStyles = linkStyles,
                baseUrl = baseUrl,
                onOpenUrl = onOpenUrl,
            )
        is ArticleBlock.ImageBlock ->
            RenderImageBlock(
                block = block,
                linkStyles = linkStyles,
                baseUrl = baseUrl,
                onOpenUrl = onOpenUrl,
                onZoomImage = onZoomImage,
            )
    }
}

@Composable
internal fun RenderHeadingBlock(
    block: ArticleBlock.Heading,
    linkStyles: TextLinkStyles,
    modifier: Modifier = Modifier,
    baseUrl: String? = null,
    onOpenUrl: ((String) -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    val scale = LocalReaderFontScale.current
    val headlineFamily = currentHeadlineFontFamily()
    val annotated =
        rememberRichHtmlText(
            html = block.html,
            linkStyles = linkStyles,
            codeBackground = colors.surfaceElevated,
            baseUrl = baseUrl,
            onOpenUrl = onOpenUrl,
        )
    val baseFontSize =
        when (block.level) {
            1 -> 20.5f
            2 -> 18.5f
            3 -> 17f
            else -> 16f
        }
    val baseLineHeight =
        when (block.level) {
            1 -> 27f
            2 -> 25f
            else -> 23f
        }
    Text(
        text = annotated,
        color = colors.textPrimary,
        fontFamily = headlineFamily,
        fontSize = (baseFontSize * scale).sp,
        lineHeight = (baseLineHeight * scale).sp,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier.padding(top = 4.dp).semantics { heading() },
    )
}

@Composable
internal fun RenderCodeBlock(code: String) {
    val colors = LocalRocheColors.current
    val clipboard = LocalClipboard.current
    val coroutineScope = rememberCoroutineScope()
    val scrollState = rememberScrollState()
    var copiedTick by remember(code) { mutableIntStateOf(0) }
    var isCopied by remember(code) { mutableStateOf(false) }

    LaunchedEffect(copiedTick) {
        if (copiedTick > 0) {
            isCopied = true
            delay(COPIED_BADGE_DURATION_MS)
            isCopied = false
        }
    }

    val shape = RocheShapes.Card
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .clip(shape)
                .background(colors.surface)
                .border(1.dp, colors.border, shape)
    ) {
        CodeBlockHeaderBar(
            isCopied = isCopied,
            onCopy = {
                coroutineScope.launch {
                    runSuspendCatching {
                        clipboard.setClipEntry(
                            ClipEntry(ClipData.newPlainText("Code snippet", code))
                        )
                    }
                        .onSuccess { copiedTick++ }
                }
            },
        )
        HorizontalDivider(color = colors.border, thickness = 0.5.dp)
        CodeBlockScrollBody(code = code, scrollState = scrollState)
    }
}

@Composable
private fun CodeBlockScrollBody(
    code: String,
    scrollState: ScrollState,
) {
    val colors = LocalRocheColors.current
    val scale = LocalReaderFontScale.current
    Box(
        modifier =
            Modifier.fillMaxWidth()
                .horizontalScrollEdgeFades(scrollState = scrollState, fadeColor = colors.surface)
    ) {
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .horizontalScroll(scrollState)
                    .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            Text(
                text = code,
                color = colors.textPrimary,
                fontFamily = FontFamily.Monospace,
                fontSize = (12.5f * scale).sp,
                lineHeight = (18.5f * scale).sp,
            )
        }
    }
}

@Composable
private fun CodeBlockHeaderBar(
    isCopied: Boolean,
    onCopy: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .background(colors.surfaceElevated)
                .padding(start = 12.dp, end = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "CODE",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            letterSpacing = 0.8.sp,
        )
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    .clip(RocheShapes.Small)
                    .clickable(onClick = onCopy)
                    .semantics {
                        role = Role.Button
                        contentDescription =
                            if (isCopied) "Code copied to clipboard" else "Copy code block"
                    }
                    .padding(horizontal = 8.dp)
                    .testTag("reader_code_copy_btn"),
        ) {
            Text(
                text = if (isCopied) "✓ Copied" else "Copy",
                color = if (isCopied) colors.accentVerdigris else colors.accentBlue,
                fontFamily = FontFamily.SansSerif,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
internal fun RenderBlockquoteBlock(
    block: ArticleBlock.Blockquote,
    linkStyles: TextLinkStyles,
    baseUrl: String? = null,
    onOpenUrl: ((String) -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    val scale = LocalReaderFontScale.current
    val annotated =
        rememberRichHtmlText(
            html = block.html,
            linkStyles = linkStyles,
            codeBackground = colors.surfaceElevated,
            baseUrl = baseUrl,
            onOpenUrl = onOpenUrl,
            invertItalics = true,
        )
    val attributionAnnotated =
        block.attributionHtml
            ?.takeIf { it.isNotBlank() }
            ?.let {
                rememberRichHtmlText(
                    html = it,
                    linkStyles = linkStyles,
                    codeBackground = colors.surfaceElevated,
                    baseUrl = baseUrl,
                    onOpenUrl = onOpenUrl,
                )
            }
    Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
        Box(
            modifier =
                Modifier.width(3.dp)
                    .fillMaxHeight()
                    .clip(RocheShapes.Pill)
                    .background(colors.accentVerdigris)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val proseFontFamily = currentHeadlineFontFamily()
            Text(
                text = annotated,
                color = colors.textSecondary,
                fontFamily = proseFontFamily,
                fontStyle = FontStyle.Italic,
                fontSize = (15.5f * scale).sp,
                lineHeight = (24.5f * scale).sp,
            )
            if (attributionAnnotated != null) {
                Text(
                    text = attributionAnnotated,
                    color = colors.textMuted,
                    fontFamily = proseFontFamily,
                    fontStyle = FontStyle.Normal,
                    fontSize = (13.5f * scale).sp,
                    lineHeight = (20f * scale).sp,
                )
            }
        }
    }
}

@Composable
internal fun RenderListBlock(
    block: ArticleBlock.ListBlock,
    linkStyles: TextLinkStyles,
    baseUrl: String? = null,
    onOpenUrl: ((String) -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    val scale = LocalReaderFontScale.current
    val proseFontFamily = currentHeadlineFontFamily()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        block.itemsHtml.forEachIndexed { index, itemHtml ->
            val marker = if (block.ordered) "${block.startIndex + index}." else "•"
            val annotated =
                rememberRichHtmlText(
                    html = itemHtml,
                    linkStyles = linkStyles,
                    codeBackground = colors.surfaceElevated,
                    baseUrl = baseUrl,
                    onOpenUrl = onOpenUrl,
                )
            Row(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = marker,
                    color = colors.accentVerdigris,
                    fontFamily = FontFamily.Monospace,
                    fontSize = (13.5f * scale).sp,
                    lineHeight = (25f * scale).sp,
                    softWrap = false,
                    modifier = Modifier.widthIn(min = (24f * scale).dp).padding(end = 6.dp),
                )
                Text(
                    text = annotated,
                    color = colors.textPrimary,
                    fontFamily = proseFontFamily,
                    fontSize = (16f * scale).sp,
                    lineHeight = (25f * scale).sp,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
internal fun RenderParagraphBlock(
    html: String,
    linkStyles: TextLinkStyles,
    baseUrl: String? = null,
    onOpenUrl: ((String) -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    val scale = LocalReaderFontScale.current
    val proseFontFamily = currentHeadlineFontFamily()
    val annotated =
        rememberRichHtmlText(
            html = html,
            linkStyles = linkStyles,
            codeBackground = colors.surfaceElevated,
            baseUrl = baseUrl,
            onOpenUrl = onOpenUrl,
        )
    Text(
        text = annotated,
        color = colors.textPrimary,
        fontFamily = proseFontFamily,
        fontSize = (16f * scale).sp,
        lineHeight = (26f * scale).sp,
    )
}

@Composable
internal fun RenderTableBlock(
    block: ArticleBlock.TableBlock,
    linkStyles: TextLinkStyles,
    baseUrl: String? = null,
    onOpenUrl: ((String) -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    val scale = LocalReaderFontScale.current
    val colWidths = remember(block) { computeTableColumnWidthsDp(block) }
    if (colWidths.isEmpty()) return
    val scrollState = rememberScrollState()
    var headerHeightPx by remember(block) { mutableIntStateOf(0) }

    Box(
        modifier =
            Modifier.fillMaxWidth()
                .clip(RocheShapes.Card)
                .background(colors.surface)
                .border(1.dp, colors.border, RocheShapes.Card)
                .horizontalScrollEdgeFades(
                    scrollState = scrollState,
                    fadeColor = colors.surface,
                    topBandHeightPx = if (block.headers.isNotEmpty()) headerHeightPx else 0,
                    topBandFadeColor = colors.surfaceElevated,
                )
    ) {
        Column(modifier = Modifier.horizontalScroll(scrollState)) {
            if (block.headers.isNotEmpty()) {
                RenderTableRow(
                    cells = block.headers,
                    colWidths = colWidths,
                    isHeader = true,
                    scale = scale,
                    linkStyles = linkStyles,
                    baseUrl = baseUrl,
                    onOpenUrl = onOpenUrl,
                    modifier = Modifier.onSizeChanged { headerHeightPx = it.height },
                )
                if (block.rows.isNotEmpty()) {
                    HorizontalDivider(color = colors.border, thickness = 1.dp)
                }
            }
            block.rows.forEachIndexed { index, row ->
                RenderTableRow(
                    cells = row,
                    colWidths = colWidths,
                    isHeader = false,
                    scale = scale,
                    linkStyles = linkStyles,
                    baseUrl = baseUrl,
                    onOpenUrl = onOpenUrl,
                )
                if (index < block.rows.lastIndex) {
                    HorizontalDivider(color = colors.border, thickness = 0.5.dp)
                }
            }
        }
    }
}

private fun Modifier.horizontalScrollEdgeFades(
    scrollState: ScrollState,
    fadeColor: Color,
    fadeWidthDp: Float = 24f,
    topBandHeightPx: Int = 0,
    topBandFadeColor: Color = fadeColor,
): Modifier = drawWithContent {
    drawContent()
    val widthPx = fadeWidthDp.dp.toPx().coerceAtMost(size.width / 2f)
    if (widthPx > 0f && (scrollState.canScrollBackward || scrollState.canScrollForward)) {
        val clampedTopBand = topBandHeightPx.toFloat().coerceIn(0f, size.height)
        if (clampedTopBand > 0f) {
            drawHorizontalEdgeFadeBand(
                canScrollBackward = scrollState.canScrollBackward,
                canScrollForward = scrollState.canScrollForward,
                fadeColor = topBandFadeColor,
                widthPx = widthPx,
                topY = 0f,
                bandHeight = clampedTopBand,
            )
        }
        val bodyHeight = (size.height - clampedTopBand).coerceAtLeast(0f)
        if (bodyHeight > 0f) {
            drawHorizontalEdgeFadeBand(
                canScrollBackward = scrollState.canScrollBackward,
                canScrollForward = scrollState.canScrollForward,
                fadeColor = fadeColor,
                widthPx = widthPx,
                topY = clampedTopBand,
                bandHeight = bodyHeight,
            )
        }
    }
}

private fun DrawScope.drawHorizontalEdgeFadeBand(
    canScrollBackward: Boolean,
    canScrollForward: Boolean,
    fadeColor: Color,
    widthPx: Float,
    topY: Float,
    bandHeight: Float,
) {
    val transparentFade = fadeColor.copy(alpha = 0f)
    if (canScrollBackward) {
        drawRect(
            brush =
                Brush.horizontalGradient(
                    colors = listOf(fadeColor, transparentFade),
                    startX = 0f,
                    endX = widthPx,
                ),
            topLeft = Offset(0f, topY),
            size = Size(widthPx, bandHeight),
        )
    }
    if (canScrollForward) {
        drawRect(
            brush =
                Brush.horizontalGradient(
                    colors = listOf(transparentFade, fadeColor),
                    startX = size.width - widthPx,
                    endX = size.width,
                ),
            topLeft = Offset(size.width - widthPx, topY),
            size = Size(widthPx, bandHeight),
        )
    }
}

@Composable
private fun RenderTableRow(
    cells: List<String>,
    colWidths: List<Int>,
    isHeader: Boolean,
    scale: Float,
    linkStyles: TextLinkStyles,
    baseUrl: String?,
    onOpenUrl: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val style = resolveTableRowStyle(isHeader, colors, currentHeadlineFontFamily())
    Row(
        modifier =
            modifier
                .background(style.background)
                .padding(horizontal = 10.dp, vertical = style.verticalPad),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        colWidths.forEachIndexed { colIndex, widthDp ->
            val cellHtml = cells.getOrNull(colIndex).orEmpty()
            val annotated =
                rememberRichHtmlText(
                    html = cellHtml,
                    linkStyles = linkStyles,
                    codeBackground = colors.surfaceElevated,
                    baseUrl = baseUrl,
                    onOpenUrl = onOpenUrl,
                )
            Text(
                text = annotated,
                color = style.textColor,
                fontFamily = style.fontFamily,
                fontWeight = style.fontWeight,
                fontSize = (13.5f * scale).sp,
                lineHeight = (20f * scale).sp,
                modifier =
                    Modifier.width(
                        (widthDp * scale).coerceAtMost(MAX_SCALED_TABLE_COL_WIDTH_DP).dp
                    ),
            )
        }
    }
}

private data class TableRowStyle(
    val background: Color,
    val verticalPad: androidx.compose.ui.unit.Dp,
    val textColor: Color,
    val fontFamily: FontFamily,
    val fontWeight: FontWeight,
)

private fun resolveTableRowStyle(
    isHeader: Boolean,
    colors: com.grayvines.roche.ui.theme.RocheColors,
    proseFontFamily: FontFamily,
): TableRowStyle =
    if (isHeader) {
        TableRowStyle(
            background = colors.surfaceElevated,
            verticalPad = 8.dp,
            textColor = colors.textPrimary,
            fontFamily = FontFamily.SansSerif,
            fontWeight = FontWeight.SemiBold,
        )
    } else {
        TableRowStyle(
            background = colors.surface,
            verticalPad = 7.dp,
            textColor = colors.textSecondary,
            fontFamily = proseFontFamily,
            fontWeight = FontWeight.Normal,
        )
    }

private const val INLINE_CODE_FONT_EM = 0.92f
private const val SUB_SUPER_FONT_EM = 0.75f
private const val TABLE_CHAR_WIDTH_DP = 7
private const val TABLE_CELL_PADDING_DP = 24
private const val MIN_TABLE_COL_WIDTH_DP = 72
private const val MAX_TABLE_COL_WIDTH_DP = 240
private const val MAX_SCALED_TABLE_COL_WIDTH_DP = 280f
private const val COPIED_BADGE_DURATION_MS = 2_000L
