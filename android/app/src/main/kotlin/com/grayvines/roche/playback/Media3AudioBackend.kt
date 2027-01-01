package com.grayvines.roche.playback

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.datasource.HttpDataSource
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.isCanonicalFileWithinDirs
import com.grayvines.roche.core.isHttpOrHttpsUrl
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.remote.INVALID_REDIRECT_TARGET_MESSAGE
import com.grayvines.roche.data.remote.REDIRECT_MISSING_LOCATION_MESSAGE
import com.grayvines.roche.data.remote.TOO_MANY_REDIRECTS_MESSAGE
import com.grayvines.roche.data.remote.isCleartextAllowed
import com.grayvines.roche.data.remote.redactUrlForLog
import com.grayvines.roche.data.remote.validateAndUpgradePublicUrl
import com.grayvines.roche.data.settings.clampPlaybackSpeed
import com.grayvines.roche.media.MediaStorageLayout
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.playback.cast.CastAudioSourceResolver
import com.grayvines.roche.playback.cast.CastBridgeCommand
import com.grayvines.roche.playback.cast.EXTRA_CAST_PUBLIC_ARTWORK_URL
import com.grayvines.roche.playback.cast.EXTRA_CAST_REMOTE_AUDIO_URL
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun isSafeAudioPlaybackSource(
    source: String,
    allowedLocalDirs: List<File>,
): Boolean {
    val trimmed = source.trim()
    return when {
        trimmed.isEmpty() -> false
        isHttpOrHttpsUrl(trimmed) -> CastAudioSourceResolver.isValidPublicCastUrl(trimmed)
        trimmed.startsWith(FILE_URI_PREFIX, ignoreCase = true) || trimmed.startsWith("/") ->
            isCanonicalFileAllowed(trimmed, allowedLocalDirs)
        else -> false
    }
}

private fun isCanonicalFileAllowed(
    trimmed: String,
    allowedLocalDirs: List<File>,
): Boolean = runCatching {
    val file =
        if (trimmed.startsWith(FILE_URI_PREFIX, ignoreCase = true)) {
            File(URI.create(trimmed.replace(" ", "%20")))
        } else {
            File(trimmed)
        }
    isCanonicalFileWithinDirs(file, allowedLocalDirs)
}
    .getOrDefault(false)

internal interface Media3SessionClient {
    val player: Player

    fun sendSkipSilence(enabled: Boolean)

    fun sendVolumeBoost(boost: VolumeBoost) = Unit

    fun sendHasNextQueued(hasNext: Boolean)

    fun sendMediaCategory(category: AudioMediaCategory) = Unit

    fun sendCastBridgeCommand(command: CastBridgeCommand): ListenableFuture<*>? = null

    fun sendStopAndRelease()

    fun disconnect()
}

private class RealMediaControllerClient(
    private val controller: MediaController,
    private val future: ListenableFuture<MediaController>,
) : Media3SessionClient {
    override val player: Player
        get() = controller

    override fun sendSkipSilence(enabled: Boolean) {
        val args = Bundle().apply { putBoolean(PodcastPlaybackService.EXTRA_SKIP_SILENCE, enabled) }
        runCatchingIgnoring {
            controller.sendCustomCommand(PodcastPlaybackService.COMMAND_SET_SKIP_SILENCE, args)
        }
    }

    override fun sendVolumeBoost(boost: VolumeBoost) {
        val args =
            Bundle().apply { putString(PodcastPlaybackService.EXTRA_VOLUME_BOOST, boost.wireValue) }
        runCatchingIgnoring {
            controller.sendCustomCommand(PodcastPlaybackService.COMMAND_SET_VOLUME_BOOST, args)
        }
    }

    override fun sendHasNextQueued(hasNext: Boolean) {
        val args = Bundle().apply { putBoolean(PodcastPlaybackService.EXTRA_HAS_NEXT, hasNext) }
        runCatchingIgnoring {
            controller.sendCustomCommand(PodcastPlaybackService.COMMAND_SET_HAS_NEXT, args)
        }
    }

    override fun sendMediaCategory(category: AudioMediaCategory) {
        val args =
            Bundle().apply {
                putString(PodcastPlaybackService.EXTRA_MEDIA_CATEGORY, category.wireValue)
            }
        runCatchingIgnoring {
            controller.sendCustomCommand(PodcastPlaybackService.COMMAND_SET_MEDIA_CATEGORY, args)
        }
    }

    override fun sendCastBridgeCommand(command: CastBridgeCommand): ListenableFuture<*>? {
        val args =
            Bundle().apply {
                putString(PodcastPlaybackService.EXTRA_CAST_BRIDGE_COMMAND, command.name)
            }
        return runCatching {
            controller.sendCustomCommand(PodcastPlaybackService.COMMAND_CAST_BRIDGE_COMMAND, args)
        }
            .getOrNull()
    }

    override fun sendStopAndRelease() {
        runCatchingIgnoring {
            controller.sendCustomCommand(
                PodcastPlaybackService.COMMAND_STOP_AND_RELEASE,
                Bundle.EMPTY,
            )
        }
    }

    override fun disconnect() {
        runCatchingIgnoring { MediaController.releaseFuture(future) }
    }
}

internal class NoOpAudioPlayerBackend : AudioPlayerBackend {
    private var positionMs: Long = 0L
    private var durationMs: Long = DEFAULT_FALLBACK_DURATION_MS
    private var listener: AudioBackendListener? = null

    override fun bindListener(listener: AudioBackendListener?) {
        this.listener = listener
    }

    override fun loadAndPlay(request: AudioLoadRequest) {
        if (request.source.isBlank()) {
            listener?.onError()
            return
        }
        durationMs = request.fallbackDurationMs.takeIf { it > 0L } ?: DEFAULT_FALLBACK_DURATION_MS
        positionMs = request.initialPositionMs.coerceIn(0L, durationMs)
        listener?.onPrepared(durationMs)
    }

