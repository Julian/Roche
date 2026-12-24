package com.grayvines.roche.data.remote

import com.grayvines.roche.core.hasPdfMagicHeader
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class HtmlHeadPrefix(
    val html: String,
    val finalUrl: String,
)

internal fun isAllowedHtmlHeadContentType(rawHeader: String?): Boolean {
    val essence = rawHeader?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
    return essence.isEmpty() || essence == MIME_TEXT_HTML || essence == MIME_XHTML
}

internal fun looksLikeBinaryDecodedHtml(text: String): Boolean {
    if (text.isBlank()) return true
    if (text.indexOf('\u0000') >= 0) return true
    val prefix = text.take(PDF_MAGIC_SCAN_HEAD).toByteArray(Charsets.ISO_8859_1)
    return hasPdfMagicHeader(prefix, maxLeadingOffset = PDF_MAGIC_MAX_LEADING_OFFSET)
}

internal fun looksLikeBinaryPrefix(bytes: ByteArray, length: Int = bytes.size): Boolean {
    val limit = minOf(length, bytes.size).coerceAtLeast(0)
    if (limit == 0) return false
    val head = if (limit == bytes.size) bytes else bytes.copyOfRange(0, limit)
    return hasKnownBinaryMagic(head) || hasNonUtf16NullByte(head)
}

internal suspend fun drainHtmlHeadPrefix(
    stream: InputStream,
    maxBytes: Int,
    stopAtHeadEnd: Boolean,
    rejectBinaryPrefix: Boolean,
): ByteArray? {
    if (maxBytes <= 0) return ByteArray(0)
    val chunkSize = minOf(maxBytes, READ_BUFFER_CHARS)
    val out = ExposedHeadPrefixBuffer(minOf(maxBytes, INITIAL_HEAD_BUFFER_BYTES))
    val buf = ByteArray(chunkSize)
    val scanner = if (stopAtHeadEnd) HtmlHeadEndScanner() else null
    var abortedBinary = false
    var finished = false
    stream.use { input ->
        while (!finished && out.size() < maxBytes) {
            currentCoroutineContext().ensureActive()
            val prevLen = out.size()
            val read = input.read(buf, 0, minOf(buf.size, maxBytes - prevLen))
            if (read == -1) {
                finished = true
            } else {
                out.write(buf, 0, read)
                abortedBinary =
                    shouldAbortHtmlHeadRead(out, prevLen, stopAtHeadEnd, rejectBinaryPrefix)
                val foundEnd =
                    !abortedBinary &&
                        scanner != null &&
                        scanner.advance(out.backingArray(), out.size()) >= 0
                finished = abortedBinary || foundEnd
            }
        }
    }
    return if (abortedBinary) null else out.toByteArray()
}

private fun shouldAbortHtmlHeadRead(
    out: ExposedHeadPrefixBuffer,
    prevLen: Int,
    stopAtHeadEnd: Boolean,
    rejectBinaryPrefix: Boolean,
): Boolean {
    val size = out.size()
    val backing = out.backingArray()
    val isPdf =
        stopAtHeadEnd &&
            prevLen < PDF_MAGIC_SCAN_HEAD &&
            size >= PDF_MAGIC_MIN_BYTES &&
            hasPdfMagicHeader(
                backing.copyOfRange(0, minOf(size, PDF_MAGIC_SCAN_HEAD)),
                maxLeadingOffset = PDF_MAGIC_MAX_LEADING_OFFSET,
            )
    val isBinary =
        rejectBinaryPrefix &&
            prevLen < BINARY_SNIFF_EARLY_LIMIT &&
            looksLikeBinaryPrefix(backing, size)
    return isPdf || isBinary
}

private class ExposedHeadPrefixBuffer(initialCapacity: Int) :
    ByteArrayOutputStream(initialCapacity) {
    fun backingArray(): ByteArray = buf
}

private fun hasKnownBinaryMagic(bytes: ByteArray): Boolean =
    hasPdfMagicHeader(bytes, maxLeadingOffset = PDF_MAGIC_MAX_LEADING_OFFSET) ||
        hasImageOrArchiveMagic(bytes) ||
        hasMediaOrExecutableMagic(bytes)

