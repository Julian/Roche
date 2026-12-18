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
