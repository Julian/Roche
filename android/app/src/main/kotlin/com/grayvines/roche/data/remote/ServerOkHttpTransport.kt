package com.grayvines.roche.data.remote

import com.grayvines.roche.BuildConfig
import com.grayvines.roche.core.isLoopbackHost
import com.grayvines.roche.core.isScopedIpv6Address
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Response

/**
 * Anti-DNS-rebinding [Dns] validator for Roche server connections (Tailnet, loopback, or
 * user-configured HTTPS endpoints).
 *
 * Resolves hostnames once per connection attempt and rejects any address set violating server
 * network policy before OkHttp dials a socket.
 */
internal class ServerPinnedDns(
    private val resolveAddresses: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    private val maxAddresses: Int = MAX_PINNED_ADDRESS_ATTEMPTS,
    internal val allowEmulatorLoopback: Boolean = BuildConfig.DEBUG,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val asciiHost = normalizeServerDnsHost(hostname)
        val lookupHost = unwrapSingleIpv6Brackets(asciiHost)
        val resolved = runCatching {
            resolveAddresses(lookupHost)
        }
            .getOrElse { err ->
                throw UnknownHostException("Failed to resolve server host: $asciiHost").apply {
                    initCause(err)
                }
            }
        val violation =
            if (isLoopbackHost(asciiHost, allowEmulatorLoopback = allowEmulatorLoopback)) {
                if (isValidLoopbackResolution(asciiHost, resolved)) {
                    null
                } else {
                    "Server loopback host resolved to non-loopback IP: $asciiHost"
                }
            } else {
                serverAddrViolation(asciiHost, resolved)
            }
        if (violation != null) {
            throw UnknownHostException(violation)
        }
        return resolved.take(maxAddresses)
    }

    private fun isValidLoopbackResolution(
        asciiHost: String,
        resolved: Array<InetAddress>,
    ): Boolean {
        if (resolved.isEmpty()) return false
        return if (allowEmulatorLoopback && asciiHost.trimEnd('.') == EMULATOR_LOOPBACK_HOST) {
            resolved.all { it is Inet4Address && it.hostAddress == EMULATOR_LOOPBACK_HOST }
        } else {
            resolved.all { !isScopedIpv6Address(it) && it.isLoopbackAddress }
        }
    }
}

internal fun normalizeServerDnsHost(hostname: String): String {
    val normalized = normalizeAsciiDnsHost(hostname)
    val lookupHost = unwrapSingleIpv6Brackets(normalized)
    if (isInvalidServerHost(normalized, lookupHost)) {
        throw UnknownHostException("Invalid server host: $hostname")
    }
    return normalized
}

private fun isInvalidServerHost(normalized: String, lookupHost: String): Boolean {
    val isBlank = normalized.isEmpty() || lookupHost.isEmpty()
    val hasDisallowedChar =
        '[' in lookupHost ||
            ']' in lookupHost ||
            normalized.any { ch -> ch in DISALLOWED_SERVER_HOST_CHARS }
    return isBlank || hasDisallowedChar
}

internal val DEFAULT_SERVER_PINNED_DNS = ServerPinnedDns()

internal data class ServerHttpClientConfig(
    val dns: ServerPinnedDns? = null,
    val connectTimeoutMs: Long = CONNECT_TIMEOUT_MS,
    val readTimeoutMs: Long = READ_TIMEOUT_MS,
    val allowEmulatorLoopback: Boolean = BuildConfig.DEBUG,
)

internal fun createServerOkHttpClient(
    baseClient: OkHttpClient? = null,
    config: ServerHttpClientConfig = ServerHttpClientConfig(),
): OkHttpClient {
    val reusedDns =
        (baseClient?.dns as? ServerPinnedDns)?.takeIf {
            it.allowEmulatorLoopback == config.allowEmulatorLoopback
        }
    val effectiveDns =
        config.dns
            ?: reusedDns
            ?: if (config.allowEmulatorLoopback == BuildConfig.DEBUG) {
                DEFAULT_SERVER_PINNED_DNS
            } else {
                ServerPinnedDns(allowEmulatorLoopback = config.allowEmulatorLoopback)
            }
    return buildHardenedOkHttpClient(
        baseClient = baseClient,
        dns = effectiveDns,
        connectTimeoutMs = config.connectTimeoutMs,
        readTimeoutMs = config.readTimeoutMs,
    )
}

/**
 * Hardened, DNS-pinned OkHttp [HttpTransport] for authenticated Roche server requests.
 *
 * Uses a dedicated server [OkHttpClient] with [ServerPinnedDns] isolated from the public-internet
 * client, enforces fail-closed Tailnet VPN checks on every hop, and transitions cross-origin
 * redirects onto a hardened public-DNS client with sensitive credentials stripped.
 */
