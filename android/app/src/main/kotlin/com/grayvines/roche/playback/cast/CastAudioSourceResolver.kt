package com.grayvines.roche.playback.cast

import androidx.media3.common.MediaItem
import com.grayvines.roche.core.isHttpOrHttpsUrl
import com.grayvines.roche.data.remote.validatePublicHttpTarget
import com.grayvines.roche.model.InboxEntry
import java.util.Locale

internal const val EXTRA_CAST_REMOTE_AUDIO_URL = "com.grayvines.roche.cast.REMOTE_AUDIO_URL"
internal const val EXTRA_CAST_PUBLIC_ARTWORK_URL = "com.grayvines.roche.cast.PUBLIC_ARTWORK_URL"

internal object CastAudioSourceResolver {
    fun canonicalizePublicCastUrl(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank() || !isHttpOrHttpsUrl(rawUrl.trim())) return null
        return runCatching { validatePublicHttpTarget(rawUrl).canonicalUrl }.getOrNull()
    }

    fun isValidPublicCastUrl(rawUrl: String?): Boolean = canonicalizePublicCastUrl(rawUrl) != null

    fun resolvePublicAudioUrl(remoteAudioUrl: String?, fallbackSource: String?): String? =
        canonicalizePublicCastUrl(remoteAudioUrl) ?: canonicalizePublicCastUrl(fallbackSource)

    fun resolveEntryPublicAudioUrl(entry: InboxEntry): String? =
        resolvePublicAudioUrl(
            remoteAudioUrl =
                entry.audioUrl?.takeIf { it.isNotBlank() }
                    ?: entry.videoUrl?.takeIf { entry.isPodcastEpisode && it.isNotBlank() },
            fallbackSource = entry.url,
        )

    fun resolvePublicArtworkUrl(artworkUrl: String?): String? =
        canonicalizePublicCastUrl(artworkUrl)

    fun resolveMediaItemCastUrl(mediaItem: MediaItem): String? {
        val extraUrl =
            mediaItem.mediaMetadata.extras?.getString(EXTRA_CAST_REMOTE_AUDIO_URL)
                ?: mediaItem.requestMetadata.extras?.getString(EXTRA_CAST_REMOTE_AUDIO_URL)
        val localUri =
            mediaItem.localConfiguration?.uri?.toString()
                ?: mediaItem.requestMetadata.mediaUri?.toString()
        return resolvePublicAudioUrl(remoteAudioUrl = extraUrl, fallbackSource = localUri)
    }

    fun resolveMediaItemArtworkUrl(mediaItem: MediaItem): String? {
        val extraArtwork =
            mediaItem.mediaMetadata.extras?.getString(EXTRA_CAST_PUBLIC_ARTWORK_URL)
                ?: mediaItem.requestMetadata.extras?.getString(EXTRA_CAST_PUBLIC_ARTWORK_URL)
                ?: mediaItem.mediaMetadata.artworkUri?.toString()
        return resolvePublicArtworkUrl(extraArtwork)
    }

    fun inferAudioMimeType(url: String): String {
        val cleanPath = url.trim().substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return when {
            cleanPath.endsWith(".m4a") ||
                cleanPath.endsWith(".mp4") ||
                cleanPath.endsWith(".m4b") -> "audio/mp4"
            cleanPath.endsWith(".aac") -> "audio/aac"
            cleanPath.endsWith(".ogg") || cleanPath.endsWith(".oga") -> "audio/ogg"
            cleanPath.endsWith(".opus") -> "audio/opus"
            cleanPath.endsWith(".wav") -> "audio/wav"
            cleanPath.endsWith(".flac") -> "audio/flac"
            else -> "audio/mpeg"
        }
    }
}
