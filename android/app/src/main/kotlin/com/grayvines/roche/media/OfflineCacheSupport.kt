package com.grayvines.roche.media

import com.grayvines.roche.core.ENTRY_KIND_PODCAST_EPISODE
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.deterministicTagId
import com.grayvines.roche.core.extractAllImageUrlsFromHtml
import com.grayvines.roche.core.extractFirstImageUrlFromHtml
import com.grayvines.roche.core.isDirectAudioUrl
import com.grayvines.roche.core.isHttpOrHttpsUrl
import com.grayvines.roche.core.isLocalDocumentUrl
import com.grayvines.roche.core.isNonThumbnailUrl
import com.grayvines.roche.core.moveFileAtomically
import com.grayvines.roche.core.normalizeTagName
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.sanitizeCacheFileName
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.MAX_SQLITE_HTML_CHARS
import com.grayvines.roche.data.local.MAX_SQLITE_SUMMARY_CHARS
import com.grayvines.roche.data.local.MAX_SQLITE_TEXT_CHARS
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.attachTagsLocally
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RemoteItemDto
import com.grayvines.roche.data.remote.RemoteMediaDto
import com.grayvines.roche.data.remote.maxMediaBytesForType
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun defaultOfflineMonotonicClockMs(): Long = System.nanoTime() / NANOS_PER_MILLISECOND

internal data class FailureBackoff(
    val consecutiveFailures: Int,
    val failedAtMs: Long,
    val delayMs: Long,
)

/**
 * In-memory exponential backoff tracker for `autoDownloadNewEpisodes()` failures (5m -> 15m -> 1h
 * -> 6h capped) so broken/404 audio URLs are not re-attempted on every sync cycle.
 */
internal class OfflineDownloadBackoffTracker(
    private val clockMs: () -> Long = ::defaultOfflineMonotonicClockMs
) {
    private val backoffs = ConcurrentHashMap<String, FailureBackoff>()

    fun isInCooldown(itemId: String): Boolean {
        val entry = backoffs[itemId] ?: return false
        val elapsed = clockMs() - entry.failedAtMs
        return elapsed in 0L..<entry.delayMs
    }

    fun recordFailure(itemId: String): FailureBackoff {
        val nowMs = clockMs()
        if (backoffs.size >= MAX_BACKOFF_ENTRIES && !backoffs.containsKey(itemId)) {
            pruneBackoffs(nowMs)
        }
        return checkNotNull(
            backoffs.compute(itemId) { _, existing ->
                val nextCount = (existing?.consecutiveFailures ?: 0) + 1
                val stepIndex = (nextCount - 1).coerceAtMost(BACKOFF_DELAYS_MS.lastIndex)
                FailureBackoff(
                    consecutiveFailures = nextCount,
                    failedAtMs = nowMs,
                    delayMs = BACKOFF_DELAYS_MS[stepIndex],
                )
            }
        )
    }

    fun clear(itemId: String) {
        backoffs.remove(itemId)
    }

    internal fun backoffFor(itemId: String): FailureBackoff? = backoffs[itemId]

    internal fun size(): Int = backoffs.size

    private fun pruneBackoffs(nowMs: Long) {
        backoffs.entries.removeIf { (_, entry) ->
            val elapsed = nowMs - entry.failedAtMs
            elapsed !in 0L..<entry.delayMs
        }
        while (backoffs.size >= MAX_BACKOFF_ENTRIES) {
            val soonestKey =
                backoffs.entries
                    .minByOrNull { (_, entry) -> entry.delayMs - (nowMs - entry.failedAtMs) }
                    ?.key
            if (soonestKey == null) break
            backoffs.remove(soonestKey)
        }
    }

    private companion object {
        private const val MAX_BACKOFF_ENTRIES = 512
        private const val FIVE_MINUTES_MS = 5L * 60_000L
        private const val FIFTEEN_MINUTES_MS = 15L * 60_000L
        private const val ONE_HOUR_MS = 60L * 60_000L
        private const val SIX_HOURS_MS = 6L * 60L * 60_000L
        private val BACKOFF_DELAYS_MS =
            longArrayOf(FIVE_MINUTES_MS, FIFTEEN_MINUTES_MS, ONE_HOUR_MS, SIX_HOURS_MS)
    }
}

