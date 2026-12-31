package com.grayvines.roche.data.remote

import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.isPublicHost
import com.grayvines.roche.core.isPublicResolvedInetAddress
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Anti-DNS-rebinding SSRF [Dns] validator for untrusted public-internet requests.
 *
 * Resolves hostnames once per connection attempt, rejects any lookup whose host is non-public or
 * where ANY resolved address is private/loopback/link-local/CGNAT/Tailnet/special-purpose, and
 * returns only the validated public [InetAddress] list so OkHttp dials those exact IPs directly
 * with native TLS SNI and RFC 2818 hostname verification against the original hostname.
 */
internal class PublicPinnedDns(
    private val resolveAddresses: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    private val maxAddresses: Int = MAX_PINNED_ADDRESS_ATTEMPTS,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val asciiHost = normalizePublicDnsHost(hostname)
        val lookupHost = unwrapSingleIpv6Brackets(asciiHost)
        val resolved = runCatching {
            resolveAddresses(lookupHost)
        }
            .getOrElse { err ->
                throw UnknownHostException("Failed to resolve upstream host: $asciiHost").apply {
                    initCause(err)
                }
            }
        if (resolved.isEmpty() || resolved.any { !isPublicResolvedInetAddress(it) }) {
            throw UnknownHostException("Blocked private or local IP for upstream host: $asciiHost")
        }
        return resolved.take(maxAddresses)
    }
}

internal fun normalizePublicDnsHost(hostname: String): String {
    val normalized = normalizeAsciiDnsHost(hostname)
    if (!isPublicHost(normalized)) {
        throw UnknownHostException("Blocked non-public upstream host: $hostname")
    }
    return normalized
}

internal fun validateAndUpgradePublicUrl(
    rawUrl: String,
    isCleartextPermitted: (String) -> Boolean,
): ValidatedHttpTarget =
    validatePublicHttpTarget(
        PublicUrlValidator.upgradePublicHttp(
            rawUrl = trimUrlSpacesRejectControlChars(rawUrl),
            isCleartextPermitted = isCleartextPermitted,
        )
    )

internal val DEFAULT_PUBLIC_PINNED_DNS = PublicPinnedDns()

internal data class PublicHttpClientConfig(
    val dns: PublicPinnedDns? = null,
    val isCleartextPermitted: (String) -> Boolean = ::isCleartextAllowed,
    val connectTimeoutMs: Int = PUBLIC_CONNECT_TIMEOUT_MS,
    val readTimeoutMs: Int = PUBLIC_READ_TIMEOUT_MS,
    val maxRedirects: Int = MAX_REDIRECTS,
)

/**
 * Validates every initial request and redirect hop against public-URL SSRF rules, upgrades
 * cleartext HTTP to HTTPS when cleartext traffic is blocked, enforces [maxRedirects], strips
 * sensitive credentials on cross-origin or scheme-changing redirects, and rewrites 301/302/303
 * methods per RFC 9110.
 */
