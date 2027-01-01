package com.grayvines.roche.playback

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaButtonReceiver
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.data.local.AudioQueuePlacement
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.settings.clampPlaybackSpeed
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.playback.cast.CastAudioSourceResolver
import com.grayvines.roche.playback.cast.CastPlaybackBridge
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val MEDIA_ID_RECENT_ROOT = "roche_recent_root"
internal const val PLAYBACK_SESSION_FILE_NAME = "playback_session_v1.json"
internal const val RESUMPTION_ARTWORK_TIMEOUT_MS = 2_500L
internal const val PLAYBACK_START_ARTWORK_TIMEOUT_MS = 350L
internal const val NO_RESUMABLE_SESSION_MESSAGE = "No resumable playback session"
private const val MS_PER_SECOND = 1_000L

internal fun shouldStartMediaButtonResumptionService(
    hasActiveEpisodeInMemory: Boolean,
    sessionFile: File?,
): Boolean {
    if (hasActiveEpisodeInMemory) return true
    if (sessionFile == null) return false
    return runCatching { sessionFile.isFile && sessionFile.length() > 0L }.getOrDefault(false)
}

@OptIn(UnstableApi::class)
class RocheMediaButtonReceiver : MediaButtonReceiver() {
    override fun shouldStartForegroundService(context: Context, intent: Intent): Boolean {
        val appContext = context.applicationContext
        val host = appContext as? PodcastPlaybackHost
        val hasActive = host?.hasActiveEpisodeInMemory() == true
        val sessionFile =
            host?.playbackSessionFile
                ?: appContext?.filesDir?.let { File(it, PLAYBACK_SESSION_FILE_NAME) }
        return shouldStartMediaButtonResumptionService(
            hasActiveEpisodeInMemory = hasActive,
            sessionFile = sessionFile,
        )
    }
}

data class ResumablePlaybackPlan(
    val entryId: String,
    val entry: InboxEntry? = null,
    val episodeTitle: String,
    val podcastTitle: String,
    val artworkUrl: String?,
    val publicArtworkUrl: String?,
    val source: String,
    val remoteAudioUrl: String?,
    val positionMs: Long,
    val durationMs: Long,
    val playbackSpeed: Float,
    val skipSilenceEnabled: Boolean,
    val globalSkipSilenceEnabled: Boolean,
    val volumeBoost: VolumeBoost,
    val globalVolumeBoost: VolumeBoost,
    val hasNextQueuedAudio: Boolean,
    val mediaCategory: AudioMediaCategory,
    val smartRewindEnabled: Boolean,
    val skipEndingSecs: Int,
    val pausedAtEpochMs: Long?,
    val wasArchivedAtSave: Boolean,
    val lastPersistedRoomProgress: Double?,
    val chapters: List<PodcastChapter> = emptyList(),
    val hasStructuredChapters: Boolean = false,
) {
    fun toAudioPlaybackMetadata(): AudioPlaybackMetadata =
        AudioPlaybackMetadata(
            entryId = entryId,
            episodeTitle = episodeTitle,
            podcastTitle = podcastTitle,
            artworkUrl = artworkUrl,
            durationMs = durationMs,
            mediaCategory = mediaCategory,
        )
}

interface PlaybackResumptionCollaborator {
    suspend fun resolvePersistedPlaybackPlan(): ResumablePlaybackPlan? = null

    suspend fun resolveLatestAudioSource(entryId: String): String? = null

    fun recordResumedEntryInMemory(plan: ResumablePlaybackPlan) = Unit

    fun scheduleRecordResumedPlaybackStarted(
        plan: ResumablePlaybackPlan,
        controller: PodcastPlayerController,
    ) = Unit
}

object NoOpPlaybackResumptionCollaborator : PlaybackResumptionCollaborator

