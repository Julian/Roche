package com.grayvines.roche.ui.catalog

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.isEntryUserEdited
import com.grayvines.roche.core.isPlaceholderEntryTitle
import com.grayvines.roche.core.normalizeIsbn
import com.grayvines.roche.core.parseMetadataJsonObject
import com.grayvines.roche.core.sanitizePublicHttpUrl
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.extractAlbumTracks
import com.grayvines.roche.data.catalog.extractArtistDiscography
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.hasValidArtworkUrl
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import java.net.URI
import java.util.Locale
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

private const val METADATA_KEY_MEDIA_ART_ATTEMPTED_AT = "media_art_attempted_at"
private const val METADATA_KEY_DISCOGRAPHY_VERSION = "discography_version"
private const val CURRENT_DISCOGRAPHY_VERSION = 2L
private const val VARIOUS_ARTISTS_LABEL = "various artists"
private val SPOTIFY_WEB_HOSTS = setOf("open.spotify.com", "play.spotify.com")
private val APPLE_MUSIC_HOSTS = setOf("music.apple.com", "geo.music.apple.com", "itunes.apple.com")

internal val AUTO_ENRICH_SUPPORTED_KINDS: Set<EntryKind> =
    EntryKind.entries.filterTo(linkedSetOf()) { it.supportsCatalogAutoEnrich }

private fun CatalogEntryItem.identifierValue(scheme: String): String? =
    identifiers
        .firstOrNull { it.scheme.equals(scheme, ignoreCase = true) }
        ?.value
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

internal fun hasDocumentEnrichmentSource(entry: CatalogEntryItem): Boolean =
    !entry.url.isNullOrBlank() ||
        entry.identifierValue("doi") != null ||
        entry.identifierValue("arxiv") != null

private fun hasDoiOrArxivIdentifier(entry: CatalogEntryItem): Boolean =
    entry.identifierValue("doi") != null || entry.identifierValue("arxiv") != null

internal fun hasArtistEnrichmentSource(entry: CatalogEntryItem): Boolean {
    if (entry.kind != EntryKind.ARTIST) return false
    val cleanTitle = entry.title.trim()
    return cleanTitle.isNotEmpty() && !cleanTitle.equals(VARIOUS_ARTISTS_LABEL, ignoreCase = true)
}

private fun hasAlbumUrlOnHosts(rawUrl: String?, allowedHosts: Set<String>): Boolean {
    val parsed =
        rawUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { URI(it) }.getOrNull() }
    val scheme = parsed?.scheme?.lowercase(Locale.ROOT)
    val host = parsed?.host?.lowercase(Locale.ROOT)?.trimEnd('.')
    val path = parsed?.rawPath.orEmpty().lowercase(Locale.ROOT)
    val validScheme = scheme == "http" || scheme == "https"
    val afterAlbum = path.substringAfter("/album/", missingDelimiterValue = "").trim('/')
    return validScheme && host != null && host in allowedHosts && afterAlbum.isNotEmpty()
}

internal fun hasAlbumEnrichmentSource(entry: CatalogEntryItem): Boolean {
    if (entry.kind != EntryKind.ALBUM) return false
    val hasSearchableIdentity =
        entry.title.trim().isNotEmpty() &&
            entry.creators.any { creator ->
                val clean = creator.trim()
                clean.isNotEmpty() && !clean.equals(VARIOUS_ARTISTS_LABEL, ignoreCase = true)
            }
    val hasMusicLink =
        entry.identifierValue("spotify") != null ||
            entry.identifierValue("apple_music") != null ||
            hasAlbumUrlOnHosts(entry.url, SPOTIFY_WEB_HOSTS) ||
            hasAlbumUrlOnHosts(entry.url, APPLE_MUSIC_HOSTS)
    return hasSearchableIdentity || hasMusicLink
}

internal fun hasValidWikipediaIdentifier(raw: String?): Boolean {
    val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    return if ("://" in clean) {
        hasValidWikipediaUrl(clean)
    } else {
        clean != "." && clean != ".." && '/' !in clean
    }
}

