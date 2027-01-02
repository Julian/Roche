package com.grayvines.roche.core

import kotlin.math.ceil
import uniffi.roche_core.EpubReadingPosition
import uniffi.roche_core_ffi.metadataClampEpubPositionHlc
import uniffi.roche_core_ffi.metadataExtractEpubPosition
import uniffi.roche_core_ffi.metadataWriteEpubPosition

internal const val METADATA_KEY_EPUB_POSITION = "epub_position"
internal const val MAX_NON_FINISH_EPUB_PROGRESS = 0.9799

private const val EMPTY_JSON_OBJECT = "{}"
private const val UNICODE_ESCAPE_PREFIX = "\\u"
private const val HASH_PREFIX = "#"
private const val PROSE_FRAGMENT_PREFIX = "prose-"
private const val MIN_PROGRESS = 0.0
private const val MAX_PROGRESS = 1.0
private const val EPUB_CHARS_PER_MINUTE = 1150.0
private const val MIN_ESTIMATE_CHARS = 200.0

internal fun mayContainEpubPositionKey(metadataJson: String?): Boolean {
    if (metadataJson.isNullOrBlank() || metadataJson == EMPTY_JSON_OBJECT) return false
    return metadataJson.contains(METADATA_KEY_EPUB_POSITION) ||
        metadataJson.contains(UNICODE_ESCAPE_PREFIX)
}

internal fun extractEpubPosition(metadataJson: String?): EpubReadingPosition? {
    if (!mayContainEpubPositionKey(metadataJson)) return null
    return metadataExtractEpubPosition(metadataJson.orEmpty())
}

internal fun writeEpubPositionIntoMetadata(
    metadataJson: String?,
    position: EpubReadingPosition,
    hlc: String,
): String? = metadataWriteEpubPosition(metadataJson, position, hlc)

internal fun clampEntryEpubPositionHlc(
    metadataJson: String?,
    fallbackHlc: String,
    nowMs: Long,
    peerId: String,
): String? = metadataClampEpubPositionHlc(metadataJson, fallbackHlc, nowMs, peerId)

internal fun clampNonFinishEpubProgress(progress: Double): Double =
    if (progress.isFinite()) {
        progress.coerceIn(MIN_PROGRESS, MAX_NON_FINISH_EPUB_PROGRESS)
    } else {
        MIN_PROGRESS
    }

internal class PrecomputedSpineWeights(rawWeights: List<Double>) {
    val size: Int = rawWeights.size
    private val sanitized: DoubleArray = DoubleArray(rawWeights.size)
    private val prefixBefore: DoubleArray = DoubleArray(rawWeights.size)
    private val suffixAfter: DoubleArray = DoubleArray(rawWeights.size)
    val totalWeight: Double

    init {
        var runningPrefix = MIN_PROGRESS
        for (i in rawWeights.indices) {
            val raw = rawWeights[i]
            val clean = if (raw.isFinite() && raw > MIN_PROGRESS) raw else MIN_PROGRESS
            sanitized[i] = clean
            prefixBefore[i] = runningPrefix
            runningPrefix += clean
        }
        totalWeight = runningPrefix
        var runningSuffix = MIN_PROGRESS
        for (i in rawWeights.lastIndex downTo 0) {
            suffixAfter[i] = runningSuffix
            runningSuffix += sanitized[i]
        }
    }

    fun weightAt(spineIndex: Int): Double =
        if (spineIndex in sanitized.indices) sanitized[spineIndex] else MIN_PROGRESS

    fun computeWeightedProgress(spineIndex: Int, chapterProgress: Double): Double {
        if (size == 0) return MIN_PROGRESS
        val clampedIndex = spineIndex.coerceIn(0, size - 1)
        val clampedChapter = clampUnitProgress(chapterProgress)
        return if (totalWeight <= MIN_PROGRESS) {
            ((clampedIndex.toDouble() + clampedChapter) / size.toDouble()).coerceIn(
                MIN_PROGRESS,
                MAX_PROGRESS,
            )
        } else {
            val covered = prefixBefore[clampedIndex] + sanitized[clampedIndex] * clampedChapter
            (covered / totalWeight).coerceIn(MIN_PROGRESS, MAX_PROGRESS)
        }
    }

