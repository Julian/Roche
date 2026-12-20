package com.grayvines.roche.data.sync

import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.parseIsoEpochSecs
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PeerNodeDto
import java.time.Instant
import java.util.Locale
import uniffi.roche_core.FeedPollState
import uniffi.roche_core.NetworkTier as CoreNetworkTier
import uniffi.roche_core.PeerNode
import uniffi.roche_core_ffi.hrwComputeThroughputWeight
import uniffi.roche_core_ffi.hrwShouldPeerPoll
import uniffi.roche_core_ffi.hrwUpdateThroughputEwma

internal const val SERVER_PEER_ID = "server"
internal const val DEFAULT_ONLINE_PEER_WEIGHT = 1.0
internal const val MIN_PEER_WEIGHT = 0.2
internal const val MAX_PEER_WEIGHT = 10.0

fun interface NetworkTierProvider {
    fun currentNetworkTier(): NetworkTier

    fun isVpnTransportActive(): Boolean = false

    fun activeTailnetDomains(): List<String> = emptyList()
}

internal fun computeThroughputWeight(
    feedsCompleted: Int,
    itemsProcessed: Int,
    elapsedSeconds: Double,
): Double = hrwComputeThroughputWeight(feedsCompleted, itemsProcessed, elapsedSeconds)

internal fun updateThroughputEwma(currentWeight: Double, sampleWeight: Double): Double =
    hrwUpdateThroughputEwma(currentWeight, sampleWeight)

internal fun shouldPeerPollFeed(
    localPeerId: String,
    activePeers: List<PeerNodeDto>,
    feed: FeedRow,
    nowInstant: Instant = Instant.now(),
): Boolean =
    hrwShouldPeerPoll(
        localPeerId = localPeerId,
        activePeers = activePeers.map { it.toCorePeerNode(nowInstant.epochSecond) },
        source = feed.toFfiPollableSource(),
        nowEpochSecs = nowInstant.epochSecond,
        forceLocalForNonPublic = true,
    )

internal fun shouldPeerPollBoard(
    localPeerId: String,
    activePeers: List<PeerNodeDto>,
    board: BoardEntity,
    nowEpochSeconds: Long = Instant.now().epochSecond,
): Boolean =
    hrwShouldPeerPoll(
        localPeerId = localPeerId,
        activePeers = activePeers.map { it.toCorePeerNode(nowEpochSeconds) },
        source = board.toFfiPollableSource(),
        nowEpochSecs = nowEpochSeconds,
        forceLocalForNonPublic = true,
    )

internal fun shouldPeerPollBoard(
    localPeerId: String,
    activePeers: List<PeerNodeDto>,
    board: BoardEntity,
    nowInstant: Instant,
): Boolean =
    shouldPeerPollBoard(
        localPeerId = localPeerId,
        activePeers = activePeers,
        board = board,
        nowEpochSeconds = nowInstant.epochSecond,
    )

private const val POLL_CACHE_NS_FEED = "feed"
private const val POLL_CACHE_NS_BOARD = "board"

private data class PollSourceCacheKey(
    val namespace: String,
    val id: String,
    val url: String,
    val pollInterval: Int,
    val isActive: Boolean,
    val lastPolledAt: String?,
    val lastPolledBy: String?,
    val lastError: String?,
    val lastErrorBy: String?,
    val consecutiveFailures: Int,
)

