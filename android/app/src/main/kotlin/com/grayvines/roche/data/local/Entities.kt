@file:Suppress("StringLiteralDuplication")

package com.grayvines.roche.data.local

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Fts5
import androidx.room3.Index
import androidx.room3.PrimaryKey

@Entity(
    tableName = "entries",
    indices =
        [
            Index(value = ["kind", "mergedIntoId"]),
            Index(value = ["mergedIntoId"]),
            Index(value = ["urlMatchKey"]),
            Index(value = ["updatedAt"]),
            Index(value = ["isLocalDirty", "updatedAt"]),
        ],
)
data class EntryEntity(
    @PrimaryKey val id: String,
    val kind: String,
    val title: String,
    val creatorsJson: String = "[]",
    val url: String? = null,
    val publishedAt: String? = null,
    val releaseYear: Int? = null,
    val thumbnailUrl: String? = null,
    val mergedIntoId: String? = null,
    val createdAt: String,
    val updatedAt: String,
    val hlc: String = "",
    val isLocalDirty: Boolean = false,
    val urlMatchKey: String? = null,
    val hasDiscussions: Boolean = false,
    val summary: String? = null,
    val metadataJson: String = "{}",
)

@Entity(
    tableName = "entry_content",
    foreignKeys =
        [
            ForeignKey(
                entity = EntryEntity::class,
                parentColumns = ["id"],
                childColumns = ["entryId"],
                onDelete = ForeignKey.CASCADE,
            )
        ],
)
data class EntryContentEntity(
    @PrimaryKey val entryId: String,
    val contentType: String = DEFAULT_ENTRY_KIND,
    val audioUrl: String? = null,
    val videoUrl: String? = null,
    val duration: String? = null,
    val thumbnailMediaId: String? = null,
    val fallbackFeedTitle: String? = null,
    val contentText: String? = null,
    val contentHtml: String? = null,
)

@Entity(
    tableName = "entry_state",
    foreignKeys =
        [
            ForeignKey(
                entity = EntryEntity::class,
                parentColumns = ["id"],
                childColumns = ["entryId"],
                onDelete = ForeignKey.CASCADE,
            )
        ],
    indices =
        [
            Index(
                value = ["inboxState", "sortTs", "entryId"],
                orders = [Index.Order.ASC, Index.Order.DESC, Index.Order.DESC],
            ),
            Index(value = ["progress", "entryId"]),
            Index(value = ["interactionUpdatedAt"]),
            Index(value = ["isLocalDirty"]),
        ],
)
data class EntryStateEntity(
    @PrimaryKey val entryId: String,
    val inboxState: String = DEFAULT_INBOX_STATE,
    val readAt: String? = null,
    val progress: Double = 0.0,
    val interactionUpdatedAt: String? = null,
    val updatedAt: String,
    val isCachedOffline: Boolean = false,
    val hlc: String = "",
    val isLocalDirty: Boolean = false,
    @ColumnInfo(defaultValue = "") val sortTs: String = "",
)

@Entity(tableName = "entries_fts")
@Fts5(contentEntity = EntryEntity::class)
data class EntryFtsEntity(
    val title: String,
    val creatorsJson: String,
    val url: String?,
    val summary: String?,
)

@Entity(tableName = "entry_content_fts")
@Fts5(contentEntity = EntryContentEntity::class)
data class EntryContentFtsEntity(
    val contentText: String?,
    val contentHtml: String?,
    val fallbackFeedTitle: String?,
)

@Entity(
    tableName = "entry_identifiers",
    primaryKeys = ["scheme", "value"],
    foreignKeys =
        [
            ForeignKey(
                entity = EntryEntity::class,
                parentColumns = ["id"],
                childColumns = ["entryId"],
                onDelete = ForeignKey.CASCADE,
            )
        ],
    indices = [Index(value = ["entryId", "scheme", "value"])],
)
data class EntryIdentifierEntity(
    val scheme: String,
    val value: String,
    val entryId: String,
)

