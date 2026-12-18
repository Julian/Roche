package com.grayvines.roche.reader

import com.grayvines.roche.core.normalizePlainText
import uniffi.roche_core.ArticleBlock as CoreArticleBlock
import uniffi.roche_core.ParsedArticleDocument as CoreParsedArticleDocument
import uniffi.roche_core_ffi.htmlApplyMarkBackgroundHex
import uniffi.roche_core_ffi.htmlParseArticleDocument
import uniffi.roche_core_ffi.htmlPrepareInlineForCompose
import uniffi.roche_core_ffi.htmlPreprocessSemanticFragment
import uniffi.roche_core_ffi.htmlResolveSafeAnchorHref
import uniffi.roche_core_ffi.htmlSanitize
import uniffi.roche_core_ffi.htmlStripInlineToPlainText

internal sealed interface ArticleBlock {
    data class Heading(
        val level: Int,
        val html: String,
        val plainText: String = "",
    ) : ArticleBlock

    data class CodeBlock(val code: String) : ArticleBlock

    data class Blockquote(val html: String, val attributionHtml: String? = null) : ArticleBlock

    data class ListBlock(
        val ordered: Boolean,
        val itemsHtml: List<String>,
        val startIndex: Int = 1,
    ) : ArticleBlock

    data object HorizontalRule : ArticleBlock

    data class Paragraph(val html: String) : ArticleBlock

    data class TableBlock(
        val headers: List<String>,
        val rows: List<List<String>>,
        val columnMaxChars: List<Int> = emptyList(),
    ) : ArticleBlock

    data class ImageBlock(
        val url: String,
        val alt: String? = null,
        val captionHtml: String? = null,
        val captionPlainText: String? = null,
        val width: Int? = null,
        val height: Int? = null,
        val linkUrl: String? = null,
        val isVideoEmbed: Boolean = false,
    ) : ArticleBlock
}

internal data class ParsedArticleDocument(
    val blocks: List<ArticleBlock>,
    val outlineHeadings: List<String>,
    val orderedHeadingBlockIndices: List<Int>,
    val anchorBlockIndices: Map<String, Int> = emptyMap(),
)

internal fun sanitizeRocheHtml(rawHtml: String, baseUrl: String): String =
    htmlSanitize(rawHtml = rawHtml, baseUrl = baseUrl.trim().takeIf { it.isNotEmpty() })

internal fun preprocessSemanticHtmlFragment(rawHtml: String, baseUrl: String? = null): String =
    htmlPreprocessSemanticFragment(
        rawHtml = rawHtml,
        baseUrl = baseUrl?.trim()?.takeIf { it.isNotEmpty() },
    )

internal fun extractInboxSnippet(rawSummary: String): String =
    if ('<' !in rawSummary && '&' !in rawSummary) {
        rawSummary.replace('\n', ' ').trim()
    } else {
        normalizePlainText(rawSummary)
    }

internal fun parseHtmlArticleDocument(
    rawHtml: String,
    baseUrl: String? = null,
    articleTitle: String? = null,
): ParsedArticleDocument =
    htmlParseArticleDocument(
            rawHtml = rawHtml,
            baseUrl = baseUrl?.trim()?.takeIf { it.isNotEmpty() },
            articleTitle = articleTitle,
        )
        .toAndroid()

internal fun parseHtmlArticleBlocks(
    rawHtml: String,
    baseUrl: String? = null,
    articleTitle: String? = null,
): List<ArticleBlock> =
    parseHtmlArticleDocument(
            rawHtml = rawHtml,
            baseUrl = baseUrl,
            articleTitle = articleTitle,
        )
        .blocks

internal fun prepareInlineHtmlForCompose(
    htmlFragment: String,
    baseUrl: String? = null,
    markBackgroundHex: String? = null,
): String =
    htmlPrepareInlineForCompose(
        htmlFragment = htmlFragment,
        baseUrl = baseUrl?.trim()?.takeIf { it.isNotEmpty() },
        markBackgroundHex = markBackgroundHex,
    )

internal fun applyMarkBackgroundHex(html: String, markBackgroundHex: String): String =
    htmlApplyMarkBackgroundHex(html = html, markBackgroundHex = markBackgroundHex)

internal fun resolveSafeAnchorHref(rawHref: String, baseUrl: String?): String? =
    htmlResolveSafeAnchorHref(
        rawHref = rawHref,
        baseUrl = baseUrl?.trim()?.takeIf { it.isNotEmpty() },
    )

internal fun stripInlineHtmlToPlainText(htmlFragment: String): String =
    htmlStripInlineToPlainText(htmlFragment = htmlFragment)

internal fun extractPlainTextHeadings(blocks: List<ArticleBlock>): List<String> =
    blocks
        .filterIsInstance<ArticleBlock.Heading>()
        .map(::resolveHeadingPlainText)
        .filter { it.isNotEmpty() }
        .distinct()

internal fun mapBlockHeadingIndices(blocks: List<ArticleBlock>): Map<Int, Int> {
    val seenTexts = HashSet<String>()
    val indices = HashMap<Int, Int>()
    var nextHeadingIndex = 0
    blocks.forEachIndexed { blockIndex, block ->
        if (block is ArticleBlock.Heading) {
            val plainText = resolveHeadingPlainText(block)
            if (plainText.isNotEmpty() && seenTexts.add(plainText)) {
                indices[blockIndex] = nextHeadingIndex
                nextHeadingIndex++
            }
        }
    }
    return indices
}

private fun resolveHeadingPlainText(heading: ArticleBlock.Heading): String =
    heading.plainText.ifBlank { stripInlineHtmlToPlainText(heading.html) }

private fun CoreParsedArticleDocument.toAndroid(): ParsedArticleDocument =
    ParsedArticleDocument(
        blocks = blocks.map { block -> block.toAndroid() },
        outlineHeadings = outlineHeadings,
        orderedHeadingBlockIndices = orderedHeadingBlockIndices.map { idx -> idx.toInt() },
        anchorBlockIndices = anchorBlockIndices.mapValues { (_, idx) -> idx.toInt() },
    )

private fun CoreArticleBlock.toAndroid(): ArticleBlock =
    when (this) {
        is CoreArticleBlock.Heading ->
            ArticleBlock.Heading(
                level = level.toInt(),
                html = html,
                plainText = plainText,
            )
        is CoreArticleBlock.CodeBlock -> ArticleBlock.CodeBlock(code = code)
        is CoreArticleBlock.Blockquote ->
            ArticleBlock.Blockquote(html = html, attributionHtml = attributionHtml)
        is CoreArticleBlock.ListBlock ->
            ArticleBlock.ListBlock(
                ordered = ordered,
                itemsHtml = itemsHtml,
                startIndex = startIndex,
            )
        CoreArticleBlock.HorizontalRule -> ArticleBlock.HorizontalRule
        is CoreArticleBlock.Paragraph -> ArticleBlock.Paragraph(html = html)
        is CoreArticleBlock.TableBlock ->
            ArticleBlock.TableBlock(
                headers = headers,
                rows = rows,
                columnMaxChars = columnMaxChars.map { count -> count.toInt() },
            )
        is CoreArticleBlock.ImageBlock ->
            ArticleBlock.ImageBlock(
                url = url,
                alt = alt,
                captionHtml = captionHtml,
                captionPlainText = captionPlainText,
                width = width?.toInt(),
                height = height?.toInt(),
                linkUrl = linkUrl,
                isVideoEmbed = isVideoEmbed,
            )
    }