private fun hasImageOrArchiveMagic(bytes: ByteArray): Boolean =
    startsWithMagic(bytes, PNG_MAGIC) ||
        startsWithMagic(bytes, JPEG_MAGIC) ||
        startsWithMagic(bytes, GIF87_MAGIC) ||
        startsWithMagic(bytes, GIF89_MAGIC) ||
        isRiffMediaMagic(bytes) ||
        startsWithMagic(bytes, ZIP_LOCAL_MAGIC) ||
        startsWithMagic(bytes, ZIP_EMPTY_MAGIC) ||
        startsWithMagic(bytes, ZIP_SPANNED_MAGIC) ||
        startsWithMagic(bytes, GZIP_MAGIC) ||
        isBzip2Magic(bytes) ||
        startsWithMagic(bytes, XZ_MAGIC) ||
        startsWithMagic(bytes, ZSTD_MAGIC) ||
        startsWithMagic(bytes, SEVEN_Z_MAGIC)

private fun hasMediaOrExecutableMagic(bytes: ByteArray): Boolean =
    startsWithMagic(bytes, OGG_MAGIC) ||
        startsWithMagic(bytes, FLAC_MAGIC) ||
        isId3Magic(bytes) ||
        isMp4FtypMagic(bytes) ||
        startsWithMagic(bytes, MATROSKA_MAGIC) ||
        startsWithMagic(bytes, ELF_MAGIC) ||
        startsWithMagic(bytes, WASM_MAGIC)

private fun hasNonUtf16NullByte(bytes: ByteArray): Boolean {
    if (isLikelyUtf16Text(bytes)) return false
    val scanLen = minOf(bytes.size, BINARY_NULL_SCAN_BYTES)
    for (i in 0 until scanLen) {
        if (bytes[i] == NUL_BYTE) return true
    }
    return false
}

private fun isLikelyUtf16Text(bytes: ByteArray): Boolean {
    if (startsWithMagic(bytes, UTF32_LE_BOM) || startsWithMagic(bytes, UTF32_BE_BOM)) {
        return false
    }
    val hasBom =
        startsWithMagic(bytes, UTF16_LE_BOM_BYTES) || startsWithMagic(bytes, UTF16_BE_BOM_BYTES)
    return hasBom || hasAlternatingUtf16LeNuls(bytes) || hasAlternatingUtf16BeNuls(bytes)
}

private fun hasAlternatingUtf16LeNuls(bytes: ByteArray): Boolean =
    bytes.size >= UTF16_PAIR_BYTES &&
        bytes[0] != NUL_BYTE &&
        bytes[1] == NUL_BYTE &&
        bytes[INDEX_TWO] != NUL_BYTE &&
        bytes[INDEX_THREE] == NUL_BYTE

private fun hasAlternatingUtf16BeNuls(bytes: ByteArray): Boolean =
    bytes.size >= UTF16_PAIR_BYTES &&
        bytes[0] == NUL_BYTE &&
        bytes[1] != NUL_BYTE &&
        bytes[INDEX_TWO] == NUL_BYTE &&
        bytes[INDEX_THREE] != NUL_BYTE

private fun isRiffMediaMagic(bytes: ByteArray): Boolean =
    bytes.size >= RIFF_MIN_BYTES &&
        startsWithMagic(bytes, RIFF_MAGIC) &&
        (matchesAt(bytes, RIFF_FORMAT_OFFSET, RIFF_WEBP) ||
            matchesAt(bytes, RIFF_FORMAT_OFFSET, RIFF_WAVE) ||
            matchesAt(bytes, RIFF_FORMAT_OFFSET, RIFF_AVI))

private fun isBzip2Magic(bytes: ByteArray): Boolean =
    bytes.size >= BZIP2_MIN_BYTES &&
        startsWithMagic(bytes, BZIP2_PREFIX) &&
        bytes[INDEX_THREE] in ASCII_DIGIT_ONE..ASCII_DIGIT_NINE &&
        matchesAt(bytes, BZIP2_PI_OFFSET, BZIP2_PI_MAGIC)

