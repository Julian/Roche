package com.grayvines.roche.playback

import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.data.local.AudioQueuePlacement
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.settings.clampPlaybackSpeed
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.model.VolumeBoost
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val UP_NEXT_TITLE_LIMIT = 36

class PodcastPlaybackOrchestrator(
    private val repository: RocheRepository,
    private val settingsRepository: SettingsRepository,
    private val sessionPersistence: PlaybackSessionPersistence = NoOpPlaybackSessionPersistence,
) {
    private val pendingRotationLock = Any()
    private val pendingRotatedToEndIds = ArrayList<String>()
    private val restoreAttempted = AtomicBoolean(false)

    suspend fun restorePersistedSessionIfNeeded(
        playerController: PodcastPlayerController
    ): Boolean {
        if (!restoreAttempted.compareAndSet(false, true)) return false
        return try {
            hydrateAndRestorePlaybackSession(
                repository = repository,
                settingsRepository = settingsRepository,
                sessionPersistence = sessionPersistence,
                playerController = playerController,
            )
        } catch (cancelled: CancellationException) {
            restoreAttempted.set(false)
            throw cancelled
        }
    }

    internal fun syncPlayerFromLatestSettings(
        playerController: PodcastPlayerController,
        fallbackEntries: List<InboxEntry>? = null,
        fallbackFeeds: List<FeedItem>? = null,
        fallbackQueueIds: List<String>? = null,
        fallbackSmartRewind: Boolean? = null,
        fallbackSkipSilence: Boolean? = null,
        fallbackVolumeBoost: VolumeBoost? = null,
    ) {
        synchronized(playerController.settingsSyncLock) {
            val latestSettings = settingsRepository.latestSettings
            val cachedAudio = repository.domainStreams.latestPlaybackAudio
            val effectiveEntries = fallbackEntries ?: cachedAudio?.entries
            val effectiveFeeds = fallbackFeeds ?: cachedAudio?.feeds
            val effectiveQueueIds = fallbackQueueIds ?: cachedAudio?.audioQueueEntryIds
            val currentEntryId = playerController.state.value.currentEntryId
            if (effectiveEntries != null && effectiveQueueIds != null) {
                val hasNext =
                    hasNextQueuedAudio(
                        effectiveEntries,
                        effectiveQueueIds,
                        excludeEntryId = currentEntryId,
                    )
                playerController.updateHasNextQueuedAudio(hasNext)
            }
            val activeEntry =
                findActiveEntryForSync(currentEntryId, fallbackEntries, cachedAudio?.entries)
            val previousCategory = playerController.state.value.mediaCategory
            val activeCategory = resolveAndSyncActiveMediaCategory(playerController, activeEntry)
            val categoryFlipped = activeEntry != null && activeCategory != previousCategory
            val activeFeed =
                activeEntry?.feedId?.let { fid -> effectiveFeeds?.firstOrNull { it.id == fid } }
            val canSyncOverrides =
                canSyncActiveOverrides(currentEntryId, activeEntry, activeFeed, fallbackFeeds)
            applySyncedSettingsToController(
                playerController = playerController,
                latestSettings = latestSettings,
                activeCategory = activeCategory,
                categoryFlipped = categoryFlipped,
                activeFeed = activeFeed,
                canSyncOverrides = canSyncOverrides,
                fallbackSmartRewind = fallbackSmartRewind,
                fallbackSkipSilence = fallbackSkipSilence,
                fallbackVolumeBoost = fallbackVolumeBoost,
            )
        }
    }

    internal suspend fun syncActiveFeedPlaybackSettings(
        playerController: PodcastPlayerController,
        feedId: String,
        settings: PodcastFeedSettings,
    ) {
        val currentEntryId = playerController.state.value.currentEntryId ?: return
        val activeEntry = repository.inbox.loadInboxEntry(currentEntryId) ?: return
        if (activeEntry.feedId != feedId) return
        val latestSettings =
            settingsRepository.latestSettings ?: settingsRepository.settings.first()
        val isMusic =
            AudioMediaCategory.fromEntryKind(activeEntry.entryKind) == AudioMediaCategory.MUSIC
        val effectiveSpeed = settings.customPlaybackSpeed ?: latestSettings.defaultPlaybackSpeed
        synchronized(playerController.settingsSyncLock) {
            playerController.updateGlobalSkipSilenceEnabled(latestSettings.skipSilenceEnabled)
            playerController.updateGlobalVolumeBoost(latestSettings.defaultVolumeBoost)
            if (isMusic) {
                playerController.updateSkipTrimSettings(skipIntroSecs = 0, skipEndingSecs = 0)
                playerController.syncSkipSilenceFromSettings(false)
                playerController.syncVolumeBoostFromSettings(VolumeBoost.OFF)
            } else {
                playerController.setPlaybackSpeed(effectiveSpeed)
                playerController.updateSkipTrimSettings(
                    skipIntroSecs = settings.skipIntroSecs,
                    skipEndingSecs = settings.skipEndingSecs,
                )
                playerController.syncSkipSilenceFromSettings(
                    resolveEffectiveSkipSilence(
                        settings.skipSilence,
                        latestSettings.skipSilenceEnabled,
                    )
                )
                playerController.syncVolumeBoostFromSettings(
                    resolveEffectiveVolumeBoost(
                        settings.volumeBoost,
                        latestSettings.defaultVolumeBoost,
                    )
                )
            }
        }
    }

    suspend fun playAudioEntry(
        playerController: PodcastPlayerController,
        entryId: String,
        toggleIfCurrent: Boolean = false,
        announceIntroSkip: Boolean = true,
        forceReload: Boolean = false,
        onPlaybackStarted: (() -> Unit)? = null,
    ): Boolean {
        val latestSettings =
            settingsRepository.latestSettings ?: settingsRepository.settings.first()
        val entry = repository.inbox.loadInboxEntry(entryId) ?: return false
        val currentState = playerController.state.value
        val sameEntry = currentState.currentEntryId == entryId
        val source =
            withContext(repository.dispatchers.io) {
                repository.inbox.resolveAudioPlaybackSource(entry)
            }
        if (
            sameEntry &&
                !shouldReloadCurrentAudioEntry(
                    playerController = playerController,
                    currentState = currentState,
                    latestSource = source,
                    forceReload = forceReload,
                )
        ) {
            if (toggleIfCurrent || !currentState.isPlaying) {
                playerController.togglePlayPause(latestSettings.smartRewindEnabled)
            }
            onPlaybackStarted?.invoke()
            return true
        }
        val reloadPositionMs =
            resolveSameEntryReloadPositionMs(
                playerController = playerController,
                sameEntry = sameEntry,
                currentState = currentState,
                smartRewindEnabled = latestSettings.smartRewindEnabled,
            )
        val reloadDurationMs = if (sameEntry) currentState.durationMs.takeIf { it > 0L } else null
        val sameEntrySpeedOverride = if (sameEntry) currentState.playbackSpeed else null
        loadAndStartAudioEntry(
            playerController = playerController,
            entry = entry,
            source = source,
            fallbackSettings = latestSettings,
            announceIntroSkip = announceIntroSkip && !sameEntry,
            initialPositionMsOverride = reloadPositionMs,
            durationMsOverride = reloadDurationMs,
            sameEntrySpeedOverride = sameEntrySpeedOverride,
            onPlaybackStarted = onPlaybackStarted,
        )
        return true
    }

    private fun shouldReloadCurrentAudioEntry(
        playerController: PodcastPlayerController,
        currentState: PodcastPlayerState,
        latestSource: String,
        forceReload: Boolean,
    ): Boolean {
        val sourceChanged = latestSource.trim() != playerController.activeSourceUriOrPath.trim()
        return forceReload ||
            playerController.needsBackendLoad ||
            !currentState.isPlaying && (sourceChanged || playerController.isBackendFailed)
    }

    private fun resolveSameEntryReloadPositionMs(
        playerController: PodcastPlayerController,
        sameEntry: Boolean,
        currentState: PodcastPlayerState,
        smartRewindEnabled: Boolean,
    ): Long? {
        if (!sameEntry) return null
        val rewound =
            if (!currentState.isPlaying && !playerController.isBackendFailed) {
                playerController.consumeSmartRewindTargetMs(smartRewindEnabled)
            } else {
                null
            }
        return rewound ?: currentState.positionMs.coerceAtLeast(0L)
    }

    private suspend fun loadAndStartAudioEntry(
        playerController: PodcastPlayerController,
        entry: InboxEntry,
        source: String,
        fallbackSettings: Settings,
        announceIntroSkip: Boolean,
        initialPositionMsOverride: Long?,
        durationMsOverride: Long?,
        sameEntrySpeedOverride: Float? = null,
        onPlaybackStarted: (() -> Unit)?,
    ) {
        val entryId = entry.id
        val feedTarget = entry.feedId?.let { repository.feeds.loadFeedPlaybackTarget(it) }
        val existingQueue = repository.audioQueue.getQueueEntryIds()
        val shouldEnqueueTop = entryId !in existingQueue && !entry.isArchived && !entry.isFinished
        val projectedQueue =
            if (shouldEnqueueTop) listOf(entryId) + existingQueue else existingQueue
        val queueEntries = repository.inbox.loadInboxEntriesByIds(projectedQueue)
        val hasNextAudio =
            hasNextQueuedAudio(queueEntries, projectedQueue, excludeEntryId = entryId)
        startAudioEntryPlayback(
            playerController = playerController,
            entry = entry,
            source = source,
            feedTarget = feedTarget,
            settings = settingsRepository.latestSettings ?: fallbackSettings,
            hasNextAudio = hasNextAudio,
            announceIntroSkip = announceIntroSkip,
            initialPositionMsOverride = initialPositionMsOverride,
            durationMsOverride = durationMsOverride,
            sameEntrySpeedOverride = sameEntrySpeedOverride,
        )
        onPlaybackStarted?.invoke()
        if (shouldEnqueueTop) {
            repository.audioQueue.enqueue(entryId, placement = AudioQueuePlacement.TOP)
        }
        repository.inbox.recordEpisodePlaybackStarted(entryId)
        if (!entry.inFeedInbox && !entry.isArchived) {
            val refreshed = repository.inbox.loadInboxEntry(entryId)
            if (refreshed != null && refreshed.isArchived) {
                playerController.syncActiveEntryArchivedAtSave(entryId, archivedAtSave = true)
            }
        }
    }

    @Suppress("LongParameterList")
    private fun startAudioEntryPlayback(
        playerController: PodcastPlayerController,
        entry: InboxEntry,
        source: String,
        feedTarget: com.grayvines.roche.data.FeedPlaybackTarget?,
        settings: Settings,
        hasNextAudio: Boolean,
        announceIntroSkip: Boolean,
        initialPositionMsOverride: Long? = null,
        durationMsOverride: Long? = null,
        sameEntrySpeedOverride: Float? = null,
    ) {
        val resolved =
            resolveEntryPlaybackSettings(
                entry = entry,
                feedTarget = feedTarget,
                settings = settings,
                sameEntryMusicSpeedOverride = sameEntrySpeedOverride,
            )
        playerController.playEntry(
            entry = entry,
            sourceUriOrPath = source,
            speed = resolved.speed,
            skipSilenceEnabled = resolved.skipSilenceEnabled,
            hasNextQueuedAudio = hasNextAudio,
            smartRewindEnabled = settings.smartRewindEnabled,
            remoteAudioUrl = repository.inbox.resolveRemoteAudioUrl(entry),
            skipIntroSecs = resolved.skipIntroSecs,
            skipEndingSecs = resolved.skipEndingSecs,
            globalSkipSilenceEnabled = settings.skipSilenceEnabled,
            announceIntroSkip = announceIntroSkip,
            volumeBoost = resolved.volumeBoost,
            globalVolumeBoost = settings.defaultVolumeBoost,
            initialPositionMsOverride = initialPositionMsOverride,
            durationMsOverride = durationMsOverride,
        )
    }

    suspend fun syncActiveSourceIfChanged(
        playerController: PodcastPlayerController,
        entryId: String,
        preloadedEntry: InboxEntry? = null,
    ): Boolean =
        syncActiveSourceIfChangedInternal(
            repository = repository,
            playerController = playerController,
            entryId = entryId,
            preloadedEntry = preloadedEntry,
        )

    suspend fun syncActivePlayerQueueState(playerController: PodcastPlayerController) {
        if (playerController.state.value.currentEntryId == null) return
        val currentSettings = settingsRepository.settings.first()
        val queueIds = repository.audioQueue.getQueueEntryIds()
        val queueEntries = repository.inbox.loadInboxEntriesByIds(queueIds)
        syncPlayerFromLatestSettings(
            playerController = playerController,
            fallbackEntries = queueEntries,
            fallbackQueueIds = queueIds,
            fallbackSmartRewind = currentSettings.smartRewindEnabled,
            fallbackSkipSilence = currentSettings.skipSilenceEnabled,
            fallbackVolumeBoost = currentSettings.defaultVolumeBoost,
        )
    }

    fun startBackgroundObservers(
        scope: CoroutineScope,
        playerController: PodcastPlayerController,
    ): Job {
        playerController.hasBackgroundObserver = true
        val currentEntryIdFlow =
            playerController.state.map { it.currentEntryId }.distinctUntilChanged()
        val audioSourceFlow =
            repository.domainStreams
                .playbackAudio(currentEntryIdFlow)
                .map { Triple(it.entries, it.feeds, it.audioQueueEntryIds) }
                .distinctUntilChanged()
        val cachedSourceTracker = ActiveEntryCacheTracker()
        val sourceSyncSignalFlow =
            combine(
                    playerController.state
                        .map { it.currentEntryId to it.isBuffering }
                        .distinctUntilChanged(),
                    playerController.backendSuppressedFlow,
                ) { (entryId, isBuffering), isSuppressed ->
                    Triple(entryId, isBuffering, isSuppressed)
                }
                .distinctUntilChanged()
        return scope.launch {
            launch {
                currentEntryIdFlow.collectLatest { entryId ->
                    if (
                        entryId != null && repository.inbox.hydratePodcastChaptersIfNeeded(entryId)
                    ) {
                        repository.inbox
                            .loadInboxEntry(entryId)
                            ?.let(playerController::refreshChaptersFromEntry)
                    }
                }
            }
            combine(
                    audioSourceFlow,
                    settingsRepository.settings
                        .map { settings ->
                            Triple(
                                settings.smartRewindEnabled,
                                settings.skipSilenceEnabled,
                                settings.defaultVolumeBoost,
                            )
                        }
                        .distinctUntilChanged(),
                    sourceSyncSignalFlow,
                ) { snapshotTriple, settingsTriple, signalTriple ->
                    Triple(snapshotTriple, settingsTriple, signalTriple.first)
                }
                .collect { (snapshotTriple, settingsTriple, currentEntryId) ->
                    handleBackgroundAudioSnapshot(
                        playerController = playerController,
                        snapshotTriple = snapshotTriple,
                        settingsTriple = settingsTriple,
                        currentEntryId = currentEntryId,
                        cachedSourceTracker = cachedSourceTracker,
                    )
                }
        }
    }

    private suspend fun handleBackgroundAudioSnapshot(
        playerController: PodcastPlayerController,
        snapshotTriple: Triple<List<InboxEntry>, List<FeedItem>, List<String>>,
        settingsTriple: Triple<Boolean, Boolean, VolumeBoost>,
        currentEntryId: String?,
        cachedSourceTracker: ActiveEntryCacheTracker,
    ) {
        val (entries, feeds, queueIds) = snapshotTriple
        syncPlayerFromLatestSettings(
            playerController = playerController,
            fallbackEntries = entries,
            fallbackFeeds = feeds,
            fallbackQueueIds = queueIds,
            fallbackSmartRewind = settingsTriple.first,
            fallbackSkipSilence = settingsTriple.second,
            fallbackVolumeBoost = settingsTriple.third,
        )
        if (currentEntryId != null) {
            val expectedGen = playerController.currentSessionGeneration()
            val shouldReconcile =
                !playerController.state.value.isPlaying &&
                    playerController.needsBackendLoad &&
                    playerController.awaitingPostRestoreSyncReconcile
            val dbEntry = repository.inbox.loadInboxEntry(currentEntryId)
            if (shouldReconcile) {
                reconcileRestoredPausedSessionAfterSync(
                    playerController = playerController,
                    currentEntryId = currentEntryId,
                    activeEntry = dbEntry,
                    expectedGeneration = expectedGen,
                )
            }
            val activeEntry = dbEntry ?: entries.firstOrNull { it.id == currentEntryId }
            activeEntry?.let(playerController::refreshChaptersFromEntry)
            if (activeEntry != null) {
                reconcileActiveCacheSource(
                    repository = repository,
                    playerController = playerController,
                    entryId = currentEntryId,
                    activeEntry = activeEntry,
                    cachedSourceTracker = cachedSourceTracker,
                )
            }
        } else {
            cachedSourceTracker.clear()
        }
    }

    suspend fun handleAudioEpisodeCompleted(
        playerController: PodcastPlayerController,
        completedEntryId: String,
    ) {
        val skippedOutroSecs = playerController.consumeLastSkippedOutroSecs()
        val pauseForSleepTimer = playerController.consumePauseAfterCompletion()
        val preRemovalQueueIds =
            if (!pauseForSleepTimer) {
                projectQueueWithPendingRotations(repository.audioQueue.getQueueEntryIds())
            } else {
                emptyList()
            }
        repository.inbox.updateReadProgress(
            itemId = completedEntryId,
            progress = 1.0,
            recordPlayedTimestamp = true,
            syncRemote = false,
            fromAudioPlayback = true,
        )
        repository.inbox.markFeedItemFinished(completedEntryId)
        repository.audioQueue.remove(completedEntryId)
        if (pauseForSleepTimer) {
            playerController.stopAndClear()
            playerController.emitUiMessage(
                PodcastPlayerController.SLEEP_TIMER_END_OF_EPISODE_MESSAGE
            )
        } else {
            val nextAudio =
                resolveNextQueuedAudioEntryAfterRemoval(
                    completedEntryId = completedEntryId,
                    preRemovalQueueIds = preRemovalQueueIds,
                )
            advanceOrFinishAfterCompletion(
                playerController = playerController,
                nextAudio = nextAudio,
                skippedOutroSecs = skippedOutroSecs,
            )
        }
    }

    private suspend fun resolveNextQueuedAudioEntryAfterRemoval(
        completedEntryId: String,
        preRemovalQueueIds: List<String>,
    ): InboxEntry? {
        val postRemovalQueueIds =
            projectQueueWithPendingRotations(repository.audioQueue.getQueueEntryIds())
        val effectiveQueueIds =
            mergePreAndPostRemovalQueueOrder(
                completedEntryId = completedEntryId,
                preRemovalQueueIds = preRemovalQueueIds,
                postRemovalQueueIds = postRemovalQueueIds,
            )
        val candidateIds = effectiveQueueIds.filterNot { it == completedEntryId }
        if (candidateIds.isEmpty()) return null
        val entries = repository.inbox.loadInboxEntriesByIds(candidateIds)
        return findNextQueuedAudioEntry(
            entries,
            effectiveQueueIds,
            excludeEntryId = completedEntryId,
        )
    }

    private suspend fun advanceOrFinishAfterCompletion(
        playerController: PodcastPlayerController,
        nextAudio: InboxEntry?,
        skippedOutroSecs: Int?,
    ) {
        if (nextAudio != null) {
            val cleanNextTitle = stripInlineMathDelimiters(nextAudio.title)
            val upNextMessage =
                if (skippedOutroSecs != null) {
                    formatSkippedOutroMessage(
                        outroSecs = skippedOutroSecs,
                        nextEpisodeTitle = cleanNextTitle,
                        titleLimit = UP_NEXT_TITLE_LIMIT,
                    )
                } else {
                    "Up next · ${cleanNextTitle.take(UP_NEXT_TITLE_LIMIT)}"
                }
            val started =
                playAudioEntry(
                    playerController = playerController,
                    entryId = nextAudio.id,
                    toggleIfCurrent = false,
                    announceIntroSkip = false,
                    onPlaybackStarted = { playerController.emitUiMessage(upNextMessage) },
                )
            if (!started) {
                playerController.stopAndClear()
                playerController.emitUiMessage("Could not play next episode")
            }
        } else {
            playerController.stopAndClear()
            val message =
                if (skippedOutroSecs != null) {
                    formatSkippedOutroMessage(skippedOutroSecs)
                } else {
                    "Finished episode"
                }
            playerController.emitUiMessage(message)
        }
    }

    suspend fun performSkipToNextQueuedAudio(
        playerController: PodcastPlayerController,
        onPlaybackStarted: (() -> Unit)? = null,
    ): Boolean {
        val currentId = playerController.state.value.currentEntryId
        val nextAudio = resolveNextQueuedAudioEntry(excludeEntryId = currentId)
        if (nextAudio == null) {
            val emptyQueueMessage =
                if (playerController.state.value.mediaCategory == AudioMediaCategory.MUSIC) {
                    "No next track in Audio Up Next"
                } else {
                    "No next audio episode in Audio Up Next"
                }
            playerController.emitUiMessage(emptyQueueMessage)
            return false
        }
        if (currentId != null) {
            playerController.flushCurrentProgressIfNeeded()
            synchronized(pendingRotationLock) {
                pendingRotatedToEndIds.remove(currentId)
                pendingRotatedToEndIds.add(currentId)
            }
        }
        val cleanNextTitle = stripInlineMathDelimiters(nextAudio.title)
        val started =
            try {
                playAudioEntry(
                        playerController = playerController,
                        entryId = nextAudio.id,
                        toggleIfCurrent = false,
                        onPlaybackStarted = {
                            playerController.emitUiMessage(
                                "Up next · ${cleanNextTitle.take(UP_NEXT_TITLE_LIMIT)}"
                            )
                            onPlaybackStarted?.invoke()
                        },
                    )
                    .also { ok ->
                        if (ok && currentId != null) {
                            repository.audioQueue.moveToEnd(currentId)
                        }
                    }
            } finally {
                if (currentId != null) {
                    synchronized(pendingRotationLock) { pendingRotatedToEndIds.remove(currentId) }
                }
            }
        if (!started) {
            playerController.stopAndClear()
            playerController.emitUiMessage("Could not play next episode")
        }
        return started
    }

    internal suspend fun peekNextQueuedAudioEntry(excludeEntryId: String?): InboxEntry? =
        resolveNextQueuedAudioEntry(excludeEntryId)

    private suspend fun resolveNextQueuedAudioEntry(excludeEntryId: String?): InboxEntry? {
        val rawQueueIds = repository.audioQueue.getQueueEntryIds()
        val queueIds = projectQueueWithPendingRotations(rawQueueIds)
        val candidateIds = queueIds.filterNot { it == excludeEntryId }
        if (candidateIds.isEmpty()) return null
        val entries = repository.inbox.loadInboxEntriesByIds(candidateIds)
        return findNextQueuedAudioEntry(entries, queueIds, excludeEntryId)
    }

    private fun projectQueueWithPendingRotations(queueIds: List<String>): List<String> {
        val rotated = synchronized(pendingRotationLock) { pendingRotatedToEndIds.toList() }
        if (rotated.isEmpty() || queueIds.size <= 1) return queueIds
        val rotatedPresent = rotated.filter { it in queueIds }
        if (rotatedPresent.isEmpty()) return queueIds
        val rotatedSet = rotatedPresent.toHashSet()
        return queueIds.filterNot { it in rotatedSet } + rotatedPresent
    }

    suspend fun performSetPlaybackSpeed(
        playerController: PodcastPlayerController,
        speed: Float,
        applyToCurrentPodcast: Boolean?,
    ) =
        performSetPlaybackSpeedInternal(
            repository = repository,
            settingsRepository = settingsRepository,
            playerController = playerController,
            speed = speed,
            applyToCurrentPodcast = applyToCurrentPodcast,
        )
}

