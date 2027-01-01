package com.grayvines.roche.playback

import com.grayvines.roche.core.isHttpOrHttpsUrl
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.core.parseSqliteOrRfc3339Instant
import com.grayvines.roche.core.toSafeEpochMilli
import com.grayvines.roche.data.FeedPlaybackTarget
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.playback.cast.CastAudioSourceResolver
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

internal const val ROOM_SYNC_GRACE_MS = 5_000L
internal const val ROOM_PROGRESS_CHANGE_EPSILON = 0.002
internal const val COMPLETED_RESTORE_PROGRESS_THRESHOLD = 0.98
private const val MS_PER_SECOND = 1_000L

internal sealed interface RestoredPositionOutcome {
    data object Finished : RestoredPositionOutcome

    data class Position(
        val positionMs: Long,
        val durationMs: Long,
        val reconciledFromRoom: Boolean = false,
    ) : RestoredPositionOutcome
}

internal fun isRoomStrictlyNewerThanSnapshot(
    entry: InboxEntry,
    snapshot: PersistedPlaybackSession,
): Boolean {
    val roomUpdatedAtMs =
        parseSqliteOrRfc3339Instant(entry.interactionUpdatedAt)?.toSafeEpochMilli()
    return roomUpdatedAtMs != null && roomUpdatedAtMs > snapshot.savedAtEpochMs + ROOM_SYNC_GRACE_MS
}

internal fun isEntryEligibleForRestore(
    entry: InboxEntry,
    snapshot: PersistedPlaybackSession,
    roomIsStrictlyNewer: Boolean,
): Boolean {
    if (entry.isFinished || !entry.isPlayableAudio) return false
    val dismissedAfterSave =
        entry.isArchived &&
            !snapshot.wasArchivedAtSave &&
            (entry.inFeedInbox || roomIsStrictlyNewer)
    return !dismissedAfterSave
}

internal fun reconcileRestoredPositionMs(
    entry: InboxEntry,
    snapshot: PersistedPlaybackSession,
): RestoredPositionOutcome {
    val effectiveDurationMs =
        snapshot.durationMs.takeIf { it > 0L }
            ?: parseDurationToSecondsLong(entry.duration)?.times(MS_PER_SECOND)
            ?: DEFAULT_FALLBACK_DURATION_MS
    val roomIsNewer = isRoomStrictlyNewerThanSnapshot(entry, snapshot)
    val roomProgressActuallyChanged =
        snapshot.lastPersistedRoomProgress == null ||
            abs(entry.readProgress - snapshot.lastPersistedRoomProgress) >=
                ROOM_PROGRESS_CHANGE_EPSILON
    return if (roomIsNewer && roomProgressActuallyChanged) {
        if (entry.readProgress >= COMPLETED_RESTORE_PROGRESS_THRESHOLD) {
            RestoredPositionOutcome.Finished
        } else {
            val reconciledMs =
                (effectiveDurationMs * entry.readProgress.coerceIn(0.0, 1.0))
                    .roundToLong()
                    .coerceIn(0L, effectiveDurationMs)
            RestoredPositionOutcome.Position(
                positionMs = reconciledMs,
                durationMs = effectiveDurationMs,
                reconciledFromRoom = true,
            )
        }
    } else {
        RestoredPositionOutcome.Position(
            positionMs = snapshot.positionMs.coerceIn(0L, effectiveDurationMs),
            durationMs = effectiveDurationMs,
            reconciledFromRoom = false,
        )
    }
}

internal fun isRestorableAudioSource(source: String): Boolean {
    val trimmed = source.trim()
    if (trimmed.isEmpty()) return false
    return isHttpOrHttpsUrl(trimmed) ||
        trimmed.startsWith("file:", ignoreCase = true) ||
        trimmed.startsWith("/")
}