private fun isId3Magic(bytes: ByteArray): Boolean =
    bytes.size >= ID3_MIN_BYTES &&
        startsWithMagic(bytes, ID3_PREFIX) &&
        bytes[INDEX_THREE] in ID3_MIN_VERSION..ID3_MAX_VERSION &&
        bytes[BZIP2_PI_OFFSET] == NUL_BYTE

private fun isMp4FtypMagic(bytes: ByteArray): Boolean =
    bytes.size >= MP4_MIN_BYTES && matchesAt(bytes, MP4_FTYP_OFFSET, MP4_FTYP_MAGIC)

private fun startsWithMagic(bytes: ByteArray, magic: ByteArray): Boolean =
    bytes.size >= magic.size && matchesAt(bytes, 0, magic)

internal fun matchesAt(bytes: ByteArray, offset: Int, pattern: ByteArray): Boolean {
    if (offset < 0 || bytes.size < offset + pattern.size) return false
    for (i in pattern.indices) {
        if (bytes[offset + i] != pattern[i]) return false
    }
    return true
}

/**
 * Incremental HTML `</head>` scanner skipping HTML comments (`<!-- ... -->`), raw-text elements
 * (`<script>`, `<style>`, `<title>`), and quoted `<meta>` attributes across chunk boundaries.
 */
internal class HtmlHeadEndScanner {
    private var cursor: Int = 0
    private var mode: ScanMode = ScanMode.TOP_LEVEL
    private var rawCloseTag: ByteArray? = null

    fun advance(buf: ByteArray, length: Int = buf.size): Int {
        var result = NO_HEAD_END
        while (result == NO_HEAD_END) {
            val step =
                when (mode) {
                    ScanMode.TOP_LEVEL -> advanceTopLevel(buf, length)
                    ScanMode.IN_COMMENT -> advanceInComment(buf, length)
                    ScanMode.IN_RAW_TEXT -> advanceInRawText(buf, length)
                }
            if (step == STEP_NEED_MORE) break
            if (step >= 0) result = step
        }
        return result
    }

    private fun advanceInComment(buf: ByteArray, length: Int): Int {
        val found = findSubsequence(buf, cursor, length, COMMENT_CLOSE)
        return if (found >= 0) {
            cursor = found + COMMENT_CLOSE.size
            mode = ScanMode.TOP_LEVEL
            STEP_CONTINUE
        } else {
            cursor = maxOf(cursor, (length - COMMENT_TAIL_KEEP).coerceAtLeast(0))
            STEP_NEED_MORE
        }
    }

    private fun advanceInRawText(buf: ByteArray, length: Int): Int {
        val closeTag = rawCloseTag ?: return STEP_NEED_MORE
        val lt = indexOfByte(buf, cursor, length, BYTE_LT)
        if (lt < 0) {
            cursor = length
            return STEP_NEED_MORE
        }
        val available = length - lt
        if (available <= closeTag.size) {
            return if (matchesAsciiIgnoreCasePrefix(buf, lt, available, closeTag)) {
                cursor = lt
                STEP_NEED_MORE
            } else {
                cursor = lt + 1
                STEP_CONTINUE
            }
        }
        return resolveRawTextCloseTag(buf, lt, length, closeTag)
    }

    private fun resolveRawTextCloseTag(
        buf: ByteArray,
        lt: Int,
        length: Int,
        closeTag: ByteArray,
    ): Int {
        val tagMatches =
            matchesAsciiIgnoreCase(buf, lt, closeTag) && isTagNameBoundary(buf[lt + closeTag.size])
        if (!tagMatches) {
            cursor = lt + 1
            return STEP_CONTINUE
        }
        val gt = indexOfByte(buf, lt + closeTag.size, length, BYTE_GT)
        return if (gt < 0) {
            cursor = lt
            STEP_NEED_MORE
        } else {
            cursor = gt + 1
            rawCloseTag = null
            mode = ScanMode.TOP_LEVEL
            STEP_CONTINUE
        }
    }

