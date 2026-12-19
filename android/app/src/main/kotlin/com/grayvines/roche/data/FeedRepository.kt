package com.grayvines.roche.data

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_TITLE
import com.grayvines.roche.core.canonicalYoutubeWatchUrl
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.cleanNonPlaceholderTitle
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.deterministicTagId
import com.grayvines.roche.core.extractHostTitle
import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.feedNaturalKey
import com.grayvines.roche.core.inferFeedTypeWireValue
import com.grayvines.roche.core.isBareYoutubeHandle
import com.grayvines.roche.core.isLocalPdfUrl
import com.grayvines.roche.core.isPlaceholderEntryTitle
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.isYoutubeChannelOrFeed
import com.grayvines.roche.core.isYoutubeFeedUrl
import com.grayvines.roche.core.isYoutubeUrl
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.core.normalizeTagName
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.parseTagCsv
import com.grayvines.roche.core.resolveSubscribedFeedTitle
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.ensureWantCollectionInDao
import com.grayvines.roche.data.feeds.AntennaPodImportReport
import com.grayvines.roche.data.feeds.DEFAULT_YT_BACKFILL_MAX_PAGES
import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.feeds.MAX_OPML_INPUT_CHARS
import com.grayvines.roche.data.feeds.ParsedFeedBatch
import com.grayvines.roche.data.feeds.SharedPdfCacheStore
import com.grayvines.roche.data.feeds.YoutubeBackfillCoordinator
import com.grayvines.roche.data.feeds.YoutubeBackfillCursor
import com.grayvines.roche.data.feeds.YoutubeBackfillResult
import com.grayvines.roche.data.feeds.buildLocalOpmlXml
import com.grayvines.roche.data.feeds.canonicalizeFeedUrl
import com.grayvines.roche.data.feeds.commitAntennaPodBackupWithOutcome
import com.grayvines.roche.data.feeds.discoverFeedFromUrl
import com.grayvines.roche.data.feeds.enrichDocumentEntryOnDevice
import com.grayvines.roche.data.feeds.enrichWantToReadItemOnDevice
import com.grayvines.roche.data.feeds.importOpmlOutlinesInDao
import com.grayvines.roche.data.feeds.normalizeUserSubmittedUrl
import com.grayvines.roche.data.feeds.parseOpmlDocument
import com.grayvines.roche.data.feeds.previewAntennaPodBackup
import com.grayvines.roche.data.feeds.validateEditedFeedUrl
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.ItemTagRow
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.TagRow
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.attachTagsLocally
import com.grayvines.roche.data.local.deleteFeedPreservingHistory
import com.grayvines.roche.data.local.deleteItemPreservingHistory
import com.grayvines.roche.data.local.ensureWantToReadSpecExists
import com.grayvines.roche.data.local.insertItemTag
import com.grayvines.roche.data.local.updateFeedActiveGraph
import com.grayvines.roche.data.local.updateFeedFullContentGraph
import com.grayvines.roche.data.local.updateFeedIncludeShortsGraph
import com.grayvines.roche.data.local.updateFeedPodcastSettingsGraph
import com.grayvines.roche.data.local.updateFeedShowInInboxGraph
import com.grayvines.roche.data.local.updateFeedSiteUrlIfMissingInTx
import com.grayvines.roche.data.local.updateFeedThumbnailIfMissingInTx
import com.grayvines.roche.data.local.updateFeedTitleGraph
import com.grayvines.roche.data.local.updateFeedTypeGraph
import com.grayvines.roche.data.local.updateFeedUrlGraph
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.local.upsertTag
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.ProblemDetailsException
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.settings.clampPlaybackSpeed
import com.grayvines.roche.media.OfflineCacheManager
import com.grayvines.roche.media.findCachedPdfFileForEntry
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.NewEpisodesAction
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.model.inferContentType
import com.grayvines.roche.model.normalized
import java.io.File
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class FeedPlaybackTarget(
    val feedId: String,
    val customPlaybackSpeed: Float?,
    val skipSilence: Boolean? = null,
    val skipIntroSecs: Int = 0,
    val skipEndingSecs: Int = 0,
)