@Entity(
    tableName = "feed_sources",
    foreignKeys =
        [
            ForeignKey(
                entity = EntryEntity::class,
                parentColumns = ["id"],
                childColumns = ["collectionId"],
                onDelete = ForeignKey.CASCADE,
            )
        ],
    indices =
        [
            Index(value = ["feedUrl"], unique = true),
            Index(value = ["isLocalDirty"]),
        ],
)
data class FeedSourceEntity(
    @PrimaryKey val collectionId: String,
    val feedUrl: String,
    val siteUrl: String? = null,
    val sourceType: String = "rss",
    val feedTitle: String? = null,
    val language: String? = null,
    val pollInterval: Int = 30,
    val isActive: Boolean = true,
    val lastPolledAt: String? = null,
    val lastPolledBy: String? = null,
    val lastError: String? = null,
    val lastErrorBy: String? = null,
    val consecutiveFailures: Int = 0,
    val autoDownloadEpisodes: Boolean = false,
    val customPlaybackSpeed: Float? = null,
    val skipIntroSecs: Int = 0,
    val skipEndingSecs: Int = 0,
    val skipSilence: Boolean? = null,
    val newEpisodesAction: String = "inbox",
    val includeFilter: String = "",
    val excludeFilter: String = "",
    val minDurationSecs: Int? = null,
    val hlc: String = "",
    val isLocalDirty: Boolean = false,
    val includeShorts: Boolean = false,
    val fetchFullContent: Boolean = false,
    val showInInbox: Boolean = true,
    val volumeBoost: String? = null,
)

@Entity(
    tableName = "collection_specs",
    foreignKeys =
        [
            ForeignKey(
                entity = EntryEntity::class,
                parentColumns = ["id"],
                childColumns = ["collectionId"],
                onDelete = ForeignKey.CASCADE,
            )
        ],
    indices =
        [
            Index(value = ["slug"], unique = true),
            Index(value = ["role"]),
        ],
)
data class CollectionSpecEntity(
    @PrimaryKey val collectionId: String,
    val slug: String? = null,
    val role: String = "list",
    val ruleJson: String? = null,
    val color: String? = null,
)

internal val CollectionSpecEntity.isDynamic: Boolean
    get() = !ruleJson.isNullOrBlank()

internal fun CollectionSpecEntity.immutableReason(): String? =
    when {
        isDynamic -> "dynamic"
        role.equals("feed", ignoreCase = true) -> "feed"
        else -> null
    }

@Entity(
    tableName = "collection_entries",
    primaryKeys = ["collectionId", "entryId"],
    foreignKeys =
        [
            ForeignKey(
                entity = EntryEntity::class,
                parentColumns = ["id"],
                childColumns = ["collectionId"],
                onDelete = ForeignKey.CASCADE,
            ),
            ForeignKey(
                entity = EntryEntity::class,
                parentColumns = ["id"],
                childColumns = ["entryId"],
                onDelete = ForeignKey.CASCADE,
            ),
        ],
    indices =
        [
            Index(value = ["entryId", "addedAt", "collectionId"]),
            Index(value = ["collectionId", "addedAt", "entryId"]),
            Index(value = ["isLocalDirty", "hlc"]),
        ],
)
data class CollectionEntryEntity(
    val collectionId: String,
    val entryId: String,
    val position: Double? = null,
    val addedAt: String,
    val hlc: String = "",
    val isLocalDirty: Boolean = false,
)

@Entity(
    tableName = "collection_generators",
    foreignKeys =
        [
            ForeignKey(
                entity = EntryEntity::class,
                parentColumns = ["id"],
                childColumns = ["collectionId"],
                onDelete = ForeignKey.CASCADE,
            )
        ],
    indices =
        [
            Index(value = ["currentEntryId"]),
            Index(value = ["isLocalDirty"]),
        ],
)
data class CollectionGeneratorEntity(
    @PrimaryKey val collectionId: String,
    val enabled: Boolean = false,
    val currentEntryId: String? = null,
    val drawnAt: String? = null,
    val updatedAt: String,
    val hlc: String = "",
    val isLocalDirty: Boolean = false,
)

