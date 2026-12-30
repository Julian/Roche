package com.grayvines.roche.data.sync

import com.grayvines.roche.core.TOMBSTONE_ENTITY_FEED
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.deriveYoutubeFeedExternalUrl
import com.grayvines.roche.core.extractEntryEditedHlc
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.isUrlPlaceholderFeedTitle
import com.grayvines.roche.core.maxHlc
import com.grayvines.roche.core.normalizePlainText
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.copyItemTombstonesForFeedUrl
import com.grayvines.roche.data.local.entryKindForFeedTypeWire
import com.grayvines.roche.data.local.replaceEntryIdentifier
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.remote.hasPodcastSettings
import com.grayvines.roche.data.remote.hasVolumeBoost
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.NewEpisodesAction
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.model.sanitizePodcastFilter
import com.grayvines.roche.model.sanitizePodcastMinDuration
import com.grayvines.roche.model.sanitizePodcastPlaybackSpeed
import com.grayvines.roche.model.sanitizePodcastSkipSeconds
import java.util.Locale
import kotlinx.serialization.json.JsonObject
import uniffi.roche_core.EditMergeAuthority
import uniffi.roche_core.FeedTitleMergeInput
import uniffi.roche_core.FeedTitleMergeOutcome
import uniffi.roche_core_ffi.FfiPollTelemetrySnapshot
import uniffi.roche_core_ffi.crdtResolveMergedFeedSourceTitle
import uniffi.roche_core_ffi.crdtResolveMergedPollTelemetry
import uniffi.roche_core_ffi.hlcClampIncomingTimestampIso

internal const val MIN_POLL_INTERVAL_MINUTES = 5
internal const val MAX_POLL_INTERVAL_MINUTES = 1_440
private const val DEFAULT_FEED_SOURCE_TYPE = "rss"
private const val PODCAST_FEED_SOURCE_TYPE = "podcast"

internal fun clampPollIntervalMinutes(raw: Int): Int =
    raw.coerceIn(MIN_POLL_INTERVAL_MINUTES, MAX_POLL_INTERVAL_MINUTES)

internal fun canAcceptSyncedFeedUrl(
    targetId: String,
    existing: FeedSourceEntity?,
    incomingUrl: String,
    feedSourceIdByCanonUrl: Map<String, String>,
): Boolean {
    val trimmed = incomingUrl.trim()
    return when {
        trimmed.isEmpty() -> {
            false
        }
        existing != null && trimmed == existing.feedUrl -> {
            true
        }
        else -> {
            val indexedOwner = feedSourceIdByCanonUrl[canonicalizeSyncUrl(trimmed)]
            indexedOwner == null || indexedOwner == targetId
        }
    }
}

internal suspend fun mergeIncomingFeedSourceInDao(
    dao: RocheDao,
    targetId: String,
    rec: SyncEntryRecordDto,
    fsDto: SyncFeedSourceDto,
    entryHlc: String,
    ctx: IncomingEntriesMergeCtx,
) {
    val existing = ctx.txCtx.feedSourcesById()[targetId]
    val allowIncomingFeedUrl =
        canAcceptSyncedFeedUrl(targetId, existing, fsDto.feedUrl, ctx.txCtx.feedIdByCanonUrl())
    if (existing == null && !allowIncomingFeedUrl) return
    val existingEntry = dao.getEntryById(targetId)
    val fsHlc =
        if (fsDto.hlc.isBlank()) {
            entryHlc
        } else {
            ctx.txCtx.resolveHlc(fsDto.hlc, rec.updatedAt ?: rec.createdAt)
        }
    val mergeInput =
        FeedMergeParams(
            targetId = targetId,
            rec = rec,
            fsDto = fsDto,
            existingEntry = existingEntry,
            existing = existing,
            entryHlc = entryHlc,
            fsHlc = fsHlc,
            allowIncomingFeedUrl = allowIncomingFeedUrl,
        )
    val mergeResult = buildMergedFeedSourceResult(dao, mergeInput, ctx.txCtx)
    if (mergeResult.deferredUrlCollision) {
        ctx.deferredFeedUrlIds.add(targetId)
    }
    persistMergedFeedAndEntry(dao, mergeInput, mergeResult, ctx)
}

