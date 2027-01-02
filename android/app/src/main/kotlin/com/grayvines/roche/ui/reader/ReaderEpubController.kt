package com.grayvines.roche.ui.reader

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import com.grayvines.roche.core.PrecomputedSpineWeights
import com.grayvines.roche.core.clampNonFinishEpubProgress
import com.grayvines.roche.core.findActiveTocIndex
import com.grayvines.roche.core.findLinearNeighbors
import com.grayvines.roche.core.isLastLinearSpineIndex
import com.grayvines.roche.core.isLocalEpubUrl
import com.grayvines.roche.media.CachedEpubCandidate
import com.grayvines.roche.media.DEFAULT_EPUB_SEARCH_MAX_MATCHES
import com.grayvines.roche.media.EpubDocumentSession
import com.grayvines.roche.media.EpubDocumentStore
import com.grayvines.roche.media.EpubOpenResult
import com.grayvines.roche.media.RenderedEpubChapter
import com.grayvines.roche.model.InboxEntry
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.roche_core.EpubLinkTarget
import uniffi.roche_core.EpubPackage
import uniffi.roche_core.EpubReadingPosition
import uniffi.roche_core.EpubSearchMatch
import uniffi.roche_core_ffi.epubParseInternalHref

val LocalEpubDocumentStore = staticCompositionLocalOf<EpubDocumentStore?> { null }

private data class PersistedEpubSnapshot(
    val spineIndex: Int,
    val chapterProgress: Double,
    val fragment: String?,
    val finished: Boolean,
)

private data class EpubPackageIndex(
    val linearFlags: List<Boolean> = emptyList(),
    val tocSpineIndices: List<Int?> = emptyList(),
    val tocFragments: List<String?> = emptyList(),
    val uniformWeights: PrecomputedSpineWeights = PrecomputedSpineWeights(emptyList()),
    val firstLinearSpineIndex: Int = 0,
) {
    companion object {
        fun from(pkg: EpubPackage): EpubPackageIndex =
            EpubPackageIndex(
                linearFlags = pkg.spine.map { it.linear },
                tocSpineIndices = pkg.toc.map { it.spineIndex?.toInt() },
                tocFragments = pkg.toc.map { it.fragment },
                uniformWeights =
                    PrecomputedSpineWeights(List(pkg.spine.size) { UNIFORM_SPINE_WEIGHT }),
                firstLinearSpineIndex =
                    pkg.spine.indexOfFirst { it.linear }.takeIf { it >= 0 } ?: 0,
            )
    }
}

private class ReaderEpubSearchState(private val scope: CoroutineScope) {
    private var searchJob: Job? = null
    private var lastCompletedQuery: String? = null

    var query: String by mutableStateOf("")
        private set

    var results: List<EpubSearchMatch> by mutableStateOf(emptyList())
        private set

    var isSearching: Boolean by mutableStateOf(false)
        private set

    var hasSearchedQuery: Boolean by mutableStateOf(false)
        private set

    fun updateQuery(session: EpubDocumentSession?, nextQuery: String) {
        query = nextQuery
        launchSearch(session, nextQuery, debounceMs = EPUB_SEARCH_DEBOUNCE_MS)
    }

    fun submitNow(session: EpubDocumentSession?) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            searchJob?.cancel()
            resetResults()
            return
        }
        val alreadyCompleted = trimmed == lastCompletedQuery && !isSearching && hasSearchedQuery
        if (!alreadyCompleted) {
            launchSearch(session, query, debounceMs = 0L)
        }
    }

    fun clear() {
        searchJob?.cancel()
        query = ""
        resetResults()
    }

    fun cancel() {
        searchJob?.cancel()
    }

    private fun launchSearch(
        session: EpubDocumentSession?,
        rawQuery: String,
        debounceMs: Long,
    ) {
        searchJob?.cancel()
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) {
            resetResults()
            return
        }
        if (session == null || session.isClosed) return
        isSearching = true
        searchJob = scope.launch {
            if (debounceMs > 0L) {
                delay(debounceMs)
            }
            val matches =
                withContext(Dispatchers.IO) {
                    session.searchText(trimmed, DEFAULT_EPUB_SEARCH_MAX_MATCHES)
                }
            if (query.trim() == trimmed && !session.isClosed) {
                results = matches
                isSearching = false
                hasSearchedQuery = true
                lastCompletedQuery = trimmed
            }
        }
    }

    private fun resetResults() {
        results = emptyList()
        isSearching = false
        hasSearchedQuery = false
        lastCompletedQuery = null
    }
}

