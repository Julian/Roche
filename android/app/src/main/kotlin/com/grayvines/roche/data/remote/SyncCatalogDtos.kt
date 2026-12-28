@file:Suppress("StringLiteralDuplication")

package com.grayvines.roche.data.remote

import com.grayvines.roche.model.EntryIdentifierDto
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class SyncEntryContentDto(
    @SerialName("content_type") val contentType: String = "article",
    @SerialName("content_html") val contentHtml: String? = null,
    @SerialName("audio_url") val audioUrl: String? = null,
    @SerialName("video_url") val videoUrl: String? = null,
    val duration: Long? = null,
)

@Serializable
@OptIn(ExperimentalSerializationApi::class)
data class SyncEntryStateDto(
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    @SerialName("inbox_state")
    val inboxState: String = "none",
    @SerialName("read_at") val readAt: String? = null,
    val progress: Double = 0.0,
    @SerialName("interaction_updated_at") val interactionUpdatedAt: String? = null,
    val hlc: String = "",
)

@Serializable
@OptIn(ExperimentalSerializationApi::class)
data class SyncCollectionSpecDto(
    val slug: String? = null,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val role: String = "list",
    @SerialName("rule_json") val ruleJson: String? = null,
    val color: String? = null,
)

@Serializable
data class SyncFeedSourceDto(
    @SerialName("feed_url") val feedUrl: String,
    @SerialName("source_type") val sourceType: String = "rss",
    @SerialName("feed_title") val feedTitle: String? = null,
    val language: String? = null,
    @SerialName("poll_interval") val pollInterval: Int = 30,
    @SerialName("is_active") val isActive: Boolean = true,
    @SerialName("last_polled_at") val lastPolledAt: String? = null,
    @SerialName("last_polled_by") val lastPolledBy: String? = null,
    @SerialName("last_error") val lastError: String? = null,
    @SerialName("last_error_by") val lastErrorBy: String? = null,
    @SerialName("consecutive_failures") val consecutiveFailures: Int = 0,
    val hlc: String = "",
    @SerialName("include_shorts") val includeShorts: Boolean = false,
    @SerialName("fetch_full_content") val fetchFullContent: Boolean = false,
    @SerialName("auto_download_episodes") val autoDownloadEpisodes: Boolean? = null,
    @SerialName("custom_playback_speed") val customPlaybackSpeed: Float? = null,
    @SerialName("skip_intro_secs") val skipIntroSecs: Int? = null,
    @SerialName("skip_ending_secs") val skipEndingSecs: Int? = null,
    @SerialName("skip_silence") val skipSilence: Boolean? = null,
    @SerialName("new_episodes_action") val newEpisodesAction: String? = null,
    @SerialName("include_filter") val includeFilter: String? = null,
    @SerialName("exclude_filter") val excludeFilter: String? = null,
    @SerialName("min_duration_secs") val minDurationSecs: Int? = null,
    @SerialName("site_url") val siteUrl: String? = null,
    @SerialName("show_in_inbox") val showInInbox: Boolean? = null,
    @SerialName("volume_boost") val volumeBoost: String? = null,
)

internal fun SyncFeedSourceDto.hasPodcastSettings(): Boolean =
    autoDownloadEpisodes != null ||
        customPlaybackSpeed != null ||
        skipIntroSecs != null ||
        skipEndingSecs != null ||
        skipSilence != null ||
        newEpisodesAction != null ||
        includeFilter != null ||
        excludeFilter != null ||
        minDurationSecs != null

internal fun SyncFeedSourceDto.hasVolumeBoost(): Boolean = volumeBoost != null

