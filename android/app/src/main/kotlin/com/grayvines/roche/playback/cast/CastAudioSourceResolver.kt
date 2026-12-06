package com.grayvines.roche.playback.cast

import androidx.media3.common.MediaItem
import com.grayvines.roche.core.isHttpOrHttpsUrl
import com.grayvines.roche.data.remote.PublicUrlValidator
import java.net.URI
import java.util.Locale

internal const val EXTRA_CAST_REMOTE_AUDIO_URL = "com.grayvines.roche.cast.REMOTE_AUDIO_URL"
internal const val EXTRA_CAST_PUBLIC_ARTWORK_URL = "com.grayvines.roche.cast.PUBLIC_ARTWORK_URL"

internal object CastAudioSourceResolver {
    fun isValidPublicCastUrl(rawUrl: String?): Boolean {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty() || !isHttpOrHttpsUrl(trimmed)) return false
        return runCatching {
                PublicUrlValidator.ensurePublicUrlSyntax(trimmed)
                val parsed = URI.create(trimmed.replace(" ", "%20"))
                val scheme = parsed.scheme?.lowercase(Locale.ROOT)
                (scheme == "https" || scheme == "http") && !parsed.host.isNullOrBlank()
            }
            .getOrDefault(false)
    }

    fun resolvePublicAudioUrl(remoteAudioUrl: String?, fallbackSource: String?): String? {
        val preferred = remoteAudioUrl?.trim()?.takeIf(::isValidPublicCastUrl)
        if (preferred != null) return preferred
        return fallbackSource?.trim()?.takeIf(::isValidPublicCastUrl)
    }

    fun resolvePublicArtworkUrl(artworkUrl: String?): String? =
        artworkUrl?.trim()?.takeIf(::isValidPublicCastUrl)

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