internal class PeerPollDecisionCache(
    private val localPeerId: String,
    initialActivePeers: List<PeerNodeDto>,
) {
    private val lock = Any()
    private var cachedPeersRef: List<PeerNodeDto> = initialActivePeers
    private var cachedPeersHaveFallbackLastSeen: Boolean = initialActivePeers.any {
        parseIsoEpochSecs(it.lastSeenAt) == null
    }
    private var cachedCorePeers: List<PeerNode> = emptyList()
    private val ffiSourcesByKey = HashMap<PollSourceCacheKey, FeedPollState>()
    private val decisionByKey = HashMap<PollSourceCacheKey, Boolean>()
    private var cachedNowEpochSecs: Long = Long.MIN_VALUE
    private var evaluations: Int = 0

    internal val ffiEvaluationCount: Int
        get() = synchronized(lock) { evaluations }

    fun shouldPollFeed(
        activePeers: List<PeerNodeDto>,
        feed: FeedRow,
        nowInstant: Instant,
    ): Boolean =
        shouldPollCached(
            key =
                PollSourceCacheKey(
                    namespace = POLL_CACHE_NS_FEED,
                    id = feed.id,
                    url = feed.url,
                    pollInterval = feed.pollInterval,
                    isActive = feed.isActive,
                    lastPolledAt = feed.lastPolled,
                    lastPolledBy = feed.lastPolledBy,
                    lastError = feed.lastError,
                    lastErrorBy = feed.lastErrorBy,
                    consecutiveFailures = feed.consecutiveFailures,
                ),
            activePeers = activePeers,
            nowEpochSecs = nowInstant.epochSecond,
            buildSource = feed::toFfiPollableSource,
        )

    fun shouldPollBoard(
        activePeers: List<PeerNodeDto>,
        board: BoardEntity,
        nowEpochSeconds: Long,
    ): Boolean =
        shouldPollCached(
            key =
                PollSourceCacheKey(
                    namespace = POLL_CACHE_NS_BOARD,
                    id = board.id,
                    url = board.sourceUrl,
                    pollInterval = board.pollInterval,
                    isActive = board.isActive,
                    lastPolledAt = board.lastPolledAt,
                    lastPolledBy = board.lastPolledBy,
                    lastError = board.lastError,
                    lastErrorBy = board.lastErrorBy,
                    consecutiveFailures = board.consecutiveFailures,
                ),
            activePeers = activePeers,
            nowEpochSecs = nowEpochSeconds,
            buildSource = board::toFfiPollableSource,
        )

    private fun shouldPollCached(
        key: PollSourceCacheKey,
        activePeers: List<PeerNodeDto>,
        nowEpochSecs: Long,
        buildSource: () -> FeedPollState,
    ): Boolean =
        synchronized(lock) {
            val peersChanged = activePeers !== cachedPeersRef && activePeers != cachedPeersRef
            val timeChanged = nowEpochSecs != cachedNowEpochSecs
            if (peersChanged || timeChanged) {
                if (peersChanged) {
                    cachedPeersRef = activePeers
                    cachedPeersHaveFallbackLastSeen = activePeers.any {
                        parseIsoEpochSecs(it.lastSeenAt) == null
                    }
                }
                val needsFallbackRefresh = cachedPeersHaveFallbackLastSeen && timeChanged
                if (
                    peersChanged || cachedCorePeers.size != activePeers.size || needsFallbackRefresh
                ) {
                    cachedCorePeers = activePeers.map { it.toCorePeerNode(nowEpochSecs) }
                }
                cachedNowEpochSecs = nowEpochSecs
                decisionByKey.clear()
            }
            decisionByKey.getOrPut(key) {
                val ffiSource = ffiSourcesByKey.getOrPut(key, buildSource)
                evaluations += 1
                hrwShouldPeerPoll(
                    localPeerId = localPeerId,
                    activePeers = cachedCorePeers,
                    source = ffiSource,
                    nowEpochSecs = nowEpochSecs,
                    forceLocalForNonPublic = true,
                )
            }
        }
}

private fun parseCoreNetworkTier(raw: String): CoreNetworkTier =
    when (raw.trim().lowercase(Locale.ROOT)) {
        "wired" -> CoreNetworkTier.WIRED
        "cellular" -> CoreNetworkTier.CELLULAR
        "offline" -> CoreNetworkTier.OFFLINE
        else -> CoreNetworkTier.WIFI
    }

private fun formatEpochSecsIso(epochSecs: Long): String =
    Instant.ofEpochSecond(epochSecs).toString()

internal fun PeerNodeDto.toCorePeerNode(fallbackNowEpochSecs: Long): PeerNode =
    PeerNode(
        peerId = peerId,
        deviceName = deviceName,
        networkTier = parseCoreNetworkTier(networkTier),
        weight = weight,
        lastSeenAt = formatEpochSecsIso(parseIsoEpochSecs(lastSeenAt) ?: fallbackNowEpochSecs),
    )

internal fun FeedRow.toFfiPollableSource(): FeedPollState =
    FeedPollState(
        url = canonicalizeSyncUrl(url),
        pollInterval = pollInterval.toLong(),
        isActive = isActive,
        lastPolled = parseIsoEpochSecs(lastPolled)?.let(::formatEpochSecsIso),
        lastPolledBy = lastPolledBy,
        lastError = lastError,
        lastErrorBy = lastErrorBy,
        consecutiveFailures = consecutiveFailures.toLong(),
    )

private fun BoardEntity.toFfiPollableSource(): FeedPollState =
    FeedPollState(
        url = canonicalizeSyncUrl(sourceUrl),
        pollInterval = pollInterval.toLong(),
        isActive = isActive,
        lastPolled = parseIsoEpochSecs(lastPolledAt)?.let(::formatEpochSecsIso),
        lastPolledBy = lastPolledBy,
        lastError = lastError,
        lastErrorBy = lastErrorBy,
        consecutiveFailures = consecutiveFailures.toLong(),
    )
