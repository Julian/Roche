package com.grayvines.roche.ui.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.reader.ArticleBlock
import com.grayvines.roche.reader.ArticleBlockCache
import com.grayvines.roche.reader.stripInlineHtmlToPlainText
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.theme.LocalReaderFontScale
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

val LocalArticleBlockCache = staticCompositionLocalOf { ArticleBlockCache() }

internal data class ParsedArticleBlocksState(
    val blocks: List<ArticleBlock>,
    val isParsing: Boolean,
    val outlineHeadings: List<String> = emptyList(),
    val orderedHeadingBlockIndices: List<Int> = emptyList(),
    val anchorBlockIndices: Map<String, Int> = emptyMap(),
)

@Composable
internal fun rememberParsedArticleBlocks(
    htmlBody: String?,
    baseUrl: String?,
    articleTitle: String? = null,
): ParsedArticleBlocksState {
    val cache = LocalArticleBlockCache.current
    val cleanHtml = htmlBody?.takeIf { it.isNotBlank() }
    val initialState =
        remember(cache, cleanHtml, baseUrl, articleTitle) {
            resolveInitialParsedBlocks(
                cache = cache,
                cleanHtml = cleanHtml,
                baseUrl = baseUrl,
                articleTitle = articleTitle,
            )
        }
    val state by
        produceState(initialValue = initialState, cache, cleanHtml, baseUrl, articleTitle) {
            value = initialState
            if (initialState.isParsing && cleanHtml != null) {
                val parsed =
                    cache.getOrParse(
                        cleanHtml = cleanHtml,
                        baseUrl = baseUrl,
                        articleTitle = articleTitle,
                    )
                value =
                    ParsedArticleBlocksState(
                        blocks = parsed.blocks,
                        isParsing = false,
                        outlineHeadings = parsed.outlineHeadings,
                        orderedHeadingBlockIndices = parsed.orderedHeadingBlockIndices,
                        anchorBlockIndices = parsed.anchorBlockIndices,
                    )
            }
        }
    return state
}

private fun resolveInitialParsedBlocks(
    cache: ArticleBlockCache,
    cleanHtml: String?,
    baseUrl: String?,
    articleTitle: String?,
): ParsedArticleBlocksState {
    if (cleanHtml == null) return ParsedArticleBlocksState(emptyList(), isParsing = false)
    val cached = cache.lookupFast(cleanHtml, baseUrl, articleTitle)
    return if (cached != null) {
        ParsedArticleBlocksState(
            blocks = cached.blocks,
            isParsing = false,
            outlineHeadings = cached.outlineHeadings,
            orderedHeadingBlockIndices = cached.orderedHeadingBlockIndices,
            anchorBlockIndices = cached.anchorBlockIndices,
        )
    } else {
        ParsedArticleBlocksState(emptyList(), isParsing = true)
    }
}

internal fun splitPlainTextParagraphs(raw: String?): List<String> =
    raw?.takeIf { it.isNotBlank() }
        ?.replace("\r\n", "\n")
        ?.replace('\r', '\n')
        ?.split(BLANK_LINE_SPLIT_REGEX)
        ?.map { it.trim() }
        ?.filter { it.isNotBlank() }
        .orEmpty()

private val BLANK_LINE_SPLIT_REGEX = Regex("""\n[ \t]*\n+""")

internal fun resolveReaderAnchorBlockIndex(
    anchorId: String,
    parsedState: ParsedArticleBlocksState,
): Int? =
    parsedState.anchorBlockIndices[anchorId]
        ?: parsedState.anchorBlockIndices[anchorId.removePrefix("prose-")]

internal fun jumpToReaderAnchor(
    anchorId: String,
    parsedState: ParsedArticleBlocksState,
    sectionBlockOffset: Int,
    listState: LazyListState,
    coroutineScope: CoroutineScope,
) {
    val blockIdx = resolveReaderAnchorBlockIndex(anchorId, parsedState)
    if (blockIdx != null) {
        coroutineScope.launch { listState.animateScrollToItem(sectionBlockOffset + blockIdx) }
    }
}

