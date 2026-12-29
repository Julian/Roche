package com.grayvines.roche.playback.cast

import android.os.Bundle
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.cast.DefaultMediaItemConverter
import androidx.media3.cast.MediaItemConverter
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaMetadata as CastMediaMetadata
import com.google.android.gms.cast.MediaQueueItem
import com.google.android.gms.common.images.WebImage
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.core.stripInlineMathDelimiters
import kotlinx.serialization.Serializable
import org.json.JSONObject

@Serializable
internal data class RocheCastCustomPayload(
    val mediaId: String? = null,
    val remoteAudioUrl: String? = null,
    val publicArtworkUrl: String? = null,
)

internal fun encodeCastCustomJson(payload: RocheCastCustomPayload): String =
    coreJson.encodeToString(
        RocheCastCustomPayload(
            mediaId = payload.mediaId?.takeIf { it.isNotBlank() },
            remoteAudioUrl = payload.remoteAudioUrl?.takeIf { it.isNotBlank() },
            publicArtworkUrl = payload.publicArtworkUrl?.takeIf { it.isNotBlank() },
        )
    )

internal fun decodeCastCustomJson(rawJson: String?): RocheCastCustomPayload {
    if (rawJson.isNullOrBlank()) return RocheCastCustomPayload()
    val parsed = runCatching {
        coreJson.decodeFromString<RocheCastCustomPayload>(rawJson)
    }
        .getOrElse { RocheCastCustomPayload() }
    return RocheCastCustomPayload(
        mediaId = parsed.mediaId?.takeIf { it.isNotBlank() },
        remoteAudioUrl = parsed.remoteAudioUrl?.takeIf { it.isNotBlank() },
        publicArtworkUrl = parsed.publicArtworkUrl?.takeIf { it.isNotBlank() },
    )
}

internal fun buildCastCustomData(payload: RocheCastCustomPayload): JSONObject =
    JSONObject(encodeCastCustomJson(payload))

internal fun parseCastCustomData(customData: JSONObject?): RocheCastCustomPayload =
    decodeCastCustomJson(customData?.toString())

internal fun applyCastPayloadToMediaItem(
    base: MediaItem,
    payload: RocheCastCustomPayload,
): MediaItem {
    val extras = runCatching {
        Bundle().apply {
            payload.remoteAudioUrl?.let { putString(EXTRA_CAST_REMOTE_AUDIO_URL, it) }
            payload.publicArtworkUrl?.let { putString(EXTRA_CAST_PUBLIC_ARTWORK_URL, it) }
        }
    }
        .getOrNull()
    val builder = base.buildUpon()
    if (!payload.mediaId.isNullOrBlank()) {
        builder.setMediaId(payload.mediaId)
    }
    if (extras != null && (payload.remoteAudioUrl != null || payload.publicArtworkUrl != null)) {
        builder.setMediaMetadata(base.mediaMetadata.buildUpon().setExtras(extras).build())
        builder.setRequestMetadata(base.requestMetadata.buildUpon().setExtras(extras).build())
    }
    return builder.build()
}

/**
 * Converts Roche podcast [MediaItem]s into Google Cast [MediaQueueItem]s using only validated
 * public HTTP(S) audio and artwork URLs, preserving `mediaId` and public URL extras via
 * `MediaQueueItem.customData` so `RemoteCastPlayer` round-trips retain episode identity.
 */
@OptIn(UnstableApi::class)
internal class RocheCastMediaItemConverter(
    private val fallback: MediaItemConverter = DefaultMediaItemConverter()
) : MediaItemConverter {
    override fun toMediaQueueItem(mediaItem: MediaItem): MediaQueueItem {
        val publicUrl =
            CastAudioSourceResolver.resolveMediaItemCastUrl(mediaItem)
                ?: throw IllegalArgumentException("Podcast episode has no public URL for Cast")
        val publicArtworkUrl = CastAudioSourceResolver.resolveMediaItemArtworkUrl(mediaItem)
        val metadata = mediaItem.mediaMetadata
        val title =
            metadata.title?.toString()?.let(::stripInlineMathDelimiters)?.takeIf { it.isNotBlank() }
                ?: metadata.displayTitle?.toString()?.let(::stripInlineMathDelimiters)?.takeIf {
                    it.isNotBlank()
                }
                ?: DEFAULT_EPISODE_TITLE
        val podcastTitle =
            metadata.artist?.toString()?.let(::stripInlineMathDelimiters)?.takeIf {
                it.isNotBlank()
            }
                ?: metadata.albumTitle?.toString()?.let(::stripInlineMathDelimiters)?.takeIf {
                    it.isNotBlank()
                }
                ?: DEFAULT_PODCAST_TITLE
        val castMetadata =
            CastMediaMetadata(CastMediaMetadata.MEDIA_TYPE_MUSIC_TRACK).apply {
                putString(CastMediaMetadata.KEY_TITLE, title)
                putString(CastMediaMetadata.KEY_ARTIST, podcastTitle)
                putString(CastMediaMetadata.KEY_ALBUM_TITLE, podcastTitle)
                publicArtworkUrl?.let { addImage(WebImage(it.toUri())) }
            }
        val customData =
            buildCastCustomData(
                RocheCastCustomPayload(
                    mediaId = mediaItem.mediaId.takeIf { it.isNotBlank() },
                    remoteAudioUrl = publicUrl,
                    publicArtworkUrl = publicArtworkUrl,
                )
            )
        val mediaInfo =
            MediaInfo.Builder(publicUrl)
                .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
                .setContentType(CastAudioSourceResolver.inferAudioMimeType(publicUrl))
                .setMetadata(castMetadata)
                .setCustomData(customData)
                .build()
        return MediaQueueItem.Builder(mediaInfo).setCustomData(customData).build()
    }

    override fun toMediaItem(mediaQueueItem: MediaQueueItem): MediaItem {
        val base = fallback.toMediaItem(mediaQueueItem)
        val payload = parseCastCustomData(mediaQueueItem.customData)
        return applyCastPayloadToMediaItem(base, payload)
    }

    private companion object {
        const val DEFAULT_EPISODE_TITLE = "Podcast Episode"
        const val DEFAULT_PODCAST_TITLE = "Roche Podcasts"
    }
}