internal fun createManagedPlayerController(
    scope: CoroutineScope,
    repository: RocheRepository,
    settingsRepository: SettingsRepository,
    sessionPersistence: PlaybackSessionPersistence = NoOpPlaybackSessionPersistence,
    orchestrator: PodcastPlaybackOrchestrator =
        PodcastPlaybackOrchestrator(
            repository = repository,
            settingsRepository = settingsRepository,
            sessionPersistence = sessionPersistence,
        ),
    playerBackend: AudioPlayerBackend = NoOpAudioPlayerBackend(),
    clockMs: () -> Long = System::currentTimeMillis,
    monotonicClockMs: () -> Long = { System.nanoTime() / NANOS_PER_MILLISECOND },
    observerScope: CoroutineScope? = null,
): PodcastPlayerController =
    PodcastPlayerController(
            scope = scope,
            backend = playerBackend,
            onProgressSaved = buildProgressSaveHandler(scope, repository, clockMs),
            onEpisodeCompleted = { active, completedEntryId ->
                scope.launch { orchestrator.handleAudioEpisodeCompleted(active, completedEntryId) }
            },
            onSkipToNextRequested = { active ->
                scope.launch { orchestrator.performSkipToNextQueuedAudio(active) }
            },
            onSpeedChangedFromSession = { active, speed ->
                scope.launch {
                    orchestrator.performSetPlaybackSpeed(
                        playerController = active,
                        speed = speed,
                        applyToCurrentPodcast = null,
                    )
                }
            },
            isEntryDownloading = repository.inbox::isOfflineDownloadInFlight,
            sessionPersistence = sessionPersistence,
            clockMs = clockMs,
            monotonicClockMs = monotonicClockMs,
        )
        .also { controller ->
            if (observerScope != null) {
                orchestrator.startBackgroundObservers(observerScope, controller)
            }
        }

