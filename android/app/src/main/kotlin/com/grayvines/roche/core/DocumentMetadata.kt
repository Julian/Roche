package com.grayvines.roche.core

import uniffi.roche_core.ExtractedDocumentMetadata as CoreExtractedDocumentMetadata
import uniffi.roche_core.ParsedPublicationDate as CoreParsedPublicationDate
import uniffi.roche_core_ffi.catalogNormalizeDoi
import uniffi.roche_core_ffi.catalogNormalizeIsbn
import uniffi.roche_core_ffi.docEncodeDoiUrlPath
import uniffi.roche_core_ffi.docExtractArxivIdFromText
import uniffi.roche_core_ffi.docExtractDoiFromText
import uniffi.roche_core_ffi.docExtractMetadataFromPlainText
import uniffi.roche_core_ffi.docExtractPdfMetadata
import uniffi.roche_core_ffi.docIsPlaceholderEntryTitle
import uniffi.roche_core_ffi.docParseCrossrefWorkJson
import uniffi.roche_core_ffi.docParsePublicationDate
import uniffi.roche_core_ffi.docSplitAuthorNames

internal data class ParsedPublicationDate(
    val publishedAt: String?,
    val releaseYear: Int?,
)

internal data class ExtractedDocumentMetadata(
    val title: String? = null,
    val authors: List<String> = emptyList(),
    val publishedAt: String? = null,
    val releaseYear: Int? = null,
    val summary: String? = null,
    val doi: String? = null,
    val arxivId: String? = null,
    val isbn: String? = null,
)

internal fun ExtractedDocumentMetadata.isEmpty(): Boolean =
    title == null &&
        authors.isEmpty() &&
        publishedAt == null &&
        releaseYear == null &&
        summary == null &&
        doi == null &&
        arxivId == null &&
        isbn == null

internal fun ExtractedDocumentMetadata.fillMissingFrom(
    fallback: ExtractedDocumentMetadata
): ExtractedDocumentMetadata {
    val nextPub = publishedAt ?: fallback.publishedAt
    val nextYear = releaseYear ?: fallback.releaseYear ?: extractYearPrefix(nextPub)
    return ExtractedDocumentMetadata(
        title = title ?: fallback.title,
        authors = authors.ifEmpty { fallback.authors },
        publishedAt = nextPub,
        releaseYear = nextYear,
        summary = summary ?: fallback.summary,
        doi = doi ?: fallback.doi,
        arxivId = arxivId ?: fallback.arxivId,
        isbn = isbn ?: fallback.isbn,
    )
}

internal fun normalizeDoi(raw: String): String? = catalogNormalizeDoi(raw)

internal fun normalizeIsbn(raw: String): String? = catalogNormalizeIsbn(raw)

internal fun encodeDoiUrlPath(doi: String): String? = docEncodeDoiUrlPath(doi)

internal fun extractDoiFromText(text: String): String? = docExtractDoiFromText(text)

internal fun extractArxivIdFromText(text: String): String? = docExtractArxivIdFromText(text)

internal fun isPlaceholderEntryTitle(title: String, url: String?): Boolean =
    docIsPlaceholderEntryTitle(title, url)

internal fun parsePdfDate(raw: String): ParsedPublicationDate? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val prefixed = if (trimmed.startsWith("D:", ignoreCase = true)) trimmed else "D:$trimmed"
    return parsePublicationDateStr(prefixed)
}

internal fun parsePublicationDateStr(raw: String): ParsedPublicationDate? =
    docParsePublicationDate(raw)?.toDomain()

internal fun parseCrossrefWorkJson(rawJson: String): ExtractedDocumentMetadata? =
    docParseCrossrefWorkJson(rawJson)?.toDomain()

internal fun splitAuthorNames(raw: String): List<String> = docSplitAuthorNames(raw)

internal fun extractMetadataFromPlainText(
    text: String,
    sourceUrl: String? = null,
): ExtractedDocumentMetadata = docExtractMetadataFromPlainText(text, sourceUrl).toDomain()

internal fun extractPdfMetadataFromBytes(
    bytes: ByteArray,
    sourceUrl: String? = null,
    page1PlainText: String? = null,
): ExtractedDocumentMetadata {
    if (bytes.isEmpty()) return ExtractedDocumentMetadata()
    val bounded =
        if (bytes.size > MAX_PDF_FFI_BYTES) {
            bytes.copyOf(MAX_PDF_FFI_BYTES)
        } else {
            bytes
        }
    return docExtractPdfMetadata(
            pdfBytes = bounded,
            sourceUrl = sourceUrl,
            page1PlainText = page1PlainText,
        )
        .toDomain()
}

internal fun normalizeWhitespace(raw: String): String = raw.trim().replace(MULTI_SPACE_REGEX, " ")

private fun CoreParsedPublicationDate.toDomain(): ParsedPublicationDate =
    ParsedPublicationDate(publishedAt = publishedAt, releaseYear = releaseYear)

private fun CoreExtractedDocumentMetadata.toDomain(): ExtractedDocumentMetadata =
    ExtractedDocumentMetadata(
        title = title,
        authors = authors,
        publishedAt = publishedAt,
        releaseYear = releaseYear,
        summary = summary,
        doi = doi,
        arxivId = arxivId,
        isbn = isbn,
    )

private const val MAX_PDF_FFI_BYTES = 25 * 1024 * 1024
private val MULTI_SPACE_REGEX = Regex("""\s+""")