private class ReaderEpubProgressTracker(
    private val entryId: String,
    private val scope: CoroutineScope,
    private var onUpdateEpubProgress: EpubProgressUpdater,
) {
    private var progressSaveJob: Job? = null
    private var lastPersistedState: PersistedEpubSnapshot? = null

    var hasAutoFinishedThisSession: Boolean by mutableStateOf(false)
        private set

    fun updateCallback(callback: EpubProgressUpdater) {
        onUpdateEpubProgress = callback
    }

    fun recordInitialSnapshot(
        spineIndex: Int,
        chapterProgress: Double,
        fragment: String?,
        finished: Boolean,
    ) {
        lastPersistedState =
            PersistedEpubSnapshot(
                spineIndex = spineIndex,
                chapterProgress = sanitizeEpubUnitProgress(chapterProgress),
                fragment = normalizeEpubFragmentOrNull(fragment),
                finished = finished,
            )
    }

    fun isDirty(spineIndex: Int, chapterProgress: Double, fragment: String?): Boolean {
        val last = lastPersistedState ?: return true
        val progressMoved =
            abs(chapterProgress - last.chapterProgress) >= EPUB_PROGRESS_SAVE_MIN_DELTA
        return last.spineIndex != spineIndex || progressMoved || last.fragment != fragment
    }

    fun persistImmediate(
        weights: PrecomputedSpineWeights,
        spineIndex: Int,
        chapterProgress: Double,
        fragment: String?,
        markFinished: Boolean,
    ) {
        progressSaveJob?.cancel()
        if (markFinished) {
            hasAutoFinishedThisSession = true
        }
        val cleanChapter = sanitizeEpubUnitProgress(chapterProgress)
        val cleanFragment = normalizeEpubFragmentOrNull(fragment)
        val rawWeighted = weights.computeWeightedProgress(spineIndex, cleanChapter)
        val overallProgress =
            if (markFinished) EPUB_MAX_UNIT_PROGRESS else clampNonFinishEpubProgress(rawWeighted)
        val position =
            EpubReadingPosition(
                spineIndex = spineIndex.toUInt(),
                chapterProgress = cleanChapter,
                fragment = cleanFragment,
                updatedHlc = null,
            )
        lastPersistedState =
            PersistedEpubSnapshot(spineIndex, cleanChapter, cleanFragment, markFinished)
        onUpdateEpubProgress(entryId, overallProgress, position, markFinished)
    }

    fun scheduleDebouncedSave(onPersist: () -> Unit) {
        progressSaveJob?.cancel()
        progressSaveJob = scope.launch {
            delay(EPUB_PROGRESS_SAVE_DEBOUNCE_MS)
            onPersist()
        }
    }

    fun cancel() {
        progressSaveJob?.cancel()
    }
}

private class ReaderEpubChapterEngine(private val scope: CoroutineScope) {
    private val chapterLoadGeneration = AtomicLong(0L)
    private val restoreRequestSeq = AtomicLong(0L)
    private var chapterLoadJob: Job? = null
    private var prefetchJob: Job? = null
    private var weightsJob: Job? = null

    var precomputedSpineWeights: PrecomputedSpineWeights? by mutableStateOf(null)
        private set

    var currentChapter: RenderedEpubChapter? by mutableStateOf(null)
        private set

    var currentChapterParsedState: ParsedArticleBlocksState by mutableStateOf(EMPTY_PARSED_BLOCKS)
        private set

    var isChapterLoading: Boolean by mutableStateOf(false)
        private set

    var chapterLoadError: Boolean by mutableStateOf(false)
        private set

    var pendingRestore: EpubPendingRestore? by mutableStateOf(null)
        private set

    fun loadChapter(
        session: EpubDocumentSession,
        linearFlags: List<Boolean>,
        spineIndex: Int,
        targetProgress: Double,
        targetFragment: String?,
        isInitialRestore: Boolean,
    ) {
        val generation = chapterLoadGeneration.incrementAndGet()
        chapterLoadJob?.cancel()
        prefetchJob?.cancel()
        isChapterLoading = true
        chapterLoadError = false
        chapterLoadJob = scope.launch {
            val rendered = withContext(Dispatchers.IO) { session.renderChapter(spineIndex) }
            if (chapterLoadGeneration.get() == generation && !session.isClosed) {
                if (rendered != null) {
                    currentChapter = rendered
                    currentChapterParsedState = rendered.document.toParsedArticleBlocksState()
                    isChapterLoading = false
                    chapterLoadError = false
                    scheduleRestore(
                        spineIndex = rendered.spineIndex,
                        targetProgress = targetProgress,
                        targetFragment = targetFragment,
                        isInitialRestore = isInitialRestore,
                        animate = false,
                    )
                    launchPrefetch(session, linearFlags, rendered.spineIndex, generation)
                } else {
                    isChapterLoading = false
                    chapterLoadError = true
                }
            }
        }
    }