class RepositoryPlaybackResumptionCollaborator(
    private val repository: RocheRepository,
    private val settingsRepository: SettingsRepository,
    private val sessionPersistence: PlaybackSessionPersistence,
    private val backgroundScope: CoroutineScope,
) : PlaybackResumptionCollaborator {
    @Volatile private var lastRecordJob: Job? = null

    override suspend fun resolvePersistedPlaybackPlan(): ResumablePlaybackPlan? {
        val hydrated =
            hydratePersistedSessionFromStore(
                repository = repository,
                settingsRepository = settingsRepository,
                sessionPersistence = sessionPersistence,
            )
        return (hydrated as? HydratedPersistedSession.Ready)?.spec?.toResumablePlaybackPlan()
    }

    override suspend fun resolveLatestAudioSource(entryId: String): String? {
        val entry = repository.inbox.loadInboxEntry(entryId) ?: return null
        val source =
            withContext(repository.dispatchers.io) {
                repository.inbox.resolveAudioPlaybackSource(entry)
            }
        return source.takeIf(::isRestorableAudioSource)
    }

    override fun recordResumedEntryInMemory(plan: ResumablePlaybackPlan) {
        plan.entry?.let { entry -> repository.domainStreams.recentEntries.record(listOf(entry)) }
    }

    override fun scheduleRecordResumedPlaybackStarted(
        plan: ResumablePlaybackPlan,
        controller: PodcastPlayerController,
    ) {
        lastRecordJob = backgroundScope.launch {
            runSuspendCatching { recordResumedPlaybackStarted(plan, controller) }
        }
    }

    internal suspend fun awaitPendingPlaybackRecording() {
        lastRecordJob?.join()
    }

    private suspend fun recordResumedPlaybackStarted(
        plan: ResumablePlaybackPlan,
        controller: PodcastPlayerController,
    ) {
        val entryId = plan.entryId
        val entry = plan.entry ?: repository.inbox.loadInboxEntry(entryId)
        enqueueTopIfEligible(entry)
        repository.inbox.recordEpisodePlaybackStarted(entryId)
        syncArchivedStatusIfNeeded(entry, controller)
    }

    private suspend fun enqueueTopIfEligible(entry: InboxEntry?) {
        if (entry == null || entry.isArchived || entry.isFinished) return
        val existingQueue = repository.audioQueue.getQueueEntryIds()
        if (entry.id !in existingQueue) {
            repository.audioQueue.enqueue(entry.id, placement = AudioQueuePlacement.TOP)
        }
    }

    private suspend fun syncArchivedStatusIfNeeded(
        entry: InboxEntry?,
        controller: PodcastPlayerController,
    ) {
        if (entry == null || entry.inFeedInbox || entry.isArchived) return
        val refreshed = repository.inbox.loadInboxEntry(entry.id)
        if (refreshed?.isArchived == true) {
            controller.syncActiveEntryArchivedAtSave(entry.id, archivedAtSave = true)
        }
    }
}

internal fun RestoredPausedEntrySpec.toResumablePlaybackPlan(): ResumablePlaybackPlan =
    ResumablePlaybackPlan(
        entryId = entry.id,
        entry = entry,
        episodeTitle = stripInlineMathDelimiters(entry.title),
        podcastTitle = stripInlineMathDelimiters(entry.feedTitle),
        artworkUrl = resolvePlayerArtworkUrl(entry),
        publicArtworkUrl = resolvePlayerPublicArtworkUrl(entry),
        source = sourceUriOrPath,
        remoteAudioUrl =
            CastAudioSourceResolver.resolvePublicAudioUrl(remoteAudioUrl, fallbackSource = null),
        positionMs = positionMs.coerceAtLeast(0L),
        durationMs = durationMs.coerceAtLeast(1L),
        playbackSpeed = clampPlaybackSpeed(speed),
        skipSilenceEnabled = skipSilenceEnabled,
        globalSkipSilenceEnabled = globalSkipSilenceEnabled,
        volumeBoost = volumeBoost,
        globalVolumeBoost = globalVolumeBoost,
        hasNextQueuedAudio = hasNextQueuedAudio,
        mediaCategory = AudioMediaCategory.fromEntryKind(entry.entryKind),
        smartRewindEnabled = smartRewindEnabled,
        skipEndingSecs = skipEndingSecs,
        pausedAtEpochMs = pausedAtEpochMs,
        wasArchivedAtSave = wasArchivedAtSave,
        lastPersistedRoomProgress = lastPersistedRoomProgress,
        chapters = extractBestChaptersFromEntry(entry),
        hasStructuredChapters = parseMetadataJsonChapters(entry.metadataJson).isNotEmpty(),
    )

