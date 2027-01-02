package com.grayvines.roche.ui.reader

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import com.grayvines.roche.core.isLastLinearSpineIndex
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.reader.ParsedArticleDocument
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import uniffi.roche_core.EpubPackage
import uniffi.roche_core.EpubReadingPosition
import uniffi.roche_core.EpubSpineItem

internal sealed interface EpubReaderPhase {
    data object Checking : EpubReaderPhase

    data object Downloading : EpubReaderPhase

    data object DownloadRequired : EpubReaderPhase

    data class Unavailable(
        val message: String,
        val canRetryDownload: Boolean,
    ) : EpubReaderPhase

    data object Ready : EpubReaderPhase
}

internal data class EpubJumpLocation(
    val spineIndex: Int,
    val chapterProgress: Double,
    val fragment: String?,
)

internal data class EpubPendingRestore(
    val requestId: Long,
    val spineIndex: Int,
    val chapterProgress: Double,
    val fragment: String?,
    val isInitialRestore: Boolean,
    val animate: Boolean = false,
)

internal sealed interface EpubScrollRestoreTarget {
    data object Top : EpubScrollRestoreTarget

    data class Fraction(val chapterProgress: Double) : EpubScrollRestoreTarget

    data class Fragment(val fragment: String) : EpubScrollRestoreTarget
}

internal typealias EpubProgressUpdater =
    (
        entryId: String,
        overallProgress: Double,
        position: EpubReadingPosition,
        markFinished: Boolean,
    ) -> Unit

private data class EpubScrollSnapshot(
    val isScrollInProgress: Boolean,
    val firstVisibleItemIndex: Int,
    val firstVisibleItemScrollOffset: Int,
    val canScrollForward: Boolean,
    val canScrollBackward: Boolean,
    val totalItemsCount: Int,
)

@Composable
internal fun ReaderEpubScrollSyncEffect(
    entry: InboxEntry,
    controller: ReaderEpubController,
    listState: LazyListState,
    sectionBlockOffset: Int,
    suppressAutoFinish: Boolean,
) {
    ReaderEpubPendingRestoreEffect(
        controller = controller,
        listState = listState,
        sectionBlockOffset = sectionBlockOffset,
    )
    ReaderEpubScrollObservationEffect(
        entry = entry,
        controller = controller,
        listState = listState,
        sectionBlockOffset = sectionBlockOffset,
        suppressAutoFinish = suppressAutoFinish,
    )
    ReaderEpubShortLastChapterDwellEffect(
        entry = entry,
        controller = controller,
        listState = listState,
        suppressAutoFinish = suppressAutoFinish,
    )
}

@Composable
private fun ReaderEpubPendingRestoreEffect(
    controller: ReaderEpubController,
    listState: LazyListState,
    sectionBlockOffset: Int,
) {
    val latestBlockOffset by rememberUpdatedState(sectionBlockOffset)
    LaunchedEffect(
        controller,
        controller.pendingRestore,
        controller.currentChapter,
        controller.isChapterLoading,
    ) {
        val restore = controller.pendingRestore
        val chapter = controller.currentChapter
        val readyToRestore =
            restore != null &&
                chapter != null &&
                !controller.isChapterLoading &&
                chapter.spineIndex == restore.spineIndex
        if (readyToRestore) {
            executeEpubPendingRestore(controller, restore, listState, latestBlockOffset)
        }
    }
}

private suspend fun executeEpubPendingRestore(
    controller: ReaderEpubController,
    restore: EpubPendingRestore,
    listState: LazyListState,
    sectionBlockOffset: Int,
) {
    try {
        applyEpubPendingScrollRestore(
            restore = restore,
            parsedState = controller.currentChapterParsedState,
            sectionBlockOffset = sectionBlockOffset,
            listState = listState,
        )
    } finally {
        if (currentCoroutineContext().isActive) {
            val canScroll = listState.canScrollForward || listState.canScrollBackward
            val settled =
                computeLazyListScrollFraction(listState)
                    ?: sanitizeEpubUnitProgress(restore.chapterProgress)
            controller.markRestoreApplied(
                restore = restore,
                settledProgress = settled,
                canScroll = canScroll,
            )
        }
    }
}

