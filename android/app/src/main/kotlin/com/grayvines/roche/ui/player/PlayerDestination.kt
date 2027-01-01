package com.grayvines.roche.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.grayvines.roche.media.OfflineDownloadProgress
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.PlayerDrawerTab
import com.grayvines.roche.playback.PodcastPlayerState
import com.grayvines.roche.ui.components.rememberLastNonNull
import com.grayvines.roche.ui.reader.ReaderUiState
import com.grayvines.roche.ui.reader.resolveActivePlayerEntry
import com.grayvines.roche.ui.reader.resolveActivePlayerFeed
import com.grayvines.roche.ui.shell.MainAction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Composable
internal fun PlayerDestination(
    entryId: String,
    readerStateFlow: StateFlow<ReaderUiState>,
    playerModalFlow: Flow<Pair<Boolean, PlayerDrawerTab?>>,
    initialPlayerModal: Pair<Boolean, PlayerDrawerTab?>,
    playerStateFlow: StateFlow<PodcastPlayerState>,
    castDeviceName: String?,
    onAction: (MainAction) -> Unit,
    onShareEntry: (InboxEntry) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val readerState by readerStateFlow.collectAsStateWithLifecycle()
    val playerModal by
        playerModalFlow.collectAsStateWithLifecycle(initialValue = initialPlayerModal)
    val playerState by playerStateFlow.collectAsStateWithLifecycle()
    val targetEntry =
        readerState.resolveActivePlayerEntry(entryId) ?: readerState.entryById[entryId] ?: return
    val resolvedFeed =
        readerState.resolveActivePlayerFeed(playerState.currentEntryId)
            ?: targetEntry.feedId?.let { fid -> readerState.feeds.firstOrNull { it.id == fid } }
    val upNextAudioEntries =
        remember(readerState.queueEntries, targetEntry.id) {
            readerState.queueEntries.filter { it.id != targetEntry.id }
        }
    FullscreenPodcastPlayer(
        entry = targetEntry,
        feed = resolvedFeed,
        playerState = playerState,
        upNextAudioEntries = upNextAudioEntries,
        isEntryDownloading = targetEntry.id in readerState.inFlightOfflineEntryIds,
        downloadProgress = readerState.offlineDownloadProgressByEntryId[targetEntry.id],
        onAction = onAction,
        onShareEntry = onShareEntry,
        onOpenExternalUrl = onOpenExternalUrl,
        isSpeedSheetOpen = playerModal.first,
        activeDrawerTab = playerModal.second,
        castDeviceName = castDeviceName,
    )
}

private data class MiniPlayerEntrySlice(
    val entry: InboxEntry?,
    val isDownloading: Boolean,
    val downloadProgress: OfflineDownloadProgress?,
)

private data class RetainedMiniPlayerSnapshot(
    val entry: InboxEntry,
    val playerState: PodcastPlayerState,
    val castDeviceName: String?,
    val isDownloading: Boolean,
    val downloadProgress: OfflineDownloadProgress?,
)

@Composable
internal fun DockedMiniPlayerSlot(
    activeAudioEntryId: String,
    readerStateFlow: StateFlow<ReaderUiState>,
    playerStateFlow: StateFlow<PodcastPlayerState>,
    castDeviceName: String?,
    onAction: (MainAction) -> Unit,
    isInteractive: Boolean = true,
) {
    val activeSliceFlow =
        remember(readerStateFlow, activeAudioEntryId) {
            readerStateFlow
                .map { state ->
                    MiniPlayerEntrySlice(
                        entry = state.resolveActivePlayerEntry(activeAudioEntryId),
                        isDownloading = activeAudioEntryId in state.inFlightOfflineEntryIds,
                        downloadProgress =
                            state.offlineDownloadProgressByEntryId[activeAudioEntryId],
                    )
                }
                .distinctUntilChanged()
        }
    val initialSlice =
        remember(readerStateFlow, activeAudioEntryId) {
            val state = readerStateFlow.value
            MiniPlayerEntrySlice(
                entry = state.resolveActivePlayerEntry(activeAudioEntryId),
                isDownloading = activeAudioEntryId in state.inFlightOfflineEntryIds,
                downloadProgress = state.offlineDownloadProgressByEntryId[activeAudioEntryId],
            )
        }
    val slice by activeSliceFlow.collectAsStateWithLifecycle(initialValue = initialSlice)
    val livePlayerState by playerStateFlow.collectAsStateWithLifecycle()
    val activeEntry = slice.entry
    val liveSnapshot =
        if (isInteractive && activeEntry != null) {
            RetainedMiniPlayerSnapshot(
                entry = activeEntry,
                playerState = livePlayerState,
                castDeviceName = castDeviceName,
                isDownloading = slice.isDownloading,
                downloadProgress = slice.downloadProgress,
            )
        } else {
            null
        }
    val displayed = rememberLastNonNull(liveSnapshot)
    if (displayed != null) {
        DockedMiniPlayer(
            entry = displayed.entry,
            playerState = displayed.playerState,
            castDeviceName = displayed.castDeviceName,
            isDownloading = displayed.isDownloading,
            downloadProgress = displayed.downloadProgress,
            isInteractive = isInteractive,
            onAction = onAction,
        )
    }
}