/**
 * Lazily-initialized per-item offline disk usage tracker. Performs at most ONE initial directory
 * scan across `items/`, then updates incrementally per downloaded or evicted item.
 */
internal class OfflineDiskUsageTracker(
    private val layout: MediaStorageLayout,
    private val scanner: (File) -> List<CachedItemDirInfo> = ::scanCachedItemDirectories,
) {
    private val initMutex = Mutex()
    @Volatile private var initialized: Boolean = false
    private val entriesById = ConcurrentHashMap<String, CachedItemDirInfo>()

    internal suspend fun ensureInitialized(): Boolean {
        if (initialized) return true
        val itemsRoot = layout.itemsDir ?: return false
        initMutex.withLock {
            if (!initialized) {
                val scanned = withContext(Dispatchers.IO) { scanner(itemsRoot) }
                entriesById.clear()
                for (info in scanned) {
                    entriesById[info.itemId] = info
                }
                initialized = true
            }
        }
        return true
    }

    internal suspend fun cachedBytesByEntryId(): Map<String, Long> {
        if (!ensureInitialized()) return emptyMap()
        return entriesById.entries.associate { (itemId, info) -> itemId to info.sizeBytes }
    }

    internal suspend fun snapshotEntries(): List<CachedItemDirInfo> {
        if (!ensureInitialized()) return emptyList()
        return entriesById.values.toList()
    }

    internal suspend fun totalCachedBytes(): Long? =
        if (ensureInitialized()) entriesById.values.sumOf { it.sizeBytes } else null

    internal suspend fun cachedBytesForItem(itemId: String): Long =
        if (initialized) {
            entriesById[normalizeItemKey(itemId)]?.sizeBytes ?: 0L
        } else {
            withContext(Dispatchers.IO) {
                layout.itemDir(itemId)?.let(::measureCachedItemDirectory)?.sizeBytes ?: 0L
            }
        }

    internal suspend fun refreshItem(itemId: String) {
        if (!initialized) {
            initMutex.withLock {
                if (!initialized) return
            }
        }
        val (key, measured) =
            withContext(Dispatchers.IO) {
                val dir = layout.itemDir(itemId)
                normalizeItemKey(itemId, dir) to dir?.let(::measureCachedItemDirectory)
            }
        if (measured != null) {
            entriesById[key] = measured
        } else {
            entriesById.remove(key)
        }
    }

    internal suspend fun recordEvicted(itemId: String) {
        val key = normalizeItemKey(itemId)
        if (initialized) {
            entriesById.remove(key)
        } else {
            initMutex.withLock { entriesById.remove(key) }
        }
    }

    private fun normalizeItemKey(itemId: String, dir: File? = null): String =
        dir?.name ?: runCatching { sanitizeCacheFileName(itemId) }.getOrDefault(itemId)
}

internal fun computeMidBatchOvershootCap(maxOfflineCacheBytes: Long): Long {
    val headroom = maxOfflineCacheBytes / MID_BATCH_HEADROOM_DIVISOR
    return if (maxOfflineCacheBytes > Long.MAX_VALUE - headroom) {
        Long.MAX_VALUE
    } else {
        maxOfflineCacheBytes + headroom
    }
}