internal fun buildPersistedSessionSnapshot(
    state: PodcastPlayerState,
    runtime: PlaybackSessionRuntime,
    nowEpochMs: Long,
    positionOverrideMs: Long? = null,
    durationOverrideMs: Long? = null,
    preserveTimestampWhenPaused: Boolean = false,
): PersistedPlaybackSession? {
    if (runtime.sessionPersistenceSuppressed) return null
    val entryId = state.currentEntryId?.takeIf { it.isNotBlank() } ?: return null
    val savedAtMs =
        if (
            preserveTimestampWhenPaused &&
                !state.isPlaying &&
                runtime.lastPositionMutationEpochMs > 0L
        ) {
            runtime.lastPositionMutationEpochMs
        } else {
            nowEpochMs
        }
    val effectiveDurationMs =
        durationOverrideMs?.takeIf { it > 0L } ?: state.durationMs.coerceAtLeast(0L)
    val effectivePositionMs = (positionOverrideMs ?: state.positionMs).coerceAtLeast(0L)
    return PersistedPlaybackSession(
        entryId = entryId,
        positionMs = effectivePositionMs,
        durationMs = effectiveDurationMs,
        savedAtEpochMs = savedAtMs,
        pausedAtEpochMs = if (state.isPlaying) null else runtime.pausedAtEpochMs,
        wasPlaying = state.isPlaying,
        wasArchivedAtSave = runtime.activeEntryArchivedAtSave,
        lastPersistedRoomProgress = runtime.lastPersistedRoomProgress,
    )
}

internal fun buildLifecycleSessionSnapshot(
    state: PodcastPlayerState,
    runtime: PlaybackSessionRuntime,
    nowEpochMs: Long,
    livePositionMs: Long?,
    liveDurationMs: Long?,
): PersistedPlaybackSession? {
    if (!state.hasActiveEpisode || runtime.sessionPersistenceSuppressed) return null
    return if (!state.isPlaying) {
        buildPersistedSessionSnapshot(
            state = state,
            runtime = runtime,
            nowEpochMs = nowEpochMs,
            preserveTimestampWhenPaused = true,
        )
    } else {
        runtime.lastPositionMutationEpochMs = nowEpochMs
        buildPersistedSessionSnapshot(
            state = state,
            runtime = runtime,
            nowEpochMs = nowEpochMs,
            positionOverrideMs = if (state.isBuffering) null else livePositionMs,
            durationOverrideMs = liveDurationMs,
        )
    }
}

internal data class ResolvedEntryPlaybackSettings(
    val speed: Float,
    val skipSilenceEnabled: Boolean,
    val volumeBoost: VolumeBoost,
    val skipIntroSecs: Int,
    val skipEndingSecs: Int,
)

internal fun resolveEntryPlaybackSettings(
    entry: InboxEntry,
    feedTarget: FeedPlaybackTarget?,
    settings: Settings,
    sameEntryMusicSpeedOverride: Float? = null,
): ResolvedEntryPlaybackSettings {
    val isMusic = AudioMediaCategory.fromEntryKind(entry.entryKind) == AudioMediaCategory.MUSIC
    return if (isMusic) {
        ResolvedEntryPlaybackSettings(
            speed = sameEntryMusicSpeedOverride ?: Settings.DEFAULT_PLAYBACK_SPEED,
            skipSilenceEnabled = false,
            volumeBoost = VolumeBoost.OFF,
            skipIntroSecs = 0,
            skipEndingSecs = 0,
        )
    } else {
        ResolvedEntryPlaybackSettings(
            speed = feedTarget?.customPlaybackSpeed ?: settings.defaultPlaybackSpeed,
            skipSilenceEnabled =
                resolveEffectiveSkipSilence(feedTarget?.skipSilence, settings.skipSilenceEnabled),
            volumeBoost =
                resolveEffectiveVolumeBoost(feedTarget?.volumeBoost, settings.defaultVolumeBoost),
            skipIntroSecs = feedTarget?.skipIntroSecs ?: 0,
            skipEndingSecs = feedTarget?.skipEndingSecs ?: 0,
        )
    }
}