    private fun advanceTopLevel(buf: ByteArray, length: Int): Int {
        val lt = indexOfByte(buf, cursor, length, BYTE_LT)
        if (lt < 0) {
            cursor = length
            return STEP_NEED_MORE
        }
        val commentStep = tryMatchCommentOpen(buf, lt, length)
        if (commentStep != STEP_NO_MATCH) return commentStep
        val headCloseStep = tryMatchHeadClose(buf, lt, length)
        if (headCloseStep != STEP_NO_MATCH) return headCloseStep
        val rawStep = tryMatchRawTextOpen(buf, lt, length)
        if (rawStep != STEP_NO_MATCH) return rawStep
        val metaStep = tryMatchMetaOpen(buf, lt, length)
        if (metaStep != STEP_NO_MATCH) return metaStep
        cursor = lt + 1
        return STEP_CONTINUE
    }

    private fun tryMatchCommentOpen(buf: ByteArray, lt: Int, length: Int): Int {
        val available = length - lt
        return when {
            available < COMMENT_OPEN.size &&
                matchesExactPrefix(buf, lt, available, COMMENT_OPEN) -> {
                cursor = lt
                STEP_NEED_MORE
            }
            available >= COMMENT_OPEN.size && matchesAt(buf, lt, COMMENT_OPEN) -> {
                cursor = lt + COMMENT_OPEN.size
                mode = ScanMode.IN_COMMENT
                STEP_CONTINUE
            }
            else -> {
                STEP_NO_MATCH
            }
        }
    }

    private fun tryMatchHeadClose(buf: ByteArray, lt: Int, length: Int): Int {
        val available = length - lt
        if (available <= HEAD_CLOSE.size) {
            return if (matchesAsciiIgnoreCasePrefix(buf, lt, available, HEAD_CLOSE)) {
                cursor = lt
                STEP_NEED_MORE
            } else {
                STEP_NO_MATCH
            }
        }
        if (!matchesAsciiIgnoreCase(buf, lt, HEAD_CLOSE)) return STEP_NO_MATCH
        var scan = lt + HEAD_CLOSE.size
        while (scan < length && isAsciiWhitespace(buf[scan])) {
            scan += 1
        }
        return when {
            scan == length -> {
                cursor = lt
                STEP_NEED_MORE
            }
            buf[scan] == BYTE_GT -> {
                scan + 1
            }
            else -> {
                STEP_NO_MATCH
            }
        }
    }

    private fun tryMatchRawTextOpen(buf: ByteArray, lt: Int, length: Int): Int {
        val available = length - lt
        for ((openTag, closeTag) in RAW_TEXT_TAGS) {
            val step = matchSingleRawTextTag(buf, lt, length, available, openTag, closeTag)
            if (step != STEP_NO_MATCH) return step
        }
        return STEP_NO_MATCH
    }

    private fun matchSingleRawTextTag(
        buf: ByteArray,
        lt: Int,
        length: Int,
        available: Int,
        openTag: ByteArray,
        closeTag: ByteArray,
    ): Int {
        if (available <= openTag.size) {
            return if (matchesAsciiIgnoreCasePrefix(buf, lt, available, openTag)) {
                cursor = lt
                STEP_NEED_MORE
            } else {
                STEP_NO_MATCH
            }
        }
        if (
            !matchesAsciiIgnoreCase(buf, lt, openTag) || !isTagNameBoundary(buf[lt + openTag.size])
        ) {
            return STEP_NO_MATCH
        }
        val tagEnd = findOpenTagEnd(buf, lt + openTag.size, length)
        return if (tagEnd < 0) {
            cursor = lt
            STEP_NEED_MORE
        } else {
            cursor = tagEnd
            rawCloseTag = closeTag
            mode = ScanMode.IN_RAW_TEXT
            STEP_CONTINUE
        }
    }

    private fun tryMatchMetaOpen(buf: ByteArray, lt: Int, length: Int): Int {
        val available = length - lt
        if (available <= META_OPEN.size) {
            return if (matchesAsciiIgnoreCasePrefix(buf, lt, available, META_OPEN)) {
                cursor = lt
                STEP_NEED_MORE
            } else {
                STEP_NO_MATCH
            }
        }
        if (
            !matchesAsciiIgnoreCase(buf, lt, META_OPEN) ||
                !isTagNameBoundary(buf[lt + META_OPEN.size])
        ) {
            return STEP_NO_MATCH
        }
        val tagEnd = findOpenTagEnd(buf, lt + META_OPEN.size, length)
        return if (tagEnd < 0) {
            cursor = lt
            STEP_NEED_MORE
        } else {
            cursor = tagEnd
            STEP_CONTINUE
        }
    }