internal class PublicUrlRedirectInterceptor(
    private val maxRedirects: Int = MAX_REDIRECTS,
    private val isCleartextPermitted: (String) -> Boolean = ::isCleartextAllowed,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val initial = chain.request()
        val initialTarget =
            validateAndUpgradePublicUrl(initial.url.toString(), isCleartextPermitted)
        val initialUrl = initialTarget.canonicalUrl.substringBefore('#')
        var currentUrl = initialTarget.canonicalUrl
        var currentRequest =
            initial
                .newBuilder()
                .url(parseValidatedHttpUrl(currentUrl))
                .removeHeader(HEADER_HOST)
                .build()
        var redirectCount = 0
        var allPermanent = true

        for (hop in 0..maxRedirects) {
            val response = chain.proceed(currentRequest)
            if (response.code !in REDIRECT_STATUS_CODES) {
                return attachPermanentRedirectMetadata(
                    response = response,
                    initialUrl = initialUrl,
                    finalUrl = currentUrl,
                    redirectCount = redirectCount,
                    allPermanent = allPermanent,
                )
            }
            val (statusCode, location) =
                response.use { res -> res.code to extractRedirectLocation(res) }
            val (nextRequest, nextUrl) =
                resolveNextRedirect(
                    currentRequest = currentRequest,
                    currentUrl = currentUrl,
                    statusCode = statusCode,
                    location = location,
                    hop = hop,
                )
            allPermanent = allPermanent && statusCode in PERMANENT_REDIRECT_STATUS_CODES
            redirectCount++
            currentRequest = nextRequest
            currentUrl = nextUrl
        }
        throw IOException(TOO_MANY_REDIRECTS_MESSAGE)
    }

    private fun attachPermanentRedirectMetadata(
        response: Response,
        initialUrl: String,
        finalUrl: String,
        redirectCount: Int,
        allPermanent: Boolean,
    ): Response {
        val builder = response.newBuilder().removeHeader(INTERNAL_PERMANENT_REDIRECT_HEADER)
        val cleanFinal = finalUrl.substringBefore('#')
        val isVerifiedPermanent =
            redirectCount > 0 &&
                allPermanent &&
                response.code in HTTP_OK_START..HTTP_OK_END &&
                cleanFinal != initialUrl
        if (isVerifiedPermanent) {
            builder.header(INTERNAL_PERMANENT_REDIRECT_HEADER, cleanFinal)
        }
        return builder.build()
    }

    private fun resolveNextRedirect(
        currentRequest: Request,
        currentUrl: String,
        statusCode: Int,
        location: String?,
        hop: Int,
    ): Pair<Request, String> {
        val nextRaw =
            resolveNextRedirectLocation(
                currentUrl = currentUrl,
                location = location,
                hop = hop,
                maxRedirects = maxRedirects,
            )
        val nextTarget = validateAndUpgradePublicUrl(nextRaw, isCleartextPermitted)
        val nextRequest =
            buildRedirectedOkHttpRequest(
                currentRequest = currentRequest,
                currentUrl = currentUrl,
                nextRawUrl = nextRaw,
                nextCanonicalUrl = nextTarget.canonicalUrl,
                statusCode = statusCode,
            )
        return nextRequest to nextTarget.canonicalUrl
    }
}

internal fun createPublicOkHttpClient(
    baseClient: OkHttpClient? = null,
    config: PublicHttpClientConfig = PublicHttpClientConfig(),
): OkHttpClient {
    val effectiveDns =
        config.dns ?: baseClient?.dns as? PublicPinnedDns ?: DEFAULT_PUBLIC_PINNED_DNS
    return buildHardenedOkHttpClient(
        baseClient = baseClient,
        dns = effectiveDns,
        connectTimeoutMs = config.connectTimeoutMs.toLong(),
        readTimeoutMs = config.readTimeoutMs.toLong(),
        leadingInterceptor =
            PublicUrlRedirectInterceptor(
                maxRedirects = config.maxRedirects,
                isCleartextPermitted = config.isCleartextPermitted,
            ),
    )
}

internal fun createPublicHopOkHttpClient(
    baseClient: OkHttpClient? = null,
    dns: PublicPinnedDns? = null,
    connectTimeoutMs: Long = CONNECT_TIMEOUT_MS,
    readTimeoutMs: Long = READ_TIMEOUT_MS,
): OkHttpClient {
    val effectiveDns = dns ?: baseClient?.dns as? PublicPinnedDns ?: DEFAULT_PUBLIC_PINNED_DNS
    return buildHardenedOkHttpClient(
        baseClient = baseClient,
        dns = effectiveDns,
        connectTimeoutMs = connectTimeoutMs,
        readTimeoutMs = readTimeoutMs,
    )
}

