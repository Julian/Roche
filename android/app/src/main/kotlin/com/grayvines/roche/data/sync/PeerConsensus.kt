package com.grayvines.roche.data.sync

import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.parseIsoEpochSecs
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PeerNodeDto
import java.time.Instant
import uniffi.roche_core_ffi.FfiPeerNode
import uniffi.roche_core_ffi.FfiPollableSource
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
        activePeers = activePeers.map(PeerNodeDto::toFfiPeerNode),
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
        activePeers = activePeers.map(PeerNodeDto::toFfiPeerNode),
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
    private var cachedFfiPeers: List<FfiPeerNode> =
        initialActivePeers.map(PeerNodeDto::toFfiPeerNode)
    private val ffiSourcesByKey = HashMap<PollSourceCacheKey, FfiPollableSource>()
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
        buildSource: () -> FfiPollableSource,
    ): Boolean =
        synchronized(lock) {
            val peersChanged = activePeers !== cachedPeersRef && activePeers != cachedPeersRef
            if (peersChanged || nowEpochSecs != cachedNowEpochSecs) {
                if (peersChanged) {
                    cachedPeersRef = activePeers
                    cachedFfiPeers = activePeers.map(PeerNodeDto::toFfiPeerNode)
                }
                cachedNowEpochSecs = nowEpochSecs
                decisionByKey.clear()
            }
            decisionByKey.getOrPut(key) {
                val ffiSource = ffiSourcesByKey.getOrPut(key, buildSource)
                evaluations += 1
                hrwShouldPeerPoll(
                    localPeerId = localPeerId,
                    activePeers = cachedFfiPeers,
                    source = ffiSource,
                    nowEpochSecs = nowEpochSecs,
                    forceLocalForNonPublic = true,
                )
            }
        }
}

private fun PeerNodeDto.toFfiPeerNode(): FfiPeerNode =
    FfiPeerNode(
        peerId = peerId,
        deviceName = deviceName,
        networkTier = networkTier,
        weight = weight,
        lastSeenEpochSecs = parseIsoEpochSecs(lastSeenAt),
    )

internal fun FeedRow.toFfiPollableSource(): FfiPollableSource =
    FfiPollableSource(
        url = canonicalizeSyncUrl(url),
        pollIntervalMins = pollInterval,
        isActive = isActive,
        lastPolledEpochSecs = parseIsoEpochSecs(lastPolled),
        lastPolledBy = lastPolledBy,
        lastError = lastError,
        lastErrorBy = lastErrorBy,
        consecutiveFailures = consecutiveFailures,
    )

private fun BoardEntity.toFfiPollableSource(): FfiPollableSource =
    FfiPollableSource(
        url = canonicalizeSyncUrl(sourceUrl),
        pollIntervalMins = pollInterval,
        isActive = isActive,
        lastPolledEpochSecs = parseIsoEpochSecs(lastPolledAt),
        lastPolledBy = lastPolledBy,
        lastError = lastError,
        lastErrorBy = lastErrorBy,
        consecutiveFailures = consecutiveFailures,
    )