internal fun needsServerDetailHydrationForOfflineCache(item: InboxItemRow): Boolean {
    if (isLocalDocumentUrl(item.url)) return false
    val normalizedType = item.contentType.trim().lowercase(Locale.ROOT)
    if (normalizedType == CONTENT_TYPE_EPUB) return false
    val isAudioOrPodcast =
        normalizedType == CONTENT_TYPE_AUDIO ||
            normalizedType == CONTENT_TYPE_PODCAST ||
            item.entryKind.equals(ENTRY_KIND_PODCAST_EPISODE, ignoreCase = true)
    return if (isAudioOrPodcast) {
        resolveOfflineAudioUrl(hydrated = null, latest = item) == null
    } else {
        item.contentHtml.isNullOrBlank()
    }
}

internal suspend fun attachNonTombstonedTags(
    dao: RocheDao,
    itemId: String,
    tagNames: List<String>,
) {
    if (tagNames.isEmpty()) return
    val tombstones =
        dao.getAllTombstones()
            .filter { it.entityType.equals(TOMBSTONE_ENTITY_COLLECTION_ENTRY, ignoreCase = true) }
            .mapTo(HashSet()) { it.naturalKey }
    val allowedTags = tagNames.filter { rawTag ->
        val tagId = deterministicTagId(normalizeTagName(rawTag))
        collectionEntryNaturalKey(tagId, itemId) !in tombstones
    }
    if (allowedTags.isNotEmpty()) {
        attachTagsLocally(
            dao = dao,
            itemId = itemId,
            tagNames = allowedTags,
            markDirty = false,
        )
    }
}

internal suspend fun cacheOfflineItemImageBestEffort(
    layout: MediaStorageLayout,
    imageLocks: KeyedMutexMap,
    publicWebFetcher: PublicWebFetcher,
    itemId: String,
    imageUrl: String,
    isFlightActive: () -> Boolean,
) {
    if (!isFlightActive() || layout.rootDir == null) return
    runSuspendCatching {
        val fileKey = diskCacheKey(imageUrl)
        if (!hasValidOfflineItemImage(layout, itemId, fileKey)) {
            imageLocks.withKeyLock("$itemId:$fileKey") {
                if (isFlightActive()) {
                    cacheOfflineItemImageUnderLock(
                        layout = layout,
                        publicWebFetcher = publicWebFetcher,
                        itemId = itemId,
                        imageUrl = imageUrl,
                        fileKey = fileKey,
                        isFlightActive = isFlightActive,
                    )
                }
            }
        }
    }
}

private suspend fun hasValidOfflineItemImage(
    layout: MediaStorageLayout,
    itemId: String,
    fileKey: String,
): Boolean =
    withContext(Dispatchers.IO) {
        val existing = layout.itemImageFile(itemId, fileKey)
        existing != null && existing.isFile && existing.length() in 1L..MAX_OFFLINE_THUMBNAIL_BYTES
    }

private suspend fun cacheOfflineItemImageUnderLock(
    layout: MediaStorageLayout,
    publicWebFetcher: PublicWebFetcher,
    itemId: String,
    imageUrl: String,
    fileKey: String,
    isFlightActive: () -> Boolean,
) {
    if (hasValidOfflineItemImage(layout, itemId, fileKey)) return
    val stagingFile =
        withContext(Dispatchers.IO) { layout.stagingItemImageFile(itemId, fileKey) } ?: return
    streamOfflineItemImageAndCommit(
        layout = layout,
        publicWebFetcher = publicWebFetcher,
        itemId = itemId,
        imageUrl = imageUrl,
        fileKey = fileKey,
        stagingFile = stagingFile,
        isFlightActive = isFlightActive,
    )
}

private suspend fun streamOfflineItemImageAndCommit(
    layout: MediaStorageLayout,
    publicWebFetcher: PublicWebFetcher,
    itemId: String,
    imageUrl: String,
    fileKey: String,
    stagingFile: File,
    isFlightActive: () -> Boolean,
) {
    try {
        runSuspendCatching {
            val streamed =
                publicWebFetcher.streamImageToFile(
                    imageUrl = imageUrl,
                    targetFile = stagingFile,
                    maxBytes = MAX_OFFLINE_THUMBNAIL_BYTES,
                )
            if (streamed && isFlightActive()) {
                withContext(Dispatchers.IO) {
                    commitStagedItemImage(layout, itemId, fileKey, stagingFile)
                }
            }
        }
    } finally {
        withContext(NonCancellable + Dispatchers.IO) {
            if (stagingFile.exists()) {
                runCatchingIgnoring { stagingFile.delete() }
            }
        }
    }
}

