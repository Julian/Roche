package com.grayvines.roche.core

import com.grayvines.roche.data.remote.BotChallengeException
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.ResponseTooLargeException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import uniffi.roche_core.ArticleFetchError as CoreArticleFetchError
import uniffi.roche_core.ArticleFetchErrorKind as CoreArticleFetchErrorKind
import uniffi.roche_core_ffi.FfiHttpHeader
import uniffi.roche_core_ffi.httpDetectBotChallengeProvider
import uniffi.roche_core_ffi.httpFormatBotChallengeMessage
import uniffi.roche_core_ffi.metadataClearFetchError
import uniffi.roche_core_ffi.metadataExtractFetchError
import uniffi.roche_core_ffi.metadataSetFetchError

internal const val MIN_HTTP_STATUS = 100
internal const val MAX_HTTP_STATUS = 599
internal const val METADATA_KEY_FETCH_ERROR = "fetch_error"

internal fun detectBotChallengeProvider(
    statusCode: Int,
    headers: Map<String, String>,
): String? {
    if (statusCode !in MIN_HTTP_STATUS..MAX_HTTP_STATUS || headers.isEmpty()) return null
    return httpDetectBotChallengeProvider(
        statusCode = statusCode.toUShort(),
        headers =
            headers.entries.map { (name, value) -> FfiHttpHeader(name = name, value = value) },
    )
}

internal fun formatBotChallengeMessage(provider: String?): String =
    httpFormatBotChallengeMessage(provider)

internal fun formatBotChallengeError(error: BotChallengeException): String =
    error.message?.takeIf { it.isNotBlank() } ?: formatBotChallengeMessage(error.provider)

internal fun extractEntryFetchError(metadataJson: String?): CoreArticleFetchError? =
    metadataJson?.takeIf { it.isNotBlank() }?.let(::metadataExtractFetchError)

internal fun setEntryFetchError(
    metadataJson: String?,
    error: CoreArticleFetchError,
): String = metadataSetFetchError(metadataJson, error)

internal fun clearEntryFetchError(metadataJson: String?): String =
    metadataClearFetchError(metadataJson)

internal fun createUnextractableFetchError(nowIso: String = nowUtcIso()): CoreArticleFetchError =
    CoreArticleFetchError(
        kind = CoreArticleFetchErrorKind.UNEXTRACTABLE,
        message = UNEXTRACTABLE_ARTICLE_MESSAGE,
        status = null,
        provider = null,
        at = nowIso,
    )

internal fun classifyArticleFetchError(
    error: Throwable,
    nowIso: String = nowUtcIso(),
): CoreArticleFetchError? =
    when (error) {
        is CancellationException,
        is IllegalArgumentException -> null
        is BotChallengeException ->
            CoreArticleFetchError(
                kind = CoreArticleFetchErrorKind.BOT_CHALLENGE,
                message = formatBotChallengeError(error),
                status =
                    error.statusCode.takeIf { it in MIN_HTTP_STATUS..MAX_HTTP_STATUS }?.toUShort(),
                provider = error.provider,
                at = nowIso,
            )
        is HttpStatusException ->
            CoreArticleFetchError(
                kind = CoreArticleFetchErrorKind.HTTP_STATUS,
                message = "Upstream server returned HTTP ${error.statusCode}",
                status =
                    error.statusCode.takeIf { it in MIN_HTTP_STATUS..MAX_HTTP_STATUS }?.toUShort(),
                provider = null,
                at = nowIso,
            )
        is ResponseTooLargeException ->
            CoreArticleFetchError(
                kind = CoreArticleFetchErrorKind.UNEXTRACTABLE,
                message = "Original article page exceeded maximum allowed size",
                status = null,
                provider = null,
                at = nowIso,
            )
        is SocketTimeoutException,
        is InterruptedIOException ->
            CoreArticleFetchError(
                kind = CoreArticleFetchErrorKind.TIMEOUT,
                message = "Timed out fetching original article",
                status = null,
                provider = null,
                at = nowIso,
            )
        else ->
            CoreArticleFetchError(
                kind = CoreArticleFetchErrorKind.NETWORK,
                message = "Unable to reach original article host",
                status = null,
                provider = null,
                at = nowIso,
            )
    }

internal fun formatArticleFetchFailureMessage(error: Throwable): String =
    when (error) {
        is BotChallengeException ->
            "Failed to fetch original article: ${formatBotChallengeError(error)}"
        is HttpStatusException ->
            "Failed to fetch original article: Upstream server returned HTTP ${error.statusCode}"
        is ResponseTooLargeException ->
            "Failed to fetch original article: Response exceeded maximum allowed size"
        is IllegalArgumentException ->
            "Failed to fetch original article: URL blocked by security policy"
        is SocketTimeoutException,
        is InterruptedIOException -> "Timed out fetching original article"
        else -> "Failed to fetch original article: Unable to reach upstream host"
    }

private const val UNEXTRACTABLE_ARTICLE_MESSAGE =
    "Could not extract readable article content from the original page"