internal fun buildActiveResumptionPlanFromController(
    state: PodcastPlayerState,
    runtime: PlaybackSessionRuntime,
): ResumablePlaybackPlan? {
    val entryId = state.currentEntryId?.takeIf { it.isNotBlank() } ?: return null
    val source = runtime.activeSourceUriOrPath.trim()
    if (source.isEmpty()) return null
    return ResumablePlaybackPlan(
        entryId = entryId,
        entry = null,
        episodeTitle = state.currentEpisodeTitle,
        podcastTitle = state.currentPodcastTitle,
        artworkUrl = state.currentArtworkUrl,
        publicArtworkUrl = runtime.activePublicArtworkUrl,
        source = source,
        remoteAudioUrl = runtime.activeRemoteAudioUrl ?: state.currentRemoteAudioUrl,
        positionMs = state.positionMs.coerceAtLeast(0L),
        durationMs = state.durationMs.coerceAtLeast(1L),
        playbackSpeed = clampPlaybackSpeed(state.playbackSpeed),
        skipSilenceEnabled = state.skipSilenceEnabled,
        globalSkipSilenceEnabled = state.globalSkipSilenceEnabled,
        volumeBoost = state.volumeBoost,
        globalVolumeBoost = state.globalVolumeBoost,
        hasNextQueuedAudio = state.hasNextQueuedAudio,
        mediaCategory = state.mediaCategory,
        smartRewindEnabled = state.smartRewindEnabled,
        skipEndingSecs = (runtime.activeSkipEndingMs / MS_PER_SECOND).toInt().coerceAtLeast(0),
        pausedAtEpochMs = runtime.pausedAtEpochMs,
        wasArchivedAtSave = runtime.activeEntryArchivedAtSave,
        lastPersistedRoomProgress = runtime.lastPersistedRoomProgress,
        chapters = state.chapters,
        hasStructuredChapters = runtime.hasStructuredChapters,
    )
}

internal fun prepareAndBuildServiceResumedState(
    current: PodcastPlayerState,
    runtime: PlaybackSessionRuntime,
    plan: ResumablePlaybackPlan,
    startPositionMs: Long,
    nowEpochMs: Long,
): Pair<AudioLoadRequest, PodcastPlayerState> {
    val safeDurationMs = plan.durationMs.coerceAtLeast(1L)
    val clampedPosMs = startPositionMs.coerceIn(0L, safeDurationMs)
    val resolvedRemoteAudioUrl =
        CastAudioSourceResolver.resolvePublicAudioUrl(plan.remoteAudioUrl, fallbackSource = null)
    val resolvedPublicArtworkUrl =
        plan.publicArtworkUrl ?: CastAudioSourceResolver.resolvePublicArtworkUrl(plan.artworkUrl)
    applyServiceResumedToRuntime(
        current = current,
        runtime = runtime,
        plan = plan,
        clampedPosMs = clampedPosMs,
        safeDurationMs = safeDurationMs,
        resolvedRemoteAudioUrl = resolvedRemoteAudioUrl,
        resolvedPublicArtworkUrl = resolvedPublicArtworkUrl,
        nowEpochMs = nowEpochMs,
    )
    val nextState =
        PodcastPlayerState(
            currentEntryId = plan.entryId,
            currentEpisodeTitle = stripInlineMathDelimiters(plan.episodeTitle),
            currentPodcastTitle = stripInlineMathDelimiters(plan.podcastTitle),
            currentArtworkUrl = plan.artworkUrl,
            currentRemoteAudioUrl = resolvedRemoteAudioUrl,
            mediaCategory = plan.mediaCategory,
            hasNextQueuedAudio = plan.hasNextQueuedAudio,
            isPlaying = true,
            isBuffering = true,
            positionMs = clampedPosMs,
            durationMs = safeDurationMs,
            playbackSpeed = clampPlaybackSpeed(plan.playbackSpeed),
            skipSilenceEnabled = plan.skipSilenceEnabled,
            globalSkipSilenceEnabled = plan.globalSkipSilenceEnabled,
            volumeBoost = plan.volumeBoost,
            globalVolumeBoost = plan.globalVolumeBoost,
            smartRewindEnabled = plan.smartRewindEnabled,
            sleepTimerMode = current.sleepTimerMode,
            sleepTimerRemainingSec = current.sleepTimerRemainingSec,
            chapters = plan.chapters,
        )
    val loadRequest =
        buildRetryLoadRequest(
            state = nextState,
            entryId = plan.entryId,
            source = plan.source.trim(),
            remoteAudioUrl = resolvedRemoteAudioUrl,
            publicArtworkUrl = resolvedPublicArtworkUrl,
            playWhenReady = true,
        )
    return loadRequest to nextState
}