    private enum class ScanMode {
        TOP_LEVEL,
        IN_COMMENT,
        IN_RAW_TEXT,
    }
}

internal fun findOpenTagEnd(buf: ByteArray, start: Int, length: Int): Int {
    var pos = start
    var quote = NO_QUOTE
    while (pos < length) {
        val b = buf[pos]
        if (quote != NO_QUOTE) {
            if (b == quote) quote = NO_QUOTE
        } else if (b == BYTE_GT) {
            return pos + 1
        } else if (b == BYTE_DQUOTE || b == BYTE_SQUOTE) {
            quote = b
        }
        pos += 1
    }
    return NO_HEAD_END
}

internal fun indexOfByte(buf: ByteArray, start: Int, length: Int, target: Byte): Int {
    for (i in start until length) {
        if (buf[i] == target) return i
    }
    return NO_HEAD_END
}

internal fun findSubsequence(buf: ByteArray, start: Int, length: Int, needle: ByteArray): Int {
    val maxStart = length - needle.size
    for (i in start..maxStart) {
        if (matchesAt(buf, i, needle)) return i
    }
    return NO_HEAD_END
}

internal fun matchesExactPrefix(
    buf: ByteArray,
    offset: Int,
    len: Int,
    pattern: ByteArray,
): Boolean {
    for (i in 0 until len) {
        if (buf[offset + i] != pattern[i]) return false
    }
    return true
}

internal fun matchesAsciiIgnoreCase(buf: ByteArray, offset: Int, lowerPattern: ByteArray): Boolean =
    matchesAsciiIgnoreCasePrefix(buf, offset, lowerPattern.size, lowerPattern)

internal fun matchesAsciiIgnoreCasePrefix(
    buf: ByteArray,
    offset: Int,
    len: Int,
    lowerPattern: ByteArray,
): Boolean {
    for (i in 0 until len) {
        if (toAsciiLower(buf[offset + i]) != lowerPattern[i]) return false
    }
    return true
}

private fun toAsciiLower(b: Byte): Byte {
    val value = b.toInt()
    return if (value in ASCII_UPPER_A..ASCII_UPPER_Z) (value + ASCII_CASE_DELTA).toByte() else b
}

internal fun isAsciiWhitespace(b: Byte): Boolean =
    b == BYTE_SPACE || b == BYTE_TAB || b == BYTE_LF || b == BYTE_CR || b == BYTE_FF

internal fun isTagNameBoundary(b: Byte): Boolean =
    b == BYTE_GT || b == BYTE_SLASH || isAsciiWhitespace(b)

private const val MIME_TEXT_HTML = "text/html"
private const val MIME_XHTML = "application/xhtml+xml"
private const val INITIAL_HEAD_BUFFER_BYTES = 16 * 1024
private const val PDF_MAGIC_MIN_BYTES = 5
private const val PDF_MAGIC_SCAN_HEAD = 1024
private const val PDF_MAGIC_MAX_LEADING_OFFSET = 1024
private const val BINARY_SNIFF_EARLY_LIMIT = 12
private const val BINARY_NULL_SCAN_BYTES = 4_096
private const val NUL_BYTE: Byte = 0
private const val UTF16_PAIR_BYTES = 4
private const val INDEX_TWO = 2
private const val INDEX_THREE = 3
private const val RIFF_MIN_BYTES = 12
private const val RIFF_FORMAT_OFFSET = 8
private const val BZIP2_MIN_BYTES = 10
private const val BZIP2_PI_OFFSET = 4
private const val ID3_MIN_BYTES = 5
private const val ID3_MIN_VERSION: Byte = 2
private const val ID3_MAX_VERSION: Byte = 4
private const val MP4_MIN_BYTES = 8
private const val MP4_FTYP_OFFSET = 4
private const val ASCII_DIGIT_ONE: Byte = '1'.code.toByte()
private const val ASCII_DIGIT_NINE: Byte = '9'.code.toByte()
private const val NO_HEAD_END = -1
private const val STEP_CONTINUE = -1
private const val STEP_NEED_MORE = -2
private const val STEP_NO_MATCH = -3
private const val COMMENT_TAIL_KEEP = 2
private const val NO_QUOTE: Byte = 0
private const val BYTE_LT: Byte = '<'.code.toByte()
private const val BYTE_GT: Byte = '>'.code.toByte()
private const val BYTE_SLASH: Byte = '/'.code.toByte()
private const val BYTE_DQUOTE: Byte = '"'.code.toByte()
private const val BYTE_SQUOTE: Byte = '\''.code.toByte()
private const val BYTE_SPACE: Byte = ' '.code.toByte()
private const val BYTE_TAB: Byte = '\t'.code.toByte()
private const val BYTE_LF: Byte = '\n'.code.toByte()
private const val BYTE_CR: Byte = '\r'.code.toByte()
private const val BYTE_FF: Byte = 0x0C.toByte()
private const val ASCII_UPPER_A = 'A'.code
private const val ASCII_UPPER_Z = 'Z'.code
private const val ASCII_CASE_DELTA = 'a'.code - 'A'.code