private suspend fun persistMergedFeedAndEntry(
    dao: RocheDao,
    mergeInput: FeedMergeParams,
    mergeResult: FeedSourceMergeResult,
    ctx: IncomingEntriesMergeCtx,
) {
    val targetId = mergeInput.targetId
    val existing = mergeInput.existing
    val existingEntry = mergeInput.existingEntry
    val merged = mergeResult.entity
    val urlChanged = existing != null && merged.feedUrl != existing.feedUrl
    val outcome =
        buildMergedEntryOutcome(
            rec = mergeInput.rec,
            targetId = targetId,
            resolvedKind = EntryKind.fromWireValue(mergeInput.rec.kind),
            cleanTitle = mergeInput.rec.title.trim(),
            entryHlc = mergeInput.entryHlc,
            existing = existingEntry,
            txCtx = ctx.txCtx,
        )
    val alignedEntry =
        buildAlignedFeedEntry(outcome, mergeInput, mergeResult, urlChanged, ctx.txCtx)
    if (existingEntry == null || alignedEntry != existingEntry) {
        upsertEntryDirect(dao, alignedEntry, existingEntry, ctx.txCtx)
    }
    ctx.txCtx.onEntryUpserted(alignedEntry.id)
    ensureFeedCollectionSpec(ctx.txCtx, targetId)
    if (existing == null || merged != existing) {
        dao.upsertFeedSource(merged)
    }
    if (existing != null) {
        val oldType = existing.sourceType.trim().lowercase(Locale.ROOT)
        val newType = merged.sourceType.trim().lowercase(Locale.ROOT)
        val toggledRssPodcast =
            oldType != newType &&
                (oldType == DEFAULT_FEED_SOURCE_TYPE || oldType == PODCAST_FEED_SOURCE_TYPE) &&
                (newType == DEFAULT_FEED_SOURCE_TYPE || newType == PODCAST_FEED_SOURCE_TYPE)
        if (toggledRssPodcast) {
            ctx.deferredFeedTypeReclassifications.add(targetId to newType)
        }
    }
    if (isUserVisibleFeedChange(existingEntry, alignedEntry, existing, merged)) {
        ctx.txCtx.pullAppliedChanges?.recordFeed(targetId)
    }
    updateFeedUrlIndexesAfterMerge(dao, targetId, existing, merged, urlChanged, ctx)
    ctx.syncedFeedIds.add(targetId)
    if (!mergeResult.deferredUrlCollision) {
        mergeIncomingIdentifiersInDao(
            dao = dao,
            mergedEntry = alignedEntry,
            rec = mergeInput.rec,
            existingEntry = existingEntry,
            editAuthority = outcome.authority,
            idRemap = ctx.idRemap,
        )
    }
}

private data class FeedMergeParams(
    val targetId: String,
    val rec: SyncEntryRecordDto,
    val fsDto: SyncFeedSourceDto,
    val existingEntry: EntryEntity?,
    val existing: FeedSourceEntity?,
    val entryHlc: String,
    val fsHlc: String,
    val allowIncomingFeedUrl: Boolean,
)

private data class FeedMergeDecision(
    val resolvedFeedUrl: String,
    val urlChanged: Boolean,
    val configWins: Boolean,
    val deferredUrlCollision: Boolean,
    val resolvedTitle: String?,
    val targetHlc: String,
    val healed: Boolean,
    val telemetry: FfiPollTelemetrySnapshot,
)

private data class FeedSourceMergeResult(
    val entity: FeedSourceEntity,
    val deferredUrlCollision: Boolean,
    val configWins: Boolean,
    val titleOutcome: FeedTitleMergeOutcome?,
    val healedHlc: String?,
)