private fun buildProgressSaveHandler(
    scope: CoroutineScope,
    repository: RocheRepository,
    clockMs: () -> Long,
): (String, Double, ProgressSaveReason) -> Unit {
    val throttleLock = Any()
    var lastRemoteSyncEntryId: String? = null
    var lastRemoteSyncEpochMs = 0L
    return { entryId, progress, reason ->
        val nowMs = clockMs()
        val isPeriodic = reason == ProgressSaveReason.PERIODIC_TICK
        val shouldSyncRemote =
            synchronized(throttleLock) {
                val syncNow =
                    !isPeriodic ||
                        lastRemoteSyncEntryId != entryId ||
                        nowMs - lastRemoteSyncEpochMs >= REMOTE_PROGRESS_SYNC_INTERVAL_MS
                if (syncNow) {
                    lastRemoteSyncEntryId = entryId
                    lastRemoteSyncEpochMs = nowMs
                }
                syncNow
            }
        val shouldRecordPlayedAt =
            reason == ProgressSaveReason.PAUSE || reason == ProgressSaveReason.FINISH
        scope.launch {
            repository.inbox.updateReadProgress(
                itemId = entryId,
                progress = progress,
                recordPlayedTimestamp = shouldRecordPlayedAt,
                syncRemote = shouldSyncRemote,
                fromAudioPlayback = true,
            )
        }
    }
}