@Suppress("LongParameterList")
private fun applyServiceResumedToRuntime(
    current: PodcastPlayerState,
    runtime: PlaybackSessionRuntime,
    plan: ResumablePlaybackPlan,
    clampedPosMs: Long,
    safeDurationMs: Long,
    resolvedRemoteAudioUrl: String?,
    resolvedPublicArtworkUrl: String?,
    nowEpochMs: Long,
) {
    val skipEndingMs = clampSkipTrimMs(plan.skipEndingSecs)
    val resolvedRoomProgress =
        plan.lastPersistedRoomProgress ?: clampedPosMs.toDouble() / safeDurationMs.toDouble()
    runtime.pendingResumeProgress = null
    runtime.estimatedResumeDurationMs = 0L
    runtime.pendingSkipIntroMs = 0L
    runtime.announceIntroSkip = false
    runtime.hasStructuredChapters = plan.hasStructuredChapters
    runtime.activeSkipEndingMs = skipEndingMs
    runtime.skipEndingBypassed =
        shouldBypassSkipEndingOnSeek(
            targetPosMs = clampedPosMs,
            durationMs = safeDurationMs,
            activeSkipEndingMs = skipEndingMs,
        )
    runtime.lastSkippedOutroSecs = null
    runtime.pauseAfterCompletion = false
    runtime.sleepTimerChapterIndex =
        if (current.sleepTimerMode == SleepTimerMode.EndOfChapter) {
            resolveChapterIndexAtPosition(plan.chapters, clampedPosMs)
        } else {
            null
        }
    runtime.pausedAtEpochMs = null
    runtime.activeSourceUriOrPath = plan.source.trim()
    runtime.activeRemoteAudioUrl = resolvedRemoteAudioUrl
    runtime.activePublicArtworkUrl = resolvedPublicArtworkUrl
    runtime.backendFailed = false
    runtime.backendSuppressed = false
    runtime.needsBackendLoad = false
    runtime.awaitingPostRestoreSyncReconcile = false
    runtime.sessionPersistenceSuppressed = false
    runtime.activeEntryArchivedAtSave = plan.wasArchivedAtSave
    runtime.lastPersistedEntryId = plan.entryId
    runtime.lastPersistedProgress = resolvedRoomProgress
    runtime.lastPersistedRoomProgress = resolvedRoomProgress
    runtime.restoredSavedAtEpochMs = 0L
    runtime.lastPositionMutationEpochMs = nowEpochMs
}

internal fun buildRecentLibraryRootMediaItem(): MediaItem =
    MediaItem.Builder()
        .setMediaId(MEDIA_ID_RECENT_ROOT)
        .setMediaMetadata(MediaMetadata.Builder().setIsBrowsable(true).setIsPlayable(false).build())
        .build()

/**
 * Builds a browse/display-only [MediaItem] carrying metadata and optional artwork bytes.
 * Intentionally omits `localConfiguration` and `requestMetadata` so local filesystem URIs are never
 * leaked to external MediaBrowser clients or SystemUI.
 */
internal fun buildSafeResumableBrowseMediaItem(
    metadata: AudioPlaybackMetadata,
    artworkBytes: ByteArray?,
): MediaItem =
    MediaItem.Builder()
        .setMediaId(metadata.entryId)
        .setMediaMetadata(buildMedia3Metadata(metadata, artworkBytes))
        .build()