    fun loadSpineWeights(session: EpubDocumentSession, isStillActive: () -> Boolean) {
        weightsJob?.cancel()
        weightsJob = scope.launch {
            val precomputed =
                withContext(Dispatchers.IO) {
                    session
                        .computeSpineWeights()
                        .takeIf { it.isNotEmpty() }
                        ?.let(::PrecomputedSpineWeights)
                }
            if (!session.isClosed && isStillActive() && precomputed != null) {
                precomputedSpineWeights = precomputed
            }
        }
    }

    fun scheduleRestore(
        spineIndex: Int,
        targetProgress: Double,
        targetFragment: String?,
        isInitialRestore: Boolean,
        animate: Boolean,
    ) {
        pendingRestore =
            EpubPendingRestore(
                requestId = restoreRequestSeq.incrementAndGet(),
                spineIndex = spineIndex,
                chapterProgress = targetProgress,
                fragment = targetFragment,
                isInitialRestore = isInitialRestore,
                animate = animate,
            )
    }

    fun consumePendingRestore(requestId: Long): Boolean {
        val matched = pendingRestore?.requestId == requestId
        if (matched) {
            pendingRestore = null
        }
        return matched
    }

    fun reset() {
        cancelAll()
        precomputedSpineWeights = null
        currentChapter = null
        currentChapterParsedState = EMPTY_PARSED_BLOCKS
        isChapterLoading = false
        chapterLoadError = false
        pendingRestore = null
    }

    fun cancelAll() {
        chapterLoadGeneration.incrementAndGet()
        chapterLoadJob?.cancel()
        prefetchJob?.cancel()
        weightsJob?.cancel()
    }

    private fun launchPrefetch(
        session: EpubDocumentSession,
        linearFlags: List<Boolean>,
        currentIndex: Int,
        generation: Long,
    ) {
        val nextIndex = findLinearNeighbors(linearFlags, currentIndex).second ?: return
        prefetchJob?.cancel()
        prefetchJob =
            scope.launch(Dispatchers.IO) {
                if (chapterLoadGeneration.get() == generation && !session.isClosed) {
                    session.renderChapter(nextIndex)
                }
            }
    }
}

