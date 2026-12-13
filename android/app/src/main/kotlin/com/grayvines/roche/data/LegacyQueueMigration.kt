package com.grayvines.roche.data

import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.model.InboxEntry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

internal suspend fun migrateLegacyNonAudioQueue(
    repository: RocheRepository,
    settingsRepository: SettingsRepository,
    snapshotFlow: Flow<RepositorySnapshot>,
    onQueueMigrated: suspend () -> Unit = {},
) {
    val currentSettings = settingsRepository.settings.first()
    if (currentSettings.migratedNonAudioQueueToWantRead) return
    if (currentSettings.queueItemIds.isEmpty()) {
        settingsRepository.update { it.copy(migratedNonAudioQueueToWantRead = true) }
        return
    }
    // Wait until Room has entries (e.g., after initial peer sync completes) before running the
    // one-shot migration so legacy IDs are migrated in-session rather than dropped on cold start.
    val snapshot = snapshotFlow.first { it.entries.isNotEmpty() }

    val outcome =
        migrateLegacyIdsForSnapshot(
            queueItemIds = currentSettings.queueItemIds,
            entries = snapshot.entries,
            repository = repository,
        )
    settingsRepository.update { current ->
        val updatedIds =
            current.queueItemIds
                .asSequence()
                .filterNot { it in outcome.removableIds }
                .map { id -> outcome.rewrites[id] ?: id }
                .distinct()
                .toList()
        current.copy(
            queueItemIds = updatedIds,
            migratedNonAudioQueueToWantRead = !outcome.hadFailure,
        )
    }
    onQueueMigrated()
}

/**
 * One-time migration from legacy local DataStore `Settings.queueItemIds` into the synced
 * `UP_NEXT_COLLECTION_ID` collection. Merges playable, non-archived, non-finished legacy IDs AFTER
 * any already-synced `UP_NEXT_COLLECTION_ID` entries so synced queue items from other peers are
 * never overwritten, then clears `Settings.queueItemIds`.
 */
internal suspend fun migrateAudioQueueToUpNext(
    repository: RocheRepository,
    settingsRepository: SettingsRepository,
    snapshotFlow: Flow<RepositorySnapshot>,
    onQueueMigrated: suspend () -> Unit = {},
) {
    val currentSettings = settingsRepository.settings.first()
    if (currentSettings.migratedAudioQueueToUpNext) return
    if (currentSettings.queueItemIds.isEmpty()) {
        settingsRepository.update { it.copy(migratedAudioQueueToUpNext = true) }
        return
    }
    val snapshot = snapshotFlow.first { it.entries.isNotEmpty() }
    val byId = snapshot.entries.associateBy { it.id }
    val legacyPlayableIds = ArrayList<String>()
    var hadFailure = false
    for (rawId in currentSettings.queueItemIds) {
        when (val lookup = resolveLegacyQueuedEntry(rawId, byId, repository)) {
            LegacyEntryLookup.Missing -> {}
            LegacyEntryLookup.Failed -> {
                hadFailure = true
            }
            is LegacyEntryLookup.Found -> {
                val entry = lookup.entry
                if (entry.isPlayableAudio && !entry.isArchived && !entry.isFinished) {
                    legacyPlayableIds.add(entry.id)
                }
            }
        }
    }
    val mergeOk =
        if (legacyPlayableIds.isEmpty()) {
            true
        } else {
            runSuspendCatching {
                repository.audioQueue.mergeLegacyQueueIds(legacyPlayableIds.distinct())
            }
                .isSuccess
        }
    if (!hadFailure && mergeOk) {
        settingsRepository.update {
            it.copy(queueItemIds = emptyList(), migratedAudioQueueToUpNext = true)
        }
        onQueueMigrated()
    }
}

private data class LegacyQueueMigrationOutcome(
    val removableIds: Set<String>,
    val rewrites: Map<String, String>,
    val hadFailure: Boolean,
)

private sealed interface LegacyEntryLookup {
    data class Found(val entry: InboxEntry) : LegacyEntryLookup

    data object Missing : LegacyEntryLookup

    data object Failed : LegacyEntryLookup
}

private suspend fun migrateLegacyIdsForSnapshot(
    queueItemIds: List<String>,
    entries: List<InboxEntry>,
    repository: RocheRepository,
): LegacyQueueMigrationOutcome {
    val byId = entries.associateBy { it.id }
    val removable = HashSet<String>()
    val rewrites = HashMap<String, String>()
    var hadFailure = false
    for (rawId in queueItemIds) {
        when (val lookup = resolveLegacyQueuedEntry(rawId, byId, repository)) {
            LegacyEntryLookup.Missing -> {
                removable.add(rawId)
            }
            LegacyEntryLookup.Failed -> {
                hadFailure = true
            }
            is LegacyEntryLookup.Found -> {
                val ok =
                    applyFoundLegacyQueueEntry(rawId, lookup.entry, repository, removable, rewrites)
                if (!ok) hadFailure = true
            }
        }
    }
    return LegacyQueueMigrationOutcome(
        removableIds = removable,
        rewrites = rewrites,
        hadFailure = hadFailure,
    )
}

private suspend fun applyFoundLegacyQueueEntry(
    rawId: String,
    entry: InboxEntry,
    repository: RocheRepository,
    removable: MutableSet<String>,
    rewrites: MutableMap<String, String>,
): Boolean =
    when {
        entry.isPlayableAudio -> {
            if (entry.id != rawId) rewrites[rawId] = entry.id
            true
        }
        entry.isArchived || entry.isFinished -> {
            removable.add(rawId)
            true
        }
        else -> {
            val added = runSuspendCatching {
                repository.catalog.addCollectionEntry(WANT_TO_READ_COLLECTION_ID, entry.id)
            }
                .isSuccess
            if (added) removable.add(rawId)
            added
        }
    }

private suspend fun resolveLegacyQueuedEntry(
    rawId: String,
    byId: Map<String, InboxEntry>,
    repository: RocheRepository,
): LegacyEntryLookup =
    byId[rawId]?.let { LegacyEntryLookup.Found(it) }
        ?: runSuspendCatching { repository.catalog.followMergedId(rawId) }
            .fold(
                onSuccess = { canonicalId ->
                    canonicalId?.let { byId[it] }?.let { LegacyEntryLookup.Found(it) }
                        ?: LegacyEntryLookup.Missing
                },
                onFailure = { LegacyEntryLookup.Failed },
            )
