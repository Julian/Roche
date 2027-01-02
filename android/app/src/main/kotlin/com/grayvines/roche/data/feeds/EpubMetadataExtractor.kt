package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.ExtractedDocumentMetadata
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.writeBytesAtomicallyToFile
import com.grayvines.roche.data.remote.looksLikeMarkupPayload
import com.grayvines.roche.media.MediaStorageLayout
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.roche_core.EpubException
import uniffi.roche_core.EpubResource
import uniffi.roche_core_ffi.FfiEpubDocument

internal const val EPUB_COVER_IMAGE_FILE_KEY = "epub_cover"
private const val MAX_EPUB_COVER_BYTES = 10 * 1024 * 1024
private const val HASH_MULTIPLIER = 31

internal data class ExtractedEpubMetadata(
    val metadata: ExtractedDocumentMetadata = ExtractedDocumentMetadata(),
    val coverBytes: ByteArray? = null,
    val coverMimeType: String? = null,
) {
    val title: String?
        get() = metadata.title

    val creators: List<String>
        get() = metadata.authors

    val summary: String?
        get() = metadata.summary

    val publishedAt: String?
        get() = metadata.publishedAt

    val releaseYear: Int?
        get() = metadata.releaseYear

    val isbn: String?
        get() = metadata.isbn

    val doi: String?
        get() = metadata.doi

    val arxivId: String?
        get() = metadata.arxivId

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ExtractedEpubMetadata) return false
        return metadata == other.metadata &&
            coverBytes.contentEquals(other.coverBytes) &&
            coverMimeType == other.coverMimeType
    }

    override fun hashCode(): Int {
        var result = metadata.hashCode()
        result = HASH_MULTIPLIER * result + (coverBytes?.contentHashCode() ?: 0)
        result = HASH_MULTIPLIER * result + coverMimeType.hashCode()
        return result
    }
}

internal suspend fun extractEpubMetadataResultOnDevice(
    epubFile: File
): Result<ExtractedEpubMetadata> =
    withContext(Dispatchers.IO) {
        if (!epubFile.isFile) {
            Result.failure(IllegalArgumentException("EPUB file not found"))
        } else {
            runSuspendCatching {
                    FfiEpubDocument.openFile(epubFile.absolutePath).use { doc ->
                        buildExtractedEpubMetadata(doc)
                    }
                }
                .fold(
                    onSuccess = { Result.success(it) },
                    onFailure = { err -> Result.failure(normalizeEpubOpenError(err)) },
                )
        }
    }

internal suspend fun extractEpubMetadataOnDevice(epubFile: File): ExtractedEpubMetadata =
    extractEpubMetadataResultOnDevice(epubFile).getOrDefault(ExtractedEpubMetadata())

internal fun persistExtractedEpubCover(
    layout: MediaStorageLayout,
    itemId: String,
    coverBytes: ByteArray,
): File? {
    if (!isValidCoverBytes(coverBytes)) return null
    val targetFile =
        layout.itemImageFile(itemId, EPUB_COVER_IMAGE_FILE_KEY, createParent = true) ?: return null
    return targetFile.takeIf { writeBytesAtomicallyToFile(coverBytes, it) }
}

private fun buildExtractedEpubMetadata(doc: FfiEpubDocument): ExtractedEpubMetadata {
    val docMeta = doc.documentMetadata()
    val cover = runCatching { doc.extractCover() }.getOrNull()?.takeIf(::isValidEpubCoverResource)
    val metadata =
        ExtractedDocumentMetadata(
            title = docMeta.title?.trim()?.takeIf { it.isNotEmpty() },
            authors = docMeta.authors.map(String::trim).filter(String::isNotEmpty),
            publishedAt = docMeta.publishedAt,
            releaseYear = docMeta.releaseYear,
            summary = docMeta.summary?.trim()?.takeIf { it.isNotEmpty() },
            doi = docMeta.doi?.trim()?.takeIf { it.isNotEmpty() },
            arxivId = docMeta.arxivId?.trim()?.takeIf { it.isNotEmpty() },
            isbn = docMeta.isbn?.trim()?.takeIf { it.isNotEmpty() },
        )
    return ExtractedEpubMetadata(
        metadata = metadata,
        coverBytes = cover?.bytes,
        coverMimeType = cover?.mediaType?.trim()?.takeIf { it.isNotEmpty() },
    )
}

private fun isValidEpubCoverResource(resource: EpubResource): Boolean =
    isValidCoverBytes(resource.bytes)

private fun isValidCoverBytes(bytes: ByteArray): Boolean =
    bytes.size in 1..MAX_EPUB_COVER_BYTES && !looksLikeMarkupPayload(bytes)

private fun normalizeEpubOpenError(err: Throwable): Throwable =
    when (err) {
        is EpubException.EncryptedDrm ->
            IllegalArgumentException("DRM-protected EPUB files are not supported", err)
        is EpubException.TooLarge ->
            IllegalArgumentException("EPUB file exceeds maximum allowed size", err)
        is EpubException.ExternalDtdBlocked ->
            IllegalArgumentException("EPUB contains blocked external XML references", err)
        is EpubException -> IllegalArgumentException("Invalid or unsupported EPUB file", err)
        else -> err
    }
