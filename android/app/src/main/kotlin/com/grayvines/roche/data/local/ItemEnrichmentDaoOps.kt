package com.grayvines.roche.data.local

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.ENTRY_KIND_COLLECTION
import com.grayvines.roche.core.SCHEME_ARXIV
import com.grayvines.roche.core.SCHEME_DOI
import com.grayvines.roche.core.SCHEME_ISBN
import com.grayvines.roche.core.clearEntryFetchError
import com.grayvines.roche.core.encodeCreatorsJson
import com.grayvines.roche.core.extractArxivIdentifier
import com.grayvines.roche.core.extractPlainTextFromHtml
import com.grayvines.roche.core.extractYearPrefix
import com.grayvines.roche.core.formatArticleMinutes
import com.grayvines.roche.core.hasFullPaperReaderHtml
import com.grayvines.roche.core.isEntryUserEdited
import com.grayvines.roche.core.isPlaceholderEntryTitle
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.normalizeDoi
import com.grayvines.roche.core.normalizeIsbn
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.setEntryFetchError
import com.grayvines.roche.core.stampEntryEditedHlc
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import uniffi.roche_core.ArticleFetchError as CoreArticleFetchError

private const val INBOX_STATE_DELETED_ENRICH = "deleted"

internal data class DocumentEnrichmentPatch(
    val entryId: String,
    val title: String? = null,
    val hasUserTitleOverride: Boolean = false,
    val authors: List<String> = emptyList(),
    val summary: String? = null,
    val publishedAt: String? = null,
    val releaseYear: Int? = null,
    val thumbnailUrl: String? = null,
    val contentHtml: String? = null,
    val duration: String? = null,
    val doi: String? = null,
    val arxivId: String? = null,
    val isbn: String? = null,
    val forceRefresh: Boolean = false,
    val nodeId: String = DEFAULT_LOCAL_HLC_NODE,
)

internal suspend fun RocheDao.applyDocumentEnrichment(patch: DocumentEnrichmentPatch): Boolean =
    executeInTransaction {
        val existingEntry = getEntryById(patch.entryId)
        val isDeleted =
            existingEntry != null &&
                getEntryStateById(existingEntry.id)
                    ?.inboxState
                    .equals(INBOX_STATE_DELETED_ENRICH, ignoreCase = true)
        val isEditableKind =
            existingEntry != null &&
                !isDeleted &&
                !existingEntry.kind.equals(ENTRY_KIND_COLLECTION, ignoreCase = true)
        val userEdited = existingEntry != null && isEntryUserEdited(existingEntry.metadataJson)
        if (isEditableKind && (!userEdited || patch.forceRefresh)) {
            applyDocumentEnrichmentInTx(existingEntry, patch, userEdited)
        } else {
            false
        }
    }

private suspend fun RocheDao.applyDocumentEnrichmentInTx(
    existingEntry: EntryEntity,
    patch: DocumentEnrichmentPatch,
    userEdited: Boolean,
): Boolean {
    val nowIso = nowUtcIso()
    val markDirty = existingEntry.url?.let(::isSyncableItemUrl) != false
    val candidate = buildEnrichedEntryRow(existingEntry, patch, nowIso)
    val entryChanged = hasEnrichedEntryChanges(existingEntry, candidate)
    val attachedIdents = attachEnrichedIdentsInTx(existingEntry.id, patch)
    val contentChanged = applyEnrichedContentInTx(existingEntry.id, patch, candidate.summary)
    val clearedMeta =
        if (!patch.contentHtml.isNullOrBlank()) {
            clearEntryFetchError(existingEntry.metadataJson)
        } else {
            existingEntry.metadataJson
        }
    val fetchErrorCleared = clearedMeta != existingEntry.metadataJson
    val dataChanged = entryChanged || attachedIdents || contentChanged
    if (!dataChanged && !fetchErrorCleared) return false

    val hlc = if (markDirty) PersistedHlcClock.tickInTx(this, patch.nodeId) else existingEntry.hlc
    val nextMeta =
        if (userEdited && patch.forceRefresh && markDirty) {
            stampEntryEditedHlc(clearedMeta, hlc)
        } else {
            clearedMeta
        }
    upsertEntryPreservingMatchKey(
        candidate.copy(
            metadataJson = nextMeta,
            updatedAt = if (markDirty) nowIso else existingEntry.updatedAt,
            hlc = hlc,
            isLocalDirty = markDirty || existingEntry.isLocalDirty,
        )
    )
    return true
}