internal class ReaderEpubController(
    private val entryId: String,
    private val initialEntryProgress: Double,
    private val initialEntryFinished: Boolean,
    private val scope: CoroutineScope,
    private val store: EpubDocumentStore? = null,
    onUpdateEpubProgress: EpubProgressUpdater,
    private var onCacheOffline: () -> Unit,
    private var onSaveInstancePosition: (String) -> Unit = {},
) {
    private val searchState = ReaderEpubSearchState(scope)
    private val progressTracker = ReaderEpubProgressTracker(entryId, scope, onUpdateEpubProgress)
    private val chapterEngine = ReaderEpubChapterEngine(scope)

    private var activeSession: EpubDocumentSession? = null
    private var retryJob: Job? = null
    private var lastSyncedUrl: String = ""
    private var hasTriggeredAutoDownload = false
    private var pkgIndex: EpubPackageIndex by mutableStateOf(EpubPackageIndex())

    var phase: EpubReaderPhase by mutableStateOf(EpubReaderPhase.Checking)
        private set

    var epubPackage: EpubPackage? by mutableStateOf(null)
        private set

    var currentSpineIndex: Int by mutableIntStateOf(0)
        private set

    var currentChapterProgress: Double by mutableDoubleStateOf(EPUB_MIN_UNIT_PROGRESS)
        private set

    var currentActiveFragment: String? by mutableStateOf(null)
        private set

    var hasRestoredInitialPosition: Boolean by mutableStateOf(false)
        private set

    var startedAtEndOfLastChapter: Boolean by mutableStateOf(false)
        private set

    var assetSource: LocalEpubAssetSource? by mutableStateOf(null)
        private set

    var jumpHistory: List<EpubJumpLocation> by mutableStateOf(emptyList())
        private set

    var reloadTick: Int by mutableIntStateOf(0)
        private set

    val currentChapter: RenderedEpubChapter?
        get() = chapterEngine.currentChapter

    val currentChapterParsedState: ParsedArticleBlocksState
        get() = chapterEngine.currentChapterParsedState

    val isChapterLoading: Boolean
        get() = chapterEngine.isChapterLoading

    val chapterLoadError: Boolean
        get() = chapterEngine.chapterLoadError

    val pendingRestore: EpubPendingRestore?
        get() = chapterEngine.pendingRestore

    val searchQuery: String
        get() = searchState.query

    val searchResults: List<EpubSearchMatch>
        get() = searchState.results

    val isSearching: Boolean
        get() = searchState.isSearching

    val hasSearchedQuery: Boolean
        get() = searchState.hasSearchedQuery

    val hasAutoFinishedThisSession: Boolean
        get() = progressTracker.hasAutoFinishedThisSession

    val spineCount: Int
        get() = epubPackage?.spine?.size ?: 0

    val isLastLinearChapter: Boolean
        get() =
            phase == EpubReaderPhase.Ready &&
                isLastLinearSpineIndex(pkgIndex.linearFlags, currentSpineIndex)

    val shouldShowBookHeader: Boolean
        get() =
            phase != EpubReaderPhase.Ready || currentSpineIndex == pkgIndex.firstLinearSpineIndex

    val canGoBack: Boolean
        get() = jumpHistory.isNotEmpty()

    val linearNeighbors: Pair<Int?, Int?>
        get() = findLinearNeighbors(pkgIndex.linearFlags, currentSpineIndex)

    private val isPackageReadyAndRestored: Boolean
        get() = phase == EpubReaderPhase.Ready && hasRestoredInitialPosition

    val isReadyForScrollTracking: Boolean
        get() =
            isPackageReadyAndRestored &&
                !isChapterLoading &&
                !chapterLoadError &&
                currentChapter?.spineIndex == currentSpineIndex &&
                pendingRestore == null

    val weightedOverallProgress: Double
        get() =
            if (spineCount == 0) {
                sanitizeEpubUnitProgress(initialEntryProgress)
            } else {
                effectiveWeights()
                    .computeWeightedProgress(
                        spineIndex = currentSpineIndex,
                        chapterProgress = currentChapterProgress,
                    )
            }

    val roundedProgressPercent: Int by derivedStateOf {
        computeRoundedEpubPercent(weightedOverallProgress)
    }

    val remainingMinutes: Int? by derivedStateOf {
        val precomputed = chapterEngine.precomputedSpineWeights
        if (precomputed == null || spineCount == 0) {
            null
        } else {
            precomputed.estimateRemainingMinutes(
                spineIndex = currentSpineIndex,
                chapterProgress = currentChapterProgress,
            )
        }
    }

    val activeTocIndex: Int? by derivedStateOf {
        findActiveTocIndex(
            tocSpineIndices = pkgIndex.tocSpineIndices,
            tocFragments = pkgIndex.tocFragments,
            spineIndex = currentSpineIndex,
            activeFragment = currentActiveFragment,
        )
    }

    val currentChapterTitle: String by derivedStateOf {
        resolveEpubChapterTitle(
            pkg = epubPackage,
            spineIndex = currentSpineIndex,
            renderedTitle = currentChapter?.takeIf { it.spineIndex == currentSpineIndex }?.title,
            activeTocLabel = activeTocIndex?.let { epubPackage?.toc?.getOrNull(it)?.label },
        )
    }

    internal fun updateCallbacks(
        onUpdateEpubProgress: EpubProgressUpdater,
        onCacheOffline: () -> Unit,
        onSaveInstancePosition: (String) -> Unit = this.onSaveInstancePosition,
    ) {
        progressTracker.updateCallback(onUpdateEpubProgress)
        this.onCacheOffline = onCacheOffline
        this.onSaveInstancePosition = onSaveInstancePosition
    }

    internal fun chapterTitleForSpine(spineIndex: Int): String =
        resolveEpubChapterTitle(
            epubPackage,
            spineIndex,
            renderedTitle = null,
            activeTocLabel = null,
        )

    internal suspend fun syncSession(
        store: EpubDocumentStore?,
        url: String,
        isDownloadingOffline: Boolean,
        savedPosition: EpubReadingPosition?,
    ) {
        lastSyncedUrl = url
        if (store == null) {
            replaceSession(null)
            phase = EpubReaderPhase.Unavailable(MSG_CACHE_UNAVAILABLE, canRetryDownload = false)
            return
        }
        val candidate = withContext(Dispatchers.IO) { store.findCachedEpub(entryId) }
        if (candidate != null) {
            openCandidateIfChanged(store, candidate, url, savedPosition)
        } else {
            handleMissingCachedEpub(store, url, isDownloadingOffline, savedPosition)
        }
    }

    internal fun retryDownload() {
        val currentPhase = phase
        if (currentPhase is EpubReaderPhase.Unavailable && !currentPhase.canRetryDownload) return
        val shouldEvict =
            currentPhase is EpubReaderPhase.Unavailable && !isLocalEpubUrl(lastSyncedUrl)
        retryJob?.cancel()
        chapterEngine.reset()
        replaceSession(null)
        phase = EpubReaderPhase.Downloading
        if (shouldEvict && store != null) {
            retryJob = scope.launch {
                withContext(Dispatchers.IO) { store.evictCachedEpub(entryId) }
                hasTriggeredAutoDownload = true
                onCacheOffline()
                delay(AUTO_DOWNLOAD_START_GRACE_MS)
                reloadTick++
            }
        } else {
            hasTriggeredAutoDownload = false
            reloadTick++
        }
    }

    internal fun retryCurrentChapter() {
        val session = activeSession?.takeIf { !it.isClosed } ?: return
        if (spineCount == 0) return
        chapterEngine.loadChapter(
            session = session,
            linearFlags = pkgIndex.linearFlags,
            spineIndex = currentSpineIndex,
            targetProgress = currentChapterProgress,
            targetFragment = currentActiveFragment,
            isInitialRestore = !hasRestoredInitialPosition,
        )
    }

    internal fun navigateToChapter(
        spineIndex: Int,
        targetProgress: Double = EPUB_MIN_UNIT_PROGRESS,
        targetFragment: String? = null,
        pushHistory: Boolean = false,
    ) {
        val session = activeSession?.takeIf { !it.isClosed } ?: return
        val inBounds = epubPackage?.spine?.let { spineIndex in it.indices } == true
        if (!inBounds) return
        if (pushHistory) {
            recordCurrentLocationInHistory()
        }
        val cleanProgress = sanitizeEpubUnitProgress(targetProgress)
        val cleanFragment = normalizeEpubFragmentOrNull(targetFragment)
        val staysOnLoadedChapter =
            spineIndex == currentSpineIndex &&
                !isChapterLoading &&
                currentChapter?.spineIndex == spineIndex &&
                !chapterLoadError
        if (staysOnLoadedChapter) {
            currentActiveFragment = cleanFragment
            notifyPositionSaved()
            chapterEngine.scheduleRestore(
                spineIndex = currentSpineIndex,
                targetProgress = cleanProgress,
                targetFragment = cleanFragment,
                isInitialRestore = false,
                animate = true,
            )
        } else {
            switchToChapter(session, spineIndex, cleanProgress, cleanFragment)
        }
    }

    internal fun goBack() {
        val previous = jumpHistory.lastOrNull() ?: return
        jumpHistory = jumpHistory.dropLast(1)
        navigateToChapter(previous.spineIndex, previous.chapterProgress, previous.fragment, false)
    }

    internal fun handleAnchorNavigation(anchorId: String) {
        val cleanId = anchorId.trim().removePrefix(EPUB_HASH_PREFIX)
        if (cleanId.isEmpty()) return
        when (val target = epubParseInternalHref("$EPUB_HASH_PREFIX$cleanId")) {
            is EpubLinkTarget.SameChapter -> {
                if (
                    resolveEpubAnchorBlockIndex(target.fragment, currentChapterParsedState) != null
                ) {
                    jumpToLocalFragment(target.fragment)
                }
            }
            is EpubLinkTarget.Spine -> {
                navigateToChapter(
                    spineIndex = target.spineIndex.toInt(),
                    targetProgress = EPUB_MIN_UNIT_PROGRESS,
                    targetFragment = target.fragment,
                    pushHistory = true,
                )
            }
            null -> {
                if (resolveEpubAnchorBlockIndex(cleanId, currentChapterParsedState) != null) {
                    jumpToLocalFragment(cleanId)
                }
            }
        }
    }

    internal fun updateSearchQuery(query: String) {
        searchState.updateQuery(activeSession, query)
    }

    internal fun submitSearchNow() {
        searchState.submitNow(activeSession)
    }

    internal fun clearSearch() {
        searchState.clear()
    }

    internal fun jumpToSearchMatch(match: EpubSearchMatch) {
        val targetSpine = match.spineIndex.toInt()
        val weight =
            chapterEngine.precomputedSpineWeights?.weightAt(targetSpine) ?: EPUB_MIN_UNIT_PROGRESS
        val estimated = estimateSearchMatchChapterProgress(match.charOffset.toInt(), weight)
        navigateToChapter(targetSpine, targetProgress = estimated, pushHistory = true)
    }

    internal fun markRestoreApplied(
        restore: EpubPendingRestore,
        settledProgress: Double,
        canScroll: Boolean = true,
    ) {
        if (!chapterEngine.consumePendingRestore(restore.requestId)) return
        val cleanSettled = sanitizeEpubUnitProgress(settledProgress)
        currentChapterProgress = cleanSettled
        val wasFirstRestore = !hasRestoredInitialPosition
        if (wasFirstRestore) {
            hasRestoredInitialPosition = true
        }
        if (restore.isInitialRestore && wasFirstRestore) {
            startedAtEndOfLastChapter =
                shouldSuppressInitialLastChapterAutoFinish(
                    isLastLinearChapter = isLastLinearChapter,
                    settledProgress = cleanSettled,
                    canScroll = canScroll,
                    initialEntryProgress = initialEntryProgress,
                )
            progressTracker.recordInitialSnapshot(
                spineIndex = currentSpineIndex,
                chapterProgress = cleanSettled,
                fragment = currentActiveFragment,
                finished = initialEntryFinished,
            )
        } else if (
            progressTracker.isDirty(currentSpineIndex, cleanSettled, currentActiveFragment)
        ) {
            progressTracker.scheduleDebouncedSave(::persistCurrentIfReady)
        }
        notifyPositionSaved()
    }

    internal fun onScrollObserved(
        chapterProgress: Double,
        activeFragment: String?,
        atBottom: Boolean,
        hasUserScrolled: Boolean,
        entryIsFinished: Boolean,
        suppressAutoFinish: Boolean,
    ) {
        if (!isReadyForScrollTracking) return
        val clampedProgress = sanitizeEpubUnitProgress(chapterProgress)
        currentChapterProgress = clampedProgress
        currentActiveFragment = activeFragment
        if (startedAtEndOfLastChapter && clampedProgress < EPUB_AUTO_FINISH_RESET_THRESHOLD) {
            startedAtEndOfLastChapter = false
        }
        notifyPositionSaved()
        val shouldFinish =
            shouldAutoFinishEpubChapter(
                linearFlags = pkgIndex.linearFlags,
                currentSpineIndex = currentSpineIndex,
                chapterProgress = clampedProgress,
                atBottom = atBottom,
                hasUserScrolled = hasUserScrolled,
                isAlreadyFinished = entryIsFinished,
                suppressAutoFinish = suppressAutoFinish || startedAtEndOfLastChapter,
                hasAutoFinishedThisSession = hasAutoFinishedThisSession,
            )
        val dirty =
            hasUserScrolled &&
                progressTracker.isDirty(currentSpineIndex, clampedProgress, currentActiveFragment)
        if (shouldFinish) {
            triggerAutoFinishAtCurrentChapter()
        } else if (dirty) {
            progressTracker.scheduleDebouncedSave(::persistCurrentIfReady)
        }
    }

    internal fun triggerAutoFinishAtCurrentChapter() {
        if (!isPackageReadyAndRestored) return
        currentChapterProgress = EPUB_MAX_UNIT_PROGRESS
        notifyPositionSaved()
        progressTracker.persistImmediate(
            weights = effectiveWeights(),
            spineIndex = currentSpineIndex,
            chapterProgress = EPUB_MAX_UNIT_PROGRESS,
            fragment = currentActiveFragment,
            markFinished = true,
        )
    }

    internal fun flushProgressIfDirty() {
        progressTracker.cancel()
        notifyPositionSaved()
        val dirty =
            progressTracker.isDirty(
                currentSpineIndex,
                currentChapterProgress,
                currentActiveFragment,
            )
        if (isPackageReadyAndRestored && dirty) {
            persistCurrentIfReady()
        }
    }

    internal fun close() {
        retryJob?.cancel()
        chapterEngine.cancelAll()
        progressTracker.cancel()
        searchState.cancel()
        replaceSession(null)
    }

    private fun effectiveWeights(): PrecomputedSpineWeights =
        chapterEngine.precomputedSpineWeights ?: pkgIndex.uniformWeights

    private fun notifyPositionSaved() {
        if (phase == EpubReaderPhase.Ready) {
            onSaveInstancePosition(
                encodeEpubInstancePosition(
                    spineIndex = currentSpineIndex,
                    chapterProgress = currentChapterProgress,
                    fragment = currentActiveFragment,
                )
            )
        }
    }

    private fun persistCurrentIfReady() {
        if (!isPackageReadyAndRestored) return
        progressTracker.persistImmediate(
            weights = effectiveWeights(),
            spineIndex = currentSpineIndex,
            chapterProgress = currentChapterProgress,
            fragment = currentActiveFragment,
            markFinished = false,
        )
    }

    private fun jumpToLocalFragment(fragment: String) {
        recordCurrentLocationInHistory()
        currentActiveFragment = fragment
        notifyPositionSaved()
        chapterEngine.scheduleRestore(
            spineIndex = currentSpineIndex,
            targetProgress = EPUB_MIN_UNIT_PROGRESS,
            targetFragment = fragment,
            isInitialRestore = false,
            animate = true,
        )
    }

    private fun switchToChapter(
        session: EpubDocumentSession,
        spineIndex: Int,
        cleanProgress: Double,
        cleanFragment: String?,
    ) {
        progressTracker.cancel()
        startedAtEndOfLastChapter = false
        currentSpineIndex = spineIndex
        currentChapterProgress = cleanProgress
        currentActiveFragment = cleanFragment
        notifyPositionSaved()
        if (hasRestoredInitialPosition) {
            progressTracker.persistImmediate(
                weights = effectiveWeights(),
                spineIndex = spineIndex,
                chapterProgress = cleanProgress,
                fragment = cleanFragment,
                markFinished = false,
            )
        }
        chapterEngine.loadChapter(
            session = session,
            linearFlags = pkgIndex.linearFlags,
            spineIndex = spineIndex,
            targetProgress = cleanProgress,
            targetFragment = cleanFragment,
            isInitialRestore = false,
        )
    }

    private suspend fun openCandidateIfChanged(
        store: EpubDocumentStore,
        candidate: CachedEpubCandidate,
        url: String,
        savedPosition: EpubReadingPosition?,
    ) {
        if (isMatchingLiveSession(activeSession, candidate)) return
        phase = EpubReaderPhase.Checking
        when (val result = openEpubResultCancellably(store, candidate, ::replaceSession)) {
            is EpubOpenResult.Opened -> loadOpenedPackage(result.session, url, savedPosition)
            EpubOpenResult.EncryptedDrm ->
                phase = EpubReaderPhase.Unavailable(MSG_DRM_PROTECTED, canRetryDownload = false)
            EpubOpenResult.InvalidArchive ->
                phase =
                    EpubReaderPhase.Unavailable(
                        MSG_UNABLE_TO_OPEN,
                        canRetryDownload = !isLocalEpubUrl(url),
                    )
        }
    }

    private suspend fun loadOpenedPackage(
        session: EpubDocumentSession,
        url: String,
        savedPosition: EpubReadingPosition?,
    ) {
        val pkg = withContext(Dispatchers.IO) { session.loadPackage() }
        if (session.isClosed) return
        if (pkg == null || pkg.spine.isEmpty()) {
            replaceSession(null)
            phase = EpubReaderPhase.Unavailable(MSG_UNABLE_TO_OPEN, !isLocalEpubUrl(url))
        } else {
            applyLoadedPackage(session, pkg, savedPosition)
        }
    }

    private fun applyLoadedPackage(
        session: EpubDocumentSession,
        pkg: EpubPackage,
        savedPosition: EpubReadingPosition?,
    ) {
        chapterEngine.reset()
        epubPackage = pkg
        pkgIndex = EpubPackageIndex.from(pkg)
        assetSource = LocalEpubAssetSource(session.canonicalPath, session.fingerprint)
        val initialSpine = resolveInitialEpubSpineIndex(pkg.spine, savedPosition)
        val initialProgress =
            sanitizeEpubUnitProgress(savedPosition?.chapterProgress ?: EPUB_MIN_UNIT_PROGRESS)
        val initialFragment = normalizeEpubFragmentOrNull(savedPosition?.fragment)
        currentSpineIndex = initialSpine
        currentChapterProgress = initialProgress
        currentActiveFragment = initialFragment
        hasRestoredInitialPosition = false
        startedAtEndOfLastChapter = false
        phase = EpubReaderPhase.Ready
        notifyPositionSaved()
        chapterEngine.loadChapter(
            session = session,
            linearFlags = pkgIndex.linearFlags,
            spineIndex = initialSpine,
            targetProgress = initialProgress,
            targetFragment = initialFragment,
            isInitialRestore = true,
        )
        chapterEngine.loadSpineWeights(session) { activeSession === session }
    }

    private suspend fun handleMissingCachedEpub(
        store: EpubDocumentStore,
        url: String,
        isDownloadingOffline: Boolean,
        savedPosition: EpubReadingPosition?,
    ) {
        replaceSession(null)
        when {
            isLocalEpubUrl(url) ->
                phase = EpubReaderPhase.Unavailable(MSG_LOCAL_MISSING, canRetryDownload = false)
            isDownloadingOffline -> phase = EpubReaderPhase.Downloading
            !hasTriggeredAutoDownload -> triggerInitialDownloadWithGrace(store, url, savedPosition)
            else -> phase = EpubReaderPhase.DownloadRequired
        }
    }

    private suspend fun triggerInitialDownloadWithGrace(
        store: EpubDocumentStore,
        url: String,
        savedPosition: EpubReadingPosition?,
    ) {
        hasTriggeredAutoDownload = true
        phase = EpubReaderPhase.Downloading
        onCacheOffline()
        delay(AUTO_DOWNLOAD_START_GRACE_MS)
        val rechecked = withContext(Dispatchers.IO) { store.findCachedEpub(entryId) }
        if (rechecked != null) {
            openCandidateIfChanged(store, rechecked, url, savedPosition)
        } else {
            phase = EpubReaderPhase.DownloadRequired
        }
    }

    private fun recordCurrentLocationInHistory() {
        jumpHistory =
            pushEpubJumpHistory(
                history = jumpHistory,
                location =
                    EpubJumpLocation(
                        spineIndex = currentSpineIndex,
                        chapterProgress = currentChapterProgress,
                        fragment = currentActiveFragment,
                    ),
            )
    }

    private fun replaceSession(next: EpubDocumentSession?) {
        val previous = activeSession
        activeSession = next
        if (next == null) {
            assetSource = null
        }
        if (previous !== next) {
            previous?.close()
        }
    }
}

