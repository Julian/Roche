package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.SCHEME_SPOTIFY
import com.grayvines.roche.core.parseMetadataJsonObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal const val MAX_ALBUM_CHILD_SONGS = 120
private const val SPOTIFY_TRACK_URI_PREFIX = "spotify:track:"
private const val MAX_SPOTIFY_ENTITY_TOKEN_LEN = 64
private const val KEY_DISC_NUMBER = "disc_number"
private const val KEY_TRACK_NUMBER = "track_number"
private const val KEY_DURATION_MS = "duration_ms"
private const val KEY_PREFERRED_SPOTIFY_URI = "preferred_spotify_uri"

private data class IndexedChildSong(
    val song: CatalogEntryItem,
    val spotifyUris: List<String>,
    val normalizedTitleKey: String,
    val explicitDisc: Int?,
    val explicitNumber: Int?,
    val durationMs: Long?,
)

private data class ChildSongOrderRow(
    val disc: Int,
    val explicitNumber: Int?,
    val originalIndex: Int,
    val song: CatalogEntryItem,
    val durationMs: Long?,
    val spotifyUri: String?,
)

/**
 * Resolves an album's display tracklist, preferring enriched `metadata.tracks` (backfilling any
 * missing duration or Spotify track URI from matching owned child `Song` entries) and falling back
 * to owned child `Song` entries when `metadata.tracks` has not yet been enriched.
 */
internal fun resolveAlbumTracks(
    metadataJson: String,
    childSongs: List<CatalogEntryItem>,
): List<AlbumTrackItem> {
    val metaTracks = extractAlbumTracks(metadataJson)
    if (metaTracks.isNotEmpty()) {
        return mergeMetaTracksWithChildSongs(metaTracks, childSongs)
    }
    if (childSongs.isEmpty()) return emptyList()
    return buildTracksFromChildSongs(childSongs)
}

private fun mergeMetaTracksWithChildSongs(
    metaTracks: List<AlbumTrackItem>,
    childSongs: List<CatalogEntryItem>,
): List<AlbumTrackItem> {
    if (childSongs.isEmpty()) return metaTracks
    val indexed = childSongs.map(::indexChildSong)
    val trackNormKeys = metaTracks.map { normalizeDiscographyTitleKey(it.title) }
    val assigned = IntArray(metaTracks.size) { -1 }
    val used = BooleanArray(indexed.size)

    // Pass 1: exact Spotify track URI match across all tracks.
    assignChildSongTier(metaTracks, indexed, assigned, used) { track, child ->
        track.spotifyUri != null && track.spotifyUri in child.spotifyUris
    }
    // Pass 2: exact case-insensitive title match (explicit disc+track, then disc, then any).
    assignTitleTiers(
        metaTracks = metaTracks,
        indexed = indexed,
        assigned = assigned,
        used = used,
        titleMatches = { _, track, child ->
            child.song.title.trim().equals(track.title.trim(), ignoreCase = true)
        },
    )
    // Pass 3: normalized title match (explicit disc+track, then disc, then any).
    assignTitleTiers(
        metaTracks = metaTracks,
        indexed = indexed,
        assigned = assigned,
        used = used,
        titleMatches = { trackIdx, _, child ->
            val key = trackNormKeys[trackIdx]
            key.isNotEmpty() && child.normalizedTitleKey == key
        },
    )

    return metaTracks.mapIndexed { trackIdx, track ->
        val childIdx = assigned[trackIdx]
        if (childIdx < 0) {
            track
        } else {
            val child = indexed[childIdx]
            track.copy(
                durationMs = track.durationMs ?: child.durationMs,
                spotifyUri = track.spotifyUri ?: child.spotifyUris.firstOrNull(),
            )
        }
    }
}

private fun assignTitleTiers(
    metaTracks: List<AlbumTrackItem>,
    indexed: List<IndexedChildSong>,
    assigned: IntArray,
    used: BooleanArray,
    titleMatches: (trackIdx: Int, track: AlbumTrackItem, child: IndexedChildSong) -> Boolean,
) {
    assignIndexedTier(metaTracks, indexed, assigned, used) { idx, track, child ->
        titleMatches(idx, track, child) &&
            child.explicitDisc == track.disc &&
            child.explicitNumber == track.number
    }
    assignIndexedTier(metaTracks, indexed, assigned, used) { idx, track, child ->
        titleMatches(idx, track, child) && child.explicitDisc == track.disc
    }
    assignIndexedTier(metaTracks, indexed, assigned, used, titleMatches)
}

private fun assignChildSongTier(
    metaTracks: List<AlbumTrackItem>,
    indexed: List<IndexedChildSong>,
    assigned: IntArray,
    used: BooleanArray,
    matches: (track: AlbumTrackItem, child: IndexedChildSong) -> Boolean,
) {
    assignIndexedTier(metaTracks, indexed, assigned, used) { _, track, child ->
        matches(track, child)
    }
}

