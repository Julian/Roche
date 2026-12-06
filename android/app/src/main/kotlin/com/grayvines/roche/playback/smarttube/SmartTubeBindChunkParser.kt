package com.grayvines.roche.playback.smarttube

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

private const val MIN_VOLUME = 0
private const val MAX_VOLUME = 100
private const val STATE_PLAYING = 1
private const val STATE_PAUSED = 2
private const val STATE_BUFFERING = 3

private data class ChunkScanResult(val array: JsonArray?, val nextIndex: Int)

internal fun parseSmartTubeBindChunks(body: String): ParsedLoungeBindState =
    extractJsonArrayChunks(body).fold(ParsedLoungeBindState(), ::applyOuterChunkArray)

private fun extractJsonArrayChunks(body: String): List<JsonArray> {
    val chunks = mutableListOf<JsonArray>()
    var cursor = skipWhitespace(body, 0)
    while (cursor < body.length) {
        val scanned =
            tryReadLengthPrefixedChunk(body, cursor) ?: tryReadBracketedChunk(body, cursor)
        if (scanned != null) {
            scanned.array?.let(chunks::add)
            cursor = skipWhitespace(body, scanned.nextIndex)
        } else {
            val newline = body.indexOf('\n', cursor)
            cursor = if (newline < 0) body.length else skipWhitespace(body, newline + 1)
        }
    }
    return chunks
}

private fun tryReadLengthPrefixedChunk(body: String, start: Int): ChunkScanResult? {
    if (!body[start].isDigit()) return null
    val newlineIdx = body.indexOf('\n', start)
    if (newlineIdx <= start) return null
    val declaredLen = body.substring(start, newlineIdx).trim().toIntOrNull() ?: return null
    if (declaredLen <= 0) return null
    val payloadStart = newlineIdx + 1
    if (payloadStart >= body.length) return null
    val endIdx = (payloadStart + declaredLen).coerceAtMost(body.length)
    val parsed = parseJsonArrayOrNull(body.substring(payloadStart, endIdx).trim())
    return if (parsed != null) {
        ChunkScanResult(array = parsed, nextIndex = endIdx)
    } else {
        tryReadBracketedChunk(body, payloadStart)
    }
}

private fun tryReadBracketedChunk(body: String, start: Int): ChunkScanResult? {
    val openIdx = skipWhitespace(body, start)
    if (openIdx >= body.length || body[openIdx] != '[') return null
    val closeIdx = findMatchingBracket(body, openIdx) ?: return null
    val slice = body.substring(openIdx, closeIdx + 1)
    return ChunkScanResult(array = parseJsonArrayOrNull(slice), nextIndex = closeIdx + 1)
}

private fun applyOuterChunkArray(
    initial: ParsedLoungeBindState,
    outer: JsonArray,
): ParsedLoungeBindState =
    outer.fold(initial) { current, entry ->
        val eventArray = entry.asJsonArrayOrNull()?.getOrNull(1)?.asJsonArrayOrNull()
        val eventType = eventArray?.getOrNull(0)?.asStringOrNull()
        if (eventArray != null && eventType != null) {
            applyBindEvent(current, eventType, eventArray)
        } else {
            current
        }
    }

private fun applyBindEvent(
    current: ParsedLoungeBindState,
    eventType: String,
    eventArray: JsonArray,
): ParsedLoungeBindState =
    when (eventType) {
        "c" -> current.copy(sid = eventArray.getOrNull(1)?.asStringOrNull() ?: current.sid)
        "S" ->
            current.copy(
                gSessionId = eventArray.getOrNull(1)?.asStringOrNull() ?: current.gSessionId
            )
        "nowPlaying" ->
            applyPlaybackPayload(
                current = current,
                payload = eventArray.getOrNull(1)?.asJsonObjectOrNull(),
                isNowPlayingEvent = true,
            )
        "onStateChange" ->
            applyPlaybackPayload(
                current = current,
                payload = eventArray.getOrNull(1)?.asJsonObjectOrNull(),
                isNowPlayingEvent = false,
            )
        "onVolumeChanged" ->
            applyVolumePayload(current, eventArray.getOrNull(1)?.asJsonObjectOrNull())
        "loungeScreenDisconnected" -> current.copy(screenDisconnected = true)
        else -> current
    }

private fun applyPlaybackPayload(
    current: ParsedLoungeBindState,
    payload: JsonObject?,
    isNowPlayingEvent: Boolean,
): ParsedLoungeBindState {
    if (payload == null) return current
    val incomingVideoId = payload.stringField("videoId")
    val incomingStateCode = payload.intField("state")
    if (isNowPlayingEvent && payload.isEmpty()) {
        return current.copy(
            videoId = null,
            currentTimeSec = 0.0,
            durationSec = 0.0,
            playerStatus = SmartTubePlayerStatus.IDLE,
            playbackCleared = true,
        )
    }
    if (isNowPlayingEvent && incomingVideoId == null && incomingStateCode == null) {
        return current.copy(
            videoId = null,
            currentTimeSec = 0.0,
            durationSec = 0.0,
            playerStatus = SmartTubePlayerStatus.IDLE,
            playbackCleared = true,
        )
    }
    return current.copy(
        videoId = incomingVideoId ?: current.videoId,
        currentTimeSec = payload.doubleField("currentTime") ?: current.currentTimeSec,
        durationSec = payload.doubleField("duration") ?: current.durationSec,
        playerStatus = incomingStateCode?.let(::mapLoungePlayerState) ?: current.playerStatus,
        playbackCleared = false,
    )
}

private fun applyVolumePayload(
    current: ParsedLoungeBindState,
    payload: JsonObject?,
): ParsedLoungeBindState {
    val vol = payload?.intField("volume")?.coerceIn(MIN_VOLUME, MAX_VOLUME) ?: return current
    return current.copy(volume = vol)
}

private fun mapLoungePlayerState(code: Int): SmartTubePlayerStatus =
    when (code) {
        STATE_PLAYING -> SmartTubePlayerStatus.PLAYING
        STATE_PAUSED -> SmartTubePlayerStatus.PAUSED
        STATE_BUFFERING -> SmartTubePlayerStatus.BUFFERING
        else -> SmartTubePlayerStatus.IDLE
    }

private fun skipWhitespace(text: String, start: Int): Int {
    var idx = start
    while (idx < text.length && text[idx].isWhitespace()) {
        idx++
    }
    return idx
}

private fun findMatchingBracket(text: String, openIdx: Int): Int? {
    var depth = 0
    var idx = openIdx
    while (idx < text.length) {
        val ch = text[idx]
        if (ch == '"') {
            idx = skipJsonStringLiteral(text, idx)
        } else {
            depth += if (ch == '[') 1 else if (ch == ']') -1 else 0
            if (depth == 0) return idx
            idx++
        }
    }
    return null
}

private fun skipJsonStringLiteral(text: String, quoteIdx: Int): Int {
    var idx = quoteIdx + 1
    var escaped = false
    while (idx < text.length) {
        val ch = text[idx]
        idx++
        if (escaped) {
            escaped = false
        } else if (ch == '\\') {
            escaped = true
        } else if (ch == '"') {
            return idx
        }
    }
    return text.length
}
