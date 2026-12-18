package com.grayvines.roche.data.sync

enum class SyncPhase {
    IDLE,
    CONNECTING,
    UPLOADING,
    PULLING,
    RECONCILING,
    POLLING_LOCAL,
    CANCELLING,
}

enum class SyncEntityKind(val label: String) {
    FEEDS("Feeds"),
    COLLECTIONS("Lists & Tags"),
    ITEMS("Articles & Episodes"),
    MEMBERSHIPS("List Links"),
    DIARY("Diary"),
    RANKINGS("Rankings"),
    BOARDS("Boards"),
    DELETIONS("Deletions"),
}

enum class SyncEntityStatus {
    PENDING,
    ACTIVE,
    COMPLETED,
}

data class SyncEntityProgress(
    val kind: SyncEntityKind,
    val completed: Int = 0,
    val total: Int? = null,
    val status: SyncEntityStatus = SyncEntityStatus.PENDING,
) {
    val fraction: Float?
        get() {
            val knownTotal = total ?: return null
            if (knownTotal <= 0) return if (status == SyncEntityStatus.COMPLETED) 1f else 0f
            return completed.coerceIn(0, knownTotal).toFloat() / knownTotal.toFloat()
        }
}

data class SyncProgressState(
    val isActive: Boolean = false,
    val phase: SyncPhase = SyncPhase.IDLE,
    val headline: String = "",
    val detail: String = "",
    val currentPage: Int = 0,
    val currentSeq: Long = 0L,
    val targetSeq: Long? = null,
    val overallFraction: Float? = null,
    val entities: List<SyncEntityProgress> = emptyList(),
    val canCancel: Boolean = false,
    val pullStartSeq: Long = 0L,
) {
    val activeEntity: SyncEntityProgress?
        get() = entities.firstOrNull { it.status == SyncEntityStatus.ACTIVE }

    companion object {
        val Idle = SyncProgressState()
    }
}
