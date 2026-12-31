package com.grayvines.roche.data.remote

import android.security.NetworkSecurityPolicy
import com.grayvines.roche.BuildConfig
import com.grayvines.roche.core.HTTP_URL_PREFIX
import com.grayvines.roche.core.isAllowedPublicPort
import com.grayvines.roche.core.isDisallowedServerInetAddress
import com.grayvines.roche.core.isLoopbackHost
import com.grayvines.roche.core.isPublicHost
import com.grayvines.roche.core.isPublicResolvedInetAddress
import com.grayvines.roche.core.isTailnetOnlyHost
import com.grayvines.roche.core.isTailscaleHostOrIp
import com.grayvines.roche.core.isTailscaleInetAddress
import java.io.IOException
import java.net.IDN
import java.net.InetAddress
import java.net.URI
import java.util.Locale

private const val SCHEME_HTTP = "http"
private const val SCHEME_HTTPS = "https"

internal object PublicUrlValidator {
    fun ensurePublicUrlSyntax(rawUrl: String): String = validatePublicHttpTarget(rawUrl).asciiHost

    fun isServerEndpointAllowed(
        rawServerUrl: String,
        isVpnActive: () -> Boolean,
    ): Boolean = runCatching { ensureSafeServerEndpoint(rawServerUrl, isVpnActive) }.isSuccess

    fun ensureSafeServerEndpoint(
        rawServerUrl: String,
        isVpnActive: () -> Boolean,
    ) {
        val uri = parseHttpUriOrThrow(rawServerUrl)
        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        val asciiHost = extractAsciiHostOrThrow(uri)
        val violation = serverEndpointViolation(scheme, asciiHost, isVpnActive)
        if (violation != null) {
            throw IOException(violation)
        }
    }

    fun upgradePublicHttp(
        rawUrl: String,
        isCleartextPermitted: (String) -> Boolean = ::isCleartextAllowed,
    ): String {
        if (rawUrl.any(::isDisallowedUrlControlChar)) {
            return rawUrl
        }
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith(HTTP_URL_PREFIX, ignoreCase = true)) {
            return trimmed
        }
        val uri = runCatching { parseHttpUriOrThrow(trimmed) }.getOrNull() ?: return trimmed
        val asciiHost = runCatching { extractAsciiHostOrThrow(uri) }.getOrNull() ?: return trimmed
        val port = runCatching { extractPortOrThrow(uri) }.getOrNull() ?: return trimmed
        val lookupHost = unwrapSingleIpv6Brackets(asciiHost)
        return if (
            !isLoopbackHost(asciiHost) &&
                isPublicHost(asciiHost) &&
                !isCleartextPermitted(lookupHost)
        ) {
            val upgradedPort = if (port == HTTP_DEFAULT_PORT) -1 else port
            reconstructCanonicalHttpUrl(uri, SCHEME_HTTPS, asciiHost, upgradedPort)
        } else {
            reconstructCanonicalHttpUrl(uri, SCHEME_HTTP, asciiHost, port)
        }
    }
}

internal data class ValidatedHttpTarget(
    val scheme: String,
    val asciiHost: String,
    val port: Int,
    val canonicalUrl: String,
)

internal fun validatePublicHttpTarget(rawUrl: String): ValidatedHttpTarget {
    val uri = parseHttpUriOrThrow(rawUrl)
    val scheme = uri.scheme.orEmpty().lowercase(Locale.ROOT)
    val asciiHost = extractAsciiHostOrThrow(uri)
    val port = extractPortOrThrow(uri)
    val violation =
        when {
            !isPublicHost(asciiHost) -> "Blocked non-public upstream host: $asciiHost"
            !isAllowedPublicPort(port) -> "Blocked disallowed upstream port: $port"
            else -> null
        }
    if (violation != null) {
        throw IOException(violation)
    }
    val canonicalUrl = reconstructCanonicalHttpUrl(uri, scheme, asciiHost, port)
    return ValidatedHttpTarget(
        scheme = scheme,
        asciiHost = asciiHost,
        port = port,
        canonicalUrl = canonicalUrl,
    )
}

