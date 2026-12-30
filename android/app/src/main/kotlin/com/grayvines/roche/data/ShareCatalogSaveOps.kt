package com.grayvines.roche.data

import com.grayvines.roche.core.SCHEME_ARXIV
import com.grayvines.roche.core.WANT_TO_READ_TITLE
import com.grayvines.roche.core.canonicalYoutubeWatchUrl
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.extractArxivIdentifier
import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind

internal data class CatalogShareSaveRequest(
    val input: UpsertCatalogEntryInput,
    val addToWant: Boolean,
    val status: ConsumptionStatus = ConsumptionStatus.CONSUMED,
    val notes: String? = null,
)

internal data class CatalogShareSaveOutcome(
    val entryId: String?,
    val savedTitle: String,
    val queueTitle: String? = null,
    val shouldAutoEnrich: Boolean = false,
)

private val WEB_READER_SHARE_KINDS: Set<EntryKind> =
    setOf(EntryKind.ARTICLE, EntryKind.PAPER, EntryKind.VIDEO)

internal suspend fun saveCatalogShareRequest(
    catalog: CatalogStore,
    feeds: FeedRepository?,
    request: CatalogShareSaveRequest,
): Result<CatalogShareSaveOutcome> {
    val input = request.input
    val useWebReaderPath = feeds != null && shouldUseWebReaderQueuePath(catalog, request)
    return runSuspendCatching {
        when {
            useWebReaderPath -> {
                val saved =
                    feeds.addUrlToWantToRead(
                        inputUrl = requireNotNull(input.url),
                        titleOverride = input.title,
                        forcedContentType = forcedContentTypeForShareKind(input.kind),
                    )
                CatalogShareSaveOutcome(
                    entryId = null,
                    savedTitle = saved.title,
                    queueTitle = saved.queueTitle,
                    shouldAutoEnrich = false,
                )
            }
            request.addToWant -> {
                val entryId = catalog.wantEntry(input)
                CatalogShareSaveOutcome(
                    entryId = entryId,
                    savedTitle = input.title,
                    queueTitle = WANT_TO_READ_TITLE,
                    shouldAutoEnrich = shouldAutoEnrichCatalogShare(input),
                )
            }
            else -> {
                val entryId = catalog.logEntry(input, request.status, request.notes)
                CatalogShareSaveOutcome(
                    entryId = entryId,
                    savedTitle = input.title,
                    queueTitle = null,
                    shouldAutoEnrich = shouldAutoEnrichCatalogShare(input),
                )
            }
        }
    }
}

private fun forcedContentTypeForShareKind(kind: EntryKind): ContentType =
    when (kind) {
        EntryKind.PAPER -> ContentType.PDF
        EntryKind.VIDEO -> ContentType.VIDEO
        else -> ContentType.ARTICLE
    }

private suspend fun shouldUseWebReaderQueuePath(
    catalog: CatalogStore,
    request: CatalogShareSaveRequest,
): Boolean {
    val input = request.input
    val attachedUrl = input.url ?: return false
    val extractedArxiv = extractArxivIdentifier(attachedUrl)
    val identifiersPreservedByWantToRead =
        input.identifiers.isEmpty() ||
            extractedArxiv != null &&
                input.identifiers.all {
                    it.scheme == SCHEME_ARXIV && it.value.equals(extractedArxiv, ignoreCase = true)
                }
    val basicEligible =
        request.addToWant &&
            input.kind in WEB_READER_SHARE_KINDS &&
            input.creators.isEmpty() &&
            input.releaseYear == null &&
            identifiersPreservedByWantToRead &&
            (input.kind == EntryKind.VIDEO || extractYoutubeVideoId(attachedUrl) == null)
    return basicEligible && !hasExistingNonLiveCatalogEntryForUrl(catalog, attachedUrl)
}

private suspend fun hasExistingNonLiveCatalogEntryForUrl(
    catalog: CatalogStore,
    rawUrl: String,
): Boolean {
    val canonicalInput = extractYoutubeVideoId(rawUrl)?.let(::canonicalYoutubeWatchUrl) ?: rawUrl
    val canonUrl = canonicalizeSyncUrl(canonicalInput)
    if (canonUrl.isEmpty()) return false
    val dao = catalog.database.dao()
    val ownerId = dao.getEntryIdByIdentifier("url", canonUrl) ?: return false
    val resolvedId = catalog.followMergedId(ownerId) ?: ownerId
    return dao.getItemById(resolvedId) == null
}

private fun shouldAutoEnrichCatalogShare(input: UpsertCatalogEntryInput): Boolean =
    input.kind.supportsCatalogAutoEnrich ||
        input.kind == EntryKind.ARTICLE && !input.url.isNullOrBlank()