private suspend fun buildMergedFeedSourceResult(
    dao: RocheDao,
    input: FeedMergeParams,
    txCtx: SyncTransactionContext,
): FeedSourceMergeResult {
    val existing = input.existing
    return if (existing == null) {
        val isUserEdited = extractEntryEditedHlc(input.rec.metadata as? JsonObject) != null
        FeedSourceMergeResult(
            entity =
                buildNewFeedSourceEntity(
                    targetId = input.targetId,
                    fsDto = input.fsDto,
                    entryTitle =
                        normalizeIncomingFeedTitle(input.rec.title, isUserEdited).orEmpty(),
                    fsHlc = input.fsHlc,
                    nowMs = txCtx.nowMs,
                    isUserEdited = isUserEdited,
                ),
            deferredUrlCollision = false,
            configWins = true,
            titleOutcome = null,
            healedHlc = null,
        )
    } else {
        mergeExistingFeedSourceResult(dao, input, existing, txCtx)
    }
}

private suspend fun mergeExistingFeedSourceResult(
    dao: RocheDao,
    input: FeedMergeParams,
    existing: FeedSourceEntity,
    txCtx: SyncTransactionContext,
): FeedSourceMergeResult {
    val configWins = shouldIncomingWinHlc(input.fsHlc, existing.hlc, existing.isLocalDirty)
    val trimmedUrl = input.fsDto.feedUrl.trim()
    val wantsUrlChange = configWins && trimmedUrl.isNotEmpty() && trimmedUrl != existing.feedUrl
    val deferredUrlCollision = wantsUrlChange && !input.allowIncomingFeedUrl
    val resolvedFeedUrl =
        if (wantsUrlChange && input.allowIncomingFeedUrl) trimmedUrl else existing.feedUrl
    val urlChanged = resolvedFeedUrl != existing.feedUrl
    val titleOutcome =
        resolveFeedTitleOutcome(
            existing = existing,
            input = input,
            trimmedUrl = trimmedUrl,
            resolvedFeedUrl = resolvedFeedUrl,
            configWins = configWins,
            urlChanged = urlChanged,
            deferredUrlCollision = deferredUrlCollision,
        )
    val healedHlc = mintHealHlcIfNeeded(dao, txCtx, input, existing, titleOutcome)
    val targetHlc =
        healedHlc ?: if (deferredUrlCollision) existing.hlc else maxHlc(input.fsHlc, existing.hlc)
    val telemetry =
        resolveMergedFeedPollTelemetry(
            existing = existing,
            fsDto = input.fsDto,
            resolvedFeedUrl = resolvedFeedUrl,
            txCtx = txCtx,
            configWins = configWins,
            urlChanged = urlChanged,
        )
    val decision =
        FeedMergeDecision(
            resolvedFeedUrl = resolvedFeedUrl,
            urlChanged = urlChanged,
            configWins = configWins,
            deferredUrlCollision = deferredUrlCollision,
            resolvedTitle = titleOutcome.feedTitle,
            targetHlc = targetHlc,
            healed = healedHlc != null,
            telemetry = telemetry,
        )
    return FeedSourceMergeResult(
        entity = assembleMergedFeedSource(existing, input.fsDto, decision, txCtx),
        deferredUrlCollision = deferredUrlCollision,
        configWins = configWins,
        titleOutcome = titleOutcome,
        healedHlc = healedHlc,
    )
}

private fun resolveFeedTitleOutcome(
    existing: FeedSourceEntity,
    input: FeedMergeParams,
    trimmedUrl: String,
    resolvedFeedUrl: String,
    configWins: Boolean,
    urlChanged: Boolean,
    deferredUrlCollision: Boolean,
): FeedTitleMergeOutcome {
    val isUserEdited = extractEntryEditedHlc(input.rec.metadata as? JsonObject) != null
    return crdtResolveMergedFeedSourceTitle(
        FeedTitleMergeInput(
            existingFeedTitle = existing.feedTitle,
            existingEntryTitle = input.existingEntry?.title,
            existingFeedUrl = existing.feedUrl,
            incomingFeedTitle = normalizeIncomingFeedTitle(input.fsDto.feedTitle, isUserEdited),
            incomingEntryTitle = normalizeIncomingFeedTitle(input.rec.title, isUserEdited),
            incomingFeedUrl = trimmedUrl,
            targetFeedUrl = resolvedFeedUrl,
            configWins = configWins,
            urlChanged = urlChanged,
            deferredUrlCollision = deferredUrlCollision,
        )
    )
}

