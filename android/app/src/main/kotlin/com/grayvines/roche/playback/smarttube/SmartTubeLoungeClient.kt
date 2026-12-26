package com.grayvines.roche.playback.smarttube

import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.PinnedPublicHttpTransport
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val SMARTTUBE_TOKEN_REFRESH_LEAD_MS = 5L * 60L * 1_000L
internal const val HEADER_LOUNGE_ID_TOKEN = "X-YouTube-LoungeId-Token"

private const val LOUNGE_BASE_URL = "https://www.youtube.com/api/lounge"
private const val GET_SCREEN_URL = "$LOUNGE_BASE_URL/pairing/get_screen"
private const val GET_TOKEN_BATCH_URL = "$LOUNGE_BASE_URL/pairing/get_lounge_token_batch"
private const val GET_AVAILABILITY_URL = "$LOUNGE_BASE_URL/pairing/get_screen_availability"
private const val BIND_URL = "$LOUNGE_BASE_URL/bc/bind"
private const val FORM_CONTENT_TYPE = "application/x-www-form-urlencoded; charset=UTF-8"
private const val HEADER_CONTENT_TYPE = "Content-Type"
private const val HEADER_ORIGIN = "Origin"
private const val HEADER_USER_AGENT = "User-Agent"
private const val YOUTUBE_ORIGIN = "https://www.youtube.com"
private const val ROCHE_LOUNGE_UA = "Mozilla/5.0 (Linux; Android 15) Roche/1.0"
private const val ROCHE_REMOTE_NAME = "Roche"
private const val HTTP_OK_MIN = 200
private const val HTTP_OK_MAX = 299
private const val HTTP_BAD_REQUEST = 400
private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_GONE = 410
private const val INITIAL_RID = 10_000
private const val MIN_VOLUME = 0
private const val MAX_VOLUME = 100
private const val MAX_PLAYBACK_SECONDS = 1_000_000.0
private const val LOUNGE_SECONDS_INT_EPSILON = 1e-6
private const val MAX_LOUNGE_RESPONSE_BYTES = 256 * 1024
private const val MAX_TV_NAME_CHARS = 120
private const val PARAM_LOUNGE_TOKEN = "lounge_token"

internal open class SmartTubeUserException(
    val userMessage: String,
    cause: Throwable? = null,
) : IOException(userMessage, cause)

internal class SmartTubeScreenDisconnectedException :
    SmartTubeUserException("TV is offline or disconnected")

internal fun sanitizeSmartTubeError(err: Throwable?, fallback: String): String =
    if (err is SmartTubeUserException) err.userMessage else fallback

internal fun sanitizeCustomTvName(raw: String?): String? =
    raw?.filterNot { it.isISOControl() }
        ?.trim()
        ?.take(MAX_TV_NAME_CHARS)
        ?.takeIf { it.isNotEmpty() }

private sealed interface BindSessionOutcome {
    data class Bound(
        val session: LoungeBindSession,
        val state: ParsedLoungeBindState,
    ) : BindSessionOutcome

    data object ScreenDisconnected : BindSessionOutcome

    data object RetryableAuthFailure : BindSessionOutcome
}

private sealed interface CommandSessionOutcome {
    data class Succeeded(val state: ParsedLoungeBindState) : CommandSessionOutcome

    data object ScreenDisconnected : CommandSessionOutcome

    data object RetryableAuthFailure : CommandSessionOutcome
}

internal data class LoungeCommandResult(
    val device: PairedSmartTubeDevice,
    val bindState: ParsedLoungeBindState,
)

