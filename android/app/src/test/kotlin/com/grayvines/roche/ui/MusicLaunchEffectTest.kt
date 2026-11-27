package com.grayvines.roche.ui

import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.MusicTrackLaunchRequest
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.catalog.CollectionDrawLauncherFeatureModel
import com.grayvines.roche.ui.catalog.MusicLaunchEffect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MusicLaunchEffectTest {
    @Test
    fun `uncollected MusicLaunchEffect is dropped rather than queued for a later subscriber`() =
        runTest {
            val pendingResolve = CompletableDeferred<CollectionDrawSnapshot>()
            var resolveCompleted = false
            val feature =
                CollectionDrawLauncherFeatureModel(
                    scope = this,
                    resolveStreaming = {
                        pendingResolve.await().also { resolveCompleted = true }
                    },
                )
            val draw =
                CollectionDrawSnapshot(
                    collectionId = "col-albums",
                    entryId = "alb-bg",
                    kind = EntryKind.ALBUM,
                    title = "Bitches Brew",
                    creator = "Miles Davis",
                )

            feature.enrichAndLaunchMusicDraw(draw)
            pendingResolve.complete(draw)
            advanceUntilIdle()
            assertTrue(resolveCompleted)
            assertNull(feature.resolvingMusicEntryId.value)

            val received = mutableListOf<MusicLaunchEffect>()
            val collectJob =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    feature.musicLaunchEffects.collect { received.add(it) }
                }
            advanceUntilIdle()
            assertTrue(received.isEmpty())
            collectJob.cancel()
        }

    @Test
    fun `launchMusicTrack cancels pending album enrichment and clears resolving state`() = runTest {
        val pendingResolve = CompletableDeferred<CollectionDrawSnapshot>()
        val feature =
            CollectionDrawLauncherFeatureModel(
                scope = this,
                resolveStreaming = { pendingResolve.await() },
            )
        val received = mutableListOf<MusicLaunchEffect>()
        val collectJob =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                feature.musicLaunchEffects.collect { received.add(it) }
            }
        val albumDraw =
            CollectionDrawSnapshot(
                collectionId = "col-albums",
                entryId = "alb-pending",
                kind = EntryKind.ALBUM,
                title = "In a Silent Way",
                creator = "Miles Davis",
            )
        val trackReq =
            MusicTrackLaunchRequest(
                trackTitle = "Shhh / Peaceful",
                albumTitle = "In a Silent Way",
                artist = "Miles Davis",
                spotifyUri = "spotify:track:999",
            )

        feature.enrichAndLaunchMusicDraw(albumDraw)
        assertEquals("alb-pending", feature.resolvingMusicEntryId.value)

        feature.launchMusicTrack(trackReq)
        pendingResolve.complete(albumDraw)
        advanceUntilIdle()

        assertNull(feature.resolvingMusicEntryId.value)
        assertEquals(listOf(MusicLaunchEffect.LaunchMusicTrack(trackReq)), received)
        collectJob.cancel()
    }
}
