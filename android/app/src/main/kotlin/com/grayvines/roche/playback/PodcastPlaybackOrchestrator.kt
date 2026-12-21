package com.grayvines.roche.playback

import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.RepositorySnapshot
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.data.local.AudioQueuePlacement
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.settings.clampPlaybackSpeed
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.model.VolumeBoost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private const val UP_NEXT_TITLE_LIMIT = 36

class PodcastPlaybackOrchestrator(
    private val repository: RocheRepository,
    private val settingsRepository: SettingsRepository,
) {
    internal fun syncPlayerFromLatestSettings(
        playerController: PodcastPlayerController,
        fallbackEntries: List<InboxEntry>? = null,
        fallbackFeeds: List<FeedItem>? = null,
        fallbackQueueIds: List<String>? = null,
        fallbackSmartRewind: Boolean? = null,
        fallbackSkipSilence: Boolean? = null,
        fallbackVolumeBoost: VolumeBoost? = null,
        preferFallbackEntries: Boolean = false,
    ) {
        synchronized(playerController.settingsSyncLock) {
            val latestSettings = settingsRepository.latestSettings
            val latestEntries = resolveSyncEntries(fallbackEntries, preferFallbackEntries)
            val latestFeeds = resolveSyncFeeds(fallbackFeeds, preferFallbackEntries)
            val effectiveQueueIds = resolveSyncQueueIds(fallbackQueueIds, preferFallbackEntries)
            val currentEntryId = playerController.state.value.currentEntryId
            if (latestEntries != null && effectiveQueueIds != null) {
                val hasNext =
                    hasNextQueuedAudio(
                        latestEntries,
                        effectiveQueueIds,
                        excludeEntryId = currentEntryId,
                    )
                playerController.updateHasNextQueuedAudio(hasNext)
            }
            val activeFeed =
                currentEntryId
                    ?.let { id -> latestEntries?.firstOrNull { it.id == id } }
                    ?.feedId
                    ?.let { fid -> latestFeeds?.firstOrNull { it.id == fid } }
            (latestSettings?.smartRewindEnabled ?: fallbackSmartRewind)?.let(
                playerController::updateSmartRewindEnabled
            )
            (latestSettings?.skipSilenceEnabled ?: fallbackSkipSilence)?.let { globalSkipSilence ->
                playerController.updateGlobalSkipSilenceEnabled(globalSkipSilence)
                playerController.syncSkipSilenceFromSettings(
                    resolveEffectiveSkipSilence(activeFeed?.skipSilence, globalSkipSilence)
                )
            }
            (latestSettings?.defaultVolumeBoost ?: fallbackVolumeBoost)?.let { globalVolumeBoost ->
                playerController.updateGlobalVolumeBoost(globalVolumeBoost)
                playerController.syncVolumeBoostFromSettings(
                    resolveEffectiveVolumeBoost(activeFeed?.volumeBoost, globalVolumeBoost)
                )
            }
            if (activeFeed != null) {
                playerController.updateSkipTrimSettings(
                    skipIntroSecs = activeFeed.skipIntroSecs,
                    skipEndingSecs = activeFeed.skipEndingSecs,
                )
            }
        }
    }

    internal suspend fun syncActiveFeedPlaybackSettings(
        playerController: PodcastPlayerController,
        feedId: String,
        settings: PodcastFeedSettings,
    ) {
        val currentEntryId = playerController.state.value.currentEntryId ?: return
        val activeEntry =
            repository.latestSnapshot?.entries?.firstOrNull { it.id == currentEntryId }
                ?: repository.inbox.loadInboxEntry(currentEntryId)
                ?: return
        if (activeEntry.feedId != feedId) return
        val latestSettings =
            settingsRepository.latestSettings ?: settingsRepository.settings.first()
        val effectiveSpeed = settings.customPlaybackSpeed ?: latestSettings.defaultPlaybackSpeed
        synchronized(playerController.settingsSyncLock) {
            playerController.setPlaybackSpeed(effectiveSpeed)
            playerController.updateGlobalSkipSilenceEnabled(latestSettings.skipSilenceEnabled)
            playerController.updateGlobalVolumeBoost(latestSettings.defaultVolumeBoost)
            playerController.updateSkipTrimSettings(
                skipIntroSecs = settings.skipIntroSecs,
                skipEndingSecs = settings.skipEndingSecs,
            )
            playerController.syncSkipSilenceFromSettings(
                resolveEffectiveSkipSilence(settings.skipSilence, latestSettings.skipSilenceEnabled)
            )
            playerController.syncVolumeBoostFromSettings(
                resolveEffectiveVolumeBoost(settings.volumeBoost, latestSettings.defaultVolumeBoost)
            )
        }
    }

    private fun resolveSyncEntries(
        fallbackEntries: List<InboxEntry>?,
        preferFallback: Boolean,
    ): List<InboxEntry>? =
        if (preferFallback && fallbackEntries != null) {
            fallbackEntries
        } else {
            repository.latestSnapshot?.entries ?: fallbackEntries
        }

    private fun resolveSyncFeeds(
        fallbackFeeds: List<FeedItem>?,
        preferFallback: Boolean,
    ): List<FeedItem>? =
        if (preferFallback && fallbackFeeds != null) {
            fallbackFeeds
        } else {
            repository.latestSnapshot?.feeds ?: fallbackFeeds
        }

    private fun resolveSyncQueueIds(
        fallbackQueueIds: List<String>?,
        preferFallback: Boolean,
    ): List<String>? =
        if (preferFallback && fallbackQueueIds != null) {
            fallbackQueueIds
        } else {
            repository.latestSnapshot?.audioQueueEntryIds ?: fallbackQueueIds
        }

    suspend fun playAudioEntry(
        playerController: PodcastPlayerController,
        entryId: String,
        toggleIfCurrent: Boolean = false,
        announceIntroSkip: Boolean = true,
    ): Boolean {
        val latestSettings = settingsRepository.settings.first()
        val entry = repository.inbox.loadInboxEntry(entryId) ?: return false
        if (playerController.state.value.currentEntryId == entryId) {
            if (toggleIfCurrent || !playerController.state.value.isPlaying) {
                playerController.togglePlayPause(latestSettings.smartRewindEnabled)
            }
            return true
        }
        val feedTarget = entry.feedId?.let { repository.feeds.loadFeedPlaybackTarget(it) }
        val effectiveSpeed = feedTarget?.customPlaybackSpeed ?: latestSettings.defaultPlaybackSpeed
        val source = repository.inbox.resolveAudioPlaybackSource(entry)
        val remoteAudioUrl = repository.inbox.resolveRemoteAudioUrl(entry)
        val existingQueue = repository.audioQueue.getQueueEntryIds()
        val updatedQueue =
            if (entryId in existingQueue || entry.isArchived || entry.isFinished) {
                existingQueue
            } else {
                repository.audioQueue.enqueue(entryId, placement = AudioQueuePlacement.TOP)
            }
        val currentSettings = settingsRepository.latestSettings ?: latestSettings
        val effectiveSkipSilence =
            resolveEffectiveSkipSilence(feedTarget?.skipSilence, currentSettings.skipSilenceEnabled)
        val effectiveVolumeBoost =
            resolveEffectiveVolumeBoost(feedTarget?.volumeBoost, currentSettings.defaultVolumeBoost)
        val queueEntries = repository.inbox.loadInboxEntriesByIds(updatedQueue)
        val hasNextAudio = hasNextQueuedAudio(queueEntries, updatedQueue, excludeEntryId = entryId)
        playerController.playEntry(
            entry = entry,
            sourceUriOrPath = source,
            speed = effectiveSpeed,
            skipSilenceEnabled = effectiveSkipSilence,
            hasNextQueuedAudio = hasNextAudio,
            smartRewindEnabled = currentSettings.smartRewindEnabled,
            remoteAudioUrl = remoteAudioUrl,
            skipIntroSecs = feedTarget?.skipIntroSecs ?: 0,
            skipEndingSecs = feedTarget?.skipEndingSecs ?: 0,
            globalSkipSilenceEnabled = currentSettings.skipSilenceEnabled,
            announceIntroSkip = announceIntroSkip,
            volumeBoost = effectiveVolumeBoost,
            globalVolumeBoost = currentSettings.defaultVolumeBoost,
        )
        repository.inbox.recordEpisodePlaybackStarted(entryId)
        return true
    }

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
            preferFallbackEntries = true,
        )
    }

    fun startBackgroundObservers(
        scope: CoroutineScope,
        playerController: PodcastPlayerController,
        snapshotFlow: Flow<RepositorySnapshot>? = null,
    ): Job {
        playerController.hasBackgroundObserver = true
        val currentEntryIdFlow =
            playerController.state.map { it.currentEntryId }.distinctUntilChanged()
        val audioSourceFlow =
            if (snapshotFlow != null) {
                snapshotFlow
                    .map { Triple(it.entries, it.feeds, it.audioQueueEntryIds) }
                    .distinctUntilChanged()
            } else {
                repository.domainStreams
                    .playbackAudio(currentEntryIdFlow)
                    .map { Triple(it.entries, it.feeds, it.audioQueueEntryIds) }
                    .distinctUntilChanged()
            }
        return scope.launch {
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
                    currentEntryIdFlow,
                ) { snapshotTriple, settingsTriple, currentEntryId ->
                    Triple(snapshotTriple, settingsTriple, currentEntryId)
                }
                .collect { (snapshotTriple, settingsTriple, currentEntryId) ->
                    val (entries, feeds, queueIds) = snapshotTriple
                    syncPlayerFromLatestSettings(
                        playerController = playerController,
                        fallbackEntries = entries,
                        fallbackFeeds = feeds,
                        fallbackQueueIds = queueIds,
                        fallbackSmartRewind = settingsTriple.first,
                        fallbackSkipSilence = settingsTriple.second,
                        fallbackVolumeBoost = settingsTriple.third,
                        preferFallbackEntries = snapshotFlow == null,
                    )
                    if (currentEntryId != null) {
                        val activeEntry =
                            repository.inbox.loadInboxEntry(currentEntryId)
                                ?: entries.firstOrNull { it.id == currentEntryId }
                        activeEntry?.let(playerController::refreshChaptersFromEntry)
                    }
                }
        }
    }

    suspend fun handleAudioEpisodeCompleted(
        playerController: PodcastPlayerController,
        completedEntryId: String,
    ) {
        val skippedOutroSecs = playerController.consumeLastSkippedOutroSecs()
        val pauseForSleepTimer = playerController.consumePauseAfterCompletion()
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
            advanceOrFinishAfterCompletion(
                playerController = playerController,
                completedEntryId = completedEntryId,
                skippedOutroSecs = skippedOutroSecs,
            )
        }
    }

    private suspend fun advanceOrFinishAfterCompletion(
        playerController: PodcastPlayerController,
        completedEntryId: String,
        skippedOutroSecs: Int?,
    ) {
        val nextAudio = resolveNextQueuedAudioEntry(excludeEntryId = completedEntryId)
        if (nextAudio != null) {
            val started =
                playAudioEntry(
                    playerController = playerController,
                    entryId = nextAudio.id,
                    toggleIfCurrent = false,
                    announceIntroSkip = false,
                )
            if (started) {
                val cleanNextTitle = stripInlineMathDelimiters(nextAudio.title)
                val message =
                    if (skippedOutroSecs != null) {
                        formatSkippedOutroMessage(
                            outroSecs = skippedOutroSecs,
                            nextEpisodeTitle = cleanNextTitle,
                            titleLimit = UP_NEXT_TITLE_LIMIT,
                        )
                    } else {
                        "Up next · ${cleanNextTitle.take(UP_NEXT_TITLE_LIMIT)}"
                    }
                playerController.emitUiMessage(message)
            } else {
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

    suspend fun performSkipToNextQueuedAudio(playerController: PodcastPlayerController): Boolean {
        val currentId = playerController.state.value.currentEntryId
        val nextAudio = resolveNextQueuedAudioEntry(excludeEntryId = currentId)
        if (nextAudio == null) {
            playerController.emitUiMessage("No next audio episode in Audio Up Next")
            return false
        }
        if (currentId != null) {
            playerController.flushCurrentProgressIfNeeded()
            repository.audioQueue.moveToEnd(currentId)
        }
        val started =
            playAudioEntry(
                playerController = playerController,
                entryId = nextAudio.id,
                toggleIfCurrent = false,
            )
        if (started) {
            val cleanNextTitle = stripInlineMathDelimiters(nextAudio.title)
            playerController.emitUiMessage("Up next · ${cleanNextTitle.take(UP_NEXT_TITLE_LIMIT)}")
        } else {
            playerController.stopAndClear()
            playerController.emitUiMessage("Could not play next episode")
        }
        return started
    }

    private suspend fun resolveNextQueuedAudioEntry(excludeEntryId: String?): InboxEntry? {
        val queueIds = repository.audioQueue.getQueueEntryIds()
        val candidateIds = queueIds.filterNot { it == excludeEntryId }
        if (candidateIds.isEmpty()) return null
        val entries = repository.inbox.loadInboxEntriesByIds(candidateIds)
        return findNextQueuedAudioEntry(entries, queueIds, excludeEntryId)
    }

    suspend fun performSetPlaybackSpeed(
        playerController: PodcastPlayerController,
        speed: Float,
        applyToCurrentPodcast: Boolean?,
    ) {
        val clamped = clampPlaybackSpeed(speed)
        playerController.setPlaybackSpeed(clamped)
        val currentEntryId = playerController.state.value.currentEntryId
        val activeEntry = currentEntryId?.let { repository.inbox.loadInboxEntry(it) }
        val activeFeed = activeEntry?.feedId?.let { repository.feeds.loadFeedPlaybackTarget(it) }
        val rememberForFeed = applyToCurrentPodcast ?: (activeFeed?.customPlaybackSpeed != null)
        if (rememberForFeed && activeFeed != null) {
            repository.feeds.setFeedPlaybackSpeed(feedId = activeFeed.feedId, speed = clamped)
        } else {
            settingsRepository.update { it.copy(defaultPlaybackSpeed = clamped) }
        }
    }
}

internal fun createManagedPlayerController(
    scope: CoroutineScope,
    repository: RocheRepository,
    settingsRepository: SettingsRepository,
    orchestrator: PodcastPlaybackOrchestrator =
        PodcastPlaybackOrchestrator(
            repository = repository,
            settingsRepository = settingsRepository,
        ),
    playerBackend: AudioPlayerBackend = NoOpAudioPlayerBackend(),
    clockMs: () -> Long = System::currentTimeMillis,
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

private const val REMOTE_PROGRESS_SYNC_INTERVAL_MS = 30_000L