    override fun attachToRunningSession(
        request: AudioLoadRequest,
        preloadedArtworkBytes: ByteArray?,
    ) {
        durationMs = request.fallbackDurationMs.takeIf { it > 0L } ?: DEFAULT_FALLBACK_DURATION_MS
        positionMs = request.initialPositionMs.coerceIn(0L, durationMs)
    }

    override fun play() = Unit

    override fun pause() = Unit

    override fun seekTo(positionMs: Long) {
        this.positionMs = positionMs.coerceIn(0L, durationMs)
    }

    override fun setSpeed(speed: Float) = Unit

    override fun setSkipSilence(enabled: Boolean) = Unit

    override fun setVolumeBoost(boost: VolumeBoost) = Unit

    override fun currentPositionMs(): Long = positionMs

    override fun release() = Unit
}

class Media3AudioBackend
internal constructor(
    private val appContext: Context?,
    private val allowedLocalDirs: List<File>,
    parentScope: CoroutineScope? = null,
    private val artworkBitmapLoader: (suspend (entryId: String?, artworkUrl: String) -> Bitmap?)? =
        null,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val uriResolver: (String) -> Uri? = ::defaultPlaybackUri,
    private val customClientConnector:
        ((onDisconnected: () -> Unit) -> ListenableFuture<Media3SessionClient>)? =
        null,
) : AudioPlayerBackend {
    private val parentJob: Job? = parentScope?.coroutineContext?.get(Job)
    private val scopeLock = Any()
    private val loadGeneration = AtomicLong(0L)
    private val artworkScope = CoroutineScope(SupervisorJob(parentJob) + Dispatchers.Default)

    @Volatile
    internal var backendScope: CoroutineScope = createBackendScope()
        private set

    internal var clientFuture: ListenableFuture<Media3SessionClient>? = null
    internal var connectedClient: Media3SessionClient? = null
    internal var activeLoadId: Long = 0L
    internal var failedLoadId: Long = 0L
    internal var activeEntryId: String? = null
    internal var notifiedReadyLoadId: Long = -1L
    internal var latestMetadata: AudioPlaybackMetadata? = null
    internal var latestMedia3Metadata: MediaMetadata = MediaMetadata.EMPTY
    internal var lastMetadataKey: SessionMetadataKey? = null
    internal var lastHasNextQueuedAudio: Boolean = false
    internal var lastMediaCategory: AudioMediaCategory = AudioMediaCategory.SPOKEN_WORD
    internal var lastSkipSilenceEnabled: Boolean = false
    internal var lastVolumeBoost: VolumeBoost = VolumeBoost.DEFAULT_FOR_PODCAST
    internal var lastLoadRequest: AudioLoadRequest? = null
    internal var desiredPlayWhenReady: Boolean = false
    @Volatile internal var cachedArtworkEntry: Pair<String, ByteArray>? = null
    internal var loadingArtworkUrl: String? = null
    internal var artworkLoadJob: Job? = null

    @Volatile internal var cachedPositionMs: Long = 0L
    @Volatile internal var cachedDurationMs: Long = DEFAULT_FALLBACK_DURATION_MS
    @Volatile internal var cachedIsRemotePlayback: Boolean = false
    @Volatile internal var listener: AudioBackendListener? = null

    private val playerListener: Player.Listener = Media3BackendPlayerListener(this)

    constructor(
        context: Context,
        allowedLocalDirs: List<File> =
            defaultAllowedLocalAudioDirs(
                File(context.applicationContext.filesDir, "offline_media")
            ),
        parentScope: CoroutineScope? = null,
        artworkBitmapLoader: (suspend (entryId: String?, artworkUrl: String) -> Bitmap?)? = null,
    ) : this(
        appContext = context.applicationContext,
        allowedLocalDirs = allowedLocalDirs,
        parentScope = parentScope,
        artworkBitmapLoader = artworkBitmapLoader,
        mainDispatcher = Dispatchers.Main.immediate,
        uriResolver = ::defaultPlaybackUri,
        customClientConnector = null,
    )

    override fun bindListener(listener: AudioBackendListener?) {
        this.listener = listener
    }

    private fun createBackendScope(): CoroutineScope =
        CoroutineScope(SupervisorJob(parentJob) + mainDispatcher)

    private fun activeBackendScope(): CoroutineScope =
        synchronized(scopeLock) { activeBackendScopeLocked() }

    private fun activeBackendScopeLocked(): CoroutineScope {
        val current = backendScope
        val isCurrentActive = current.coroutineContext[Job]?.isActive == true
        return if (isCurrentActive || parentJob?.isCancelled == true) {
            current
        } else {
            createBackendScope().also { backendScope = it }
        }
    }

    private fun rotateBackendScopeLocked(): CoroutineScope {
        val previous = backendScope
        if (parentJob?.isCancelled != true) {
            backendScope = createBackendScope()
        }
        return previous
    }

    override suspend fun syncPositionFromPlayer(): Long =
        withContext(mainDispatcher) {
            connectedClient?.player?.let(::syncVolatileStateFromPlayer)
            cachedPositionMs
        }

    override fun loadAndPlay(request: AudioLoadRequest) {
        enqueueBackendLoad(request) { pending, loadId -> startLoadOnMain(pending, loadId) }
    }

    override fun attachToRunningSession(
        request: AudioLoadRequest,
        preloadedArtworkBytes: ByteArray?,
    ) {
        enqueueBackendLoad(request) { pending, loadId ->
            attachToSessionOnMain(pending, preloadedArtworkBytes, loadId)
        }
    }

    private fun enqueueBackendLoad(
        request: AudioLoadRequest,
        block: suspend (AudioLoadRequest, Long) -> Unit,
    ) {
        if (!isSafeAudioPlaybackSource(request.source, allowedLocalDirs)) {
            RocheLog.warn(
                MEDIA3_LOG_TAG,
                "Blocked unsafe audio playback source: ${redactUrlForLog(request.source)}",
            )
            listener?.onError("invalid audio URL")
            return
        }
        val pending = normalizeAudioLoadRequest(request)
        val loadId: Long
        val targetScope: CoroutineScope
        synchronized(scopeLock) {
            loadId = loadGeneration.incrementAndGet()
            cachedDurationMs = pending.fallbackDurationMs
            cachedPositionMs = pending.initialPositionMs
            targetScope = activeBackendScopeLocked()
        }
        targetScope.launch { block(pending, loadId) }
    }

    private suspend fun startLoadOnMain(pending: AudioLoadRequest, loadId: Long) {
        val client =
            prepareAndConnectClientOnMain(pending, preloadedArtworkBytes = null, loadId) ?: return
        runCatching { applyMediaItemToClientOnMain(this, client, pending, loadId, uriResolver) }
            .onFailure { err ->
                if (loadGeneration.get() == loadId) {
                    activeLoadId = 0L
                    failedLoadId = 0L
                    notifiedReadyLoadId = -1L
                }
                RocheLog.warn(MEDIA3_LOG_TAG, "Failed to apply media item for playback", err)
                listener?.onError()
            }
    }

    private suspend fun attachToSessionOnMain(
        pending: AudioLoadRequest,
        preloadedArtworkBytes: ByteArray?,
        loadId: Long,
    ) {
        val client = prepareAndConnectClientOnMain(pending, preloadedArtworkBytes, loadId) ?: return
        syncAttachedBackendClientOnMain(this, client, pending, loadId)
    }

    private suspend fun prepareAndConnectClientOnMain(
        pending: AudioLoadRequest,
        preloadedArtworkBytes: ByteArray?,
        loadId: Long,
    ): Media3SessionClient? {
        if (loadGeneration.get() != loadId) return null
        lastLoadRequest = pending
        desiredPlayWhenReady = pending.playWhenReady
        lastSkipSilenceEnabled = pending.skipSilenceEnabled
        lastVolumeBoost = pending.volumeBoost
        lastHasNextQueuedAudio = pending.hasNextQueuedAudio
        lastMediaCategory = pending.mediaCategory
        if (preloadedArtworkBytes != null && preloadedArtworkBytes.isNotEmpty()) {
            val cleanUrl = pending.metadata?.artworkUrl?.trim()?.takeIf { it.isNotBlank() }
            if (cleanUrl != null) {
                cachedArtworkEntry = cleanUrl to preloadedArtworkBytes
            }
        }
        updateMetadataCacheOnMain(pending.metadata)
        val client = runCatching {
            ensureConnectedClientOnMain()
        }
            .onFailure {
                if (
                    it is CancellationException && currentCoroutineContext()[Job]?.isActive != true
                ) {
                    throw it
                }
            }
            .getOrNull()
        if (loadGeneration.get() != loadId) return null
        if (client == null) {
            RocheLog.warn(MEDIA3_LOG_TAG, "Failed to connect Media3 session client for playback")
            listener?.onError()
        }
        return client
    }

    internal fun tryRearmFailedLoad(player: Player): Boolean {
        if (activeLoadId != 0L || failedLoadId == 0L || activeEntryId.isNullOrBlank()) return false
        if (player.mediaItemCount == 0 || isStaleMediaItemCallback(player, activeEntryId)) {
            return false
        }
        val hasError = runCatching { player.playerError != null }.getOrDefault(false)
        if (hasError) return false
        val state = player.playbackState
        if (state != Player.STATE_BUFFERING && state != Player.STATE_READY) return false
        activeLoadId = failedLoadId
        failedLoadId = 0L
        return true
    }

    internal fun handlePlayerReady(player: Player) {
        if (notifiedReadyLoadId == activeLoadId || activeLoadId == 0L) return
        notifiedReadyLoadId = activeLoadId
        val resolvedDuration =
            player.duration.takeIf { it > 0L && it != C.TIME_UNSET } ?: cachedDurationMs
        cachedDurationMs = resolvedDuration
        listener?.onPrepared(resolvedDuration)
    }

    internal fun handlePlayerEnded() {
        if (activeLoadId == 0L) return
        activeLoadId = 0L
        failedLoadId = 0L
        notifiedReadyLoadId = -1L
        listener?.onCompletion()
    }

    override fun play() {
        activeBackendScope().launch {
            desiredPlayWhenReady = true
            val player = connectedClient?.player
            if (player != null && player.mediaItemCount > 0) {
                if (player.playbackState == Player.STATE_IDLE) {
                    player.prepare()
                }
                player.play()
                syncVolatileStateFromPlayer(player)
            } else {
                val saved = lastLoadRequest
                if (saved != null) {
                    val reloadId = loadGeneration.incrementAndGet()
                    startLoadOnMain(
                        saved.copy(initialPositionMs = cachedPositionMs, playWhenReady = true),
                        reloadId,
                    )
                }
            }
        }
    }

    override fun pause() {
        activeBackendScope().launch {
            desiredPlayWhenReady = false
            connectedClient?.player?.let { player ->
                player.pause()
                syncVolatileStateFromPlayer(player)
            }
        }
    }

    override fun seekTo(positionMs: Long) {
        val clamped = positionMs.coerceIn(0L, cachedDurationMs.coerceAtLeast(1L))
        cachedPositionMs = clamped
        activeBackendScope().launch {
            lastLoadRequest = lastLoadRequest?.copy(initialPositionMs = clamped)
            connectedClient?.player?.let { player ->
                player.seekTo(clamped)
                syncVolatileStateFromPlayer(player)
            }
        }
    }

    override fun setSpeed(speed: Float) {
        val safeSpeed = clampPlaybackSpeed(speed)
        activeBackendScope().launch {
            lastLoadRequest = lastLoadRequest?.copy(speed = safeSpeed)
            connectedClient?.player?.playbackParameters = PlaybackParameters(safeSpeed)
        }
    }

    override fun setSkipSilence(enabled: Boolean) {
        activeBackendScope().launch {
            lastSkipSilenceEnabled = enabled
            lastLoadRequest = lastLoadRequest?.copy(skipSilenceEnabled = enabled)
            connectedClient?.sendSkipSilence(enabled)
        }
    }

    override fun setVolumeBoost(boost: VolumeBoost) {
        activeBackendScope().launch {
            lastVolumeBoost = boost
            lastLoadRequest = lastLoadRequest?.copy(volumeBoost = boost)
            connectedClient?.sendVolumeBoost(boost)
        }
    }

    override fun updateHasNextQueuedAudio(hasNext: Boolean) {
        activeBackendScope().launch {
            lastHasNextQueuedAudio = hasNext
            lastLoadRequest = lastLoadRequest?.copy(hasNextQueuedAudio = hasNext)
            connectedClient?.sendHasNextQueued(hasNext)
        }
    }

    override fun updateMediaCategory(category: AudioMediaCategory) {
        activeBackendScope().launch {
            lastMediaCategory = category
            lastLoadRequest = lastLoadRequest?.let { req ->
                req.copy(
                    mediaCategory = category,
                    metadata = req.metadata?.copy(mediaCategory = category),
                )
            }
            latestMetadata = latestMetadata?.copy(mediaCategory = category)
            connectedClient?.sendMediaCategory(category)
        }
    }

    override suspend fun sendCastBridgeCommand(command: CastBridgeCommand) {
        withContext(mainDispatcher) {
            val client =
                if (command == CastBridgeCommand.FORCE_CAST_HANDOFF) {
                    runSuspendCatching { ensureConnectedClientOnMain() }.getOrNull()
                } else {
                    connectedClient
                }
            val future = client?.sendCastBridgeCommand(command)
            if (future != null) {
                runSuspendCatching {
                        future.await()
                        Unit
                    }
                    .getOrDefault(Unit)
            }
        }
    }

    override fun isRemotePlaybackActive(): Boolean = cachedIsRemotePlayback

    override fun currentPositionMs(): Long = cachedPositionMs

    override fun release() {
        releaseInternal(stopService = true)
    }

    override fun detachAfterExternalStop() {
        releaseInternal(stopService = false)
    }

    private fun releaseInternal(stopService: Boolean) {
        val generationAtRelease: Long
        val scopeToCancel: CoroutineScope
        synchronized(scopeLock) {
            generationAtRelease = loadGeneration.incrementAndGet()
            scopeToCancel = rotateBackendScopeLocked()
        }
        if (scopeToCancel.coroutineContext[Job]?.isActive != true) return
        scopeToCancel.launch {
            if (loadGeneration.get() == generationAtRelease) {
                clearAndDisconnectOnMain(stopService = stopService)
            }
            scopeToCancel.coroutineContext[Job]?.cancel()
        }
    }

    internal fun shutdownBackend() {
        val scopeToCancel = synchronized(scopeLock) { backendScope }
        val dispatchScope = CoroutineScope(SupervisorJob() + mainDispatcher)
        dispatchScope.launch {
            clearAndDisconnectOnMain(stopService = true)
            artworkScope.coroutineContext[Job]?.cancel()
            scopeToCancel.coroutineContext[Job]?.cancel()
            dispatchScope.coroutineContext[Job]?.cancel()
        }
    }

    private fun clearAndDisconnectOnMain(stopService: Boolean) {
        desiredPlayWhenReady = false
        activeLoadId = 0L
        failedLoadId = 0L
        activeEntryId = null
        notifiedReadyLoadId = -1L
        cachedIsRemotePlayback = false
        lastLoadRequest = null
        latestMetadata = null
        latestMedia3Metadata = MediaMetadata.EMPTY
        lastMetadataKey = null
        lastMediaCategory = AudioMediaCategory.SPOKEN_WORD
        artworkLoadJob?.cancel()
        artworkLoadJob = null
        loadingArtworkUrl = null
        val client = connectedClient
        if (stopService && client != null) {
            client.sendStopAndRelease()
        }
        disconnectClientOnMain()
    }

    private suspend fun ensureConnectedClientOnMain(): Media3SessionClient? =
        connectedClient ?: connectNewClientOnMain()

    private suspend fun connectNewClientOnMain(): Media3SessionClient? {
        val future = getOrStartClientFutureOnMain() ?: return null
        val client = runCatching {
            Futures.nonCancellationPropagating(future).await()
        }
            .getOrElse { err ->
                handleClientConnectFailureOnMain(future)
                throw err
            }
        return if (clientFuture !== future) {
            client.disconnect()
            connectedClient
        } else {
            if (connectedClient !== client) {
                connectedClient?.player?.removeListener(playerListener)
                connectedClient = client
                client.player.addListener(playerListener)
            }
            client
        }
    }

    private fun handleClientConnectFailureOnMain(future: ListenableFuture<Media3SessionClient>) {
        if (clientFuture !== future) return
        val parentCancelled = parentJob?.isCancelled == true
        val futureFailedOrCancelled =
            future.isCancelled || future.isDone && runCatching { future.get() }.isFailure
        if (parentCancelled) {
            disconnectClientOnMain()
        } else if (futureFailedOrCancelled) {
            clientFuture = null
        }
    }

    private fun getOrStartClientFutureOnMain(): ListenableFuture<Media3SessionClient>? =
        clientFuture ?: startNewClientFutureOnMain()

    private fun startNewClientFutureOnMain(): ListenableFuture<Media3SessionClient>? {
        var createdFuture: ListenableFuture<Media3SessionClient>? = null
        val onDisconnected = { clearClientOnDisconnect(createdFuture) }
        val future =
            customClientConnector?.invoke(onDisconnected)
                ?: buildRealControllerFuture(onDisconnected)
        if (future != null) {
            createdFuture = future
            clientFuture = future
        }
        return future
    }

    private fun buildRealControllerFuture(
        onDisconnected: () -> Unit
    ): ListenableFuture<Media3SessionClient>? {
        val context = appContext ?: return null
        val token =
            SessionToken(context, ComponentName(context, PodcastPlaybackService::class.java))
        val rawFuture =
            MediaController.Builder(context, token)
                .setListener(
                    object : MediaController.Listener {
                        override fun onDisconnected(controller: MediaController) {
                            onDisconnected()
                        }
                    }
                )
                .buildAsync()
        return AdaptingControllerFuture(rawFuture)
    }

    internal fun clearClientOnDisconnect(
        disconnectedFuture: ListenableFuture<Media3SessionClient>?
    ) {
        val target = disconnectedFuture ?: clientFuture ?: return
        if (clientFuture === target) {
            connectedClient?.player?.removeListener(playerListener)
            connectedClient = null
            clientFuture = null
            cachedIsRemotePlayback = false
            runCatchingIgnoring { target.cancel(true) }
        }
    }

    internal fun disconnectClientOnMain() {
        val client = connectedClient
        val future = clientFuture
        connectedClient = null
        clientFuture = null
        cachedIsRemotePlayback = false
        client?.player?.removeListener(playerListener)
        if (client != null) {
            client.disconnect()
        } else if (future != null) {
            runCatchingIgnoring { future.cancel(true) }
        }
    }

    private fun updateMetadataCacheOnMain(metadata: AudioPlaybackMetadata?) {
        latestMetadata = metadata
        if (metadata == null) {
            artworkLoadJob?.cancel()
            artworkLoadJob = null
            loadingArtworkUrl = null
            lastMetadataKey = null
            latestMedia3Metadata = MediaMetadata.EMPTY
            return
        }
        val artworkBytes = peekCachedArtworkBytes(metadata.artworkUrl)
        if (artworkBytes == null) {
            requestBackendArtworkLoadOnMain(
                backend = this,
                artworkScope = artworkScope,
                mainDispatcher = mainDispatcher,
                loader = artworkBitmapLoader,
                entryId = metadata.entryId,
                artworkUrl = metadata.artworkUrl,
            )
        }
        val key = metadata.toMetadataKey(hasArtworkBytes = artworkBytes != null)
        if (key != lastMetadataKey) {
            lastMetadataKey = key
            latestMedia3Metadata = buildMedia3Metadata(metadata, artworkBytes)
        }
    }

    internal fun peekCachedArtworkBytes(artworkUrl: String?): ByteArray? {
        val cleanUrl = artworkUrl?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val cached = cachedArtworkEntry ?: return null
        return if (cached.first == cleanUrl) cached.second else null
    }

    internal fun applyLoadedArtworkOnMain(loadedUrl: String, bytes: ByteArray) {
        val metadata = latestMetadata ?: return
        if (metadata.artworkUrl?.trim() != loadedUrl) return
        lastMetadataKey = metadata.toMetadataKey(hasArtworkBytes = true)
        latestMedia3Metadata = buildMedia3Metadata(metadata, bytes)
        applyMediaMetadataToBackendPlayer(this, uriResolver)
    }

    internal fun syncVolatileStateFromPlayer(player: Player) {
        cachedIsRemotePlayback = isRemoteCastPlayer(player)
        if (isStaleMediaItemCallback(player, activeEntryId)) return
        if (player.playbackState != Player.STATE_IDLE && player.mediaItemCount > 0) {
            val pos = player.currentPosition
            if (pos >= 0L && pos != C.TIME_UNSET) {
                cachedPositionMs = pos
            }
            val dur = player.duration
            if (dur > 0L && dur != C.TIME_UNSET) {
                cachedDurationMs = dur
            }
        }
    }

    internal fun emitPlayState(player: Player) {
        cachedIsRemotePlayback = isRemoteCastPlayer(player)
        if (
            activeLoadId == 0L ||
                player.playbackState == Player.STATE_IDLE ||
                player.playbackState == Player.STATE_ENDED
        ) {
            return
        }
        val isPlayingNow = isActivelyPlayingOrBuffering(player)
        val isSuppressedNow = isPlaybackSuppressed(player)
        val isBufferingNow = isPlayingNow && player.playbackState == Player.STATE_BUFFERING
        listener?.onPlayStateChanged(
            isPlaying = isPlayingNow,
            isBuffering = isBufferingNow,
            positionMs = cachedPositionMs,
            durationMs = cachedDurationMs,
            isSuppressed = isSuppressedNow,
        )
    }

    private fun isActivelyPlayingOrBuffering(player: Player): Boolean =
        player.playWhenReady &&
            player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE &&
            player.playbackState != Player.STATE_IDLE &&
            player.playbackState != Player.STATE_ENDED
}

