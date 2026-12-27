package com.grayvines.roche.data.sync

import com.grayvines.roche.core.coreJson
import com.grayvines.roche.core.decodeCreatorsJson
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.isUrlPlaceholderFeedTitle
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentSyncMetaRow
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncCollectionGeneratorDto
import com.grayvines.roche.data.remote.SyncCollectionSpecDto
import com.grayvines.roche.data.remote.SyncComparisonDto
import com.grayvines.roche.data.remote.SyncConsumptionLogDto
import com.grayvines.roche.data.remote.SyncEntryContentDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncEntryStateDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.remote.SyncTombstoneDto
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.NewEpisodesAction
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.model.sanitizePodcastFilter
import com.grayvines.roche.model.sanitizePodcastMinDuration
import com.grayvines.roche.model.sanitizePodcastPlaybackSpeed
import com.grayvines.roche.model.sanitizePodcastSkipSeconds
import java.util.Locale
import kotlinx.serialization.json.JsonObject
import uniffi.roche_core_ffi.FfiSyncProtocolLimits

internal fun buildPartitionedWireEntries(
    txSnap: OutgoingTxSnapshot,
    limits: FfiSyncProtocolLimits,
    caches: OutgoingBatchCaches,
): PartitionedOutgoingEntries {
    val maxInlineHtmlBytes = limits.maxInlineHtmlBytes.toInt()
    val wireEntries =
        txSnap.budgetEntries.map { entry ->
            toSyncEntryRecordDto(
                entry = entry,
                txSnap = txSnap,
                maxInlineHtmlBytes = maxInlineHtmlBytes,
                caches = caches,
            )
        }
    return PartitionedOutgoingEntries(
        budgetEntries = txSnap.budgetEntries,
        wireEntries = wireEntries,
        countOverflowIds = txSnap.countOverflowIds,
        byteOverflowIds = txSnap.byteOverflowIds,
        quarantineDeferredIds = txSnap.quarantineDeferredIds,
        usedBytes = txSnap.entriesUsedBytes,
    )
}

private fun toSyncEntryRecordDto(
    entry: EntryEntity,
    txSnap: OutgoingTxSnapshot,
    maxInlineHtmlBytes: Int,
    caches: OutgoingBatchCaches,
): SyncEntryRecordDto {
    val snap = txSnap.snap
    val isUnsyncedFeed = entry.id in txSnap.slices.unsyncedFeedIds
    val stripInboxPayload = entry.id in txSnap.strippedEntryIds
    val state = snap.statesById[entry.id]

    val rawContentMeta = if (stripInboxPayload) null else txSnap.contentMetaById[entry.id]
    val rawContentHtml = if (stripInboxPayload) null else txSnap.contentHtmlById[entry.id]
    val rawState = if (stripInboxPayload) null else state
    val rawSpec = if (isUnsyncedFeed) null else snap.specsById[entry.id]
    val rawFeedSource = if (isUnsyncedFeed) null else snap.feedSourcesById[entry.id]
    val safeUrl = resolveSafeOutgoingEntryUrl(entry, stripInboxPayload, caches)
    val safeThumb =
        if (stripInboxPayload) null else entry.thumbnailUrl?.trim()?.takeIf(::isSyncablePublicUrl)
    val safeIdents =
        filterSyncableIdentifiers(txSnap.identsByEntryId[entry.id].orEmpty(), stripInboxPayload)

    return SyncEntryRecordDto(
        id = entry.id,
        kind = entry.kind,
        title = entry.title,
        creators = decodeCreatorsJson(entry.creatorsJson),
        url = safeUrl,
        publishedAt = entry.publishedAt,
        releaseYear = entry.releaseYear,
        summary = entry.summary,
        thumbnailUrl = safeThumb,
        metadata = decodeEntryMetadataObject(entry.metadataJson),
        identifiers = safeIdents,
        mergedIntoId = entry.mergedIntoId,
        createdAt = entry.createdAt,
        updatedAt = entry.updatedAt,
        hlc = entry.hlc,
        content =
            rawContentMeta?.let { toSyncEntryContentDto(it, rawContentHtml, maxInlineHtmlBytes) },
        state = rawState?.let(::toSyncEntryStateDto),
        collectionSpec = rawSpec?.let(::toSyncCollectionSpecDto),
        feedSource = rawFeedSource?.let(::toSyncFeedSourceDto),
    )
}

private fun resolveSafeOutgoingEntryUrl(
    entry: EntryEntity,
    stripInboxPayload: Boolean,
    caches: OutgoingBatchCaches,
): String? {
    val rawUrl = entry.url ?: return null
    return if (stripInboxPayload) {
        rawUrl.takeIf { isSyncablePublicUrl(it) }
    } else {
        rawUrl.takeIf { caches.isEntryUrlSyncable(entry) }
    }
}

private fun filterSyncableIdentifiers(
    idents: List<EntryIdentifierDto>,
    stripInboxPayload: Boolean,
): List<EntryIdentifierDto> = idents.filter { ident ->
    when (ident.scheme.lowercase(Locale.ROOT)) {
        "feed_url" -> isSyncablePublicUrl(ident.value)
        "url" ->
            if (stripInboxPayload) {
                isSyncablePublicUrl(ident.value)
            } else {
                isSyncableItemUrl(ident.value)
            }
        else -> true
    }
}