internal fun buildPlayableResumptionMediaItem(
    plan: ResumablePlaybackPlan,
    uri: Uri?,
    artworkBytes: ByteArray?,
): MediaItem {
    val remoteAudioUrl =
        CastAudioSourceResolver.resolvePublicAudioUrl(
            remoteAudioUrl = plan.remoteAudioUrl,
            fallbackSource = plan.source,
        )
    val publicArtworkUrl =
        plan.publicArtworkUrl ?: CastAudioSourceResolver.resolvePublicArtworkUrl(plan.artworkUrl)
    val castExtras = buildCastExtrasOrNull(remoteAudioUrl, publicArtworkUrl)
    val effectiveMetadata =
        withCastExtras(
            buildMedia3Metadata(plan.toAudioPlaybackMetadata(), artworkBytes),
            castExtras,
        )
    // Intentionally omit requestMetadata.mediaUri: Media3 strips localConfiguration over IPC,
    // not requestMetadata, so omitting mediaUri prevents external controllers from seeing local
    // file:// paths while keeping the validated URI in localConfiguration for ExoPlayer.
    return MediaItem.Builder()
        .setMediaId(plan.entryId)
        .apply {
            if (uri != null) {
                setUri(uri)
            }
            if (castExtras != null) {
                setRequestMetadata(
                    MediaItem.RequestMetadata.Builder().setExtras(castExtras).build()
                )
            }
        }
        .setMediaMetadata(effectiveMetadata)
        .build()
}

internal sealed interface LibraryRootDecision {
    data class RecentRoot(val item: MediaItem) : LibraryRootDecision

    data class Error(val errorCode: Int) : LibraryRootDecision
}

internal sealed interface LibraryChildrenDecision {
    data class Items(val items: List<MediaItem>) : LibraryChildrenDecision

    data class Error(val errorCode: Int) : LibraryChildrenDecision
}

internal fun resolveLibraryRootDecision(isRecent: Boolean): LibraryRootDecision =
    if (isRecent) {
        LibraryRootDecision.RecentRoot(buildRecentLibraryRootMediaItem())
    } else {
        LibraryRootDecision.Error(SessionError.ERROR_NOT_SUPPORTED)
    }

internal fun resolveLibraryRootResult(
    params: MediaLibraryService.LibraryParams?
): LibraryResult<MediaItem> =
    when (val decision = resolveLibraryRootDecision(isRecent = params?.isRecent == true)) {
        is LibraryRootDecision.RecentRoot -> LibraryResult.ofItem(decision.item, params)
        is LibraryRootDecision.Error -> LibraryResult.ofError(decision.errorCode)
    }

internal suspend fun resolveLibraryChildrenDecision(
    host: PodcastPlaybackHost,
    currentPlayer: Player?,
    parentId: String,
    page: Int,
    pageSize: Int,
): LibraryChildrenDecision {
    if (parentId != MEDIA_ID_RECENT_ROOT) {
        return LibraryChildrenDecision.Error(SessionError.ERROR_NOT_SUPPORTED)
    }
    if (page > 0 || pageSize <= 0) {
        return LibraryChildrenDecision.Items(emptyList())
    }
    val resolved = resolveDisplayResumptionItem(host, currentPlayer)
    return LibraryChildrenDecision.Items(listOfNotNull(resolved?.first))
}

internal suspend fun resolveLibraryChildrenResult(
    host: PodcastPlaybackHost,
    currentPlayer: Player?,
    parentId: String,
    page: Int,
    pageSize: Int,
    params: MediaLibraryService.LibraryParams?,
): LibraryResult<ImmutableList<MediaItem>> =
    when (
        val decision =
            resolveLibraryChildrenDecision(
                host = host,
                currentPlayer = currentPlayer,
                parentId = parentId,
                page = page,
                pageSize = pageSize,
            )
    ) {
        is LibraryChildrenDecision.Items -> LibraryResult.ofItemList(decision.items, params)
        is LibraryChildrenDecision.Error -> LibraryResult.ofError(decision.errorCode)
    }