class FeedRepository
internal constructor(
    private val database: RocheDatabase,
    private val serverApi: RocheServerApi,
    private val publicWebFetcher: PublicWebFetcher,
    private val settings: SettingsRepository,
    private val catalog: CatalogStore,
    private val offlineCacheManager: OfflineCacheManager,
    private val syncManager: SyncManager,
    private val mutationNotifier: LocalMutationNotifier = syncManager,
    private val cacheDir: File? = null,
    private val backgroundScope: CoroutineScope? = null,
    private val sharedPdfCacheStore: SharedPdfCacheStore = SharedPdfCacheStore(cacheDir),
) {
    private val dao = database.dao()
    private val youtubeBackfill =
        YoutubeBackfillCoordinator(
            database = database,
            publicWebFetcher = publicWebFetcher,
            localPeerIdProvider = settings::currentLocalPeerId,
            mutationNotifier = mutationNotifier,
        )

    internal val hasBackgroundScope: Boolean
        get() = backgroundScope != null

    init {
        require(catalog.writeLock === database.writeLock) {
            "CatalogStore must share database.writeLock"
        }
    }

    suspend fun setFeedAutoDownload(feedId: String, enabled: Boolean) =
        setFeedAutoDownloadPref(
            database = database,
            syncManager = syncManager,
            mutationNotifier = mutationNotifier,
            offlineCacheManager = offlineCacheManager,
            feedId = feedId,
            enabled = enabled,
        )

    suspend fun setFeedPlaybackSpeed(feedId: String, speed: Float?) =
        setFeedPlaybackSpeedPref(
            database = database,
            syncManager = syncManager,
            mutationNotifier = mutationNotifier,
            feedId = feedId,
            speed = speed,
        )

    suspend fun updatePodcastFeedSettings(
        feedId: String,
        settings: PodcastFeedSettings,
    ): Result<PodcastFeedSettings> =
        updatePodcastFeedSettingsPref(
            database = database,
            syncManager = syncManager,
            mutationNotifier = mutationNotifier,
            offlineCacheManager = offlineCacheManager,
            feedId = feedId,
            settings = settings,
        )

    suspend fun setFeedIncludeShorts(feedId: String, includeShorts: Boolean): Result<Boolean> =
        setFeedIncludeShortsPref(database, syncManager, mutationNotifier, feedId, includeShorts)

    suspend fun setFeedFetchFullContent(
        feedId: String,
        fetchFullContent: Boolean,
    ): Result<Boolean> =
        setFeedFullContentPref(database, syncManager, mutationNotifier, feedId, fetchFullContent)

    suspend fun setFeedShowInInbox(feedId: String, showInInbox: Boolean): Result<Boolean> =
        setFeedShowInInboxPref(database, syncManager, mutationNotifier, feedId, showInInbox)

    internal suspend fun loadFeedPlaybackTarget(feedId: String): FeedPlaybackTarget? =
        dao.getFeedById(feedId)?.let { feed ->
            FeedPlaybackTarget(
                feedId = feed.id,
                customPlaybackSpeed = feed.customPlaybackSpeed,
                skipSilence = feed.skipSilence,
                skipIntroSecs = feed.skipIntroSecs,
                skipEndingSecs = feed.skipEndingSecs,
            )
        }

    internal suspend fun importOpml(opmlXml: String): Result<Int> =
        withContext(Dispatchers.Default) {
            runSuspendCatching {
                importOpmlCore(
                    database = database,
                    settings = settings,
                    syncManager = syncManager,
                    serverApi = serverApi,
                    mutationNotifier = mutationNotifier,
                    opmlXml = opmlXml,
                )
            }
        }

    internal suspend fun exportOpml(): Result<String> =
        withContext(Dispatchers.Default) {
            runSuspendCatching {
                exportOpmlCore(
                    dao = dao,
                    settings = settings,
                    syncManager = syncManager,
                    serverApi = serverApi,
                )
            }
        }

    internal suspend fun previewAntennaPodImport(backupFile: File): Result<AntennaPodImportReport> =
        withContext(Dispatchers.Default) {
            runSuspendCatching {
                previewAntennaPodBackup(database = database, backupFile = backupFile)
            }
        }

    internal suspend fun importAntennaPodBackup(backupFile: File): Result<AntennaPodImportReport> =
        withContext(Dispatchers.Default) {
            runSuspendCatching {
                catalog.ensureSystemSeeded()
                val outcome =
                    commitAntennaPodBackupWithOutcome(
                        database = database,
                        backupFile = backupFile,
                        nodeId = syncManager.currentLocalPeerId(),
                    )
                if (outcome.mutated) {
                    mutationNotifier.notifyLocalMutation()
                }
                outcome.report
            }
        }

    internal suspend fun renameFeed(feedId: String, newTitle: String): String? {
        val cleanTitle = newTitle.trim()
        if (cleanTitle.isBlank()) return null
        val nodeId = syncManager.currentLocalPeerId()
        val changed =
            database.inWriteTx {
                dao.getFeedById(feedId)?.let { existing ->
                    if (existing.title != cleanTitle) {
                        dao.updateFeedTitleGraph(
                            feedId = feedId,
                            cleanTitle = cleanTitle,
                            markDirty = isSyncablePublicUrl(existing.url),
                            nodeId = nodeId,
                        )
                        true
                    } else {
                        false
                    }
                }
            } ?: return null
        if (changed) {
            mutationNotifier.notifyLocalMutation()
        }
        return cleanTitle
    }

    internal suspend fun updateFeedUrl(
        feedId: String,
        rawNewUrl: String,
    ): Result<Pair<String, Boolean>> = runSuspendCatching {
        val nodeId = syncManager.currentLocalPeerId()
        val existingPre = dao.getFeedById(feedId) ?: missingFeedError(feedId)
        val resolvedTarget =
            resolveEditedFeedUrlInput(publicWebFetcher, existingPre, rawNewUrl.trim())
        val effectiveInput = resolvedTarget.url
        val outcome = database.inWriteTx {
            val existing = dao.getFeedById(feedId) ?: missingFeedError(feedId)
            if (effectiveInput == existing.url) {
                existing.url to false
            } else {
                val feedType = FeedType.fromWireValue(existing.feedType)
                val normalized = validateEditedFeedUrl(effectiveInput, feedType)
                if (canonicalizeSyncUrl(normalized) == canonicalizeSyncUrl(existing.url)) {
                    existing.url to false
                } else {
                    val didUpdate =
                        dao.updateFeedUrlGraph(
                            feedId = feedId,
                            newFeedUrl = normalized,
                            markDirty = isSyncablePublicUrl(normalized),
                            nodeId = nodeId,
                            thumbnailUrl = resolvedTarget.thumbnailUrl,
                            discoveredTitle = resolvedTarget.title,
                        )
                    normalized to didUpdate
                }
            }
        }
        if (outcome.second) {
            mutationNotifier.notifyLocalMutation()
        }
        outcome
    }

    internal suspend fun setFeedType(feedId: String, targetType: FeedType): Result<FeedType> =
        runSuspendCatching {
            require(targetType == FeedType.RSS || targetType == FeedType.PODCAST) {
                "Feeds can only be switched between RSS and Podcast"
            }
            val nodeId = syncManager.currentLocalPeerId()
            val changed = database.inWriteTx {
                val existing = dao.getFeedById(feedId) ?: missingFeedError(feedId)
                val currentType = FeedType.fromWireValue(existing.feedType)
                require(currentType == FeedType.RSS || currentType == FeedType.PODCAST) {
                    "Only RSS and Podcast feeds can switch type"
                }
                if (currentType == targetType) {
                    false
                } else {
                    dao.updateFeedTypeGraph(
                        feedId = feedId,
                        targetFeedType = targetType.wireValue,
                        markDirty = isSyncablePublicUrl(existing.url),
                        nodeId = nodeId,
                    )
                    true
                }
            }
            if (changed) {
                mutationNotifier.notifyLocalMutation()
            }
            targetType
        }

    suspend fun toggleFeedArchive(feedId: String): Result<Pair<String, Boolean>> =
        runSuspendCatching {
            val nodeId = syncManager.currentLocalPeerId()
            val outcome = database.inWriteTx {
                val existing = dao.getFeedById(feedId) ?: missingFeedError(feedId)
                val nextIsActive = !existing.isActive
                dao.updateFeedActiveGraph(
                    feedId = feedId,
                    isActive = nextIsActive,
                    markDirty = isSyncablePublicUrl(existing.url),
                    nodeId = nodeId,
                )
                existing.title.ifBlank { feedId } to !nextIsActive
            }
            mutationNotifier.notifyLocalMutation()
            outcome
        }

    internal suspend fun applyTagToFeedItems(feedId: String, tagName: String): Int {
        val normalized = normalizeTagName(tagName)
        if (normalized.isBlank()) return 0
        val nodeId = syncManager.currentLocalPeerId()
        val taggedCount = database.inWriteTx {
            val itemIds = dao.getUnarchivedItemIdsForFeed(feedId)
            if (itemIds.isEmpty()) {
                0
            } else {
                val existingTag =
                    dao.getTagByName(normalized)
                        ?: TagRow(id = deterministicTagId(normalized), name = normalized).also {
                            dao.upsertTag(it, markDirty = true, nodeId = nodeId)
                        }
                var count = 0
                for (itemId in itemIds) {
                    if (dao.hasCollectionMembership(existingTag.id, itemId) == 0) {
                        dao.insertItemTag(
                            ItemTagRow(itemId = itemId, tagId = existingTag.id),
                            markDirty = true,
                            nodeId = nodeId,
                        )
                        count++
                    }
                }
                count
            }
        }
        if (taggedCount > 0) {
            mutationNotifier.notifyLocalMutation()
        }
        return taggedCount
    }

    suspend fun refreshFeed(feedId: String): Result<String> = syncManager.withSyncIndicator {
        withContext(Dispatchers.Default) {
            runSuspendCatching {
                catalog.ensureSystemSeeded()
                val currentSettings = settings.settings.first()
                val localFeed = dao.getFeedById(feedId) ?: missingFeedError(feedId)
                val existingTitle = localFeed.title
                val localPoll =
                    LocalFeedPoller.pollFeed(
                        dao = dao,
                        publicWebFetcher = publicWebFetcher,
                        feed = localFeed,
                        localPeerId = currentSettings.peerId,
                        writeLock = database.writeLock,
                    )
                if (localPoll.isSuccess) {
                    mutationNotifier.notifyLocalMutation()
                } else if (syncManager.canAttemptServerAutoRequest(currentSettings)) {
                    val syncOutcome = syncManager.syncWithServer()
                    if (syncOutcome.isFailure) {
                        localPoll.exceptionOrNull()?.let { throw it }
                    }
                } else {
                    localPoll.exceptionOrNull()?.let { throw it }
                }
                offlineCacheManager.autoDownloadNewEpisodes()
                dao.getFeedById(localFeed.id)?.title?.ifBlank { existingTitle.ifBlank { feedId } }
                    ?: existingTitle.ifBlank { feedId }
            }
        }
    }

    suspend fun backfillYoutubeFeed(
        feedId: String,
        cursor: YoutubeBackfillCursor? = null,
        maxPages: Int = DEFAULT_YT_BACKFILL_MAX_PAGES,
        skipKnownPages: Boolean = true,
    ): YoutubeBackfillResult =
        youtubeBackfill.backfillYoutubeFeed(
            feedId = feedId,
            cursor = cursor,
            maxPages = maxPages,
            skipKnownPages = skipKnownPages,
        )

    suspend fun deleteFeed(feedId: String): Result<String> =
        withContext(Dispatchers.Default) {
            runSuspendCatching {
                val nodeId = syncManager.currentLocalPeerId()
                val (deletedTitle, evictedIds) =
                    database.inWriteTx {
                        val existing = dao.getFeedById(feedId)
                        val isLocalOnly = existing != null && !isSyncablePublicUrl(existing.url)
                        val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
                        if (existing != null) {
                            recordDeletedFeedTombstones(dao, existing, hlc, isLocalOnly)
                        }
                        val ids =
                            dao.deleteFeedPreservingHistory(
                                feedId = feedId,
                                recordTombstones = !isLocalOnly,
                                nodeId = nodeId,
                                hlcOverride = hlc,
                            )
                        (existing?.title ?: feedId) to ids
                    }
                for (itemId in evictedIds) {
                    if (dao.getEntryContentById(itemId) == null) {
                        offlineCacheManager.evictCachedItemFiles(itemId)
                    }
                }
                mutationNotifier.notifyLocalMutation()
                deletedTitle
            }
        }

    internal suspend fun enrichCatalogEntryOnline(entryId: String): Result<Boolean> =
        withContext(Dispatchers.Default) {
            runSuspendCatching {
                val cleanId = entryId.trim()
                if (cleanId.isEmpty()) {
                    false
                } else {
                    enrichEntryOnlineInternal(cleanId)
                }
            }
        }

    suspend fun addUrlToWantToRead(
        inputUrl: String,
        titleOverride: String? = null,
        tagCsv: String = "",
        forcedContentType: ContentType? = null,
        pdfInputStream: InputStream? = null,
        awaitPdfCacheCopy: Boolean = false,
        allowOverwriteExistingPdf: Boolean = false,
    ): SaveUrlResult =
        withContext(Dispatchers.Default) {
            val rawNormalized = normalizeUserSubmittedUrl(inputUrl, rewriteYoutubeFeedUrls = false)
            check(rawNormalized.isNotBlank()) { "Enter a valid URL" }
            val ytVideoId = extractYoutubeVideoId(rawNormalized)
            val normalizedUrl = ytVideoId?.let(::canonicalYoutubeWatchUrl) ?: rawNormalized
            val inferredType = forcedContentType ?: inferContentType(normalizedUrl)
            val isLocalPdf = isLocalPdfUrl(normalizedUrl)
            val hostTitle = if (isLocalPdf) "Local PDF" else extractHostTitle(normalizedUrl)
            val cleanTitleOverride = titleOverride?.trim()?.takeIf { it.isNotBlank() }
            val localEntity =
                createSavedItemEntity(
                    url = normalizedUrl,
                    title = resolveSavedItemTitle(cleanTitleOverride, hostTitle, inferredType),
                    hostTitle = hostTitle,
                    type = inferredType,
                    inboxState = "none",
                )
            val persisted =
                persistWantToReadItemLocally(
                    database = database,
                    catalog = catalog,
                    syncManager = syncManager,
                    localEntity = localEntity,
                    normalizedUrl = normalizedUrl,
                    cleanTitleOverride = cleanTitleOverride,
                    tags = parseTagCsv(tagCsv),
                )
            val remainingPdfStream =
                handleSharedPdfCacheAttachment(
                    database = database,
                    catalog = catalog,
                    offlineCacheManager = offlineCacheManager,
                    syncManager = syncManager,
                    cacheDir = cacheDir,
                    persisted = persisted,
                    isLocalPdf = isLocalPdf,
                    pdfInputStream = pdfInputStream,
                    awaitPdfCacheCopy = awaitPdfCacheCopy,
                    allowOverwriteExistingPdf = allowOverwriteExistingPdf,
                    sharedPdfCacheStore = sharedPdfCacheStore,
                )
            launchWantToReadEnrichment(
                itemId = persisted.row.id,
                url = normalizedUrl,
                hasUserTitleOverride =
                    cleanTitleOverride != null &&
                        !isPlaceholderEntryTitle(cleanTitleOverride, normalizedUrl),
                pdfInputStream = remainingPdfStream,
            )
            SaveUrlResult(
                title = persisted.row.title,
                kind = SavedResourceKind.ITEM,
                queueTitle = persisted.queueTitle,
            )
        }

    suspend fun discoverAndSubscribeFeed(
        inputUrl: String,
        titleOverride: String? = null,
        feedType: FeedType? = null,
        showInInbox: Boolean? = null,
    ): Result<SaveUrlResult> = syncManager.withSyncIndicator {
        withContext(Dispatchers.Default) {
            runSuspendCatching {
                val isYtInput = isYoutubeFeedInput(inputUrl)
                if (feedType == FeedType.YOUTUBE) {
                    require(isYtInput) {
                        "Enter a YouTube @handle, channel, playlist, video, or youtube.com feed URL"
                    }
                }
                val explicitWireType =
                    when (feedType) {
                        FeedType.PODCAST -> FeedType.PODCAST.wireValue
                        FeedType.YOUTUBE -> FeedType.YOUTUBE.wireValue
                        else -> null
                    }
                val discovered =
                    discoverFeedFromUrl(
                            publicWebFetcher = publicWebFetcher,
                            rawInputUrl = inputUrl,
                            requestedFeedType = explicitWireType,
                        )
                        .getOrThrow()
                val subscribedTitle =
                    subscribeFeedLocal(
                        url = discovered.feedUrl,
                        titleOverride = titleOverride?.trim()?.takeIf { it.isNotBlank() },
                        prefetchedBatch = discovered.prefetchedBatch,
                        discoveredSiteTitle = discovered.siteTitle,
                        discoveredSiteUrl = discovered.siteUrl,
                        discoveredThumbnailUrl = discovered.thumbnailUrl,
                        requestedFeedType = feedType,
                        showInInbox = showInInbox,
                    )
                mutationNotifier.notifyLocalMutation()
                SaveUrlResult(title = subscribedTitle, kind = SavedResourceKind.FEED)
            }
        }
    }

    fun subscribeFeedInBackground(
        inputUrl: String,
        titleOverride: String? = null,
        feedType: FeedType? = null,
        showInInbox: Boolean? = null,
        onComplete: (Result<SaveUrlResult>) -> Unit = {},
    ) {
        val scope =
            checkNotNull(backgroundScope) {
                "subscribeFeedInBackground requires a managed backgroundScope"
            }
        scope.launch {
            val result =
                discoverAndSubscribeFeed(
                    inputUrl = inputUrl,
                    titleOverride = titleOverride,
                    feedType = feedType,
                    showInInbox = showInInbox,
                )
            onComplete(result)
        }
    }

    internal suspend fun launchWantToReadEnrichment(
        itemId: String,
        url: String,
        hasUserTitleOverride: Boolean,
        pdfInputStream: InputStream?,
    ) {
        val scope = backgroundScope
        if (scope != null) {
            scope.launch {
                if (pdfInputStream != null) {
                    copySharedPdfToOfflineCache(
                        sharedPdfCacheStore = sharedPdfCacheStore,
                        offlineCacheManager = offlineCacheManager,
                        dao = dao,
                        writeLock = database.writeLock,
                        itemId = itemId,
                        stream = pdfInputStream,
                    )
                }
                runSuspendCatching {
                    enrichWantToReadItemOnDevice(
                        dao = dao,
                        publicWebFetcher = publicWebFetcher,
                        itemId = itemId,
                        url = url,
                        hasUserTitleOverride = hasUserTitleOverride,
                        nodeId = syncManager.currentLocalPeerId(),
                        writeLock = database.writeLock,
                        cacheDir = cacheDir,
                    )
                }
                    .onFailure { err ->
                        RocheLog.warn(
                            FEED_LOG_TAG,
                            "Background Want to Read enrichment failed",
                            err,
                        )
                    }
                mutationNotifier.notifyLocalMutation()
            }
        } else {
            if (pdfInputStream != null) {
                copySharedPdfToOfflineCache(
                    sharedPdfCacheStore = sharedPdfCacheStore,
                    offlineCacheManager = offlineCacheManager,
                    dao = dao,
                    writeLock = database.writeLock,
                    itemId = itemId,
                    stream = pdfInputStream,
                )
            }
            mutationNotifier.notifyLocalMutation()
        }
    }

    private suspend fun enrichEntryOnlineInternal(cleanId: String): Boolean =
        enrichCatalogEntryOnlineCore(
            dao = dao,
            settings = settings,
            syncManager = syncManager,
            serverApi = serverApi,
            publicWebFetcher = publicWebFetcher,
            mutationNotifier = mutationNotifier,
            writeLock = database.writeLock,
            cacheDir = cacheDir,
            cleanId = cleanId,
        )

    private suspend fun subscribeFeedLocal(
        url: String,
        titleOverride: String?,
        prefetchedBatch: ParsedFeedBatch? = null,
        discoveredSiteTitle: String? = null,
        discoveredSiteUrl: String? = null,
        discoveredThumbnailUrl: String? = null,
        requestedFeedType: FeedType? = null,
        showInInbox: Boolean? = null,
    ): String {
        val canonicalUrl = canonicalizeFeedUrl(url)
        val cleanTitleOverride = cleanNonPlaceholderTitle(titleOverride, url, canonicalUrl)
        val fallbackTitle =
            cleanTitleOverride
                ?: cleanNonPlaceholderTitle(prefetchedBatch?.title, canonicalUrl)
                ?: cleanNonPlaceholderTitle(discoveredSiteTitle, canonicalUrl)
                ?: extractHostTitle(url)
        val currentSettings = settings.settings.first()
        val nodeId = currentSettings.peerId.ifBlank { DEFAULT_LOCAL_HLC_NODE }
        val prepared =
            upsertOrUnarchiveFeedLocked(
                database = database,
                rawUrl = url,
                canonicalUrl = canonicalUrl,
                cleanTitleOverride = cleanTitleOverride,
                fallbackTitle = fallbackTitle,
                nodeId = nodeId,
                hasPrefetchedBatch = prefetchedBatch != null,
                requestedFeedType = requestedFeedType,
                discoveredSiteUrl = discoveredSiteUrl,
                discoveredThumbnailUrl = discoveredThumbnailUrl,
                showInInbox = showInInbox,
            )
        val subscribedEntity = prepared.first ?: return prepared.second
        LocalFeedPoller.pollFeed(
                dao = dao,
                publicWebFetcher = publicWebFetcher,
                feed = subscribedEntity,
                localPeerId = currentSettings.peerId,
                prefetchedBatch = prefetchedBatch,
                writeLock = database.writeLock,
            )
            .onFailure { err ->
                RocheLog.warn(
                    FEED_LOG_TAG,
                    "Initial poll failed for subscribed feed $canonicalUrl",
                    err,
                )
            }
        return dao.getFeedById(subscribedEntity.id)?.title ?: subscribedEntity.title
    }
}

