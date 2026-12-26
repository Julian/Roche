package com.grayvines.roche.data.sync

import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.SyncDao
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.normalizeServerUrl
import java.util.Locale
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal const val FLAG_LAST_PEER_SYNC_CURSOR = "last_peer_sync_cursor"
private const val CURSOR_LOG_TAG = "PeerSyncCursorStore"
private const val CURSOR_FIELD_SEP = '\u0000'
private const val EXPECTED_CURSOR_PARTS = 3
private const val MULTI_SOURCE_THROTTLE_THRESHOLD = 2

internal fun normalizeSyncCursorOrigin(serverUrl: String): String =
    normalizeServerUrl(serverUrl).ifBlank { serverUrl.trim() }.lowercase(Locale.ROOT)

/**
 * Crash-recovery cursor record stored atomically in SQLite `local_sync_flags` alongside reconciled
 * page rows.
 *
 * Storing `(origin, baseCursor, committedCursor)` ensures recovery applies ONLY when restarting
 * against the same server origin while DataStore still holds the pre-sync [baseCursor]; changing
 * `serverUrl`, resetting `Settings.lastPeerSyncCursor`, or seeding a different cursor in tests
 * automatically ignores any stale SQLite record.
 */
internal data class PersistedSyncCursorRecord(
    val origin: String,
    val baseCursor: String,
    val committedCursor: String,
) {
    fun encode(): String = "$origin$CURSOR_FIELD_SEP$baseCursor$CURSOR_FIELD_SEP$committedCursor"

    companion object {
        fun parse(raw: String?): PersistedSyncCursorRecord? {
            if (raw.isNullOrEmpty()) return null
            val parts = raw.split(CURSOR_FIELD_SEP)
            val origin = parts.getOrNull(0)?.trim().orEmpty()
            val committed = parts.getOrNull(2)?.trim().orEmpty()
            return if (
                parts.size == EXPECTED_CURSOR_PARTS && origin.isNotEmpty() && committed.isNotEmpty()
            ) {
                PersistedSyncCursorRecord(
                    origin = origin,
                    baseCursor = parts[1].trim(),
                    committedCursor = committed,
                )
            } else {
                null
            }
        }
    }
}

internal data class ResolvedStartingCursor(
    val effectiveCursor: String,
    val startingSinceSeq: Long,
    val baseSettingsCursor: String,
    val recoveredFromSqlite: Boolean,
)

internal suspend fun resolveStartingSyncCursor(
    dao: SyncDao,
    settings: Settings,
    sinceSeqOverride: Long?,
): ResolvedStartingCursor {
    val settingsCursor = settings.lastPeerSyncCursor.trim()
    if (sinceSeqOverride != null) {
        return ResolvedStartingCursor(
            effectiveCursor = settingsCursor,
            startingSinceSeq = sinceSeqOverride,
            baseSettingsCursor = settingsCursor,
            recoveredFromSqlite = false,
        )
    }
    val origin = normalizeSyncCursorOrigin(settings.serverUrl)
    val stored = PersistedSyncCursorRecord.parse(dao.getLocalSyncFlag(FLAG_LAST_PEER_SYNC_CURSOR))
    val canRecover =
        origin.isNotEmpty() &&
            stored != null &&
            stored.origin == origin &&
            stored.baseCursor == settingsCursor
    return if (canRecover) {
        ResolvedStartingCursor(
            effectiveCursor = stored.committedCursor,
            startingSinceSeq = parseSyncSeqCursor(stored.committedCursor),
            baseSettingsCursor = settingsCursor,
            recoveredFromSqlite = stored.committedCursor != settingsCursor,
        )
    } else {
        ResolvedStartingCursor(
            effectiveCursor = settingsCursor,
            startingSinceSeq = parseSyncSeqCursor(settingsCursor),
            baseSettingsCursor = settingsCursor,
            recoveredFromSqlite = false,
        )
    }
}

internal suspend fun clearPersistedSyncCursorFlag(
    dao: SyncDao,
    writeLock: DbWriteLock,
    expectedOrigin: String? = null,
) {
    writeLock.withBackgroundWriteTx(dao) {
        if (expectedOrigin == null) {
            dao.deleteLocalSyncFlag(FLAG_LAST_PEER_SYNC_CURSOR)
        } else {
            val stored =
                PersistedSyncCursorRecord.parse(dao.getLocalSyncFlag(FLAG_LAST_PEER_SYNC_CURSOR))
            if (stored == null || stored.origin == expectedOrigin) {
                dao.deleteLocalSyncFlag(FLAG_LAST_PEER_SYNC_CURSOR)
            }
        }
    }
}

/**
 * Tracks sync cursor advancement across all pages of a sync cycle so each page commits its cursor
 * atomically inside SQLite and mirrors to DataStore once when the cycle ends (or on reset).
 */