private fun assignIndexedTier(
    metaTracks: List<AlbumTrackItem>,
    indexed: List<IndexedChildSong>,
    assigned: IntArray,
    used: BooleanArray,
    matches: (trackIdx: Int, track: AlbumTrackItem, child: IndexedChildSong) -> Boolean,
) {
    for (trackIdx in metaTracks.indices) {
        if (assigned[trackIdx] >= 0) continue
        val track = metaTracks[trackIdx]
        val childIdx =
            indexed.indices.firstOrNull { idx ->
                !used[idx] && matches(trackIdx, track, indexed[idx])
            }
        if (childIdx != null) {
            assigned[trackIdx] = childIdx
            used[childIdx] = true
        }
    }
}

private fun indexChildSong(song: CatalogEntryItem): IndexedChildSong {
    val metaObj = parseMetadataJsonObject(song.metadataJson)
    return IndexedChildSong(
        song = song,
        spotifyUris = extractChildSongSpotifyUris(song, metaObj),
        normalizedTitleKey = normalizeDiscographyTitleKey(song.title),
        explicitDisc = extractPositiveInt(metaObj, KEY_DISC_NUMBER),
        explicitNumber = extractPositiveInt(metaObj, KEY_TRACK_NUMBER),
        durationMs = extractPositiveLong(metaObj, KEY_DURATION_MS),
    )
}

private fun buildTracksFromChildSongs(childSongs: List<CatalogEntryItem>): List<AlbumTrackItem> {
    val rows = childSongs.mapIndexed { idx, song ->
        val metaObj = parseMetadataJsonObject(song.metadataJson)
        val disc = extractPositiveInt(metaObj, KEY_DISC_NUMBER) ?: 1
        val explicitNumber = extractPositiveInt(metaObj, KEY_TRACK_NUMBER)
        val durationMs = extractPositiveLong(metaObj, KEY_DURATION_MS)
        val spotifyUri = extractChildSongSpotifyUris(song, metaObj).firstOrNull()
        ChildSongOrderRow(
            disc = disc,
            explicitNumber = explicitNumber,
            originalIndex = idx,
            song = song,
            durationMs = durationMs,
            spotifyUri = spotifyUri,
        )
    }
    val hasExplicitOrdering = rows.any { it.disc > 1 || it.explicitNumber != null }
    val ordered =
        if (hasExplicitOrdering) {
            rows.sortedWith(
                compareBy<ChildSongOrderRow> { it.disc }
                    .thenBy { it.explicitNumber ?: Int.MAX_VALUE }
                    .thenBy { it.originalIndex }
            )
        } else {
            rows
        }
    var currentDisc = 0
    var nextNum = 1
    return ordered.take(MAX_ALBUM_CHILD_SONGS).map { row ->
        if (row.disc != currentDisc) {
            currentDisc = row.disc
            nextNum = 1
        }
        val number =
            if (row.explicitNumber != null) {
                nextNum = maxOf(nextNum, row.explicitNumber + 1)
                row.explicitNumber
            } else {
                val assigned = nextNum
                nextNum += 1
                assigned
            }
        AlbumTrackItem(
            disc = row.disc,
            number = number,
            title = row.song.title,
            durationMs = row.durationMs,
            artists = row.song.creators,
            spotifyUri = row.spotifyUri,
        )
    }
}

private fun extractChildSongSpotifyUris(
    song: CatalogEntryItem,
    metaObj: JsonObject?,
): List<String> {
    val attached =
        song.identifiers
            .asSequence()
            .filter { it.scheme.equals(SCHEME_SPOTIFY, ignoreCase = true) }
            .mapNotNull { canonicalSpotifyTrackUri(it.value) }
            .distinct()
            .toMutableList()
    val preferred =
        (metaObj?.get(KEY_PREFERRED_SPOTIFY_URI) as? JsonPrimitive)
            ?.contentOrNull
            ?.let(::canonicalSpotifyTrackUri)
    if (preferred != null) {
        val attachedIdx = attached.indexOf(preferred)
        if (attachedIdx > 0) {
            attached.removeAt(attachedIdx)
            attached.add(0, preferred)
        } else if (attachedIdx < 0) {
            // Unattached preferred_spotify_uri is kept only after attached identifiers so a stale
            // preference never overrides attached entry_identifiers.
            attached.add(preferred)
        }
    }
    return attached
}

private fun canonicalSpotifyTrackUri(raw: String): String? {
    val trimmed = raw.trim()
    if (!trimmed.startsWith(SPOTIFY_TRACK_URI_PREFIX)) return null
    val id = trimmed.removePrefix(SPOTIFY_TRACK_URI_PREFIX)
    val isValidId =
        id.length in 1..MAX_SPOTIFY_ENTITY_TOKEN_LEN &&
            id.all { it in '0'..'9' || it in 'a'..'z' || it in 'A'..'Z' }
    return if (isValidId) trimmed else null
}

private fun extractPositiveInt(metaObj: JsonObject?, key: String): Int? =
    (metaObj?.get(key) as? JsonPrimitive)?.contentOrNull?.toIntOrNull()?.takeIf { it > 0 }

private fun extractPositiveLong(metaObj: JsonObject?, key: String): Long? =
    (metaObj?.get(key) as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.takeIf { it > 0L }