internal fun findActiveEntryForSync(
    currentEntryId: String?,
    fallbackEntries: List<InboxEntry>?,
    cachedEntries: List<InboxEntry>?,
): InboxEntry? = currentEntryId?.let { id ->
    fallbackEntries?.firstOrNull { it.id == id } ?: cachedEntries?.firstOrNull { it.id == id }
}

internal fun resolveAndSyncActiveMediaCategory(
    playerController: PodcastPlayerController,
    activeEntry: InboxEntry?,
): AudioMediaCategory {
    if (activeEntry == null) return playerController.state.value.mediaCategory
    val category = AudioMediaCategory.fromEntryKind(activeEntry.entryKind)
    playerController.updateMediaCategory(category)
    return category
}

internal fun canSyncActiveOverrides(
    currentEntryId: String?,
    activeEntry: InboxEntry?,
    activeFeed: FeedItem?,
    fallbackFeeds: List<FeedItem>?,
): Boolean =
    currentEntryId == null ||
        activeEntry != null &&
            (activeEntry.feedId == null || activeFeed != null || fallbackFeeds != null)

internal fun applySyncedSettingsToController(
    playerController: PodcastPlayerController,
    latestSettings: Settings?,
    activeCategory: AudioMediaCategory,
    categoryFlipped: Boolean,
    activeFeed: FeedItem?,
    canSyncOverrides: Boolean,
    fallbackSmartRewind: Boolean?,
    fallbackSkipSilence: Boolean?,
    fallbackVolumeBoost: VolumeBoost?,
) {
    val isMusic = activeCategory == AudioMediaCategory.MUSIC
    if (categoryFlipped) {
        applyCategoryFlippedSpeed(playerController, isMusic, activeFeed, latestSettings)
    }
    (latestSettings?.smartRewindEnabled ?: fallbackSmartRewind)?.let(
        playerController::updateSmartRewindEnabled
    )
    (latestSettings?.skipSilenceEnabled ?: fallbackSkipSilence)?.let { globalSkipSilence ->
        playerController.updateGlobalSkipSilenceEnabled(globalSkipSilence)
        if (canSyncOverrides) {
            playerController.syncSkipSilenceFromSettings(
                resolveSyncedSkipSilence(isMusic, activeFeed, globalSkipSilence)
            )
        }
    }
    (latestSettings?.defaultVolumeBoost ?: fallbackVolumeBoost)?.let { globalVolumeBoost ->
        playerController.updateGlobalVolumeBoost(globalVolumeBoost)
        if (canSyncOverrides) {
            playerController.syncVolumeBoostFromSettings(
                resolveSyncedVolumeBoost(isMusic, activeFeed, globalVolumeBoost)
            )
        }
    }
    applySyncedTrimSettings(playerController, isMusic, activeFeed)
}