internal fun isPlaybackSuppressed(player: Player): Boolean =
    player.playWhenReady &&
        player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE &&
        player.playbackState != Player.STATE_IDLE &&
        player.playbackState != Player.STATE_ENDED

private class Media3BackendPlayerListener(private val backend: Media3AudioBackend) :
    Player.Listener {
    override fun onPlaybackStateChanged(playbackState: Int) {
        val player = backend.connectedClient?.player ?: return
        if (isStaleMediaItemCallback(player, backend.activeEntryId)) return
        if (playbackState == Player.STATE_ENDED) {
            backend.handlePlayerEnded()
            return
        }
        val rearmed =
            (playbackState == Player.STATE_BUFFERING || playbackState == Player.STATE_READY) &&
                backend.tryRearmFailedLoad(player)
        backend.syncVolatileStateFromPlayer(player)
        if (rearmed && playbackState == Player.STATE_READY) {
            backend.emitPlayState(player)
            backend.handlePlayerReady(player)
            return
        }
        if (playbackState == Player.STATE_READY) {
            backend.handlePlayerReady(player)
        }
        backend.emitPlayState(player)
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        val player = backend.connectedClient?.player ?: return
        if (isStaleMediaItemCallback(player, backend.activeEntryId)) return
        if (playWhenReady) {
            backend.tryRearmFailedLoad(player)
        }
        backend.syncVolatileStateFromPlayer(player)
        backend.emitPlayState(player)
    }

    override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
        val player = backend.connectedClient?.player ?: return
        if (isStaleMediaItemCallback(player, backend.activeEntryId)) return
        backend.syncVolatileStateFromPlayer(player)
        backend.emitPlayState(player)
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        val player = backend.connectedClient?.player ?: return
        if (isStaleMediaItemCallback(player, backend.activeEntryId)) return
        backend.syncVolatileStateFromPlayer(player)
        if (reason == Player.DISCONTINUITY_REASON_SEEK && backend.activeLoadId != 0L) {
            backend.listener?.onPositionSeeked(backend.cachedPositionMs)
        }
    }

    override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
        val player = backend.connectedClient?.player
        if (player != null && isStaleMediaItemCallback(player, backend.activeEntryId)) return
        if (backend.activeLoadId != 0L && playbackParameters.speed > 0f) {
            backend.listener?.onSpeedChanged(playbackParameters.speed)
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        val player = backend.connectedClient?.player
        if (player != null && isStaleMediaItemCallback(player, backend.activeEntryId)) return
        if (backend.activeLoadId == 0L) return
        backend.failedLoadId = backend.activeLoadId
        backend.activeLoadId = 0L
        backend.notifiedReadyLoadId = -1L
        RocheLog.warn(
            MEDIA3_LOG_TAG,
            "Media3 playback error for entry=${backend.activeEntryId} code=${error.errorCodeName}",
            error,
        )
        backend.listener?.onError(formatMedia3PlaybackErrorDetail(error))
    }
}

