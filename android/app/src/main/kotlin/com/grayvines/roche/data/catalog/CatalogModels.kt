package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.chooseDeterministicEntryIdRaw
import com.grayvines.roche.core.normalizeIdentifierValueRaw
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.isDynamic
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ListStatusFilter
import com.grayvines.roche.ranking.EpRankingEngine
import com.grayvines.roche.ranking.RankClusterCandidate
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

fun EntryKind.Companion.inferForCollection(summary: CatalogListSummary?): EntryKind? =
    summary?.let {
        inferForCollectionMeta(it.slug, it.title)
    }

fun EntryKind.Companion.inferQuickLogKindForCollection(summary: CatalogListSummary?): EntryKind? =
    summary?.let {
        inferQuickLogKindForCollectionMeta(it.slug, it.title)
    }

@Serializable
internal data class DynamicCollectionRuleDto(
    val kind: String? = null,
    val kinds: List<String> = emptyList(),
    val status: String? = null,
    val consumed: Boolean? = null,
    @SerialName("release_year") val releaseYear: Int? = null,
    val creator: String? = null,
    @SerialName("creator_contains") val creatorContains: String? = null,
)

data class CatalogEntryItem(
    val id: String,
    val kind: EntryKind,
    val title: String,
    val creators: List<String>,
    val url: String?,
    val publishedAt: String?,
    val releaseYear: Int?,
    val summary: String?,
    val thumbnailUrl: String?,
    val identifiers: List<EntryIdentifierDto>,
    val metadataJson: String = "{}",
) {
    val primaryCreator: String
        get() = creators.firstOrNull().orEmpty()

    val subtitleLine: String
        get() = buildList {
            val cleanCreators = creators.map(::stripInlineMathDelimiters).filter { it.isNotEmpty() }
            if (cleanCreators.isNotEmpty()) add(cleanCreators.joinToString(", "))
            if (releaseYear != null && releaseYear > 0) add(releaseYear.toString())
        }
            .joinToString(" · ")
}

data class AlbumTrackItem(
    val disc: Int,
    val number: Int,
    val title: String,
    val durationMs: Long? = null,
    val artists: List<String> = emptyList(),
    val spotifyUri: String? = null,
)

data class DiscographyAlbumItem(
    val title: String,
    val releaseYear: Int? = null,
    val thumbnailUrl: String? = null,
    val appleMusicId: String? = null,
    val releaseType: String = "album",
)

data class MusicTrackLaunchRequest(
    val trackTitle: String,
    val albumTitle: String,
    val artist: String,
    val spotifyUri: String? = null,
)

data class RankedCatalogEntry(
    val entry: CatalogEntryItem,
    val rank: Int,
    val mean: Double,
    val variance: Double,
    val scoreOutOfTen: Double,
    val tier: Char?,
    val addedAt: String? = null,
    val isUnranked: Boolean = false,
)

enum class WantQueueSort(val shortLabel: String, val menuLabel: String) {
    RECENTLY_ADDED(shortLabel = "Recent", menuLabel = "Recently added"),
    PRIORITY(shortLabel = "Priority", menuLabel = "Priority rank"),
    NEWEST_PUBLISHED(shortLabel = "Published", menuLabel = "Newest published"),
    TITLE_ASC(shortLabel = "Title", menuLabel = "Title A–Z"),
}

data class CatalogThumbnailPreview(
    val thumbnailUrl: String,
    val kind: EntryKind,
)

data class CatalogListSummary(
    val collectionId: String,
    val slug: String,
    val title: String,
    val isDynamic: Boolean,
    val role: CollectionRole,
    val entryCount: Int,
    val isPriorityScoped: Boolean,
    val singleRuleKind: EntryKind? = null,
    val hasGenerator: Boolean = false,
    val generatorEnabled: Boolean = false,
    val poolCompletedCount: Int = 0,
    val poolTotalCount: Int = 0,
    val poolRemainingCount: Int = 0,
    val previewThumbnails: List<CatalogThumbnailPreview> = emptyList(),
)

data class GlobalTierIndex(
    val tierByComparedEntryId: Map<String, Char> = emptyMap(),
    val defaultTierByKind: Map<EntryKind, Char> = emptyMap(),
) {
    fun tierForConsumed(entryId: String, kind: EntryKind): Char? =
        tierByComparedEntryId[entryId] ?: defaultTierByKind[kind]
}