private fun commitStagedItemImage(
    layout: MediaStorageLayout,
    itemId: String,
    fileKey: String,
    stagingFile: File,
) {
    val target = layout.itemImageFile(itemId, fileKey, createParent = true) ?: return
    if (stagingFile.isFile && stagingFile.length() in 1L..MAX_OFFLINE_THUMBNAIL_BYTES) {
        runCatching { moveFileAtomically(stagingFile, target) }
            .onFailure { stagingFile.copyTo(target, overwrite = true) }
    }
}

internal suspend fun loadLocalDocumentEntryIds(
    dao: RocheDao,
    cachedItemIds: List<String>,
): Set<String> {
    if (cachedItemIds.isEmpty()) return emptySet()
    val result = HashSet<String>()
    for (chunk in cachedItemIds.distinct().chunked(SQLITE_IN_CLAUSE_CHUNK_SIZE)) {
        for (entry in dao.getEntriesByIds(chunk)) {
            if (isLocalDocumentUrl(entry.url)) {
                result.add(entry.id)
            }
        }
    }
    return result
}

internal suspend fun loadArchivedEntryIds(
    dao: RocheDao,
    cachedItemIds: List<String>,
): Set<String> {
    if (cachedItemIds.isEmpty()) return emptySet()
    val states = ArrayList<EntryStateEntity>(cachedItemIds.size)
    for (chunk in cachedItemIds.distinct().chunked(SQLITE_IN_CLAUSE_CHUNK_SIZE)) {
        states.addAll(dao.getEntryStatesByIds(chunk))
    }
    val needsWantLookup = states.any { state ->
        state.inboxState.equals("none", ignoreCase = true) && !state.readAt.isNullOrBlank()
    }
    val wantIds = if (needsWantLookup) dao.getAllWantEntryIds().toHashSet() else emptySet()
    return states
        .filter { state ->
            state.inboxState.equals("dismissed", ignoreCase = true) ||
                state.inboxState.equals("none", ignoreCase = true) &&
                    !state.readAt.isNullOrBlank() &&
                    state.entryId !in wantIds
        }
        .mapTo(HashSet()) { it.entryId }
}

internal data class CachedItemDirInfo(
    val itemId: String,
    val dir: File,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
)

internal fun sortQuotaEvictionCandidates(
    entries: List<CachedItemDirInfo>,
    protectedIds: Set<String>,
    archivedIds: Set<String>,
): List<CachedItemDirInfo> =
    entries
        .filter { it.itemId !in protectedIds }
        .sortedWith(
            compareBy<CachedItemDirInfo> { if (it.itemId in archivedIds) 0 else 1 }
                .thenBy { it.lastModifiedMs }
                .thenBy { it.itemId }
        )

internal fun scanCachedItemDirectories(itemsRoot: File): List<CachedItemDirInfo> {
    if (!itemsRoot.isDirectory) return emptyList()
    return itemsRoot.listFiles().orEmpty().mapNotNull(::measureCachedItemDirectory)
}

internal fun measureCachedItemDirectory(child: File): CachedItemDirInfo? {
    if (!child.isDirectory) return null
    var total = 0L
    var latestMod = child.lastModified()
    for (file in child.walkTopDown()) {
        if (file.isFile) {
            total += file.length()
            latestMod = maxOf(latestMod, file.lastModified())
        }
    }
    return if (total > 0L) {
        CachedItemDirInfo(
            itemId = child.name,
            dir = child,
            sizeBytes = total,
            lastModifiedMs = latestMod,
        )
    } else {
        null
    }
}