private const val MEDIA3_LOG_TAG = "Media3AudioBackend"
private const val MAX_CAUSE_WALK_DEPTH = 6

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun formatMedia3PlaybackErrorDetail(error: PlaybackException): String? =
    formatMedia3PlaybackErrorDetail(cause = error.cause, errorCode = error.errorCode)

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun formatMedia3PlaybackErrorDetail(cause: Throwable?, errorCode: Int): String? =
    findCausePlaybackErrorDetail(cause) ?: mapPlaybackErrorCodeDetail(errorCode)

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun findCausePlaybackErrorDetail(initialCause: Throwable?): String? {
    var current = initialCause
    var depth = 0
    while (current != null && depth < MAX_CAUSE_WALK_DEPTH) {
        val matched = classifyPlaybackCause(current)
        if (matched != null) return matched
        current = current.cause
        depth++
    }
    return null
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun classifyPlaybackCause(cause: Throwable): String? {
    val msg = cause.message.orEmpty()
    return when {
        cause is HttpDataSource.InvalidResponseCodeException -> "HTTP ${cause.responseCode}"
        cause is SocketTimeoutException || cause is InterruptedIOException -> "connection timed out"
        cause is IOException ->
            classifyPlaybackIoMessage(msg)
                ?: if (cause is UnknownHostException) "host unreachable" else null
        else -> null
    }
}

private fun classifyPlaybackIoMessage(msg: String): String? =
    when {
        msg == TOO_MANY_REDIRECTS_MESSAGE -> "too many redirects"
        msg.startsWith("Blocked ", ignoreCase = true) -> "host blocked"
        msg == "Malformed URL" ||
            msg == INVALID_REDIRECT_TARGET_MESSAGE ||
            msg == REDIRECT_MISSING_LOCATION_MESSAGE ||
            msg.startsWith("URL ", ignoreCase = true) -> "invalid audio URL"
        else -> null
    }

private fun mapPlaybackErrorCodeDetail(errorCode: Int): String? =
    when (errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "connection timed out"
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> "network error"
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "server error"
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> "audio file not found"
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> "unsupported audio format"
        else -> null
    }

internal fun buildPlaybackMediaItem(
    entryId: String?,
    uri: Uri?,
    baseMetadata: MediaMetadata,
    remoteAudioUrl: String?,
    publicArtworkUrl: String?,
): MediaItem {
    val castExtras = buildCastExtrasOrNull(remoteAudioUrl, publicArtworkUrl)
    val effectiveMetadata = withCastExtras(baseMetadata, castExtras)
    return MediaItem.Builder()
        .apply {
            entryId?.let(::setMediaId)
            if (uri != null) {
                setUri(uri)
                val reqBuilder = MediaItem.RequestMetadata.Builder().setMediaUri(uri)
                if (castExtras != null) {
                    reqBuilder.setExtras(castExtras)
                }
                setRequestMetadata(reqBuilder.build())
            }
        }
        .setMediaMetadata(effectiveMetadata)
        .build()
}

private class AdaptingControllerFuture(private val delegate: ListenableFuture<MediaController>) :
    ListenableFuture<Media3SessionClient> {
    @Volatile private var wrapped: Media3SessionClient? = null

    override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
        MediaController.releaseFuture(delegate)
        return delegate.isCancelled
    }

    override fun isCancelled(): Boolean = delegate.isCancelled

    override fun isDone(): Boolean = delegate.isDone

    override fun get(): Media3SessionClient =
        wrapped ?: RealMediaControllerClient(delegate.get(), delegate).also { wrapped = it }

    override fun get(timeout: Long, unit: java.util.concurrent.TimeUnit): Media3SessionClient =
        wrapped
            ?: RealMediaControllerClient(delegate.get(timeout, unit), delegate).also {
                wrapped = it
            }

    override fun addListener(listener: Runnable, executor: Executor) {
        delegate.addListener(listener, executor)
    }
}