private fun hasValidWikipediaUrl(clean: String): Boolean {
    val parsed = runCatching { URI(clean) }.getOrNull() ?: return false
    val scheme = parsed.scheme?.lowercase(Locale.ROOT)
    val host = parsed.host?.lowercase(Locale.ROOT)?.trimEnd('.')
    val validScheme = scheme == "http" || scheme == "https"
    val validHost = host != null && (host == "wikipedia.org" || host.endsWith(".wikipedia.org"))
    val rawPath = parsed.rawPath.orEmpty()
    val slug = rawPath.removePrefix("/wiki/").trim('/')
    val validSlug = rawPath.startsWith("/wiki/") && slug.isNotEmpty() && slug != "." && slug != ".."
    return validScheme && validHost && validSlug
}

internal fun hasMediaArtEnrichmentSource(entry: CatalogEntryItem): Boolean {
    val supportedKind =
        entry.kind == EntryKind.BOOK ||
            entry.kind == EntryKind.MOVIE ||
            entry.kind == EntryKind.TV ||
            entry.kind == EntryKind.GAME
    return supportedKind &&
        (entry.title.trim().isNotEmpty() ||
            entry.identifierValue("isbn")?.let(::normalizeIsbn) != null ||
            hasValidWikipediaIdentifier(entry.identifierValue("wikipedia")))
}

internal fun canRefreshCatalogMetadata(
    entry: CatalogEntryItem,
    hasBearerToken: Boolean,
): Boolean =
    when (entry.kind) {
        EntryKind.ARTIST -> hasBearerToken && hasArtistEnrichmentSource(entry)
        EntryKind.ALBUM -> hasBearerToken && hasAlbumEnrichmentSource(entry)
        EntryKind.PAPER,
        EntryKind.ARTICLE -> hasDocumentEnrichmentSource(entry)
        EntryKind.BOOK ->
            if (hasBearerToken) {
                hasDocumentEnrichmentSource(entry) || hasMediaArtEnrichmentSource(entry)
            } else {
                hasDocumentEnrichmentSource(entry)
            }
        EntryKind.MOVIE,
        EntryKind.TV,
        EntryKind.GAME -> hasBearerToken && hasMediaArtEnrichmentSource(entry)
        else -> false
    }

internal fun hasMediaArtAttemptStamp(metadataJson: String?): Boolean {
    val obj = parseMetadataJsonObject(metadataJson) ?: return false
    return (obj[METADATA_KEY_MEDIA_ART_ATTEMPTED_AT] as? JsonPrimitive)
        ?.contentOrNull
        ?.isNotBlank() == true
}

private fun extractDiscographyVersion(metadataJson: String?): Long {
    val obj = parseMetadataJsonObject(metadataJson) ?: return 0L
    return (obj[METADATA_KEY_DISCOGRAPHY_VERSION] as? JsonPrimitive)?.longOrNull ?: 0L
}

internal fun shouldAutoEnrichCatalogEntry(
    entry: CatalogEntryItem,
    hasBearerToken: Boolean,
): Boolean {
    if (entry.kind !in AUTO_ENRICH_SUPPORTED_KINDS) return false
    if (!hasBearerToken && entry.kind != EntryKind.PAPER) return false
    return entryNeedsAutoEnrichment(entry)
}

/**
 * Returns `true` when an entry dealt into a ranking session lacks visual or identifying metadata
 * (artwork, artist summary, book/movie/tv/game cover, or paper/article metadata) that can be
 * fetched on demand.
 */