internal suspend fun openEpubResultCancellably(
    store: EpubDocumentStore,
    candidate: CachedEpubCandidate,
    publishSession: (EpubDocumentSession?) -> Unit,
): EpubOpenResult {
    val openedRef = AtomicReference<EpubDocumentSession?>(null)
    try {
        val result =
            withContext(Dispatchers.IO) {
                val openResult = store.openSessionResult(candidate)
                when {
                    openResult !is EpubOpenResult.Opened -> {
                        openResult
                    }
                    !isActive -> {
                        openResult.session.close()
                        EpubOpenResult.InvalidArchive
                    }
                    else -> {
                        openedRef.set(openResult.session)
                        openResult
                    }
                }
            }
        openedRef.set(null)
        publishSession((result as? EpubOpenResult.Opened)?.session)
        return result
    } catch (ce: CancellationException) {
        openedRef.getAndSet(null)?.close()
        throw ce
    }
}

private class EpubSavedInstanceHolder(var encoded: String? = null)

private val EPUB_SAVED_INSTANCE_SAVER: Saver<EpubSavedInstanceHolder, String> =
    Saver(
        save = { holder -> holder.encoded },
        restore = { restored -> EpubSavedInstanceHolder(restored) },
    )

internal fun isMatchingLiveSession(
    session: EpubDocumentSession?,
    candidate: CachedEpubCandidate,
): Boolean {
    if (session == null || session.isClosed) return false
    return session.canonicalPath == candidate.canonicalPath &&
        session.fingerprint == candidate.fingerprint
}

