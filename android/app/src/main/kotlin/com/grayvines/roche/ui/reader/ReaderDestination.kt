package com.grayvines.roche.ui.reader

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.grayvines.roche.core.ResolvedFoundInLink
import com.grayvines.roche.core.extractEpubPosition
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.ReaderItemContent
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.media.OfflineDownloadProgress
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ReaderRebroadcastBundle
import com.grayvines.roche.model.ReaderSimulcastBundle
import com.grayvines.roche.playback.PodcastPlayerState
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.ui.shell.MainAction
import kotlinx.coroutines.flow.StateFlow

data class ReaderUiState(
    val selectedReaderEntryId: String? = null,
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val readerContent: ReaderItemContent? = null,
    val activePlayerNotesContent: ReaderItemContent? = null,
    val activeReaderEntry: InboxEntry? = selectedReaderEntryId?.let { id ->
        entryById[id]?.let { base ->
            val full =
                readerContent?.takeIf { it.itemId == base.id }
                    ?: activePlayerNotesContent?.takeIf { it.itemId == base.id }
            base.mergeReaderContent(full)
        }
    },
    val feeds: List<FeedItem> = emptyList(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val queueEntries: List<InboxEntry> = audioQueueEntryIds.mapNotNull { id ->
        entryById[id]?.takeIf { !it.isArchived && !it.isFinished && it.isPlayableAudio }
    },
    val isReaderHydrating: Boolean = false,
    val readerContentResetSeq: Long = 0L,
    val inFlightOfflineEntryIds: Set<String> = emptySet(),
    val offlineDownloadProgressByEntryId: Map<String, OfflineDownloadProgress> = emptyMap(),
    val activeTab: AppTab = AppTab.HOME,
    val isSearchOpen: Boolean = false,
    val selectedFeedId: String? = null,
    val selectedFeedTitle: String? = feeds.firstOrNull { it.id == selectedFeedId }?.title,
    val selectedTag: String? = null,
    val isAboveReader: Boolean = false,
    val previousReaderTitle: String? = null,
    val isAboveBoardReader: Boolean = false,
    val previousBoardTitle: String? = null,
    val isAboveCatalogDetail: Boolean = false,
    val previousCatalogDetailTitle: String? = null,
    val simulcastBundlesByEntryId: Map<String, ReaderSimulcastBundle> = emptyMap(),
    val rebroadcastBundlesByEntryId: Map<String, ReaderRebroadcastBundle> = emptyMap(),
    val foundInLinksByEntryId: Map<String, List<ResolvedFoundInLink>> = emptyMap(),
    val settings: Settings = Settings(),
)

@Composable
internal fun ReaderDestination(
    entryId: String,
    readerStateFlow: StateFlow<ReaderUiState>,
    playerStateFlow: StateFlow<PodcastPlayerState>,
    isSmartTubeConnected: Boolean,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit,
    onAction: (MainAction) -> Unit,
    onShareEntry: (InboxEntry) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val state by readerStateFlow.collectAsStateWithLifecycle()
    val rebroadcastBundle = state.rebroadcastBundlesByEntryId[entryId]
    val resolvedId = rebroadcastBundle?.resolvedEntryId ?: entryId
    val targetEntry =
        state.activeReaderEntry?.takeIf { it.id == resolvedId }
            ?: state.entryById[resolvedId]
            ?: state.activeReaderEntry?.takeIf { it.id == entryId }
            ?: state.entryById[entryId]
            ?: return
    val simulcastBundle =
        state.simulcastBundlesByEntryId[targetEntry.id] ?: state.simulcastBundlesByEntryId[entryId]
    val audioTargetId = simulcastBundle?.audioEntry?.id ?: targetEntry.id
    val savedEpubPosition =
        remember(targetEntry.contentType, targetEntry.metadataJson) {
            if (targetEntry.contentType == ContentType.EPUB) {
                extractEpubPosition(targetEntry.metadataJson)
            } else {
                null
            }
        }
    ReaderView(
        entry = targetEntry,
        settings = state.settings,
        isHydrating = state.isReaderHydrating,
        contentResetSeq = state.readerContentResetSeq,
        isDownloadingOffline = targetEntry.id in state.inFlightOfflineEntryIds,
        offlineDownloadProgress = state.offlineDownloadProgressByEntryId[targetEntry.id],
        isAudioDownloadingOffline = audioTargetId in state.inFlightOfflineEntryIds,
        audioDownloadProgress = state.offlineDownloadProgressByEntryId[audioTargetId],
        isInAudioUpNext = state.isEntryInAudioUpNext(audioTargetId),
        catalogReleaseYear = targetEntry.releaseYear,
        simulcastBundle = simulcastBundle,
        rebroadcastBundle = rebroadcastBundle,
        foundInLinks = state.foundInLinksByEntryId[targetEntry.id],
        playerStateFlow = playerStateFlow,
        isSmartTubeConnected = isSmartTubeConnected,
        onOpenVideo = onOpenVideo,
        savedEpubPosition = savedEpubPosition,
        onUpdateEpubProgress = null,
        onAction = onAction,
        onShareEntry = onShareEntry,
        onOpenExternalUrl = onOpenExternalUrl,
        backLabel = readerBackLabel(state),
    )
}

private const val READER_BACK_TITLE_MAX_CHARS = 24

internal fun readerBackLabel(state: ReaderUiState): String =
    when {
        state.isAboveReader -> formatPreviousReaderBackLabel(state.previousReaderTitle)
        state.isAboveBoardReader -> formatPreviousBoardBackLabel(state.previousBoardTitle)
        state.isAboveCatalogDetail ->
            formatPreviousCatalogDetailBackLabel(state.previousCatalogDetailTitle)
        state.isSearchOpen -> "← Search"
        else -> tabOrScopeReaderBackLabel(state)
    }

private fun tabOrScopeReaderBackLabel(state: ReaderUiState): String =
    when (state.activeTab) {
        AppTab.HOME -> "← Home"
        AppTab.BOARDS -> "← Boards"
        AppTab.QUEUE -> "← Queue"
        AppTab.STARRED -> "← Starred"
        AppTab.OFFLINE -> "← Offline"
        AppTab.LISTS -> "← Lists"
        AppTab.DIARY -> "← Diary"
        else ->
            when {
                state.selectedFeedId != null -> "← ${state.selectedFeedTitle ?: "Feed"}"
                state.selectedTag != null -> "← #${state.selectedTag}"
                else -> "← Inbox"
            }
    }

private const val BACK_PREFIX = "← "

private fun formatTruncatedBackLabel(title: String?, fallback: String): String {
    val clean = title?.let(::stripInlineMathDelimiters)?.trim()?.takeIf { it.isNotEmpty() }
    return when {
        clean == null -> "$BACK_PREFIX$fallback"
        clean.length > READER_BACK_TITLE_MAX_CHARS ->
            "$BACK_PREFIX${clean.take(READER_BACK_TITLE_MAX_CHARS - 1).trimEnd()}…"
        else -> "$BACK_PREFIX$clean"
    }
}

private fun formatPreviousReaderBackLabel(title: String?): String =
    formatTruncatedBackLabel(title = title, fallback = "Previous")

private fun formatPreviousBoardBackLabel(boardTitle: String?): String {
    val clean = boardTitle?.let(::stripInlineMathDelimiters)?.trim()?.takeIf { it.isNotEmpty() }
    return if (clean == null) "${BACK_PREFIX}Board" else "$BACK_PREFIX$clean"
}

private fun formatPreviousCatalogDetailBackLabel(title: String?): String =
    formatTruncatedBackLabel(title = title, fallback = "Details")

internal fun ReaderUiState.resolveActivePlayerEntry(activeAudioEntryId: String?): InboxEntry? {
    val activeId = activeAudioEntryId ?: return null
    val base = entryById[activeId] ?: return null
    val full =
        activePlayerNotesContent?.takeIf { it.itemId == base.id }
            ?: readerContent?.takeIf { it.itemId == base.id }
    return base.mergeReaderContent(full)
}

internal fun ReaderUiState.resolveActivePlayerFeed(activeAudioEntryId: String?): FeedItem? =
    resolveActivePlayerEntry(activeAudioEntryId)?.feedId?.let { fid ->
        feeds.firstOrNull { it.id == fid }
    }

internal fun ReaderUiState.isEntryInAudioUpNext(entryId: String): Boolean =
    entryId in audioQueueEntryIds

internal fun InboxEntry.mergeReaderContent(full: ReaderItemContent?): InboxEntry {
    if (full == null) return this
    val mergedHtml = pickLongerReaderText(full.contentHtml, contentHtml)
    val mergedText = pickLongerReaderText(full.contentText, contentText)
    val mergedSummary = pickLongerReaderText(full.summary, summary)
    val changed = mergedHtml != contentHtml || mergedText != contentText || mergedSummary != summary
    return if (changed) {
        copy(contentHtml = mergedHtml, contentText = mergedText, summary = mergedSummary)
    } else {
        this
    }
}

internal fun pickLongerReaderText(first: String?, second: String?): String? {
    val a = first?.takeIf { it.isNotBlank() }
    val b = second?.takeIf { it.isNotBlank() }
    return when {
        a == null -> b
        b == null -> a
        a.length >= b.length -> a
        else -> b
    }
}
