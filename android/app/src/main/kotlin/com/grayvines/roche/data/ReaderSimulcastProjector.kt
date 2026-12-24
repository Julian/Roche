package com.grayvines.roche.data

import com.grayvines.roche.core.cleanSearchSnippetText
import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.getLiveLinkedComponentSiblingIds
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.EntryLinkOrigin
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ReaderLinkedSource
import com.grayvines.roche.model.ReaderSimulcastBundle
import com.grayvines.roche.model.simulcastRank
import java.time.Instant

private const val SPARSE_HTML_PLAIN_CHARS = 300
private const val PROSE_LENGTH_MULTIPLIER = 2
private const val PROGRESS_EPSILON = 1e-9
private const val PROSE_RANK_ARTICLE = 0
private const val PROSE_RANK_PAPER = 1
private const val PROSE_RANK_PODCAST = 2
private const val PROSE_RANK_VIDEO = 3
private const val PROSE_RANK_OTHER = 4

internal data class LinkedSiblingWithOrigin(
    val entry: InboxEntry,
    val linkOrigin: EntryLinkOrigin,
)

internal suspend fun loadReaderSimulcastBundleFromDao(
    dao: RocheDao,
    entryId: String,
    openedEntryOverride: InboxEntry? = null,
): ReaderSimulcastBundle? {
    val cleanId = entryId.trim()
    if (cleanId.isEmpty()) return null
    val opened = openedEntryOverride ?: loadFullInboxEntryFromDao(dao, cleanId) ?: return null
    val siblings = loadLinkedSiblingsFromDao(dao, opened.id)
    if (siblings.isEmpty()) {
        return buildReaderSimulcastBundle(
            opened = opened,
            siblings = emptyList(),
            feedTypesById = loadFeedTypesForIds(dao, listOfNotNull(opened.feedId)),
            isStaticVideo = false,
        )
    }
    val allFeedIds =
        (listOfNotNull(opened.feedId) + siblings.mapNotNull { it.entry.feedId }).distinct()
    val feedTypesById = loadFeedTypesForIds(dao, allFeedIds)
    val videoCandidate = selectVideoEntry(opened, siblings)
    val isStaticVideo =
        resolveStaticVideoFlagInDao(
            dao = dao,
            videoEntry = videoCandidate,
            opened = opened,
            siblings = siblings,
        )
    return buildReaderSimulcastBundle(
        opened = opened,
        siblings = siblings,
        feedTypesById = feedTypesById,
        isStaticVideo = isStaticVideo,
    )
}

private suspend fun loadLinkedSiblingsFromDao(
    dao: RocheDao,
    openedId: String,
): List<LinkedSiblingWithOrigin> {
    val componentSiblingIds = dao.getLiveLinkedComponentSiblingIds(openedId)
    if (componentSiblingIds.isEmpty()) return emptyList()
    val directOriginBySiblingId =
        dao.getLinkedSiblingsForEntry(openedId).associate {
            it.siblingId to EntryLinkOrigin.fromWireValue(it.linkOrigin)
        }
    val siblingRows = dao.getFullItemsByIds(componentSiblingIds).associateBy { it.id }
    val tagsByItemId =
        dao.getTagNamesForItems(componentSiblingIds).groupBy({ it.itemId }, { it.name })
    return componentSiblingIds
        .mapNotNull { sibId ->
            siblingRows[sibId]?.let { row ->
                LinkedSiblingWithOrigin(
                    entry = toInboxEntry(row, tagsByItemId[row.id].orEmpty()),
                    linkOrigin = directOriginBySiblingId[sibId] ?: EntryLinkOrigin.MANUAL,
                )
            }
        }
        .sortedWith(
            compareBy<LinkedSiblingWithOrigin> { it.entry.entryKind.simulcastRank() }
                .thenBy { it.entry.id }
        )
}

internal fun buildReaderSimulcastBundle(
    opened: InboxEntry,
    siblings: List<LinkedSiblingWithOrigin>,
    feedTypesById: Map<String, FeedType> = emptyMap(),
    isStaticVideo: Boolean = false,
): ReaderSimulcastBundle {
    val linkedSources = buildLinkedSources(opened, siblings, feedTypesById)
    val audioEntry = selectAudioEntry(opened, siblings)
    val videoEntry = selectVideoEntry(opened, siblings)
    val richerProse = selectRicherSiblingProse(opened, siblings)
    val groupProgress = computeGroupProgress(opened, siblings)
    return ReaderSimulcastBundle(
        entryId = opened.id,
        linkedSources = linkedSources,
        audioEntry = audioEntry,
        videoEntry = videoEntry,
        isStaticVideo = videoEntry != null && isStaticVideo,
        richerProseHtml = richerProse?.html,
        richerProseBaseUrl = richerProse?.baseUrl,
        richerProseEntryId = richerProse?.entryId,
        groupProgress = groupProgress,
    )
}