internal class PinnedPublicHttpTransport(
    client: OkHttpClient? = null,
    maxRedirects: Int = MAX_REDIRECTS,
    streamMaxRedirects: Int =
        if (maxRedirects == MAX_REDIRECTS) STREAM_MAX_REDIRECTS else maxRedirects,
    private val isCleartextPermitted: (String) -> Boolean = ::isCleartextAllowed,
    streamReadTimeoutMs: Int = PUBLIC_STREAM_READ_TIMEOUT_MS,
) : HttpTransport {
    internal val executeClient: OkHttpClient =
        createPublicOkHttpClient(
            baseClient = client,
            config =
                PublicHttpClientConfig(
                    isCleartextPermitted = isCleartextPermitted,
                    maxRedirects = maxRedirects,
                ),
        )

    internal val streamClient: OkHttpClient =
        createPublicOkHttpClient(
            baseClient = executeClient,
            config =
                PublicHttpClientConfig(
                    isCleartextPermitted = isCleartextPermitted,
                    connectTimeoutMs = PUBLIC_CONNECT_TIMEOUT_MS,
                    readTimeoutMs = streamReadTimeoutMs,
                    maxRedirects = streamMaxRedirects,
                ),
        )

    override suspend fun execute(request: HttpRequest): HttpResponse =
        withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            val validated = validateAndUpgradePublicUrl(request.url, isCleartextPermitted)
            val okRequest = buildOkHttpRequest(request, validated.canonicalUrl)
            executeCancellably(executeClient.newCall(okRequest)) { response ->
                readBoundedHttpResponse(
                    response = response,
                    request = request,
                    defaultTextMaxBytes = DEFAULT_PUBLIC_TEXT_MAX_BYTES,
                    maxTextBytesCap = MAX_PUBLIC_FEED_BYTES,
                )
            }
        }

    override suspend fun streamToFile(
        request: HttpRequest,
        targetFile: File,
        maxBytes: Long,
    ): Boolean =
        streamToFileDetailed(
            request = request,
            targetFile = targetFile,
            maxBytes = maxBytes,
        ) is
            StreamToFileResult.Success

    override suspend fun streamToFileDetailed(
        request: HttpRequest,
        targetFile: File,
        maxBytes: Long,
        onProgress: StreamProgressListener?,
    ): StreamToFileResult =
        if (maxBytes <= 0L) {
            StreamToFileResult.Failure(StreamFailureReason.FILE_TOO_LARGE)
        } else {
            withContext(Dispatchers.IO) {
                streamValidatedRequestDetailed(request, targetFile, maxBytes, onProgress)
            }
        }

    private suspend fun streamValidatedRequestDetailed(
        request: HttpRequest,
        targetFile: File,
        maxBytes: Long,
        onProgress: StreamProgressListener?,
    ): StreamToFileResult {
        currentCoroutineContext().ensureActive()
        return try {
            val validated = validateAndUpgradePublicUrl(request.url, isCleartextPermitted)
            val okRequest =
                buildOkHttpRequest(request.copy(expectBinary = true), validated.canonicalUrl)
            val result =
                executeCancellably(streamClient.newCall(okRequest)) { res ->
                    handleStreamResponseDetailed(res, request, targetFile, maxBytes, onProgress)
                }
            if (result is StreamToFileResult.Failure) {
                RocheLog.warn(
                    PUBLIC_TRANSPORT_LOG_TAG,
                    "Public stream failed for ${redactUrlForLog(request.url)}: " +
                        "${result.reason} status=${result.httpStatusCode} detail=${result.detail}",
                )
            }
            result
        } catch (err: IOException) {
            currentCoroutineContext().ensureActive()
            val classified = classifyStreamIoException(err)
            RocheLog.warn(
                PUBLIC_TRANSPORT_LOG_TAG,
                "Public stream I/O error for ${redactUrlForLog(request.url)}: ${classified.reason}",
                err,
            )
            classified
        }
    }
}

private const val PUBLIC_TRANSPORT_LOG_TAG = "PinnedPublicHttp"
private const val PUBLIC_CONNECT_TIMEOUT_MS = 10_000
private const val PUBLIC_READ_TIMEOUT_MS = 15_000
private const val PUBLIC_STREAM_READ_TIMEOUT_MS = 60_000