internal fun defaultAllowedLocalAudioDirs(offlineMediaRoot: File): List<File> =
    MediaStorageLayout(offlineMediaRoot).allowedAudioDirs()

internal fun defaultPlaybackUri(source: String): Uri? {
    if (source.any { ch -> ch < ' ' || ch == '\u007F' }) return null
    val trimmed = source.trim()
    return when {
        trimmed.isEmpty() -> null
        trimmed.startsWith("/") -> Uri.fromFile(File(trimmed))
        trimmed.startsWith(FILE_URI_PREFIX, ignoreCase = true) ->
            runCatching { Uri.fromFile(File(URI.create(trimmed.replace(" ", "%20")))) }.getOrNull()
        isHttpOrHttpsUrl(trimmed) -> runCatching {
                validateAndUpgradePublicUrl(trimmed, ::isCleartextAllowed).canonicalUrl.toUri()
            }
                .getOrNull()
        else -> null
    }
}

internal fun isStaleMediaItemCallback(player: Player, expectedEntryId: String?): Boolean {
    if (expectedEntryId.isNullOrBlank()) return false
    val currentMediaId = runCatching {
        player.currentMediaItem?.mediaId
    }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
    return if (currentMediaId == null) {
        // RocheCastMediaItemConverter always sets mediaId in customData; a blank mediaId on a
        // RemoteCastPlayer belongs to external/non-Roche media and must not corrupt local state.
        isRemoteCastPlayer(player)
    } else {
        currentMediaId != expectedEntryId
    }
}

