package com.grayvines.roche.model

import com.grayvines.roche.core.DiscussionLink
import com.grayvines.roche.core.extractCleanDomain
import com.grayvines.roche.core.extractFirstImageUrlFromHtml
import com.grayvines.roche.core.formatArticleMinutes
import com.grayvines.roche.core.formatAudioDurationEstimate
import com.grayvines.roche.core.inferContentTypeWireValue
import com.grayvines.roche.core.isHttpsUrl
import com.grayvines.roche.core.isNonThumbnailUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.resolveFallbackFaviconUrl
import com.grayvines.roche.core.resolveOriginFaviconUrl
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

internal fun inferContentType(url: String): ContentType =
    ContentType.fromWireValue(inferContentTypeWireValue(url))

internal fun safePublicHttpsAvatar(raw: String?): String? =
    raw?.trim()?.takeIf { isHttpsUrl(it) && isSyncablePublicUrl(it) }

enum class ContentType(val wireValue: String) {
    ARTICLE("article"),
    PDF("pdf"),
    VIDEO("video"),
    AUDIO("audio");

    companion object {
        fun fromWireValue(value: String): ContentType =
            when {
                value.equals("paper", ignoreCase = true) ||
                    value.equals("pdf", ignoreCase = true) -> PDF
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
    DARK,
    LIGHT,
}

enum class HeadlineFont {
    SERIF,
    SANS,
}

@kotlinx.serialization.Serializable
enum class InboxFilter(val label: String) {
    ALL("All"),
    UNREAD("New"),
    FINISHED("Finished"),
    ARTICLES("Articles"),
    PAPERS("Papers"),
    VIDEOS("Videos"),
    PODCASTS("Podcasts"),
    AUDIO(LABEL_AUDIO),
    STARRED("Starred"),
    ARCHIVED("Dismissed");

    companion object {
        /** Primary status tabs shown in the Inbox strip. */
        val statusStripFilters: List<InboxFilter> = listOf(UNREAD, FINISHED, ARCHIVED, ALL)

        /** Filters shown in the Inbox strip (Starred lives on the dedicated Starred tab). */
        val inboxStripFilters: List<InboxFilter> =
            listOf(UNREAD, FINISHED, ARCHIVED, ALL, ARTICLES, PAPERS, VIDEOS, PODCASTS, AUDIO)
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

        fun fromLegacyInboxFilter(filter: InboxFilter): InboxFormatFilter? =
            when (filter) {
                InboxFilter.ARTICLES -> ARTICLES
                InboxFilter.PAPERS -> PAPERS
                InboxFilter.VIDEOS -> VIDEOS
                InboxFilter.PODCASTS -> PODCASTS
                InboxFilter.AUDIO -> AUDIO
                else -> null
            }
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
        const val SIDE_TAB_COUNT = BOTTOM_TAB_COUNT
        private const val LEGACY_OUTER_SLOT_COUNT = 4
        private const val CENTER_SLOT_INDEX = 2

        val bottomTabCandidates: List<AppTab> =
            listOf(HOME, INBOX, BOARDS, LISTS, FEEDS, STARRED, DIARY, QUEUE, OFFLINE, SETTINGS)
        val sideTabCandidates: List<AppTab> = bottomTabCandidates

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
    val newEpisodesAction: NewEpisodesAction = NewEpisodesAction.INBOX,
    val includeFilter: String = "",
    val excludeFilter: String = "",
    val minDurationSecs: Int? = null,
    val includeShorts: Boolean = false,
    val fetchFullContent: Boolean = false,
    val thumbnailUrl: String? = null,
) {
    val isPaused: Boolean = !isActive
    val isArchived: Boolean = !isActive

    private val safeThumbnailUrl: String? by
        lazy(LazyThreadSafetyMode.PUBLICATION) { safePublicHttpsAvatar(thumbnailUrl) }

    val displayDomain: String by
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            extractCleanDomain(siteUrl?.takeIf { it.isNotBlank() } ?: url)
        }

    val faviconUrl: String? by
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            safeThumbnailUrl ?: resolveOriginFaviconUrl(siteUrl?.takeIf { it.isNotBlank() } ?: url)
        }

    val fallbackFaviconUrl: String? by
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            val sourceUrl = siteUrl?.takeIf { it.isNotBlank() } ?: url
            if (safeThumbnailUrl != null) {
                resolveOriginFaviconUrl(sourceUrl)
            } else {
                resolveFallbackFaviconUrl(sourceUrl)
            }
        }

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
) {
    val isPlayableAudio: Boolean
        get() =
            contentType == ContentType.AUDIO ||
                !audioUrl.isNullOrBlank() ||
                entryKind == EntryKind.PODCAST_EPISODE && !videoUrl.isNullOrBlank()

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

    val isUnread: Boolean
        get() = status == ItemStatus.UNREAD && !isRead && !isFinished

    val effectiveThumbnailUrl: String? by
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            thumbnailUrl?.trim()?.takeIf { it.isNotBlank() && !isNonThumbnailUrl(it) }
                ?: extractFirstImageUrlFromHtml(contentHtml, baseUrl = url)
        }

    val showsThumbnailPreview: Boolean by
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            when (contentType) {
                ContentType.ARTICLE ->
                    !thumbnailMediaId.isNullOrBlank() || !effectiveThumbnailUrl.isNullOrBlank()
                ContentType.PDF,
                ContentType.VIDEO,
                ContentType.AUDIO -> true
            }
        }

    val formattedPublishedLabel: String by
        lazy(LazyThreadSafetyMode.PUBLICATION) { formatRelativeTimestamp(publishedAt ?: createdAt) }

    val formattedReadAtLabel: String? by
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            readAt?.trim()?.takeIf { it.isNotBlank() }?.let { formatRelativeTimestamp(it) }
        }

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

    private val safeFeedThumbnailUrl: String? by
        lazy(LazyThreadSafetyMode.PUBLICATION) { safePublicHttpsAvatar(feedThumbnailUrl) }

    val displayDomain: String by lazy(LazyThreadSafetyMode.PUBLICATION) { extractCleanDomain(url) }

    val faviconUrl: String? by
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            safeFeedThumbnailUrl ?: resolveOriginFaviconUrl(url)
        }

    val fallbackFaviconUrl: String? by
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            if (safeFeedThumbnailUrl != null) {
                resolveOriginFaviconUrl(url)
            } else {
                resolveFallbackFaviconUrl(url)
            }
        }

    val readEstimateLabel: String by
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            when (contentType) {
                ContentType.VIDEO -> duration ?: "Video"
                ContentType.PDF -> duration ?: "PDF"
                ContentType.AUDIO -> formatAudioDurationEstimate(duration) ?: LABEL_AUDIO
                ContentType.ARTICLE -> formatArticleReadEstimate(this)
            }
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
internal const val IN_PROGRESS_MAX_PROGRESS = 0.98
private const val COMPLETED_PROGRESS_THRESHOLD = IN_PROGRESS_MAX_PROGRESS
private const val PERCENT_SCALE = 100
private const val MAX_PARTIAL_PCT = 99
private const val LABEL_AUDIO = "Audio"
private val SHORT_DATE_FORMATTER = DateTimeFormatter.ofPattern("MMM d", Locale.US)