internal fun resolveOfflineAudioUrl(hydrated: InboxItemRow?, latest: InboxItemRow): String? {
    val audioUrl = (hydrated?.audioUrl ?: latest.audioUrl)?.trim()?.takeIf { it.isNotBlank() }
    val isPodcastEpisode =
        (hydrated?.entryKind ?: latest.entryKind).equals(
            ENTRY_KIND_PODCAST_EPISODE,
            ignoreCase = true,
        )
    val podcastVideoUrl =
        (hydrated?.videoUrl ?: latest.videoUrl)?.trim()?.takeIf {
            isPodcastEpisode && it.isNotBlank()
        }
    return audioUrl
        ?: podcastVideoUrl
        ?: latest.url.takeIf {
            (latest.contentType.equals(CONTENT_TYPE_AUDIO, ignoreCase = true) ||
                latest.contentType.equals(CONTENT_TYPE_PODCAST, ignoreCase = true)) &&
                isDirectAudioUrl(it)
        }
}

internal fun collectExternalImageUrls(hydrated: InboxItemRow?, latest: InboxItemRow): List<String> {
    val htmlContent = hydrated?.contentHtml ?: latest.contentHtml
    val itemUrl = (hydrated?.url ?: latest.url).takeIf { it.isNotBlank() }
    val thumbUrl =
        (hydrated?.thumbnailUrl ?: latest.thumbnailUrl)?.trim()?.takeIf {
            it.isNotBlank() && !isNonThumbnailUrl(it)
        } ?: extractFirstImageUrlFromHtml(htmlContent, baseUrl = itemUrl)
    return buildList {
            if (!thumbUrl.isNullOrBlank()) add(thumbUrl)
            addAll(extractAllImageUrlsFromHtml(htmlContent, baseUrl = itemUrl))
        }
        .distinct()
        .take(MAX_OFFLINE_EXTERNAL_IMAGES)
}

internal fun hasCachedEpubFileForEntry(layout: MediaStorageLayout, entryId: String): Boolean =
    findCachedEpubFileForEntry(layout.rootDir, entryId) != null

internal fun isRequiredMediaCached(
    contentType: String,
    hasAudioUrl: Boolean,
    audioEnclosureCached: Boolean,
    cachedPrimaryMediaCount: Int,
    epubFileCached: Boolean = false,
): Boolean {
    val requiresAudio =
        hasAudioUrl || contentType == CONTENT_TYPE_AUDIO || contentType == CONTENT_TYPE_PODCAST
    val requiresEpub = !requiresAudio && contentType == CONTENT_TYPE_EPUB
    val requiresDocumentOrVideo =
        !requiresAudio && !requiresEpub && contentType in REQUIRED_DOCUMENT_OR_VIDEO_TYPES
    return when {
        requiresAudio -> audioEnclosureCached || cachedPrimaryMediaCount > 0
        requiresEpub -> epubFileCached
        requiresDocumentOrVideo -> cachedPrimaryMediaCount > 0
        else -> true
    }
}

private fun String?.nonBlankOr(fallback: String?): String? =
    this?.takeIf { it.isNotBlank() } ?: fallback

