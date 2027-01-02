package com.grayvines.roche.model

import com.grayvines.roche.core.DiscussionLink
import com.grayvines.roche.core.ENTRY_KIND_PODCAST_EPISODE
import com.grayvines.roche.core.extractCleanDomain
import com.grayvines.roche.core.extractFirstImageUrlFromHtml
import com.grayvines.roche.core.formatArticleMinutes
import com.grayvines.roche.core.formatAudioDurationEstimate
import com.grayvines.roche.core.inferContentTypeWireValue
import com.grayvines.roche.core.isNonThumbnailUrl
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.resolveFaviconCandidates
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

internal fun isPlayablePodcastMedia(
    entryKind: String?,
    contentType: String?,
    audioUrl: String?,
    videoUrl: String?,
): Boolean =
    contentType.equals(ContentType.AUDIO.wireValue, ignoreCase = true) ||
        contentType.equals(FeedType.PODCAST.wireValue, ignoreCase = true) ||
        !audioUrl.isNullOrBlank() ||
        entryKind.equals(ENTRY_KIND_PODCAST_EPISODE, ignoreCase = true) && !videoUrl.isNullOrBlank()

internal fun inferContentType(url: String): ContentType =
    ContentType.fromWireValue(inferContentTypeWireValue(url))

enum class ContentType(val wireValue: String) {
    ARTICLE("article"),
    PDF("pdf"),
    EPUB("epub"),
    VIDEO("video"),
    AUDIO("audio");

    companion object {
        fun fromWireValue(value: String): ContentType =
            when {
                value.equals("paper", ignoreCase = true) ||
                    value.equals("pdf", ignoreCase = true) -> PDF
                value.equals("epub", ignoreCase = true) -> EPUB
                value.equals("video", ignoreCase = true) -> VIDEO
                value.equals("audio", ignoreCase = true) ||
                    value.equals("podcast", ignoreCase = true) -> AUDIO
                else -> ARTICLE
            }
    }
}

enum class ItemStatus(val wireValue: String) {
    UNREAD("unread"),
    ARCHIVED("archived");

    companion object {
        fun fromWireValue(value: String): ItemStatus =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: UNREAD
    }
}

enum class FeedType(val wireValue: String) {
    RSS("rss"),
    ARXIV("arxiv"),
    YOUTUBE("youtube"),
    PODCAST("podcast"),
    SAVED("saved");

    companion object {
        fun fromWireValue(value: String): FeedType =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: RSS
    }
}

enum class ThemeMode {
    SYSTEM,
    DARK,
    LIGHT,
}

enum class HeadlineFont {
    SERIF,
    SANS,
}

enum class FeedSortOrder(val label: String) {
    MOST_CONSUMED("Most consumed"),
    MOST_ENTRIES("Most entries"),
    RECENTLY_UPDATED("Recently updated"),
    RECENTLY_SUBSCRIBED("Recently subscribed"),
    ALPHABETICAL("A–Z"),
    UNREAD_FIRST("New first"),
}

@kotlinx.serialization.Serializable
enum class InboxFilter(val label: String) {
    ALL("All"),
    UNREAD("New"),
    FINISHED("Finished"),
    STARRED("Starred"),
    ARCHIVED("Dismissed");

    companion object {
        /** Primary status tabs shown in the Inbox strip. */
        val statusStripFilters: List<InboxFilter> = listOf(UNREAD, FINISHED, ARCHIVED, ALL)
    }
}

@kotlinx.serialization.Serializable
enum class InboxFormatFilter(val label: String) {
    ALL("All"),
    ARTICLES("Articles"),
    PAPERS("Papers"),
    VIDEOS("Videos"),
    PODCASTS("Podcasts"),
    AUDIO(LABEL_AUDIO);

    companion object {
        val chipFilters: List<InboxFormatFilter> =
            listOf(ALL, ARTICLES, PAPERS, VIDEOS, PODCASTS, AUDIO)
    }
}

@kotlinx.serialization.Serializable
enum class AppTab(val label: String) {
    HOME("Home"),
    FEEDS("Feeds"),
    BOARDS("Boards"),
    LISTS("Lists"),
    DIARY("Diary"),
    QUEUE("Queue"),
    STARRED("Starred"),
    INBOX("Inbox"),
    OFFLINE("Offline"),
    SETTINGS("Settings");