internal suspend fun RocheDao.recordEntryFetchError(
    entryId: String,
    error: CoreArticleFetchError,
    markDirty: Boolean,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): Boolean = executeInTransaction {
    recordEntryFetchErrorInTx(entryId, error, markDirty, nodeId)
}

private suspend fun RocheDao.recordEntryFetchErrorInTx(
    entryId: String,
    error: CoreArticleFetchError,
    markDirty: Boolean,
    nodeId: String,
): Boolean {
    val existingEntry = getEntryById(entryId) ?: return false
    val isDeleted =
        getEntryStateById(entryId)?.inboxState.equals(INBOX_STATE_DELETED_ENRICH, ignoreCase = true)
    val isCollection = existingEntry.kind.equals(ENTRY_KIND_COLLECTION, ignoreCase = true)
    val hasExistingHtml = !getEntryContentById(entryId)?.contentHtml.isNullOrBlank()
    if (isDeleted || isCollection || hasExistingHtml) return false
    val nextMeta = setEntryFetchError(existingEntry.metadataJson, error)
    if (nextMeta == existingEntry.metadataJson) return false
    val nowIso = nowUtcIso()
    val hlc = if (markDirty) PersistedHlcClock.tickInTx(this, nodeId) else existingEntry.hlc
    upsertEntryPreservingMatchKey(
        existingEntry.copy(
            metadataJson = nextMeta,
            updatedAt = if (markDirty) nowIso else existingEntry.updatedAt,
            hlc = hlc,
            isLocalDirty = markDirty || existingEntry.isLocalDirty,
        )
    )
    return true
}

internal suspend fun RocheDao.saveFetchedArticleInTx(
    entryId: String,
    bodyHtml: String,
    extractedText: String?,
    title: String?,
    author: String?,
    summary: String?,
    thumbnailUrl: String?,
    overwriteText: Boolean,
    markDirty: Boolean,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): InboxItemRow? {
    val existingEntry = getEntryById(entryId) ?: return null
    val existingContent = getEntryContentById(entryId)
    val nowIso = nowUtcIso()
    val cleanHtml = bodyHtml.take(MAX_SQLITE_HTML_CHARS)
    val nextText =
        if (overwriteText && !extractedText.isNullOrBlank()) {
            extractedText.take(MAX_SQLITE_TEXT_CHARS)
        } else {
            existingContent?.contentText?.takeIf { it.isNotBlank() }
                ?: extractedText?.take(MAX_SQLITE_TEXT_CHARS)
        }
    val defaultContentType =
        if (existingEntry.kind.equals(EntryKind.PAPER.wireValue, ignoreCase = true)) {
            "paper"
        } else {
            ContentType.ARTICLE.wireValue
        }
    val contentRow =
        (existingContent ?: EntryContentEntity(entryId = entryId, contentType = defaultContentType))
            .copy(
                contentHtml = cleanHtml,
                contentText = nextText,
            )
    upsertEntryContent(contentRow)

    val userEdited = isEntryUserEdited(existingEntry.metadataJson)
    val updatedEntry =
        if (userEdited) {
            existingEntry
        } else {
            backfillBlankEntryFields(existingEntry, title, author, summary, thumbnailUrl)
        }
    val hlc = if (markDirty) PersistedHlcClock.tickInTx(this, nodeId) else existingEntry.hlc
    val clearedMeta = clearEntryFetchError(updatedEntry.metadataJson)
    upsertEntryPreservingMatchKey(
        updatedEntry.copy(
            metadataJson = clearedMeta,
            updatedAt = if (markDirty) nowIso else existingEntry.updatedAt,
            hlc = hlc,
            isLocalDirty = markDirty || existingEntry.isLocalDirty,
        )
    )
    return getItemById(entryId)
}

private fun backfillBlankEntryFields(
    existing: EntryEntity,
    title: String?,
    author: String?,
    summary: String?,
    thumbnailUrl: String?,
): EntryEntity {
    val hasCreators = existing.creatorsJson.isNotBlank() && existing.creatorsJson.trim() != "[]"
    val nextCreators =
        if (hasCreators) {
            existing.creatorsJson
        } else {
            author?.trim()?.takeIf { it.isNotEmpty() }?.let { encodeCreatorsJson(listOf(it)) }
                ?: existing.creatorsJson
        }
    return existing.copy(
        title = existing.title.ifBlank { title?.trim().orEmpty() },
        creatorsJson = nextCreators,
        summary =
            existing.summary?.takeIf { it.isNotBlank() }
                ?: summary?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_SQLITE_SUMMARY_CHARS),
        thumbnailUrl =
            existing.thumbnailUrl?.takeIf { it.isNotBlank() }
                ?: thumbnailUrl?.trim()?.takeIf { it.isNotEmpty() },
    )
}

