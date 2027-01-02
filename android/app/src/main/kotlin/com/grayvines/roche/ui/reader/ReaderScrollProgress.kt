package com.grayvines.roche.ui.reader

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import com.grayvines.roche.core.hasFullPaperReaderHtml
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.ui.shell.MainAction
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
internal fun ReaderScrollProgressEffect(
    entry: InboxEntry,
    listState: LazyListState,
    isAwaitingContent: Boolean,
    pdfPageCount: Int = 0,
    suppressAutoFinish: Boolean = false,
    contentResetSeq: Long = 0L,
    onAction: (MainAction) -> Unit,
) {
    if (entry.contentType == ContentType.EPUB) return
    val bodyLengthBucket = readerBodyCharCount(entry) + pdfPageCount
    var restoredBodyBucket by remember(entry.id) { mutableIntStateOf(-1) }
    var lastHandledResetSeq by remember(entry.id) { mutableLongStateOf(contentResetSeq) }
    var hasUserScrolled by remember(entry.id) { mutableStateOf(false) }
    val totalItems by
        remember(listState) { derivedStateOf { listState.layoutInfo.totalItemsCount } }
    val canScroll by
        remember(listState) {
            derivedStateOf { listState.canScrollForward || listState.canScrollBackward }
        }
    LaunchedEffect(
        entry.id,
        entry.status,
        entry.isFinished,
        bodyLengthBucket,
        totalItems,
        canScroll,
        isAwaitingContent,
        suppressAutoFinish,
        contentResetSeq,
    ) {
        if (!isAwaitingContent && totalItems > 0) {
            if (contentResetSeq != lastHandledResetSeq) {
                lastHandledResetSeq = contentResetSeq
                hasUserScrolled = false
                restoredBodyBucket = bodyLengthBucket
                listState.scrollToItem(0)
            }
            restoredBodyBucket =
                syncReaderInitialOrFitScroll(
                    entry = entry,
                    listState = listState,
                    bodyLengthBucket = bodyLengthBucket,
                    pdfPageCount = pdfPageCount,
                    restoredBodyBucket = restoredBodyBucket,
                    totalItems = totalItems,
                    canScroll = canScroll,
                    hasUserScrolled = hasUserScrolled,
                    suppressAutoFinish = suppressAutoFinish,
                    onAction = onAction,
                )
        }
    }

    ReaderScrollCommitEffect(
        entry = entry,
        listState = listState,
        pdfPageCount = pdfPageCount,
        canScroll = canScroll,
        hasUserScrolled = hasUserScrolled,
        suppressAutoFinish = suppressAutoFinish,
        onUserScrolled = { hasUserScrolled = true },
        onAction = onAction,
    )
}

@Suppress("LongParameterList")
@Composable
private fun ReaderScrollCommitEffect(
    entry: InboxEntry,
    listState: LazyListState,
    pdfPageCount: Int,
    canScroll: Boolean,
    hasUserScrolled: Boolean,
    suppressAutoFinish: Boolean,
    onUserScrolled: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val latestEntry by rememberUpdatedState(entry)
    val latestPdfPageCount by rememberUpdatedState(pdfPageCount)
    val latestSuppressAutoFinish by rememberUpdatedState(suppressAutoFinish)
    val latestOnAction by rememberUpdatedState(onAction)
    LaunchedEffect(entry.id, listState.isScrollInProgress, canScroll) {
        if (listState.isScrollInProgress) {
            if (hasFullReadableBodyForAutoTrack(latestEntry, latestPdfPageCount)) {
                onUserScrolled()
            }
        } else if (hasUserScrolled && canScroll) {
            maybeCommitScrolledProgress(
                latestEntry,
                listState,
                latestPdfPageCount,
                latestSuppressAutoFinish,
                latestOnAction,
            )
        }
    }
}

internal fun shouldRestoreReaderScroll(entry: InboxEntry): Boolean =
    !entry.isArchived &&
        entry.readProgress in READER_RESTORE_MIN_PROGRESS..READER_RESTORE_MAX_PROGRESS

