package com.grayvines.roche.playback

import com.grayvines.roche.core.coreJson
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.writeBytesAtomicallyToFile
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val MAX_SESSION_FILE_BYTES = 64L * 1024L

private val playbackSessionJson: Json =
    Json(coreJson) {
        encodeDefaults = true
    }

@Serializable
data class PersistedPlaybackSession(
    val version: Int = CURRENT_VERSION,
    val entryId: String,
    val positionMs: Long,
    val durationMs: Long,
    val savedAtEpochMs: Long,
    val pausedAtEpochMs: Long? = null,
    val wasPlaying: Boolean = false,
    val wasArchivedAtSave: Boolean = false,
    val lastPersistedRoomProgress: Double? = null,
) {
    companion object {
        const val CURRENT_VERSION = 1
    }
}

interface PlaybackSessionPersistence {
    suspend fun load(): PersistedPlaybackSession?

    fun scheduleSave(session: PersistedPlaybackSession)

    fun scheduleClear()
}

object NoOpPlaybackSessionPersistence : PlaybackSessionPersistence {
    override suspend fun load(): PersistedPlaybackSession? = null

    override fun scheduleSave(session: PersistedPlaybackSession) = Unit

    override fun scheduleClear() = Unit
}

class FilePlaybackSessionStore(
    private val file: File,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : PlaybackSessionPersistence {
    private sealed interface PendingOp {
        val seq: Long

        data class Save(override val seq: Long, val session: PersistedPlaybackSession) : PendingOp

        data class Clear(override val seq: Long) : PendingOp
    }

    private val writeSeq = AtomicLong(0L)
    private val lastExecutedSeq = AtomicLong(0L)
    private val pendingOp = AtomicReference<PendingOp?>(null)
    private val draining = AtomicBoolean(false)
    private val activeDrainJob = AtomicReference<Job?>(null)
    private val ioMutex = Mutex()

    override suspend fun load(): PersistedPlaybackSession? =
        withContext(ioDispatcher) {
            ioMutex.withLock {
                drainPendingLocked()
                if (!file.exists() || !file.isFile) {
                    null
                } else {
                    decodeAndValidateFile()
                }
            }
        }

    override fun scheduleSave(session: PersistedPlaybackSession) {
        enqueueOp(PendingOp.Save(seq = writeSeq.incrementAndGet(), session = session))
    }

    override fun scheduleClear() {
        enqueueOp(PendingOp.Clear(seq = writeSeq.incrementAndGet()))
    }

    internal suspend fun awaitPendingWrites() {
        while (true) {
            val job = activeDrainJob.get()
            if (job != null && !job.isCompleted) {
                job.join()
            }
            if (pendingOp.get() != null) {
                withContext(ioDispatcher) { ioMutex.withLock { drainPendingLocked() } }
            }
            if (pendingOp.get() == null && !draining.get()) return
            yield()
        }
    }

    private fun enqueueOp(op: PendingOp) {
        while (true) {
            if (op.seq <= lastExecutedSeq.get()) return
            val current = pendingOp.get()
            if (current != null && current.seq > op.seq) return
            if (pendingOp.compareAndSet(current, op)) break
        }
        launchDrainIfNeeded()
    }

    private fun launchDrainIfNeeded() {
        if (!draining.compareAndSet(false, true)) return
        val job =
            scope.launch(ioDispatcher) {
                ioMutex.withLock { drainPendingLocked() }
            }
        activeDrainJob.set(job)
        job.invokeOnCompletion {
            draining.set(false)
            val scopeActive = scope.coroutineContext[Job]?.isActive != false
            if (pendingOp.get() != null && scopeActive) {
                launchDrainIfNeeded()
            }
        }
    }

    private fun drainPendingLocked() {
        var op = pendingOp.getAndSet(null)
        while (op != null) {
            if (op.seq > lastExecutedSeq.get()) {
                lastExecutedSeq.set(op.seq)
                executeOpLocked(op)
            }
            op = pendingOp.getAndSet(null)
        }
    }

    private fun executeOpLocked(op: PendingOp) {
        when (op) {
            is PendingOp.Save -> {
                runCatchingIgnoring {
                    val bytes =
                        playbackSessionJson
                            .encodeToString(PersistedPlaybackSession.serializer(), op.session)
                            .toByteArray(Charsets.UTF_8)
                    writeBytesAtomicallyToFile(bytes, file)
                }
            }
            is PendingOp.Clear -> {
                deleteSessionFileQuietly()
            }
        }
    }

    private fun decodeAndValidateFile(): PersistedPlaybackSession? {
        val raw = runCatching {
            if (file.length() > MAX_SESSION_FILE_BYTES) {
                null
            } else {
                file.readText(Charsets.UTF_8)
            }
        }
            .getOrNull()
        val decoded = raw?.let { text ->
            runCatching {
                playbackSessionJson.decodeFromString(
                    PersistedPlaybackSession.serializer(),
                    text,
                )
            }
                .getOrNull()
        }
        return if (decoded != null && isValidPersistedSession(decoded)) {
            decoded
        } else {
            deleteSessionFileQuietly()
            null
        }
    }

    private fun deleteSessionFileQuietly() {
        runCatchingIgnoring {
            if (file.exists()) {
                file.delete()
            }
        }
    }
}

internal fun isValidPersistedSession(session: PersistedPlaybackSession): Boolean {
    val validRoomProgress =
        session.lastPersistedRoomProgress == null ||
            session.lastPersistedRoomProgress.isFinite() &&
                session.lastPersistedRoomProgress in 0.0..1.0
    val validTimestamps =
        session.savedAtEpochMs >= 0L &&
            (session.pausedAtEpochMs == null || session.pausedAtEpochMs >= 0L)
    return session.version == PersistedPlaybackSession.CURRENT_VERSION &&
        session.entryId.isNotBlank() &&
        session.positionMs >= 0L &&
        session.durationMs >= 0L &&
        validTimestamps &&
        validRoomProgress
}