@Composable
private fun ReaderEpubScrollObservationEffect(
    entry: InboxEntry,
    controller: ReaderEpubController,
    listState: LazyListState,
    sectionBlockOffset: Int,
    suppressAutoFinish: Boolean,
) {
    val latestEntry by rememberUpdatedState(entry)
    val latestSuppressAutoFinish by rememberUpdatedState(suppressAutoFinish)
    val latestBlockOffset by rememberUpdatedState(sectionBlockOffset)

    LaunchedEffect(entry.id, controller.currentSpineIndex, controller.hasRestoredInitialPosition) {
        if (controller.hasRestoredInitialPosition) {
            var hasUserScrolled = false
            snapshotFlow { captureEpubScrollSnapshot(listState) }
                .distinctUntilChanged()
                .collect { snap ->
                    val ready = controller.isReadyForScrollTracking && snap.totalItemsCount > 0
                    if (ready) {
                        val canScroll = snap.canScrollForward || snap.canScrollBackward
                        if (snap.isScrollInProgress && canScroll) {
                            hasUserScrolled = true
                        }
                        reportEpubScrollSnapshot(
                            controller = controller,
                            listState = listState,
                            snap = snap,
                            blockOffset = latestBlockOffset,
                            canScroll = canScroll,
                            hasUserScrolled = hasUserScrolled,
                            entryIsFinished = latestEntry.isFinished,
                            suppressAutoFinish = latestSuppressAutoFinish,
                        )
                    }
                }
        }
    }
}

private fun captureEpubScrollSnapshot(listState: LazyListState): EpubScrollSnapshot =
    EpubScrollSnapshot(
        isScrollInProgress = listState.isScrollInProgress,
        firstVisibleItemIndex = listState.firstVisibleItemIndex,
        firstVisibleItemScrollOffset = listState.firstVisibleItemScrollOffset,
        canScrollForward = listState.canScrollForward,
        canScrollBackward = listState.canScrollBackward,
        totalItemsCount = listState.layoutInfo.totalItemsCount,
    )

private fun reportEpubScrollSnapshot(
    controller: ReaderEpubController,
    listState: LazyListState,
    snap: EpubScrollSnapshot,
    blockOffset: Int,
    canScroll: Boolean,
    hasUserScrolled: Boolean,
    entryIsFinished: Boolean,
    suppressAutoFinish: Boolean,
) {
    val fraction = computeLazyListScrollFraction(listState) ?: controller.currentChapterProgress
    val visibleBlockIdx = (snap.firstVisibleItemIndex - blockOffset).coerceAtLeast(0)
    val activeFrag =
        resolveActiveEpubFragment(
            anchorBlockIndices = controller.currentChapterParsedState.anchorBlockIndices,
            firstVisibleBlockIndex = visibleBlockIdx,
        )
    controller.onScrollObserved(
        chapterProgress = fraction,
        activeFragment = activeFrag,
        atBottom = canScroll && !snap.canScrollForward,
        hasUserScrolled = hasUserScrolled,
        entryIsFinished = entryIsFinished,
        suppressAutoFinish = suppressAutoFinish,
    )
}

@Composable
private fun ReaderEpubShortLastChapterDwellEffect(
    entry: InboxEntry,
    controller: ReaderEpubController,
    listState: LazyListState,
    suppressAutoFinish: Boolean,
) {
    val canScroll by
        remember(listState) {
            derivedStateOf { listState.canScrollForward || listState.canScrollBackward }
        }
    LaunchedEffect(
        entry.id,
        entry.isFinished,
        controller.phase,
        controller.currentSpineIndex,
        controller.currentChapter?.spineIndex,
        controller.hasRestoredInitialPosition,
        controller.isChapterLoading,
        controller.chapterLoadError,
        controller.pendingRestore,
        controller.startedAtEndOfLastChapter,
        canScroll,
        suppressAutoFinish,
    ) {
        val readyOnShortLast =
            controller.isReadyForScrollTracking && !canScroll && controller.isLastLinearChapter
        val canFinish =
            !entry.isFinished &&
                !suppressAutoFinish &&
                !controller.startedAtEndOfLastChapter &&
                !controller.hasAutoFinishedThisSession
        if (readyOnShortLast && canFinish && awaitReaderViewportDwell(listState)) {
            controller.triggerAutoFinishAtCurrentChapter()
        }
    }
}