private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
private val JPEG_MAGIC = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
private val GIF87_MAGIC = "GIF87a".toByteArray(Charsets.US_ASCII)
private val GIF89_MAGIC = "GIF89a".toByteArray(Charsets.US_ASCII)
private val RIFF_MAGIC = "RIFF".toByteArray(Charsets.US_ASCII)
private val RIFF_WEBP = "WEBP".toByteArray(Charsets.US_ASCII)
private val RIFF_WAVE = "WAVE".toByteArray(Charsets.US_ASCII)
private val RIFF_AVI = "AVI ".toByteArray(Charsets.US_ASCII)
private val ZIP_LOCAL_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04)
private val ZIP_EMPTY_MAGIC = byteArrayOf(0x50, 0x4B, 0x05, 0x06)
private val ZIP_SPANNED_MAGIC = byteArrayOf(0x50, 0x4B, 0x07, 0x08)
private val GZIP_MAGIC = byteArrayOf(0x1F, 0x8B.toByte(), 0x08)
private val BZIP2_PREFIX = "BZh".toByteArray(Charsets.US_ASCII)
private val BZIP2_PI_MAGIC = byteArrayOf(0x31, 0x41, 0x59, 0x26, 0x53, 0x59)
private val XZ_MAGIC = byteArrayOf(0xFD.toByte(), 0x37, 0x7A, 0x58, 0x5A, 0x00)
private val ZSTD_MAGIC = byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte())
private val SEVEN_Z_MAGIC = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)
private val OGG_MAGIC = "OggS".toByteArray(Charsets.US_ASCII)
private val FLAC_MAGIC = "fLaC".toByteArray(Charsets.US_ASCII)
private val ID3_PREFIX = "ID3".toByteArray(Charsets.US_ASCII)
private val MP4_FTYP_MAGIC = "ftyp".toByteArray(Charsets.US_ASCII)
private val MATROSKA_MAGIC = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())
private val ELF_MAGIC = byteArrayOf(0x7F, 0x45, 0x4C, 0x46)
private val WASM_MAGIC = byteArrayOf(0x00, 0x61, 0x73, 0x6D)
private val UTF32_LE_BOM = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x00)
private val UTF32_BE_BOM = byteArrayOf(0x00, 0x00, 0xFE.toByte(), 0xFF.toByte())
private val COMMENT_OPEN = "<!--".toByteArray(Charsets.US_ASCII)
private val COMMENT_CLOSE = "-->".toByteArray(Charsets.US_ASCII)
private val HEAD_CLOSE = "</head".toByteArray(Charsets.US_ASCII)
private val META_OPEN = "<meta".toByteArray(Charsets.US_ASCII)
private val RAW_TEXT_TAGS =
    listOf(
        "<script".toByteArray(Charsets.US_ASCII) to "</script".toByteArray(Charsets.US_ASCII),
        "<style".toByteArray(Charsets.US_ASCII) to "</style".toByteArray(Charsets.US_ASCII),
        "<title".toByteArray(Charsets.US_ASCII) to "</title".toByteArray(Charsets.US_ASCII),
    )