private fun applyCategoryFlippedSpeed(
    playerController: PodcastPlayerController,
    isMusic: Boolean,
    activeFeed: FeedItem?,
    latestSettings: Settings?,
) {
    val flippedSpeed =
        if (isMusic) {
            Settings.DEFAULT_PLAYBACK_SPEED
        } else {
            activeFeed?.customPlaybackSpeed ?: latestSettings?.defaultPlaybackSpeed
        }
    flippedSpeed?.let(playerController::setPlaybackSpeed)
}

private fun resolveSyncedSkipSilence(
    isMusic: Boolean,
    activeFeed: FeedItem?,
    globalSkipSilence: Boolean,
): Boolean =
    if (isMusic) {
        false
    } else {
        resolveEffectiveSkipSilence(activeFeed?.skipSilence, globalSkipSilence)
    }

private fun resolveSyncedVolumeBoost(
    isMusic: Boolean,
    activeFeed: FeedItem?,
    globalVolumeBoost: VolumeBoost,
): VolumeBoost =
    if (isMusic) {
        VolumeBoost.OFF
    } else {
        resolveEffectiveVolumeBoost(activeFeed?.volumeBoost, globalVolumeBoost)
    }

private fun applySyncedTrimSettings(
    playerController: PodcastPlayerController,
    isMusic: Boolean,
    activeFeed: FeedItem?,
) {
    if (isMusic) {
        playerController.updateSkipTrimSettings(skipIntroSecs = 0, skipEndingSecs = 0)
    } else if (activeFeed != null) {
        playerController.updateSkipTrimSettings(
            skipIntroSecs = activeFeed.skipIntroSecs,
            skipEndingSecs = activeFeed.skipEndingSecs,
        )
    }
}

