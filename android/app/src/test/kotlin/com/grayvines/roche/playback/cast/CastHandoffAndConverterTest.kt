package com.grayvines.roche.playback.cast

import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.playback.AudioBackendListener
import com.grayvines.roche.playback.AudioLoadRequest
import com.grayvines.roche.playback.AudioPlayerBackend
import com.grayvines.roche.playback.PodcastPlaybackService
import com.grayvines.roche.playback.PodcastPlayerController
import com.grayvines.roche.playback.isStaleMediaItemCallback
import com.grayvines.roche.playback.resolveTrustedCustomSessionActions
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CastHandoffAndConverterTest {
    @Test
    fun `cast custom payload round-trips mediaId, remoteAudioUrl, and publicArtworkUrl`() {
        val original =
            RocheCastCustomPayload(
                mediaId = "ep-42",
                remoteAudioUrl = "https://cdn.example.com/ep42.mp3",
                publicArtworkUrl = "https://cdn.example.com/cover.jpg",
            )
        val encoded = encodeCastCustomJson(original)
        val decoded = decodeCastCustomJson(encoded)
        assertEquals(original, decoded)

        val restoredItem = applyCastPayloadToMediaItem(MediaItem.Builder().build(), decoded)
        assertEquals("ep-42", restoredItem.mediaId)

        val blankPayload = decodeCastCustomJson("not-json")
        assertNull(blankPayload.mediaId)
        assertNull(blankPayload.remoteAudioUrl)
    }

    @Test
    fun `resolveSafeCastPositionMs preserves pre-teardown or controller position when Cast is IDLE or 0`() {
        assertEquals(
            125_000L,
            CastHandoffLogic.resolveSafeCastPositionMs(
                isCastMediaLoaded = false,
                playbackState = Player.STATE_IDLE,
                livePositionMs = 0L,
                preTeardownPositionMs = 125_000L,
                controllerFallbackPositionMs = 90_000L,
            ),
        )
        assertEquals(
            90_000L,
            CastHandoffLogic.resolveSafeCastPositionMs(
                isCastMediaLoaded = true,
                playbackState = Player.STATE_IDLE,
                livePositionMs = 0L,
                preTeardownPositionMs = 0L,
                controllerFallbackPositionMs = 90_000L,
            ),
        )
        assertEquals(
            180_000L,
            CastHandoffLogic.resolveSafeCastPositionMs(
                isCastMediaLoaded = true,
                playbackState = Player.STATE_READY,
                livePositionMs = 180_000L,
                preTeardownPositionMs = 125_000L,
                controllerFallbackPositionMs = 90_000L,
            ),
        )
        assertEquals(
            125_000L,
            CastHandoffLogic.resolveSafeCastPositionMs(
                isCastMediaLoaded = true,
                playbackState = Player.STATE_READY,
                livePositionMs = C.TIME_UNSET,
                preTeardownPositionMs = 125_000L,
                controllerFallbackPositionMs = 90_000L,
            ),
        )
    }

    @Test
    fun `shouldAcceptCastPositionTick rejects IDLE, zero media items, and zero position`() {
        assertFalse(
            CastHandoffLogic.shouldAcceptCastPositionTick(
                mediaItemCount = 0,
                playbackState = Player.STATE_READY,
                positionMs = 5_000L,
            )
        )
        assertFalse(
            CastHandoffLogic.shouldAcceptCastPositionTick(
                mediaItemCount = 1,
                playbackState = Player.STATE_IDLE,
                positionMs = 5_000L,
            )
        )
        assertFalse(
            CastHandoffLogic.shouldAcceptCastPositionTick(
                mediaItemCount = 1,
                playbackState = Player.STATE_READY,
                positionMs = 0L,
            )
        )
        assertTrue(
            CastHandoffLogic.shouldAcceptCastPositionTick(
                mediaItemCount = 1,
                playbackState = Player.STATE_READY,
                positionMs = 5_000L,
            )
        )
    }

    @Test
    fun `shouldHandoffToCast refuses local-only MediaItem without public audio URL`() {
        assertTrue(CastHandoffLogic.shouldHandoffToCast(null))

        val localOnly = MediaItem.Builder().setMediaId("ep-local").build()
        assertFalse(CastHandoffLogic.shouldHandoffToCast(localOnly))
    }

    @Test
    fun `Cast 2x speed clamp echo does not overwrite saved higher speed while explicit speed persists`() {
        assertTrue(PodcastPlayerController.isCastClampedSpeedEcho(2.5f, 2.0f))
        assertFalse(PodcastPlayerController.isCastClampedSpeedEcho(2.0f, 2.0f))
        assertFalse(PodcastPlayerController.isCastClampedSpeedEcho(2.5f, 1.5f))

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val persistedSpeeds = mutableListOf<Float>()
        val errors = mutableListOf<String>()
        try {
            val controller =
                PodcastPlayerController(
                    backend = NoOpAudioBackend(),
                    scope = scope,
                    onSpeedChangedFromSession = { _, speed -> persistedSpeeds.add(speed) },
                    onPlaybackError = { errors.add(it) },
                )
            controller.playEntry(
                entry = sampleEpisode("ep-speed"),
                sourceUriOrPath = "https://cdn.example.com/ep.mp3",
                speed = 2.5f,
                skipSilenceEnabled = false,
            )

            controller.handleBackendSpeedChanged(2.0f)
            assertEquals(2.5f, controller.state.value.playbackSpeed)
            assertTrue(persistedSpeeds.isEmpty())

            controller.handleBackendSpeedChanged(1.5f)
            assertEquals(1.5f, controller.state.value.playbackSpeed)
            assertEquals(listOf(1.5f), persistedSpeeds)

            controller.handleCastPlaybackRejected("Local episode cannot cast")
            assertFalse(controller.state.value.isPlaying)
            assertFalse(controller.state.value.isBuffering)
            assertEquals(listOf("Local episode cannot cast"), errors)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `isStaleMediaItemCallback ignores callbacks whose currentMediaItem mediaId differs or is blank on remote Cast`() {
        val playerWithEpA = fakePlayerWithMediaId("ep-a")
        val localPlayerWithBlank = fakePlayerWithMediaId("", remote = false)
        val remotePlayerWithBlank = fakePlayerWithMediaId("", remote = true)

        assertTrue(isStaleMediaItemCallback(playerWithEpA, expectedEntryId = "ep-b"))
        assertFalse(isStaleMediaItemCallback(playerWithEpA, expectedEntryId = "ep-a"))
        assertFalse(isStaleMediaItemCallback(localPlayerWithBlank, expectedEntryId = "ep-b"))
        assertTrue(isStaleMediaItemCallback(remotePlayerWithBlank, expectedEntryId = "ep-b"))
        assertFalse(isStaleMediaItemCallback(playerWithEpA, expectedEntryId = null))
    }

    @Test
    fun `resolveTrustedCustomSessionActions grants cast bridge command only to trusted callers`() {
        val trusted = resolveTrustedCustomSessionActions(isTrustedCaller = true)
        val untrusted = resolveTrustedCustomSessionActions(isTrustedCaller = false)

        assertTrue(trusted.contains(PodcastPlaybackService.ACTION_CAST_BRIDGE_COMMAND))
        assertTrue(trusted.contains(PodcastPlaybackService.ACTION_SET_SKIP_SILENCE))
        assertTrue(untrusted.isEmpty())
    }

    internal fun fakePlayerWithMediaId(mediaId: String, remote: Boolean = false): Player {
        val item = MediaItem.Builder().setMediaId(mediaId).build()
        val deviceInfo =
            DeviceInfo.Builder(
                    if (remote) DeviceInfo.PLAYBACK_TYPE_REMOTE else DeviceInfo.PLAYBACK_TYPE_LOCAL
                )
                .build()
        return Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getCurrentMediaItem" -> item
                "getDeviceInfo" -> deviceInfo
                "toString" -> "FakePlayer($mediaId, remote=$remote)"
                else -> null
            }
        } as Player
    }

    internal fun sampleEpisode(id: String): InboxEntry =
        InboxEntry(
            id = id,
            feedId = "feed-1",
            feedTitle = "Test Podcast",
            title = "Episode $id",
            url = "https://example.com/$id",
            author = "Host",
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = ContentType.AUDIO,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = null,
            createdAt = "2026-01-01T00:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = "45:00",
            tags = emptyList(),
            audioUrl = "https://cdn.example.com/$id.mp3",
        )

    internal class NoOpAudioBackend : AudioPlayerBackend {
        override fun bindListener(listener: AudioBackendListener?) = Unit

        override fun loadAndPlay(request: AudioLoadRequest) = Unit

        override fun play() = Unit

        override fun pause() = Unit

        override fun seekTo(positionMs: Long) = Unit

        override fun setSpeed(speed: Float) = Unit

        override fun currentPositionMs(): Long = 0L

        override fun release() = Unit
    }
}
