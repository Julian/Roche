package com.grayvines.roche.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.grayvines.roche.core.RocheDispatchers
import com.grayvines.roche.data.enrichment.AlbumStreamingResolver
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.DiaryDao
import com.grayvines.roche.data.local.EntryHackerNewsIdRow
import com.grayvines.roche.data.local.EntrySimulcastProjectionRow
import com.grayvines.roche.data.local.FeedEntryLinkRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.SeedData
import com.grayvines.roche.data.local.SyncDao
import com.grayvines.roche.data.local.insertItemTags
import com.grayvines.roche.data.local.upsertFeeds
import com.grayvines.roche.data.local.upsertItems
import com.grayvines.roche.data.local.upsertTags
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.remote.VpnTransportCheck
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.sync.NetworkTierProvider
import com.grayvines.roche.media.DEFAULT_MAX_OFFLINE_CACHE_BYTES
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher

fun tailnetNetworkTierProvider(
    tierProvider: () -> NetworkTier = { NetworkTier.WIFI }
): NetworkTierProvider =
    object : NetworkTierProvider {
        override fun currentNetworkTier(): NetworkTier = tierProvider()

        override fun isVpnTransportActive(): Boolean = true
    }

fun tailnetServerApi(transport: HttpTransport): RocheServerApi =
    RocheServerApi(vpnCheck = VpnTransportCheck { true }, transport = transport)

internal suspend fun RocheDao.loadAllPreviewItemsForTest(): List<InboxItemRow> {
    val ids = getRecentLiveInboxEntryIds(Int.MAX_VALUE)
    if (ids.isEmpty()) return emptyList()
    val feedsById = getAllFeeds().associateBy { it.id }
    val rawRows = ids.chunked(450).flatMap { getRawPreviewRowsByIds(it) }
    if (rawRows.isEmpty()) return emptyList()
    val foundIds = rawRows.map { it.id }
    val sourceLinks = ArrayList<FeedEntryLinkRow>()
    val legacyLinks = ArrayList<FeedEntryLinkRow>()
    val starredIds = HashSet<String>()
    val wantIds = HashSet<String>()
    val consumedIds = HashSet<String>()
    val hnRows = ArrayList<EntryHackerNewsIdRow>()
    val simulcastRows = ArrayList<EntrySimulcastProjectionRow>()
    for (chunk in foundIds.chunked(450)) {
        sourceLinks.addAll(getFeedSourceLinksForEntries(chunk))
        legacyLinks.addAll(getLegacyFeedLinksForEntries(chunk))
        starredIds.addAll(getStarredEntryIdsIn(chunk))
        wantIds.addAll(getWantEntryIdsIn(chunk))
        consumedIds.addAll(getConsumedEntryIdsIn(chunk))
        hnRows.addAll(getHackerNewsIdsForEntries(chunk))
        simulcastRows.addAll(getEntrySimulcastProjections(chunk))
    }
    val lookups =
        BulkPreviewLookups(
            feedIndex = buildFeedMembershipIndexFromLinks(sourceLinks, legacyLinks, feedsById),
            starredIds = starredIds,
            wantIds = wantIds,
            consumedIds = consumedIds,
            hackerNewsByEntryId = hnRows.associate { it.entryId to it.hackerNewsId },
            simulcastByEntryId = simulcastRows.associateBy { it.entryId },
        )
    val authorPool = HashMap<String, String>()
    return rawRows
        .map { assemblePreviewRow(it, lookups, authorPool) }
        .sortedWith(
            compareByDescending<InboxItemRow> { it.publishedAt ?: it.createdAt }
                .thenByDescending { it.id }
        )
}

fun mockRepository(
    database: RocheDatabase,
    settings: SettingsRepository,
    transport: HttpTransport,
    cacheDir: File? = null,
    networkTierProvider: NetworkTierProvider = tailnetNetworkTierProvider(),
    backgroundScope: CoroutineScope? = null,
    albumStreamingResolver: AlbumStreamingResolver? = null,
    maxOfflineCacheBytes: Long = DEFAULT_MAX_OFFLINE_CACHE_BYTES,
    dispatchers: RocheDispatchers = RocheDispatchers.Default,
    beforeDomainLoad: (suspend () -> Unit)? = null,
    mutationDebounceMs: Long = 0L,
): RocheRepository =
    RocheRepository.create(
        database = database,
        serverApi = tailnetServerApi(transport),
        publicWebFetcher = PublicWebFetcher(transport),
        settings = settings,
        cacheDir = cacheDir,
        networkTierProvider = networkTierProvider,
        backgroundScope = backgroundScope,
        albumStreamingResolver = albumStreamingResolver,
        maxOfflineCacheBytes = maxOfflineCacheBytes,
        mutationDebounceMs = mutationDebounceMs,
        dispatchers = dispatchers,
        beforeDomainLoad = beforeDomainLoad,
    )

fun testDispatchers(dispatcher: CoroutineDispatcher): RocheDispatchers =
    RocheDispatchers(default = dispatcher, io = Dispatchers.IO)

@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.collectInBackground(flow: Flow<*>): Job =
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { flow.collect() }

class ManagedTestDatabase(allowMainThreadQueries: Boolean = false) : AutoCloseable {
    private val roomScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val database: RocheDatabase =
        RocheDatabase.createInMemory(
            queryCoroutineContext = roomScope.coroutineContext,
            allowMainThreadQueries = allowMainThreadQueries,
        )

    override fun close() {
        runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
        database.close()
    }
}

class TestRocheEnv(
    tempDir: File,
    prefsFileName: String = "test_settings.preferences_pb",
    val dispatchers: RocheDispatchers = RocheDispatchers.Default,
    prewarmSettings: Boolean = true,
) {
    private val managedDb = ManagedTestDatabase()
    val database: RocheDatabase
        get() = managedDb.database

    val dataStoreScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val settings: SettingsRepository =
        SettingsRepository(
            PreferenceDataStoreFactory.create(
                scope = dataStoreScope,
                produceFile = { File(tempDir, prefsFileName) },
            )
        )
    val repository: RocheRepository =
        mockRepository(
            database = database,
            settings = settings,
            transport = { HttpResponse(statusCode = 200, body = "{}") },
            dispatchers = dispatchers,
        )

    init {
        if (prewarmSettings) {
            runBlocking { settings.prewarm() }
        }
    }

    suspend fun seedDefaultData() {
        val dao = database.dao()
        dao.upsertFeeds(SeedData.feeds)
        dao.upsertTags(SeedData.tags)
        dao.upsertItems(SeedData.items)
        dao.insertItemTags(SeedData.itemTags)
    }

    fun close() {
        runBlocking { dataStoreScope.coroutineContext[Job]?.cancelAndJoin() }
        managedDb.close()
    }
}

internal suspend fun DiaryDao.insertConsumptionLogsIgnore(logs: List<ConsumptionLogEntity>) {
    if (logs.isEmpty()) return
    if (this is SyncDao) {
        executeInTransaction { logs.forEach { insertConsumptionLogIgnore(it) } }
    } else {
        logs.forEach { insertConsumptionLogIgnore(it) }
    }
}

internal suspend fun DiaryDao.getAllComparisonsForTest(
    limit: Int = 10_000
): List<ComparisonEntity> =
    (getDirtyComparisonsPage(limit) + getCleanComparisonsByTsPage(limit))
        .distinctBy { it.id }
        .sortedWith(compareBy(ComparisonEntity::ts, ComparisonEntity::id))