@Suppress("LongParameterList")
private suspend fun syncReaderInitialOrFitScroll(
    entry: InboxEntry,
    listState: LazyListState,
    bodyLengthBucket: Int,
    pdfPageCount: Int,
    restoredBodyBucket: Int,
    totalItems: Int,
    canScroll: Boolean,
    hasUserScrolled: Boolean,
    suppressAutoFinish: Boolean,
    onAction: (MainAction) -> Unit,
): Int {
    if (canScroll && !hasUserScrolled && restoredBodyBucket != bodyLengthBucket) {
        if (shouldRestoreReaderScroll(entry)) {
            val targetIndex =
                (entry.readProgress.coerceIn(0.0, 1.0) * (totalItems - 1))
                    .roundToInt()
                    .coerceIn(0, totalItems - 1)
            listState.scrollToItem(targetIndex)
        }
        return bodyLengthBucket
    }
    if (
        shouldAutoCompleteViewportFit(
            entry = entry,
            bodyLengthBucket = bodyLengthBucket,
            pdfPageCount = pdfPageCount,
            canScroll = canScroll,
            suppressAutoFinish = suppressAutoFinish,
        ) && awaitReaderViewportDwell(listState)
    ) {
        onAction(MainAction.UpdateReadProgress(entry.id, 1.0))
    }
    return restoredBodyBucket
}

private fun readerBodyCharCount(entry: InboxEntry): Int =
    (entry.contentHtml?.length ?: 0) +
        (entry.contentText?.length ?: 0) +
        (entry.summary?.length ?: 0)

private fun isReadableTextEntry(entry: InboxEntry): Boolean {
    val isNonScrollMedia =
        entry.contentType == ContentType.VIDEO ||
            entry.contentType == ContentType.AUDIO ||
            entry.contentType == ContentType.EPUB
    return !isNonScrollMedia && !entry.isPodcastEpisode
}

internal fun isPaperOrPdfEntry(entry: InboxEntry): Boolean =
    entry.entryKind == EntryKind.PAPER ||
        entry.contentType == ContentType.PDF ||
        isPdfLikeEntry(entry)

private fun hasNonAbstractPaperHtml(entry: InboxEntry): Boolean =
    hasFullPaperReaderHtml(entry.contentHtml, entry.summary)

internal fun hasFullReadableBodyForAutoTrack(entry: InboxEntry, pdfPageCount: Int): Boolean =
    if (isPaperOrPdfEntry(entry)) {
        pdfPageCount > 0 || hasNonAbstractPaperHtml(entry)
    } else {
        readerBodyCharCount(entry) > 0
    }

private fun shouldAutoCompleteViewportFit(
    entry: InboxEntry,
    bodyLengthBucket: Int,
    pdfPageCount: Int,
    canScroll: Boolean,
    suppressAutoFinish: Boolean,
): Boolean =
    entry.isNew &&
        !suppressAutoFinish &&
        isReadableTextEntry(entry) &&
        bodyLengthBucket > 0 &&
        hasFullReadableBodyForAutoTrack(entry, pdfPageCount) &&
        !canScroll &&
        entry.readProgress < READER_AUTO_FINISH_SCROLL_THRESHOLD

private fun maybeCommitScrolledProgress(
    entry: InboxEntry,
    listState: LazyListState,
    pdfPageCount: Int,
    suppressAutoFinish: Boolean,
    onAction: (MainAction) -> Unit,
) {
    if (!isReadableTextEntry(entry) || !hasFullReadableBodyForAutoTrack(entry, pdfPageCount)) {
        return
    }
    val rawProgress = computeLazyListScrollFraction(listState) ?: return
    val effectiveProgress =
        if (suppressAutoFinish && rawProgress >= READER_AUTO_FINISH_SCROLL_THRESHOLD) {
            SUPPRESSED_MAX_PROGRESS
        } else {
            rawProgress
        }
    val crossedCompletion =
        effectiveProgress >= READER_AUTO_FINISH_SCROLL_THRESHOLD &&
            entry.readProgress < READER_AUTO_FINISH_SCROLL_THRESHOLD
    if (
        crossedCompletion || abs(effectiveProgress - entry.readProgress) >= READ_PROGRESS_MIN_DELTA
    ) {
        onAction(MainAction.UpdateReadProgress(entry.id, effectiveProgress))
    }
}

private const val READ_PROGRESS_MIN_DELTA = 0.05
private const val SUPPRESSED_MAX_PROGRESS = 0.95

private const val READER_RESTORE_MIN_PROGRESS = 0.02
private const val READER_RESTORE_MAX_PROGRESS = 0.95