private const val REMOTE_PROGRESS_SYNC_INTERVAL_MS = 30_000L
private const val NANOS_PER_MILLISECOND = 1_000_000L

internal enum class ActiveSourceSyncResult {
    RELOADED,
    UP_TO_DATE,
    DEFERRED,
}

internal suspend fun syncActiveSourceIfChangedInternal(
    repository: RocheRepository,
    playerController: PodcastPlayerController,
    entryId: String,
    preloadedEntry: InboxEntry?,
): Boolean =
    syncActiveSourceIfChangedWithOutcome(
        repository = repository,
        playerController = playerController,
        entryId = entryId,
        preloadedEntry = preloadedEntry,
    ) == ActiveSourceSyncResult.RELOADED

private fun isTransientlyBlockedForSourceSync(
    state: PodcastPlayerState,
    playerController: PodcastPlayerController,
): Boolean =
    state.isBuffering ||
        playerController.needsBackendLoad ||
        playerController.isRemotePlaybackActive

internal suspend fun syncActiveSourceIfChangedWithOutcome(
    repository: RocheRepository,
    playerController: PodcastPlayerController,
    entryId: String,
    preloadedEntry: InboxEntry?,
): ActiveSourceSyncResult {
    val state = playerController.state.value
    if (state.currentEntryId != entryId) return ActiveSourceSyncResult.UP_TO_DATE
    if (isTransientlyBlockedForSourceSync(state, playerController)) {
        return ActiveSourceSyncResult.DEFERRED
    }
    val entry =
        preloadedEntry
            ?: repository.inbox.loadInboxEntry(entryId)
            ?: return ActiveSourceSyncResult.UP_TO_DATE
    val latestSource =
        withContext(repository.dispatchers.io) {
            repository.inbox.resolveAudioPlaybackSource(entry)
        }
    val currentSource = playerController.activeSourceUriOrPath.trim()
    val normalizedLatest = latestSource.trim()
    if (!isRestorableAudioSource(normalizedLatest) || normalizedLatest == currentSource) {
        return ActiveSourceSyncResult.UP_TO_DATE
    }
    val localSourceDeleted =
        isLocalAudioSource(currentSource) && !isLocalAudioSource(normalizedLatest)
    return if (playerController.isBackendSuppressed && !localSourceDeleted) {
        ActiveSourceSyncResult.DEFERRED
    } else {
        executeActiveSourceReload(repository, playerController, entry, normalizedLatest)
    }
}