    fun estimateRemainingMinutes(spineIndex: Int, chapterProgress: Double): Int? {
        if (size == 0 || totalWeight < MIN_ESTIMATE_CHARS) return null
        val clampedIndex = spineIndex.coerceIn(0, size - 1)
        val clampedChapter = clampUnitProgress(chapterProgress)
        val remainingChars =
            sanitized[clampedIndex] * (MAX_PROGRESS - clampedChapter) + suffixAfter[clampedIndex]
        return if (remainingChars <= MIN_PROGRESS) {
            0
        } else {
            ceil(remainingChars / EPUB_CHARS_PER_MINUTE).toInt().coerceAtLeast(1)
        }
    }
}

internal fun computeWeightedEpubProgress(
    spineWeights: List<Double>,
    spineIndex: Int,
    chapterProgress: Double,
): Double {
    if (spineWeights.isEmpty()) return MIN_PROGRESS
    val clampedIndex = spineIndex.coerceIn(0, spineWeights.lastIndex)
    val clampedChapter = clampUnitProgress(chapterProgress)
    val sanitizedWeights = sanitizeSpineWeights(spineWeights)
    val totalWeight = sanitizedWeights.sum()
    return if (totalWeight <= MIN_PROGRESS) {
        ((clampedIndex.toDouble() + clampedChapter) / spineWeights.size.toDouble()).coerceIn(
            MIN_PROGRESS,
            MAX_PROGRESS,
        )
    } else {
        var beforeWeight = MIN_PROGRESS
        for (i in 0..<clampedIndex) {
            beforeWeight += sanitizedWeights[i]
        }
        val currentWeight = sanitizedWeights[clampedIndex]
        ((beforeWeight + currentWeight * clampedChapter) / totalWeight).coerceIn(
            MIN_PROGRESS,
            MAX_PROGRESS,
        )
    }
}

internal fun findLinearNeighbors(
    linearFlags: List<Boolean>,
    currentIndex: Int,
): Pair<Int?, Int?> {
    if (linearFlags.isEmpty()) return null to null
    val activeIndices = resolveLinearSpineIndices(linearFlags)
    var prev: Int? = null
    var next: Int? = null
    for (idx in activeIndices) {
        if (idx < currentIndex) {
            prev = idx
        } else if (idx > currentIndex && next == null) {
            next = idx
        }
    }
    return prev to next
}

internal fun isLastLinearSpineIndex(linearFlags: List<Boolean>, spineIndex: Int): Boolean {
    val activeIndices = resolveLinearSpineIndices(linearFlags)
    return activeIndices.lastOrNull() == spineIndex
}

internal fun findActiveTocIndex(
    tocSpineIndices: List<Int?>,
    tocFragments: List<String?>,
    spineIndex: Int,
    activeFragment: String?,
): Int? {
    if (tocSpineIndices.isEmpty()) return null
    return findExactFragmentTocMatch(tocSpineIndices, tocFragments, spineIndex, activeFragment)
        ?: findFallbackTocIndexForSpine(tocSpineIndices, tocFragments, spineIndex)
}

private fun findFallbackTocIndexForSpine(
    tocSpineIndices: List<Int?>,
    tocFragments: List<String?>,
    spineIndex: Int,
): Int? {
    var chapterRootOnSpine: Int? = null
    var firstOnSpine: Int? = null
    var nearestPreceding: Int? = null
    for (index in tocSpineIndices.indices) {
        val itemSpine = tocSpineIndices[index] ?: continue
        if (itemSpine == spineIndex) {
            if (firstOnSpine == null) firstOnSpine = index
            val hasFragment = !normalizeFragmentToken(tocFragments.getOrNull(index)).isNullOrEmpty()
            if (!hasFragment && chapterRootOnSpine == null) chapterRootOnSpine = index
        } else if (itemSpine < spineIndex) {
            nearestPreceding = index
        }
    }
    return chapterRootOnSpine ?: firstOnSpine ?: nearestPreceding
}