@Entity(
    tableName = "consumption_log",
    foreignKeys =
        [
            ForeignKey(
                entity = EntryEntity::class,
                parentColumns = ["id"],
                childColumns = ["entryId"],
                onDelete = ForeignKey.CASCADE,
            )
        ],
    indices =
        [
            Index(value = ["entryId", "status"]),
            Index(value = ["entryId", "ts"]),
            Index(value = ["status", "entryId"]),
            Index(value = ["status", "ts"]),
            Index(value = ["ts"]),
            Index(value = ["isLocalDirty", "hlc"]),
        ],
)
data class ConsumptionLogEntity(
    @PrimaryKey val id: String,
    val entryId: String,
    val ts: String,
    val status: String,
    val notes: String? = null,
    val createdAt: String,
    val hlc: String = "",
    val isLocalDirty: Boolean = false,
)

@Entity(
    tableName = "comparisons",
    foreignKeys =
        [
            ForeignKey(
                entity = EntryEntity::class,
                parentColumns = ["id"],
                childColumns = ["scopeCollectionId"],
                onDelete = ForeignKey.CASCADE,
            )
        ],
    indices =
        [
            Index(value = ["scopeCollectionId", "ts"]),
            Index(value = ["ts"]),
            Index(value = ["isLocalDirty", "hlc"]),
        ],
)
data class ComparisonEntity(
    @PrimaryKey val id: String,
    val ts: String,
    val scopeCollectionId: String? = null,
    val orderingJson: String,
    val createdAt: String,
    val hlc: String = "",
    val isLocalDirty: Boolean = false,
)

@Entity(
    tableName = "sync_tombstones",
    primaryKeys = ["entityType", "naturalKey"],
    indices = [Index(value = ["isLocalDirty", "entityType"])],
)
data class TombstoneEntity(
    val entityType: String,
    val naturalKey: String,
    val deletedAt: String,
    val hlc: String = "",
    val isLocalDirty: Boolean = false,
)

@Entity(tableName = "local_sync_flags")
data class LocalSyncFlagEntity(
    @PrimaryKey val flagKey: String,
    val flagValue: String,
)

@Entity(tableName = "table_revisions")
data class TableRevisionEntity(
    @PrimaryKey val tableName: String,
    val revision: Long = 0L,
)

@Entity(
    tableName = "ep_component_cache",
    indices = [Index(value = ["updatedAt", "digest"])],
)
data class EpComponentCacheEntity(
    @PrimaryKey val digest: ByteArray,
    val itemCount: Int,
    val scoresBlob: ByteArray,
    val updatedAt: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EpComponentCacheEntity) return false
        return digest.contentEquals(other.digest) &&
            itemCount == other.itemCount &&
            scoresBlob.contentEquals(other.scoresBlob) &&
            updatedAt == other.updatedAt
    }

    override fun hashCode(): Int {
        var result = digest.contentHashCode()
        result = 31 * result + itemCount
        result = 31 * result + scoresBlob.contentHashCode()
        result = 31 * result + updatedAt.hashCode()
        return result
    }
}

@Entity(
    tableName = "entry_familiarity_cache",
    indices =
        [
            Index(
                value = ["entryKind", "playCount", "lastConsumedMs", "entryId"],
                orders = [Index.Order.ASC, Index.Order.DESC, Index.Order.DESC, Index.Order.ASC],
            ),
            Index(
                value = ["entryKind", "lastConsumedMs", "entryId"],
                orders = [Index.Order.ASC, Index.Order.DESC, Index.Order.ASC],
            ),
        ],
)
data class EntryFamiliarityCacheEntity(
    @PrimaryKey val entryId: String,
    val entryKind: String,
    val playCount: Int,
    val lastConsumedMs: Long? = null,
)