internal suspend fun exportOpmlCore(
    dao: RocheDao,
    settings: SettingsRepository,
    syncManager: SyncManager,
    serverApi: RocheServerApi,
): String {
    val currentSettings = settings.settings.first()
    val endpoint =
        if (syncManager.canAttemptServerAutoRequest(currentSettings)) {
            syncManager.resolveAuthorizedServer(currentSettings)
        } else {
            null
        }
    return if (endpoint != null) {
        runSuspendCatching {
            serverApi.exportOpml(
                serverUrl = endpoint.serverUrl,
                token = endpoint.bearerToken,
            )
        }
            .onFailure { err ->
                RocheLog.warn(
                    FEED_LOG_TAG,
                    "Server OPML export failed; falling back to local",
                    err,
                )
                if (isServerUnreachableFailure(err)) {
                    syncManager.recordServerTransportFailure()
                }
            }
            .getOrElse { buildLocalOpmlXml(dao.getAllFeeds()) }
    } else {
        buildLocalOpmlXml(dao.getAllFeeds())
    }
}

internal suspend fun setFeedAutoDownloadPref(
    database: RocheDatabase,
    syncManager: SyncManager,
    mutationNotifier: LocalMutationNotifier,
    offlineCacheManager: OfflineCacheManager,
    feedId: String,
    enabled: Boolean,
) {
    val dao = database.dao()
    val nodeId = syncManager.currentLocalPeerId()
    val changed = database.inWriteTx {
        val existing = dao.getFeedSourceById(feedId)
        if (existing == null) {
            false
        } else {
            dao.updateFeedPodcastSettingsGraph(
                feedId = feedId,
                settings = existing.toPodcastFeedSettings().copy(autoDownloadEpisodes = enabled),
                markDirty = isSyncablePublicUrl(existing.feedUrl),
                nodeId = nodeId,
            )
        }
    }
    if (changed) {
        mutationNotifier.notifyLocalMutation()
    }
    if (enabled) {
        offlineCacheManager.autoDownloadNewEpisodes()
    }
}

