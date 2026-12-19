package com.grayvines.roche.data.remote

import java.io.IOException
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Strict RFC 1952 multi-member gzip [InputStream] built directly on [Inflater] (`nowrap = true`)
 * and [CRC32].
 *
 * Unlike [java.util.zip.GZIPInputStream], this implementation:
 * - never uses [InputStream.available] to decide whether another gzip member follows (so chunked
 *   multi-member streams over OkHttp are never silently truncated),
 * - rejects trailing non-gzip garbage or truncated trailers with [IOException],
 * - never swallows [ResponseTooLargeException] or cancellation exceptions from the underlying wire
 *   stream, and
 * - always releases the native [Inflater] deterministically in [close].
 */
internal class StrictGzipInputStream(
    private val delegate: InputStream,
    bufferSize: Int = DEFAULT_GZIP_BUFFER_BYTES,
) : InputStream() {
    private val inflater = Inflater(true)
    private val crc = CRC32()
    private val inputBuf = ByteArray(bufferSize.coerceAtLeast(MIN_GZIP_BUFFER_BYTES))
    private val singleByteBuf = ByteArray(1)
    private var inputPos: Int = 0
    private var inputLimit: Int = 0
    private var memberStarted: Boolean = false
    private var memberBytesOut: Long = 0L
    private var eof: Boolean = false
    private var closed: Boolean = false

    override fun read(): Int {
        val count = read(singleByteBuf, 0, 1)
        return if (count == -1) -1 else singleByteBuf[0].toInt() and BYTE_MASK
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        validateReadArgs(b, off, len)
        return when {
            len == 0 -> 0
            eof -> -1
            else -> ensureMemberStartedAndInflate(b, off, len)
        }
    }

    private fun validateReadArgs(b: ByteArray, off: Int, len: Int) {
        if (closed) {
            throw IOException("Gzip stream is closed")
        }
        if (off < 0 || len < 0 || len > b.size - off) {
            throw IndexOutOfBoundsException("Invalid read bounds")
        }
    }

    private fun ensureMemberStartedAndInflate(b: ByteArray, off: Int, len: Int): Int {
        if (!memberStarted) {
            readMemberHeader()
            memberStarted = true
        }
        return inflateLoop(b, off, len)
    }

    override fun close() {
        if (!closed) {
            closed = true
            try {
                inflater.end()
            } finally {
                delegate.close()
            }
        }
    }

    private fun inflateLoop(b: ByteArray, off: Int, len: Int): Int {
        while (!eof) {
            if (inflater.finished()) {
                finishMemberAndAdvance()
            } else {
                val produced = inflateActiveMember(b, off, len)
                if (produced > 0) {
                    return produced
                }
            }
        }
        return -1
    }

    private fun inflateActiveMember(b: ByteArray, off: Int, len: Int): Int {
        if (inflater.needsInput()) {
            refillInflater()
        }
        val produced = inflateChunk(b, off, len)
        if (produced > 0) {
            crc.update(b, off, produced)
            memberBytesOut += produced.toLong()
        } else if (inflater.needsDictionary()) {
            throw invalidGzip("unexpected preset dictionary")
        }
        return produced
    }

    private fun refillInflater() {
        if (inputPos >= inputLimit) {
            val read = delegate.read(inputBuf, 0, inputBuf.size)
            if (read == -1) {
                throw invalidGzip("truncated compressed stream")
            }
            inputPos = 0
            inputLimit = read
        }
        val available = inputLimit - inputPos
        inflater.setInput(inputBuf, inputPos, available)
        inputPos = inputLimit
    }

    private fun inflateChunk(b: ByteArray, off: Int, len: Int): Int =
        try {
            inflater.inflate(b, off, len)
        } catch (err: DataFormatException) {
            throw invalidGzip(err.message ?: "corrupt deflate stream", err)
        }

    private fun finishMemberAndAdvance() {
        inputPos = inputLimit - inflater.remaining
        verifyMemberTrailer()
        val nextByte = readWireByte()
        if (nextByte == -1) {
            eof = true
        } else {
            inputPos--
            inflater.reset()
            crc.reset()
            memberBytesOut = 0L
            readMemberHeader()
        }
    }

    private fun readMemberHeader() {
        val headerCrc = CRC32()
        val id1 = readHeaderByte(headerCrc)
        val id2 = readHeaderByte(headerCrc)
        val method = readHeaderByte(headerCrc)
        val flags = readHeaderByte(headerCrc)
        val error =
            when {
                id1 != GZIP_MAGIC_ID1 || id2 != GZIP_MAGIC_ID2 -> "not in gzip format"
                method != GZIP_METHOD_DEFLATE -> "unsupported compression method $method"
                flags and GZIP_FLAG_RESERVED_MASK != 0 -> "reserved header flag bits set"
                else -> null
            }
        if (error != null) {
            throw invalidGzip(error)
        }
        skipHeaderBytes(GZIP_FIXED_HEADER_TAIL_BYTES, headerCrc)
        readOptionalHeaderFields(flags, headerCrc)
    }

    private fun readOptionalHeaderFields(flags: Int, headerCrc: CRC32) {
        if (flags and GZIP_FLAG_EXTRA != 0) {
            val extraLen = readHeaderLeUInt16(headerCrc)
            skipHeaderBytes(extraLen, headerCrc)
        }
        if (flags and GZIP_FLAG_NAME != 0) {
            skipNullTerminatedHeaderField(headerCrc)
        }
        if (flags and GZIP_FLAG_COMMENT != 0) {
            skipNullTerminatedHeaderField(headerCrc)
        }
        if (flags and GZIP_FLAG_HCRC != 0) {
            val expectedCrc16 = readLeUInt16()
            val actualCrc16 = headerCrc.value.toInt() and UINT16_MASK
            if (expectedCrc16 != actualCrc16) {
                throw invalidGzip("corrupt header CRC16")
            }
        }
    }

    private fun verifyMemberTrailer() {
        val expectedCrc = readLeUInt32()
        val expectedIsize = readLeUInt32()
        val actualIsize = memberBytesOut and UNSIGNED_INT_MASK
        val error =
            when {
                expectedCrc != crc.value -> "CRC32 mismatch"
                expectedIsize != actualIsize -> "ISIZE mismatch"
                else -> null
            }
        if (error != null) {
            throw invalidGzip(error)
        }
    }

    private fun readHeaderByte(headerCrc: CRC32): Int {
        val byteVal = readWireByteRequired()
        headerCrc.update(byteVal)
        return byteVal
    }

    private fun skipHeaderBytes(count: Int, headerCrc: CRC32) {
        repeat(count) { readHeaderByte(headerCrc) }
    }

    private fun skipNullTerminatedHeaderField(headerCrc: CRC32) {
        while (readHeaderByte(headerCrc) != 0) {
            // Consuming bytes until NUL terminator while updating header CRC.
        }
    }

    private fun readHeaderLeUInt16(headerCrc: CRC32): Int {
        val lo = readHeaderByte(headerCrc)
        val hi = readHeaderByte(headerCrc)
        return lo or (hi shl BITS_PER_BYTE)
    }

    private fun readLeUInt16(): Int {
        val lo = readWireByteRequired()
        val hi = readWireByteRequired()
        return lo or (hi shl BITS_PER_BYTE)
    }

    private fun readLeUInt32(): Long {
        val b0 = readWireByteRequired().toLong()
        val b1 = readWireByteRequired().toLong() shl BITS_PER_BYTE
        val b2 = readWireByteRequired().toLong() shl TWO_BYTES_BITS
        val b3 = readWireByteRequired().toLong() shl THREE_BYTES_BITS
        return b0 or b1 or b2 or b3
    }

    private fun readWireByteRequired(): Int {
        val value = readWireByte()
        if (value == -1) {
            throw invalidGzip("unexpected EOF")
        }
        return value
    }

    private fun readWireByte(): Int {
        if (inputPos < inputLimit) {
            return inputBuf[inputPos++].toInt() and BYTE_MASK
        }
        val read = delegate.read(inputBuf, 0, inputBuf.size)
        return if (read <= 0) {
            -1
        } else {
            inputPos = 1
            inputLimit = read
            inputBuf[0].toInt() and BYTE_MASK
        }
    }

    private fun invalidGzip(reason: String, cause: Throwable? = null): IOException =
        IOException("Invalid gzip-compressed HTTP body: $reason", cause)

    private companion object {
        private const val DEFAULT_GZIP_BUFFER_BYTES = 8_192
        private const val MIN_GZIP_BUFFER_BYTES = 64
        private const val GZIP_MAGIC_ID1 = 0x1F
        private const val GZIP_MAGIC_ID2 = 0x8B
        private const val GZIP_METHOD_DEFLATE = 0x08
        private const val GZIP_FLAG_HCRC = 0x02
        private const val GZIP_FLAG_EXTRA = 0x04
        private const val GZIP_FLAG_NAME = 0x08
        private const val GZIP_FLAG_COMMENT = 0x10
        private const val GZIP_FLAG_RESERVED_MASK = 0xE0
        private const val GZIP_FIXED_HEADER_TAIL_BYTES = 6
        private const val BYTE_MASK = 0xFF
        private const val UINT16_MASK = 0xFFFF
        private const val UNSIGNED_INT_MASK = 0xFFFF_FFFFL
        private const val BITS_PER_BYTE = 8
        private const val TWO_BYTES_BITS = 16
        private const val THREE_BYTES_BITS = 24
    }
}
