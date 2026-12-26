package com.grayvines.roche.model

import uniffi.roche_core.EntryKind as CoreEntryKind
import uniffi.roche_core.EntryLinkOrigin as CoreEntryLinkOrigin
import uniffi.roche_core.FeedLinkOrigin as CoreFeedLinkOrigin
import uniffi.roche_core.FeedMatchReason as CoreFeedMatchReason
import uniffi.roche_core.FeedType as CoreFeedType
import uniffi.roche_core.LinkStatus as CoreLinkStatus
import uniffi.roche_core_ffi.simulcastPrimaryRank

enum class LinkStatus(val wireValue: String) {
    LINKED("linked"),
    REJECTED("rejected");

    internal fun toCore(): CoreLinkStatus =
        when (this) {
            LINKED -> CoreLinkStatus.LINKED
            REJECTED -> CoreLinkStatus.REJECTED
        }

    companion object {
        fun fromWireValue(raw: String?): LinkStatus =
            if (raw?.trim()?.lowercase() == "rejected") REJECTED else LINKED

        internal fun fromCore(core: CoreLinkStatus): LinkStatus =
            when (core) {
                CoreLinkStatus.LINKED -> LINKED
                CoreLinkStatus.REJECTED -> REJECTED
            }
    }
}

enum class FeedLinkOrigin(val wireValue: String) {
    AUTO("auto"),
    MANUAL("manual");

    internal fun toCore(): CoreFeedLinkOrigin =
        when (this) {
            AUTO -> CoreFeedLinkOrigin.AUTO
            MANUAL -> CoreFeedLinkOrigin.MANUAL
        }

    companion object {
        fun fromWireValue(raw: String?): FeedLinkOrigin =
            if (raw?.trim()?.lowercase() == "auto") AUTO else MANUAL

        internal fun fromCore(core: CoreFeedLinkOrigin): FeedLinkOrigin =
            when (core) {
                CoreFeedLinkOrigin.AUTO -> AUTO
                CoreFeedLinkOrigin.MANUAL -> MANUAL
            }
    }
}

enum class EntryLinkOrigin(val wireValue: String) {
    AUTO_URL("auto_url"),
    AUTO_MATCH("auto_match"),
    MANUAL("manual");

    internal fun toCore(): CoreEntryLinkOrigin =
        when (this) {
            AUTO_URL -> CoreEntryLinkOrigin.AUTO_URL
            AUTO_MATCH -> CoreEntryLinkOrigin.AUTO_MATCH
            MANUAL -> CoreEntryLinkOrigin.MANUAL
        }

    companion object {
        fun fromWireValue(raw: String?): EntryLinkOrigin =
            when (raw?.trim()?.lowercase()?.replace('-', '_')) {
                "auto_url" -> AUTO_URL
                "auto_match" -> AUTO_MATCH
                else -> MANUAL
            }

        internal fun fromCore(core: CoreEntryLinkOrigin): EntryLinkOrigin =
            when (core) {
                CoreEntryLinkOrigin.AUTO_URL -> AUTO_URL
                CoreEntryLinkOrigin.AUTO_MATCH -> AUTO_MATCH
                CoreEntryLinkOrigin.MANUAL -> MANUAL
            }
    }
}

// Exhaustive 1:1 mapping over all 15 EntryKind variants exceeds detekt's default CC threshold (14).
@Suppress("CyclomaticComplexMethod")
internal fun EntryKind.toCoreKind(): CoreEntryKind =
    when (this) {
        EntryKind.ARTICLE -> CoreEntryKind.ARTICLE
        EntryKind.PAPER -> CoreEntryKind.PAPER
        EntryKind.VIDEO -> CoreEntryKind.VIDEO
        EntryKind.PODCAST_EPISODE -> CoreEntryKind.PODCAST_EPISODE
        EntryKind.SONG -> CoreEntryKind.SONG
        EntryKind.MOVIE -> CoreEntryKind.MOVIE
        EntryKind.BOOK -> CoreEntryKind.BOOK
        EntryKind.GAME -> CoreEntryKind.GAME
        EntryKind.ALBUM -> CoreEntryKind.ALBUM
        EntryKind.TV -> CoreEntryKind.TV
        EntryKind.ARTIST -> CoreEntryKind.ARTIST
        EntryKind.PODCAST -> CoreEntryKind.PODCAST
        EntryKind.PUBLICATION -> CoreEntryKind.PUBLICATION
        EntryKind.CHANNEL -> CoreEntryKind.CHANNEL
        EntryKind.COLLECTION -> CoreEntryKind.COLLECTION
    }