@OptIn(UnstableApi::class)
internal suspend fun resolvePlaybackResumptionForDisplay(
    host: PodcastPlaybackHost,
    currentPlayer: Player?,
): MediaSession.MediaItemsWithStartPosition {
    val (safeItem, positionMs) =
        resolveDisplayResumptionItem(host, currentPlayer)
            ?: throw UnsupportedOperationException(NO_RESUMABLE_SESSION_MESSAGE)
    return MediaSession.MediaItemsWithStartPosition(listOf(safeItem), 0, positionMs)
}

private suspend fun resolveDisplayResumptionItem(
    host: PodcastPlaybackHost,
    currentPlayer: Player?,
): Pair<MediaItem, Long>? {
    val plan = resolveReadOnlyPlan(host) ?: return null
    if (!isSafeAudioPlaybackSource(plan.source, host.allowedLocalAudioDirs)) return null
    val livePos = resolveLiveMatchingPositionMs(currentPlayer, plan.entryId)
    val effectivePos = (livePos ?: plan.positionMs).coerceIn(0L, plan.durationMs.coerceAtLeast(1L))
    val artworkBytes = runSuspendCatching {
        host.loadPlaybackArtworkBytes(
            entryId = plan.entryId,
            artworkUrl = plan.artworkUrl,
            timeoutMs = RESUMPTION_ARTWORK_TIMEOUT_MS,
        )
    }
        .getOrNull()
    val safeItem = buildSafeResumableBrowseMediaItem(plan.toAudioPlaybackMetadata(), artworkBytes)
    return safeItem to effectivePos
}

private suspend fun resolveReadOnlyPlan(host: PodcastPlaybackHost): ResumablePlaybackPlan? {
    val controller = host.playbackController
    return if (controller.state.value.hasActiveEpisode) {
        controller.snapshotActiveForResumption()
    } else {
        host.playbackResumptionCollaborator.resolvePersistedPlaybackPlan()
    }
}

private fun resolveLiveMatchingPositionMs(currentPlayer: Player?, entryId: String): Long? {
    if (currentPlayer == null || currentPlayer.mediaItemCount == 0) return null
    val mediaId = currentPlayer.currentMediaItem?.mediaId
    if (!mediaId.isNullOrBlank() && mediaId != entryId) return null
    return currentPlayer.currentPosition.takeIf { it >= 0L && it != C.TIME_UNSET }
}

@OptIn(UnstableApi::class)
@Suppress("LongParameterList")
internal suspend fun resolvePlaybackResumptionForPlayback(
    host: PodcastPlaybackHost,
    currentPlayer: Player,
    isSessionStillActive: () -> Boolean,
    isCastingActive: () -> Boolean,
    applyServicePlaybackConfig: (ResumablePlaybackPlan, MediaItem) -> Unit,
    clockMs: () -> Long = System::currentTimeMillis,
    uriResolver: (String) -> Uri? = ::defaultPlaybackUri,
    requireResolvedUri: Boolean = true,
): MediaSession.MediaItemsWithStartPosition {
    resolveAlreadyLoadedResumption(currentPlayer)?.let {
        return it
    }
    val controller = host.playbackController
    val currentState = controller.state.value
    val loadAlreadyInFlight =
        currentState.hasActiveEpisode &&
            currentState.isPlaying &&
            !controller.needsBackendLoad &&
            !controller.isBackendFailed
    check(!loadAlreadyInFlight) { "Playback load already in progress" }
    val expectedGeneration = controller.currentSessionGeneration()
    val plan =
        resolvePlanForPlayback(host)
            ?: throw UnsupportedOperationException(NO_RESUMABLE_SESSION_MESSAGE)
    val resolvedUri = validateResumablePlaybackSource(host, plan, uriResolver, requireResolvedUri)
    val artworkBytes = runSuspendCatching {
        host.loadPlaybackArtworkBytes(
            entryId = plan.entryId,
            artworkUrl = plan.artworkUrl,
            timeoutMs = PLAYBACK_START_ARTWORK_TIMEOUT_MS,
        )
    }
        .getOrNull()
    return commitResumedPlaybackOnMain(
        host = host,
        currentPlayer = currentPlayer,
        plan = plan,
        resolvedUri = resolvedUri,
        artworkBytes = artworkBytes,
        expectedGeneration = expectedGeneration,
        isSessionStillActive = isSessionStillActive,
        isCastingActive = isCastingActive,
        applyServicePlaybackConfig = applyServicePlaybackConfig,
        clockMs = clockMs,
    )
}