internal sealed interface HydratedPersistedSession {
    data object None : HydratedPersistedSession

    data object Stale : HydratedPersistedSession

    data class Ready(
        val spec: RestoredPausedEntrySpec,
        val resolvedId: String,
        val snapshotEntryId: String,
        val reconciledFromRoom: Boolean,
    ) : HydratedPersistedSession
}

internal suspend fun hydratePersistedSessionFromStore(
    repository: RocheRepository,
    settingsRepository: SettingsRepository,
    sessionPersistence: PlaybackSessionPersistence,
): HydratedPersistedSession {
    val snapshot = sessionPersistence.load() ?: return HydratedPersistedSession.None
    val resolvedId = repository.catalog.followMergedId(snapshot.entryId) ?: snapshot.entryId
    val entry = repository.inbox.loadInboxEntry(resolvedId) ?: return HydratedPersistedSession.Stale
    val outcome =
        validateAndReconcileEntry(entry, snapshot) ?: return HydratedPersistedSession.Stale
    val source =
        withContext(repository.dispatchers.io) {
            repository.inbox.resolveAudioPlaybackSource(entry)
        }
    if (!isRestorableAudioSource(source)) return HydratedPersistedSession.Stale
    val spec =
        buildRestoredPausedEntrySpec(
            repository = repository,
            settingsRepository = settingsRepository,
            entry = entry,
            snapshot = snapshot,
            source = source,
            outcome = outcome,
        )
    return HydratedPersistedSession.Ready(
        spec = spec,
        resolvedId = resolvedId,
        snapshotEntryId = snapshot.entryId,
        reconciledFromRoom = outcome.reconciledFromRoom,
    )
}

internal suspend fun hydrateAndRestorePlaybackSession(
    repository: RocheRepository,
    settingsRepository: SettingsRepository,
    sessionPersistence: PlaybackSessionPersistence,
    playerController: PodcastPlayerController,
): Boolean {
    if (playerController.state.value.hasActiveEpisode) return false
    val expectedGen = playerController.currentSessionGeneration()
    return when (
        val hydrated =
            hydratePersistedSessionFromStore(
                repository = repository,
                settingsRepository = settingsRepository,
                sessionPersistence = sessionPersistence,
            )
    ) {
        HydratedPersistedSession.None -> {
            false
        }
        HydratedPersistedSession.Stale -> {
            playerController.clearPersistedSessionIfGenerationMatches(expectedGen)
            false
        }
        is HydratedPersistedSession.Ready -> {
            repository.domainStreams.recentEntries.record(listOf(hydrated.spec.entry))
            val restored = playerController.restorePausedEntry(hydrated.spec, expectedGen)
            if (
                restored &&
                    (hydrated.resolvedId != hydrated.snapshotEntryId || hydrated.reconciledFromRoom)
            ) {
                playerController.persistSessionSnapshotNow(preserveTimestampWhenPaused = true)
            }
            restored
        }
    }
}

private fun validateAndReconcileEntry(
    entry: InboxEntry,
    snapshot: PersistedPlaybackSession,
): RestoredPositionOutcome.Position? {
    val roomIsStrictlyNewer = isRoomStrictlyNewerThanSnapshot(entry, snapshot)
    if (!isEntryEligibleForRestore(entry, snapshot, roomIsStrictlyNewer)) return null
    return reconcileRestoredPositionMs(entry, snapshot) as? RestoredPositionOutcome.Position
}

