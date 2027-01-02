package com.grayvines.roche.data.sync

import com.grayvines.roche.core.METADATA_KEY_DISCUSSIONS
import com.grayvines.roche.core.METADATA_KEY_EPUB_POSITION
import com.grayvines.roche.core.METADATA_KEY_FETCH_ERROR
import com.grayvines.roche.core.PROTECTED_SYSTEM_COLLECTION_IDS
import com.grayvines.roche.core.SCHEME_ARXIV
import com.grayvines.roche.core.SCHEME_DOI
import com.grayvines.roche.core.SCHEME_FEED_GUID
import com.grayvines.roche.core.SCHEME_ISBN
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.STARRED_SLUG
import com.grayvines.roche.core.UP_NEXT_SLUG
import com.grayvines.roche.core.WANT_SLUG_PREFIX
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_SLUG
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.clampEntryEpubPositionHlc
import com.grayvines.roche.core.clearEntryFetchError
import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.core.convergeEarlierCreatedAtIso
import com.grayvines.roche.core.decodeCreatorsJson
import com.grayvines.roche.core.deriveCollectionIdentity
import com.grayvines.roche.core.encodeCreatorsJson
import com.grayvines.roche.core.extractArxivIdentifier
import com.grayvines.roche.core.extractDiscussionsForEntry
import com.grayvines.roche.core.extractEntryEditedHlc
import com.grayvines.roche.core.extractEpubPosition
import com.grayvines.roche.core.extractFoundInSources
import com.grayvines.roche.core.extractUserEditedFeedSettings
import com.grayvines.roche.core.extractYearPrefix
import com.grayvines.roche.core.formatDurationSecondsLabel
import com.grayvines.roche.core.hasDiscussionsInMetadata
import com.grayvines.roche.core.isLegacyWantCollectionId
import com.grayvines.roche.core.mayContainDiscussionsKey
import com.grayvines.roche.core.mayContainEpubPositionKey
import com.grayvines.roche.core.mayContainFoundInKey
import com.grayvines.roche.core.mayContainUserEditedFeedSettingsKey
import com.grayvines.roche.core.mergeEntryMetadataJson
import com.grayvines.roche.core.normalizeIdentifierScheme
import com.grayvines.roche.core.normalizePlainParagraphs
import com.grayvines.roche.core.normalizePlainText
import com.grayvines.roche.core.normalizeTagName
import com.grayvines.roche.core.normalizeTitleText
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.core.parseMetadataJsonObject
import com.grayvines.roche.core.resolveAndValidateFaviconUrl
import com.grayvines.roche.core.resolveArticleDuration
import com.grayvines.roche.core.sanitizeHttpUrl
import com.grayvines.roche.core.sanitizePublicHttpUrl
import com.grayvines.roche.core.systemCollectionUuid
import com.grayvines.roche.data.catalog.normalizeIdentifierValue
import com.grayvines.roche.data.feeds.pickRicherString
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.LIST_PREVIEW_HTML_CHARS
import com.grayvines.roche.data.local.LIST_PREVIEW_SUMMARY_CHARS
import com.grayvines.roche.data.local.LIST_PREVIEW_TEXT_CHARS
import com.grayvines.roche.data.local.MAX_SQLITE_HTML_CHARS
import com.grayvines.roche.data.local.MAX_SQLITE_SUMMARY_CHARS
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.isDynamic
import com.grayvines.roche.data.local.replaceEntryIdentifier
import com.grayvines.roche.data.remote.SyncCollectionSpecDto
import com.grayvines.roche.data.remote.SyncEntryContentDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncEntryStateDto
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.playback.sanitizePodcastMetadataObject
import java.util.Locale
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import uniffi.roche_core.EditMergeAuthority
import uniffi.roche_core_ffi.FfiEntryBibliographicSnapshot
import uniffi.roche_core_ffi.FfiEntryStateSnapshot
import uniffi.roche_core_ffi.FfiMergedEntryFields
import uniffi.roche_core_ffi.crdtIsEditableIdentScheme
import uniffi.roche_core_ffi.crdtIsReservedSyncIdentScheme
import uniffi.roche_core_ffi.crdtNormalizeInboxState
import uniffi.roche_core_ffi.crdtResolveEditMergeAuthority
import uniffi.roche_core_ffi.crdtResolveMergedEntryFields
import uniffi.roche_core_ffi.crdtResolveMergedEntryState
import uniffi.roche_core_ffi.crdtShouldIncomingWinHlc
import uniffi.roche_core_ffi.hlcClampIncomingTimestampIso
import uniffi.roche_core_ffi.hlcClampIncomingUpperTimestampIso

internal const val INBOX_STATE_UNREAD = "unread"
internal const val INBOX_STATE_DISMISSED = "dismissed"
internal const val INBOX_STATE_NONE = "none"
internal const val IDENT_SCHEME_URL = "url"
internal const val IDENT_SCHEME_FEED_URL = "feed_url"
internal const val IDENT_SCHEME_TAG = "tag"
internal const val IDENT_SCHEME_SLUG = "slug"
internal const val TAG_SLUG_PREFIX = "tag:"
internal const val ITEM_TOMBSTONE_MANUAL_PREFIX = "manual"

private const val CUSTOM_SLUG_PREFIX = "custom:"
private const val DEFAULT_CONTENT_TYPE = "article"
private const val EMPTY_JSON_OBJECT = "{}"
private const val HEX_COLOR_LENGTH = 7
private val PROTECTED_SPEC_ROLES = setOf("system", "feed", "tag")

internal data class MergedEntryOutcome(
    val entity: EntryEntity,
    val authority: EditMergeAuthority,
    val metadataIncomingWins: Boolean,
    val contentIncomingWins: Boolean,
    val omitUrlMatchKey: Boolean = false,
)

internal fun isProtectedSystemCollectionId(id: String): Boolean =
    id in PROTECTED_SYSTEM_COLLECTION_IDS

internal fun isProtectedSpec(spec: CollectionSpecEntity): Boolean =
    spec.collectionId in PROTECTED_SYSTEM_COLLECTION_IDS ||
        CollectionRole.fromWireValue(spec.role) == CollectionRole.SYSTEM ||
        spec.isDynamic

internal fun normalizeHexColorTolerant(raw: String?): String? {
    val trimmed = raw?.trim() ?: return null
    val valid =
        trimmed.length == HEX_COLOR_LENGTH &&
            trimmed[0] == '#' &&
            (1..<HEX_COLOR_LENGTH).all { isAsciiHexDigit(trimmed[it]) }
    return trimmed.lowercase(Locale.ROOT).takeIf { valid }
}

