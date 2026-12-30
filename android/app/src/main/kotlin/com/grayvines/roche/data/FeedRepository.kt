package com.grayvines.roche.data

import com.grayvines.roche.core.FoundInSource
import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.RocheDispatchers
import com.grayvines.roche.core.deterministicTagId
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.normalizeTagName
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.feeds.AntennaPodImportReport
import com.grayvines.roche.data.feeds.DEFAULT_FEED_DISCOVERY_TIMEOUT_MS
import com.grayvines.roche.data.feeds.DEFAULT_YT_BACKFILL_MAX_PAGES
import com.grayvines.roche.data.feeds.FeedPollAbortReason
import com.grayvines.roche.data.feeds.FeedPollAbortedException
import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.feeds.PolledFeedOutcome
import com.grayvines.roche.data.feeds.SharedPdfCacheStore
import com.grayvines.roche.data.feeds.YoutubeBackfillCoordinator
import com.grayvines.roche.data.feeds.YoutubeBackfillCursor
import com.grayvines.roche.data.feeds.YoutubeBackfillResult
import com.grayvines.roche.data.feeds.canonicalizeFeedUrl
import com.grayvines.roche.data.feeds.commitAntennaPodBackupWithOutcome
import com.grayvines.roche.data.feeds.discoverFeedFromUrl
import com.grayvines.roche.data.feeds.previewAntennaPodBackup
import com.grayvines.roche.data.feeds.resolveFeedPollAbortReason
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.ItemTagRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.TagRow
import com.grayvines.roche.data.local.insertItemTag
import com.grayvines.roche.data.local.updateFeedActiveGraph
import com.grayvines.roche.data.local.updateFeedFullContentGraph
import com.grayvines.roche.data.local.updateFeedIncludeShortsGraph
import com.grayvines.roche.data.local.updateFeedPodcastSettingsGraph
import com.grayvines.roche.data.local.updateFeedShowInInboxGraph
import com.grayvines.roche.data.local.updateFeedTitleGraph
import com.grayvines.roche.data.local.updateFeedTypeGraph
import com.grayvines.roche.data.local.upsertTag
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.settings.clampPlaybackSpeed
import com.grayvines.roche.media.OfflineCacheManager
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.model.normalized
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val FEED_LOG_TAG = "FeedRepository"
internal const val PAUSED_FEED_REFRESH_MESSAGE = "Resume this feed to refresh it"

internal class FeedPausedException(val feedTitle: String) :
    IllegalStateException(PAUSED_FEED_REFRESH_MESSAGE)

internal class FeedRefreshSkippedException(val reason: FeedPollAbortReason) :
    IllegalStateException("Feed refresh skipped ($reason)")

internal data class FeedPlaybackTarget(
    val feedId: String,
    val customPlaybackSpeed: Float?,
    val skipSilence: Boolean? = null,
    val volumeBoost: VolumeBoost? = null,
    val skipIntroSecs: Int = 0,
    val skipEndingSecs: Int = 0,
)