internal class SyncCursorSession(
    private val origin: String,
    baseSettingsCursor: String,
    initialCommittedCursor: String,
    initiallyPendingMirror: Boolean,
    initialWroteSqliteFlag: Boolean,
) {
    private var baseSettingsCursor: String = baseSettingsCursor
    private var committedCursor: String = initialCommittedCursor
    private var hasPendingMirror: Boolean = initiallyPendingMirror
    private var wroteSqliteFlag: Boolean = initialWroteSqliteFlag

    fun encodeInTxCursorFlag(nextCursor: String): String? =
        if (origin.isEmpty()) {
            null
        } else {
            PersistedSyncCursorRecord(
                    origin = origin,
                    baseCursor = baseSettingsCursor,
                    committedCursor = nextCursor,
                )
                .encode()
        }

    fun recordCommitted(nextCursor: String, persistedToSqlite: Boolean) {
        committedCursor = nextCursor
        hasPendingMirror = committedCursor != baseSettingsCursor
        if (persistedToSqlite) {
            wroteSqliteFlag = true
        }
    }

    suspend fun persistResetAndMirror(
        dao: SyncDao,
        writeLock: DbWriteLock,
        resetReason: String?,
        resetCursor: String,
        onSyncCursorUpdated: suspend (String) -> Unit,
    ): String {
        val cursorFlag = encodeInTxCursorFlag(resetCursor)
        val resetMode =
            persistPendingResetMode(
                dao = dao,
                writeLock = writeLock,
                resetReason = resetReason,
                cursorFlagValue = cursorFlag,
            )
        committedCursor = resetCursor
        hasPendingMirror = committedCursor != baseSettingsCursor
        if (cursorFlag != null) {
            wroteSqliteFlag = true
        }
        val mirrorResult = runSuspendCatching { onSyncCursorUpdated(resetCursor) }
        if (mirrorResult.isSuccess) {
            baseSettingsCursor = resetCursor
            hasPendingMirror = false
            clearSqliteFlagSafely(dao, writeLock)
        } else {
            RocheLog.warn(
                CURSOR_LOG_TAG,
                "Failed mirroring reset sync cursor to settings; retaining SQLite cursor flag",
                mirrorResult.exceptionOrNull(),
            )
        }
        return resetMode
    }

    suspend fun mirrorCommittedCursorOnExit(
        dao: SyncDao,
        writeLock: DbWriteLock,
        onSyncCursorUpdated: suspend (String) -> Unit,
    ) {
        withContext(NonCancellable) {
            var mirrorSucceeded = true
            if (hasPendingMirror || committedCursor != baseSettingsCursor) {
                val mirrorResult = runSuspendCatching { onSyncCursorUpdated(committedCursor) }
                if (mirrorResult.isSuccess) {
                    baseSettingsCursor = committedCursor
                    hasPendingMirror = false
                } else {
                    mirrorSucceeded = false
                    RocheLog.warn(
                        CURSOR_LOG_TAG,
                        "Failed mirroring sync cursor to settings; retaining SQLite cursor flag",
                        mirrorResult.exceptionOrNull(),
                    )
                }
            }
            if (mirrorSucceeded) {
                clearSqliteFlagSafely(dao, writeLock)
            }
        }
    }

    private suspend fun clearSqliteFlagSafely(dao: SyncDao, writeLock: DbWriteLock) {
        if (!wroteSqliteFlag) return
        runSuspendCatching {
            clearPersistedSyncCursorFlag(
                dao = dao,
                writeLock = writeLock,
                expectedOrigin = origin.takeIf { it.isNotEmpty() },
            )
        }
            .onSuccess { wroteSqliteFlag = false }
            .onFailure { err ->
                RocheLog.warn(CURSOR_LOG_TAG, "Failed clearing SQLite sync cursor flag", err)
            }
    }

    companion object {
        fun fromResolved(serverUrl: String, resolved: ResolvedStartingCursor): SyncCursorSession =
            SyncCursorSession(
                origin = normalizeSyncCursorOrigin(serverUrl),
                baseSettingsCursor = resolved.baseSettingsCursor,
                initialCommittedCursor = resolved.effectiveCursor,
                initiallyPendingMirror = resolved.recoveredFromSqlite,
                initialWroteSqliteFlag = resolved.recoveredFromSqlite,
            )
    }
}

/**
 * Thread-safe, ref-counted wrapper around `onMultiPagePullActiveChanged` so nested multi-page
 * pulls, multi-round overflow drains, and cooperative poll batches emit strictly ordered balanced
 * transitions and an inner `finally` never turns off an outer active throttle.
 */
internal class MultiPageThrottleGuard(private val onChanged: (Boolean) -> Unit) {
    private val lock = Any()
    private var activeDepth: Int = 0

    fun enter() {
        synchronized(lock) {
            if (activeDepth == 0) {
                onChanged(true)
            }
            activeDepth += 1
        }
    }

    fun exit() {
        synchronized(lock) {
            if (activeDepth <= 0) return
            if (activeDepth == 1) {
                onChanged(false)
            }
            activeDepth -= 1
        }
    }
}

internal class CooperativePollBatchThrottle(private val guard: MultiPageThrottleGuard?) {
    private val lock = Any()
    private var discoveredCount: Int = 0
    private var entered: Boolean = false
    private var closed: Boolean = false

    fun onDueSourcesDiscovered(delta: Int) {
        if (guard == null || delta <= 0) return
        synchronized(lock) {
            if (closed) return
            discoveredCount += delta
            if (!entered && discoveredCount >= MULTI_SOURCE_THROTTLE_THRESHOLD) {
                guard.enter()
                entered = true
            }
        }
    }

    fun close() {
        if (guard == null) return
        synchronized(lock) {
            closed = true
            if (entered) {
                guard.exit()
                entered = false
            }
        }
    }
}