internal fun resolveInlineImageCaption(block: ArticleBlock.ImageBlock): String? =
    block.captionPlainText ?: block.captionHtml?.let(::stripInlineHtmlToPlainText)

internal fun buildInlineImageLightboxTarget(
    bitmap: ImageBitmap,
    block: ArticleBlock.ImageBlock,
): ReaderLightboxTarget.InlineImage =
    ReaderLightboxTarget.InlineImage(
        bitmap = bitmap,
        alt = block.alt,
        captionText = resolveInlineImageCaption(block),
    )

@Composable
internal fun ReaderPlainParagraph(paragraph: String) {
    val colors = LocalRocheColors.current
    val scale = LocalReaderFontScale.current
    Text(
        text = remember(paragraph) { formatInlineMathAnnotated(paragraph) },
        color = colors.textPrimary,
        fontFamily = currentHeadlineFontFamily(),
        fontSize = (16f * scale).sp,
        lineHeight = (26f * scale).sp,
    )
}

internal fun LazyListScope.readerHtmlBlockItems(
    blocks: List<ArticleBlock>,
    keyPrefix: String,
    linkStyles: TextLinkStyles,
    baseUrl: String?,
    onOpenUrl: (String) -> Unit,
    onZoomImage: (ImageBitmap, ArticleBlock.ImageBlock) -> Unit,
    itemModifier: Modifier = Modifier,
    onLinkTap: ((TappedReaderLink) -> Unit)? = null,
) {
    itemsIndexed(items = blocks, key = { idx, _ -> "${keyPrefix}_$idx" }) { _, block ->
        Box(modifier = itemModifier) {
            SelectionContainer {
                RenderArticleBlock(
                    block = block,
                    linkStyles = linkStyles,
                    baseUrl = baseUrl,
                    onOpenUrl = onOpenUrl,
                    onLinkTap = onLinkTap,
                    onZoomImage = onZoomImage,
                )
            }
        }
    }
}

internal fun LazyListScope.readerPlainParagraphItems(
    paragraphs: List<String>,
    keyPrefix: String,
    itemModifier: Modifier = Modifier,
) {
    itemsIndexed(items = paragraphs, key = { idx, _ -> "${keyPrefix}_$idx" }) { _, paragraph ->
        Box(modifier = itemModifier) { SelectionContainer { ReaderPlainParagraph(paragraph) } }
    }
}

internal suspend fun awaitReaderViewportDwell(
    listState: LazyListState,
    dwellMs: Long = READER_SHORT_ARTICLE_DWELL_MS,
): Boolean {
    withFrameNanos {}
    delay(dwellMs)
    return listState.layoutInfo.totalItemsCount > 0 &&
        !listState.canScrollForward &&
        !listState.canScrollBackward
}

@Composable
internal fun ReaderEndCardShell(
    headingText: String,
    isFinished: Boolean,
    modifier: Modifier = Modifier,
    bottomPadding: Dp = 20.dp,
    content: @Composable () -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(modifier = modifier.fillMaxWidth().padding(top = 12.dp, bottom = bottomPadding)) {
        HorizontalDivider(color = colors.border, thickness = 1.dp)
        Spacer(modifier = Modifier.height(16.dp))
        RocheSurfaceCard {
            Column(
                modifier = Modifier.fillMaxWidth().padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = headingText,
                    color = if (isFinished) colors.accentVerdigris else colors.textSecondary,
                    fontSize = 13.sp,
                    fontWeight = if (isFinished) FontWeight.Medium else FontWeight.Normal,
                )
                content()
            }
        }
    }
}

internal const val READER_SHORT_ARTICLE_DWELL_MS = 4_000L
internal const val READER_AUTO_FINISH_SCROLL_THRESHOLD = 0.98