internal fun isRemoteCastPlayer(player: Player): Boolean = runCatching {
    player.deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE
}
    .getOrDefault(false)

internal fun buildCastExtrasOrNull(remoteAudioUrl: String?, publicArtworkUrl: String?): Bundle? {
    if (remoteAudioUrl == null && publicArtworkUrl == null) return null
    return runCatching {
        Bundle().apply {
            if (remoteAudioUrl != null) {
                putString(EXTRA_CAST_REMOTE_AUDIO_URL, remoteAudioUrl)
            }
            if (publicArtworkUrl != null) {
                putString(EXTRA_CAST_PUBLIC_ARTWORK_URL, publicArtworkUrl)
            }
        }
    }
        .getOrNull()
}

internal fun withCastExtras(metadata: MediaMetadata, extras: Bundle?): MediaMetadata =
    if (extras == null) {
        metadata
    } else {
        metadata.buildUpon().setExtras(extras).build()
    }

private const val FILE_URI_PREFIX = "file:"
internal const val DEFAULT_FALLBACK_DURATION_MS = 45L * 60L * 1_000L

internal fun normalizeAudioLoadRequest(request: AudioLoadRequest): AudioLoadRequest {
    val safeFallback = request.fallbackDurationMs.takeIf { it > 0L } ?: DEFAULT_FALLBACK_DURATION_MS
    val clampedInitial = request.initialPositionMs.coerceIn(0L, safeFallback)
    return request.copy(
        source = request.source.trim(),
        initialPositionMs = clampedInitial,
        fallbackDurationMs = safeFallback,
        remoteAudioUrl =
            CastAudioSourceResolver.resolvePublicAudioUrl(
                remoteAudioUrl = request.remoteAudioUrl,
                fallbackSource = request.source,
            ),
        publicArtworkUrl =
            CastAudioSourceResolver.resolvePublicArtworkUrl(
                request.publicArtworkUrl ?: request.metadata?.artworkUrl
            ),
    )
}