private fun normalizeIncomingFeedTitle(raw: String?, isUserEdited: Boolean): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (isUserEdited) return trimmed
    return normalizePlainText(trimmed).ifEmpty { trimmed }
}

private suspend fun mintHealHlcIfNeeded(
    dao: RocheDao,
    txCtx: SyncTransactionContext,
    input: FeedMergeParams,
    existing: FeedSourceEntity,
    titleOutcome: FeedTitleMergeOutcome,
): String? {
    if (!titleOutcome.needsHealHlcBump) return null
    PersistedHlcClock.witnessInTx(
        dao = dao,
        nodeId = txCtx.localPeerId,
        remoteHlcValues =
            listOf(existing.hlc, input.existingEntry?.hlc, input.fsHlc, input.entryHlc),
        nowMs = txCtx.nowMs,
    )
    return txCtx.nextLocalHlc()
}

private fun buildNewFeedSourceEntity(
    targetId: String,
    fsDto: SyncFeedSourceDto,
    entryTitle: String,
    fsHlc: String,
    nowMs: Long,
    isUserEdited: Boolean = false,
): FeedSourceEntity {
    val telemetry =
        normalizePollTelemetry(
            lastPolledAt = hlcClampIncomingTimestampIso(fsDto.lastPolledAt, nowMs),
            lastPolledBy = fsDto.lastPolledBy,
            lastError = fsDto.lastError,
            lastErrorBy = fsDto.lastErrorBy,
            consecutiveFailures = fsDto.consecutiveFailures,
        )
    val trimmedUrl = fsDto.feedUrl.trim()
    val cleanFsTitle =
        normalizeIncomingFeedTitle(fsDto.feedTitle, isUserEdited)?.takeIf {
            !isUrlPlaceholderFeedTitle(it, trimmedUrl)
        }
    val cleanEntryTitle =
        entryTitle.trim().takeIf { it.isNotEmpty() && !isUrlPlaceholderFeedTitle(it, trimmedUrl) }
    val resolvedSourceType = fsDto.sourceType.ifBlank { DEFAULT_FEED_SOURCE_TYPE }
    return FeedSourceEntity(
        collectionId = targetId,
        feedUrl = trimmedUrl,
        siteUrl =
            fsDto.siteUrl?.trim()?.takeIf(::isSyncablePublicUrl)
                ?: deriveYoutubeFeedExternalUrl(trimmedUrl),
        sourceType = resolvedSourceType,
        feedTitle = cleanFsTitle ?: cleanEntryTitle,
        language = fsDto.language?.trim()?.takeIf { it.isNotEmpty() },
        pollInterval = clampPollIntervalMinutes(fsDto.pollInterval),
        isActive = fsDto.isActive,
        lastPolledAt = telemetry.lastPolledAt,
        lastPolledBy = telemetry.lastPolledBy,
        lastError = telemetry.lastError,
        lastErrorBy = telemetry.lastErrorBy,
        consecutiveFailures = telemetry.consecutiveFailures,
        autoDownloadEpisodes = fsDto.autoDownloadEpisodes ?: false,
        customPlaybackSpeed = sanitizePodcastPlaybackSpeed(fsDto.customPlaybackSpeed),
        skipIntroSecs = sanitizePodcastSkipSeconds(fsDto.skipIntroSecs ?: 0),
        skipEndingSecs = sanitizePodcastSkipSeconds(fsDto.skipEndingSecs ?: 0),
        skipSilence = fsDto.skipSilence,
        newEpisodesAction = NewEpisodesAction.fromWireValue(fsDto.newEpisodesAction).wireValue,
        includeFilter = sanitizePodcastFilter(fsDto.includeFilter),
        excludeFilter = sanitizePodcastFilter(fsDto.excludeFilter),
        minDurationSecs = sanitizePodcastMinDuration(fsDto.minDurationSecs),
        hlc = fsHlc,
        isLocalDirty = false,
        includeShorts = fsDto.includeShorts,
        fetchFullContent =
            resolvedSourceType.equals(DEFAULT_FEED_SOURCE_TYPE, ignoreCase = true) &&
                fsDto.fetchFullContent,
        showInInbox = fsDto.showInInbox ?: true,
        volumeBoost = VolumeBoost.fromWireValueOrNull(fsDto.volumeBoost)?.wireValue,
    )
}