    companion object {
        const val BOTTOM_TAB_COUNT = 5
        private const val LEGACY_OUTER_SLOT_COUNT = 4
        private const val CENTER_SLOT_INDEX = 2

        val bottomTabCandidates: List<AppTab> =
            listOf(HOME, INBOX, BOARDS, LISTS, FEEDS, STARRED, DIARY, QUEUE, OFFLINE, SETTINGS)

        val defaultBottomTabs: List<AppTab> = listOf(HOME, INBOX, LISTS, FEEDS, BOARDS)
        val defaultSideTabs: List<AppTab> = defaultBottomTabs

        private val settingsReachableTabs: Set<AppTab> = setOf(HOME, SETTINGS)

        fun hasSettingsAccessTab(tabs: List<AppTab>): Boolean = tabs.any {
            it in settingsReachableTabs
        }

        fun normalizeBottomTabs(tabs: List<AppTab>): List<AppTab> {
            val distinctValid = tabs.filter { it in bottomTabCandidates }.distinct()
            val sized =
                when {
                    distinctValid.size >= BOTTOM_TAB_COUNT -> {
                        distinctValid.take(BOTTOM_TAB_COUNT).toMutableList()
                    }
                    distinctValid.size == LEGACY_OUTER_SLOT_COUNT -> {
                        val centerFill =
                            (listOf(LISTS) + defaultBottomTabs + bottomTabCandidates).first {
                                it !in distinctValid
                            }
                        distinctValid.toMutableList().apply { add(CENTER_SLOT_INDEX, centerFill) }
                    }
                    else -> {
                        val result = distinctValid.toMutableList()
                        for (fallback in defaultBottomTabs + bottomTabCandidates) {
                            if (result.size >= BOTTOM_TAB_COUNT) break
                            if (fallback !in result) {
                                result.add(fallback)
                            }
                        }
                        result.take(BOTTOM_TAB_COUNT).toMutableList()
                    }
                }
            if (!hasSettingsAccessTab(sized) && sized.isNotEmpty()) {
                sized[sized.lastIndex] = SETTINGS
            }
            return sized
        }

        fun normalizeSideTabs(tabs: List<AppTab>): List<AppTab> = normalizeBottomTabs(tabs)
    }
}

data class FeedItem(
    val id: String,
    val title: String,
    val url: String,
    val siteUrl: String?,
    val feedType: FeedType,
    val unreadCount: Int,
    val lastPolled: String? = null,
    val lastPolledBy: String? = null,
    val lastError: String? = null,
    val lastErrorBy: String? = null,
    val consecutiveFailures: Int = 0,
    val isActive: Boolean = true,
    val autoDownloadEpisodes: Boolean = false,
    val customPlaybackSpeed: Float? = null,
    val skipIntroSecs: Int = 0,
    val skipEndingSecs: Int = 0,
    val skipSilence: Boolean? = null,
    val volumeBoost: VolumeBoost? = null,
    val newEpisodesAction: NewEpisodesAction = NewEpisodesAction.INBOX,
    val includeFilter: String = "",
    val excludeFilter: String = "",
    val minDurationSecs: Int? = null,
    val includeShorts: Boolean = false,
    val fetchFullContent: Boolean = false,
    val showInInbox: Boolean = true,
    val thumbnailUrl: String? = null,
    val consumedCount: Int = 0,
    val entryCount: Int = 0,
    val latestEntryAt: String? = null,
    val description: String? = null,
    val createdAt: String? = null,
) {
    val isPaused: Boolean = !isActive
    val isArchived: Boolean = !isActive

    val isFinishedPodcast: Boolean
        get() =
            feedType == FeedType.PODCAST &&
                entryCount > 0 &&
                consumedCount >= entryCount &&
                unreadCount == 0

    val displayDomain: String by
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            extractCleanDomain(siteUrl?.takeIf { it.isNotBlank() } ?: url)
        }

    val faviconCandidates: List<String> by
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            resolveFaviconCandidates(
                storedIconUrl = thumbnailUrl,
                siteUrl = siteUrl,
                feedUrl = url,
                itemUrl = null,
                httpsOnly = true,
                allowSvg = false,
            )
        }

    val faviconUrl: String?
        get() = faviconCandidates.getOrNull(0)

    val fallbackFaviconUrl: String?
        get() = faviconCandidates.getOrNull(1)

    val hasPollError: Boolean = !lastError.isNullOrBlank()
}