private suspend fun buildRestoredPausedEntrySpec(
    repository: RocheRepository,
    settingsRepository: SettingsRepository,
    entry: InboxEntry,
    snapshot: PersistedPlaybackSession,
    source: String,
    outcome: RestoredPositionOutcome.Position,
): RestoredPausedEntrySpec {
    val settings = settingsRepository.latestSettings ?: settingsRepository.settings.first()
    val feedTarget = entry.feedId?.let { repository.feeds.loadFeedPlaybackTarget(it) }
    val queueIds = repository.audioQueue.getQueueEntryIds()
    val queueEntries = repository.inbox.loadInboxEntriesByIds(queueIds)
    val hasNext = hasNextQueuedAudio(queueEntries, queueIds, excludeEntryId = entry.id)
    val config = resolveEntryPlaybackSettings(entry, feedTarget, settings)
    val remoteAudioUrl = repository.inbox.resolveRemoteAudioUrl(entry)
    val restoredPausedAt =
        if (outcome.reconciledFromRoom) {
            null
        } else {
            snapshot.pausedAtEpochMs ?: snapshot.savedAtEpochMs.takeIf { snapshot.wasPlaying }
        }
    val baselineRoomProgress =
        if (outcome.reconciledFromRoom) {
            entry.readProgress.coerceIn(0.0, 1.0)
        } else {
            snapshot.lastPersistedRoomProgress ?: entry.readProgress.coerceIn(0.0, 1.0)
        }
    val restoredSavedAtEpochMs =
        if (outcome.reconciledFromRoom) {
            parseSqliteOrRfc3339Instant(entry.interactionUpdatedAt)?.toSafeEpochMilli()
                ?: snapshot.savedAtEpochMs
        } else {
            snapshot.savedAtEpochMs
        }
    return RestoredPausedEntrySpec(
        entry = entry,
        sourceUriOrPath = source,
        positionMs = outcome.positionMs,
        durationMs = outcome.durationMs,
        speed = config.speed,
        skipSilenceEnabled = config.skipSilenceEnabled,
        hasNextQueuedAudio = hasNext,
        smartRewindEnabled = settings.smartRewindEnabled,
        remoteAudioUrl = remoteAudioUrl,
        skipEndingSecs = config.skipEndingSecs,
        globalSkipSilenceEnabled = settings.skipSilenceEnabled,
        volumeBoost = config.volumeBoost,
        globalVolumeBoost = settings.defaultVolumeBoost,
        pausedAtEpochMs = restoredPausedAt,
        wasArchivedAtSave = snapshot.wasArchivedAtSave,
        lastPersistedRoomProgress = baselineRoomProgress,
        savedAtEpochMs = restoredSavedAtEpochMs,
    )
}

internal fun reconcileRestoredPausedSessionAfterSync(
    playerController: PodcastPlayerController,
    currentEntryId: String,
    activeEntry: InboxEntry?,
    expectedGeneration: Long,
) {
    val state = playerController.state.value
    val staleOrPlaying =
        playerController.currentSessionGeneration() != expectedGeneration ||
            state.currentEntryId != currentEntryId ||
            state.isPlaying
    if (
        staleOrPlaying ||
            !playerController.needsBackendLoad ||
            !playerController.awaitingPostRestoreSyncReconcile
    ) {
        return
    }
    if (activeEntry == null) {
        playerController.clearRestoredPausedEntryIfMatches(currentEntryId, expectedGeneration)
        return
    }
    val baseline = playerController.currentRestoredSessionBaseline() ?: return
    val roomIsStrictlyNewer = isRoomStrictlyNewerThanSnapshot(activeEntry, baseline)
    val ineligible = !isEntryEligibleForRestore(activeEntry, baseline, roomIsStrictlyNewer)
    if (ineligible) {
        playerController.clearRestoredPausedEntryIfMatches(currentEntryId, expectedGeneration)
        return
    }
    when (val outcome = reconcileRestoredPositionMs(activeEntry, baseline)) {
        RestoredPositionOutcome.Finished -> {
            playerController.clearRestoredPausedEntryIfMatches(currentEntryId, expectedGeneration)
        }
        is RestoredPositionOutcome.Position -> {
            if (outcome.reconciledFromRoom) {
                val roomUpdatedAtMs =
                    parseSqliteOrRfc3339Instant(activeEntry.interactionUpdatedAt)
                        ?.toSafeEpochMilli()
                playerController.applyRestoredRemoteProgressUpdate(
                    entryId = currentEntryId,
                    positionMs = outcome.positionMs,
                    durationMs = outcome.durationMs,
                    roomProgress = activeEntry.readProgress.coerceIn(0.0, 1.0),
                    updatedSavedAtEpochMs = roomUpdatedAtMs,
                    expectedGeneration = expectedGeneration,
                )
            }
        }
    }
}