data class CatalogListAppearance(
    val collectionId: String,
    val title: String,
    val rank: Int?,
    val totalCount: Int,
    val tier: Char?,
    val isDynamic: Boolean,
    val scoreOutOfTen: Double? = null,
)

data class ArtistLibraryAlbum(
    val entry: CatalogEntryItem,
    val tier: Char?,
)

data class ProvisionalFocusRank(
    val rank: Int,
    val totalCount: Int,
    val tier: Char?,
    val comparedCount: Int = totalCount,
    val isCompared: Boolean = true,
)

data class RankClusterSelection(
    val candidates: List<RankClusterCandidate>,
    val settlementReason: EpRankingEngine.FocusedSettlementReason? = null,
)

data class FocusedRankSessionConfig(
    val roundCap: Int = 0,
    val minRoundsBeforeSettle: Int = 0,
    val bypassSettlement: Boolean = false,
    val sessionFacedIds: List<String> = emptyList(),
)

sealed interface DiaryKindFilter {
    data object DefaultNonSong : DiaryKindFilter

    data object All : DiaryKindFilter

    data class Only(val kind: EntryKind) : DiaryKindFilter
}

data class CatalogCollectionPageResult(
    val collectionId: String,
    val entries: List<RankedCatalogEntry> = emptyList(),
    val totalCount: Int = 0,
    val allTotalCount: Int = totalCount,
    val filteredTotalCount: Int = totalCount,
    val statusFilter: ListStatusFilter = ListStatusFilter.ALL,
    val defaultStatusFilter: ListStatusFilter = ListStatusFilter.ALL,
    val tierCounts: Map<Char, Int> = emptyMap(),
    val kindCounts: List<Pair<EntryKind, Int>> = emptyList(),
    val hasMore: Boolean = false,
)

data class CatalogEntryDetailResult(
    val entry: CatalogEntryItem,
    val appearances: List<CatalogListAppearance> = emptyList(),
    val matchingArtistId: String? = null,
    val artistLibraryAlbums: List<ArtistLibraryAlbum> = emptyList(),
    val albumChildSongs: List<CatalogEntryItem> = emptyList(),
    val isStarred: Boolean = false,
    val isInWantQueue: Boolean = false,
    val previousEntryTitle: String? = null,
)

data class CatalogSearchEntryMatch(
    val entry: CatalogEntryItem,
    val tier: Char? = null,
)

data class CatalogSearchPageResult(
    val matches: List<CatalogSearchEntryMatch> = emptyList(),
    val totalCount: Int = 0,
    val hasMore: Boolean = false,
)

data class DiaryEntryItem(
    val id: String,
    val entryId: String,
    val kind: EntryKind,
    val title: String,
    val creators: List<String>,
    val releaseYear: Int?,
    val ts: String,
    val monthKey: String,
    val dateLabel: String,
    val status: ConsumptionStatus,
    val notes: String?,
    val tier: Char?,
    val thumbnailUrl: String? = null,
    val url: String? = null,
)

data class DiaryPageResult(
    val entries: List<DiaryEntryItem> = emptyList(),
    val availableYears: List<String> = emptyList(),
    val nonSongKindCounts: List<Pair<EntryKind, Int>> = emptyList(),
    val hasSongLogs: Boolean = false,
    val kindFilter: DiaryKindFilter = DiaryKindFilter.DefaultNonSong,
    val totalFilteredCount: Int = 0,
    val hasAnyEntries: Boolean = false,
    val effectiveYear: String? = null,
    val hasMore: Boolean = false,
)

data class EntryDiaryLogsResult(
    val entryId: String,
    val logs: List<DiaryEntryItem> = emptyList(),
    val totalCount: Int = 0,
    val hasMore: Boolean = false,
)

data class CollectionGeneratorState(
    val collectionId: String,
    val collectionTitle: String,
    val enabled: Boolean = false,
    val currentDraw: CollectionDrawSnapshot? = null,
    val consumedCount: Int = 0,
    val abandonedCount: Int = 0,
    val totalCount: Int = 0,
) {
    val completedCount: Int
        get() = consumedCount + abandonedCount
}