private fun hasEnrichedEntryChanges(existing: EntryEntity, candidate: EntryEntity): Boolean =
    candidate.title != existing.title ||
        candidate.creatorsJson != existing.creatorsJson ||
        candidate.publishedAt != existing.publishedAt ||
        candidate.releaseYear != existing.releaseYear ||
        candidate.summary != existing.summary ||
        candidate.thumbnailUrl != existing.thumbnailUrl

private suspend fun RocheDao.attachEnrichedIdentsInTx(
    entryId: String,
    patch: DocumentEnrichmentPatch,
): Boolean {
    val existingPairs = getIdentifiersForEntry(entryId).map { it.scheme to it.value }.toHashSet()
    val toInsert = buildList {
        patch.doi?.let(::normalizeDoi)?.let {
            add(EntryIdentifierEntity(SCHEME_DOI, it, entryId))
        }
        patch.arxivId?.let(::extractArxivIdentifier)?.let {
            add(EntryIdentifierEntity(SCHEME_ARXIV, it, entryId))
        }
        patch.isbn?.let(::normalizeIsbn)?.let {
            add(EntryIdentifierEntity(SCHEME_ISBN, it, entryId))
        }
    }
        .distinctBy { it.scheme to it.value }
        .filter { it.scheme to it.value !in existingPairs }
    if (toInsert.isEmpty()) return false
    insertEntryIdentifiersIgnore(toInsert)
    return getIdentifiersForEntry(entryId).size > existingPairs.size
}

private suspend fun RocheDao.applyEnrichedContentInTx(
    entryId: String,
    patch: DocumentEnrichmentPatch,
    nextSummary: String?,
): Boolean {
    val existingContent = getEntryContentById(entryId)
    val cleanPatchDuration = patch.duration?.trim()?.takeIf { it.isNotEmpty() }
    return if (existingContent == null) {
        insertEnrichedContentIfEligible(entryId, patch, cleanPatchDuration, nextSummary)
    } else {
        val entryKind = getEntryById(entryId)?.kind
        updateEnrichedContentInTx(
            existingContent,
            entryKind,
            patch,
            cleanPatchDuration,
            nextSummary,
        )
    }
}

private suspend fun RocheDao.insertEnrichedContentIfEligible(
    entryId: String,
    patch: DocumentEnrichmentPatch,
    cleanPatchDuration: String?,
    nextSummary: String?,
): Boolean {
    val kind = getEntryById(entryId)?.kind?.let(EntryKind::fromWireValue) ?: return false
    val boundedHtml = patch.contentHtml?.takeIf { it.isNotBlank() }?.take(MAX_SQLITE_HTML_CHARS)
    val contentRow =
        when {
            kind == EntryKind.VIDEO && cleanPatchDuration != null ->
                EntryContentEntity(
                    entryId = entryId,
                    contentType = ContentType.VIDEO.wireValue,
                    duration = cleanPatchDuration,
                )
            (kind == EntryKind.ARTICLE || kind == EntryKind.PAPER) && boundedHtml != null ->
                buildEnrichedDocumentContentRow(
                    entryId = entryId,
                    kind = kind,
                    boundedHtml = boundedHtml,
                    cleanPatchDuration = cleanPatchDuration,
                    nextSummary = nextSummary,
                )
            else -> null
        }
    if (contentRow != null) {
        upsertEntryContent(contentRow)
    }
    return contentRow != null
}

private fun buildEnrichedDocumentContentRow(
    entryId: String,
    kind: EntryKind,
    boundedHtml: String,
    cleanPatchDuration: String?,
    nextSummary: String?,
): EntryContentEntity {
    val baseType =
        if (kind == EntryKind.PAPER) {
            ContentType.PDF.wireValue
        } else {
            ContentType.ARTICLE.wireValue
        }
    val seed = EntryContentEntity(entryId = entryId, contentType = baseType)
    return seed.copy(
        contentHtml = boundedHtml,
        duration = cleanPatchDuration ?: resolveEnrichedDuration(seed, boundedHtml, nextSummary),
    )
}

private fun isPaperEnrichmentContent(
    entryKind: String?,
    existingContent: EntryContentEntity,
): Boolean =
    entryKind.equals(EntryKind.PAPER.wireValue, ignoreCase = true) ||
        existingContent.contentType.equals("paper", ignoreCase = true) ||
        existingContent.contentType.equals(ContentType.PDF.wireValue, ignoreCase = true)

