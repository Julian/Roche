package com.grayvines.roche.ui.reader

import com.grayvines.roche.data.InboxRepository
import com.grayvines.roche.data.ReaderItemContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class ReaderFeatureState(
    val selectedReaderEntryId: String? = null,
    val readerContent: ReaderItemContent? = null,
    val activePlayerNotesContent: ReaderItemContent? = null,
    val hydratingEntryIds: Set<String> = emptySet(),
)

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
            current.copy(
                selectedReaderEntryId = entryId,
                readerContent = current.readerContent?.takeIf { it.itemId == entryId },
                hydratingEntryIds = current.hydratingEntryIds + entryId,
            )
        }
    }

    fun closeReader() {
        _state.update { current ->
            if (current.selectedReaderEntryId == null && current.readerContent == null) {
                current
            } else {
                current.copy(selectedReaderEntryId = null, readerContent = null)
            }
        }
    }

    fun closeReaderKeepingNotesFor(entryId: String) {
        _state.update { current ->
            current.copy(
                selectedReaderEntryId = null,
                readerContent = current.readerContent?.takeIf { it.itemId == entryId },
            )
        }
    }

    fun clearIfEntryMatches(entryId: String) {
        _state.update { current ->
            if (current.selectedReaderEntryId == entryId) {
                current.copy(selectedReaderEntryId = null, readerContent = null)
            } else {
                current
            }
        }
    }

    fun clearRemovedEntries(removedIds: Set<String>) {
        if (removedIds.isEmpty()) return
        _state.update { current ->
            val nextReaderId = current.selectedReaderEntryId?.takeUnless { it in removedIds }
            val nextContent = nextReaderId?.let { current.readerContent }
            val nextPlayerNotes =
                current.activePlayerNotesContent?.takeUnless { it.itemId in removedIds }
            current.copy(
                selectedReaderEntryId = nextReaderId,
                readerContent = nextContent,
                activePlayerNotesContent = nextPlayerNotes,
            )
        }
    }

    fun pruneMissingReader(missingReaderId: String?) {
        if (missingReaderId == null) return
        _state.update { current ->
            if (current.selectedReaderEntryId == missingReaderId) {
                current.copy(selectedReaderEntryId = null, readerContent = null)
            } else {
                current
            }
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