internal fun shouldAutoEnrichForRanking(
    entry: CatalogEntryItem,
    hasBearerToken: Boolean,
): Boolean {
    val missingArtwork = !hasValidArtworkUrl(entry.thumbnailUrl)
    val missingSummary = entry.summary.isNullOrBlank()
    return when (entry.kind) {
        EntryKind.ARTIST ->
            artistNeedsRankingEnrichment(entry, hasBearerToken, missingArtwork, missingSummary)
        EntryKind.ALBUM -> albumNeedsRankingEnrichment(entry, hasBearerToken, missingArtwork)
        EntryKind.BOOK ->
            bookNeedsRankingEnrichment(entry, hasBearerToken, missingArtwork, missingSummary)
        EntryKind.MOVIE,
        EntryKind.TV,
        EntryKind.GAME -> hasBearerToken && mediaArtNeedsAutoEnrichment(entry, missingArtwork)
        EntryKind.PAPER -> paperNeedsRankingEnrichment(entry, missingSummary)
        EntryKind.ARTICLE -> articleNeedsRankingEnrichment(entry, missingArtwork, missingSummary)
        else -> false
    }
}

private fun artistNeedsRankingEnrichment(
    entry: CatalogEntryItem,
    hasBearerToken: Boolean,
    missingArtwork: Boolean,
    missingSummary: Boolean,
): Boolean =
    hasBearerToken && hasArtistEnrichmentSource(entry) && (missingArtwork || missingSummary)

private fun albumNeedsRankingEnrichment(
    entry: CatalogEntryItem,
    hasBearerToken: Boolean,
    missingArtwork: Boolean,
): Boolean = hasBearerToken && hasAlbumEnrichmentSource(entry) && missingArtwork

private fun bookNeedsRankingEnrichment(
    entry: CatalogEntryItem,
    hasBearerToken: Boolean,
    missingArtwork: Boolean,
    missingSummary: Boolean,
): Boolean {
    if (isEntryUserEdited(entry.metadataJson) || hasMediaArtAttemptStamp(entry.metadataJson)) {
        return false
    }
    val needsMediaArt = hasBearerToken && hasMediaArtEnrichmentSource(entry) && missingArtwork
    val titlePlaceholder = isPlaceholderEntryTitle(entry.title, entry.url)
    val needsAcademicDoc =
        hasDoiOrArxivIdentifier(entry) &&
            (titlePlaceholder || missingSummary || entry.creators.isEmpty())
    return needsMediaArt || needsAcademicDoc
}

private fun paperNeedsRankingEnrichment(
    entry: CatalogEntryItem,
    missingSummary: Boolean,
): Boolean {
    if (isEntryUserEdited(entry.metadataJson) || !hasDocumentEnrichmentSource(entry)) return false
    val titlePlaceholder = isPlaceholderEntryTitle(entry.title, entry.url)
    return titlePlaceholder || missingSummary || entry.creators.isEmpty()
}

private fun articleNeedsRankingEnrichment(
    entry: CatalogEntryItem,
    missingArtwork: Boolean,
    missingSummary: Boolean,
): Boolean {
    if (isEntryUserEdited(entry.metadataJson)) return false
    val publicUrl = entry.url?.let(::sanitizePublicHttpUrl) ?: return false
    val titlePlaceholder = isPlaceholderEntryTitle(entry.title, publicUrl)
    return titlePlaceholder || missingArtwork && missingSummary
}

private fun entryNeedsAutoEnrichment(entry: CatalogEntryItem): Boolean {
    val missingArtwork = !hasValidArtworkUrl(entry.thumbnailUrl)
    val missingSummary = entry.summary.isNullOrBlank()
    return when (entry.kind) {
        EntryKind.ARTIST -> artistNeedsAutoEnrichment(entry, missingArtwork, missingSummary)
        EntryKind.ALBUM -> albumNeedsAutoEnrichment(entry, missingArtwork)
        EntryKind.PAPER -> paperNeedsAutoEnrichment(entry, missingSummary)
        EntryKind.BOOK -> bookNeedsAutoEnrichment(entry, missingArtwork, missingSummary)
        EntryKind.MOVIE,
        EntryKind.TV,
        EntryKind.GAME -> mediaArtNeedsAutoEnrichment(entry, missingArtwork)
        else -> false
    }
}