private fun resolveUpgradedEnrichedText(
    upgradedPaperHtml: Boolean,
    nextHtml: String?,
    existingText: String?,
): String? {
    if (!upgradedPaperHtml || nextHtml == null) return existingText
    val extracted = extractPlainTextFromHtml(nextHtml)
    return extracted.takeIf { it.isNotEmpty() }?.take(MAX_SQLITE_TEXT_CHARS) ?: existingText
}

private suspend fun RocheDao.updateEnrichedContentInTx(
    existingContent: EntryContentEntity,
    entryKind: String?,
    patch: DocumentEnrichmentPatch,
    cleanPatchDuration: String?,
    nextSummary: String?,
): Boolean {
    val patchHtml = patch.contentHtml?.takeIf { it.isNotBlank() }?.take(MAX_SQLITE_HTML_CHARS)
    val canUpgradePaperStub =
        patchHtml != null &&
            isPaperEnrichmentContent(entryKind, existingContent) &&
            !hasFullPaperReaderHtml(existingContent.contentHtml, nextSummary)
    val nextHtml =
        if (canUpgradePaperStub) {
            patchHtml
        } else {
            existingContent.contentHtml?.takeIf { it.isNotBlank() } ?: patchHtml
        }
    val upgradedPaperHtml = canUpgradePaperStub && nextHtml != existingContent.contentHtml
    val nextText =
        resolveUpgradedEnrichedText(
            upgradedPaperHtml = upgradedPaperHtml,
            nextHtml = nextHtml,
            existingText = existingContent.contentText,
        )
    val nextDuration =
        existingContent.duration?.takeIf { it.isNotBlank() }
            ?: cleanPatchDuration
            ?: resolveEnrichedDuration(existingContent, nextHtml, nextSummary)
    val changed =
        nextHtml != existingContent.contentHtml ||
            nextText != existingContent.contentText ||
            nextDuration != existingContent.duration
    if (changed) {
        upsertEntryContent(
            existingContent.copy(
                contentHtml = nextHtml,
                contentText = nextText,
                duration = nextDuration,
            )
        )
    }
    return changed
}

private fun buildEnrichedEntryRow(
    existing: EntryEntity,
    patch: DocumentEnrichmentPatch,
    nowIso: String,
): EntryEntity {
    val cleanNewTitle = patch.title?.trim()?.takeIf { it.isNotEmpty() }
    val canUpgradeTitle =
        !patch.hasUserTitleOverride || isPlaceholderEntryTitle(existing.title, existing.url)
    val nextTitle =
        if (
            canUpgradeTitle &&
                cleanNewTitle != null &&
                !isPlaceholderEntryTitle(cleanNewTitle, existing.url)
        ) {
            cleanNewTitle
        } else {
            existing.title
        }
    val cleanAuthors = patch.authors.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    val nextCreators =
        if (existing.creatorsJson != "[]" && existing.creatorsJson.isNotBlank()) {
            existing.creatorsJson
        } else if (cleanAuthors.isNotEmpty()) {
            encodeCreatorsJson(cleanAuthors)
        } else {
            existing.creatorsJson
        }
    val nextPub = existing.publishedAt ?: patch.publishedAt?.trim()?.takeIf { it.isNotEmpty() }
    val nextYear = existing.releaseYear ?: patch.releaseYear ?: extractYearPrefix(nextPub)
    val nextSummary =
        existing.summary?.takeIf { it.isNotBlank() }
            ?: patch.summary?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_SQLITE_SUMMARY_CHARS)
    val nextThumb = existing.thumbnailUrl?.takeIf { it.isNotBlank() } ?: patch.thumbnailUrl
    return existing.copy(
        title = nextTitle,
        creatorsJson = nextCreators,
        publishedAt = nextPub,
        releaseYear = nextYear,
        summary = nextSummary,
        thumbnailUrl = nextThumb,
        updatedAt = nowIso,
    )
}

private fun resolveEnrichedDuration(
    existingContent: EntryContentEntity,
    nextHtml: String?,
    nextSummary: String?,
): String? {
    if (existingContent.duration != null) return existingContent.duration
    val isArticle = ContentType.fromWireValue(existingContent.contentType) == ContentType.ARTICLE
    val hasExtended =
        nextHtml.orEmpty().length > LIST_PREVIEW_HTML_CHARS ||
            nextSummary.orEmpty().length > LIST_PREVIEW_SUMMARY_CHARS
    if (!isArticle || !hasExtended) return null
    val src = existingContent.contentText ?: nextHtml ?: nextSummary.orEmpty()
    return src.takeIf { it.isNotBlank() }?.let(::formatArticleMinutes)
}
