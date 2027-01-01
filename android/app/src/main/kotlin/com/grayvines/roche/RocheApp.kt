package com.grayvines.roche

import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import com.grayvines.roche.data.sync.PeerSyncHost
import com.grayvines.roche.playback.PlaybackResumptionCollaborator
import com.grayvines.roche.playback.PodcastPlaybackHost
import com.grayvines.roche.playback.PodcastPlaybackService
import com.grayvines.roche.playback.PodcastPlayerController
import java.io.File
import kotlinx.coroutines.CoroutineScope

class RocheApp : Application(), PeerSyncHost, PodcastPlaybackHost, SingletonImageLoader.Factory {
    val graph: AppGraph by lazy { AppGraph(this) }

    override val peerSyncScope: CoroutineScope
        get() = graph.appScope

    override val allowedLocalAudioDirs: List<File>
        get() = graph.allowedLocalAudioDirs

    override val playbackController: PodcastPlayerController
        get() = graph.playerController

    override val playbackResumptionCollaborator: PlaybackResumptionCollaborator
        get() = graph.playbackResumptionCollaborator

    override val playbackSessionFile: File
        get() = graph.playbackSessionFile

    override fun hasActiveEpisodeInMemory(): Boolean = graph.hasActivePlaybackEpisodeInMemory()

    override suspend fun loadPlaybackArtworkBytes(
        entryId: String?,
        artworkUrl: String?,
        timeoutMs: Long,
    ): ByteArray? = graph.loadPlaybackArtworkBytes(entryId, artworkUrl, timeoutMs)

    override fun newImageLoader(context: PlatformContext): ImageLoader =
        graph.imageEngine.imageLoader

    override suspend fun runBackgroundPeerSyncAndPoll() {
        graph.repository.sync.runBackgroundPeerSyncAndPoll()
    }

    override fun createOpenPlayerPendingIntent(): PendingIntent =
        PendingIntent.getActivity(
            this,
            REQUEST_OPEN_PLAYER,
            Intent(this, MainActivity::class.java).apply {
                action = PodcastPlaybackService.ACTION_OPEN_PLAYER
                putExtra(PodcastPlaybackService.EXTRA_OPEN_FULLSCREEN_PLAYER, true)
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    @OptIn(UnstableApi::class)
    override fun createAudioDataSourceFactory(): DataSource.Factory =
        graph.createAudioDataSourceFactory()

    override fun onCreate() {
        super.onCreate()
        graph.prewarm()
    }

    private companion object {
        const val REQUEST_OPEN_PLAYER = 400
    }
}