@Suppress("CyclomaticComplexMethod")
internal fun CoreEntryKind.toEntryKind(): EntryKind =
    when (this) {
        CoreEntryKind.ARTICLE -> EntryKind.ARTICLE
        CoreEntryKind.PAPER -> EntryKind.PAPER
        CoreEntryKind.VIDEO -> EntryKind.VIDEO
        CoreEntryKind.PODCAST_EPISODE -> EntryKind.PODCAST_EPISODE
        CoreEntryKind.SONG -> EntryKind.SONG
        CoreEntryKind.MOVIE -> EntryKind.MOVIE
        CoreEntryKind.BOOK -> EntryKind.BOOK
        CoreEntryKind.GAME -> EntryKind.GAME
        CoreEntryKind.ALBUM -> EntryKind.ALBUM
        CoreEntryKind.TV -> EntryKind.TV
        CoreEntryKind.ARTIST -> EntryKind.ARTIST
        CoreEntryKind.PODCAST -> EntryKind.PODCAST
        CoreEntryKind.PUBLICATION -> EntryKind.PUBLICATION
        CoreEntryKind.CHANNEL -> EntryKind.CHANNEL
        CoreEntryKind.COLLECTION -> EntryKind.COLLECTION
    }

internal fun EntryKind.isSimulcastLinkable(): Boolean =
    this == EntryKind.ARTICLE ||
        this == EntryKind.PAPER ||
        this == EntryKind.VIDEO ||
        this == EntryKind.PODCAST_EPISODE

internal fun EntryKind.simulcastRank(): Int = simulcastPrimaryRank(toCoreKind()).toInt()

internal fun FeedType.toCoreOrNull(): CoreFeedType? =
    when (this) {
        FeedType.RSS -> CoreFeedType.RSS
        FeedType.PODCAST -> CoreFeedType.PODCAST
        FeedType.YOUTUBE -> CoreFeedType.YOUTUBE
        FeedType.ARXIV -> CoreFeedType.ARXIV
        FeedType.SAVED -> null
    }

internal fun FeedType.simulcastTypeLabel(): String =
    when (this) {
        FeedType.PODCAST -> "Podcast"
        FeedType.YOUTUBE -> "YouTube"
        FeedType.RSS -> "RSS"
        FeedType.ARXIV -> "arXiv"
        FeedType.SAVED -> "Saved"
    }

internal fun CoreFeedMatchReason.displayLabel(observedCrossLinks: Int = 0): String =
    when (this) {
        CoreFeedMatchReason.SITE_URL_YOUTUBE_MATCH -> "Channel URL match"
        CoreFeedMatchReason.EXACT_NORMALIZED_TITLE -> "Matching title"
        CoreFeedMatchReason.OBSERVED_CROSS_LINKS ->
            when {
                observedCrossLinks == 1 -> "1 cross-link"
                observedCrossLinks > 1 -> "$observedCrossLinks cross-links"
                else -> "Cross-linked episodes"
            }
        CoreFeedMatchReason.SHARED_DOMAIN_AND_TITLE -> "Shared site"
        CoreFeedMatchReason.PARTIAL_TITLE_OVERLAP -> "Similar title"
    }