private suspend fun applyEpubPendingScrollRestore(
    restore: EpubPendingRestore,
    parsedState: ParsedArticleBlocksState,
    sectionBlockOffset: Int,
    listState: LazyListState,
) {
    withFrameNanos {}
    val targetIndex =
        when (
            val target = resolveEpubScrollRestoreTarget(restore.chapterProgress, restore.fragment)
        ) {
            EpubScrollRestoreTarget.Top -> 0
            is EpubScrollRestoreTarget.Fraction ->
                computeEpubRestoreItemIndex(
                    chapterProgress = target.chapterProgress,
                    blockCount = parsedState.blocks.size,
                    sectionBlockOffset = sectionBlockOffset,
                )
            is EpubScrollRestoreTarget.Fragment ->
                resolveEpubAnchorBlockIndex(target.fragment, parsedState)?.let { blockIdx ->
                    sectionBlockOffset + blockIdx
                } ?: 0
        }
    if (restore.animate) {
        listState.animateScrollToItem(targetIndex)
    } else {
        listState.scrollToItem(targetIndex)
    }
    withFrameNanos {}
}

internal fun ParsedArticleDocument.toParsedArticleBlocksState(): ParsedArticleBlocksState =
    ParsedArticleBlocksState(
        blocks = blocks,
        isParsing = false,
        outlineHeadings = outlineHeadings,
        orderedHeadingBlockIndices = orderedHeadingBlockIndices,
        anchorBlockIndices = anchorBlockIndices,
    )

internal fun resolveInitialEpubSpineIndex(
    spine: List<EpubSpineItem>,
    savedPosition: EpubReadingPosition?,
): Int =
    when {
        spine.isEmpty() -> 0
        savedPosition != null ->
            savedPosition.spineIndex.toLong().coerceIn(0L, spine.lastIndex.toLong()).toInt()
        else -> spine.indexOfFirst { it.linear }.takeIf { it >= 0 } ?: 0
    }

internal fun resolveEpubScrollRestoreTarget(
    chapterProgress: Double,
    fragment: String?,
): EpubScrollRestoreTarget {
    val cleanProgress = sanitizeEpubUnitProgress(chapterProgress)
    val cleanFragment = normalizeEpubFragmentOrNull(fragment)
    return when {
        cleanProgress > INITIAL_PROGRESS_RESTORE_THRESHOLD ->
            EpubScrollRestoreTarget.Fraction(cleanProgress)
        cleanFragment != null -> EpubScrollRestoreTarget.Fragment(cleanFragment)
        else -> EpubScrollRestoreTarget.Top
    }
}

internal fun computeEpubRestoreItemIndex(
    chapterProgress: Double,
    blockCount: Int,
    sectionBlockOffset: Int,
): Int {
    if (blockCount <= 0) return 0
    val cleanProgress = sanitizeEpubUnitProgress(chapterProgress)
    val targetBlock = (cleanProgress * (blockCount - 1)).roundToInt().coerceIn(0, blockCount - 1)
    return (sectionBlockOffset + targetBlock).coerceAtLeast(0)
}

internal fun resolveEpubAnchorBlockIndex(
    fragment: String,
    parsedState: ParsedArticleBlocksState,
): Int? {
    val clean = normalizeEpubFragmentOrNull(fragment) ?: return null
    val stripped = clean.removePrefix(PROSE_FRAGMENT_PREFIX)
    return parsedState.anchorBlockIndices[clean]
        ?: parsedState.anchorBlockIndices["$PROSE_FRAGMENT_PREFIX$stripped"]
        ?: parsedState.anchorBlockIndices[stripped]
}

