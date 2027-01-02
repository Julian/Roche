package com.grayvines.roche.ui.reader

import com.grayvines.roche.data.InboxRepository
import com.grayvines.roche.data.ReaderItemContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uniffi.roche_core.EpubReadingPosition

internal data class ReaderFeatureState(
    val selectedReaderEntryId: String? = null,
    val readerContent: ReaderItemContent? = null,
    val activePlayerNotesContent: ReaderItemContent? = null,
    val hydratingEntryIds: Set<String> = emptySet(),
    val fetchingFullEntryIds: Set<String> = emptySet(),
    val sessionAutoFinishedEntryId: String? = null,
    val contentResetSeq: Long = 0L,
) {
    val activeHydratingIds: Set<String>
        get() =
            if (fetchingFullEntryIds.isEmpty()) {
                hydratingEntryIds
            } else {
                hydratingEntryIds + fetchingFullEntryIds
            }
}

internal class ReaderFeatureModel(
    private val scope: CoroutineScope,
    private val inbox: InboxRepository,
    private val activePlayerIdProvider: () -> String?,
    private val onActivePlayerNotesUpdated: (String, ReaderItemContent) -> Unit,
    private val onActivePlayerCleared: () -> Unit = {},
    initialState: ReaderFeatureState = ReaderFeatureState(),
) {
    private val _state = MutableStateFlow(initialState)
    val state: StateFlow<ReaderFeatureState> = _state.asStateFlow()

    fun openReader(entryId: String) {
        _state.update { current ->
            val sameEntry = current.selectedReaderEntryId == entryId
            current.copy(
                selectedReaderEntryId = entryId,
                readerContent = current.readerContent?.takeIf { it.itemId == entryId },
                hydratingEntryIds = current.hydratingEntryIds + entryId,
                sessionAutoFinishedEntryId =
                    if (sameEntry) current.sessionAutoFinishedEntryId else null,
            )
        }
    }

    fun redirectReader(fromEntryId: String, toEntryId: String) {
        _state.update { current ->
            current.copy(
                selectedReaderEntryId = toEntryId,
                readerContent = current.readerContent?.takeIf { it.itemId == toEntryId },
                hydratingEntryIds = current.hydratingEntryIds - fromEntryId + toEntryId,
                sessionAutoFinishedEntryId = null,
            )
        }
    }

    fun clearHydrating(entryId: String) {
        _state.update { current ->
            if (entryId in current.hydratingEntryIds) {
                current.copy(hydratingEntryIds = current.hydratingEntryIds - entryId)
            } else {
                current
            }
        }
    }

    fun closeReader() {
        _state.update { current ->
            if (
                current.selectedReaderEntryId == null &&
                    current.readerContent == null &&
                    current.sessionAutoFinishedEntryId == null
            ) {
                current
            } else {
                current.copy(
                    selectedReaderEntryId = null,
                    readerContent = null,
                    sessionAutoFinishedEntryId = null,
                )
            }
        }
    }

    fun closeReaderKeepingNotesFor(entryId: String) {
        _state.update { current ->
            current.copy(
                selectedReaderEntryId = null,
                readerContent = current.readerContent?.takeIf { it.itemId == entryId },
                sessionAutoFinishedEntryId = null,
            )
        }
    }

    fun clearIfEntryMatches(entryId: String) {
        _state.update { current ->
            val clearReader = current.selectedReaderEntryId == entryId
            val clearAuto = current.sessionAutoFinishedEntryId == entryId
            if (!clearReader && !clearAuto) {
                current
            } else {
                current.copy(
                    selectedReaderEntryId =
                        current.selectedReaderEntryId.takeUnless { clearReader },
                    readerContent = current.readerContent.takeUnless { clearReader },
                    sessionAutoFinishedEntryId =
                        current.sessionAutoFinishedEntryId.takeUnless { clearAuto },
                )
            }
        }
    }

    fun markSessionAutoFinished(entryId: String) {
        _state.update { current ->
            if (current.selectedReaderEntryId == entryId) {
                current.copy(sessionAutoFinishedEntryId = entryId)
            } else {
                current
            }
        }
    }

    fun clearSessionAutoFinished(entryId: String) {
        _state.update { current ->
            if (current.sessionAutoFinishedEntryId == entryId) {
                current.copy(sessionAutoFinishedEntryId = null)
            } else {
                current
            }
        }
    }

    fun tryStartFetchingFull(entryId: String): Boolean {
        var started = false
        _state.update { current ->
            if (entryId in current.fetchingFullEntryIds) {
                current
            } else {
                started = true
                current.copy(fetchingFullEntryIds = current.fetchingFullEntryIds + entryId)
            }
        }
        return started
    }

    fun finishFetchingFull(entryId: String) {
        _state.update { current ->
            if (entryId in current.fetchingFullEntryIds) {
                current.copy(fetchingFullEntryIds = current.fetchingFullEntryIds - entryId)
            } else {
                current
            }
        }
    }

    fun bumpContentResetSeq() {
        _state.update { current -> current.copy(contentResetSeq = current.contentResetSeq + 1L) }
    }

    fun clearRemovedEntries(removedIds: Set<String>) {
        if (removedIds.isEmpty()) return
        _state.update { current ->
            val nextReaderId = current.selectedReaderEntryId?.takeUnless { it in removedIds }
            val nextContent = nextReaderId?.let { current.readerContent }
            val nextPlayerNotes =
                current.activePlayerNotesContent?.takeUnless { it.itemId in removedIds }
            val nextAutoFinished =
                current.sessionAutoFinishedEntryId?.takeUnless { it in removedIds }
            current.copy(
                selectedReaderEntryId = nextReaderId,
                readerContent = nextContent,
                activePlayerNotesContent = nextPlayerNotes,
                sessionAutoFinishedEntryId = nextAutoFinished,
            )
        }
    }

    fun pruneMissingReader(missingReaderId: String?) {
        if (missingReaderId != null) {
            clearIfEntryMatches(missingReaderId)
        }
    }

    fun hydrateEntryIfNeeded(entryId: String) {
        scope.launch {
            try {
                val hydrated =
                    inbox.hydrateItemContentIfNeeded(entryId) { localContent ->
                        applyReaderContentIfActive(entryId, localContent)
                    }
                if (hydrated != null) {
                    applyReaderContentIfActive(entryId, hydrated)
                }
            } finally {
                _state.update { current ->
                    if (entryId in current.hydratingEntryIds) {
                        current.copy(hydratingEntryIds = current.hydratingEntryIds - entryId)
                    } else {
                        current
                    }
                }
            }
        }
    }

    fun applyReaderContentIfActive(entryId: String, content: ReaderItemContent) {
        val activePlayerId = activePlayerIdProvider()
        _state.update { current ->
            val nextReader =
                if (current.selectedReaderEntryId == entryId) content else current.readerContent
            val nextPlayerNotes =
                if (activePlayerId == entryId) content else current.activePlayerNotesContent
            if (
                nextReader !== current.readerContent ||
                    nextPlayerNotes !== current.activePlayerNotesContent
            ) {
                current.copy(
                    readerContent = nextReader,
                    activePlayerNotesContent = nextPlayerNotes,
                )
            } else {
                current
            }
        }
        if (activePlayerId == entryId) {
            onActivePlayerNotesUpdated(entryId, content)
        }
    }

    suspend fun updateReadProgress(
        entryId: String,
        progress: Double,
        isAudioActiveForEntry: Boolean,
    ) {
        if (entryId in _state.value.fetchingFullEntryIds || isAudioActiveForEntry) return
        val autoFinished =
            inbox.updateReadProgress(
                itemId = entryId,
                progress = progress,
                fromAudioPlayback = false,
            )
        if (autoFinished) {
            markSessionAutoFinished(entryId)
        }
    }

    internal suspend fun updateEpubProgress(
        entryId: String,
        overallProgress: Double,
        epubPosition: EpubReadingPosition,
        markFinished: Boolean,
        isAudioActiveForEntry: Boolean,
    ) {
        if (entryId in _state.value.fetchingFullEntryIds || isAudioActiveForEntry) return
        inbox.updateEpubProgress(
            entryId = entryId,
            overallProgress = overallProgress,
            epubPosition = epubPosition,
            markFinished = markFinished,
        )
        if (markFinished) {
            markSessionAutoFinished(entryId)
        }
    }

    suspend fun fetchFullArticle(
        entryId: String,
        onShowStatusMessage: (String) -> Unit,
    ) {
        if (!tryStartFetchingFull(entryId)) return
        onShowStatusMessage("Fetching full article…")
        try {
            inbox
                .fetchFullArticleContent(
                    itemId = entryId,
                    shouldUndoAutoFinish = {
                        val current = _state.value
                        current.selectedReaderEntryId == entryId &&
                            current.sessionAutoFinishedEntryId == entryId
                    },
                )
                .onSuccess { (content, didUndoAutoFinish) ->
                    clearSessionAutoFinished(entryId)
                    if (_state.value.selectedReaderEntryId == entryId) {
                        applyReaderContentIfActive(entryId, content)
                        bumpContentResetSeq()
                    }
                    val msg =
                        if (didUndoAutoFinish) {
                            "Full article fetched · marked unread"
                        } else {
                            "Full article fetched"
                        }
                    onShowStatusMessage(msg)
                }
                .onFailure { error ->
                    onShowStatusMessage(
                        error.message?.takeIf { it.isNotBlank() }
                            ?: "Could not extract full article from the original page"
                    )
                }
        } finally {
            finishFetchingFull(entryId)
        }
    }

    suspend fun refreshActiveEpisodeNotes(entryId: String?) {
        if (entryId == null) {
            _state.update { current ->
                if (current.activePlayerNotesContent != null) {
                    current.copy(activePlayerNotesContent = null)
                } else {
                    current
                }
            }
            onActivePlayerCleared()
            return
        }
        _state.update { current ->
            val kept = current.activePlayerNotesContent?.takeIf { it.itemId == entryId }
            if (kept !== current.activePlayerNotesContent) {
                current.copy(activePlayerNotesContent = kept)
            } else {
                current
            }
        }
        val hydrated =
            inbox.hydrateItemContentIfNeeded(entryId) { localContent ->
                applyReaderContentIfActive(entryId, localContent)
            }
        if (hydrated != null) {
            applyReaderContentIfActive(entryId, hydrated)
        }
    }
}