internal fun validateServerHttpTarget(
    rawUrl: String,
    isVpnActive: () -> Boolean,
    allowCleartextLoopback: Boolean = BuildConfig.DEBUG,
): ValidatedHttpTarget {
    val uri = parseHttpUriOrThrow(rawUrl)
    val scheme = uri.scheme.orEmpty().lowercase(Locale.ROOT)
    val asciiHost = extractAsciiHostOrThrow(uri)
    val port = extractPortOrThrow(uri)
    val violation =
        serverEndpointViolation(
            scheme = scheme,
            asciiHost = asciiHost,
            isVpnActive = isVpnActive,
            allowCleartextLoopback = allowCleartextLoopback,
        )
    if (violation != null) {
        throw IOException(violation)
    }
    return ValidatedHttpTarget(
        scheme = scheme,
        asciiHost = asciiHost,
        port = port,
        canonicalUrl = reconstructCanonicalHttpUrl(uri, scheme, asciiHost, port),
    )
}

internal fun reconstructCanonicalHttpUrl(
    uri: URI,
    scheme: String,
    asciiHost: String,
    port: Int,
): String {
    val portPart = if (port > 0) ":$port" else ""
    val pathPart = uri.rawPath.orEmpty()
    val queryPart = uri.rawQuery?.let { "?$it" }.orEmpty()
    return "$scheme://$asciiHost$portPart$pathPart$queryPart"
}

internal fun isCleartextAllowed(lookupHost: String): Boolean = runCatching {
    NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(lookupHost)
}
    .getOrDefault(false)

internal fun serverEndpointViolation(
    scheme: String,
    asciiHost: String,
    isVpnActive: () -> Boolean,
    allowCleartextLoopback: Boolean = BuildConfig.DEBUG,
): String? {
    if (isLoopbackHost(asciiHost, allowEmulatorLoopback = allowCleartextLoopback)) {
        return if (scheme == SCHEME_HTTPS || allowCleartextLoopback) {
            null
        } else {
            "HTTPS required for $asciiHost; cleartext loopback is disabled in release builds"
        }
    }
    if (isTailnetOnlyHost(asciiHost) && !isVpnActive()) {
        return "Tailscale VPN must be active for Tailnet server requests ($asciiHost)"
    }
    return if (scheme != SCHEME_HTTPS) {
        "HTTPS required for $asciiHost; run 'roche serve' and tap Discover on Tailnet"
    } else {
        null
    }
}

internal fun serverAddrViolation(
    asciiHost: String,
    resolved: Array<InetAddress>,
): String? =
    when {
        resolved.isEmpty() -> "Server host $asciiHost resolved to no addresses"
        asciiHost.trimEnd('.') == "roche" ->
            if (resolved.any { !isTailscaleInetAddress(it) }) {
                "Server host $asciiHost did not resolve to a Tailscale IP"
            } else {
                null
            }
        isTailscaleHostOrIp(asciiHost) ->
            if (resolved.any { !isTailscaleInetAddress(it) && !isPublicResolvedInetAddress(it) }) {
                "Tailscale server host $asciiHost resolved to an untrusted private/local IP"
            } else {
                null
            }
        resolved.any(::isDisallowedServerInetAddress) ->
            "Server host $asciiHost resolved to a disallowed local/link-local IP"
        else -> null
    }

internal fun parseHttpUriOrThrow(rawUrl: String): URI {
    val sanitized = encodeNonAuthorityHttpUrlChars(rawUrl)
    val uri = runCatching {
        URI(sanitized)
    }
        .getOrElse { err -> throw IOException("Malformed URL", err) }
    validateHttpUriInvariants(uri)
    return uri
}

internal fun trimUrlSpacesRejectControlChars(rawUrl: String): String {
    if (rawUrl.any(::isDisallowedUrlControlChar)) {
        throw IOException("URL contains control characters")
    }
    return rawUrl.trim()
}

internal fun encodeNonAuthorityHttpUrlChars(rawUrl: String): String {
    val trimmed = trimUrlSpacesRejectControlChars(rawUrl)
    val authorityStart = resolveAuthorityStartIndex(trimmed) ?: return trimmed
    val authorityEnd = findAuthorityEndIndex(trimmed, authorityStart)
    return if (authorityEnd >= trimmed.length) {
        trimmed
    } else {
        trimmed.substring(0, authorityEnd) + encodeUrlTailChars(trimmed.substring(authorityEnd))
    }
}

internal fun encodeUrlTailChars(tail: String): String {
    if (tail.any(::isDisallowedUrlControlChar)) {
        throw IOException("URL contains control characters")
    }
    val out = StringBuilder(tail.length)
    var seenFragment = false
    for (i in tail.indices) {
        val ch = tail[i]
        val mapped = URL_TAIL_ENCODINGS[ch]
        when {
            mapped != null -> {
                out.append(mapped)
            }
            ch == '#' && seenFragment -> {
                out.append(ENCODED_HASH)
            }
            ch == '#' -> {
                seenFragment = true
                out.append(ch)
            }
            ch == '%' && !hasTwoHexDigitsAt(tail, i + 1) -> {
                out.append(ENCODED_PERCENT)
            }
            else -> {
                out.append(ch)
            }
        }
    }
    return out.toString()
}