internal fun resolveActiveEpubFragment(
    anchorBlockIndices: Map<String, Int>,
    firstVisibleBlockIndex: Int,
): String? {
    if (anchorBlockIndices.isEmpty()) return null
    var bestFragment: String? = null
    var bestBlockIndex = -1
    for ((fragment, blockIdx) in anchorBlockIndices) {
        if (fragment.isNotBlank() && blockIdx in bestBlockIndex + 1..firstVisibleBlockIndex) {
            bestBlockIndex = blockIdx
            bestFragment = fragment
        }
    }
    return bestFragment
}

internal fun resolveEpubChapterTitle(
    pkg: EpubPackage?,
    spineIndex: Int,
    renderedTitle: String?,
    activeTocLabel: String?,
): String {
    val cleanActive = activeTocLabel?.trim()?.takeIf { it.isNotEmpty() }
    val cleanRendered = renderedTitle?.trim()?.takeIf { it.isNotEmpty() }
    val tocTitle = findTocRootTitleForSpine(pkg, spineIndex)
    return cleanActive ?: cleanRendered ?: tocTitle ?: "$CHAPTER_FALLBACK_PREFIX ${spineIndex + 1}"
}

private fun findTocRootTitleForSpine(pkg: EpubPackage?, spineIndex: Int): String? {
    val toc = pkg?.toc ?: return null
    val target = spineIndex.toUInt()
    val root = toc.firstOrNull { entry ->
        entry.spineIndex == target && entry.fragment.isNullOrBlank() && entry.label.isNotBlank()
    }
    val any = toc.firstOrNull { entry -> entry.spineIndex == target && entry.label.isNotBlank() }
    return (root ?: any)?.label?.trim()?.takeIf { it.isNotEmpty() }
}

internal fun estimateSearchMatchChapterProgress(charOffset: Int, chapterWeight: Double): Double =
    if (charOffset <= 0 || !chapterWeight.isFinite() || chapterWeight <= EPUB_MIN_UNIT_PROGRESS) {
        EPUB_MIN_UNIT_PROGRESS
    } else {
        (charOffset.toDouble() / chapterWeight).coerceIn(
            EPUB_MIN_UNIT_PROGRESS,
            MAX_SEARCH_ESTIMATED_PROGRESS,
        )
    }

internal fun shouldAutoFinishEpubChapter(
    linearFlags: List<Boolean>,
    currentSpineIndex: Int,
    chapterProgress: Double,
    atBottom: Boolean,
    hasUserScrolled: Boolean,
    isAlreadyFinished: Boolean,
    suppressAutoFinish: Boolean,
    hasAutoFinishedThisSession: Boolean,
): Boolean {
    val reachedEnd = chapterProgress >= READER_AUTO_FINISH_SCROLL_THRESHOLD || atBottom
    val canFinish = !isAlreadyFinished && !suppressAutoFinish && !hasAutoFinishedThisSession
    val atLastLinear = isLastLinearSpineIndex(linearFlags, currentSpineIndex)
    val eligible = canFinish && hasUserScrolled
    return eligible && reachedEnd && atLastLinear
}

internal fun pushEpubJumpHistory(
    history: List<EpubJumpLocation>,
    location: EpubJumpLocation,
    maxSize: Int = MAX_EPUB_JUMP_HISTORY,
): List<EpubJumpLocation> {
    if (maxSize <= 0) return emptyList()
    val last = history.lastOrNull()
    val sameLocation = last != null && isSameJumpLocation(last, location)
    return if (sameLocation) {
        history
    } else {
        val trimmed =
            if (history.size >= maxSize) history.drop(history.size - maxSize + 1) else history
        trimmed + location
    }
}

private fun isSameJumpLocation(first: EpubJumpLocation, second: EpubJumpLocation): Boolean {
    val closeProgress = abs(first.chapterProgress - second.chapterProgress) < JUMP_HISTORY_EPSILON
    return first.spineIndex == second.spineIndex &&
        closeProgress &&
        first.fragment == second.fragment
}