internal data class RestoredPausedEntrySpec(
    val entry: InboxEntry,
    val sourceUriOrPath: String,
    val positionMs: Long,
    val durationMs: Long,
    val speed: Float,
    val skipSilenceEnabled: Boolean,
    val hasNextQueuedAudio: Boolean = false,
    val smartRewindEnabled: Boolean = true,
    val remoteAudioUrl: String? = CastAudioSourceResolver.resolveEntryPublicAudioUrl(entry),
    val skipEndingSecs: Int = 0,
    val globalSkipSilenceEnabled: Boolean = skipSilenceEnabled,
    val volumeBoost: VolumeBoost = VolumeBoost.DEFAULT_FOR_PODCAST,
    val globalVolumeBoost: VolumeBoost = volumeBoost,
    val pausedAtEpochMs: Long? = null,
    val wasArchivedAtSave: Boolean = entry.isArchived,
    val lastPersistedRoomProgress: Double? = entry.readProgress.coerceIn(0.0, 1.0),
    val savedAtEpochMs: Long = System.currentTimeMillis(),
)

internal fun PodcastPlayerController.restorePausedEntry(
    entry: InboxEntry,
    sourceUriOrPath: String,
    positionMs: Long,
    durationMs: Long,
    speed: Float,
    skipSilenceEnabled: Boolean,
    expectedGeneration: Long,
    hasNextQueuedAudio: Boolean = false,
    smartRewindEnabled: Boolean = true,
    remoteAudioUrl: String? = CastAudioSourceResolver.resolveEntryPublicAudioUrl(entry),
    skipEndingSecs: Int = 0,
    globalSkipSilenceEnabled: Boolean = skipSilenceEnabled,
    volumeBoost: VolumeBoost = VolumeBoost.DEFAULT_FOR_PODCAST,
    globalVolumeBoost: VolumeBoost = volumeBoost,
    pausedAtEpochMs: Long? = null,
    wasArchivedAtSave: Boolean = entry.isArchived,
    lastPersistedRoomProgress: Double? = entry.readProgress.coerceIn(0.0, 1.0),
    savedAtEpochMs: Long = System.currentTimeMillis(),
): Boolean =
    restorePausedEntry(
        spec =
            RestoredPausedEntrySpec(
                entry = entry,
                sourceUriOrPath = sourceUriOrPath,
                positionMs = positionMs,
                durationMs = durationMs,
                speed = speed,
                skipSilenceEnabled = skipSilenceEnabled,
                hasNextQueuedAudio = hasNextQueuedAudio,
                smartRewindEnabled = smartRewindEnabled,
                remoteAudioUrl = remoteAudioUrl,
                skipEndingSecs = skipEndingSecs,
                globalSkipSilenceEnabled = globalSkipSilenceEnabled,
                volumeBoost = volumeBoost,
                globalVolumeBoost = globalVolumeBoost,
                pausedAtEpochMs = pausedAtEpochMs,
                wasArchivedAtSave = wasArchivedAtSave,
                lastPersistedRoomProgress = lastPersistedRoomProgress,
                savedAtEpochMs = savedAtEpochMs,
            ),
        expectedGeneration = expectedGeneration,
    )