class ServerOkHttpTransport
internal constructor(
    private val vpnCheck: VpnTransportCheck = VpnTransportCheck { false },
    serverClient: OkHttpClient? = null,
    private val publicClient: OkHttpClient? = null,
    private val isCleartextPermitted: (String) -> Boolean = ::isCleartextAllowed,
    private val allowCleartextLoopback: Boolean = BuildConfig.DEBUG,
    private val publicHopClientBuilder: (OkHttpClient?) -> OkHttpClient,
) : HttpTransport, AutoCloseable {
    private val ownsServerClient: Boolean = serverClient == null
    private val ownsPublicClient: Boolean = publicClient == null
    private val lifecycleLock = Any()
    @Volatile private var closed: Boolean = false
    @Volatile private var publicHopClients: PublicHopClients? = null

    internal val executeServerClient: OkHttpClient =
        createServerOkHttpClient(
            baseClient = serverClient,
            config = ServerHttpClientConfig(allowEmulatorLoopback = allowCleartextLoopback),
        )

    internal val streamServerClient: OkHttpClient =
        executeServerClient
            .newBuilder()
            .connectTimeout(STREAM_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(STREAM_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()

    internal val initializedPublicHopClient: OkHttpClient?
        get() = synchronized(lifecycleLock) { publicHopClients?.executeClient }

    constructor(
        vpnCheck: VpnTransportCheck = VpnTransportCheck { false },
        serverClient: OkHttpClient? = null,
        publicClient: OkHttpClient? = null,
        isCleartextPermitted: (String) -> Boolean = ::isCleartextAllowed,
        allowCleartextLoopback: Boolean = BuildConfig.DEBUG,
    ) : this(
        vpnCheck = vpnCheck,
        serverClient = serverClient,
        publicClient = publicClient,
        isCleartextPermitted = isCleartextPermitted,
        allowCleartextLoopback = allowCleartextLoopback,
        publicHopClientBuilder = { base -> createPublicHopOkHttpClient(baseClient = base) },
    )

    override suspend fun execute(request: HttpRequest): HttpResponse =
        withContext(Dispatchers.IO) {
            followRedirects(
                initialRequest = request,
                maxRedirects = MAX_REDIRECTS,
                isStream = false,
            ) { response, effectiveRequest ->
                val defaultTextMaxBytes =
                    if (effectiveRequest.requirePublicIp) {
                        DEFAULT_PUBLIC_TEXT_MAX_BYTES
                    } else {
                        MAX_RESPONSE_CHARS
                    }
                readBoundedHttpResponse(
                    response = response,
                    request = effectiveRequest,
                    defaultTextMaxBytes = defaultTextMaxBytes,
                )
            }
        }

    override suspend fun streamToFile(
        request: HttpRequest,
        targetFile: File,
        maxBytes: Long,
    ): Boolean =
        if (maxBytes <= 0L) {
            false
        } else {
            withContext(Dispatchers.IO) {
                try {
                    followRedirects(
                        initialRequest = request,
                        maxRedirects = STREAM_MAX_REDIRECTS,
                        isStream = true,
                    ) { response, effectiveRequest ->
                        handleStreamResponse(response, effectiveRequest, targetFile, maxBytes)
                    }
                } catch (_: IOException) {
                    currentCoroutineContext().ensureActive()
                    false
                }
            }
        }

    override fun close() {
        val ownedPublicToShutdown =
            synchronized(lifecycleLock) {
                closed = true
                val captured = if (ownsPublicClient) publicHopClients else null
                if (ownsPublicClient) {
                    publicHopClients = null
                }
                captured
            }
        if (ownsServerClient) {
            shutdownOkHttpClient(executeServerClient)
        }
        ownedPublicToShutdown?.let { clients -> shutdownOkHttpClient(clients.executeClient) }
    }

    private suspend fun <T> followRedirects(
        initialRequest: HttpRequest,
        maxRedirects: Int,
        isStream: Boolean,
        onTerminalResponse: suspend (Response, HttpRequest) -> T,
    ): T {
        var currentRequest = initialRequest
        for (hop in 0..maxRedirects) {
            currentCoroutineContext().ensureActive()
            val (canonicalUrl, baseClient) = prepareHopTarget(currentRequest, isStream = isStream)
            val effectiveRequest = currentRequest.copy(url = canonicalUrl)
            val client = resolveHopClient(baseClient, effectiveRequest, isStream)
            val okRequest =
                buildOkHttpRequest(
                    request =
                        if (isStream) {
                            effectiveRequest.copy(expectBinary = true)
                        } else {
                            effectiveRequest
                        },
                    canonicalUrl = canonicalUrl,
                )
            val outcome =
                executeCancellably(client.newCall(okRequest)) { response ->
                    if (response.code in REDIRECT_STATUS_CODES) {
                        ServerHopOutcome.Redirect(
                            statusCode = response.code,
                            location = extractRedirectLocation(response),
                        )
                    } else {
                        ServerHopOutcome.Completed(onTerminalResponse(response, effectiveRequest))
                    }
                }
            when (outcome) {
                is ServerHopOutcome.Completed -> return outcome.value
                is ServerHopOutcome.Redirect ->
                    currentRequest =
                        resolveNextServerRedirect(
                            currentRequest = effectiveRequest,
                            statusCode = outcome.statusCode,
                            location = outcome.location,
                            hop = hop,
                            maxRedirects = maxRedirects,
                        )
            }
        }
        throw IOException(TOO_MANY_REDIRECTS_MESSAGE)
    }

    internal fun resolveHopClient(
        baseClient: OkHttpClient,
        request: HttpRequest,
        isStream: Boolean,
    ): OkHttpClient {
        if (isStream) return baseClient
        val customReadTimeoutMs = request.readTimeoutMs?.takeIf { it > 0L }
        val customWriteTimeoutMs = request.writeTimeoutMs?.takeIf { it > 0L }
        val customCallTimeoutMs = request.callTimeoutMs?.takeIf { it > 0L }
        if (
            customReadTimeoutMs == null &&
                customWriteTimeoutMs == null &&
                customCallTimeoutMs == null
        ) {
            return baseClient
        }
        val builder = baseClient.newBuilder()
        if (customReadTimeoutMs != null) {
            builder.readTimeout(customReadTimeoutMs, TimeUnit.MILLISECONDS)
        }
        if (customWriteTimeoutMs != null) {
            builder.writeTimeout(customWriteTimeoutMs, TimeUnit.MILLISECONDS)
        }
        if (customCallTimeoutMs != null) {
            builder.callTimeout(customCallTimeoutMs, TimeUnit.MILLISECONDS)
        }
        return builder.build()
    }

    private fun prepareHopTarget(
        request: HttpRequest,
        isStream: Boolean,
    ): Pair<String, OkHttpClient> {
        if (closed) {
            throw IOException(TRANSPORT_CLOSED_MESSAGE)
        }
        return if (request.requirePublicIp) {
            val target = validateAndUpgradePublicUrl(request.url, isCleartextPermitted)
            val clients = getOrCreatePublicHopClients()
            target.canonicalUrl to if (isStream) clients.streamClient else clients.executeClient
        } else {
            val target =
                validateServerHttpTarget(
                    rawUrl = request.url,
                    isVpnActive = vpnCheck::isActive,
                    allowCleartextLoopback = allowCleartextLoopback,
                )
            target.canonicalUrl to if (isStream) streamServerClient else executeServerClient
        }
    }

    private fun getOrCreatePublicHopClients(): PublicHopClients {
        if (closed) {
            throw IOException(TRANSPORT_CLOSED_MESSAGE)
        }
        return publicHopClients
            ?: synchronized(lifecycleLock) {
                if (closed) {
                    throw IOException(TRANSPORT_CLOSED_MESSAGE)
                }
                publicHopClients ?: createPublicHopClients().also { publicHopClients = it }
            }
    }

    private fun createPublicHopClients(): PublicHopClients {
        val executeClient = publicHopClientBuilder(publicClient)
        val streamClient =
            executeClient
                .newBuilder()
                .connectTimeout(STREAM_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(STREAM_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .build()
        return PublicHopClients(executeClient = executeClient, streamClient = streamClient)
    }

    private fun resolveNextServerRedirect(
        currentRequest: HttpRequest,
        statusCode: Int,
        location: String?,
        hop: Int,
        maxRedirects: Int,
    ): HttpRequest {
        val nextRaw =
            resolveNextRedirectLocation(
                currentUrl = currentRequest.url,
                location = location,
                hop = hop,
                maxRedirects = maxRedirects,
            )
        val rawSameOrigin = isSameOriginHost(currentRequest.url, nextRaw)
        val nextTarget =
            if (currentRequest.requirePublicIp || !rawSameOrigin) {
                validateAndUpgradePublicUrl(nextRaw, isCleartextPermitted)
            } else {
                validateServerHttpTarget(
                    rawUrl = nextRaw,
                    isVpnActive = vpnCheck::isActive,
                    allowCleartextLoopback = allowCleartextLoopback,
                )
            }
        return buildRedirectedRequest(
            currentRequest = currentRequest,
            statusCode = statusCode,
            nextUrl = nextRaw,
            canonicalNextUrl = nextTarget.canonicalUrl,
        )
    }
}

private data class PublicHopClients(
    val executeClient: OkHttpClient,
    val streamClient: OkHttpClient,
)

private sealed interface ServerHopOutcome<out T> {
    data class Completed<T>(val value: T) : ServerHopOutcome<T>

    data class Redirect(val statusCode: Int, val location: String?) : ServerHopOutcome<Nothing>
}

private const val EMULATOR_LOOPBACK_HOST = "10.0.2.2"
private const val DISALLOWED_SERVER_HOST_CHARS = "\\@/?#"
internal const val TRANSPORT_CLOSED_MESSAGE = "ServerOkHttpTransport is closed"