data class FeedLinkView(
    val feedAId: String,
    val feedATitle: String,
    val feedAType: FeedType,
    val feedBId: String,
    val feedBTitle: String,
    val feedBType: FeedType,
    val status: LinkStatus,
    val origin: FeedLinkOrigin,
    val staticVideoFeedId: String?,
    val updatedAt: String,
    val feedAThumbnailUrl: String? = null,
    val feedAFaviconCandidates: List<String> = emptyList(),
    val feedADomain: String = "",
    val feedBThumbnailUrl: String? = null,
    val feedBFaviconCandidates: List<String> = emptyList(),
    val feedBDomain: String = "",
) {
    fun toViewModel(): FeedLinkViewModel {
        val hasSingleYoutube = (feedAType == FeedType.YOUTUBE) xor (feedBType == FeedType.YOUTUBE)
        return FeedLinkViewModel(
            feedAId = feedAId,
            feedATitle = feedATitle,
            feedAType = feedAType,
            feedBId = feedBId,
            feedBTitle = feedBTitle,
            feedBType = feedBType,
            origin = origin,
            staticVideoFeedId = staticVideoFeedId,
            youtubeFeedId =
                when {
                    !hasSingleYoutube -> null
                    feedAType == FeedType.YOUTUBE -> feedAId
                    else -> feedBId
                },
            updatedAt = updatedAt,
            feedAThumbnailUrl = feedAThumbnailUrl,
            feedAFaviconCandidates = feedAFaviconCandidates,
            feedADomain = feedADomain,
            feedBThumbnailUrl = feedBThumbnailUrl,
            feedBFaviconCandidates = feedBFaviconCandidates,
            feedBDomain = feedBDomain,
        )
    }
}

data class FeedLinkViewModel(
    val feedAId: String,
    val feedATitle: String,
    val feedAType: FeedType,
    val feedBId: String,
    val feedBTitle: String,
    val feedBType: FeedType,
    val origin: FeedLinkOrigin,
    val staticVideoFeedId: String?,
    val youtubeFeedId: String?,
    val updatedAt: String,
    val feedAThumbnailUrl: String? = null,
    val feedAFaviconCandidates: List<String> = emptyList(),
    val feedADomain: String = "",
    val feedBThumbnailUrl: String? = null,
    val feedBFaviconCandidates: List<String> = emptyList(),
    val feedBDomain: String = "",
) {
    val isStaticVideoEnabled: Boolean
        get() = youtubeFeedId != null && staticVideoFeedId == youtubeFeedId
}

data class FeedLinkSuggestionModel(
    val feedAId: String,
    val feedATitle: String,
    val feedAType: FeedType,
    val feedBId: String,
    val feedBTitle: String,
    val feedBType: FeedType,
    val reasonLabel: String,
    val confidence: Double,
    val isAutoCandidate: Boolean,
    val observedCrossLinks: Int = 0,
    val feedAThumbnailUrl: String? = null,
    val feedAFaviconCandidates: List<String> = emptyList(),
    val feedADomain: String = "",
    val feedBThumbnailUrl: String? = null,
    val feedBFaviconCandidates: List<String> = emptyList(),
    val feedBDomain: String = "",
)

data class FeedLinksOverviewState(
    val links: List<FeedLinkViewModel> = emptyList(),
    val suggestions: List<FeedLinkSuggestionModel> = emptyList(),
    val availableFeeds: List<FeedItem> = emptyList(),
)

data class SimulcastScanOutcome(
    val usedServer: Boolean,
    val feedLinksCreated: Int,
    val entryLinksCreated: Int,
    val suggestedCount: Int,
    val syncWarning: String? = null,
)

data class LinkCandidate(
    val entryId: String,
    val title: String,
    val url: String?,
    val feedId: String?,
    val feedTitle: String?,
    val feedType: FeedType?,
    val entryKind: EntryKind,
    val contentType: ContentType,
    val publishedAt: String?,
    val duration: String?,
    val thumbnailUrl: String? = null,
    val feedThumbnailUrl: String? = null,
    val faviconCandidates: List<String> = emptyList(),
)

data class ReaderLinkedSource(
    val entryId: String,
    val feedId: String?,
    val feedTitle: String,
    val feedType: FeedType?,
    val url: String,
    val title: String,
    val entryKind: EntryKind,
    val contentType: ContentType,
    val duration: String?,
    val isCurrent: Boolean,
    val linkOrigin: EntryLinkOrigin?,
    val thumbnailUrl: String? = null,
    val feedThumbnailUrl: String? = null,
    val faviconCandidates: List<String> = emptyList(),
)

data class ReaderSimulcastBundle(
    val entryId: String,
    val linkedSources: List<ReaderLinkedSource> = emptyList(),
    val audioEntry: InboxEntry? = null,
    val videoEntry: InboxEntry? = null,
    val isStaticVideo: Boolean = false,
    val richerProseHtml: String? = null,
    val richerProseBaseUrl: String? = null,
    val richerProseEntryId: String? = null,
    val groupProgress: Double = 0.0,
) {
    val hasLinkedSiblings: Boolean
        get() = linkedSources.size > 1
}