private fun assembleMergedFeedSource(
    existing: FeedSourceEntity,
    fsDto: SyncFeedSourceDto,
    decision: FeedMergeDecision,
    txCtx: SyncTransactionContext,
): FeedSourceEntity {
    val configWins = decision.configWins
    val podcastSettings = resolveMergedPodcastSettings(existing, fsDto, configWins)
    val mergedLanguage = resolveMergedFeedLanguage(existing, fsDto, configWins)
    val mergedDirty = resolveMergedFeedDirty(existing, decision)
    val pollInterval =
        if (configWins) clampPollIntervalMinutes(fsDto.pollInterval) else existing.pollInterval
    val mergedSiteUrl =
        resolveMergedFeedSiteUrl(
            existing = existing,
            fsDto = fsDto,
            resolvedFeedUrl = decision.resolvedFeedUrl,
            txCtx = txCtx,
            configWins = configWins,
            urlChanged = decision.urlChanged,
        )
    val mergedSourceType = resolveMergedFeedSourceType(existing, fsDto, configWins)
    val mergedFetchFullContent =
        mergedSourceType.equals(DEFAULT_FEED_SOURCE_TYPE, ignoreCase = true) &&
            if (configWins) fsDto.fetchFullContent else existing.fetchFullContent
    return FeedSourceEntity(
        collectionId = existing.collectionId,
        feedUrl = decision.resolvedFeedUrl,
        siteUrl = mergedSiteUrl,
        sourceType = mergedSourceType,
        feedTitle = decision.resolvedTitle,
        language = mergedLanguage,
        pollInterval = pollInterval,
        isActive = if (configWins) fsDto.isActive else existing.isActive,
        lastPolledAt = decision.telemetry.lastPolledAt,
        lastPolledBy = decision.telemetry.lastPolledBy,
        lastError = decision.telemetry.lastError,
        lastErrorBy = decision.telemetry.lastErrorBy,
        consecutiveFailures = decision.telemetry.consecutiveFailures,
        autoDownloadEpisodes = podcastSettings.autoDownloadEpisodes,
        customPlaybackSpeed = podcastSettings.customPlaybackSpeed,
        skipIntroSecs = podcastSettings.skipIntroSecs,
        skipEndingSecs = podcastSettings.skipEndingSecs,
        skipSilence = podcastSettings.skipSilence,
        newEpisodesAction = podcastSettings.newEpisodesAction.wireValue,
        includeFilter = podcastSettings.includeFilter,
        excludeFilter = podcastSettings.excludeFilter,
        minDurationSecs = podcastSettings.minDurationSecs,
        hlc = decision.targetHlc,
        isLocalDirty = mergedDirty,
        includeShorts = if (configWins) fsDto.includeShorts else existing.includeShorts,
        fetchFullContent = mergedFetchFullContent,
        showInInbox =
            if (configWins) fsDto.showInInbox ?: existing.showInInbox else existing.showInInbox,
        volumeBoost = podcastSettings.volumeBoost?.wireValue,
    )
}