internal fun syncAttachedBackendClientOnMain(
    backend: Media3AudioBackend,
    client: Media3SessionClient,
    pending: AudioLoadRequest,
    loadId: Long,
) {
    val effective = backend.lastLoadRequest ?: pending
    backend.failedLoadId = 0L
    backend.activeEntryId = effective.metadata?.entryId?.takeIf { it.isNotBlank() }
    backend.notifiedReadyLoadId = -1L
    backend.cachedDurationMs = effective.fallbackDurationMs
    backend.cachedPositionMs = effective.initialPositionMs
    backend.activeLoadId = loadId
    val player = client.player
    backend.cachedIsRemotePlayback = isRemoteCastPlayer(player)
    reconcilePendingServiceCommandsOnAttach(backend, client, pending)
    if (effective.speed != pending.speed) {
        player.playbackParameters = PlaybackParameters(clampPlaybackSpeed(effective.speed))
    }
    if (player.mediaItemCount == 0 || isStaleMediaItemCallback(player, backend.activeEntryId)) {
        return
    }
    val didSeek = effective.initialPositionMs != pending.initialPositionMs
    if (didSeek) {
        player.seekTo(effective.initialPositionMs)
    }
    val pausedByReconciliation = !backend.desiredPlayWhenReady && player.playWhenReady
    if (pausedByReconciliation) {
        player.pause()
    }
    backend.syncVolatileStateFromPlayer(player)
    if (didSeek) {
        backend.cachedPositionMs = effective.initialPositionMs
    }
    dispatchAttachedPlayerState(backend, player, pausedByReconciliation)
}

private fun reconcilePendingServiceCommandsOnAttach(
    backend: Media3AudioBackend,
    client: Media3SessionClient,
    pending: AudioLoadRequest,
) {
    if (backend.lastSkipSilenceEnabled != pending.skipSilenceEnabled) {
        client.sendSkipSilence(backend.lastSkipSilenceEnabled)
    }
    if (backend.lastVolumeBoost != pending.volumeBoost) {
        client.sendVolumeBoost(backend.lastVolumeBoost)
    }
    if (backend.lastHasNextQueuedAudio != pending.hasNextQueuedAudio) {
        client.sendHasNextQueued(backend.lastHasNextQueuedAudio)
    }
    if (backend.lastMediaCategory != pending.mediaCategory) {
        client.sendMediaCategory(backend.lastMediaCategory)
    }
}