fun FeedItem.isCrossPeerRescueError(localPeerId: String): Boolean =
    hasPollError &&
        consecutiveFailures <= 1 &&
        !lastErrorBy.isNullOrBlank() &&
        lastErrorBy != localPeerId

data class TagItem(val id: String, val name: String, val unreadCount: Int)

data class InboxEntry(
    val id: String,
    val feedId: String?,
    val feedTitle: String,
    val title: String,
    val url: String,
    val author: String?,
    val summary: String?,
    val contentText: String?,
    val contentHtml: String?,
    val contentType: ContentType,
    val status: ItemStatus,
    val isFavorite: Boolean,
    val isCachedOffline: Boolean,
    val publishedAt: String?,
    val createdAt: String,
    val readProgress: Double,
    val thumbnailMediaId: String?,
    val duration: String?,
    val tags: List<String>,
    val readAt: String? = null,
    val thumbnailUrl: String? = null,
    val audioUrl: String? = null,
    val videoUrl: String? = null,
    val inFeedInbox: Boolean = feedId != null,
    val entryKind: EntryKind = EntryKind.ARTICLE,
    val isFinished: Boolean = false,
    val metadataJson: String = "{}",
    val discussions: List<DiscussionLink> = emptyList(),
    val releaseYear: Int? = null,
    val interactionUpdatedAt: String? = null,
    val feedThumbnailUrl: String? = null,
    val feedUrl: String? = null,
    val feedSiteUrl: String? = null,
    val feedShowsInInbox: Boolean = inFeedInbox,
    val linkedCount: Int = 0,
    val hasLinkedAudio: Boolean = false,
    val hasLinkedVideo: Boolean = false,
    val hasLinkedPodcast: Boolean = false,
    val hasLinkedArticle: Boolean = false,
    val hasLinkedPaper: Boolean = false,
    val isShadowedInGlobalInbox: Boolean = false,
    val isShadowedByNewerRebroadcast: Boolean = false,
    val isRebroadcast: Boolean = false,
    val isUpdatedRebroadcast: Boolean = false,
    val rebroadcastEditionCount: Int = 0,
) {
    val visibleInFeedInbox: Boolean
        get() = inFeedInbox && feedShowsInInbox

    val hasDualAudioVideoFormat: Boolean
        get() =
            linkedCount > 0 && (isPlayableAudio || hasLinkedAudio) && (isVideo || hasLinkedVideo)

    val isPlayableAudio: Boolean
        get() =
            isPlayablePodcastMedia(
                entryKind = entryKind.wireValue,
                contentType = contentType.wireValue,
                audioUrl = audioUrl,
                videoUrl = videoUrl,
            )

    val isVideo: Boolean
        get() = contentType == ContentType.VIDEO || entryKind == EntryKind.VIDEO

    val isPodcastEpisode: Boolean
        get() = entryKind == EntryKind.PODCAST_EPISODE

    val isRead: Boolean
        get() = !readAt.isNullOrBlank()

    val isArchived: Boolean
        get() = status == ItemStatus.ARCHIVED

    val isDismissed: Boolean
        get() = isArchived && !isFinished

    val isNew: Boolean
        get() = !isArchived && !isFinished

    val isInProgress: Boolean
        get() =
            isNew &&
                readProgress >= IN_PROGRESS_MIN_PROGRESS &&
                readProgress < IN_PROGRESS_MAX_PROGRESS

    val formattedProgressPct: Int
        get() =
            (readProgress.coerceIn(0.0, 1.0) * PERCENT_SCALE)
                .roundToInt()
                .coerceIn(1, MAX_PARTIAL_PCT)

    val effectiveThumbnailUrl: String?
        get() =
            thumbnailUrl?.trim()?.takeIf { it.isNotBlank() && !isNonThumbnailUrl(it) }
                ?: extractFirstImageUrlFromHtml(contentHtml, baseUrl = url)

    val formattedPublishedLabel: String
        get() = formatRelativeTimestamp(publishedAt ?: createdAt)

    val formattedReadAtLabel: String?
        get() = readAt?.trim()?.takeIf { it.isNotBlank() }?.let { formatRelativeTimestamp(it) }

    val formattedListeningHistoryLabel: String?
        get() {
            if (!isPlayableAudio) return null
            val hasPlayed = !readAt.isNullOrBlank() || readProgress > 0.0 || isFinished
            if (!hasPlayed) return null
            val whenLabel = formattedReadAtLabel
            val pct = (readProgress * PERCENT_SCALE).toInt().coerceIn(1, MAX_PARTIAL_PCT)
            return when {
                isFinished || readProgress >= COMPLETED_PROGRESS_THRESHOLD ->
                    whenLabel?.let { "Played $it · Finished" } ?: "Finished"
                readProgress > 0.0 ->
                    whenLabel?.let { "Played $it · $pct% listened" } ?: "$pct% listened"
                whenLabel != null -> "Played $whenLabel"
                else -> null
            }
        }

    val displayDomain: String
        get() = extractCleanDomain(url)

    val faviconCandidates: List<String>
        get() =
            resolveFaviconCandidates(
                storedIconUrl = feedThumbnailUrl,
                siteUrl = feedSiteUrl,
                feedUrl = feedUrl,
                itemUrl = url,
                httpsOnly = true,
                allowSvg = false,
            )

    val faviconUrl: String?
        get() = faviconCandidates.getOrNull(0)

    val fallbackFaviconUrl: String?
        get() = faviconCandidates.getOrNull(1)

    val readEstimateLabel: String
        get() =
            when (contentType) {
                ContentType.VIDEO -> duration ?: "Video"
                ContentType.PDF -> duration ?: "PDF"
                ContentType.EPUB -> duration ?: "EPUB"
                ContentType.AUDIO -> formatAudioDurationEstimate(duration) ?: LABEL_AUDIO
                ContentType.ARTICLE -> formatArticleReadEstimate(this)
            }
}