internal fun hasUrlAuthorityPrefix(rawUrl: String): Boolean =
    resolveAuthorityStartIndex(rawUrl.trim()) != null

private fun resolveAuthorityStartIndex(trimmed: String): Int? {
    if (trimmed.startsWith(SCHEME_RELATIVE_PREFIX)) return SCHEME_RELATIVE_PREFIX.length
    val sep = trimmed.indexOf(SCHEME_SEPARATOR)
    val validScheme = sep > 0 && isValidRfc3986Scheme(trimmed.substring(0, sep))
    return if (validScheme) sep + SCHEME_SEPARATOR.length else null
}

private fun isValidRfc3986Scheme(scheme: String): Boolean {
    if (scheme.isEmpty() || !isAsciiLetter(scheme[0])) return false
    for (i in 1 until scheme.length) {
        val ch = scheme[i]
        val ok = isAsciiLetter(ch) || ch in '0'..'9' || ch == '+' || ch == '-' || ch == '.'
        if (!ok) return false
    }
    return true
}

private fun isAsciiLetter(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z'

private fun findAuthorityEndIndex(url: String, authorityStart: Int): Int {
    for (i in authorityStart until url.length) {
        val ch = url[i]
        if (ch == '/' || ch == '?' || ch == '#') return i
    }
    return url.length
}

private fun isDisallowedUrlControlChar(ch: Char): Boolean = ch < ' ' || ch == ASCII_DELETE_CHAR

private fun hasTwoHexDigitsAt(text: String, start: Int): Boolean =
    start + 1 < text.length && isHexDigitChar(text[start]) && isHexDigitChar(text[start + 1])

private fun isHexDigitChar(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

private fun validateHttpUriInvariants(uri: URI) {
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    val rawAuthority = uri.rawAuthority
    val violation =
        when {
            scheme != SCHEME_HTTP && scheme != SCHEME_HTTPS -> "URL must use http:// or https://"
            uri.rawUserInfo != null || rawAuthority?.contains('@') == true ->
                "URL must not contain embedded credentials"
            rawAuthority.isNullOrBlank() || uri.host.isNullOrBlank() ->
                "URL has missing or invalid host"
            '%' in rawAuthority || '\\' in rawAuthority ->
                "URL authority contains disallowed characters"
            else -> null
        }
    if (violation != null) {
        throw IOException(violation)
    }
}

internal fun extractAsciiHostOrThrow(uri: URI): String {
    val directHost =
        uri.host?.trim()?.takeIf { it.isNotEmpty() } ?: throw IOException("URL is missing host")
    if (directHost.startsWith("[")) {
        return directHost.lowercase(Locale.ROOT)
    }
    val ascii = runCatching {
        IDN.toASCII(directHost, IDN.ALLOW_UNASSIGNED or IDN.USE_STD3_ASCII_RULES)
            .lowercase(Locale.ROOT)
    }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
    return ascii ?: throw IOException("URL has invalid host")
}

internal fun extractPortOrThrow(uri: URI): Int {
    val port = uri.port
    if (port == -1) return -1
    return port.takeIf { it in 1..MAX_VALID_TCP_PORT } ?: throw IOException("URL has invalid port")
}

private const val MAX_VALID_TCP_PORT = 65_535
private const val HTTP_DEFAULT_PORT = 80
private const val SCHEME_RELATIVE_PREFIX = "//"
private const val SCHEME_SEPARATOR = "://"
private const val ENCODED_PERCENT = "%25"
private const val ENCODED_HASH = "%23"
private const val ASCII_DELETE_CHAR = '\u007F'
private const val NON_BREAKING_SPACE_CHAR = '\u00A0'
private val URL_TAIL_ENCODINGS: Map<Char, String> =
    mapOf(
        ' ' to "%20",
        NON_BREAKING_SPACE_CHAR to "%C2%A0",
        '"' to "%22",
        '<' to "%3C",
        '>' to "%3E",
        '\\' to "%5C",
        '^' to "%5E",
        '`' to "%60",
        '{' to "%7B",
        '|' to "%7C",
        '}' to "%7D",
        '[' to "%5B",
        ']' to "%5D",
    )