internal fun mergeHydratedItemDetail(local: InboxItemRow, detail: RemoteItemDto): InboxItemRow {
    val authoritativeDetail = detail.id.isNotBlank() && detail.id == local.id
    val mergedContentType =
        if (authoritativeDetail) {
            detail.contentType.ifBlank { local.contentType }
        } else {
            local.contentType
        }
    val isAudio =
        mergedContentType.equals(CONTENT_TYPE_AUDIO, ignoreCase = true) ||
            mergedContentType.equals(CONTENT_TYPE_PODCAST, ignoreCase = true)
    val hadAudio =
        local.contentType.equals(CONTENT_TYPE_AUDIO, ignoreCase = true) ||
            local.contentType.equals(CONTENT_TYPE_PODCAST, ignoreCase = true) ||
            !local.audioUrl.isNullOrBlank()
    val mergedAudioUrl =
        detail.audioUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: local.audioUrl.takeIf { !authoritativeDetail || isAudio }
    val mergedVideoUrl = detail.videoUrl?.trim()?.takeIf { it.isNotEmpty() } ?: local.videoUrl
    val hasMergedAudio = isAudio || !mergedAudioUrl.isNullOrBlank()
    val mergedDuration =
        detail.duration.nonBlankOr(if (hadAudio && !hasMergedAudio) null else local.duration)
    return local.copy(
        title = detail.title.ifBlank { local.title },
        author = detail.author.nonBlankOr(local.author),
        summary = detail.summary.nonBlankOr(local.summary)?.take(MAX_SQLITE_SUMMARY_CHARS),
        contentText =
            detail.contentText
                .nonBlankOr(local.contentText?.takeIf { it.isNotBlank() && it != local.summary })
                ?.take(MAX_SQLITE_TEXT_CHARS),
        contentHtml = detail.contentHtml.nonBlankOr(local.contentHtml)?.take(MAX_SQLITE_HTML_CHARS),
        contentType = mergedContentType,
        thumbnailMediaId = detail.thumbnailMediaId.nonBlankOr(local.thumbnailMediaId),
        duration = mergedDuration,
        thumbnailUrl = detail.thumbnailUrl.nonBlankOr(local.thumbnailUrl),
        audioUrl = mergedAudioUrl,
        videoUrl = mergedVideoUrl,
    )
}

internal fun collectEligibleMediaIds(
    remoteMedia: List<RemoteMediaDto>,
    thumbnailMediaId: String?,
): List<String> {
    val result = LinkedHashSet<String>()
    remoteMedia.forEach { media ->
        val maxBytes = maxMediaBytesForType(media.mediaType)
        val sizeOk = media.fileSize == null || media.fileSize in 1L..maxBytes
        if (media.id.isNotBlank() && sizeOk) {
            result.add(media.id)
        }
    }
    thumbnailMediaId?.trim()?.takeIf { it.isNotBlank() }?.let { result.add(it) }
    return result.toList()
}

internal fun diskCacheKey(mediaOrUrl: String): String =
    if (isHttpOrHttpsUrl(mediaOrUrl)) {
        val digest =
            MessageDigest.getInstance("SHA-256").digest(mediaOrUrl.toByteArray(Charsets.UTF_8))
        "url_" + digest.toHexString()
    } else {
        mediaOrUrl
    }

internal fun resolveCachedAudioFile(cacheDir: File?, itemId: String): File? =
    MediaStorageLayout(cacheDir).audioEnclosureFile(itemId)?.takeIf {
        it.isFile && it.length() > 0L
    }

internal const val CONTENT_TYPE_AUDIO = "audio"
internal const val CONTENT_TYPE_PODCAST = "podcast"
internal const val CONTENT_TYPE_EPUB = "epub"
private val REQUIRED_DOCUMENT_OR_VIDEO_TYPES = setOf("pdf", "paper", "video")
internal const val MAX_AUTO_DOWNLOAD_PER_FEED = 5
private const val NANOS_PER_MILLISECOND = 1_000_000L
private const val SQLITE_IN_CLAUSE_CHUNK_SIZE = 450
private const val MID_BATCH_HEADROOM_DIVISOR = 2L
internal const val MAX_OFFLINE_MEDIA_BYTES = 50L * 1024L * 1024L
internal const val MAX_OFFLINE_THUMBNAIL_BYTES = 10L * 1024L * 1024L
private const val MAX_OFFLINE_EXTERNAL_IMAGES = 16
internal const val DEFAULT_MAX_OFFLINE_CACHE_BYTES = 512L * 1024L * 1024L