@Composable
internal fun rememberReaderEpubController(
    entry: InboxEntry,
    savedPosition: EpubReadingPosition?,
    isDownloadingOffline: Boolean,
    onCacheOffline: () -> Unit,
    onUpdateEpubProgress: EpubProgressUpdater,
): ReaderEpubController {
    val injectedStore = LocalEpubDocumentStore.current
    val fallbackCacheDir = LocalOfflineCacheDir.current
    val store =
        remember(injectedStore, fallbackCacheDir) {
            injectedStore ?: fallbackCacheDir?.let { EpubDocumentStore(it) }
        }
    val instanceStateHolder =
        rememberSaveable(entry.id, saver = EPUB_SAVED_INSTANCE_SAVER) {
            EpubSavedInstanceHolder()
        }
    val scope = rememberCoroutineScope()
    val controller =
        remember(store, entry.id) {
            ReaderEpubController(
                entryId = entry.id,
                initialEntryProgress = entry.readProgress,
                initialEntryFinished = entry.isFinished,
                scope = scope,
                store = store,
                onUpdateEpubProgress = onUpdateEpubProgress,
                onCacheOffline = onCacheOffline,
                onSaveInstancePosition = { encoded -> instanceStateHolder.encoded = encoded },
            )
        }
    SideEffect {
        controller.updateCallbacks(
            onUpdateEpubProgress = onUpdateEpubProgress,
            onCacheOffline = onCacheOffline,
            onSaveInstancePosition = { encoded -> instanceStateHolder.encoded = encoded },
        )
    }
    val latestSavedPosition by rememberUpdatedState(savedPosition)

    LaunchedEffect(
        store,
        entry.id,
        entry.isCachedOffline,
        entry.url,
        isDownloadingOffline,
        controller.reloadTick,
    ) {
        val effectiveSaved =
            decodeEpubInstancePosition(instanceStateHolder.encoded) ?: latestSavedPosition
        controller.syncSession(
            store = store,
            url = entry.url,
            isDownloadingOffline = isDownloadingOffline,
            savedPosition = effectiveSaved,
        )
    }

    DisposableEffect(store, entry.id) {
        onDispose {
            controller.flushProgressIfDirty()
            controller.close()
        }
    }
    return controller
}

private val EMPTY_PARSED_BLOCKS = ParsedArticleBlocksState(blocks = emptyList(), isParsing = false)

private const val UNIFORM_SPINE_WEIGHT = 1.0
private const val EPUB_PROGRESS_SAVE_MIN_DELTA = 0.02
private const val EPUB_PROGRESS_SAVE_DEBOUNCE_MS = 600L
private const val EPUB_SEARCH_DEBOUNCE_MS = 250L
private const val AUTO_DOWNLOAD_START_GRACE_MS = 400L
private const val MSG_CACHE_UNAVAILABLE = "Offline storage is unavailable for reading this EPUB."
private const val MSG_LOCAL_MISSING = "This local EPUB file is no longer available on this device."
private const val MSG_DRM_PROTECTED = "This EPUB is DRM-protected and cannot be opened in Roche."
private const val MSG_UNABLE_TO_OPEN = "Unable to open this EPUB. The cached file may be corrupted."