@Entity(tableName = "entry_familiarity_cache_meta")
data class EntryFamiliarityCacheMetaEntity(
    @PrimaryKey val cacheScope: String,
    val cacheVersion: Long,
    val sourceRevision: String,
    val updatedAt: Long,
)

@Entity(
    tableName = "boards",
    indices =
        [
            Index(value = ["adapterType", "sourceKey"], unique = true),
            Index(value = ["isActive"]),
            Index(value = ["isLocalDirty"]),
            Index(value = ["isSnapshotDirty"]),
        ],
)
data class BoardEntity(
    @PrimaryKey val id: String,
    val adapterType: String,
    val sourceKey: String,
    val sourceUrl: String,
    val sourceConfigJson: String = "{}",
    val title: String,
    val orderMode: String = "ranked",
    val pollInterval: Int = 30,
    val isActive: Boolean = true,
    val lastPolledAt: String? = null,
    val lastPolledBy: String? = null,
    val lastError: String? = null,
    val lastErrorBy: String? = null,
    val consecutiveFailures: Int = 0,
    val snapshotFetchedAt: String? = null,
    val snapshotHlc: String = "",
    val createdAt: String,
    val updatedAt: String,
    val hlc: String = "",
    val isLocalDirty: Boolean = false,
    val isSnapshotDirty: Boolean = false,
)

@Suppress("ComplexInterface")
interface BoardItemFields {
    val externalId: String
    val rank: Int
    val title: String
    val url: String
    val discussionUrl: String?
    val author: String?
    val domain: String?
    val publishedAt: String?
    val score: Int?
    val commentCount: Int?
    val summary: String?
    val selfTextHtml: String?
    val metadataJson: String
}

@Entity(
    tableName = "board_items",
    primaryKeys = ["boardId", "externalId"],
    foreignKeys =
        [
            ForeignKey(
                entity = BoardEntity::class,
                parentColumns = ["id"],
                childColumns = ["boardId"],
                onDelete = ForeignKey.CASCADE,
            )
        ],
    indices =
        [
            Index(value = ["boardId", "rank"]),
            Index(value = ["urlMatchKey"]),
        ],
)
data class BoardItemEntity(
    val boardId: String,
    override val externalId: String,
    override val rank: Int,
    override val title: String,
    override val url: String,
    override val discussionUrl: String? = null,
    override val author: String? = null,
    override val domain: String? = null,
    override val publishedAt: String? = null,
    override val score: Int? = null,
    override val commentCount: Int? = null,
    override val summary: String? = null,
    override val selfTextHtml: String? = null,
    override val metadataJson: String = "{}",
    val fetchedAt: String,
    val urlMatchKey: String? = null,
) : BoardItemFields

@Entity(
    tableName = "board_item_states",
    primaryKeys = ["boardId", "externalId"],
    foreignKeys =
        [
            ForeignKey(
                entity = BoardEntity::class,
                parentColumns = ["id"],
                childColumns = ["boardId"],
                onDelete = ForeignKey.CASCADE,
            )
        ],
    indices =
        [
            Index(value = ["lastSeenInSnapshotAt"]),
            Index(value = ["isLocalDirty"]),
        ],
)
data class BoardItemStateEntity(
    val boardId: String,
    val externalId: String,
    val seenAt: String? = null,
    val dismissedAt: String? = null,
    val lastSeenInSnapshotAt: String,
    val updatedAt: String,
    val hlc: String = "",
    val isLocalDirty: Boolean = false,
)