private suspend fun loadFullInboxEntryFromDao(dao: RocheDao, entryId: String): InboxEntry? {
    val row = dao.getItemById(entryId) ?: return null
    return toInboxEntry(row, dao.getTagNamesForItem(row.id))
}

private suspend fun loadFeedTypesForIds(
    dao: RocheDao,
    feedIds: List<String>,
): Map<String, FeedType> {
    if (feedIds.isEmpty()) return emptyMap()
    return dao.getFeedsByIds(feedIds).associate { it.id to FeedType.fromWireValue(it.feedType) }
}

private suspend fun resolveStaticVideoFlagInDao(
    dao: RocheDao,
    videoEntry: InboxEntry?,
    opened: InboxEntry,
    siblings: List<LinkedSiblingWithOrigin>,
): Boolean {
    val videoFeedId = videoEntry?.feedId?.takeIf { it.isNotBlank() } ?: return false
    if (siblings.isEmpty()) return false
    val otherFeedIds =
        (listOfNotNull(opened.feedId) + siblings.mapNotNull { it.entry.feedId })
            .filter { it.isNotBlank() && it != videoFeedId }
            .distinct()
    return otherFeedIds.isNotEmpty() &&
        dao.isFeedMarkedStaticVideoForPeers(videoFeedId, otherFeedIds)
}

private fun buildLinkedSources(
    opened: InboxEntry,
    siblings: List<LinkedSiblingWithOrigin>,
    feedTypesById: Map<String, FeedType>,
): List<ReaderLinkedSource> {
    if (siblings.isEmpty()) return emptyList()
    val list = ArrayList<ReaderLinkedSource>(siblings.size + 1)
    list.add(
        ReaderLinkedSource(
            entryId = opened.id,
            feedId = opened.feedId,
            feedTitle = opened.feedTitle,
            feedType = opened.feedId?.let { feedTypesById[it] },
            url = opened.url,
            title = opened.title,
            entryKind = opened.entryKind,
            contentType = opened.contentType,
            duration = opened.duration,
            isCurrent = true,
            linkOrigin = null,
            thumbnailUrl = opened.effectiveThumbnailUrl,
            feedThumbnailUrl = opened.feedThumbnailUrl,
            faviconCandidates = opened.faviconCandidates,
        )
    )
    for (sib in siblings) {
        val e = sib.entry
        list.add(
            ReaderLinkedSource(
                entryId = e.id,
                feedId = e.feedId,
                feedTitle = e.feedTitle,
                feedType = e.feedId?.let { feedTypesById[it] },
                url = e.url,
                title = e.title,
                entryKind = e.entryKind,
                contentType = e.contentType,
                duration = e.duration,
                isCurrent = false,
                linkOrigin = sib.linkOrigin,
                thumbnailUrl = e.effectiveThumbnailUrl,
                feedThumbnailUrl = e.feedThumbnailUrl,
                faviconCandidates = e.faviconCandidates,
            )
        )
    }
    return list.sortedWith(
        compareBy<ReaderLinkedSource> { it.entryKind.simulcastRank() }.thenBy { it.entryId }
    )
}

private fun selectAudioEntry(
    opened: InboxEntry,
    siblings: List<LinkedSiblingWithOrigin>,
): InboxEntry? {
    if (opened.isPlayableAudio) return opened
    return siblings
        .asSequence()
        .map { it.entry }
        .filter { it.isPlayableAudio }
        .minWithOrNull(
            compareBy<InboxEntry> { if (it.entryKind == EntryKind.PODCAST_EPISODE) 0 else 1 }
                .thenBy { if (it.isCachedOffline) 0 else 1 }
                .thenBy { it.entryKind.simulcastRank() }
                .thenBy { it.id }
        )
}

private fun selectVideoEntry(
    opened: InboxEntry,
    siblings: List<LinkedSiblingWithOrigin>,
): InboxEntry? {
    if (isVideoCapableEntry(opened)) return opened
    return siblings
        .asSequence()
        .map { it.entry }
        .filter(::isVideoCapableEntry)
        .minWithOrNull(
            compareBy<InboxEntry> {
                    val isYtOrVideo =
                        it.entryKind == EntryKind.VIDEO || extractYoutubeVideoId(it.url) != null
                    if (isYtOrVideo) 0 else 1
                }
                .thenBy { if (!it.videoUrl.isNullOrBlank()) 0 else 1 }
                .thenBy { it.id }
        )
}

private fun isVideoCapableEntry(entry: InboxEntry): Boolean =
    entry.isVideo ||
        entry.contentType == ContentType.VIDEO ||
        extractYoutubeVideoId(entry.url) != null ||
        !entry.videoUrl.isNullOrBlank()

private data class RicherProseSelection(
    val entryId: String,
    val html: String,
    val baseUrl: String?,
)

private fun proseKindPriority(kind: EntryKind): Int =
    when (kind) {
        EntryKind.ARTICLE -> PROSE_RANK_ARTICLE
        EntryKind.PAPER -> PROSE_RANK_PAPER
        EntryKind.PODCAST_EPISODE -> PROSE_RANK_PODCAST
        EntryKind.VIDEO -> PROSE_RANK_VIDEO
        else -> PROSE_RANK_OTHER
    }

