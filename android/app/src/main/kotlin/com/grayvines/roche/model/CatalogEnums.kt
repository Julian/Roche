package com.grayvines.roche.model

import com.grayvines.roche.core.SCHEME_HACKER_NEWS
import com.grayvines.roche.core.WANT_TO_READ_TITLE
import java.util.Locale
import kotlinx.serialization.Serializable

enum class EntryKind(
    val wireValue: String,
    val displayLabel: String,
    val systemListSlug: String,
    val systemListTitle: String,
) {
    MOVIE("movie", "Movie", "movies", "Movies"),
    TV("tv", "TV", "tv", "TV"),
    ALBUM("album", "Album", "albums", "Albums"),
    ARTIST("artist", "Artist", "artists", "Artists"),
    SONG("song", "Song", "songs", "Songs"),
    BOOK("book", "Book", "books", "Books"),
    PODCAST("podcast", "Podcast Show", "podcasts", "Podcasts"),
    PODCAST_EPISODE(
        "podcast_episode",
        "Podcast Episode",
        "podcast_episodes",
        "Podcast Episodes",
    ),
    GAME("game", "Game", "games", "Games"),
    ARTICLE("article", "Article", "articles", "Articles"),
    PAPER("paper", "Paper", "papers", "Papers"),
    VIDEO("video", "Video", "videos", "Videos"),
    CHANNEL("channel", "Channel", "channels", "Channels"),
    PUBLICATION("publication", "Publication", "publications", "Publications"),
    COLLECTION("collection", "Collection", "collections", "Collections");

    val isDiaryVisibleKind: Boolean
        get() = this != ARTIST && this != PODCAST && this != PUBLICATION && this != CHANNEL

    val isReaderOpenable: Boolean
        get() = this == ARTICLE || this == PAPER || this == VIDEO || this == PODCAST_EPISODE

    val supportsCatalogAutoEnrich: Boolean
        get() =
            this == ARTIST ||
                this == ALBUM ||
                this == BOOK ||
                this == MOVIE ||
                this == TV ||
                this == GAME ||
                this == PAPER

    val defaultWantQueueTitle: String
        get() =
            if (this == ARTICLE || this == PAPER) WANT_TO_READ_TITLE else "Want: $systemListTitle"

    companion object {
        val quickLogKinds: List<EntryKind> =
            listOf(ALBUM, MOVIE, BOOK, TV, GAME, SONG, ARTICLE, PAPER, VIDEO, PODCAST_EPISODE)

        val shareCatalogKinds: List<EntryKind> =
            listOf(BOOK, MOVIE, TV, ALBUM, GAME, SONG, ARTICLE, PAPER, VIDEO, PODCAST_EPISODE)

        val loggableKinds: List<EntryKind> = quickLogKinds + listOf(PODCAST)

        val systemDynamicKinds: List<EntryKind> =
            listOf(
                MOVIE,
                TV,
                ARTIST,
                ALBUM,
                SONG,
                BOOK,
                PODCAST,
                PODCAST_EPISODE,
                GAME,
                ARTICLE,
                PAPER,
                VIDEO,
                CHANNEL,
                PUBLICATION,
            )

        fun fromWireValue(raw: String?): EntryKind = fromWireValueOrNull(raw) ?: ARTICLE

        fun fromWireValueOrNull(raw: String?): EntryKind? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return entries.firstOrNull { it.wireValue.equals(trimmed, ignoreCase = true) }
        }

        fun fromFlexibleAlias(raw: String?): EntryKind? {
            val norm =
                raw?.trim()?.lowercase(Locale.ROOT)?.replace('-', '_')?.takeIf { it.isNotEmpty() }
                    ?: return null
            val direct = entries.firstOrNull {
                it.wireValue == norm ||
                    it.systemListSlug == norm ||
                    it.displayLabel.lowercase(Locale.ROOT).replace(' ', '_') == norm
            }
            return direct
                ?: when (norm) {
                    "film",
                    "films" -> MOVIE
                    "show",
                    "shows",
                    "series" -> TV
                    "track",
                    "tracks" -> SONG
                    "episode",
                    "episodes" -> PODCAST_EPISODE
                    "blog",
                    "blogs" -> PUBLICATION
                    "list",
                    "lists" -> COLLECTION
                    else -> null
                }
        }

        fun inferForCollectionMeta(slug: String?, title: String?): EntryKind? =
            listOfNotNull(slug, title).firstNotNullOfOrNull(::inferKindFromCollectionToken)

        fun inferQuickLogKindForCollectionMeta(slug: String?, title: String?): EntryKind? =
            inferForCollectionMeta(slug, title)?.takeIf { it in quickLogKinds }

        private fun inferKindFromCollectionToken(raw: String): EntryKind? {
            val normalized = raw.trim().lowercase(Locale.ROOT).replace('-', '_').replace(' ', '_')
            val stripped =
                normalized
                    .removePrefix("want:")
                    .trimStart('_', ' ')
                    .removePrefix("want_to_")
                    .removePrefix("want_")
                    .trim('_', ' ')
            return when (stripped) {
                "watch",
                "to_watch" -> MOVIE
                "listen",
                "to_listen" -> ALBUM
                "play",
                "to_play" -> GAME
                "read_books" -> BOOK
                "read",
                "to_read" -> ARTICLE
                else -> fromFlexibleAlias(stripped) ?: fromFlexibleAlias(normalized)
            }
        }
    }
}

