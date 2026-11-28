@file:Suppress("MatchingDeclarationName")

package com.grayvines.roche.core

private const val IPV6_GROUP_COUNT = 8
private const val IPV6_MAX_GROUP_HEX_LEN = 4
private const val IPV6_HEX_RADIX = 16
private const val IPV4_OCTET_COUNT = 4
private const val IPV4_MAX_OCTET = 255
private const val BYTE_SHIFT = 8
private const val MIN_ZERO_RUN_TO_COMPRESS = 2
private const val IPV4_IDX_2 = 2
private const val IPV4_IDX_3 = 3

/**
 * Canonicalizes a bracketed IPv6 literal (`[...]`) per WHATWG URL / RFC 5952:
 * - Parses 8 16-bit groups (supporting `::` zero compression and embedded IPv4 dotted-quad suffix)
 * - Rejects zone identifiers (`%`), over-long hex groups, and malformed addresses
 * - Serializes with lowercase hex and compresses the first longest run of >= 2 zero groups.
 */
internal fun canonicalizeIpv6Host(bracketedHost: String): String? {
    if (!bracketedHost.startsWith('[') || !bracketedHost.endsWith(']')) return null
    val inner = bracketedHost.substring(1, bracketedHost.length - 1)
    if (inner.isEmpty() || '%' in inner) return null
    val groups = parseIpv6Groups(inner) ?: return null
    return formatIpv6Groups(groups)
}

private fun parseIpv6Groups(inner: String): IntArray? {
    val doubleColonIdx = inner.indexOf("::")
    return if (doubleColonIdx == -1) {
        parseUncompressedIpv6(inner)
    } else if (inner.indexOf("::", doubleColonIdx + 2) != -1) {
        null
    } else {
        val leftPart = inner.substring(0, doubleColonIdx)
        val rightPart = inner.substring(doubleColonIdx + 2)
        parseCompressedIpv6(leftPart, rightPart)
    }
}

private fun parseUncompressedIpv6(inner: String): IntArray? {
    val groups = parseIpv6Side(inner, allowIpv4Tail = true) ?: return null
    return if (groups.size == IPV6_GROUP_COUNT) groups.toIntArray() else null
}

private fun parseCompressedIpv6(leftPart: String, rightPart: String): IntArray? {
    val leftGroups = parseOptionalIpv6Side(leftPart, allowIpv4Tail = false)
    val rightGroups = parseOptionalIpv6Side(rightPart, allowIpv4Tail = true)
    if (leftGroups == null || rightGroups == null) return null
    val missingZeros = IPV6_GROUP_COUNT - leftGroups.size - rightGroups.size
    return if (missingZeros < 1) {
        null
    } else {
        val out = IntArray(IPV6_GROUP_COUNT)
        var pos = 0
        for (g in leftGroups) out[pos++] = g
        pos += missingZeros
        for (g in rightGroups) out[pos++] = g
        out
    }
}

private fun parseOptionalIpv6Side(part: String, allowIpv4Tail: Boolean): List<Int>? =
    if (part.isEmpty()) emptyList() else parseIpv6Side(part, allowIpv4Tail)

private fun parseIpv6Side(part: String, allowIpv4Tail: Boolean): List<Int>? {
    val tokens = part.split(':')
    val out = ArrayList<Int>(tokens.size + 1)
    for ((idx, token) in tokens.withIndex()) {
        val parsed = parseIpv6Token(token, allowIpv4 = allowIpv4Tail && idx == tokens.lastIndex)
        if (parsed == null) return null
        out.addAll(parsed)
    }
    return out
}

private fun parseIpv6Token(token: String, allowIpv4: Boolean): List<Int>? =
    when {
        token.isEmpty() -> null
        '.' in token -> if (allowIpv4) parseEmbeddedIpv4Groups(token) else null
        else -> parseHexGroup(token)?.let(::listOf)
    }

private fun parseHexGroup(token: String): Int? =
    if (token.length <= IPV6_MAX_GROUP_HEX_LEN && token.all(::isAsciiHexDigit)) {
        token.toIntOrNull(IPV6_HEX_RADIX)
    } else {
        null
    }

private fun parseEmbeddedIpv4Groups(dotted: String): List<Int>? {
    val parts = dotted.split('.')
    val octets = if (parts.size == IPV4_OCTET_COUNT) parts.mapNotNull(::parseIpv4Octet) else null
    return if (octets?.size == IPV4_OCTET_COUNT) {
        val high = octets[0] shl BYTE_SHIFT or octets[1]
        val low = octets[IPV4_IDX_2] shl BYTE_SHIFT or octets[IPV4_IDX_3]
        listOf(high, low)
    } else {
        null
    }
}

private fun parseIpv4Octet(part: String): Int? {
    val allDigits = part.isNotEmpty() && part.all { it in '0'..'9' }
    val noLeadingZero = part.length == 1 || part.firstOrNull() != '0'
    return if (allDigits && noLeadingZero) {
        part.toIntOrNull()?.takeIf { it in 0..IPV4_MAX_OCTET }
    } else {
        null
    }
}

private fun findLongestZeroRun(groups: IntArray): Pair<Int, Int> {
    var bestStart = -1
    var bestLen = 0
    var curStart = -1
    for (idx in groups.indices) {
        if (groups[idx] == 0) {
            if (curStart == -1) curStart = idx
            val curLen = idx - curStart + 1
            if (curLen > bestLen) {
                bestStart = curStart
                bestLen = curLen
            }
        } else {
            curStart = -1
        }
    }
    return if (bestLen >= MIN_ZERO_RUN_TO_COMPRESS) bestStart to bestLen else -1 to 0
}

private fun formatIpv6Groups(groups: IntArray): String {
    val (compressStart, compressLen) = findLongestZeroRun(groups)
    val compressEnd = if (compressStart >= 0) compressStart + compressLen else -1
    return buildString {
        append('[')
        var idx = 0
        while (idx < IPV6_GROUP_COUNT) {
            if (idx == compressStart) {
                append("::")
                idx = compressEnd
            } else {
                if (idx > 0 && idx != compressEnd) append(':')
                append(groups[idx].toString(IPV6_HEX_RADIX))
                idx += 1
            }
        }
        append(']')
    }
}