private suspend fun executeActiveSourceReload(
    repository: RocheRepository,
    playerController: PodcastPlayerController,
    entry: InboxEntry,
    normalizedLatest: String,
): ActiveSourceSyncResult {
    val reloaded =
        playerController.reloadActiveSourceIfChanged(
            entryId = entry.id,
            sourceUriOrPath = normalizedLatest,
            remoteAudioUrl = repository.inbox.resolveRemoteAudioUrl(entry),
        )
    if (reloaded) return ActiveSourceSyncResult.RELOADED
    val latestState = playerController.state.value
    val stillBlocked =
        latestState.currentEntryId == entry.id &&
            isTransientlyBlockedForSourceSync(latestState, playerController)
    return if (stillBlocked) ActiveSourceSyncResult.DEFERRED else ActiveSourceSyncResult.UP_TO_DATE
}

internal suspend fun reconcileActiveCacheSource(
    repository: RocheRepository,
    playerController: PodcastPlayerController,
    entryId: String,
    activeEntry: InboxEntry,
    cachedSourceTracker: ActiveEntryCacheTracker,
) {
    val activeSourceIsLocal = isLocalAudioSource(playerController.activeSourceUriOrPath)
    if (
        cachedSourceTracker.needsSyncCheck(
            entryId = entryId,
            isCachedOffline = activeEntry.isCachedOffline,
            activeSourceIsLocal = activeSourceIsLocal,
        )
    ) {
        val result =
            syncActiveSourceIfChangedWithOutcome(
                repository = repository,
                playerController = playerController,
                entryId = entryId,
                preloadedEntry = activeEntry,
            )
        if (result != ActiveSourceSyncResult.DEFERRED) {
            cachedSourceTracker.markChecked(entryId, activeEntry.isCachedOffline)
        }
    } else if (!cachedSourceTracker.isTracking(entryId)) {
        cachedSourceTracker.markChecked(entryId, activeEntry.isCachedOffline)
    }
}