data class CatalogSnapshot(
    val lists: List<CatalogListSummary> = emptyList(),
    val wantQueues: List<CatalogListSummary> = emptyList(),
    val recentDiaryEntries: List<DiaryEntryItem> = emptyList(),
    val activeStartedEntries: List<DiaryEntryItem> = emptyList(),
    val totalDiaryCount: Int = recentDiaryEntries.size,
    val consumedCount: Int = 0,
    val globalTiers: GlobalTierIndex = GlobalTierIndex(),
    val generators: List<CollectionGeneratorState> = emptyList(),
    val wantToReadPreview: List<RankedCatalogEntry> = emptyList(),
    val wantToReadEntryIds: Set<String> = wantToReadPreview.mapTo(HashSet()) { it.entry.id },
    val starredEntryIds: Set<String> = emptySet(),
    val wantEntryIds: Set<String> = wantToReadEntryIds,
) {
    val wantItemCount: Int
        get() = wantQueues.sumOf { it.entryCount }
}

fun CatalogSnapshot.generatorFor(collectionId: String): CollectionGeneratorState? =
    generators.firstOrNull {
        it.collectionId == collectionId
    }

data class UpsertCatalogEntryInput(
    val id: String? = null,
    val kind: EntryKind,
    val title: String,
    val creators: List<String> = emptyList(),
    val url: String? = null,
    val publishedAt: String? = null,
    val releaseYear: Int? = null,
    val summary: String? = null,
    val thumbnailUrl: String? = null,
    val metadataJson: String = "{}",
    val identifiers: List<EntryIdentifierDto> = emptyList(),
)

data class UpdateCatalogEntryInput(
    val kind: EntryKind? = null,
    val title: String? = null,
    val creators: List<String>? = null,
    val url: String? = null,
    val clearUrl: Boolean = false,
    val publishedAt: String? = null,
    val clearPublishedAt: Boolean = false,
    val releaseYear: Int? = null,
    val clearReleaseYear: Boolean = false,
    val summary: String? = null,
    val clearSummary: Boolean = false,
    val thumbnailUrl: String? = null,
    val clearThumbnailUrl: Boolean = false,
    val doi: String? = null,
    val clearDoi: Boolean = false,
    val arxivId: String? = null,
    val clearArxivId: Boolean = false,
    val isbn: String? = null,
    val clearIsbn: Boolean = false,
)

data class RankSettlementSummary(
    val entryId: String,
    val title: String,
    val collectionTitle: String,
    val rank: Int,
    val totalCount: Int,
    val tier: Char?,
    val scoreOutOfTen: Double? = null,
    val subtitle: String = "",
    val thumbnailUrl: String? = null,
    val neighbors: List<RankedCatalogEntry> = emptyList(),
    val url: String? = null,
    val comparedCount: Int = totalCount,
    val isCompared: Boolean = true,
    val kind: EntryKind = EntryKind.ARTICLE,
)

data class CollectionDrawStepResult(
    val entryId: String,
    val collectionId: String,
    val collectionTitle: String,
    val nextDraw: CollectionDrawSnapshot?,
)

data class CollectionRankMeta(
    val collectionId: String,
    val slug: String,
    val title: String,
    val scopeCollectionId: String?,
    val memberCount: Int = 0,
    val isMixedKindManualList: Boolean = false,
)

data class MoveCollectionEntryResult(
    val fromCollectionId: String,
    val fromCollectionTitle: String,
    val toCollectionId: String,
    val toCollectionTitle: String,
    val entryId: String,
    val removedFromSource: Boolean,
    val alreadyInTarget: Boolean,
)

internal fun isGeneratorEligible(spec: CollectionSpecEntity): Boolean =
    spec.collectionId != STARRED_COLLECTION_ID &&
        !spec.isDynamic &&
        CollectionRole.fromWireValue(spec.role) == CollectionRole.LIST

internal fun normalizeIdentifierValue(
    kind: EntryKind,
    scheme: String,
    rawValue: String,
): String = normalizeIdentifierValueRaw(kind.wireValue, scheme, rawValue)

internal fun chooseDeterministicEntryId(
    explicitId: String?,
    kind: EntryKind,
    title: String,
    creators: List<String>,
    identifiers: List<EntryIdentifierDto>,
): String =
    chooseDeterministicEntryIdRaw(
        explicitId = explicitId,
        kindWireValue = kind.wireValue,
        title = title,
        creators = creators,
        identifiers = identifiers.map { it.scheme to it.value },
    )