internal fun applyRestoredRemoteProgressToState(
    current: PodcastPlayerState,
    runtime: PlaybackSessionRuntime,
    entryId: String,
    positionMs: Long,
    durationMs: Long,
    roomProgress: Double,
    updatedSavedAtEpochMs: Long,
): PodcastPlayerState? {
    if (current.currentEntryId != entryId || current.isPlaying) return null
    if (!runtime.needsBackendLoad || !runtime.awaitingPostRestoreSyncReconcile) return null
    val safeDurationMs = durationMs.coerceAtLeast(1L)
    val clampedPosMs = positionMs.coerceIn(0L, safeDurationMs)
    runtime.lastPersistedRoomProgress = roomProgress
    runtime.lastPersistedProgress = roomProgress
    runtime.restoredSavedAtEpochMs = updatedSavedAtEpochMs
    runtime.lastPositionMutationEpochMs = updatedSavedAtEpochMs
    runtime.pausedAtEpochMs = null
    runtime.skipEndingBypassed =
        shouldBypassSkipEndingOnSeek(
            targetPosMs = clampedPosMs,
            durationMs = safeDurationMs,
            activeSkipEndingMs = runtime.activeSkipEndingMs,
        )
    return current.copy(positionMs = clampedPosMs, durationMs = safeDurationMs)
}