internal suspend fun setFeedPlaybackSpeedPref(
    database: RocheDatabase,
    syncManager: SyncManager,
    mutationNotifier: LocalMutationNotifier,
    feedId: String,
    speed: Float?,
) {
    val dao = database.dao()
    val clamped = speed?.takeIf { it.isFinite() }?.let(::clampPlaybackSpeed)
    val nodeId = syncManager.currentLocalPeerId()
    val changed = database.inWriteTx {
        val existing = dao.getFeedSourceById(feedId)
        if (existing == null) {
            false
        } else {
            dao.updateFeedPodcastSettingsGraph(
                feedId = feedId,
                settings = existing.toPodcastFeedSettings().copy(customPlaybackSpeed = clamped),
                markDirty = isSyncablePublicUrl(existing.feedUrl),
                nodeId = nodeId,
            )
        }
    }
    if (changed) {
        mutationNotifier.notifyLocalMutation()
    }
}

internal suspend fun updatePodcastFeedSettingsPref(
    database: RocheDatabase,
    syncManager: SyncManager,
    mutationNotifier: LocalMutationNotifier,
    offlineCacheManager: OfflineCacheManager,
    feedId: String,
    settings: PodcastFeedSettings,
): Result<PodcastFeedSettings> = runSuspendCatching {
    val dao = database.dao()
    val normalized = settings.normalized()
    val nodeId = syncManager.currentLocalPeerId()
    val (changed, autoDownloadEnabled) =
        database.inWriteTx {
            val existing = dao.getFeedSourceById(feedId) ?: missingFeedError(feedId)
            val wasAutoDownload = existing.autoDownloadEpisodes
            val didChange =
                dao.updateFeedPodcastSettingsGraph(
                    feedId = feedId,
                    settings = normalized,
                    markDirty = isSyncablePublicUrl(existing.feedUrl),
                    nodeId = nodeId,
                )
            didChange to (normalized.autoDownloadEpisodes && !wasAutoDownload)
        }
    if (changed) {
        mutationNotifier.notifyLocalMutation()
    }
    if (autoDownloadEnabled) {
        offlineCacheManager.autoDownloadNewEpisodes()
    }
    normalized
}

