package com.grayvines.roche.playback.cast

import com.grayvines.roche.ui.shell.shouldShowExternalCastBar
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CastBusyAndRemoteMediaTest {
    @Test
    fun `resolveBusyAppStatus prefers authoritative mDNS rs and filters generic idle descriptions`() {
        // Authoritative mDNS rs wins over generic route description
        assertEquals("YouTube", resolveBusyAppStatus("YouTube", "Google Cast"))
        assertEquals("Spotify", resolveBusyAppStatus("Casting Spotify", "Smart TV"))
        assertEquals(
            "Default Media Receiver",
            resolveBusyAppStatus("Default Media Receiver", "Google Cast"),
        )
        assertTrue(isDefaultMediaReceiverStatus("Default Media Receiver"))
        assertFalse(isDefaultMediaReceiverStatus("YouTube"))

        // Explicit empty or Backdrop mDNS rs confirms device is idle even if description is present
        assertNull(resolveBusyAppStatus("", "Smart TV"))
        assertNull(resolveBusyAppStatus("Backdrop", "Google Cast"))
        assertNull(resolveBusyAppStatus("Ambient Mode", "Something"))

        // Without mDNS, generic device-type route descriptions are treated as idle
        assertNull(resolveBusyAppStatus(null, null))
        assertNull(resolveBusyAppStatus(null, "Google Cast"))
        assertNull(resolveBusyAppStatus(null, "Chromecast"))
        assertNull(resolveBusyAppStatus(null, "Smart TV"))
        assertNull(resolveBusyAppStatus(null, "Speaker group"))
        assertNull(resolveBusyAppStatus(null, "Ready to cast"))

        // Without mDNS, non-generic active app descriptions are flagged as busy
        assertEquals("Netflix", resolveBusyAppStatus(null, "Casting Netflix"))
        assertEquals("Spotify", resolveBusyAppStatus(null, "Spotify"))
    }

    @Test
    fun `normalizeCastDeviceId strips hyphens and normalizes case`() {
        assertEquals("abcdef012345", normalizeCastDeviceId("AB-CD-EF-012345"))
        assertNull(normalizeCastDeviceId("   "))
        assertNull(normalizeCastDeviceId(null))
    }

    @Test
    fun `hasConflictingRemoteMedia detects differing active Cast media and allows matching episode`() {
        assertFalse(
            CastHandoffLogic.hasConflictingRemoteMedia(
                localMediaId = "ep-1",
                localRemoteAudioUrl = "https://cdn.example/ep1.mp3",
                remoteMediaId = "ep-other",
                remoteContentId = "https://cdn.example/other.mp3",
                remoteHasActiveMedia = false,
            )
        )
        assertFalse(
            CastHandoffLogic.hasConflictingRemoteMedia(
                localMediaId = "ep-1",
                localRemoteAudioUrl = "https://cdn.example/ep1.mp3",
                remoteMediaId = "ep-1",
                remoteContentId = "https://cdn.example/other-cdn.mp3",
                remoteHasActiveMedia = true,
            )
        )
        assertFalse(
            CastHandoffLogic.hasConflictingRemoteMedia(
                localMediaId = "ep-1",
                localRemoteAudioUrl = "https://cdn.example/ep1.mp3",
                remoteMediaId = null,
                remoteContentId = "https://cdn.example/ep1.mp3",
                remoteHasActiveMedia = true,
            )
        )
        assertTrue(
            CastHandoffLogic.hasConflictingRemoteMedia(
                localMediaId = "ep-1",
                localRemoteAudioUrl = "https://cdn.example/ep1.mp3",
                remoteMediaId = "ep-2",
                remoteContentId = "https://cdn.example/ep2.mp3",
                remoteHasActiveMedia = true,
            )
        )
        assertTrue(
            CastHandoffLogic.hasConflictingRemoteMedia(
                localMediaId = "ep-1",
                localRemoteAudioUrl = "https://cdn.example/ep1.mp3",
                remoteMediaId = null,
                remoteContentId = "https://other-app.example/stream.mp3",
                remoteHasActiveMedia = true,
            )
        )
    }

    @Test
    fun `shouldShowExternalCastBar shows bar for non-Roche null mediaId even while local audio is loaded`() {
        val externalNonRoche =
            ChromecastUiState(
                isConnected = true,
                connectedDeviceName = "Kitchen Speaker",
                remoteMedia =
                    CastRemoteMediaState(
                        contentId = "https://other.example/live.mp3",
                        mediaId = null,
                        title = "External Stream",
                        isPlaying = true,
                    ),
            )
        assertTrue(shouldShowExternalCastBar(externalNonRoche, activeAudioEntryId = null))
        assertTrue(
            shouldShowExternalCastBar(
                castState = externalNonRoche,
                activeAudioEntryId = "local-ep-1",
                activeAudioRemoteUrl = "https://cdn.example/local1.mp3",
            )
        )

        // Matching remote URL suppresses duplicate bar even when mediaId is null
        assertFalse(
            shouldShowExternalCastBar(
                castState = externalNonRoche,
                activeAudioEntryId = "local-ep-1",
                activeAudioRemoteUrl = "https://other.example/live.mp3",
            )
        )

        // Matching Roche mediaId suppresses duplicate bar
        val matchingRoche =
            externalNonRoche.copy(
                remoteMedia = externalNonRoche.remoteMedia?.copy(mediaId = "local-ep-1")
            )
        assertFalse(shouldShowExternalCastBar(matchingRoche, activeAudioEntryId = "local-ep-1"))
    }

    @Test
    fun `sanitizeMdnsStatusLabel strips control and bidi chars and bounds length`() {
        val raw = " \u202ESpotify\u0007\n  Connect \t\u200B "
        assertEquals("Spotify Connect", sanitizeMdnsStatusLabel(raw))

        val veryLong = "A".repeat(120)
        assertEquals(80, sanitizeMdnsStatusLabel(veryLong).length)
    }
}