private fun validateResumablePlaybackSource(
    host: PodcastPlaybackHost,
    plan: ResumablePlaybackPlan,
    uriResolver: (String) -> Uri?,
    requireResolvedUri: Boolean,
): Uri? {
    if (!isSafeAudioPlaybackSource(plan.source, host.allowedLocalAudioDirs)) {
        throw UnsupportedOperationException(NO_RESUMABLE_SESSION_MESSAGE)
    }
    val resolvedUri = uriResolver(plan.source)
    if (requireResolvedUri && resolvedUri == null) {
        throw UnsupportedOperationException(NO_RESUMABLE_SESSION_MESSAGE)
    }
    return resolvedUri
}

@OptIn(UnstableApi::class)
private fun resolveAlreadyLoadedResumption(
    currentPlayer: Player
): MediaSession.MediaItemsWithStartPosition? {
    if (currentPlayer.mediaItemCount <= 0) return null
    val currentItem = currentPlayer.currentMediaItem ?: currentPlayer.getMediaItemAt(0)
    val livePos = currentPlayer.currentPosition.takeIf { it >= 0L && it != C.TIME_UNSET } ?: 0L
    return MediaSession.MediaItemsWithStartPosition(listOf(currentItem), 0, livePos)
}

private suspend fun resolvePlanForPlayback(host: PodcastPlaybackHost): ResumablePlaybackPlan? {
    val controller = host.playbackController
    val activePlan =
        if (controller.state.value.hasActiveEpisode) {
            controller.snapshotActiveForResumption()
        } else {
            null
        }
    if (activePlan != null) {
        val latestSource = runSuspendCatching {
            host.playbackResumptionCollaborator.resolveLatestAudioSource(activePlan.entryId)
        }
            .getOrNull()
        return if (latestSource != null) activePlan.copy(source = latestSource) else activePlan
    }
    return host.playbackResumptionCollaborator.resolvePersistedPlaybackPlan()
}

@OptIn(UnstableApi::class)
@Suppress("LongParameterList")
private fun commitResumedPlaybackOnMain(
    host: PodcastPlaybackHost,
    currentPlayer: Player,
    plan: ResumablePlaybackPlan,
    resolvedUri: Uri?,
    artworkBytes: ByteArray?,
    expectedGeneration: Long,
    isSessionStillActive: () -> Boolean,
    isCastingActive: () -> Boolean,
    applyServicePlaybackConfig: (ResumablePlaybackPlan, MediaItem) -> Unit,
    clockMs: () -> Long,
): MediaSession.MediaItemsWithStartPosition {
    val controller = host.playbackController
    val staleOrClobbered =
        !isSessionStillActive() ||
            currentPlayer.mediaItemCount > 0 ||
            controller.currentSessionGeneration() != expectedGeneration
    check(!staleOrClobbered) { "Playback state changed during resumption" }
    val safeDurationMs = plan.durationMs.coerceAtLeast(1L)
    val clampedPosMs = plan.positionMs.coerceIn(0L, safeDurationMs)
    val startPositionMs =
        computeSmartRewindTargetMs(
            pausedAtEpochMs = plan.pausedAtEpochMs,
            smartRewindEnabled = plan.smartRewindEnabled,
            nowEpochMs = clockMs(),
            currentPositionMs = clampedPosMs,
            mediaCategory = plan.mediaCategory,
        ) ?: clampedPosMs
    val mediaItem = buildPlayableResumptionMediaItem(plan, resolvedUri, artworkBytes)
    if (isCastingActive() && CastAudioSourceResolver.resolveMediaItemCastUrl(mediaItem) == null) {
        controller.handleCastPlaybackRejected(CastPlaybackBridge.NO_PUBLIC_CAST_URL_MESSAGE)
        throw UnsupportedOperationException(CastPlaybackBridge.NO_PUBLIC_CAST_URL_MESSAGE)
    }
    host.playbackResumptionCollaborator.recordResumedEntryInMemory(plan)
    val attached =
        controller.attachServiceResumedEntry(
            plan = plan,
            startPositionMs = startPositionMs,
            artworkBytes = artworkBytes,
            expectedGeneration = expectedGeneration,
        )
    check(attached) { "Playback state changed during resumption" }
    applyServicePlaybackConfig(plan, mediaItem)
    host.playbackResumptionCollaborator.scheduleRecordResumedPlaybackStarted(plan, controller)
    return MediaSession.MediaItemsWithStartPosition(listOf(mediaItem), 0, startPositionMs)
}