internal class PlaybackSessionCoordinator(
    private val state: MutableStateFlow<PodcastPlayerState>,
    private val runtime: PlaybackSessionRuntime,
    private val sessionPersistence: PlaybackSessionPersistence,
    private val clockMs: () -> Long,
    private val cancelTicker: () -> Unit,
) {
    private val sessionMutationSeq = AtomicLong(0L)
    private val lock = Any()

    fun currentGeneration(): Long = sessionMutationSeq.get()

    fun currentRestoredBaseline(): PersistedPlaybackSession? =
        synchronized(lock) {
            buildPersistedSessionSnapshot(state.value, runtime, runtime.restoredSavedAtEpochMs)
        }

    fun persistNow(preserveTimestampWhenPaused: Boolean = false) {
        synchronized(lock) {
            buildPersistedSessionSnapshot(
                    state = state.value,
                    runtime = runtime,
                    nowEpochMs = clockMs(),
                    preserveTimestampWhenPaused = preserveTimestampWhenPaused,
                )
                ?.let(sessionPersistence::scheduleSave)
        }
    }

    fun persistWithLivePosition(livePositionMs: Long? = null, liveDurationMs: Long? = null) {
        synchronized(lock) {
            buildLifecycleSessionSnapshot(
                    state = state.value,
                    runtime = runtime,
                    nowEpochMs = clockMs(),
                    livePositionMs = livePositionMs,
                    liveDurationMs = liveDurationMs,
                )
                ?.let(sessionPersistence::scheduleSave)
        }
    }

    fun clearIfGenerationMatches(expectedGeneration: Long): Boolean =
        synchronized(lock) {
            val matches =
                sessionMutationSeq.get() == expectedGeneration && !state.value.hasActiveEpisode
            if (matches) sessionPersistence.scheduleClear()
            matches
        }

    fun syncArchivedAtSave(entryId: String, archivedAtSave: Boolean) {
        synchronized(lock) {
            val matches =
                state.value.currentEntryId == entryId && !runtime.sessionPersistenceSuppressed
            if (matches && runtime.activeEntryArchivedAtSave != archivedAtSave) {
                runtime.activeEntryArchivedAtSave = archivedAtSave
                buildPersistedSessionSnapshot(
                        state = state.value,
                        runtime = runtime,
                        nowEpochMs = clockMs(),
                        preserveTimestampWhenPaused = true,
                    )
                    ?.let(sessionPersistence::scheduleSave)
            }
        }
    }

    fun restorePausedEntry(spec: RestoredPausedEntrySpec, expectedGeneration: Long): Boolean =
        synchronized(lock) {
            if (sessionMutationSeq.get() != expectedGeneration || state.value.hasActiveEpisode) {
                return false
            }
            sessionMutationSeq.incrementAndGet()
            state.value = prepareAndBuildRestoredPausedState(runtime, spec)
            true
        }

    fun snapshotActiveForResumption(): ResumablePlaybackPlan? =
        synchronized(lock) { buildActiveResumptionPlanFromController(state.value, runtime) }

    fun commitServiceResumedEntry(
        plan: ResumablePlaybackPlan,
        startPositionMs: Long,
        expectedGeneration: Long,
    ): AudioLoadRequest? =
        synchronized(lock) {
            if (sessionMutationSeq.get() != expectedGeneration) return null
            sessionMutationSeq.incrementAndGet()
            cancelTicker()
            val (loadRequest, nextState) =
                prepareAndBuildServiceResumedState(
                    current = state.value,
                    runtime = runtime,
                    plan = plan,
                    startPositionMs = startPositionMs,
                    nowEpochMs = clockMs(),
                )
            state.value = nextState
            loadRequest
        }

    fun clearRestoredPausedEntryIfMatches(entryId: String, expectedGeneration: Long): Boolean =
        synchronized(lock) {
            val current = state.value
            val matches =
                sessionMutationSeq.get() == expectedGeneration &&
                    current.currentEntryId == entryId &&
                    !current.isPlaying
            val eligible =
                matches && runtime.needsBackendLoad && runtime.awaitingPostRestoreSyncReconcile
            if (eligible) {
                sessionMutationSeq.incrementAndGet()
                cancelTicker()
                runtime.reset()
                sessionPersistence.scheduleClear()
                state.value = PodcastPlayerState()
            }
            eligible
        }

    @Suppress("LongParameterList")
    fun applyRestoredRemoteProgressUpdate(
        entryId: String,
        positionMs: Long,
        durationMs: Long,
        roomProgress: Double,
        updatedSavedAtEpochMs: Long?,
        expectedGeneration: Long,
    ) {
        synchronized(lock) {
            if (sessionMutationSeq.get() != expectedGeneration) return
            val updated =
                applyRestoredRemoteProgressToState(
                    state.value,
                    runtime,
                    entryId,
                    positionMs,
                    durationMs,
                    roomProgress,
                    updatedSavedAtEpochMs ?: clockMs(),
                ) ?: return
            state.value = updated
            buildPersistedSessionSnapshot(
                    state = updated,
                    runtime = runtime,
                    nowEpochMs = clockMs(),
                    preserveTimestampWhenPaused = true,
                )
                ?.let(sessionPersistence::scheduleSave)
        }
    }

    fun <T> commitPlayEntry(
        buildTransition: () -> Pair<T, PodcastPlayerState>
    ): Pair<T, PodcastPlayerState> =
        synchronized(lock) {
            sessionMutationSeq.incrementAndGet()
            buildTransition().also { (_, built) ->
                runtime.lastPositionMutationEpochMs = clockMs()
                state.value = built
            }
        }

    fun prepareReloadAndStart(): AudioLoadRequest? =
        synchronized(lock) {
            val refreshed = state.value
            val entryId = refreshed.currentEntryId ?: return null
            sessionMutationSeq.incrementAndGet()
            runtime.backendFailed = false
            runtime.backendSuppressed = false
            runtime.needsBackendLoad = false
            runtime.awaitingPostRestoreSyncReconcile = false
            runtime.lastPositionMutationEpochMs = clockMs()
            runtime.skipEndingBypassed =
                shouldBypassSkipEndingOnSeek(
                    refreshed.positionMs,
                    refreshed.durationMs,
                    runtime.activeSkipEndingMs,
                )
            state.value = refreshed.copy(isBuffering = true, isPlaying = true)
            buildRetryLoadRequestFromRuntime(refreshed, entryId, runtime)
        }

    fun prepareActiveSourceReload(
        entryId: String,
        sourceUriOrPath: String,
        remoteAudioUrl: String?,
        livePositionMs: Long?,
    ): AudioLoadRequest? =
        synchronized(lock) {
            val current = state.value
            val normalizedSource = sourceUriOrPath.trim()
            val canReload =
                current.currentEntryId == entryId &&
                    !current.isBuffering &&
                    !runtime.needsBackendLoad &&
                    normalizedSource.isNotEmpty() &&
                    normalizedSource != runtime.activeSourceUriOrPath.trim()
            if (!canReload) return null
            val resolvedRemote =
                CastAudioSourceResolver.resolvePublicAudioUrl(remoteAudioUrl, fallbackSource = null)
            val wasPlaying = current.isPlaying
            val preservedPos =
                (livePositionMs ?: current.positionMs).coerceIn(
                    0L,
                    current.durationMs.coerceAtLeast(1L),
                )
            sessionMutationSeq.incrementAndGet()
            if (wasPlaying) cancelTicker()
            runtime.activeSourceUriOrPath = normalizedSource
            runtime.activeRemoteAudioUrl = resolvedRemote
            runtime.backendFailed = false
            runtime.backendSuppressed = false
            runtime.pendingResumeProgress = null
            runtime.estimatedResumeDurationMs = 0L
            runtime.pendingSkipIntroMs = 0L
            runtime.announceIntroSkip = false
            val updatedState =
                current.copy(
                    currentRemoteAudioUrl = resolvedRemote,
                    positionMs = preservedPos,
                    isPlaying = wasPlaying,
                    isBuffering = wasPlaying,
                )
            state.value = updatedState
            buildRetryLoadRequestFromRuntime(
                state = updatedState,
                entryId = entryId,
                runtime = runtime,
                playWhenReady = wasPlaying,
            )
        }

    fun applyUserSeek(positionMs: Long): Pair<Long, Boolean>? =
        synchronized(lock) {
            val current = state.value
            if (!current.hasActiveEpisode) return null
            sessionMutationSeq.incrementAndGet()
            val clamped = positionMs.coerceIn(0L, current.durationMs.coerceAtLeast(1L))
            val nowMs = clockMs()
            runtime.restoredSavedAtEpochMs = nowMs
            runtime.lastPositionMutationEpochMs = nowMs
            runtime.awaitingPostRestoreSyncReconcile = false
            state.value = applySeekToRuntimeAndState(current, runtime, clamped)
            clamped to !runtime.needsBackendLoad
        }

    fun applyExternalSeek(positionMs: Long, minDeltaMs: Long): Boolean =
        synchronized(lock) {
            val current = state.value
            val clamped = positionMs.coerceIn(0L, current.durationMs.coerceAtLeast(1L))
            val shouldApply =
                current.hasActiveEpisode && abs(clamped - current.positionMs) >= minDeltaMs
            if (shouldApply) {
                runtime.awaitingPostRestoreSyncReconcile = false
                runtime.lastPositionMutationEpochMs = clockMs()
                state.value = applySeekToRuntimeAndState(current, runtime, clamped)
            }
            shouldApply
        }

    fun beginReset(clearPersistedSession: Boolean): Pair<Long, Boolean> =
        synchronized(lock) {
            val seq = sessionMutationSeq.incrementAndGet()
            cancelTicker()
            val needsLoad = runtime.needsBackendLoad
            runtime.reset()
            if (clearPersistedSession) sessionPersistence.scheduleClear()
            seq to needsLoad
        }

    fun finishReset(resetSeq: Long) {
        synchronized(lock) {
            if (sessionMutationSeq.get() == resetSeq) {
                state.value = PodcastPlayerState()
            }
        }
    }

    fun markTerminalCompletionClear() {
        synchronized(lock) {
            runtime.sessionPersistenceSuppressed = true
            sessionPersistence.scheduleClear()
        }
    }
}
