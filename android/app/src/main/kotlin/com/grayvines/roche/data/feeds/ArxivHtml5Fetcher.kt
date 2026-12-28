package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.arxivHtmlUrl
import com.grayvines.roche.core.encodeQueryValue
import com.grayvines.roche.core.formatDurationSecondsLabel
import com.grayvines.roche.core.isValidArxivId
import com.grayvines.roche.core.splitAuthorNames
import com.grayvines.roche.data.local.MAX_SQLITE_HTML_CHARS
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.PublicWebFetcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import uniffi.roche_core_ffi.htmlExtractArxivHtml5Snapshot

internal sealed interface ArxivHtml5FetchOutcome {
    data class Available(val snapshot: ExtractedWebPageSnapshot) : ArxivHtml5FetchOutcome

    data object Unavailable : ArxivHtml5FetchOutcome

    data class TransportError(val cause: Throwable) : ArxivHtml5FetchOutcome
}

internal data class ArxivBoardFetchOutcome(
    val snapshot: ExtractedWebPageSnapshot?,
    val fetchError: Throwable? = null,
)

internal suspend fun fetchArxivHtml5Outcome(
    publicWebFetcher: PublicWebFetcher,
    arxivId: String,
): ArxivHtml5FetchOutcome {
    val htmlUrl = arxivHtmlUrl(arxivId) ?: return ArxivHtml5FetchOutcome.Unavailable
    val result = publicWebFetcher.fetchHtml(htmlUrl)
    val failure = result.exceptionOrNull()
    if (failure != null) {
        val isAbsent =
            failure is HttpStatusException &&
                (failure.statusCode == HTTP_NOT_FOUND || failure.statusCode == HTTP_GONE)
        return if (isAbsent) {
            ArxivHtml5FetchOutcome.Unavailable
        } else {
            ArxivHtml5FetchOutcome.TransportError(failure)
        }
    }
    val rawHtml = result.getOrNull().orEmpty()
    val extracted =
        withContext(Dispatchers.Default) {
            htmlExtractArxivHtml5Snapshot(rawHtml, htmlUrl)?.let { snap ->
                snap.contentHtml
                    .takeIf { it.isNotBlank() }
                    ?.take(MAX_SQLITE_HTML_CHARS)
                    ?.let { cleanHtml ->
                        ExtractedWebPageSnapshot(
                            title = snap.title,
                            author = snap.authors.firstOrNull(),
                            summary = snap.summary,
                            contentHtml = cleanHtml,
                            thumbnailUrl = snap.thumbnailUrl,
                            authors = snap.authors,
                            publishedAt = snap.publishedAt,
                            releaseYear = snap.releaseYear,
                            doi = snap.doi,
                            isbn = snap.isbn,
                            duration = snap.durationSecs?.let(::formatDurationSecondsLabel),
                        )
                    }
            }
        }
    return if (extracted != null) {
        ArxivHtml5FetchOutcome.Available(extracted)
    } else {
        ArxivHtml5FetchOutcome.Unavailable
    }
}

internal suspend fun fetchArxivHtml5Snapshot(
    publicWebFetcher: PublicWebFetcher,
    arxivId: String,
): ExtractedWebPageSnapshot? =
    (fetchArxivHtml5Outcome(publicWebFetcher, arxivId) as? ArxivHtml5FetchOutcome.Available)
        ?.snapshot

internal suspend fun fetchArxivAtomMetadataResult(
    publicWebFetcher: PublicWebFetcher,
    arxivId: String,
): Result<ParsedFeedCandidateItem?> {
    val trimmed = arxivId.trim()
    if (!isValidArxivId(trimmed)) return Result.success(null)
    val queryUrl = "https://export.arxiv.org/api/query?id_list=${encodeQueryValue(trimmed)}"
    return publicWebFetcher.fetchFeedXml(queryUrl).map { xml ->
        withContext(Dispatchers.Default) {
            runCatching { LocalFeedPoller.parseFeedXml(xml, queryUrl, FEED_TYPE_ARXIV) }
                .getOrNull()
                ?.items
                ?.firstOrNull()
        }
    }
}

internal suspend fun fetchArxivAtomMetadata(
    publicWebFetcher: PublicWebFetcher,
    arxivId: String,
): ParsedFeedCandidateItem? = fetchArxivAtomMetadataResult(publicWebFetcher, arxivId).getOrNull()

internal suspend fun fetchArxivPaperSnapshotForBoard(
    publicWebFetcher: PublicWebFetcher,
    arxivId: String,
): ArxivBoardFetchOutcome = coroutineScope {
    val html5Deferred = async { fetchArxivHtml5Outcome(publicWebFetcher, arxivId) }
    val atomDeferred = async { fetchArxivAtomMetadataResult(publicWebFetcher, arxivId) }
    val html5Outcome = html5Deferred.await()
    val atomResult = atomDeferred.await()
    val atom = atomResult.getOrNull()
    val atomTitle = atom?.title?.replace(ARXIV_WS_REGEX, " ")?.trim()?.takeIf { it.isNotEmpty() }
    val atomAuthors =
        atom?.authors?.ifEmpty { atom.author?.let(::splitAuthorNames).orEmpty() }.orEmpty()
    val atomSummary = atom?.summary?.trim()?.takeIf { it.isNotEmpty() }
    when (html5Outcome) {
        is ArxivHtml5FetchOutcome.Available ->
            ArxivBoardFetchOutcome(
                snapshot =
                    html5Outcome.snapshot.copy(
                        title = atomTitle ?: html5Outcome.snapshot.title,
                        author = atomAuthors.firstOrNull() ?: html5Outcome.snapshot.author,
                        authors = atomAuthors.ifEmpty { html5Outcome.snapshot.authors },
                        publishedAt = atom?.publishedAt ?: html5Outcome.snapshot.publishedAt,
                        summary = atomSummary ?: html5Outcome.snapshot.summary,
                    )
            )
        is ArxivHtml5FetchOutcome.TransportError ->
            if (atom != null) {
                ArxivBoardFetchOutcome(
                    snapshot =
                        ExtractedWebPageSnapshot(
                            title = atomTitle,
                            author = atomAuthors.firstOrNull(),
                            summary = atomSummary,
                            contentHtml = null,
                            thumbnailUrl = null,
                            authors = atomAuthors,
                            publishedAt = atom.publishedAt,
                        )
                )
            } else {
                ArxivBoardFetchOutcome(snapshot = null, fetchError = html5Outcome.cause)
            }
        ArxivHtml5FetchOutcome.Unavailable ->
            if (atom != null) {
                ArxivBoardFetchOutcome(
                    snapshot =
                        ExtractedWebPageSnapshot(
                            title = atomTitle,
                            author = atomAuthors.firstOrNull(),
                            summary = atomSummary,
                            contentHtml = null,
                            thumbnailUrl = null,
                            authors = atomAuthors,
                            publishedAt = atom.publishedAt,
                        )
                )
            } else {
                ArxivBoardFetchOutcome(snapshot = null)
            }
    }
}

private const val HTTP_NOT_FOUND = 404
private const val HTTP_GONE = 410
private val ARXIV_WS_REGEX = Regex("""\s+""")
