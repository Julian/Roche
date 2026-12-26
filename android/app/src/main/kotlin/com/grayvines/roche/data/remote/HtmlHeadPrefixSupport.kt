package com.grayvines.roche.data.remote

import com.grayvines.roche.core.hasPdfMagicHeader
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import uniffi.roche_core_ffi.FfiHtmlHeadEndScanner
import uniffi.roche_core_ffi.httpLooksLikeBinaryPrefix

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
    val scanLen = minOf(limit, BINARY_PREFIX_MAX_SNIFF_BYTES)
    val head = if (scanLen == bytes.size) bytes else bytes.copyOfRange(0, scanLen)
    return httpLooksLikeBinaryPrefix(head)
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
    val abortedBinary =
        try {
            readHtmlHeadPrefixChunks(
                stream = stream,
                out = out,
                buf = buf,
                maxBytes = maxBytes,
                stopAtHeadEnd = stopAtHeadEnd,
                rejectBinaryPrefix = rejectBinaryPrefix,
                scanner = scanner,
            )
        } finally {
            scanner?.close()
        }
    return if (abortedBinary) null else out.toByteArray()
}

private suspend fun readHtmlHeadPrefixChunks(
    stream: InputStream,
    out: ExposedHeadPrefixBuffer,
    buf: ByteArray,
    maxBytes: Int,
    stopAtHeadEnd: Boolean,
    rejectBinaryPrefix: Boolean,
    scanner: HtmlHeadEndScanner?,
): Boolean {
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
                    !abortedBinary && scanner != null && scanner.feedChunk(buf, read) >= 0
                finished = abortedBinary || foundEnd
            }
        }
    }
    return abortedBinary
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
                bytes = backing,
                length = size,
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

/**
 * Incremental HTML `<head>` end scanner backed by `roche-core` via UniFFI.
 *
 * Skips HTML comments (`<!-- ... -->`), raw-text elements (`<script>`, `<style>`, `<title>`), and
 * quoted start-tag attributes across chunk boundaries, stopping at `</head>` or an
 * implicit-head-closing `<body>`.
 *
 * Implements [Closeable] so callers release the underlying native UniFFI handle deterministically
 * via `.use { ... }`.
 */
internal class HtmlHeadEndScanner : Closeable {
    private val native = FfiHtmlHeadEndScanner()
    private var totalFed: Int = 0
    private var foundOffset: Int = NO_HEAD_END

    fun feedChunk(chunk: ByteArray, length: Int = chunk.size): Int {
        if (foundOffset >= 0) return foundOffset
        val effectiveLen = minOf(length, chunk.size).coerceAtLeast(0)
        if (effectiveLen == 0) return NO_HEAD_END
        val slice = if (effectiveLen == chunk.size) chunk else chunk.copyOfRange(0, effectiveLen)
        val nextTotalFed = minOf(totalFed.toLong() + effectiveLen, Int.MAX_VALUE.toLong()).toInt()
        return consumeSlice(slice, nextTotalFed)
    }

    fun advance(buf: ByteArray, length: Int = buf.size): Int {
        if (foundOffset >= 0) return foundOffset
        val effectiveLen = minOf(length, buf.size).coerceAtLeast(0)
        if (effectiveLen <= totalFed) return NO_HEAD_END
        val slice =
            if (totalFed == 0 && effectiveLen == buf.size) {
                buf
            } else {
                buf.copyOfRange(totalFed, effectiveLen)
            }
        return consumeSlice(slice, effectiveLen)
    }

    private fun consumeSlice(slice: ByteArray, nextTotalFed: Int): Int {
        val offset = native.feedChunk(slice)
        totalFed = nextTotalFed
        if (offset != null) {
            foundOffset = minOf(offset, Int.MAX_VALUE.toUInt()).toInt()
        }
        return foundOffset
    }

    override fun close() {
        native.close()
    }
}

private const val MIME_TEXT_HTML = "text/html"
private const val MIME_XHTML = "application/xhtml+xml"
private const val INITIAL_HEAD_BUFFER_BYTES = 16 * 1024
private const val PDF_MAGIC_MIN_BYTES = 5
private const val PDF_MAGIC_MAX_LEADING_OFFSET = 1_024
private const val PDF_MAGIC_SCAN_HEAD = PDF_MAGIC_MAX_LEADING_OFFSET + PDF_MAGIC_MIN_BYTES
private const val BINARY_SNIFF_EARLY_LIMIT = 12
private const val BINARY_PREFIX_MAX_SNIFF_BYTES = 4_096
private const val NO_HEAD_END = -1
