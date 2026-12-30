package com.grayvines.roche.ui.settings

import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.data.FeedRepository
import com.grayvines.roche.ui.shell.ActiveModalSheet
import com.grayvines.roche.ui.shell.formatErrorDetail
import java.io.File
import java.util.concurrent.atomic.AtomicLong

internal class AntennaPodImportCoordinator(
    private val feedsRepository: FeedRepository,
    private val currentActiveModal: () -> ActiveModalSheet?,
    private val updateActiveModal: ((ActiveModalSheet?) -> ActiveModalSheet?) -> Unit,
    private val tryAcquireSyncLock: () -> Boolean,
    private val releaseSyncLock: () -> Unit,
    private val onShowStatusMessage: (String) -> Unit,
) {
    private val generation = AtomicLong(0L)
    @Volatile private var stagedFile: File? = null

    internal suspend fun preview(backupFile: File, displayName: String) {
        val active = currentActiveModal() as? ActiveModalSheet.AntennaPodImport
        if (active?.isImporting == true) {
            deleteFileIfDifferentFromStaged(backupFile)
            return
        }
        val gen = generation.incrementAndGet()
        replaceStagedFile(backupFile)
        val path = backupFile.absolutePath
        updateActiveModal {
            ActiveModalSheet.AntennaPodImport(
                stagedFilePath = path,
                displayName = displayName,
                isLoadingPreview = true,
            )
        }
        feedsRepository
            .previewAntennaPodImport(backupFile)
            .onSuccess { report ->
                if (generation.get() != gen) {
                    deleteFileIfDifferentFromStaged(backupFile)
                } else {
                    updateMatchingModal(path) { current ->
                        current.copy(
                            isLoadingPreview = false,
                            previewReport = report,
                            errorMessage = null,
                        )
                    }
                }
            }
            .onFailure { error ->
                val detail = formatErrorDetail(error, "Invalid AntennaPod backup")
                if (generation.get() == gen) {
                    cleanupStagedFile()
                    updateMatchingModal(path) { current ->
                        current.copy(
                            isLoadingPreview = false,
                            previewReport = null,
                            errorMessage = detail,
                            errorSequence = current.errorSequence + 1L,
                        )
                    }
                } else {
                    deleteFileIfDifferentFromStaged(backupFile)
                }
            }
    }

    internal suspend fun confirm() {
        val modal = currentActiveModal() as? ActiveModalSheet.AntennaPodImport
        val canConfirm =
            modal != null &&
                !modal.isImporting &&
                !modal.isLoadingPreview &&
                modal.previewReport != null
        if (!canConfirm) return
        if (!tryAcquireSyncLock()) {
            updateMatchingModal(modal.stagedFilePath) { current ->
                current.copy(
                    errorMessage = "Another sync or import is already running",
                    errorSequence = current.errorSequence + 1L,
                )
            }
            return
        }
        val targetFile = stagedFile ?: File(modal.stagedFilePath)
        updateMatchingModal(modal.stagedFilePath) { current ->
            current.copy(isImporting = true, errorMessage = null)
        }
        try {
            feedsRepository
                .importAntennaPodBackup(targetFile)
                .onSuccess { report ->
                    cleanupStagedFile()
                    clearAntennaPodModal()
                    onShowStatusMessage(formatAntennaPodImportResultMessage(report))
                }
                .onFailure { error ->
                    cleanupStagedFile()
                    val detail = formatErrorDetail(error, "Import failed")
                    updateMatchingModal(modal.stagedFilePath) { current ->
                        current.copy(
                            isImporting = false,
                            previewReport = null,
                            errorMessage = detail,
                            errorSequence = current.errorSequence + 1L,
                        )
                    }
                }
        } finally {
            releaseSyncLock()
        }
    }

    internal fun dismiss() {
        val modal = currentActiveModal() as? ActiveModalSheet.AntennaPodImport
        if (modal?.isImporting == true) return
        generation.incrementAndGet()
        cleanupStagedFile()
        if (modal != null) clearAntennaPodModal()
    }

    internal fun cleanupStagedFile() {
        val old = stagedFile
        stagedFile = null
        if (old != null) runCatchingIgnoring { old.delete() }
    }

    private fun updateMatchingModal(
        stagedPath: String,
        transform: (ActiveModalSheet.AntennaPodImport) -> ActiveModalSheet.AntennaPodImport,
    ) {
        updateActiveModal { active ->
            val cur = active as? ActiveModalSheet.AntennaPodImport
            if (cur != null && cur.stagedFilePath == stagedPath) {
                transform(cur)
            } else {
                active
            }
        }
    }

    private fun clearAntennaPodModal() {
        updateActiveModal { active ->
            if (active is ActiveModalSheet.AntennaPodImport) null else active
        }
    }

    private fun replaceStagedFile(next: File) {
        val prev = stagedFile
        stagedFile = next
        if (prev != null && prev.absolutePath != next.absolutePath) {
            runCatchingIgnoring { prev.delete() }
        }
    }

    private fun deleteFileIfDifferentFromStaged(file: File) {
        if (stagedFile?.absolutePath != file.absolutePath) {
            runCatchingIgnoring { file.delete() }
        }
    }
}