@Serializable
data class SyncEntryRecordDto(
    val id: String = "",
    val kind: String,
    val title: String,
    val creators: List<String> = emptyList(),
    val url: String? = null,
    @SerialName("published_at") val publishedAt: String? = null,
    @SerialName("release_year") val releaseYear: Int? = null,
    val summary: String? = null,
    @SerialName("thumbnail_url") val thumbnailUrl: String? = null,
    val metadata: JsonElement? = null,
    val identifiers: List<EntryIdentifierDto> = emptyList(),
    @SerialName("merged_into_id") val mergedIntoId: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
    val hlc: String = "",
    val content: SyncEntryContentDto? = null,
    val state: SyncEntryStateDto? = null,
    @SerialName("collection_spec") val collectionSpec: SyncCollectionSpecDto? = null,
    @SerialName("feed_source") val feedSource: SyncFeedSourceDto? = null,
)

@Serializable
data class SyncCollectionEntryDto(
    @SerialName("collection_id") val collectionId: String,
    @SerialName("entry_id") val entryId: String,
    val position: Double? = null,
    @SerialName("added_at") val addedAt: String,
    val hlc: String = "",
)

@Serializable
data class SyncCollectionGeneratorDto(
    @SerialName("collection_id") val collectionId: String,
    val enabled: Boolean,
    @SerialName("current_entry_id") val currentEntryId: String? = null,
    @SerialName("drawn_at") val drawnAt: String? = null,
    @SerialName("updated_at") val updatedAt: String,
    val hlc: String = "",
)

@Serializable
data class SyncConsumptionLogDto(
    val id: String = "",
    @SerialName("entry_id") val entryId: String,
    val ts: String,
    val status: String,
    val notes: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    val hlc: String = "",
)

@Serializable
data class SyncComparisonDto(
    val id: String = "",
    val ts: String,
    @SerialName("scope_collection_id") val scopeCollectionId: String? = null,
    val ordering: List<List<String>>,
    @SerialName("created_at") val createdAt: String? = null,
    val hlc: String = "",
)

@Serializable
@OptIn(ExperimentalSerializationApi::class)
data class SyncFeedLinkDto(
    @SerialName("feed_a_id") val feedAId: String,
    @SerialName("feed_b_id") val feedBId: String,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val status: String = "linked",
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val origin: String = "manual",
    @SerialName("static_video_feed_id") val staticVideoFeedId: String? = null,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) @SerialName("created_at") val createdAt: String = "",
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) @SerialName("updated_at") val updatedAt: String = "",
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val hlc: String = "",
)

@Serializable
@OptIn(ExperimentalSerializationApi::class)
data class SyncEntryLinkDto(
    @SerialName("entry_a_id") val entryAId: String,
    @SerialName("entry_b_id") val entryBId: String,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val status: String = "linked",
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val origin: String = "manual",
    val confidence: Double? = null,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) @SerialName("created_at") val createdAt: String = "",
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) @SerialName("updated_at") val updatedAt: String = "",
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val hlc: String = "",
)

@Serializable
@OptIn(ExperimentalSerializationApi::class)
data class SyncRebroadcastLinkDto(
    @SerialName("original_entry_id") val originalEntryId: String,
    @SerialName("rebroadcast_entry_id") val rebroadcastEntryId: String,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val status: String = "linked",
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val origin: String = "auto_match",
    val confidence: Double? = null,
    @SerialName("match_tier") val matchTier: String? = null,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    @SerialName("reasons_json")
    val reasonsJson: String = "[]",
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    @SerialName("has_updates")
    val hasUpdates: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    @SerialName("update_reasons_json")
    val updateReasonsJson: String = "[]",
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) @SerialName("created_at") val createdAt: String = "",
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) @SerialName("updated_at") val updatedAt: String = "",
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val hlc: String = "",
)

@Serializable
@OptIn(ExperimentalSerializationApi::class)
data class SyncRebroadcastCueDto(
    @SerialName("entry_id") val entryId: String,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val status: String = "detected",
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) @SerialName("cues_json") val cuesJson: String = "[]",
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    @SerialName("has_updates")
    val hasUpdates: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    @SerialName("update_reasons_json")
    val updateReasonsJson: String = "[]",
    @SerialName("original_air_hint") val originalAirHint: String? = null,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) @SerialName("created_at") val createdAt: String = "",
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) @SerialName("updated_at") val updatedAt: String = "",
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val hlc: String = "",
)