class FeedRepository
internal constructor(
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
    private val dispatchers: RocheDispatchers = RocheDispatchers.Default,
) {
    private val database: RocheDatabase = catalog.database
    private val dao = database.dao()
    private val youtubeBackfill =
        YoutubeBackfillCoordinator(
            database = database,
            publicWebFetcher = publicWebFetcher,
            localPeerIdProvider = settings::currentLocalPeerId,
            mutationNotifier = mutationNotifier,
            computationDispatcher = dispatchers.default,
        )
    private val wantToReadContext =
        WantToReadEnrichmentContext(
            catalog = catalog,
            publicWebFetcher = publicWebFetcher,
            offlineCacheManager = offlineCacheManager,
            syncManager = syncManager,
            mutationNotifier = mutationNotifier,
            sharedPdfCacheStore = sharedPdfCacheStore,
            cacheDir = cacheDir,
            backgroundScope = backgroundScope,
        )

    internal val hasBackgroundScope: Boolean
        get() = backgroundScope != null

    suspend fun setFeedAutoDownload(feedId: String, enabled: Boolean): Result<Boolean> =
        withContext(dispatchers.default) {
            updatePodcastFeedSettingsField(database, syncManager, mutationNotifier, feedId) {
                    it.copy(autoDownloadEpisodes = enabled)
                }
                .map { updated ->
                    if (updated.autoDownloadEpisodes) {
                        triggerAutoDownloadNewEpisodes()
                    }
                    updated.autoDownloadEpisodes
                }
        }

    suspend fun setFeedPlaybackSpeed(
        feedId: String,
        speed: Float?,
    ): Result<PodcastFeedSettings> =
        withContext(dispatchers.default) {
            val clamped = speed?.takeIf { it.isFinite() }?.let(::clampPlaybackSpeed)
            updatePodcastFeedSettingsField(database, syncManager, mutationNotifier, feedId) {
                it.copy(customPlaybackSpeed = clamped)
            }
        }

    suspend fun updatePodcastFeedSettings(
        feedId: String,
        settings: PodcastFeedSettings,
    ): Result<PodcastFeedSettings> =
        withContext(dispatchers.default) {
            runSuspendCatching {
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
                    triggerAutoDownloadNewEpisodes()
                }
                normalized
            }
        }

    suspend fun setFeedIncludeShorts(feedId: String, includeShorts: Boolean): Result<Boolean> =
        withContext(dispatchers.default) {
            updateFeedFlagPref(database, syncManager, mutationNotifier, feedId, includeShorts) {
                dao,
                markDirty,
                nodeId ->
                dao.updateFeedIncludeShortsGraph(feedId, includeShorts, markDirty, nodeId)
            }
        }

    suspend fun setFeedFetchFullContent(
        feedId: String,
        fetchFullContent: Boolean,
    ): Result<Boolean> =
        withContext(dispatchers.default) {
            updateFeedFlagPref(database, syncManager, mutationNotifier, feedId, fetchFullContent) {
                dao,
                markDirty,
                nodeId ->
                dao.updateFeedFullContentGraph(feedId, fetchFullContent, markDirty, nodeId)
            }
        }

    suspend fun setFeedShowInInbox(feedId: String, showInInbox: Boolean): Result<Boolean> =
        withContext(dispatchers.default) {
            updateFeedFlagPref(database, syncManager, mutationNotifier, feedId, showInInbox) {
                dao,
                markDirty,
                nodeId ->
                dao.updateFeedShowInInboxGraph(feedId, showInInbox, markDirty, nodeId)
            }
        }

    internal suspend fun loadFeedBackfillIdentity(feedId: String): Pair<String, Boolean>? =
        withContext(dispatchers.default) {
            dao.getFeedById(feedId)?.let { feed -> feed.url to feed.includeShorts }
        }

    internal suspend fun loadFeedPlaybackTarget(feedId: String): FeedPlaybackTarget? =
        withContext(dispatchers.default) {
            dao.getFeedById(feedId)?.let { feed ->
                FeedPlaybackTarget(
                    feedId = feed.id,
                    customPlaybackSpeed = feed.customPlaybackSpeed,
                    skipSilence = feed.skipSilence,
                    volumeBoost = VolumeBoost.fromWireValueOrNull(feed.volumeBoost),
                    skipIntroSecs = feed.skipIntroSecs,
                    skipEndingSecs = feed.skipEndingSecs,
                )
            }
        }

    internal suspend fun importOpml(opmlXml: String): Result<Int> =
        withContext(dispatchers.default) {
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
        withContext(dispatchers.default) { runSuspendCatching { exportOpmlCore(dao = dao) } }

    internal suspend fun previewAntennaPodImport(backupFile: File): Result<AntennaPodImportReport> =
        withContext(dispatchers.default) {
            runSuspendCatching {
                previewAntennaPodBackup(database = database, backupFile = backupFile)
            }
        }

    internal suspend fun importAntennaPodBackup(backupFile: File): Result<AntennaPodImportReport> =
        withContext(dispatchers.default) {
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

    internal suspend fun renameFeedWithOutcome(
        feedId: String,
        newTitle: String,
    ): Pair<String, Boolean>? =
        withContext(dispatchers.default) {
            val cleanTitle = newTitle.trim()
            if (cleanTitle.isBlank()) {
                null
            } else {
                val nodeId = syncManager.currentLocalPeerId()
                database
                    .inWriteTx { renameFeedInTx(dao, feedId, cleanTitle, nodeId) }
                    ?.let { changed ->
                        if (changed) {
                            mutationNotifier.notifyLocalMutation()
                        }
                        cleanTitle to changed
                    }
            }
        }

    internal suspend fun renameFeed(feedId: String, newTitle: String): String? =
        renameFeedWithOutcome(feedId = feedId, newTitle = newTitle)?.first

    internal suspend fun isFeedActive(feedId: String): Boolean =
        withContext(dispatchers.default) { dao.getFeedById(feedId)?.isActive == true }

    internal suspend fun updateFeedUrl(
        feedId: String,
        rawNewUrl: String,
    ): Result<Pair<String, Boolean>> =
        withContext(dispatchers.default) {
            runSuspendCatching {
                applyEditedFeedUrl(
                    database = database,
                    publicWebFetcher = publicWebFetcher,
                    syncManager = syncManager,
                    mutationNotifier = mutationNotifier,
                    feedId = feedId,
                    rawNewUrl = rawNewUrl,
                )
            }
        }

    internal suspend fun setFeedType(feedId: String, targetType: FeedType): Result<FeedType> =
        withContext(dispatchers.default) {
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
        }

    suspend fun toggleFeedArchive(feedId: String): Result<Pair<String, Boolean>> =
        withContext(dispatchers.default) {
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
        }

    internal suspend fun applyTagToFeedItems(feedId: String, tagName: String): Int =
        withContext(dispatchers.default) {
            val normalized = normalizeTagName(tagName)
            if (normalized.isBlank()) {
                0
            } else {
                val nodeId = syncManager.currentLocalPeerId()
                val taggedCount = database.inWriteTx {
                    applyTagToFeedItemsInTx(dao, feedId, normalized, nodeId)
                }
                if (taggedCount > 0) {
                    mutationNotifier.notifyLocalMutation()
                }
                taggedCount
            }
        }

    suspend fun refreshFeed(feedId: String): Result<String> =
        withContext(dispatchers.default) {
            runSuspendCatching {
                catalog.ensureSystemSeeded()
                val localFeed = dao.getFeedById(feedId) ?: missingFeedError(feedId)
                if (!localFeed.isActive) {
                    throw FeedPausedException(localFeed.title)
                }
                val initialFetchUrl = canonicalizeFeedUrl(localFeed.url)
                syncManager.withSyncIndicator {
                    val currentSettings = settings.settings.first()
                    val localPoll =
                        LocalFeedPoller.pollFeedDetailed(
                            dao = dao,
                            publicWebFetcher = publicWebFetcher,
                            feed = localFeed,
                            localPeerId = currentSettings.peerId,
                            writeLock = database.writeLock,
                        )
                    resolveRefreshFeedOutcome(
                        dao = dao,
                        syncManager = syncManager,
                        mutationNotifier = mutationNotifier,
                        localFeed = localFeed,
                        initialFetchUrl = initialFetchUrl,
                        currentSettings = currentSettings,
                        localPoll = localPoll,
                        triggerAutoDownload = ::triggerAutoDownloadNewEpisodes,
                    )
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
        withContext(dispatchers.default) {
            runSuspendCatching {
                deleteFeedLocally(
                    database = database,
                    syncManager = syncManager,
                    offlineCacheManager = offlineCacheManager,
                    mutationNotifier = mutationNotifier,
                    feedId = feedId,
                )
            }
        }

    internal suspend fun enrichCatalogEntryDetailed(
        entryId: String,
        forceRefresh: Boolean = false,
    ): Result<CatalogEnrichOutcome> =
        withContext(dispatchers.default) {
            runSuspendCatching {
                val cleanId = entryId.trim()
                if (cleanId.isEmpty()) {
                    CatalogEnrichOutcome(enriched = false)
                } else {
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
                        forceRefresh = forceRefresh,
                    )
                }
            }
        }

    internal suspend fun enrichCatalogEntryOnline(
        entryId: String,
        forceRefresh: Boolean = false,
    ): Result<Boolean> = enrichCatalogEntryDetailed(entryId, forceRefresh).map { it.enriched }

    internal suspend fun enrichCatalogEntriesBatch(
        entryIds: List<String>
    ): Result<Map<String, CatalogEnrichOutcome>> =
        withContext(dispatchers.default) {
            runSuspendCatching {
                enrichCatalogEntriesBatchCore(
                    dao = dao,
                    settings = settings,
                    syncManager = syncManager,
                    serverApi = serverApi,
                    publicWebFetcher = publicWebFetcher,
                    mutationNotifier = mutationNotifier,
                    writeLock = database.writeLock,
                    cacheDir = cacheDir,
                    entryIds = entryIds,
                )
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
        foundIn: FoundInSource? = null,
    ): SaveUrlResult =
        withContext(dispatchers.default) {
            saveWantToReadUrl(
                context = wantToReadContext,
                inputUrl = inputUrl,
                titleOverride = titleOverride,
                tagCsv = tagCsv,
                forcedContentType = forcedContentType,
                pdfInputStream = pdfInputStream,
                awaitPdfCacheCopy = awaitPdfCacheCopy,
                allowOverwriteExistingPdf = allowOverwriteExistingPdf,
                foundIn = foundIn,
            )
        }

    internal suspend fun lookupUrlInLibrary(rawUrl: String): UrlLibraryMatch? =
        withContext(dispatchers.io) { lookupLibraryEntryByUrl(database, catalog, rawUrl) }

    internal suspend fun attachFoundInProvenance(
        entryId: String,
        foundIn: FoundInSource?,
        addToQueue: Boolean,
    ): AttachFoundInResult? =
        withContext(dispatchers.default) {
            attachFoundInProvenanceInDb(
                database = database,
                catalog = catalog,
                syncManager = syncManager,
                mutationNotifier = mutationNotifier,
                entryId = entryId,
                foundIn = foundIn,
                addToQueue = addToQueue,
            )
        }

    internal suspend fun resolveFoundInTargetEntryId(source: FoundInSource): String? =
        withContext(dispatchers.io) { resolveFoundInTargetEntryId(database, catalog, source) }

    internal suspend fun undoInlineLinkQueue(
        entryId: String,
        collectionId: String,
        wasNewlyInserted: Boolean,
    ): Boolean =
        withContext(dispatchers.default) {
            undoInlineLinkQueueInDb(
                database = database,
                catalog = catalog,
                syncManager = syncManager,
                offlineCacheManager = offlineCacheManager,
                mutationNotifier = mutationNotifier,
                entryId = entryId,
                collectionId = collectionId,
                wasNewlyInserted = wasNewlyInserted,
            )
        }

    suspend fun discoverAndSubscribeFeed(
        inputUrl: String,
        titleOverride: String? = null,
        feedType: FeedType? = null,
        showInInbox: Boolean? = null,
        hintedFeedType: FeedType? = null,
        discoveryTimeoutMs: Long? = DEFAULT_FEED_DISCOVERY_TIMEOUT_MS,
    ): Result<SaveUrlResult> = syncManager.withSyncIndicator {
        withContext(dispatchers.default) {
            runSuspendCatching {
                val isYtInput = isYoutubeFeedInput(inputUrl)
                if (feedType == FeedType.YOUTUBE) {
                    require(isYtInput) {
                        "Enter a YouTube @handle, channel, playlist, video, or youtube.com feed URL"
                    }
                }
                val discovered =
                    discoverFeedFromUrl(
                            publicWebFetcher = publicWebFetcher,
                            rawInputUrl = inputUrl,
                            explicitFeedType = feedType,
                            hintedFeedType = hintedFeedType,
                            timeoutMs = discoveryTimeoutMs,
                        )
                        .getOrThrow()
                val subscribed =
                    subscribeFeedLocally(
                        database = database,
                        publicWebFetcher = publicWebFetcher,
                        settings = settings,
                        url = discovered.feedUrl,
                        submittedUrl = inputUrl,
                        titleOverride = titleOverride?.trim()?.takeIf { it.isNotBlank() },
                        prefetchedBatch = discovered.prefetchedBatch,
                        discoveredSiteTitle = discovered.siteTitle,
                        discoveredSiteUrl = discovered.siteUrl,
                        discoveredThumbnailUrl = discovered.thumbnailUrl,
                        explicitFeedType = feedType,
                        resolvedFeedType = discovered.resolvedFeedType,
                        showInInbox = showInInbox,
                    )
                mutationNotifier.notifyLocalMutation()
                SaveUrlResult(
                    title = subscribed.title,
                    kind = SavedResourceKind.FEED,
                    feedId = subscribed.feedId,
                    subscribeOutcome = subscribed.outcome,
                )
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
    ) =
        runWantToReadEnrichment(
            context = wantToReadContext,
            itemId = itemId,
            url = url,
            hasUserTitleOverride = hasUserTitleOverride,
            pdfInputStream = pdfInputStream,
        )

    private suspend fun triggerAutoDownloadNewEpisodes() {
        if (backgroundScope != null) {
            syncManager.scheduleAutoDownloadEpisodes()
        } else {
            offlineCacheManager.autoDownloadNewEpisodes()
        }
    }
}

internal suspend fun renameFeedInTx(
    dao: RocheDao,
    feedId: String,
    cleanTitle: String,
    nodeId: String,
): Boolean? =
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

internal suspend fun applyTagToFeedItemsInTx(
    dao: RocheDao,
    feedId: String,
    normalizedTag: String,
    nodeId: String,
): Int {
    val itemIds = dao.getUnarchivedItemIdsForFeed(feedId)
    if (itemIds.isEmpty()) return 0
    val existingTag =
        dao.getTagByName(normalizedTag)
            ?: TagRow(id = deterministicTagId(normalizedTag), name = normalizedTag).also {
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
    return count
}

private suspend fun resolveRefreshFeedOutcome(
    dao: RocheDao,
    syncManager: SyncManager,
    mutationNotifier: LocalMutationNotifier,
    localFeed: FeedRow,
    initialFetchUrl: String,
    currentSettings: Settings,
    localPoll: Result<PolledFeedOutcome>,
    triggerAutoDownload: suspend () -> Unit,
): String {
    val localError = localPoll.exceptionOrNull()
    if (localError is FeedPollAbortedException) {
        rethrowAbortedRefresh(localError)
    }
    val resolvedFeed =
        if (localPoll.isSuccess) {
            mutationNotifier.notifyLocalMutation()
            val expectedFetchUrl =
                canonicalizeFeedUrl(localPoll.getOrNull()?.effectiveFeedUrl ?: initialFetchUrl)
            requireUnchangedActiveFeed(dao, localFeed.id, expectedFetchUrl)
        } else {
            val pollFailure = localError ?: IllegalStateException("Feed refresh failed")
            if (!syncManager.canAttemptServerAutoRequest(currentSettings)) {
                throw pollFailure
            }
            val beforeEntryIds =
                dao.getCollectionMemberships(localFeed.id).mapTo(HashSet()) { it.entryId }
            val syncOutcome = syncManager.syncPeerStateOnly()
            val refreshed = requireUnchangedActiveFeed(dao, localFeed.id, initialFetchUrl)
            val receivedNewItems =
                dao.getCollectionMemberships(localFeed.id).any { it.entryId !in beforeEntryIds }
            val serverRescued =
                syncOutcome.isSuccess && (refreshed.lastError.isNullOrBlank() || receivedNewItems)
            if (!serverRescued) {
                throw pollFailure
            }
            refreshed
        }
    triggerAutoDownload()
    return resolvedFeed.title.ifBlank { localFeed.title.ifBlank { localFeed.id } }
}

private fun rethrowAbortedRefresh(error: FeedPollAbortedException): Nothing =
    when (error.reason) {
        FeedPollAbortReason.PAUSED -> throw FeedPausedException(error.feedTitle)
        FeedPollAbortReason.DELETED,
        FeedPollAbortReason.URL_CHANGED -> throw FeedRefreshSkippedException(error.reason)
    }

private suspend fun requireUnchangedActiveFeed(
    dao: RocheDao,
    feedId: String,
    initialFetchUrl: String,
): FeedRow {
    val fresh = dao.getFeedById(feedId)
    val abortReason = resolveFeedPollAbortReason(fresh, initialFetchUrl)
    if (abortReason != null || fresh == null) {
        rethrowAbortedRefresh(
            FeedPollAbortedException(
                reason = abortReason ?: FeedPollAbortReason.DELETED,
                feedTitle = fresh?.title.orEmpty(),
            )
        )
    }
    return fresh
}
