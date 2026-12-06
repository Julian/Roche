@file:Suppress("StringLiteralDuplication")

package com.grayvines.roche.playback.cast

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class CastAudioSourceResolverTest {
    @Test
    fun `prefers public remoteAudioUrl over cached local file path`() {
        val resolved =
            CastAudioSourceResolver.resolvePublicAudioUrl(
                remoteAudioUrl = "https://cdn.example.com/episodes/ep42.mp3",
                fallbackSource = "/data/user/0/com.grayvines.roche/files/offline_media/ep42.mp3",
            )
        assertEquals("https://cdn.example.com/episodes/ep42.mp3", resolved)
    }

    @Test
    fun `falls back to public fallbackSource when remoteAudioUrl is null and rejects local or private URLs`() {
        assertEquals(
            "https://media.example.org/show/ep1.m4a",
            CastAudioSourceResolver.resolvePublicAudioUrl(
                remoteAudioUrl = null,
                fallbackSource = "https://media.example.org/show/ep1.m4a",
            ),
        )
        assertNull(
            CastAudioSourceResolver.resolvePublicAudioUrl(
                remoteAudioUrl = null,
                fallbackSource = "/data/user/0/com.grayvines.roche/files/offline_media/ep1.mp3",
            )
        )
        assertNull(
            CastAudioSourceResolver.resolvePublicAudioUrl(
                remoteAudioUrl = "file:///storage/emulated/0/podcast.mp3",
                fallbackSource = "content://com.grayvines.roche/audio/1",
            )
        )
        assertNull(
            CastAudioSourceResolver.resolvePublicAudioUrl(
                remoteAudioUrl = "http://127.0.0.1/ep.mp3",
                fallbackSource = "http://192.168.1.20/ep.mp3",
            )
        )
        assertNull(
            CastAudioSourceResolver.resolvePublicAudioUrl(
                remoteAudioUrl = "https://user:pass@cdn.example.com/ep.mp3",
                fallbackSource = null,
            )
        )
    }

    @Test
    fun `resolvePublicArtworkUrl accepts public HTTP(S) URLs and rejects local IDs`() {
        assertEquals(
            "https://img.example.com/cover.jpg",
            CastAudioSourceResolver.resolvePublicArtworkUrl("https://img.example.com/cover.jpg"),
        )
        assertNull(CastAudioSourceResolver.resolvePublicArtworkUrl("media-uuid-1234"))
        assertNull(CastAudioSourceResolver.resolvePublicArtworkUrl("/data/cache/cover.jpg"))
        assertNull(CastAudioSourceResolver.resolvePublicArtworkUrl("http://localhost/cover.jpg"))
    }

    @Test
    fun `inferAudioMimeType maps common podcast audio extensions`() {
        assertEquals(
            "audio/mpeg",
            CastAudioSourceResolver.inferAudioMimeType("https://cdn.example.com/ep.mp3?token=1"),
        )
        assertEquals(
            "audio/mp4",
            CastAudioSourceResolver.inferAudioMimeType("https://cdn.example.com/ep.m4a"),
        )
        assertEquals(
            "audio/aac",
            CastAudioSourceResolver.inferAudioMimeType("https://cdn.example.com/ep.aac"),
        )
        assertEquals(
            "audio/ogg",
            CastAudioSourceResolver.inferAudioMimeType("https://cdn.example.com/ep.ogg"),
        )
        assertEquals(
            "audio/opus",
            CastAudioSourceResolver.inferAudioMimeType("https://cdn.example.com/ep.opus"),
        )
        assertEquals(
            "audio/flac",
            CastAudioSourceResolver.inferAudioMimeType("https://cdn.example.com/ep.flac"),
        )
        assertEquals(
            "audio/mpeg",
            CastAudioSourceResolver.inferAudioMimeType("https://cdn.example.com/stream/12345"),
        )
    }
}