internal fun com.grayvines.roche.data.local.FeedSourceEntity.toPodcastFeedSettings():
    PodcastFeedSettings =
    PodcastFeedSettings(
        autoDownloadEpisodes = autoDownloadEpisodes,
        customPlaybackSpeed = customPlaybackSpeed,
        skipIntroSecs = skipIntroSecs,
        skipEndingSecs = skipEndingSecs,
        skipSilence = skipSilence,
        newEpisodesAction = NewEpisodesAction.fromWireValue(newEpisodesAction),
        includeFilter = includeFilter,
        excludeFilter = excludeFilter,
        minDurationSecs = minDurationSecs,
    )

private const val FEED_LOG_TAG = "FeedRepository"
private const val HTTP_NOT_FOUND = 404
private const val HTTP_METHOD_NOT_ALLOWED = 405

internal fun isMissingEndpointFailure(error: Throwable): Boolean =
    when (error) {
        is ProblemDetailsException ->
            error.statusCode == HTTP_NOT_FOUND || error.statusCode == HTTP_METHOD_NOT_ALLOWED
        is HttpStatusException ->
            error.statusCode == HTTP_NOT_FOUND || error.statusCode == HTTP_METHOD_NOT_ALLOWED
        else -> false
    }

internal suspend fun importOpmlCore(
    database: RocheDatabase,
    settings: SettingsRepository,
    syncManager: SyncManager,
    serverApi: RocheServerApi,
    mutationNotifier: LocalMutationNotifier,
    opmlXml: String,
): Int {
    val trimmed = opmlXml.trim()
    check(trimmed.isNotBlank()) { "OPML file is empty" }
    check(trimmed.length <= MAX_OPML_INPUT_CHARS) { "OPML file is too large" }
    val currentSettings = settings.settings.first()
    val endpoint =
        if (syncManager.canAttemptServerAutoRequest(currentSettings)) {
            syncManager.resolveAuthorizedServer(currentSettings)
        } else {
            null
        }
    val serverImported = endpoint?.let { target ->
        runSuspendCatching {
                serverApi.importOpml(
                    serverUrl = target.serverUrl,
                    token = target.bearerToken,
                    opmlXml = trimmed,
                )
            }
            .fold(
                onSuccess = { imported ->
                    syncManager.syncWithServer()
                    imported
                },
                onFailure = { err ->
                    handleOpmlServerFailure(syncManager, err)
                    null
                },
            )
    }
    return serverImported ?: importOpmlLocally(database, syncManager, mutationNotifier, trimmed)
}

internal suspend fun handleOpmlServerFailure(syncManager: SyncManager, err: Throwable) {
    if (isAuthFailure(err)) {
        syncManager.recordServerAuthFailure(err)
        throw err
    }
    val unreachable = isServerUnreachableFailure(err)
    val canFallback = unreachable || isMissingEndpointFailure(err)
    if (!canFallback) {
        throw err
    }
    RocheLog.warn(
        FEED_LOG_TAG,
        "Server OPML import failed; falling back to local",
        err,
    )
    if (unreachable) {
        syncManager.recordServerTransportFailure()
    }
}

internal suspend fun importOpmlLocally(
    database: RocheDatabase,
    syncManager: SyncManager,
    mutationNotifier: LocalMutationNotifier,
    opmlXml: String,
): Int {
    val outlines = parseOpmlDocument(opmlXml)
    val nodeId = syncManager.currentLocalPeerId()
    val imported = database.inWriteTx { importOpmlOutlinesInDao(database.dao(), outlines, nodeId) }
    if (imported > 0) {
        mutationNotifier.notifyLocalMutation()
    }
    return imported
}

internal suspend fun enrichCatalogEntryOnlineCore(
    dao: RocheDao,
    settings: SettingsRepository,
    syncManager: SyncManager,
    serverApi: RocheServerApi,
    publicWebFetcher: PublicWebFetcher,
    mutationNotifier: LocalMutationNotifier,
    writeLock: com.grayvines.roche.data.local.DbWriteLock,
    cacheDir: File?,
    cleanId: String,
): Boolean {
    val currentSettings = settings.settings.first()
    val localEntry = dao.getEntryById(cleanId)
    val isLocalOnlyPdf = localEntry?.url?.let(::isLocalPdfUrl) == true
    val endpoint =
        if (!isLocalOnlyPdf && syncManager.canAttemptServerAutoRequest(currentSettings)) {
            syncManager.resolveAuthorizedServer(currentSettings)
        } else {
            null
        }
    var enriched =
        endpoint != null && tryServerCatalogEnrichment(syncManager, serverApi, endpoint, cleanId)
    val deviceEnriched =
        enrichDocumentEntryOnDevice(
            dao = dao,
            publicWebFetcher = publicWebFetcher,
            entryId = cleanId,
            cacheDir = cacheDir,
            forceRefresh = true,
            nodeId = syncManager.currentLocalPeerId(),
            writeLock = writeLock,
        )
    if (deviceEnriched) {
        enriched = true
        mutationNotifier.notifyLocalMutation()
    }
    return enriched
}

internal suspend fun tryServerCatalogEnrichment(
    syncManager: SyncManager,
    serverApi: RocheServerApi,
    endpoint: AuthorizedServerEndpoint,
    cleanId: String,
): Boolean = runSuspendCatching {
    serverApi.enrichCatalogEntry(
        serverUrl = endpoint.serverUrl,
        token = endpoint.bearerToken,
        entryId = cleanId,
    )
}
    .fold(
        onSuccess = { syncManager.syncWithServer().isSuccess },
        onFailure = { err ->
            if (isAuthFailure(err)) {
                syncManager.recordServerAuthFailure(err)
            } else if (isServerUnreachableFailure(err)) {
                syncManager.recordServerTransportFailure()
            }
            false
        },
    )

internal data class EditedFeedUrlTarget(
    val url: String,
    val thumbnailUrl: String? = null,
    val title: String? = null,
)

internal fun isYoutubeFeedInput(rawInput: String): Boolean {
    val trimmed = rawInput.trim()
    if (trimmed.isEmpty()) return false
    if (isYoutubeChannelOrFeed(trimmed)) return true
    return isYoutubeUrl(normalizeUserSubmittedUrl(trimmed))
}

internal suspend fun resolveEditedFeedUrlInput(
    publicWebFetcher: PublicWebFetcher,
    existing: FeedRow,
    trimmed: String,
): EditedFeedUrlTarget {
    if (trimmed.isEmpty() || trimmed == existing.url) return EditedFeedUrlTarget(trimmed)
    if (FeedType.fromWireValue(existing.feedType) != FeedType.YOUTUBE) {
        return EditedFeedUrlTarget(trimmed)
    }
    val normalizedCandidate = canonicalizeFeedUrl(normalizeUserSubmittedUrl(trimmed))
    if (isYoutubeFeedUrl(normalizedCandidate)) return EditedFeedUrlTarget(normalizedCandidate)
    val needsYoutubeDiscovery = isBareYoutubeHandle(trimmed) || isYoutubeUrl(normalizedCandidate)
    if (!needsYoutubeDiscovery) return EditedFeedUrlTarget(trimmed)
    val discovered =
        discoverFeedFromUrl(
                publicWebFetcher = publicWebFetcher,
                rawInputUrl = trimmed,
                requestedFeedType = FeedType.YOUTUBE.wireValue,
            )
            .getOrThrow()
    return EditedFeedUrlTarget(
        url = discovered.feedUrl,
        thumbnailUrl = discovered.thumbnailUrl,
        title = discovered.siteTitle,
    )
}