@Entity(
    tableName = "feed_links",
    primaryKeys = ["feed_a_id", "feed_b_id"],
    foreignKeys =
        [
            ForeignKey(
                entity = FeedSourceEntity::class,
                parentColumns = ["collectionId"],
                childColumns = ["feed_a_id"],
                onDelete = ForeignKey.CASCADE,
            ),
            ForeignKey(
                entity = FeedSourceEntity::class,
                parentColumns = ["collectionId"],
                childColumns = ["feed_b_id"],
                onDelete = ForeignKey.CASCADE,
            ),
            ForeignKey(
                entity = FeedSourceEntity::class,
                parentColumns = ["collectionId"],
                childColumns = ["static_video_feed_id"],
                onDelete = ForeignKey.SET_NULL,
            ),
        ],
    indices =
        [
            Index(value = ["feed_a_id"]),
            Index(value = ["feed_b_id"]),
            Index(value = ["static_video_feed_id"]),
            Index(value = ["is_local_dirty"]),
        ],
)
data class FeedLinkEntity(
    @ColumnInfo(name = "feed_a_id") val feedAId: String,
    @ColumnInfo(name = "feed_b_id") val feedBId: String,
    @ColumnInfo(defaultValue = "'linked'") val status: String = "linked",
    @ColumnInfo(defaultValue = "'manual'") val origin: String = "manual",
    @ColumnInfo(name = "static_video_feed_id") val staticVideoFeedId: String? = null,
    @ColumnInfo(name = "created_at") val createdAt: String,
    @ColumnInfo(name = "updated_at") val updatedAt: String,
    @ColumnInfo(defaultValue = "''") val hlc: String = "",
    @ColumnInfo(name = "is_local_dirty", defaultValue = "0") val isLocalDirty: Boolean = false,
)

@Entity(
    tableName = "entry_links",
    primaryKeys = ["entry_a_id", "entry_b_id"],
    foreignKeys =
        [
            ForeignKey(
                entity = EntryEntity::class,
                parentColumns = ["id"],
                childColumns = ["entry_a_id"],
                onDelete = ForeignKey.CASCADE,
            ),
            ForeignKey(
                entity = EntryEntity::class,
                parentColumns = ["id"],
                childColumns = ["entry_b_id"],
                onDelete = ForeignKey.CASCADE,
            ),
        ],
    indices =
        [
            Index(value = ["entry_a_id"]),
            Index(value = ["entry_b_id"]),
            Index(value = ["is_local_dirty"]),
        ],
)
data class EntryLinkEntity(
    @ColumnInfo(name = "entry_a_id") val entryAId: String,
    @ColumnInfo(name = "entry_b_id") val entryBId: String,
    @ColumnInfo(defaultValue = "'linked'") val status: String = "linked",
    @ColumnInfo(defaultValue = "'manual'") val origin: String = "manual",
    val confidence: Double? = null,
    @ColumnInfo(name = "created_at") val createdAt: String,
    @ColumnInfo(name = "updated_at") val updatedAt: String,
    @ColumnInfo(defaultValue = "''") val hlc: String = "",
    @ColumnInfo(name = "is_local_dirty", defaultValue = "0") val isLocalDirty: Boolean = false,
)

@Entity(
    tableName = "rebroadcast_links",
    primaryKeys = ["original_entry_id", "rebroadcast_entry_id"],
    foreignKeys =
        [
            ForeignKey(
                entity = EntryEntity::class,
                parentColumns = ["id"],
                childColumns = ["original_entry_id"],
                onDelete = ForeignKey.CASCADE,
            ),
            ForeignKey(
                entity = EntryEntity::class,
                parentColumns = ["id"],
                childColumns = ["rebroadcast_entry_id"],
                onDelete = ForeignKey.CASCADE,
            ),
        ],
    indices =
        [
            Index(value = ["original_entry_id"]),
            Index(value = ["rebroadcast_entry_id"]),
            Index(value = ["is_local_dirty"]),
        ],
)
data class RebroadcastLinkEntity(
    @ColumnInfo(name = "original_entry_id") val originalEntryId: String,
    @ColumnInfo(name = "rebroadcast_entry_id") val rebroadcastEntryId: String,
    @ColumnInfo(defaultValue = "'linked'") val status: String = "linked",
    @ColumnInfo(defaultValue = "'auto_match'") val origin: String = "auto_match",
    val confidence: Double? = null,
    @ColumnInfo(name = "match_tier") val matchTier: String? = null,
    @ColumnInfo(name = "reasons_json", defaultValue = "'[]'") val reasonsJson: String = "[]",
    @ColumnInfo(name = "has_updates", defaultValue = "0") val hasUpdates: Boolean = false,
    @ColumnInfo(name = "update_reasons_json", defaultValue = "'[]'")
    val updateReasonsJson: String = "[]",
    @ColumnInfo(name = "created_at") val createdAt: String,
    @ColumnInfo(name = "updated_at") val updatedAt: String,
    @ColumnInfo(defaultValue = "''") val hlc: String = "",
    @ColumnInfo(name = "is_local_dirty", defaultValue = "0") val isLocalDirty: Boolean = false,
)