private fun resolveMergedFeedLanguage(
    existing: FeedSourceEntity,
    fsDto: SyncFeedSourceDto,
    configWins: Boolean,
): String? {
    val cleanLang = fsDto.language?.trim()?.takeIf { it.isNotEmpty() }
    return if (configWins) {
        cleanLang ?: existing.language
    } else {
        existing.language?.takeIf { it.isNotBlank() } ?: cleanLang
    }
}

private fun resolveMergedFeedDirty(
    existing: FeedSourceEntity,
    decision: FeedMergeDecision,
): Boolean =
    when {
        decision.healed -> true
        decision.deferredUrlCollision -> existing.isLocalDirty
        else -> existing.isLocalDirty && !decision.configWins
    }

private fun resolveMergedFeedSiteUrl(
    existing: FeedSourceEntity,
    fsDto: SyncFeedSourceDto,
    resolvedFeedUrl: String,
    txCtx: SyncTransactionContext,
    configWins: Boolean,
    urlChanged: Boolean,
): String? {
    val incomingSiteUrl = fsDto.siteUrl?.trim()?.takeIf(::isSyncablePublicUrl)
    val existingSiteUrl = existing.siteUrl?.trim()?.takeIf { it.isNotEmpty() }
    val incomingMatchesUrl =
        txCtx.canonicalizeSyncUrlCached(fsDto.feedUrl) ==
            txCtx.canonicalizeSyncUrlCached(resolvedFeedUrl)
    val resolved =
        when {
            urlChanged -> incomingSiteUrl
            !incomingMatchesUrl -> existingSiteUrl
            configWins -> incomingSiteUrl ?: existingSiteUrl
            else -> existingSiteUrl ?: incomingSiteUrl
        }
    return resolved ?: deriveYoutubeFeedExternalUrl(resolvedFeedUrl)
}

private fun resolveMergedFeedPollTelemetry(
    existing: FeedSourceEntity,
    fsDto: SyncFeedSourceDto,
    resolvedFeedUrl: String,
    txCtx: SyncTransactionContext,
    configWins: Boolean,
    urlChanged: Boolean,
): FfiPollTelemetrySnapshot {
    val existingNorm =
        normalizePollTelemetry(
            lastPolledAt = existing.lastPolledAt,
            lastPolledBy = existing.lastPolledBy,
            lastError = existing.lastError,
            lastErrorBy = existing.lastErrorBy,
            consecutiveFailures = existing.consecutiveFailures,
        )
    val incomingMatchesUrl =
        txCtx.canonicalizeSyncUrlCached(fsDto.feedUrl) ==
            txCtx.canonicalizeSyncUrlCached(resolvedFeedUrl)
    if (!incomingMatchesUrl) {
        return existingNorm.toFfiPollTelemetrySnapshot()
    }
    val nowMs = txCtx.nowMs
    val incomingSnap =
        FfiPollTelemetrySnapshot(
            lastPolledAt = hlcClampIncomingTimestampIso(fsDto.lastPolledAt, nowMs),
            lastPolledBy = fsDto.lastPolledBy,
            lastError = fsDto.lastError,
            lastErrorBy = fsDto.lastErrorBy,
            consecutiveFailures = fsDto.consecutiveFailures,
        )
    val targetActive = if (configWins) fsDto.isActive else existing.isActive
    val unarchived = !existing.isActive && targetActive
    return crdtResolveMergedPollTelemetry(
        existing = existingNorm.toFfiPollTelemetrySnapshot(),
        incoming = incomingSnap,
        nowMs = nowMs,
        configWins = configWins,
        urlChanged = urlChanged,
        unarchived = unarchived,
    )
}