internal fun estimateRemainingEpubMinutes(
    spineWeights: List<Double>,
    spineIndex: Int,
    chapterProgress: Double,
    totalReadingMinutes: Int?,
): Int? =
    if (totalReadingMinutes != null) {
        estimateRemainingMinutesFromTotal(
            spineWeights = spineWeights,
            spineIndex = spineIndex,
            chapterProgress = chapterProgress,
            totalReadingMinutes = totalReadingMinutes,
        )
    } else {
        estimateRemainingMinutesFromCharWeights(spineWeights, spineIndex, chapterProgress)
    }

private fun estimateRemainingMinutesFromTotal(
    spineWeights: List<Double>,
    spineIndex: Int,
    chapterProgress: Double,
    totalReadingMinutes: Int,
): Int? {
    if (totalReadingMinutes <= 0) return null
    val progress = computeWeightedEpubProgress(spineWeights, spineIndex, chapterProgress)
    val remainingFraction = (MAX_PROGRESS - progress).coerceIn(MIN_PROGRESS, MAX_PROGRESS)
    return if (remainingFraction <= MIN_PROGRESS) {
        0
    } else {
        ceil(totalReadingMinutes.toDouble() * remainingFraction).toInt().coerceAtLeast(1)
    }
}

private fun estimateRemainingMinutesFromCharWeights(
    spineWeights: List<Double>,
    spineIndex: Int,
    chapterProgress: Double,
): Int? {
    if (spineWeights.isEmpty()) return null
    val clampedIndex = spineIndex.coerceIn(0, spineWeights.lastIndex)
    val clampedChapter = clampUnitProgress(chapterProgress)
    val sanitizedWeights = sanitizeSpineWeights(spineWeights)
    val totalChars = sanitizedWeights.sum()
    if (totalChars < MIN_ESTIMATE_CHARS) return null
    var remainingChars = sanitizedWeights[clampedIndex] * (MAX_PROGRESS - clampedChapter)
    for (i in clampedIndex + 1..sanitizedWeights.lastIndex) {
        remainingChars += sanitizedWeights[i]
    }
    return if (remainingChars <= MIN_PROGRESS) {
        0
    } else {
        ceil(remainingChars / EPUB_CHARS_PER_MINUTE).toInt().coerceAtLeast(1)
    }
}

private fun findExactFragmentTocMatch(
    tocSpineIndices: List<Int?>,
    tocFragments: List<String?>,
    spineIndex: Int,
    activeFragment: String?,
): Int? {
    val cleanActive = normalizeFragmentToken(activeFragment) ?: return null
    return tocSpineIndices.indices.firstOrNull { index ->
        tocSpineIndices[index] == spineIndex &&
            fragmentsMatch(tocFragments.getOrNull(index), cleanActive)
    }
}

private fun normalizeFragmentToken(raw: String?): String? =
    raw?.trim()?.removePrefix(HASH_PREFIX)?.takeIf { it.isNotEmpty() }

private fun fragmentsMatch(candidateRaw: String?, cleanTarget: String): Boolean {
    val cleanCandidate = normalizeFragmentToken(candidateRaw) ?: return false
    return cleanCandidate == cleanTarget ||
        cleanCandidate.removePrefix(PROSE_FRAGMENT_PREFIX) ==
            cleanTarget.removePrefix(PROSE_FRAGMENT_PREFIX)
}

private fun resolveLinearSpineIndices(linearFlags: List<Boolean>): List<Int> {
    val linear = linearFlags.indices.filter { linearFlags[it] }
    return linear.ifEmpty { linearFlags.indices.toList() }
}

private fun sanitizeSpineWeights(spineWeights: List<Double>): List<Double> =
    spineWeights.map { weight ->
        if (weight.isFinite() && weight > MIN_PROGRESS) weight else MIN_PROGRESS
    }

internal fun clampUnitProgress(value: Double): Double =
    if (value.isFinite()) value.coerceIn(MIN_PROGRESS, MAX_PROGRESS) else MIN_PROGRESS