@Entity(
    tableName = "rebroadcast_cues",
    foreignKeys =
        [
            ForeignKey(
                entity = EntryEntity::class,
                parentColumns = ["id"],
                childColumns = ["entry_id"],
                onDelete = ForeignKey.CASCADE,
            )
        ],
    indices = [Index(value = ["is_local_dirty"])],
)
data class RebroadcastCueEntity(
    @PrimaryKey @ColumnInfo(name = "entry_id") val entryId: String,
    @ColumnInfo(defaultValue = "'detected'") val status: String = "detected",
    @ColumnInfo(name = "cues_json", defaultValue = "'[]'") val cuesJson: String = "[]",
    @ColumnInfo(name = "has_updates", defaultValue = "0") val hasUpdates: Boolean = false,
    @ColumnInfo(name = "update_reasons_json", defaultValue = "'[]'")
    val updateReasonsJson: String = "[]",
    @ColumnInfo(name = "original_air_hint") val originalAirHint: String? = null,
    @ColumnInfo(name = "created_at") val createdAt: String,
    @ColumnInfo(name = "updated_at") val updatedAt: String,
    @ColumnInfo(defaultValue = "''") val hlc: String = "",
    @ColumnInfo(name = "is_local_dirty", defaultValue = "0") val isLocalDirty: Boolean = false,
)

data class FeedRow(
    val id: String,
    val title: String,
    val url: String,
    val siteUrl: String? = null,
    val feedType: String = "rss",
    val description: String? = null,
    val language: String? = null,
    val pollInterval: Int = 30,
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
    val newEpisodesAction: String = "inbox",
    val includeFilter: String = "",
    val excludeFilter: String = "",
    val minDurationSecs: Int? = null,
    val hlc: String = "",
    val isLocalDirty: Boolean = false,
    val includeShorts: Boolean = false,
    val fetchFullContent: Boolean = false,
    val showInInbox: Boolean = true,
    val thumbnailUrl: String? = null,
    val volumeBoost: String? = null,
    val createdAt: String? = null,
)

data class InboxItemRow(
    val id: String,
    val feedId: String?,
    val feedTitle: String,
    val title: String,
    val url: String,
    val author: String?,
    val summary: String?,
    val contentText: String?,
    val contentHtml: String?,
    val contentType: String,
    val status: String,
    val isFavorite: Boolean,
    val isCachedOffline: Boolean,
    val publishedAt: String?,
    val createdAt: String,
    val readProgress: Double,
    val thumbnailMediaId: String?,
    val duration: String?,
    val readAt: String? = null,
    val thumbnailUrl: String? = null,
    val feedUrl: String? = null,
    val interactionUpdatedAt: String? = null,
    val audioUrl: String? = null,
    val videoUrl: String? = null,
    val inboxState: String = DEFAULT_INBOX_STATE,
    val entryKind: String = DEFAULT_ENTRY_KIND,
    val isFinished: Boolean = false,
    val metadataJson: String = "{}",
    val hackerNewsId: String? = null,
    val releaseYear: Int? = null,
    val feedThumbnailUrl: String? = null,
    val feedSiteUrl: String? = null,
    val feedShowsInInbox: Boolean = false,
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
)