@OptIn(UnstableApi::class)
internal class RocheMediaLibrarySessionCallback(
    private val servicePackageName: String,
    private val host: PodcastPlaybackHost,
    private val isCastingActive: () -> Boolean,
    private val onTrustedMediaItemsResolved: () -> Unit = {},
    private val recordRequestedMediaItem: (MediaItem) -> Unit,
    private val onMediaButtonEventRequested: (MediaSession, Intent) -> Boolean,
    private val onPublicTransportCommand: (String) -> Unit,
    private val onTrustedCustomCommand: (MediaSession, String, Bundle) -> Unit,
    private val onGetChildrenAsync:
        (
            MediaLibraryService.MediaLibrarySession,
            String,
            Int,
            Int,
            MediaLibraryService.LibraryParams?,
        ) -> ListenableFuture<LibraryResult<ImmutableList<MediaItem>>>,
    private val onPlaybackResumptionAsync:
        (
            MediaSession,
            Boolean,
        ) -> ListenableFuture<MediaSession.MediaItemsWithStartPosition>,
) : MediaLibraryService.MediaLibrarySession.Callback {
    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): MediaSession.ConnectionResult {
        val isTrusted = controller.packageName == servicePackageName
        return MediaSession.ConnectionResult.accept(
            resolveTrustedSessionCommands(isTrusted),
            resolveControllerPlayerCmds(isTrusted),
        )
    }

    override fun onGetLibraryRoot(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<LibraryResult<MediaItem>> =
        Futures.immediateFuture(resolveLibraryRootResult(params))

    override fun onGetChildren(
        session: MediaLibraryService.MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> =
        if (parentId != MEDIA_ID_RECENT_ROOT) {
            Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_NOT_SUPPORTED))
        } else {
            onGetChildrenAsync(session, parentId, page, pageSize, params)
        }

    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        isForPlayback: Boolean,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> =
        onPlaybackResumptionAsync(mediaSession, isForPlayback)

    override fun onAddMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
    ): ListenableFuture<MutableList<MediaItem>> {
        val resolved =
            resolveSafeServiceMediaItems(
                isTrustedCaller = controller.packageName == servicePackageName,
                mediaItems = mediaItems,
                allowedLocalDirs = host.allowedLocalAudioDirs,
            )
        val first = resolved.firstOrNull()
        if (first != null) {
            onTrustedMediaItemsResolved()
            if (
                isCastingActive() && CastAudioSourceResolver.resolveMediaItemCastUrl(first) == null
            ) {
                host.playbackController.handleCastPlaybackRejected(
                    CastPlaybackBridge.NO_PUBLIC_CAST_URL_MESSAGE
                )
                return Futures.immediateFuture(mutableListOf())
            }
            recordRequestedMediaItem(first)
        }
        return Futures.immediateFuture(resolved.toMutableList())
    }

    override fun onMediaButtonEvent(
        session: MediaSession,
        controllerInfo: MediaSession.ControllerInfo,
        intent: Intent,
    ): Boolean = onMediaButtonEventRequested(session, intent)

    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle,
    ): ListenableFuture<SessionResult> {
        val action = customCommand.customAction
        val isTrusted = controller.packageName == servicePackageName
        return when {
            !isCustomSessionActionAllowed(action, isTrusted) -> {
                Futures.immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
            }
            action in PUBLIC_TRANSPORT_SESSION_ACTIONS -> {
                onPublicTransportCommand(action)
                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            else -> {
                onTrustedCustomCommand(session, action, args)
                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
        }
    }
}