internal fun formatArticleReadEstimate(entry: InboxEntry): String {
    val rawDuration = entry.duration?.takeIf { it.isNotBlank() }
    return when {
        rawDuration != null &&
            entry.isPlayableAudio &&
            parseDurationToSecondsLong(rawDuration) != null ->
            formatAudioDurationEstimate(rawDuration) ?: rawDuration
        rawDuration != null -> rawDuration
        else ->
            formatArticleMinutes(entry.contentText ?: entry.contentHtml ?: entry.summary.orEmpty())
    }
}

internal fun formatRelativeTimestamp(raw: String?, now: Instant = Instant.now()): String {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isBlank()) return "recent"
    val instant = parseIsoInstant(trimmed) ?: return trimmed
    val seconds = Duration.between(instant, now).seconds.coerceAtLeast(0L)
    return when {
        seconds < SECONDS_PER_MIN -> "now"
        seconds < SECONDS_PER_HOUR -> "${seconds / SECONDS_PER_MIN}m"
        seconds < SECONDS_PER_DAY -> "${seconds / SECONDS_PER_HOUR}h"
        seconds < SECONDS_PER_MONTH -> "${seconds / SECONDS_PER_DAY}d"
        else -> SHORT_DATE_FORMATTER.format(instant.atOffset(ZoneOffset.UTC))
    }
}

private const val SECONDS_PER_MIN = 60L
private const val SECONDS_PER_HOUR = 3_600L
private const val SECONDS_PER_DAY = 86_400L
private const val SECONDS_PER_MONTH = 2_592_000L
internal const val IN_PROGRESS_MIN_PROGRESS = 0.03
internal const val PLAYED_OFFLINE_THRESHOLD = 0.90
internal const val IN_PROGRESS_MAX_PROGRESS = 0.98
private const val COMPLETED_PROGRESS_THRESHOLD = IN_PROGRESS_MAX_PROGRESS
private const val PERCENT_SCALE = 100
private const val MAX_PARTIAL_PCT = 99
private const val LABEL_AUDIO = "Audio"
private val SHORT_DATE_FORMATTER = DateTimeFormatter.ofPattern("MMM d", Locale.US)