private fun resolveMergedPodcastSettings(
    existing: FeedSourceEntity,
    fsDto: SyncFeedSourceDto,
    configWins: Boolean,
): PodcastFeedSettings {
    val mergedVolumeBoost =
        if (configWins && fsDto.hasVolumeBoost()) {
            VolumeBoost.fromWireValueOrNull(fsDto.volumeBoost)
        } else {
            VolumeBoost.fromWireValueOrNull(existing.volumeBoost)
        }
    return if (configWins && fsDto.hasPodcastSettings()) {
        PodcastFeedSettings(
            autoDownloadEpisodes = fsDto.autoDownloadEpisodes ?: false,
            customPlaybackSpeed = sanitizePodcastPlaybackSpeed(fsDto.customPlaybackSpeed),
            skipIntroSecs = sanitizePodcastSkipSeconds(fsDto.skipIntroSecs ?: 0),
            skipEndingSecs = sanitizePodcastSkipSeconds(fsDto.skipEndingSecs ?: 0),
            skipSilence = fsDto.skipSilence,
            volumeBoost = mergedVolumeBoost,
            newEpisodesAction = NewEpisodesAction.fromWireValue(fsDto.newEpisodesAction),
            includeFilter = sanitizePodcastFilter(fsDto.includeFilter),
            excludeFilter = sanitizePodcastFilter(fsDto.excludeFilter),
            minDurationSecs = sanitizePodcastMinDuration(fsDto.minDurationSecs),
        )
    } else {
        PodcastFeedSettings(
            autoDownloadEpisodes = existing.autoDownloadEpisodes,
            customPlaybackSpeed = existing.customPlaybackSpeed,
            skipIntroSecs = existing.skipIntroSecs,
            skipEndingSecs = existing.skipEndingSecs,
            skipSilence = existing.skipSilence,
            volumeBoost = mergedVolumeBoost,
            newEpisodesAction = NewEpisodesAction.fromWireValue(existing.newEpisodesAction),
            includeFilter = existing.includeFilter,
            excludeFilter = existing.excludeFilter,
            minDurationSecs = existing.minDurationSecs,
        )
    }
}

private fun resolveMergedFeedSourceType(
    existing: FeedSourceEntity?,
    fsDto: SyncFeedSourceDto,
    configWins: Boolean,
): String =
    if (existing == null || configWins) {
        fsDto.sourceType.ifBlank { DEFAULT_FEED_SOURCE_TYPE }
    } else {
        existing.sourceType
    }

private suspend fun ensureFeedCollectionSpec(txCtx: SyncTransactionContext, targetId: String) {
    if (txCtx.specsById()[targetId] != null) return
    val spec =
        CollectionSpecEntity(
            collectionId = targetId,
            slug = null,
            role = TOMBSTONE_ENTITY_FEED,
        )
    val persisted = upsertCollectionSpecDirect(txCtx.dao, spec, existing = null)
    txCtx.onSpecUpserted(persisted)
}

private fun buildAlignedFeedEntry(
    outcome: MergedEntryOutcome,
    mergeInput: FeedMergeParams,
    mergeResult: FeedSourceMergeResult,
    urlChanged: Boolean,
    txCtx: SyncTransactionContext,
): EntryEntity {
    val existingEntry = mergeInput.existingEntry
    val merged = mergeResult.entity
    val expectedFeedKind = entryKindForFeedTypeWire(merged.sourceType)
    val nextTitle = mergeResult.titleOutcome?.title ?: merged.feedTitle ?: merged.feedUrl
    if (mergeResult.deferredUrlCollision && existingEntry != null) {
        return existingEntry.copy(
            kind = expectedFeedKind,
            title = nextTitle,
        )
    }
    val nextUrl = resolveMergedFeedEntryUrl(outcome.entity, mergeInput.existing, merged, urlChanged)
    val nextThumb =
        resolveMergedFeedThumbnailUrl(
            outcome = outcome,
            mergeInput = mergeInput,
            merged = merged,
            txCtx = txCtx,
            configWins = mergeResult.configWins,
            urlChanged = urlChanged,
        )
    val shouldAdvanceFromFeed =
        mergeResult.healedHlc != null ||
            mergeResult.configWins ||
            existingEntry?.kind != expectedFeedKind
    val nextHlc =
        when {
            mergeResult.healedHlc != null -> maxHlc(outcome.entity.hlc, mergeResult.healedHlc)
            shouldAdvanceFromFeed -> maxHlc(outcome.entity.hlc, merged.hlc)
            else -> outcome.entity.hlc
        }
    val nextDirty = mergeResult.healedHlc != null || outcome.entity.isLocalDirty
    val nextUrlMatchKey =
        if (nextUrl == outcome.entity.url) {
            outcome.entity.urlMatchKey
        } else {
            txCtx.urlMatchKey(nextUrl)
        }
    return outcome.entity.copy(
        kind = expectedFeedKind,
        title = nextTitle,
        url = nextUrl,
        thumbnailUrl = nextThumb,
        hlc = nextHlc,
        isLocalDirty = nextDirty,
        urlMatchKey = nextUrlMatchKey,
    )
}