private fun decodeEntryMetadataObject(metadataJson: String): JsonObject? =
    metadataJson
        .takeIf { it.isNotBlank() && it != "{}" }
        ?.let { raw ->
            runCatching { coreJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        }
        ?.takeIf { it.isNotEmpty() }

private fun toSyncEntryContentDto(
    contentMeta: EntryContentSyncMetaRow,
    contentHtml: String?,
    maxInlineHtmlBytes: Int,
): SyncEntryContentDto =
    SyncEntryContentDto(
        contentType = contentMeta.contentType,
        contentHtml = contentHtml?.let { truncateUtf8Bytes(it, maxInlineHtmlBytes) },
        audioUrl = contentMeta.audioUrl?.trim()?.takeIf(::isSyncablePublicUrl),
        videoUrl = contentMeta.videoUrl?.trim()?.takeIf(::isSyncablePublicUrl),
        duration = parseDurationToSecondsLong(contentMeta.duration),
    )

private fun toSyncEntryStateDto(state: EntryStateEntity): SyncEntryStateDto =
    SyncEntryStateDto(
        inboxState = state.inboxState,
        readAt = state.readAt?.takeIf { it.isNotBlank() },
        progress = state.progress,
        interactionUpdatedAt = state.interactionUpdatedAt?.takeIf { it.isNotBlank() },
        hlc = state.hlc,
    )

private fun toSyncCollectionSpecDto(spec: CollectionSpecEntity): SyncCollectionSpecDto =
    SyncCollectionSpecDto(
        slug = spec.slug,
        role = spec.role,
        ruleJson = spec.ruleJson,
        color = spec.color,
    )

private fun toSyncFeedSourceDto(source: FeedSourceEntity): SyncFeedSourceDto {
    val telemetry =
        normalizeOutgoingPollTelemetry(
            lastPolledAt = source.lastPolledAt,
            lastPolledBy = source.lastPolledBy,
            lastError = source.lastError,
            lastErrorBy = source.lastErrorBy,
            consecutiveFailures = source.consecutiveFailures,
        )
    return SyncFeedSourceDto(
        feedUrl = source.feedUrl,
        sourceType = source.sourceType,
        feedTitle =
            source.feedTitle?.trim()?.takeIf {
                it.isNotEmpty() && !isUrlPlaceholderFeedTitle(it, source.feedUrl)
            },
        language = source.language,
        pollInterval = source.pollInterval,
        isActive = source.isActive,
        lastPolledAt = telemetry.lastPolledAt,
        lastPolledBy = telemetry.lastPolledBy,
        lastError = telemetry.lastError,
        lastErrorBy = telemetry.lastErrorBy,
        consecutiveFailures = telemetry.consecutiveFailures,
        hlc = source.hlc,
        includeShorts = source.includeShorts,
        fetchFullContent = source.fetchFullContent,
        autoDownloadEpisodes = source.autoDownloadEpisodes,
        customPlaybackSpeed = sanitizePodcastPlaybackSpeed(source.customPlaybackSpeed),
        skipIntroSecs = sanitizePodcastSkipSeconds(source.skipIntroSecs),
        skipEndingSecs = sanitizePodcastSkipSeconds(source.skipEndingSecs),
        skipSilence = source.skipSilence,
        newEpisodesAction = NewEpisodesAction.fromWireValue(source.newEpisodesAction).wireValue,
        includeFilter = sanitizePodcastFilter(source.includeFilter),
        excludeFilter = sanitizePodcastFilter(source.excludeFilter),
        minDurationSecs = sanitizePodcastMinDuration(source.minDurationSecs),
        siteUrl = source.siteUrl?.trim()?.takeIf(::isSyncablePublicUrl),
        showInInbox = source.showInInbox,
        volumeBoost =
            VolumeBoost.toSyncWireValue(VolumeBoost.fromWireValueOrNull(source.volumeBoost)),
    )
}

internal fun toWireCollectionEntryDtos(
    rows: List<CollectionEntryEntity>
): List<SyncCollectionEntryDto> = rows.map {
    SyncCollectionEntryDto(
        collectionId = it.collectionId,
        entryId = it.entryId,
        position = it.position,
        addedAt = it.addedAt,
        hlc = it.hlc,
    )
}

internal fun toWireGeneratorDtos(
    rows: List<CollectionGeneratorEntity>
): List<SyncCollectionGeneratorDto> = rows.map {
    SyncCollectionGeneratorDto(
        collectionId = it.collectionId,
        enabled = it.enabled,
        currentEntryId = it.currentEntryId,
        drawnAt = it.drawnAt,
        updatedAt = it.updatedAt,
        hlc = it.hlc,
    )
}

internal fun toWireConsumptionLogDtos(
    rows: List<ConsumptionLogEntity>
): List<SyncConsumptionLogDto> = rows.map {
    SyncConsumptionLogDto(
        id = it.id,
        entryId = it.entryId,
        ts = it.ts,
        status = it.status,
        notes = it.notes,
        createdAt = it.createdAt,
        hlc = it.hlc,
    )
}

internal fun toWireComparisonDtos(
    rows: List<ComparisonEntity>,
    caches: OutgoingBatchCaches,
): List<SyncComparisonDto> = rows.mapNotNull { comp ->
    caches.decodeOrdering(comp)?.let { ordering ->
        SyncComparisonDto(
            id = comp.id,
            ts = comp.ts,
            scopeCollectionId = comp.scopeCollectionId,
            ordering = ordering,
            createdAt = comp.createdAt,
            hlc = comp.hlc,
        )
    }
}

internal fun toWireTombstoneDtos(rows: List<TombstoneEntity>): List<SyncTombstoneDto> = rows.map {
    SyncTombstoneDto(
        entityType = it.entityType,
        naturalKey = it.naturalKey,
        deletedAt = it.deletedAt,
        hlc = it.hlc,
    )
}