enum class ListStatusFilter(
    val wireValue: String,
    val displayLabel: String,
    val includeNew: Boolean,
    val includeStarted: Boolean,
    val includeFinished: Boolean,
) {
    ENGAGED(
        wireValue = "engaged",
        displayLabel = "Started & Finished",
        includeNew = false,
        includeStarted = true,
        includeFinished = true,
    ),
    CONSUMED(
        wireValue = ConsumptionStatus.CONSUMED.wireValue,
        displayLabel = ConsumptionStatus.CONSUMED.displayLabel,
        includeNew = false,
        includeStarted = false,
        includeFinished = true,
    ),
    STARTED(
        wireValue = ConsumptionStatus.STARTED.wireValue,
        displayLabel = ConsumptionStatus.STARTED.displayLabel,
        includeNew = false,
        includeStarted = true,
        includeFinished = false,
    ),
    ALL(
        wireValue = "all",
        displayLabel = "All",
        includeNew = true,
        includeStarted = true,
        includeFinished = true,
    ),
    UNENGAGED(
        wireValue = "unengaged",
        displayLabel = "New",
        includeNew = true,
        includeStarted = false,
        includeFinished = false,
    ),
    NOT_FINISHED(
        wireValue = "not_finished",
        displayLabel = "New & Started",
        includeNew = true,
        includeStarted = true,
        includeFinished = false,
    ),
    NEW_OR_FINISHED(
        wireValue = "new_or_finished",
        displayLabel = "New & Finished",
        includeNew = true,
        includeStarted = false,
        includeFinished = true,
    );

    /**
     * Filter to apply to the engaged/ranked pool when a list's default pool is [ENGAGED]. Returns
     * `null` when neither Started nor Finished is selected (i.e. [UNENGAGED] only).
     */
    fun engagedPoolFilter(): ListStatusFilter? =
        when {
            includeStarted && includeFinished -> ENGAGED
            includeStarted -> STARTED
            includeFinished -> CONSUMED
            else -> null
        }

    companion object {
        private const val BIT_NEW = 4
        private const val BIT_STARTED = 2
        private const val BIT_FINISHED = 1

        fun fromSelection(
            includeNew: Boolean,
            includeStarted: Boolean,
            includeFinished: Boolean,
            fallback: ListStatusFilter = ALL,
        ): ListStatusFilter {
            var mask = 0
            if (includeNew) {
                mask += BIT_NEW
            }
            if (includeStarted) {
                mask += BIT_STARTED
            }
            if (includeFinished) {
                mask += BIT_FINISHED
            }
            return when (mask) {
                BIT_NEW + BIT_STARTED + BIT_FINISHED -> ALL
                BIT_STARTED + BIT_FINISHED -> ENGAGED
                BIT_FINISHED -> CONSUMED
                BIT_STARTED -> STARTED
                BIT_NEW -> UNENGAGED
                BIT_NEW + BIT_STARTED -> NOT_FINISHED
                BIT_NEW + BIT_FINISHED -> NEW_OR_FINISHED
                else -> fallback
            }
        }

        fun fromWireValueOrNull(raw: String?): ListStatusFilter? {
            val clean = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
            return when (clean) {
                ENGAGED.wireValue,
                "active" -> ENGAGED
                CONSUMED.wireValue,
                "finished" -> CONSUMED
                STARTED.wireValue -> STARTED
                ALL.wireValue -> ALL
                UNENGAGED.wireValue,
                "new" -> UNENGAGED
                NOT_FINISHED.wireValue -> NOT_FINISHED
                NEW_OR_FINISHED.wireValue -> NEW_OR_FINISHED
                else -> null
            }
        }
    }
}

enum class CollectionRole(val wireValue: String) {
    LIST("list"),
    WANT("want"),
    SYSTEM("system"),
    TAG("tag"),
    FEED("feed");

    companion object {
        fun fromWireValue(raw: String?): CollectionRole =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: LIST
    }
}

enum class ConsumptionStatus(val wireValue: String, val displayLabel: String) {
    STARTED("started", "Started"),
    CONSUMED("consumed", "Finished"),
    ABANDONED("abandoned", "Skipped");

    companion object {
        fun fromWireValue(raw: String?): ConsumptionStatus = fromWireValueOrNull(raw) ?: CONSUMED

        fun fromWireValueOrNull(raw: String?): ConsumptionStatus? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return entries.firstOrNull { it.wireValue.equals(trimmed, ignoreCase = true) }
        }
    }
}

@Serializable
data class EntryIdentifierDto(
    val scheme: String,
    val value: String,
)

enum class BoardAdapterType(
    val wireValue: String,
    val displayLabel: String,
) {
    HACKER_NEWS(SCHEME_HACKER_NEWS, "Hacker News");

    companion object {
        fun fromWireValue(raw: String?): BoardAdapterType? {
            val clean = raw?.trim()?.lowercase(Locale.ROOT)?.replace('-', '_') ?: return null
            return entries.firstOrNull { it.wireValue == clean }
        }
    }
}

enum class BoardOrderMode(
    val wireValue: String,
    val displayLabel: String,
) {
    RANKED("ranked", "Ranked"),
    CHRONOLOGICAL("chronological", "Chronological");

    companion object {
        fun fromWireValue(raw: String?): BoardOrderMode =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: RANKED
    }
}