private fun resolveMergedFeedThumbnailUrl(
    outcome: MergedEntryOutcome,
    mergeInput: FeedMergeParams,
    merged: FeedSourceEntity,
    txCtx: SyncTransactionContext,
    configWins: Boolean,
    urlChanged: Boolean,
): String? {
    val incomingThumb = sanitizeIncomingSyncThumbnailUrl(mergeInput.rec)
    val existingThumb = mergeInput.existingEntry?.thumbnailUrl?.trim()?.takeIf { it.isNotEmpty() }
    val incomingMatchesUrl =
        txCtx.canonicalizeSyncUrlCached(mergeInput.fsDto.feedUrl) ==
            txCtx.canonicalizeSyncUrlCached(merged.feedUrl)
    return when {
        urlChanged -> incomingThumb
        !incomingMatchesUrl -> existingThumb
        outcome.authority == EditMergeAuthority.EXISTING_EDIT -> existingThumb ?: incomingThumb
        configWins || outcome.metadataIncomingWins -> incomingThumb ?: existingThumb
        else -> existingThumb ?: incomingThumb
    }
}

private fun resolveMergedFeedEntryUrl(
    currentEntry: EntryEntity,
    existing: FeedSourceEntity?,
    merged: FeedSourceEntity,
    urlChanged: Boolean,
): String? {
    if (!urlChanged || existing == null) return currentEntry.url
    val curUrl = currentEntry.url
    val wasOldFeedOrSite =
        curUrl == null || curUrl == existing.feedUrl || curUrl == existing.siteUrl
    return if (wasOldFeedOrSite) merged.siteUrl ?: merged.feedUrl else curUrl
}

private suspend fun updateFeedUrlIndexesAfterMerge(
    dao: RocheDao,
    targetId: String,
    existing: FeedSourceEntity?,
    merged: FeedSourceEntity,
    urlChanged: Boolean,
    ctx: IncomingEntriesMergeCtx,
) {
    val canonFeedUrl = ctx.txCtx.canonicalizeSyncUrlCached(merged.feedUrl)
    if (urlChanged && existing != null) {
        dao.replaceEntryIdentifier(targetId, IDENT_SCHEME_FEED_URL, canonFeedUrl)
        ctx.txCtx.flushPendingTombstones()
        val migrated =
            dao.copyItemTombstonesForFeedUrl(existing.feedUrl, merged.feedUrl, markDirty = false)
        registerMigratedItemTombstones(migrated, ctx)
        ctx.movedFeedsById[targetId] = canonFeedUrl
    } else if (canonFeedUrl.isNotEmpty()) {
        dao.insertEntryIdentifierIgnore(
            EntryIdentifierEntity(IDENT_SCHEME_FEED_URL, canonFeedUrl, targetId)
        )
    }
    ctx.txCtx.onFeedUpserted(merged, previousFeedUrl = existing?.feedUrl)
}

private fun registerMigratedItemTombstones(
    migrated: List<TombstoneEntity>,
    ctx: IncomingEntriesMergeCtx,
) {
    if (migrated.isEmpty()) return
    ctx.txCtx.registerTombstones(migrated)
    val migratedKeys = migrated.map { it.naturalKey }
    ctx.itemDetIdToNatKey.putAll(buildItemTombstoneIndexViaFfi(migratedKeys).detIdToNaturalKey)
}