private fun dispatchAttachedPlayerState(
    backend: Media3AudioBackend,
    player: Player,
    pausedByReconciliation: Boolean,
) {
    val existingError = runCatching { player.playerError }.getOrNull()
    when {
        existingError != null -> {
            backend.failedLoadId = backend.activeLoadId
            backend.activeLoadId = 0L
            backend.notifiedReadyLoadId = -1L
            backend.listener?.onError(formatMedia3PlaybackErrorDetail(existingError))
        }
        player.playbackState == Player.STATE_ENDED -> {
            backend.handlePlayerEnded()
        }
        player.playbackState == Player.STATE_READY -> {
            backend.handlePlayerReady(player)
            if (!pausedByReconciliation) {
                backend.emitPlayState(player)
            }
        }
        player.playbackState == Player.STATE_BUFFERING -> {
            if (!pausedByReconciliation) {
                backend.emitPlayState(player)
            }
        }
    }
}

internal fun applyMediaItemToClientOnMain(
    backend: Media3AudioBackend,
    client: Media3SessionClient,
    pending: AudioLoadRequest,
    loadId: Long,
    uriResolver: (String) -> Uri?,
) {
    val effective = backend.lastLoadRequest ?: pending
    backend.activeLoadId = 0L
    backend.failedLoadId = 0L
    backend.activeEntryId = effective.metadata?.entryId?.takeIf { it.isNotBlank() }
    backend.notifiedReadyLoadId = -1L
    backend.cachedDurationMs = effective.fallbackDurationMs
    backend.cachedPositionMs = effective.initialPositionMs
    val mediaItem =
        buildPlaybackMediaItem(
            entryId = backend.activeEntryId,
            uri = uriResolver(effective.source),
            baseMetadata = backend.latestMedia3Metadata,
            remoteAudioUrl = effective.remoteAudioUrl,
            publicArtworkUrl = effective.publicArtworkUrl,
        )
    client.sendSkipSilence(backend.lastSkipSilenceEnabled)
    client.sendVolumeBoost(backend.lastVolumeBoost)
    client.sendHasNextQueued(backend.lastHasNextQueuedAudio)
    client.sendMediaCategory(backend.lastMediaCategory)
    val player = client.player
    backend.cachedIsRemotePlayback = isRemoteCastPlayer(player)
    player.playbackParameters = PlaybackParameters(clampPlaybackSpeed(effective.speed))
    player.setMediaItem(mediaItem, effective.initialPositionMs)
    player.playWhenReady = backend.desiredPlayWhenReady
    player.prepare()
    backend.activeLoadId = loadId
}

internal fun requestBackendArtworkLoadOnMain(
    backend: Media3AudioBackend,
    artworkScope: CoroutineScope,
    mainDispatcher: CoroutineDispatcher,
    loader: (suspend (entryId: String?, artworkUrl: String) -> Bitmap?)?,
    entryId: String?,
    artworkUrl: String?,
) {
    if (loader == null) return
    val cleanUrl = artworkUrl?.trim()?.takeIf { it.isNotBlank() }
    if (cleanUrl == null) {
        backend.artworkLoadJob?.cancel()
        backend.artworkLoadJob = null
        backend.loadingArtworkUrl = null
        return
    }
    if (backend.loadingArtworkUrl == cleanUrl && backend.artworkLoadJob?.isActive == true) return
    backend.artworkLoadJob?.cancel()
    backend.loadingArtworkUrl = cleanUrl
    backend.artworkLoadJob = artworkScope.launch {
        val bytes = runSuspendCatching {
            loader(entryId, cleanUrl)?.let(::compressArtworkBytes)
        }
            .getOrNull()
        withContext(mainDispatcher) {
            if (bytes != null && bytes.isNotEmpty()) {
                backend.cachedArtworkEntry = cleanUrl to bytes
                backend.applyLoadedArtworkOnMain(cleanUrl, bytes)
            }
            if (backend.loadingArtworkUrl == cleanUrl) {
                backend.loadingArtworkUrl = null
            }
        }
    }
}

internal fun applyMediaMetadataToBackendPlayer(
    backend: Media3AudioBackend,
    uriResolver: (String) -> Uri? = ::defaultPlaybackUri,
) {
    val player = backend.connectedClient?.player ?: return
    // Avoid replacing the MediaItem on RemoteCastPlayer just to attach local notification
    // artwork bytes — Chromecast uses WebImage(publicArtworkUrl) and replaceMediaItem stutters.
    if (isRemoteCastPlayer(player)) return
    if (player.mediaItemCount == 0) return
    val current = player.getMediaItemAt(0)
    val lastRequest = backend.lastLoadRequest
    val castExtras =
        buildCastExtrasOrNull(
            remoteAudioUrl = lastRequest?.remoteAudioUrl,
            publicArtworkUrl = lastRequest?.publicArtworkUrl,
        )
    val targetMetadata = withCastExtras(backend.latestMedia3Metadata, castExtras)
    if (runCatching { current.mediaMetadata == targetMetadata }.getOrDefault(false)) return
    val resolvedUri = lastRequest?.source?.let(uriResolver)
    val updatedBuilder = current.buildUpon().setMediaMetadata(targetMetadata)
    if (resolvedUri != null) {
        // Re-attach mediaUri transiently in RequestMetadata so MediaController IPC delivers it to
        // onAddMediaItems -> resolveSafeServiceMediaItems, which validates it and immediately
        // strips requestMetadata.mediaUri before storing on ExoPlayer.
        updatedBuilder.setUri(resolvedUri)
        val reqBuilder = current.requestMetadata.buildUpon().setMediaUri(resolvedUri)
        if (castExtras != null) {
            reqBuilder.setExtras(castExtras)
        }
        updatedBuilder.setRequestMetadata(reqBuilder.build())
    }
    player.replaceMediaItem(0, updatedBuilder.build())
}