internal suspend fun handleSharedPdfCacheAttachment(
    database: RocheDatabase,
    catalog: CatalogStore,
    offlineCacheManager: OfflineCacheManager,
    syncManager: SyncManager,
    cacheDir: File?,
    persisted: PersistedWantItem,
    isLocalPdf: Boolean,
    pdfInputStream: InputStream?,
    awaitPdfCacheCopy: Boolean,
    allowOverwriteExistingPdf: Boolean,
    sharedPdfCacheStore: SharedPdfCacheStore,
): InputStream? {
    if (pdfInputStream == null) return null
    val existingCachedPdfPresent =
        isLocalPdf &&
            cacheDir != null &&
            findCachedPdfFileForEntry(cacheDir, persisted.row.id) != null
    val targetAlreadyProtected = !isLocalPdf || existingCachedPdfPresent
    val refuseOverwrite =
        !persisted.wasNewlyInserted && !allowOverwriteExistingPdf && targetAlreadyProtected
    if (refuseOverwrite) {
        runCatchingIgnoring { pdfInputStream.close() }
        return null
    }
    if (!awaitPdfCacheCopy) return pdfInputStream
    val copied =
        copySharedPdfToOfflineCache(
            sharedPdfCacheStore = sharedPdfCacheStore,
            offlineCacheManager = offlineCacheManager,
            dao = database.dao(),
            writeLock = database.writeLock,
            itemId = persisted.row.id,
            stream = pdfInputStream,
            allowOverwriteExisting = allowOverwriteExistingPdf,
        )
    if (!copied && isLocalPdf) {
        rollbackFailedLocalPdfSave(
            database = database,
            catalog = catalog,
            offlineCacheManager = offlineCacheManager,
            syncManager = syncManager,
            persisted = persisted,
        )
        error("Could not save shared PDF to offline cache (limit reached or already exists)")
    }
    return null
}

private suspend fun rollbackFailedLocalPdfSave(
    database: RocheDatabase,
    catalog: CatalogStore,
    offlineCacheManager: OfflineCacheManager,
    syncManager: SyncManager,
    persisted: PersistedWantItem,
) {
    if (!persisted.wasNewlyInserted) return
    catalog.ensureSystemSeeded()
    val nodeId = syncManager.currentLocalPeerId()
    val dao = database.dao()
    database.inWriteTx {
        dao.deleteItemPreservingHistory(
            itemId = persisted.row.id,
            recordTombstones = false,
            detachWantQueues = true,
            nodeId = nodeId,
        )
    }
    offlineCacheManager.evictCachedItemFiles(persisted.row.id)
}

internal suspend fun copySharedPdfToOfflineCache(
    sharedPdfCacheStore: SharedPdfCacheStore,
    offlineCacheManager: OfflineCacheManager,
    dao: RocheDao,
    writeLock: DbWriteLock,
    itemId: String,
    stream: InputStream,
    allowOverwriteExisting: Boolean = false,
): Boolean {
    val copied =
        sharedPdfCacheStore.copyStreamToCache(
            dao = dao,
            writeLock = writeLock,
            itemId = itemId,
            stream = stream,
            allowOverwriteExisting = allowOverwriteExisting,
        )
    if (copied) {
        offlineCacheManager.notifyItemFilesChanged(itemId)
    }
    return copied
}

internal suspend fun persistWantToReadItemLocally(
    database: RocheDatabase,
    catalog: CatalogStore,
    syncManager: SyncManager,
    localEntity: InboxItemRow,
    normalizedUrl: String,
    cleanTitleOverride: String?,
    tags: List<String>,
): PersistedWantItem {
    catalog.ensureSystemSeeded()
    val nodeId = syncManager.currentLocalPeerId()
    return database.inWriteTx {
        persistWantToReadInTx(
            dao = database.dao(),
            catalog = catalog,
            localEntity = localEntity,
            normalizedUrl = normalizedUrl,
            cleanTitleOverride = cleanTitleOverride,
            tags = tags,
            nodeId = nodeId,
        )
    }
}

private suspend fun persistWantToReadInTx(
    dao: RocheDao,
    catalog: CatalogStore,
    localEntity: InboxItemRow,
    normalizedUrl: String,
    cleanTitleOverride: String?,
    tags: List<String>,
    nodeId: String,
): PersistedWantItem {
    val isSyncable = isSyncableItemUrl(normalizedUrl)
    val nowIso = nowUtcIso()
    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
    val existingItem = findExistingItemForSavedUrl(dao, catalog, localEntity.id, normalizedUrl)
    val targetEntity =
        if (existingItem != null) {
            mergeExistingItemOnResave(existingItem, cleanTitleOverride)
        } else {
            localEntity
        }
    val isVideo =
        ContentType.fromWireValue(targetEntity.contentType) == ContentType.VIDEO ||
            EntryKind.fromWireValue(targetEntity.entryKind) == EntryKind.VIDEO ||
            extractYoutubeVideoId(normalizedUrl) != null
    val (targetQueueId, targetQueueTitle) =
        if (isVideo) {
            val videoSpec = ensureWantCollectionInDao(dao, EntryKind.VIDEO, null, nowIso, nodeId)
            val title = dao.getEntryById(videoSpec.collectionId)?.title ?: "Want: Videos"
            videoSpec.collectionId to title
        } else {
            dao.ensureWantToReadSpecExists(markDirty = isSyncable, nodeId = nodeId)
            if (isSyncable) {
                dao.getEntryById(WANT_TO_READ_COLLECTION_ID)?.let { wantCol ->
                    dao.upsertEntry(
                        wantCol.copy(updatedAt = nowIso, hlc = hlc, isLocalDirty = true)
                    )
                }
            }
            WANT_TO_READ_COLLECTION_ID to WANT_TO_READ_TITLE
        }
    dao.deleteTombstone("item", itemNaturalKey(null, normalizedUrl))
    dao.deleteTombstone(
        TOMBSTONE_ENTITY_COLLECTION_ENTRY,
        collectionEntryNaturalKey(targetQueueId, targetEntity.id),
    )
    dao.upsertItem(targetEntity, markDirty = isSyncable, hlcOverride = hlc, nodeId = nodeId)
    dao.upsertCollectionEntry(
        CollectionEntryEntity(
            collectionId = targetQueueId,
            entryId = targetEntity.id,
            position = null,
            addedAt = nowIso,
            hlc = hlc,
            isLocalDirty = isSyncable,
        )
    )
    attachTagsLocally(
        dao = dao,
        itemId = targetEntity.id,
        tagNames = tags,
        markDirty = isSyncable,
        nodeId = nodeId,
    )
    return PersistedWantItem(
        row = targetEntity,
        wasNewlyInserted = existingItem == null,
        queueTitle = targetQueueTitle,
    )
}