private fun isAsciiHexDigit(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

internal fun deriveManualCollectionId(
    slug: String?,
    title: String,
    role: CollectionRole,
): String? {
    val cleanSlug = slug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
    return when {
        role == CollectionRole.WANT -> WANT_TO_READ_COLLECTION_ID
        cleanSlug != null && cleanSlug.startsWith(WANT_SLUG_PREFIX) -> WANT_TO_READ_COLLECTION_ID
        cleanSlug != null -> deriveNonWantSlugCollectionId(cleanSlug)
        else -> deriveCollectionIdentity(title, role.wireValue)?.collectionId
    }
}

private fun deriveNonWantSlugCollectionId(cleanSlug: String): String {
    val isReservedSlug = cleanSlug == STARRED_SLUG || cleanSlug == UP_NEXT_SLUG
    val key = if (isReservedSlug) cleanSlug else "$CUSTOM_SLUG_PREFIX$cleanSlug"
    return systemCollectionUuid(key)
}

internal fun resolveAcceptedCollectionRole(
    rec: SyncEntryRecordDto,
    spec: SyncCollectionSpecDto,
): CollectionRole? {
    if (!spec.ruleJson.isNullOrBlank()) return null
    return when (val role = CollectionRole.fromWireValue(spec.role)) {
        CollectionRole.TAG,
        CollectionRole.LIST,
        CollectionRole.WANT -> {
            role
        }
        CollectionRole.SYSTEM -> {
            val isStarred =
                rec.id.trim() == STARRED_COLLECTION_ID ||
                    spec.slug?.trim()?.equals(STARRED_SLUG, ignoreCase = true) == true
            if (isStarred) CollectionRole.LIST else null
        }
        CollectionRole.FEED -> {
            null
        }
    }
}

private fun isProtectedOrLegacyCollectionId(id: String): Boolean =
    isProtectedSystemCollectionId(id) || isLegacyWantCollectionId(id)

internal suspend fun isMergeableSpecPair(
    dao: RocheDao,
    dupId: String,
    canonId: String,
): Boolean {
    val hasProtected =
        isProtectedOrLegacyCollectionId(dupId) || isProtectedOrLegacyCollectionId(canonId)
    val hasFeed = dao.getFeedSourceById(dupId) != null || dao.getFeedSourceById(canonId) != null
    if (hasProtected || hasFeed) return false
    val dupSpec = dao.getCollectionSpecById(dupId)
    val canonSpec = dao.getCollectionSpecById(canonId)
    return when {
        dupSpec == null && canonSpec == null -> true
        dupSpec == null || canonSpec == null -> false
        dupSpec.isDynamic || canonSpec.isDynamic -> false
        dupSpec.role in PROTECTED_SPEC_ROLES || canonSpec.role in PROTECTED_SPEC_ROLES -> false
        else -> dupSpec.role == canonSpec.role
    }
}

internal suspend fun canFoldDuplicateEntries(
    dao: RocheDao,
    dupId: String,
    canonId: String,
): Boolean {
    val blockedIds =
        dupId == canonId ||
            isProtectedOrLegacyCollectionId(dupId) ||
            isProtectedOrLegacyCollectionId(canonId)
    if (blockedIds) return false
    val dupEntry = dao.getEntryById(dupId)
    val canonEntry = dao.getEntryById(canonId)
    val livePair = dupEntry != null && canonEntry != null && canonEntry.mergedIntoId.isNullOrBlank()
    val dupIsCollection =
        dupEntry != null && EntryKind.fromWireValue(dupEntry.kind) == EntryKind.COLLECTION
    val sameCollectionDomain =
        livePair &&
            dupIsCollection == (EntryKind.fromWireValue(canonEntry.kind) == EntryKind.COLLECTION)
    return sameCollectionDomain && isMergeableSpecPair(dao, dupId, canonId)
}

internal fun buildMergedEntryOutcome(
    rec: SyncEntryRecordDto,
    targetId: String,
    resolvedKind: EntryKind,
    cleanTitle: String,
    entryHlc: String,
    existing: EntryEntity?,
    txCtx: SyncTransactionContext,
    existingOmitsUrlIdentity: Boolean = false,
    existingHasHtml: Boolean = false,
): MergedEntryOutcome {
    val sanitizedIncomingMeta =
        clampIncomingEpubPositionMetadata(
            incomingMeta = sanitizePodcastMetadataObject(rec.metadata as? JsonObject),
            entryHlc = entryHlc,
            txCtx = txCtx,
        )
    val incomingEditedHlc = extractEntryEditedHlc(sanitizedIncomingMeta)
    val effectiveTitle =
        normalizeIncomingSyncTitle(
            rawTitle = cleanTitle,
            isFeedSource = rec.feedSource != null,
            isUserEdited = incomingEditedHlc != null,
        )
    val incomingOmitsUrl = omitsSharedUrlIdentityForDto(resolvedKind, rec.identifiers)
    return if (existing == null) {
        buildNewEntryOutcome(
            rec = rec,
            targetId = targetId,
            resolvedKind = resolvedKind,
            cleanTitle = effectiveTitle,
            entryHlc = entryHlc,
            sanitizedIncomingMeta = sanitizedIncomingMeta,
            incomingEditedHlc = incomingEditedHlc,
            omitUrlMatchKey = incomingOmitsUrl,
            txCtx = txCtx,
        )
    } else {
        mergeExistingEntryOutcome(
            rec = rec,
            existing = existing,
            resolvedKind = resolvedKind,
            cleanTitle = effectiveTitle,
            entryHlc = entryHlc,
            sanitizedIncomingMeta = sanitizedIncomingMeta,
            incomingEditedHlc = incomingEditedHlc,
            incomingOmitsUrl = incomingOmitsUrl,
            existingOmitsUrlIdentity = existingOmitsUrlIdentity,
            existingHasHtml = existingHasHtml,
            txCtx = txCtx,
        )
    }
}

private fun clampIncomingEpubPositionMetadata(
    incomingMeta: JsonObject?,
    entryHlc: String,
    txCtx: SyncTransactionContext,
): JsonObject? {
    if (incomingMeta == null || METADATA_KEY_EPUB_POSITION !in incomingMeta) return incomingMeta
    val rawJson = incomingMeta.toString()
    val clamped =
        clampEntryEpubPositionHlc(
            metadataJson = rawJson,
            fallbackHlc = entryHlc,
            nowMs = txCtx.nowMs,
            peerId = txCtx.serverNode.ifBlank { txCtx.localPeerId },
        )
    return if (clamped == null || clamped == rawJson) {
        incomingMeta
    } else {
        parseMetadataJsonObject(clamped) ?: incomingMeta
    }
}

private fun normalizeIncomingSyncTitle(
    rawTitle: String,
    isFeedSource: Boolean,
    isUserEdited: Boolean,
): String {
    if (isUserEdited || rawTitle.isEmpty()) return rawTitle
    val normalized =
        if (isFeedSource) normalizePlainText(rawTitle) else normalizeTitleText(rawTitle)
    return normalized.ifEmpty { rawTitle }
}

internal fun sanitizeIncomingSyncThumbnailUrl(rec: SyncEntryRecordDto): String? =
    if (rec.feedSource != null) {
        rec.thumbnailUrl?.let { resolveAndValidateFaviconUrl(it) }
    } else {
        sanitizeHttpUrl(rec.thumbnailUrl)
    }

private fun normalizeIncomingSyncSummary(rawSummary: String?): String? =
    rawSummary
        ?.let(::normalizePlainParagraphs)
        ?.takeIf { it.isNotEmpty() }
        ?.take(MAX_SQLITE_SUMMARY_CHARS)

private fun buildNewEntryOutcome(
    rec: SyncEntryRecordDto,
    targetId: String,
    resolvedKind: EntryKind,
    cleanTitle: String,
    entryHlc: String,
    sanitizedIncomingMeta: JsonObject?,
    incomingEditedHlc: String?,
    omitUrlMatchKey: Boolean,
    txCtx: SyncTransactionContext,
): MergedEntryOutcome {
    val authority = crdtResolveEditMergeAuthority(null, incomingEditedHlc)
    val cleanUrl = rec.url?.trim()?.takeIf { it.isNotEmpty() }
    val clampedCreatedAt = hlcClampIncomingTimestampIso(rec.createdAt, txCtx.nowMs) ?: txCtx.nowIso
    val clampedUpdatedAt =
        hlcClampIncomingTimestampIso(rec.updatedAt, txCtx.nowMs) ?: clampedCreatedAt
    val clampedPublishedAt = hlcClampIncomingUpperTimestampIso(rec.publishedAt, txCtx.nowMs)
    val effectiveYear =
        rec.releaseYear
            ?: if (authority == EditMergeAuthority.INCOMING_EDIT) {
                extractYearPrefix(clampedPublishedAt)
            } else {
                null
            }
    val rawMeta =
        mergeEntryMetadataJson(
            EMPTY_JSON_OBJECT,
            sanitizedIncomingMeta,
            incomingWins = true,
        )
    val resolvedMeta =
        if (!rec.content?.contentHtml.isNullOrBlank()) clearEntryFetchError(rawMeta) else rawMeta
    val entity =
        EntryEntity(
            id = targetId,
            kind = resolvedKind.wireValue,
            title = cleanTitle.ifEmpty { rec.feedSource?.feedUrl?.trim() ?: cleanUrl ?: targetId },
            creatorsJson = encodeCreatorsJson(rec.creators),
            url = cleanUrl,
            publishedAt = clampedPublishedAt,
            releaseYear = effectiveYear,
            summary = normalizeIncomingSyncSummary(rec.summary),
            thumbnailUrl = sanitizeIncomingSyncThumbnailUrl(rec),
            metadataJson = resolvedMeta,
            mergedIntoId = null,
            createdAt = clampedCreatedAt,
            updatedAt = clampedUpdatedAt,
            hlc = entryHlc,
            isLocalDirty = false,
            urlMatchKey = if (omitUrlMatchKey) null else txCtx.urlMatchKey(cleanUrl),
            hasDiscussions = hasDiscussionsInMetadata(resolvedMeta),
        )
    return MergedEntryOutcome(
        entity = entity,
        authority = authority,
        metadataIncomingWins = true,
        contentIncomingWins = true,
        omitUrlMatchKey = omitUrlMatchKey,
    )
}

private fun mergeExistingEntryOutcome(
    rec: SyncEntryRecordDto,
    existing: EntryEntity,
    resolvedKind: EntryKind,
    cleanTitle: String,
    entryHlc: String,
    sanitizedIncomingMeta: JsonObject?,
    incomingEditedHlc: String?,
    incomingOmitsUrl: Boolean,
    existingOmitsUrlIdentity: Boolean,
    existingHasHtml: Boolean,
    txCtx: SyncTransactionContext,
): MergedEntryOutcome {
    val incomingSnap =
        buildIncomingBibliographicSnapshot(
            rec = rec,
            resolvedKind = resolvedKind,
            cleanTitle = cleanTitle,
            entryHlc = entryHlc,
            incomingEditedHlc = incomingEditedHlc,
        )
    val merged =
        crdtResolveMergedEntryFields(
            existing = buildExistingBibliographicSnapshot(existing),
            incoming = incomingSnap,
            nowMs = txCtx.nowMs,
            localDirty = existing.isLocalDirty,
        )
    val rawMergedMeta =
        mergeEntryMetadataJson(
            existingJson = existing.metadataJson,
            incomingMeta = sanitizedIncomingMeta,
            incomingWins = merged.metadataIncomingWins,
        )
    val incomingHasFetchError =
        sanitizedIncomingMeta?.get(METADATA_KEY_FETCH_ERROR).let { it != null && it !is JsonNull }
    val incomingClearsFetchError = merged.metadataIncomingWins && !incomingHasFetchError
    val shouldClearFetchError =
        existingHasHtml || !rec.content?.contentHtml.isNullOrBlank() || incomingClearsFetchError
    val metadataJson =
        if (shouldClearFetchError) clearEntryFetchError(rawMergedMeta) else rawMergedMeta
    val omitUrlMatchKey =
        if (merged.contentIncomingWins) incomingOmitsUrl else existingOmitsUrlIdentity
    return MergedEntryOutcome(
        entity =
            assembleMergedEntryEntity(
                existing = existing,
                rec = rec,
                incomingSnap = incomingSnap,
                merged = merged,
                metadataJson = metadataJson,
                sanitizedIncomingMeta = sanitizedIncomingMeta,
                omitUrlMatchKey = omitUrlMatchKey,
                txCtx = txCtx,
            ),
        authority = merged.authority,
        metadataIncomingWins = merged.metadataIncomingWins,
        contentIncomingWins = merged.contentIncomingWins,
        omitUrlMatchKey = omitUrlMatchKey,
    )
}

private fun assembleMergedEntryEntity(
    existing: EntryEntity,
    rec: SyncEntryRecordDto,
    incomingSnap: FfiEntryBibliographicSnapshot,
    merged: FfiMergedEntryFields,
    metadataJson: String,
    sanitizedIncomingMeta: JsonObject?,
    omitUrlMatchKey: Boolean,
    txCtx: SyncTransactionContext,
): EntryEntity {
    val clampedUpdatedAt = hlcClampIncomingTimestampIso(rec.updatedAt, txCtx.nowMs)
    val nextUpdatedAt =
        if (merged.contentIncomingWins) {
            clampedUpdatedAt ?: existing.updatedAt.ifBlank { txCtx.nowIso }
        } else {
            existing.updatedAt
        }
    val nextCreatedAt =
        convergeEarlierCreatedAtIso(
            existingRaw = existing.createdAt,
            incomingRaw = rec.createdAt,
            nowMs = txCtx.nowMs,
            fallbackIso = txCtx.nowIso,
        )
    val nextDirty =
        resolveMergedEntryDirtyFlag(
            existing = existing,
            incomingSnap = incomingSnap,
            merged = merged,
            metadataJson = metadataJson,
            sanitizedIncomingMeta = sanitizedIncomingMeta,
            nowMs = txCtx.nowMs,
        )
    return EntryEntity(
        id = existing.id,
        kind = merged.kind,
        title = merged.title,
        creatorsJson = encodeCreatorsJson(merged.creators),
        url = merged.url,
        publishedAt = merged.publishedAt,
        releaseYear = merged.releaseYear,
        summary = merged.summary?.take(MAX_SQLITE_SUMMARY_CHARS),
        thumbnailUrl = merged.thumbnailUrl,
        metadataJson = metadataJson,
        mergedIntoId = existing.mergedIntoId,
        createdAt = nextCreatedAt,
        updatedAt = nextUpdatedAt,
        hlc = merged.hlc,
        isLocalDirty = nextDirty,
        urlMatchKey =
            when {
                omitUrlMatchKey -> null
                merged.url == existing.url && existing.urlMatchKey != null -> existing.urlMatchKey
                else -> txCtx.urlMatchKey(merged.url)
            },
        hasDiscussions =
            if (metadataJson == existing.metadataJson) {
                existing.hasDiscussions
            } else {
                hasDiscussionsInMetadata(metadataJson)
            },
    )
}

private fun resolveMergedEntryDirtyFlag(
    existing: EntryEntity,
    incomingSnap: FfiEntryBibliographicSnapshot,
    merged: FfiMergedEntryFields,
    metadataJson: String,
    sanitizedIncomingMeta: JsonObject?,
    nowMs: Long,
): Boolean {
    val growOnlyExtendsIncoming =
        growOnlyMetadataExtendsIncoming(
            existingMetadataJson = existing.metadataJson,
            mergedMetadataJson = metadataJson,
            incomingMeta = sanitizedIncomingMeta,
        )
    val bookPromotedOverArticle = isUneditedBookPromotedOverArticle(merged, incomingSnap)
    val baseDirty = resolveBaseMergedEntryDirty(existing, incomingSnap, merged)
    if (growOnlyExtendsIncoming || bookPromotedOverArticle) return true
    val isEqualHlcCandidate =
        baseDirty && existing.hlc.isNotBlank() && compareHlc(incomingSnap.hlc, existing.hlc) == 0
    val equalHlcConverged =
        isEqualHlcCandidate &&
            mergedEntryMatchesIncoming(
                merged = merged,
                existingTitle = existing.title,
                incomingSnap = incomingSnap,
                mergedMetadataJson = metadataJson,
                sanitizedIncomingMeta = sanitizedIncomingMeta,
                nowMs = nowMs,
            )
    return baseDirty && !equalHlcConverged
}

private fun isUneditedBookPromotedOverArticle(
    merged: FfiMergedEntryFields,
    incomingSnap: FfiEntryBibliographicSnapshot,
): Boolean =
    merged.authority == EditMergeAuthority.UNEDITED &&
        merged.kind == EntryKind.BOOK.wireValue &&
        incomingSnap.kind == EntryKind.ARTICLE.wireValue

private fun resolveBaseMergedEntryDirty(
    existing: EntryEntity,
    incomingSnap: FfiEntryBibliographicSnapshot,
    merged: FfiMergedEntryFields,
): Boolean =
    when (merged.authority) {
        EditMergeAuthority.INCOMING_EDIT -> false
        EditMergeAuthority.EXISTING_EDIT -> existing.isLocalDirty
        EditMergeAuthority.UNEDITED ->
            existing.isLocalDirty &&
                (!merged.metadataIncomingWins || merged.kind != incomingSnap.kind)
    }

private fun growOnlyMetadataExtendsIncoming(
    existingMetadataJson: String,
    mergedMetadataJson: String,
    incomingMeta: JsonObject?,
): Boolean {
    val checkFoundIn = mayContainFoundInKey(existingMetadataJson)
    val checkDiscussions = mayContainDiscussionsKey(existingMetadataJson)
    val checkEditedFeedSettings = mayContainUserEditedFeedSettingsKey(existingMetadataJson)
    val checkEpubPosition = mayContainEpubPositionKey(existingMetadataJson)
    val hasListGrowOnly = checkFoundIn || checkDiscussions || checkEditedFeedSettings
    if (!hasListGrowOnly && !checkEpubPosition) return false
    val incomingMetaJson = incomingMeta?.toString()
    val foundInExtends =
        checkFoundIn && foundInExtendsIncoming(mergedMetadataJson, incomingMetaJson)
    val discussionsExtend =
        checkDiscussions && discussionsExtendIncoming(mergedMetadataJson, incomingMetaJson)
    val editedFeedSettingsExtend =
        checkEditedFeedSettings &&
            userEditedFeedSettingsExtendIncoming(mergedMetadataJson, incomingMetaJson)
    val listExtends = foundInExtends || discussionsExtend || editedFeedSettingsExtend
    return listExtends ||
        checkEpubPosition && epubPositionExtendsIncoming(mergedMetadataJson, incomingMetaJson)
}

private fun epubPositionExtendsIncoming(
    mergedMetadataJson: String,
    incomingMetaJson: String?,
): Boolean {
    val mergedPosition = extractEpubPosition(mergedMetadataJson) ?: return false
    val incomingPosition = incomingMetaJson?.let(::extractEpubPosition)
    return mergedPosition != incomingPosition
}

private fun userEditedFeedSettingsExtendIncoming(
    mergedMetadataJson: String,
    incomingMetaJson: String?,
): Boolean {
    val mergedFields = extractUserEditedFeedSettings(mergedMetadataJson)
    if (mergedFields.isEmpty()) return false
    val incomingFields = extractUserEditedFeedSettings(incomingMetaJson)
    return mergedFields != incomingFields
}

private fun foundInExtendsIncoming(
    mergedMetadataJson: String,
    incomingMetaJson: String?,
): Boolean {
    val mergedFoundIn = extractFoundInSources(mergedMetadataJson)
    if (mergedFoundIn.isEmpty()) return false
    val incomingFoundIn = extractFoundInSources(incomingMetaJson)
    return mergedFoundIn != incomingFoundIn
}

private fun discussionsExtendIncoming(
    mergedMetadataJson: String,
    incomingMetaJson: String?,
): Boolean {
    val mergedDiscussions = extractDiscussionsForEntry(mergedMetadataJson, null)
    if (mergedDiscussions.isEmpty()) return false
    val incomingUrls =
        extractDiscussionsForEntry(incomingMetaJson, null).mapNotNullTo(HashSet()) { link ->
            canonicalizeSyncUrl(link.url).takeIf(String::isNotEmpty)
        }
    return mergedDiscussions.any { link ->
        val canon = canonicalizeSyncUrl(link.url)
        canon.isNotEmpty() && canon !in incomingUrls
    }
}

private fun mergedEntryMatchesIncoming(
    merged: FfiMergedEntryFields,
    existingTitle: String,
    incomingSnap: FfiEntryBibliographicSnapshot,
    mergedMetadataJson: String,
    sanitizedIncomingMeta: JsonObject?,
    nowMs: Long,
): Boolean {
    if (!mergedBiblioMatchesIncoming(merged, existingTitle, incomingSnap, nowMs)) return false
    val normalizedIncomingMeta =
        mergeEntryMetadataJson(
            existingJson = EMPTY_JSON_OBJECT,
            incomingMeta = sanitizedIncomingMeta,
            incomingWins = true,
        )
    return mergedMetadataObjectsEquivalent(
        mergedObj = parseMetadataJsonObject(mergedMetadataJson),
        incomingObj = parseMetadataJsonObject(normalizedIncomingMeta),
    )
}

private fun mergedBiblioMatchesIncoming(
    merged: FfiMergedEntryFields,
    existingTitle: String,
    incomingSnap: FfiEntryBibliographicSnapshot,
    nowMs: Long,
): Boolean {
    val clampedIncPublished =
        incomingSnap.publishedAt?.let { hlcClampIncomingUpperTimestampIso(it, nowMs) }
    val cleanIncTitle = incomingSnap.title.trim().ifEmpty { existingTitle }
    val cleanIncCreators = incomingSnap.creators.mapNotNull { it.trim().takeIf(String::isNotEmpty) }
    val cleanIncSummary = incomingSnap.summary?.trim()?.takeIf(String::isNotEmpty)
    val expectedIncYear =
        incomingSnap.releaseYear
            ?: incomingSnap.editedHlc?.let { extractYearPrefix(clampedIncPublished) }
    val coreMatches =
        merged.kind == incomingSnap.kind &&
            merged.title == cleanIncTitle &&
            merged.creators == cleanIncCreators
    val linkMatches =
        merged.url == incomingSnap.url &&
            sameOptionalTimestamp(merged.publishedAt, clampedIncPublished) &&
            merged.releaseYear == expectedIncYear
    val detailMatches =
        merged.summary == cleanIncSummary &&
            merged.thumbnailUrl == incomingSnap.thumbnailUrl &&
            merged.editedHlc == incomingSnap.editedHlc
    return coreMatches && linkMatches && detailMatches
}

private fun mergedMetadataObjectsEquivalent(
    mergedObj: JsonObject?,
    incomingObj: JsonObject?,
): Boolean {
    if (mergedObj == incomingObj) return true
    if (mergedObj == null || incomingObj == null) return false
    val mergedWithoutDisc = mergedObj.filterKeys { it != METADATA_KEY_DISCUSSIONS }
    val incomingWithoutDisc = incomingObj.filterKeys { it != METADATA_KEY_DISCUSSIONS }
    val mergedHasDisc = METADATA_KEY_DISCUSSIONS in mergedObj
    val incomingHasDisc = METADATA_KEY_DISCUSSIONS in incomingObj
    return mergedWithoutDisc == incomingWithoutDisc && mergedHasDisc == incomingHasDisc
}

private fun buildExistingBibliographicSnapshot(
    existing: EntryEntity
): FfiEntryBibliographicSnapshot =
    FfiEntryBibliographicSnapshot(
        kind = existing.kind,
        title = existing.title,
        creators = decodeCreatorsJson(existing.creatorsJson),
        url = existing.url,
        publishedAt = existing.publishedAt,
        releaseYear = existing.releaseYear,
        summary = existing.summary,
        thumbnailUrl = existing.thumbnailUrl,
        editedHlc = extractEntryEditedHlc(existing.metadataJson),
        hlc = existing.hlc,
    )

private fun buildIncomingBibliographicSnapshot(
    rec: SyncEntryRecordDto,
    resolvedKind: EntryKind,
    cleanTitle: String,
    entryHlc: String,
    incomingEditedHlc: String?,
): FfiEntryBibliographicSnapshot =
    FfiEntryBibliographicSnapshot(
        kind = resolvedKind.wireValue,
        title = cleanTitle,
        creators = rec.creators,
        url = rec.url?.trim()?.takeIf { it.isNotEmpty() },
        publishedAt = rec.publishedAt?.trim()?.takeIf { it.isNotEmpty() },
        releaseYear = rec.releaseYear,
        summary = normalizeIncomingSyncSummary(rec.summary),
        thumbnailUrl = sanitizeIncomingSyncThumbnailUrl(rec),
        editedHlc = incomingEditedHlc,
        hlc = entryHlc,
    )

internal suspend fun mergeIncomingSpecInDao(
    txCtx: SyncTransactionContext,
    targetId: String,
    specDto: SyncCollectionSpecDto,
    effectiveRole: CollectionRole,
    resolvedKind: EntryKind,
    existingEntry: EntryEntity?,
    entryIncomingWins: Boolean,
    mergedEntryTitle: String? = null,
) {
    if (existingEntry != null && !entryIncomingWins) return
    val dao = txCtx.dao
    val existing = txCtx.specsById()[targetId]
    val cleanColor = normalizeHexColorTolerant(specDto.color) ?: existing?.color
    if (isProtectedSystemCollectionId(targetId)) {
        if (existingEntry == null) {
            mergeProtectedSystemSpecInDao(txCtx, targetId, cleanColor)
        }
    } else if (existing == null || !isProtectedSpec(existing)) {
        val cleanSlug =
            if (effectiveRole == CollectionRole.TAG) {
                val entryTitle = mergedEntryTitle ?: dao.getEntryById(targetId)?.title.orEmpty()
                "$TAG_SLUG_PREFIX${normalizeTagName(entryTitle)}"
            } else {
                specDto.slug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
                    ?: existing?.slug
            }
        val updatedSpec =
            CollectionSpecEntity(
                collectionId = targetId,
                slug = cleanSlug,
                role = effectiveRole.wireValue,
                ruleJson = null,
                color = cleanColor,
            )
        val persistedSpec = upsertCollectionSpecDirect(dao, updatedSpec, existing)
        txCtx.onSpecUpserted(persistedSpec)
        insertIncomingSpecIdentifier(
            dao = dao,
            targetId = targetId,
            role = effectiveRole,
            resolvedKind = resolvedKind,
            cleanSlug = cleanSlug,
            persistedSlug = persistedSpec.slug,
            existingSlug = existing?.slug,
        )
    }
}

private suspend fun insertIncomingSpecIdentifier(
    dao: RocheDao,
    targetId: String,
    role: CollectionRole,
    resolvedKind: EntryKind,
    cleanSlug: String?,
    persistedSlug: String?,
    existingSlug: String?,
) {
    if (cleanSlug.isNullOrEmpty() || persistedSlug != cleanSlug) return
    if (role == CollectionRole.TAG) {
        val tagVal = cleanSlug.removePrefix(TAG_SLUG_PREFIX)
        val alreadyMatches =
            existingSlug == persistedSlug &&
                dao.getEntryIdByIdentifier(IDENT_SCHEME_TAG, tagVal) == targetId
        if (tagVal.isNotEmpty() && !alreadyMatches) {
            dao.replaceEntryIdentifier(targetId, IDENT_SCHEME_TAG, tagVal)
        }
    } else if (resolvedKind == EntryKind.COLLECTION) {
        dao.insertEntryIdentifierIgnore(
            EntryIdentifierEntity(IDENT_SCHEME_SLUG, cleanSlug, targetId)
        )
    }
}

private suspend fun mergeProtectedSystemSpecInDao(
    txCtx: SyncTransactionContext,
    targetId: String,
    cleanColor: String?,
) {
    if (targetId != STARRED_COLLECTION_ID && targetId != WANT_TO_READ_COLLECTION_ID) return
    val isStarred = targetId == STARRED_COLLECTION_ID
    val slug = if (isStarred) STARRED_SLUG else WANT_TO_READ_SLUG
    val spec =
        CollectionSpecEntity(
            collectionId = targetId,
            slug = slug,
            role = if (isStarred) CollectionRole.LIST.wireValue else CollectionRole.WANT.wireValue,
            ruleJson = null,
            color = cleanColor,
        )
    val persisted = upsertCollectionSpecDirect(txCtx.dao, spec, txCtx.specsById()[targetId])
    txCtx.onSpecUpserted(persisted)
    txCtx.dao.insertEntryIdentifierIgnore(EntryIdentifierEntity(IDENT_SCHEME_SLUG, slug, targetId))
}

internal fun resolveIncomingStateHlc(
    txCtx: SyncTransactionContext,
    rec: SyncEntryRecordDto,
    stateDto: SyncEntryStateDto,
): String =
    txCtx.resolveHlc(
        stateDto.hlc,
        stateDto.interactionUpdatedAt ?: rec.updatedAt ?: rec.createdAt,
    )

internal fun buildMergedEntryContentEntity(
    targetId: String,
    existingContent: EntryContentEntity?,
    contentDto: SyncEntryContentDto?,
    summary: String?,
    entryIncomingWins: Boolean,
    authority: EditMergeAuthority = EditMergeAuthority.UNEDITED,
): EntryContentEntity? {
    if (contentDto == null) return null
    val richerHtml =
        pickRicherString(existingContent?.contentHtml, contentDto.contentHtml)
            ?.take(MAX_SQLITE_HTML_CHARS)
    val rawType =
        resolveMergedContentType(existingContent, contentDto, entryIncomingWins, authority)
    val mergedAudio = resolveMergedAudioUrl(existingContent, contentDto, entryIncomingWins)
    val mergedVideo = resolveMergedVideoUrl(existingContent, contentDto, rawType, entryIncomingWins)
    val mergedDuration =
        resolveMergedMediaDuration(
            existingContent = existingContent,
            contentDto = contentDto,
            rawType = rawType,
            mergedAudio = mergedAudio,
            mergedVideo = mergedVideo,
            summary = summary,
            richerHtml = richerHtml,
            entryIncomingWins = entryIncomingWins,
        )
    return EntryContentEntity(
        entryId = targetId,
        contentType = rawType,
        contentText = existingContent?.contentText,
        contentHtml = richerHtml,
        audioUrl = mergedAudio,
        videoUrl = mergedVideo,
        duration = mergedDuration,
        thumbnailMediaId = existingContent?.thumbnailMediaId,
        fallbackFeedTitle = existingContent?.fallbackFeedTitle,
    )
}

private fun resolveMergedMediaDuration(
    existingContent: EntryContentEntity?,
    contentDto: SyncEntryContentDto,
    rawType: String,
    mergedAudio: String?,
    mergedVideo: String?,
    summary: String?,
    richerHtml: String?,
    entryIncomingWins: Boolean,
): String? {
    val hasAudio = !mergedAudio.isNullOrBlank() || isAudioContentWire(rawType)
    val hasVideo =
        !mergedVideo.isNullOrBlank() ||
            rawType.equals(ContentType.VIDEO.wireValue, ignoreCase = true)
    val hasMedia = hasAudio || hasVideo
    val hadExistingAudio =
        isAudioContentWire(existingContent?.contentType) ||
            !existingContent?.audioUrl.isNullOrBlank()
    val lostAudio = entryIncomingWins && hadExistingAudio && !hasMedia
    val canUseIncoming =
        existingContent == null ||
            entryIncomingWins ||
            parseDurationToSecondsLong(existingContent.duration) == null
    val effectiveWireDuration =
        contentDto.duration
            ?.takeIf { canUseIncoming && hasMedia }
            ?.let(::formatDurationSecondsLabel)
    return resolveSyncedContentDuration(
        contentType = rawType,
        wireDuration = effectiveWireDuration,
        existingDuration = if (lostAudio) null else existingContent?.duration,
        summary = summary,
        contentText = existingContent?.contentText,
        contentHtml = richerHtml,
    )
}

private fun resolveMergedVideoUrl(
    existingContent: EntryContentEntity?,
    contentDto: SyncEntryContentDto,
    mergedContentType: String,
    entryIncomingWins: Boolean,
): String? {
    val incomingVideo = sanitizePublicHttpUrl(contentDto.videoUrl)
    val existingVideo = existingContent?.videoUrl?.trim()?.takeIf { it.isNotEmpty() }
    val preserveLegacyVideo =
        contentDto.videoUrl == null &&
            mergedContentType.equals(ContentType.VIDEO.wireValue, ignoreCase = true) &&
            existingVideo != null
    return when {
        preserveLegacyVideo -> existingVideo
        existingContent == null || entryIncomingWins -> incomingVideo
        existingVideo != null -> existingVideo
        else -> incomingVideo
    }
}

private fun isAudioContentWire(raw: String?): Boolean =
    raw.equals(ContentType.AUDIO.wireValue, ignoreCase = true) ||
        raw.equals(EntryKind.PODCAST.wireValue, ignoreCase = true)

private fun resolveMergedAudioUrl(
    existingContent: EntryContentEntity?,
    contentDto: SyncEntryContentDto,
    entryIncomingWins: Boolean,
): String? {
    val incomingAudio = sanitizePublicHttpUrl(contentDto.audioUrl)
    val existingAudio = existingContent?.audioUrl
    val isExistingAudioType = isAudioContentWire(existingContent?.contentType)
    return when {
        existingContent == null || entryIncomingWins -> incomingAudio
        !existingAudio.isNullOrBlank() -> existingAudio
        isExistingAudioType -> incomingAudio
        else -> null
    }
}

private fun resolveMergedContentType(
    existingContent: EntryContentEntity?,
    contentDto: SyncEntryContentDto,
    entryIncomingWins: Boolean,
    authority: EditMergeAuthority,
): String {
    val incomingType = contentDto.contentType.takeIf { it.isNotBlank() }
    val existingType = existingContent?.contentType?.takeIf { it.isNotBlank() }
    val isMonotoneArticleToEpub =
        authority == EditMergeAuthority.UNEDITED && isArticleEpubPair(existingType, incomingType)
    return when {
        isMonotoneArticleToEpub -> ContentType.EPUB.wireValue
        existingContent == null || entryIncomingWins ->
            incomingType ?: existingType ?: DEFAULT_CONTENT_TYPE
        else -> existingType ?: incomingType ?: DEFAULT_CONTENT_TYPE
    }
}

private fun isArticleEpubPair(existingType: String?, incomingType: String?): Boolean {
    val existingNorm = existingType?.trim()?.lowercase(Locale.ROOT)
    val incomingNorm = incomingType?.trim()?.lowercase(Locale.ROOT)
    val articleWire = ContentType.ARTICLE.wireValue
    val epubWire = ContentType.EPUB.wireValue
    return existingNorm == articleWire && incomingNorm == epubWire ||
        existingNorm == epubWire && incomingNorm == articleWire
}

internal fun buildMergedEntryStateIfAccepted(
    txCtx: SyncTransactionContext,
    targetId: String,
    existingState: EntryStateEntity?,
    rec: SyncEntryRecordDto,
    stateDto: SyncEntryStateDto,
    mergedEntry: EntryEntity,
): EntryStateEntity? {
    val stateHlc = resolveIncomingStateHlc(txCtx, rec, stateDto)
    val hlcCmp =
        if (existingState == null || existingState.hlc.isBlank()) {
            1
        } else {
            compareHlc(stateHlc, existingState.hlc)
        }
    if (existingState != null && hlcCmp < 0) return null

    val clampedReadAt = hlcClampIncomingTimestampIso(stateDto.readAt, txCtx.nowMs)
    val clampedInteractionUpdatedAt =
        hlcClampIncomingTimestampIso(stateDto.interactionUpdatedAt, txCtx.nowMs)
    val mergedUpdatedAt =
        clampedInteractionUpdatedAt ?: mergedEntry.updatedAt.ifBlank { txCtx.nowIso }
    return buildMergedEntryStateEntity(
            targetId = targetId,
            existingState = existingState,
            incomingSnap =
                FfiEntryStateSnapshot(
                    inboxState =
                        normalizeInboxState(stateDto.inboxState, fallback = INBOX_STATE_UNREAD),
                    readAt = clampedReadAt,
                    progress = stateDto.progress,
                    interactionUpdatedAt = clampedInteractionUpdatedAt,
                    hlc = stateHlc,
                ),
            hlcCmp = hlcCmp,
            mergedUpdatedAt = mergedUpdatedAt,
            nowMs = txCtx.nowMs,
        )
        .copy(sortTs = mergedEntry.publishedAt ?: mergedEntry.createdAt)
}

private fun buildMergedEntryStateEntity(
    targetId: String,
    existingState: EntryStateEntity?,
    incomingSnap: FfiEntryStateSnapshot,
    hlcCmp: Int,
    mergedUpdatedAt: String,
    nowMs: Long,
): EntryStateEntity {
    val merged =
        crdtResolveMergedEntryState(
            existing = existingState?.toFfiEntryStateSnapshot(),
            incoming = incomingSnap,
            nowMs = nowMs,
        )
    val isLocalDirty =
        existingState != null &&
            hlcCmp == 0 &&
            !equalHlcMatchesIncoming(merged, crdtResolveMergedEntryState(null, incomingSnap, nowMs))
    return EntryStateEntity(
        entryId = targetId,
        inboxState = merged.inboxState,
        readAt = merged.readAt,
        progress = normalizeProgressZero(merged.progress),
        interactionUpdatedAt = merged.interactionUpdatedAt,
        updatedAt = mergedUpdatedAt,
        isCachedOffline = existingState?.isCachedOffline ?: false,
        hlc = merged.hlc,
        isLocalDirty = isLocalDirty,
    )
}

internal fun normalizeProgressZero(progress: Double): Double =
    if (progress == 0.0) 0.0 else progress

private fun equalHlcMatchesIncoming(
    merged: FfiEntryStateSnapshot,
    incomingEffective: FfiEntryStateSnapshot,
): Boolean {
    val sameStateAndProgress =
        merged.inboxState == incomingEffective.inboxState &&
            merged.progress == incomingEffective.progress
    val sameTimestamps =
        sameOptionalTimestamp(merged.readAt, incomingEffective.readAt) &&
            sameOptionalTimestamp(
                merged.interactionUpdatedAt,
                incomingEffective.interactionUpdatedAt,
            )
    return sameStateAndProgress && sameTimestamps
}

internal fun EntryStateEntity.toFfiEntryStateSnapshot(): FfiEntryStateSnapshot =
    FfiEntryStateSnapshot(
        inboxState = normalizeInboxState(inboxState, fallback = INBOX_STATE_NONE),
        readAt = readAt,
        progress = progress,
        interactionUpdatedAt = interactionUpdatedAt,
        hlc = hlc,
    )

internal fun normalizeInboxState(raw: String?, fallback: String): String =
    crdtNormalizeInboxState(raw, fallback)

private fun resolveSyncedContentDuration(
    contentType: String,
    wireDuration: String?,
    existingDuration: String?,
    summary: String?,
    contentText: String?,
    contentHtml: String?,
): String? =
    resolveArticleDuration(
        existingDuration = wireDuration ?: existingDuration,
        isArticle = ContentType.fromWireValue(contentType) == ContentType.ARTICLE,
        hasExtendedContent =
            summary.orEmpty().length > LIST_PREVIEW_SUMMARY_CHARS ||
                contentText.orEmpty().length > LIST_PREVIEW_TEXT_CHARS ||
                contentHtml.orEmpty().length > LIST_PREVIEW_HTML_CHARS,
        fallbackTextSource = contentText ?: contentHtml ?: summary.orEmpty(),
    )

internal suspend fun mergeIncomingIdentifiersInDao(
    dao: RocheDao,
    mergedEntry: EntryEntity,
    rec: SyncEntryRecordDto,
    existingEntry: EntryEntity?,
    editAuthority: EditMergeAuthority,
    idRemap: Map<String, String> = emptyMap(),
) {
    val targetId = mergedEntry.id
    val mergedInto = mergedEntry.mergedIntoId?.trim()?.takeIf { it.isNotEmpty() }
    val identOwner = mergedInto?.takeIf { dao.getEntryById(it) != null } ?: targetId
    val resolvedKind = EntryKind.fromWireValue(mergedEntry.kind)
    val cleanUrl = rec.url?.trim()?.takeIf { it.isNotEmpty() }
    val isPlainEntry = rec.feedSource == null && rec.collectionSpec == null
    if (editAuthority == EditMergeAuthority.INCOMING_EDIT && isPlainEntry) {
        val existingKind = existingEntry?.let { EntryKind.fromWireValue(it.kind) } ?: resolvedKind
        clearEditableDocIdentsInDao(dao, identOwner)
        if (mergedEntry.url != existingEntry?.url && !existingEntry?.url.isNullOrBlank()) {
            deleteSingleUrlIdentifier(dao, identOwner, existingKind, existingEntry.url)
        }
    }
    val rows =
        collectIncomingIdentRows(
            identOwner = identOwner,
            resolvedKind = resolvedKind,
            rec = rec,
            cleanUrl = cleanUrl,
            editAuthority = editAuthority,
            isPlainEntry = isPlainEntry,
            idRemap = idRemap,
        )
    if (rows.isNotEmpty()) {
        dao.insertEntryIdentifiersIgnore(rows.distinctBy { it.scheme to it.value })
    }
}

private suspend fun clearEditableDocIdentsInDao(dao: RocheDao, identOwner: String) {
    dao.deleteEntryIdentifiersByScheme(SCHEME_DOI, identOwner)
    dao.deleteEntryIdentifiersByScheme(SCHEME_ISBN, identOwner)
    dao.deleteEntryIdentifiersByScheme(SCHEME_ARXIV, identOwner)
}

private suspend fun deleteSingleUrlIdentifier(
    dao: RocheDao,
    identOwner: String,
    existingKind: EntryKind,
    existingUrl: String,
) {
    val oldNorm = normalizeIdentifierValue(existingKind, IDENT_SCHEME_URL, existingUrl)
    if (oldNorm.isEmpty()) return
    dao.deleteEntryIdentifier(identOwner, IDENT_SCHEME_URL, oldNorm)
}

internal fun omitsSharedUrlIdentityForDto(
    resolvedKind: EntryKind,
    idents: List<EntryIdentifierDto>,
): Boolean =
    resolvedKind == EntryKind.PODCAST_EPISODE &&
        idents.any { normalizeIdentifierScheme(it.scheme) == SCHEME_FEED_GUID } &&
        idents.none { normalizeIdentifierScheme(it.scheme) == IDENT_SCHEME_URL }

internal fun omitsSharedUrlIdentityForPreprocessed(
    resolvedKind: EntryKind,
    idents: List<PreNormalizedIdent>,
): Boolean =
    resolvedKind == EntryKind.PODCAST_EPISODE &&
        idents.any { it.scheme == SCHEME_FEED_GUID } &&
        idents.none { it.scheme == IDENT_SCHEME_URL }

internal fun shouldPreserveOmittedUrlIdentity(
    resolvedKind: EntryKind,
    identRows: List<EntryIdentifierEntity>,
): Boolean =
    resolvedKind == EntryKind.PODCAST_EPISODE &&
        identRows.any { it.scheme == SCHEME_FEED_GUID } &&
        identRows.none { it.scheme == IDENT_SCHEME_URL }

internal fun collectPreprocessedWorkIdentRows(
    identOwner: String,
    pre: PreprocessedWorkEntry,
    editAuthority: EditMergeAuthority,
    idRemap: Map<String, String>,
): List<EntryIdentifierEntity> = buildList {
    val protectEdited = editAuthority == EditMergeAuthority.EXISTING_EDIT
    for (ident in pre.normalizedIdents) {
        toPreprocessedWorkIdentRow(identOwner, ident, protectEdited, idRemap)?.let(::add)
    }
    if (!protectEdited && pre.cleanUrl != null) {
        appendPreprocessedUrlIdents(
            identOwner = identOwner,
            pre = pre,
            includeUrl = !shouldPreserveOmittedUrlIdentity(pre.resolvedKind, this),
            includeArxiv = editAuthority != EditMergeAuthority.INCOMING_EDIT,
            out = this,
        )
    }
}

private fun toPreprocessedWorkIdentRow(
    identOwner: String,
    ident: PreNormalizedIdent,
    protectEdited: Boolean,
    idRemap: Map<String, String>,
): EntryIdentifierEntity? {
    if (protectEdited && crdtIsEditableIdentScheme(ident.scheme)) return null
    val value =
        if (ident.scheme == SCHEME_FEED_GUID) {
            remapFeedGuidValue(ident.rawNormalizedValue, idRemap)
        } else {
            ident.rawNormalizedValue
        }
    return value
        .takeIf { it.isNotEmpty() }
        ?.let { EntryIdentifierEntity(ident.scheme, it, identOwner) }
}

private fun appendPreprocessedUrlIdents(
    identOwner: String,
    pre: PreprocessedWorkEntry,
    includeUrl: Boolean,
    includeArxiv: Boolean,
    out: MutableList<EntryIdentifierEntity>,
) {
    if (includeUrl) {
        pre.canonUrl?.let { out.add(EntryIdentifierEntity(IDENT_SCHEME_URL, it, identOwner)) }
    }
    if (includeArxiv) {
        pre.arxivIdFromUrl?.let { out.add(EntryIdentifierEntity(SCHEME_ARXIV, it, identOwner)) }
    }
}

internal fun collectIncomingIdentRows(
    identOwner: String,
    resolvedKind: EntryKind,
    rec: SyncEntryRecordDto,
    cleanUrl: String?,
    editAuthority: EditMergeAuthority,
    isPlainEntry: Boolean,
    idRemap: Map<String, String>,
): List<EntryIdentifierEntity> = buildList {
    val protectEdited = editAuthority == EditMergeAuthority.EXISTING_EDIT
    for (ident in rec.identifiers) {
        toValidIncomingIdentRow(identOwner, resolvedKind, ident, protectEdited, idRemap)?.let(::add)
    }
    if (!protectEdited && isPlainEntry && cleanUrl != null) {
        appendUrlDerivedIdents(
            identOwner = identOwner,
            cleanUrl = cleanUrl,
            includeUrl = !shouldPreserveOmittedUrlIdentity(resolvedKind, this),
            includeArxiv = editAuthority != EditMergeAuthority.INCOMING_EDIT,
            out = this,
        )
    }
}

private fun toValidIncomingIdentRow(
    identOwner: String,
    resolvedKind: EntryKind,
    ident: EntryIdentifierDto,
    protectEdited: Boolean,
    idRemap: Map<String, String>,
): EntryIdentifierEntity? {
    val scheme = normalizeIdentifierScheme(ident.scheme)
    val isBlockedScheme = scheme.isEmpty() || crdtIsReservedSyncIdentScheme(scheme)
    val isProtectedEdit = protectEdited && crdtIsEditableIdentScheme(scheme)
    if (isBlockedScheme || isProtectedEdit) return null
    val normalized = normalizeIdentifierValue(resolvedKind, scheme, ident.value)
    val value =
        if (scheme == SCHEME_FEED_GUID) remapFeedGuidValue(normalized, idRemap) else normalized
    return value.takeIf { it.isNotEmpty() }?.let { EntryIdentifierEntity(scheme, it, identOwner) }
}

private fun appendUrlDerivedIdents(
    identOwner: String,
    cleanUrl: String,
    includeUrl: Boolean,
    includeArxiv: Boolean,
    out: MutableList<EntryIdentifierEntity>,
) {
    if (includeUrl) {
        canonicalizeSyncUrl(cleanUrl)
            .takeIf { it.isNotEmpty() }
            ?.let { out.add(EntryIdentifierEntity(IDENT_SCHEME_URL, it, identOwner)) }
    }
    if (includeArxiv) {
        extractArxivIdentifier(cleanUrl)?.let {
            out.add(EntryIdentifierEntity(SCHEME_ARXIV, it, identOwner))
        }
    }
}

internal fun remapFeedGuidValue(rawValue: String, idRemap: Map<String, String>): String {
    val sepIdx = if (idRemap.isEmpty()) -1 else rawValue.indexOf(':')
    val remapped = if (sepIdx > 0) idRemap[rawValue.substring(0, sepIdx)] else null
    return if (remapped != null) "$remapped${rawValue.substring(sepIdx)}" else rawValue
}

internal fun shouldIncomingWinHlc(
    incomingHlc: String,
    localHlc: String?,
    localDirty: Boolean,
): Boolean = crdtShouldIncomingWinHlc(incomingHlc, localHlc, localDirty)