internal fun computeRoundedEpubPercent(progress: Double): Int =
    (sanitizeEpubUnitProgress(progress) * EPUB_PERCENT_SCALE)
        .roundToInt()
        .coerceIn(0, EPUB_MAX_PERCENT)

internal fun sanitizeEpubUnitProgress(value: Double): Double =
    if (value.isFinite()) {
        value.coerceIn(EPUB_MIN_UNIT_PROGRESS, EPUB_MAX_UNIT_PROGRESS)
    } else {
        EPUB_MIN_UNIT_PROGRESS
    }

internal fun normalizeEpubFragmentOrNull(raw: String?): String? =
    raw?.trim()?.removePrefix(EPUB_HASH_PREFIX)?.takeIf { it.isNotEmpty() }

internal fun shouldSuppressInitialLastChapterAutoFinish(
    isLastLinearChapter: Boolean,
    settledProgress: Double,
    canScroll: Boolean,
    initialEntryProgress: Double,
): Boolean {
    if (!isLastLinearChapter) return false
    val atScrollEnd = settledProgress >= READER_AUTO_FINISH_SCROLL_THRESHOLD
    val shortChapterReopenedReset =
        !canScroll &&
            sanitizeEpubUnitProgress(initialEntryProgress) < EPUB_INITIAL_RESET_PROGRESS_THRESHOLD
    return atScrollEnd || shortChapterReopenedReset
}

internal fun encodeEpubInstancePosition(
    spineIndex: Int,
    chapterProgress: Double,
    fragment: String?,
): String {
    val cleanSpine = spineIndex.coerceAtLeast(0)
    val cleanProgress = sanitizeEpubUnitProgress(chapterProgress)
    val cleanFragment = normalizeEpubFragmentOrNull(fragment).orEmpty()
    return "$cleanSpine$EPUB_INSTANCE_POS_SEPARATOR$cleanProgress$EPUB_INSTANCE_POS_SEPARATOR$cleanFragment"
}

internal fun decodeEpubInstancePosition(raw: String?): EpubReadingPosition? {
    if (raw.isNullOrBlank()) return null
    val firstSep = raw.indexOf(EPUB_INSTANCE_POS_SEPARATOR)
    val secondSep =
        if (firstSep > 0) {
            raw.indexOf(EPUB_INSTANCE_POS_SEPARATOR, startIndex = firstSep + 1)
        } else {
            -1
        }
    val spine =
        if (secondSep > firstSep + 1) {
            raw.substring(0, firstSep).toIntOrNull()?.takeIf { it >= 0 }
        } else {
            null
        }
    val progress = spine?.let { raw.substring(firstSep + 1, secondSep).toDoubleOrNull() }
    return if (spine != null && progress != null) {
        EpubReadingPosition(
            spineIndex = spine.toUInt(),
            chapterProgress = sanitizeEpubUnitProgress(progress),
            fragment = normalizeEpubFragmentOrNull(raw.substring(secondSep + 1)),
            updatedHlc = null,
        )
    } else {
        null
    }
}

internal const val EPUB_MIN_UNIT_PROGRESS = 0.0
internal const val EPUB_MAX_UNIT_PROGRESS = 1.0
internal const val EPUB_HASH_PREFIX = "#"
internal const val EPUB_AUTO_FINISH_RESET_THRESHOLD = 0.90

private const val EPUB_PERCENT_SCALE = 100.0
private const val EPUB_MAX_PERCENT = 100
private const val EPUB_INITIAL_RESET_PROGRESS_THRESHOLD = 0.02
private const val EPUB_INSTANCE_POS_SEPARATOR = '|'
private const val INITIAL_PROGRESS_RESTORE_THRESHOLD = 0.01
private const val MAX_EPUB_JUMP_HISTORY = 20
private const val JUMP_HISTORY_EPSILON = 0.01
private const val MAX_SEARCH_ESTIMATED_PROGRESS = 0.95
private const val PROSE_FRAGMENT_PREFIX = "prose-"
private const val CHAPTER_FALLBACK_PREFIX = "Chapter"