private suspend fun findExistingItemForSavedUrl(
    dao: RocheDao,
    catalog: CatalogStore,
    candidateId: String,
    normalizedUrl: String,
): InboxItemRow? {
    val byId = dao.getItemById(candidateId)
    if (byId != null) return byId
    val canonUrl = canonicalizeSyncUrl(normalizedUrl)
    val ownerId = canonUrl.takeIf { it.isNotEmpty() }?.let { dao.getEntryIdByIdentifier("url", it) }
    val resolvedId = ownerId?.let { catalog.followMergedId(it) ?: it }
    return resolvedId?.let { dao.getItemById(it) }
}

internal suspend fun upsertOrUnarchiveFeedLocked(
    database: RocheDatabase,
    rawUrl: String,
    canonicalUrl: String,
    cleanTitleOverride: String?,
    fallbackTitle: String,
    nodeId: String,
    hasPrefetchedBatch: Boolean,
    requestedFeedType: FeedType? = null,
    discoveredSiteUrl: String? = null,
    discoveredThumbnailUrl: String? = null,
    showInInbox: Boolean? = null,
): Pair<FeedRow?, String> = database.inWriteTx {
    val dao = database.dao()
    val isPublic = isSyncablePublicUrl(canonicalUrl)
    val resolvedNewType = resolveNewFeedTypeWire(rawUrl, requestedFeedType)
    val (existingLocal, newFeedId) = resolveFeedSubscriptionTarget(dao, canonicalUrl)
    if (existingLocal != null && !existingLocal.isActive) {
        reactivateArchivedFeedLocked(
            dao = dao,
            existingLocal = existingLocal,
            cleanTitleOverride = cleanTitleOverride,
            fallbackTitle = fallbackTitle,
            requestedFeedType = requestedFeedType,
            nodeId = nodeId,
            hasPrefetchedBatch = hasPrefetchedBatch,
            discoveredSiteUrl = discoveredSiteUrl,
            discoveredThumbnailUrl = discoveredThumbnailUrl,
            showInInbox = showInInbox,
        )
    } else {
        val entity =
            buildActiveSubscriptionFeedRow(
                dao = dao,
                existingLocal = existingLocal,
                newFeedId = newFeedId,
                canonicalUrl = canonicalUrl,
                fallbackTitle = fallbackTitle,
                cleanTitleOverride = cleanTitleOverride,
                resolvedNewType = resolvedNewType,
                requestedFeedType = requestedFeedType,
                isPublic = isPublic,
                nodeId = nodeId,
                discoveredSiteUrl = discoveredSiteUrl,
                discoveredThumbnailUrl = discoveredThumbnailUrl,
                showInInbox = showInInbox,
            )
        val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
        dao.upsertFeed(
            feed = entity,
            markDirty = isPublic,
            hlcOverride = hlc,
            nodeId = nodeId,
        )
        entity to entity.title
    }
}

internal data class PersistedWantItem(
    val row: InboxItemRow,
    val wasNewlyInserted: Boolean,
    val queueTitle: String = WANT_TO_READ_TITLE,
)

internal fun missingFeedError(feedId: String): Nothing = error("Feed not found: $feedId")

internal fun resolveSavedItemTitle(
    cleanTitleOverride: String?,
    hostTitle: String,
    inferredType: ContentType,
): String =
    cleanTitleOverride
        ?: if (inferredType == ContentType.PDF) {
            "$hostTitle — PDF"
        } else {
            "$hostTitle — Saved Entry"
        }

private fun mergeExistingItemOnResave(
    existing: InboxItemRow,
    cleanTitleOverride: String?,
): InboxItemRow {
    val resetReadAt =
        if (existing.inboxState.equals("none", ignoreCase = true)) null else existing.readAt
    return existing.copy(
        title = cleanTitleOverride ?: existing.title,
        readAt = resetReadAt,
        interactionUpdatedAt = nowUtcIso(),
    )
}

internal suspend fun recordDeletedFeedTombstones(
    dao: RocheDao,
    existing: FeedRow,
    hlc: String,
    isLocalOnly: Boolean,
) {
    val deletedAtIso = nowUtcIso()
    dao.upsertTombstone(
        TombstoneEntity(
            entityType = "feed",
            naturalKey = feedNaturalKey(existing.url),
            deletedAt = deletedAtIso,
            hlc = hlc,
            isLocalDirty = !isLocalOnly,
        )
    )
    dao.upsertTombstone(
        TombstoneEntity(
            entityType = "feed",
            naturalKey = existing.id,
            deletedAt = deletedAtIso,
            hlc = hlc,
            isLocalDirty = !isLocalOnly,
        )
    )
}

private suspend fun resolveFeedSubscriptionTarget(
    dao: RocheDao,
    canonicalUrl: String,
): Pair<FeedRow?, String> {
    val canonTarget = canonicalizeSyncUrl(canonicalUrl)
    val detId = deterministicFeedId(canonTarget)
    val allFeeds = dao.getAllFeeds()
    val existingByUrl = allFeeds.firstOrNull { canonicalizeSyncUrl(it.url) == canonTarget }
    val existingByDetId = if (existingByUrl == null) dao.getFeedById(detId) else null
    val matchingExisting =
        existingByUrl ?: existingByDetId?.takeIf { canonicalizeSyncUrl(it.url) == canonTarget }
    val newFeedId =
        if (existingByDetId != null && matchingExisting == null) {
            UUID.randomUUID().toString()
        } else {
            detId
        }
    dao.deleteTombstone("feed", feedNaturalKey(canonicalUrl))
    dao.deleteTombstone("feed", matchingExisting?.id ?: newFeedId)
    return matchingExisting to newFeedId
}

private suspend fun buildActiveSubscriptionFeedRow(
    dao: RocheDao,
    existingLocal: FeedRow?,
    newFeedId: String,
    canonicalUrl: String,
    fallbackTitle: String,
    cleanTitleOverride: String?,
    resolvedNewType: String,
    requestedFeedType: FeedType?,
    isPublic: Boolean,
    nodeId: String,
    discoveredSiteUrl: String? = null,
    discoveredThumbnailUrl: String? = null,
    showInInbox: Boolean? = null,
): FeedRow {
    val cleanSiteUrl = discoveredSiteUrl?.trim()?.takeIf(::isSyncablePublicUrl)
    if (existingLocal == null) {
        return FeedRow(
            id = newFeedId,
            title = fallbackTitle,
            url = canonicalUrl,
            siteUrl = cleanSiteUrl,
            feedType = resolvedNewType,
            lastPolled = null,
            showInInbox = showInInbox ?: true,
            thumbnailUrl = discoveredThumbnailUrl,
        )
    }
    val nextFeedType =
        applyFeedTypeIfToggleable(
            dao = dao,
            existingLocal = existingLocal,
            requestedFeedType = requestedFeedType?.takeIf { it == FeedType.PODCAST },
            markDirty = isPublic,
            nodeId = nodeId,
        )
    val resolvedTitle =
        resolveSubscribedFeedTitle(
            existingTitle = existingLocal.title,
            existingUrl = existingLocal.url,
            cleanTitleOverride = cleanTitleOverride,
            fallbackTitle = fallbackTitle,
        )
    return existingLocal.copy(
        title = resolvedTitle,
        siteUrl = existingLocal.siteUrl?.takeIf { it.isNotBlank() } ?: cleanSiteUrl,
        feedType = nextFeedType,
        isActive = true,
        showInInbox = showInInbox ?: existingLocal.showInInbox,
        thumbnailUrl = existingLocal.thumbnailUrl ?: discoveredThumbnailUrl,
    )
}