private fun artistNeedsAutoEnrichment(
    entry: CatalogEntryItem,
    missingArtwork: Boolean,
    missingSummary: Boolean,
): Boolean {
    if (!hasArtistEnrichmentSource(entry)) return false
    val needsDiscography =
        extractArtistDiscography(entry.metadataJson).isEmpty() ||
            extractDiscographyVersion(entry.metadataJson) < CURRENT_DISCOGRAPHY_VERSION
    val missingWikipedia = entry.identifierValue("wikipedia") == null
    return missingArtwork || missingSummary || needsDiscography || missingWikipedia
}

private fun albumNeedsAutoEnrichment(entry: CatalogEntryItem, missingArtwork: Boolean): Boolean =
    hasAlbumEnrichmentSource(entry) &&
        (missingArtwork || extractAlbumTracks(entry.metadataJson).isEmpty())

private fun paperNeedsAutoEnrichment(entry: CatalogEntryItem, missingSummary: Boolean): Boolean {
    if (isEntryUserEdited(entry.metadataJson) || !hasDocumentEnrichmentSource(entry)) return false
    val titlePlaceholder = isPlaceholderEntryTitle(entry.title, entry.url)
    val missingDate = entry.publishedAt.isNullOrBlank() && entry.releaseYear == null
    val missingBiblio = entry.creators.isEmpty() && (missingSummary || missingDate)
    return titlePlaceholder || missingBiblio
}

private fun mediaArtNeedsAutoEnrichment(entry: CatalogEntryItem, missingArtwork: Boolean): Boolean =
    !isEntryUserEdited(entry.metadataJson) &&
        !hasMediaArtAttemptStamp(entry.metadataJson) &&
        hasMediaArtEnrichmentSource(entry) &&
        missingArtwork

private fun bookNeedsAutoEnrichment(
    entry: CatalogEntryItem,
    missingArtwork: Boolean,
    missingSummary: Boolean,
): Boolean {
    if (isEntryUserEdited(entry.metadataJson) || hasMediaArtAttemptStamp(entry.metadataJson)) {
        return false
    }
    val needsMediaArt = hasMediaArtEnrichmentSource(entry) && missingArtwork
    val needsAcademicDoc =
        hasDoiOrArxivIdentifier(entry) && (missingSummary || entry.creators.isEmpty())
    return needsMediaArt || needsAcademicDoc
}

internal fun catalogEnrichingStatusLabel(
    kind: EntryKind,
    isManualRefresh: Boolean = false,
): String =
    if (isManualRefresh) {
        if (kind == EntryKind.ARTIST) {
            "Refreshing artist metadata & discography…"
        } else {
            "Refreshing metadata…"
        }
    } else {
        when (kind) {
            EntryKind.BOOK -> "Fetching book cover & metadata…"
            EntryKind.MOVIE,
            EntryKind.TV -> "Fetching poster & metadata…"
            EntryKind.GAME -> "Fetching cover art & metadata…"
            EntryKind.ARTIST -> "Fetching artist bio & discography…"
            EntryKind.ALBUM -> "Fetching album artwork & tracklist…"
            EntryKind.PAPER -> "Discovering paper metadata…"
            else -> "Refreshing metadata…"
        }
    }

@Composable
internal fun CatalogEnrichingStatusBanner(
    kind: EntryKind,
    modifier: Modifier = Modifier,
    isManualRefresh: Boolean = false,
) {
    val colors = LocalRocheColors.current
    val label =
        remember(kind, isManualRefresh) { catalogEnrichingStatusLabel(kind, isManualRefresh) }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier =
            modifier
                .fillMaxWidth()
                .clip(RocheShapes.Control)
                .background(colors.accentBlue.copy(alpha = 0.10f))
                .border(1.dp, colors.accentBlue.copy(alpha = 0.28f), RocheShapes.Control)
                .padding(horizontal = 10.dp, vertical = 7.dp)
                .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
                .testTag("catalog_detail_enriching_banner"),
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(12.dp),
            strokeWidth = 1.6.dp,
            color = colors.accentBlue,
        )
        Text(
            text = label,
            color = colors.accentBlue,
            fontSize = 11.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