internal class SmartTubeLoungeClient(
    private val transport: HttpTransport = PinnedPublicHttpTransport(maxRedirects = 0),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val clientId: String = "roche-${UUID.randomUUID()}",
) {
    private val sessionsByScreenId = ConcurrentHashMap<String, LoungeBindSession>()
    private val mutexesByScreenId = ConcurrentHashMap<String, Mutex>()

    private fun screenMutex(screenId: String): Mutex =
        mutexesByScreenId.computeIfAbsent(screenId) { Mutex() }

    suspend fun pairWithCode(
        pairingCode: String,
        customName: String? = null,
    ): PairedSmartTubeDevice {
        val normalized =
            SmartTubeLoungeParser.parsePairingCode(pairingCode)
                ?: throw SmartTubeUserException("Enter a valid 12-digit TV code")
        val response =
            postForm(url = GET_SCREEN_URL, formParams = mapOf("pairing_code" to normalized))
        ensureSuccessStatus(response, "TV linking failed")
        val parsed =
            SmartTubeLoungeParser.parseGetScreenResponse(response.body, nowMs = clockMs())
                ?: throw SmartTubeUserException("TV code was rejected or expired")
        val resolvedName = sanitizeCustomTvName(customName) ?: parsed.name
        return PairedSmartTubeDevice(
            id = "st-${parsed.screenId}",
            name = resolvedName,
            screenId = parsed.screenId,
            loungeToken = parsed.loungeToken,
            tokenExpiresAtMs = parsed.tokenExpiresAtMs,
        )
    }

    suspend fun refreshToken(device: PairedSmartTubeDevice): PairedSmartTubeDevice =
        screenMutex(device.screenId).withLock { refreshTokenLocked(device) }

    suspend fun checkAvailability(
        loungeToken: String,
        screenId: String? = null,
    ): Boolean {
        if (loungeToken.isBlank()) return false
        val response =
            postForm(
                url = GET_AVAILABILITY_URL,
                formParams = mapOf(PARAM_LOUNGE_TOKEN to loungeToken),
            )
        return response.statusCode in HTTP_OK_MIN..HTTP_OK_MAX &&
            SmartTubeLoungeParser.parseAvailabilityResponse(
                body = response.body,
                expectedScreenId = screenId,
            )
    }

    suspend fun checkAvailability(
        device: PairedSmartTubeDevice,
        onTokenRefreshed: (suspend (PairedSmartTubeDevice) -> Unit)? = null,
    ): Pair<PairedSmartTubeDevice, Boolean> =
        screenMutex(device.screenId).withLock {
            var effective = ensureFreshTokenLocked(device, onTokenRefreshed)
            var response =
                postForm(
                    url = GET_AVAILABILITY_URL,
                    formParams = mapOf(PARAM_LOUNGE_TOKEN to effective.loungeToken),
                )
            if (response.statusCode in RETRYABLE_AUTH_STATUS_CODES) {
                effective = refreshTokenLocked(effective)
                onTokenRefreshed?.invoke(effective)
                response =
                    postForm(
                        url = GET_AVAILABILITY_URL,
                        formParams = mapOf(PARAM_LOUNGE_TOKEN to effective.loungeToken),
                    )
            }
            val online =
                response.statusCode in HTTP_OK_MIN..HTTP_OK_MAX &&
                    SmartTubeLoungeParser.parseAvailabilityResponse(
                        body = response.body,
                        expectedScreenId = effective.screenId,
                    )
            effective to online
        }

    suspend fun fetchNowPlaying(
        device: PairedSmartTubeDevice,
        onTokenRefreshed: (suspend (PairedSmartTubeDevice) -> Unit)? = null,
    ): LoungeCommandResult =
        screenMutex(device.screenId).withLock {
            var effectiveDevice = ensureFreshTokenLocked(device, onTokenRefreshed)
            when (val firstBind = bindFreshSessionLocked(effectiveDevice)) {
                is BindSessionOutcome.Bound -> {
                    LoungeCommandResult(device = effectiveDevice, bindState = firstBind.state)
                }
                BindSessionOutcome.ScreenDisconnected -> {
                    LoungeCommandResult(
                        device = effectiveDevice,
                        bindState = ParsedLoungeBindState(screenDisconnected = true),
                    )
                }
                BindSessionOutcome.RetryableAuthFailure -> {
                    effectiveDevice = refreshTokenLocked(effectiveDevice)
                    onTokenRefreshed?.invoke(effectiveDevice)
                    retryFetchNowPlayingLocked(effectiveDevice)
                }
            }
        }

    private suspend fun retryFetchNowPlayingLocked(
        device: PairedSmartTubeDevice
    ): LoungeCommandResult =
        when (val retryBind = bindFreshSessionLocked(device)) {
            is BindSessionOutcome.Bound ->
                LoungeCommandResult(device = device, bindState = retryBind.state)
            BindSessionOutcome.ScreenDisconnected ->
                LoungeCommandResult(
                    device = device,
                    bindState = ParsedLoungeBindState(screenDisconnected = true),
                )
            BindSessionOutcome.RetryableAuthFailure ->
                throw SmartTubeUserException("Could not reach TV")
        }

    suspend fun bindAndSendCommand(
        device: PairedSmartTubeDevice,
        command: String,
        params: Map<String, String> = emptyMap(),
        onTokenRefreshed: (suspend (PairedSmartTubeDevice) -> Unit)? = null,
    ): LoungeCommandResult =
        screenMutex(device.screenId).withLock {
            var effectiveDevice = ensureFreshTokenLocked(device, onTokenRefreshed)
            when (
                val firstAttempt = executeCommandOnSessionLocked(effectiveDevice, command, params)
            ) {
                is CommandSessionOutcome.Succeeded -> {
                    LoungeCommandResult(device = effectiveDevice, bindState = firstAttempt.state)
                }
                CommandSessionOutcome.ScreenDisconnected -> {
                    throw SmartTubeScreenDisconnectedException()
                }
                CommandSessionOutcome.RetryableAuthFailure -> {
                    effectiveDevice = refreshTokenLocked(effectiveDevice)
                    onTokenRefreshed?.invoke(effectiveDevice)
                    retryCommandLocked(effectiveDevice, command, params)
                }
            }
        }

    private suspend fun retryCommandLocked(
        device: PairedSmartTubeDevice,
        command: String,
        params: Map<String, String>,
    ): LoungeCommandResult =
        when (val retryAttempt = executeCommandOnSessionLocked(device, command, params)) {
            is CommandSessionOutcome.Succeeded -> {
                LoungeCommandResult(device = device, bindState = retryAttempt.state)
            }
            CommandSessionOutcome.ScreenDisconnected -> {
                throw SmartTubeScreenDisconnectedException()
            }
            CommandSessionOutcome.RetryableAuthFailure -> {
                sessionsByScreenId.remove(device.screenId)
                throw SmartTubeUserException("TV could not run command")
            }
        }

    suspend fun clearSession(screenId: String) {
        screenMutex(screenId).withLock { sessionsByScreenId.remove(screenId) }
    }

    private suspend fun refreshTokenLocked(device: PairedSmartTubeDevice): PairedSmartTubeDevice {
        sessionsByScreenId.remove(device.screenId)
        val response =
            postForm(
                url = GET_TOKEN_BATCH_URL,
                formParams = mapOf("screen_ids" to device.screenId),
            )
        ensureSuccessStatus(response, "Could not refresh TV session")
        val refreshed =
            SmartTubeLoungeParser.parseLoungeTokenBatchResponse(
                body = response.body,
                expectedScreenId = device.screenId,
                nowMs = clockMs(),
            ) ?: throw SmartTubeUserException("TV is no longer linked")
        return device.copy(
            loungeToken = refreshed.loungeToken,
            tokenExpiresAtMs = refreshed.tokenExpiresAtMs,
        )
    }

    private suspend fun ensureFreshTokenLocked(
        device: PairedSmartTubeDevice,
        onTokenRefreshed: (suspend (PairedSmartTubeDevice) -> Unit)?,
    ): PairedSmartTubeDevice {
        val now = clockMs()
        val needsRefresh =
            device.loungeToken.isBlank() ||
                device.tokenExpiresAtMs - now < SMARTTUBE_TOKEN_REFRESH_LEAD_MS
        if (!needsRefresh) return device
        val refreshed = refreshTokenLocked(device)
        onTokenRefreshed?.invoke(refreshed)
        return refreshed
    }

    private suspend fun executeCommandOnSessionLocked(
        device: PairedSmartTubeDevice,
        command: String,
        params: Map<String, String>,
    ): CommandSessionOutcome {
        val cached = sessionsByScreenId[device.screenId]
        val session =
            if (cached != null) {
                cached
            } else {
                when (val bound = bindFreshSessionLocked(device)) {
                    is BindSessionOutcome.Bound -> bound.session
                    BindSessionOutcome.ScreenDisconnected ->
                        return CommandSessionOutcome.ScreenDisconnected
                    BindSessionOutcome.RetryableAuthFailure ->
                        return CommandSessionOutcome.RetryableAuthFailure
                }
            }
        return postCommandOnBoundSessionLocked(device, session, command, params)
    }

    private suspend fun postCommandOnBoundSessionLocked(
        device: PairedSmartTubeDevice,
        session: LoungeBindSession,
        command: String,
        params: Map<String, String>,
    ): CommandSessionOutcome {
        val query = buildBoundQueryParams(clientId, session, session.peekRid())
        val form = buildCommandForm(session.peekOfs(), command, params)
        val response =
            postForm(
                url = "$BIND_URL?$query",
                formParams = form,
                loungeTokenHeader = device.loungeToken,
            )
        if (response.statusCode in RETRYABLE_AUTH_STATUS_CODES) {
            sessionsByScreenId.remove(device.screenId)
            return CommandSessionOutcome.RetryableAuthFailure
        }
        ensureSuccessStatus(response, "TV command failed")
        val parsed = SmartTubeLoungeParser.parseLoungeBindChunks(response.body)
        return if (parsed.screenDisconnected) {
            sessionsByScreenId.remove(device.screenId)
            CommandSessionOutcome.ScreenDisconnected
        } else {
            session.commitCommand(newSid = parsed.sid, newGSessionId = parsed.gSessionId)
            CommandSessionOutcome.Succeeded(parsed)
        }
    }

    private suspend fun bindFreshSessionLocked(device: PairedSmartTubeDevice): BindSessionOutcome {
        val query = buildInitialBindQueryParams(clientId, INITIAL_RID)
        val response =
            postForm(
                url = "$BIND_URL?$query",
                formParams = mapOf("count" to "0"),
                loungeTokenHeader = device.loungeToken,
            )
        if (response.statusCode in RETRYABLE_AUTH_STATUS_CODES) {
            sessionsByScreenId.remove(device.screenId)
            return BindSessionOutcome.RetryableAuthFailure
        }
        ensureSuccessStatus(response, "Could not connect to TV")
        val parsed = SmartTubeLoungeParser.parseLoungeBindChunks(response.body)
        if (parsed.screenDisconnected) {
            sessionsByScreenId.remove(device.screenId)
            return BindSessionOutcome.ScreenDisconnected
        }
        val sid = parsed.sid
        val gSessionId = parsed.gSessionId
        return if (sid != null && gSessionId != null) {
            val session = LoungeBindSession(sid = sid, gSessionId = gSessionId)
            sessionsByScreenId[device.screenId] = session
            BindSessionOutcome.Bound(session, parsed)
        } else {
            sessionsByScreenId.remove(device.screenId)
            BindSessionOutcome.RetryableAuthFailure
        }
    }

    private suspend fun postForm(
        url: String,
        formParams: Map<String, String>,
        loungeTokenHeader: String? = null,
    ): HttpResponse {
        val headers = buildMap {
            put(HEADER_CONTENT_TYPE, FORM_CONTENT_TYPE)
            put(HEADER_ORIGIN, YOUTUBE_ORIGIN)
            put(HEADER_USER_AGENT, ROCHE_LOUNGE_UA)
            if (!loungeTokenHeader.isNullOrBlank()) {
                put(HEADER_LOUNGE_ID_TOKEN, loungeTokenHeader)
            }
        }
        return transport.execute(
            HttpRequest(
                method = "POST",
                url = url,
                headers = headers,
                body = encodeFormBody(formParams),
                requirePublicIp = true,
                maxResponseBytes = MAX_LOUNGE_RESPONSE_BYTES,
            )
        )
    }

    companion object {
        internal const val CMD_SET_PLAYLIST = "setPlaylist"
        internal const val CMD_ADD_VIDEO = "addVideo"
        internal const val CMD_PLAY = "play"
        internal const val CMD_PAUSE = "pause"
        internal const val CMD_SEEK_TO = "seekTo"
        internal const val CMD_STOP_VIDEO = "stopVideo"
        internal const val CMD_SET_VOLUME = "setVolume"

        private val RETRYABLE_AUTH_STATUS_CODES =
            setOf(HTTP_BAD_REQUEST, HTTP_UNAUTHORIZED, HTTP_GONE)

        internal fun setPlaylistParams(videoId: String, startSeconds: Double): Map<String, String> =
            linkedMapOf(
                "videoId" to videoId,
                "videoIds" to videoId,
                "currentTime" to formatLoungeSeconds(startSeconds),
                "currentIndex" to "0",
                "listId" to "",
            )

        internal fun seekToParams(seconds: Double): Map<String, String> =
            mapOf("newTime" to formatLoungeSeconds(seconds))

        internal fun setVolumeParams(volume: Int): Map<String, String> =
            mapOf("volume" to volume.coerceIn(MIN_VOLUME, MAX_VOLUME).toString())

        internal fun formatLoungeSeconds(seconds: Double): String {
            val clamped =
                if (seconds.isFinite() && seconds > 0.0) {
                    seconds.coerceAtMost(MAX_PLAYBACK_SECONDS)
                } else {
                    0.0
                }
            val roundedLong = clamped.roundToLong()
            return if (abs(clamped - roundedLong.toDouble()) < LOUNGE_SECONDS_INT_EPSILON) {
                roundedLong.toString()
            } else {
                String.format(Locale.US, "%.2f", clamped).trimEnd('0').trimEnd('.')
            }
        }
    }
}