private fun resolveNewFeedTypeWire(rawUrl: String, requestedFeedType: FeedType?): String {
    val inferredType = inferFeedTypeWireValue(rawUrl)
    return if (requestedFeedType == FeedType.PODCAST && inferredType == "rss") {
        FeedType.PODCAST.wireValue
    } else {
        inferredType
    }
}

private suspend fun reactivateArchivedFeedLocked(
    dao: RocheDao,
    existingLocal: FeedRow,
    cleanTitleOverride: String?,
    fallbackTitle: String,
    requestedFeedType: FeedType?,
    nodeId: String,
    hasPrefetchedBatch: Boolean,
    discoveredSiteUrl: String? = null,
    discoveredThumbnailUrl: String? = null,
    showInInbox: Boolean? = null,
): Pair<FeedRow?, String> {
    val syncable = isSyncablePublicUrl(existingLocal.url)
    dao.updateFeedActiveGraph(
        feedId = existingLocal.id,
        isActive = true,
        markDirty = syncable,
        nodeId = nodeId,
    )
    val nextShowInInbox =
        applyReactivatedShowInInboxInTx(dao, existingLocal, showInInbox, syncable, nodeId)
    val nextTitle =
        resolveSubscribedFeedTitle(
            existingTitle = existingLocal.title,
            existingUrl = existingLocal.url,
            cleanTitleOverride = cleanTitleOverride,
            fallbackTitle = fallbackTitle,
        )
    if (nextTitle != existingLocal.title) {
        dao.updateFeedTitleGraph(
            feedId = existingLocal.id,
            cleanTitle = nextTitle,
            markDirty = syncable,
            nodeId = nodeId,
        )
    }
    val nextFeedType =
        applyFeedTypeIfToggleable(
            dao = dao,
            existingLocal = existingLocal,
            requestedFeedType = requestedFeedType,
            markDirty = syncable,
            nodeId = nodeId,
        )
    val (filledSiteUrl, filledThumb) =
        backfillReactivatedFeedSiteAndThumbInTx(
            dao = dao,
            existingLocal = existingLocal,
            discoveredSiteUrl = discoveredSiteUrl,
            discoveredThumbnailUrl = discoveredThumbnailUrl,
            syncable = syncable,
            nodeId = nodeId,
        )
    val entityToPoll =
        if (hasPrefetchedBatch) {
            existingLocal.copy(
                title = nextTitle,
                siteUrl = existingLocal.siteUrl ?: filledSiteUrl,
                feedType = nextFeedType,
                isActive = true,
                showInInbox = nextShowInInbox,
                thumbnailUrl = existingLocal.thumbnailUrl ?: filledThumb,
            )
        } else {
            null
        }
    return entityToPoll to nextTitle
}

private suspend fun applyReactivatedShowInInboxInTx(
    dao: RocheDao,
    existingLocal: FeedRow,
    showInInbox: Boolean?,
    syncable: Boolean,
    nodeId: String,
): Boolean {
    if (showInInbox == null || showInInbox == existingLocal.showInInbox) {
        return existingLocal.showInInbox
    }
    dao.updateFeedShowInInboxGraph(
        feedId = existingLocal.id,
        showInInbox = showInInbox,
        markDirty = syncable,
        nodeId = nodeId,
    )
    return showInInbox
}

private suspend fun backfillReactivatedFeedSiteAndThumbInTx(
    dao: RocheDao,
    existingLocal: FeedRow,
    discoveredSiteUrl: String?,
    discoveredThumbnailUrl: String?,
    syncable: Boolean,
    nodeId: String,
): Pair<String?, String?> {
    val filledSiteUrl =
        discoveredSiteUrl
            ?.trim()
            ?.takeIf { existingLocal.siteUrl.isNullOrBlank() }
            ?.takeIf {
                dao.updateFeedSiteUrlIfMissingInTx(existingLocal.id, it, syncable, nodeId)
            }
    val filledThumb =
        discoveredThumbnailUrl
            ?.trim()
            ?.takeIf { existingLocal.thumbnailUrl.isNullOrBlank() }
            ?.takeIf {
                dao.updateFeedThumbnailIfMissingInTx(
                    feedId = existingLocal.id,
                    thumbnailUrl = it,
                    nowIso = nowUtcIso(),
                    nodeId = nodeId,
                    markDirty = syncable,
                )
            }
    return filledSiteUrl to filledThumb
}

private suspend fun applyFeedTypeIfToggleable(
    dao: RocheDao,
    existingLocal: FeedRow,
    requestedFeedType: FeedType?,
    markDirty: Boolean,
    nodeId: String,
): String {
    val currentType = FeedType.fromWireValue(existingLocal.feedType)
    val canToggle =
        requestedFeedType != null &&
            (requestedFeedType == FeedType.RSS || requestedFeedType == FeedType.PODCAST) &&
            (currentType == FeedType.RSS || currentType == FeedType.PODCAST) &&
            currentType != requestedFeedType
    if (!canToggle) return existingLocal.feedType
    dao.updateFeedTypeGraph(
        feedId = existingLocal.id,
        targetFeedType = requestedFeedType.wireValue,
        markDirty = markDirty,
        nodeId = nodeId,
    )
    return requestedFeedType.wireValue
}

internal suspend fun setFeedIncludeShortsPref(
    database: RocheDatabase,
    syncManager: SyncManager,
    mutationNotifier: LocalMutationNotifier,
    feedId: String,
    includeShorts: Boolean,
): Result<Boolean> =
    updateFeedFlagPref(database, syncManager, mutationNotifier, feedId, includeShorts) {
        dao,
        markDirty,
        nodeId ->
        dao.updateFeedIncludeShortsGraph(
            feedId = feedId,
            includeShorts = includeShorts,
            markDirty = markDirty,
            nodeId = nodeId,
        )
    }

internal suspend fun setFeedFullContentPref(
    database: RocheDatabase,
    syncManager: SyncManager,
    mutationNotifier: LocalMutationNotifier,
    feedId: String,
    fetchFullContent: Boolean,
): Result<Boolean> =
    updateFeedFlagPref(database, syncManager, mutationNotifier, feedId, fetchFullContent) {
        dao,
        markDirty,
        nodeId ->
        dao.updateFeedFullContentGraph(
            feedId = feedId,
            fetchFullContent = fetchFullContent,
            markDirty = markDirty,
            nodeId = nodeId,
        )
    }

internal suspend fun setFeedShowInInboxPref(
    database: RocheDatabase,
    syncManager: SyncManager,
    mutationNotifier: LocalMutationNotifier,
    feedId: String,
    showInInbox: Boolean,
): Result<Boolean> =
    updateFeedFlagPref(database, syncManager, mutationNotifier, feedId, showInInbox) {
        dao,
        markDirty,
        nodeId ->
        dao.updateFeedShowInInboxGraph(
            feedId = feedId,
            showInInbox = showInInbox,
            markDirty = markDirty,
            nodeId = nodeId,
        )
    }

private suspend fun updateFeedFlagPref(
    database: RocheDatabase,
    syncManager: SyncManager,
    mutationNotifier: LocalMutationNotifier,
    feedId: String,
    value: Boolean,
    applyInTx: suspend (RocheDao, Boolean, String) -> Boolean,
): Result<Boolean> = runSuspendCatching {
    val dao = database.dao()
    val nodeId = syncManager.currentLocalPeerId()
    val changed = database.inWriteTx {
        val existing = dao.getFeedById(feedId) ?: missingFeedError(feedId)
        applyInTx(dao, isSyncablePublicUrl(existing.url), nodeId)
    }
    if (changed) {
        mutationNotifier.notifyLocalMutation()
    }
    value
}