private fun plainHtmlLength(html: String?): Int {
    val clean = html?.trim().orEmpty()
    if (clean.isEmpty()) return 0
    return cleanSearchSnippetText(clean).length
}

private val PARAGRAPH_BREAK_REGEX = Regex("\n{2,}")

private fun resolveEntryProseHtml(entry: InboxEntry): Pair<String, Int>? =
    resolveHtmlEntryProse(entry) ?: resolvePlainEntryProse(entry)

private fun resolveHtmlEntryProse(entry: InboxEntry): Pair<String, Int>? {
    val rawHtml = entry.contentHtml?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val len = plainHtmlLength(rawHtml)
    return if (len > 0) rawHtml to len else null
}

private fun resolvePlainEntryProse(entry: InboxEntry): Pair<String, Int>? {
    val rawPlain =
        entry.contentText?.trim()?.takeIf { it.isNotEmpty() }
            ?: entry.summary?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
    val plainHtml = plainTextToSafeHtml(rawPlain)
    return if (plainHtml.isNotEmpty()) plainHtml to rawPlain.length else null
}

private fun plainTextToSafeHtml(raw: String): String {
    val paragraphs =
        raw.replace("\r\n", "\n")
            .split(PARAGRAPH_BREAK_REGEX)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    if (paragraphs.isEmpty()) return ""
    return paragraphs.joinToString("") { p ->
        val escaped = escapeProseHtml(p).replace("\n", "<br/>")
        "<p>$escaped</p>"
    }
}

private fun escapeProseHtml(raw: String): String =
    buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                else -> append(ch)
            }
        }
    }

private fun selectRicherSiblingProse(
    opened: InboxEntry,
    siblings: List<LinkedSiblingWithOrigin>,
): RicherProseSelection? {
    val selfLen = resolveEntryProseHtml(opened)?.second ?: 0
    val selfRank = proseKindPriority(opened.entryKind)
    val best =
        siblings
            .asSequence()
            .mapNotNull { sib ->
                resolveEntryProseHtml(sib.entry)?.let { resolved ->
                    Triple(
                        proseKindPriority(sib.entry.entryKind),
                        resolved.second,
                        sib.entry to resolved.first,
                    )
                }
            }
            .minWithOrNull(
                compareBy<Triple<Int, Int, Pair<InboxEntry, String>>> { it.first }
                    .thenByDescending { it.second }
                    .thenBy { it.third.first.id }
            )
    if (best == null) return null
    val (sibRank, sibLen, entryAndHtml) = best
    val useSibling =
        when {
            selfLen == 0 -> true
            selfLen < SPARSE_HTML_PLAIN_CHARS ->
                sibRank < selfRank || sibLen > selfLen * PROSE_LENGTH_MULTIPLIER
            else ->
                sibRank < selfRank &&
                    sibLen > maxOf(selfLen * PROSE_LENGTH_MULTIPLIER, SPARSE_HTML_PLAIN_CHARS)
        }
    return if (useSibling) {
        val (sibEntry, sibHtml) = entryAndHtml
        RicherProseSelection(
            entryId = sibEntry.id,
            html = sibHtml,
            baseUrl =
                sibEntry.url.takeIf { it.isNotBlank() } ?: opened.url.takeIf { it.isNotBlank() },
        )
    } else {
        null
    }
}

private fun computeGroupProgress(
    opened: InboxEntry,
    siblings: List<LinkedSiblingWithOrigin>,
): Double {
    var bestTs: Instant? = null
    var bestProgress = 0.0
    var bestId: String? = null
    val candidates = buildList {
        add(opened)
        siblings.forEach { add(it.entry) }
    }
    for (entry in candidates) {
        val rawProgress = entry.readProgress
        if (!rawProgress.isFinite() || rawProgress <= 0.0) continue
        val clamped = rawProgress.coerceIn(0.0, 1.0)
        val ts = entry.interactionUpdatedAt?.let(::parseIsoInstant)
        val isBetter =
            bestId == null ||
                isNewerTimestamp(ts, bestTs) ||
                ts == bestTs && isHigherProgressOrId(clamped, bestProgress, entry.id, bestId)
        if (isBetter) {
            bestTs = ts
            bestProgress = clamped
            bestId = entry.id
        }
    }
    return bestProgress
}

private fun isNewerTimestamp(candidate: Instant?, current: Instant?): Boolean =
    when {
        candidate == null -> false
        current == null -> true
        else -> candidate.isAfter(current)
    }

private fun isHigherProgressOrId(
    progress: Double,
    bestProgress: Double,
    id: String,
    bestId: String,
): Boolean =
    progress > bestProgress + PROGRESS_EPSILON ||
        kotlin.math.abs(progress - bestProgress) <= PROGRESS_EPSILON && id < bestId