data class ItemStateRow(
    val id: String,
    val status: String,
    val isFavorite: Boolean,
    val isCachedOffline: Boolean,
    val contentType: String,
    val readAt: String?,
    val readProgress: Double,
    val audioUrl: String?,
    val videoUrl: String? = null,
    val inboxState: String = DEFAULT_INBOX_STATE,
    val entryKind: String = DEFAULT_ENTRY_KIND,
    val isFinished: Boolean = false,
)

data class TagRow(
    val id: String,
    val name: String,
    val color: String? = null,
)

data class ItemTagRow(
    val itemId: String,
    val tagId: String,
)

data class ItemTagNameRow(
    val itemId: String,
    val name: String,
)

data class SearchSnippetRow(
    val entryId: String,
    val excerpt: String,
)

data class EntryStatusRow(
    val entryId: String,
    val status: String,
)

data class DiaryYearCountRow(
    val year: String,
    val count: Int,
)

data class DiaryMonthCountRow(
    val monthKey: String,
    val count: Int,
)

data class KindCountRow(
    val kind: String,
    val count: Int,
)

data class EntryKindRow(
    val id: String,
    val kind: String,
)

data class ComparedMemberStubRow(
    val id: String,
    val kind: String,
    val title: String,
)

data class MergeRedirectRow(
    val id: String,
    val mergedIntoId: String,
)

data class CollectionAggregateRow(
    val collectionId: String,
    val totalCount: Int,
    val consumedCount: Int,
    val abandonedCount: Int,
)

data class SyncCollectionMembershipDigestRow(
    val collectionId: String,
    val entryId: String,
    val entryUrl: String?,
    val isMembershipDirty: Boolean,
    val isCollectionDirty: Boolean,
)

data class EntryThumbnailRow(
    val id: String,
    val kind: String,
    val thumbnailUrl: String?,
)

data class EntryTitleRow(
    val id: String,
    val title: String,
)

data class EntryFeedTitleRow(
    val entryId: String,
    val feedTitle: String?,
    val feedUrl: String,
)

data class EntryFallbackFeedTitleRow(
    val entryId: String,
    val fallbackFeedTitle: String,
)

data class DiaryLogRow(
    val id: String,
    val entryId: String,
    val kind: String,
    val title: String,
    val creatorsJson: String,
    val releaseYear: Int?,
    val url: String?,
    val thumbnailUrl: String?,
    val ts: String,
    val status: String,
    val notes: String?,
)

data class EntryContentPreviewRow(
    val entryId: String,
    val contentType: String,
    val contentText: String?,
    val contentHtml: String?,
    val audioUrl: String?,
    val videoUrl: String? = null,
    val duration: String?,
    val thumbnailMediaId: String?,
    val fallbackFeedTitle: String?,
)

data class CatalogStampRow(
    val entriesStamp: Long,
    val identsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val generatorsStamp: Long,
    val logsStamp: Long,
    val comparisonsStamp: Long,
)

data class RepositoryStampRow(
    val entriesStamp: Long,
    val identsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val generatorsStamp: Long,
    val logsStamp: Long,
    val comparisonsStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val feedsStamp: Long,
    val boardsStamp: Long = 0L,
    val boardItemsStamp: Long = 0L,
    val boardItemStatesStamp: Long = 0L,
    val feedLinksStamp: Long = 0L,
    val entryLinksStamp: Long = 0L,
    val rebroadcastLinksStamp: Long = 0L,
    val rebroadcastCuesStamp: Long = 0L,
)

internal fun RepositoryStampRow.toCatalogStamp(): CatalogStampRow =
    CatalogStampRow(
        entriesStamp = entriesStamp,
        identsStamp = identsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        generatorsStamp = generatorsStamp,
        logsStamp = logsStamp,
        comparisonsStamp = comparisonsStamp,
    )

internal const val DEFAULT_INBOX_STATE = "unread"
internal const val DEFAULT_ENTRY_KIND = "article"