internal class LoungeBindSession(sid: String, gSessionId: String) {
    @Volatile
    var sid: String = sid
        private set

    @Volatile
    var gSessionId: String = gSessionId
        private set

    private var rid: Int = INITIAL_RID + 1
    private var ofs: Int = 0

    @Synchronized fun peekRid(): Int = rid

    @Synchronized fun peekOfs(): Int = ofs

    @Synchronized
    fun commitCommand(newSid: String? = null, newGSessionId: String? = null) {
        rid++
        ofs++
        if (!newSid.isNullOrBlank()) sid = newSid
        if (!newGSessionId.isNullOrBlank()) gSessionId = newGSessionId
    }

    override fun toString(): String = "LoungeBindSession(sid=<redacted>, gSessionId=<redacted>)"
}

internal fun buildInitialBindQueryParams(clientId: String, rid: Int): String =
    encodeFormBody(
        linkedMapOf(
            "device" to "REMOTE_CONTROL",
            "id" to clientId,
            "name" to ROCHE_REMOTE_NAME,
            "mdx-version" to "3",
            "VER" to "8",
            "v" to "2",
            "t" to "1",
            "ui" to "1",
            "RID" to rid.toString(),
            "CVER" to "1",
            "app" to "youtube-desktop",
        )
    )

internal fun buildBoundQueryParams(
    clientId: String,
    session: LoungeBindSession,
    rid: Int,
): String =
    encodeFormBody(
        linkedMapOf(
            "device" to "REMOTE_CONTROL",
            "id" to clientId,
            "name" to ROCHE_REMOTE_NAME,
            "mdx-version" to "3",
            "VER" to "8",
            "v" to "2",
            "t" to "1",
            "SID" to session.sid,
            "RID" to rid.toString(),
            "gsessionid" to session.gSessionId,
            "CVER" to "1",
            "app" to "youtube-desktop",
        )
    )

internal fun buildCommandForm(
    ofs: Int,
    command: String,
    params: Map<String, String>,
): Map<String, String> =
    linkedMapOf<String, String>().apply {
        put("count", "1")
        put("ofs", ofs.toString())
        put("req0__sc", command)
        params.forEach { (key, value) -> put("req0_$key", value) }
    }

internal fun ensureSuccessStatus(response: HttpResponse, prefix: String) {
    if (response.statusCode !in HTTP_OK_MIN..HTTP_OK_MAX) {
        throw SmartTubeUserException("$prefix (HTTP ${response.statusCode})")
    }
}

internal fun encodeFormBody(params: Map<String, String>): String =
    params.entries.joinToString("&") { (key, value) -> "${urlEncode(key)}=${urlEncode(value)}" }

private fun urlEncode(value: String): String =
    URLEncoder.encode(value, StandardCharsets.UTF_8.name())