internal suspend fun performSetPlaybackSpeedInternal(
    repository: RocheRepository,
    settingsRepository: SettingsRepository,
    playerController: PodcastPlayerController,
    speed: Float,
    applyToCurrentPodcast: Boolean?,
) {
    val clamped = clampPlaybackSpeed(speed)
    val currentEntryId = playerController.state.value.currentEntryId
    val activeEntry = currentEntryId?.let { repository.inbox.loadInboxEntry(it) }
    val isMusic =
        activeEntry?.let {
            AudioMediaCategory.fromEntryKind(it.entryKind) == AudioMediaCategory.MUSIC
        } ?: (playerController.state.value.mediaCategory == AudioMediaCategory.MUSIC)
    when {
        isMusic && applyToCurrentPodcast == false -> {
            settingsRepository.update { it.copy(defaultPlaybackSpeed = clamped) }
        }
        isMusic -> {
            playerController.setPlaybackSpeed(clamped)
        }
        else -> {
            val activeFeed =
                activeEntry?.feedId?.let { repository.feeds.loadFeedPlaybackTarget(it) }
            if (applyToCurrentPodcast == false && activeFeed?.customPlaybackSpeed != null) {
                settingsRepository.update { it.copy(defaultPlaybackSpeed = clamped) }
                return
            }
            playerController.setPlaybackSpeed(clamped)
            val rememberForFeed = applyToCurrentPodcast ?: (activeFeed?.customPlaybackSpeed != null)
            if (rememberForFeed && activeFeed != null) {
                repository.feeds.setFeedPlaybackSpeed(
                    feedId = activeFeed.feedId,
                    speed = clamped,
                )
            } else {
                settingsRepository.update { it.copy(defaultPlaybackSpeed = clamped) }
            }
        }
    }
}

internal class ActiveEntryCacheTracker {
    private var checkedEntryId: String? = null
    private var checkedIsCached: Boolean? = null

    fun isTracking(entryId: String): Boolean = checkedEntryId == entryId

    fun needsSyncCheck(
        entryId: String,
        isCachedOffline: Boolean,
        activeSourceIsLocal: Boolean,
    ): Boolean =
        if (checkedEntryId != entryId) {
            isCachedOffline != activeSourceIsLocal
        } else {
            checkedIsCached != isCachedOffline
        }

    fun markChecked(entryId: String, isCachedOffline: Boolean) {
        checkedEntryId = entryId
        checkedIsCached = isCachedOffline
    }

    fun clear() {
        checkedEntryId = null
        checkedIsCached = null
    }
}

internal fun mergePreAndPostRemovalQueueOrder(
    completedEntryId: String,
    preRemovalQueueIds: List<String>,
    postRemovalQueueIds: List<String>,
): List<String> {
    if (completedEntryId !in preRemovalQueueIds) return postRemovalQueueIds
    val postSet = postRemovalQueueIds.toHashSet()
    val retained = preRemovalQueueIds.filter { it == completedEntryId || it in postSet }
    val retainedSet = retained.toHashSet()
    return retained + postRemovalQueueIds.filterNot { it in retainedSet }
}
