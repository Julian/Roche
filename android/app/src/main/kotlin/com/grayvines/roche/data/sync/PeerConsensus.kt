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
import uniffi.roche_core_ffi.hrwEffectivePeerWeight
import uniffi.roche_core_ffi.hrwFeedPhaseOffsetSecs
import uniffi.roche_core_ffi.hrwIsFeedDueOrRescue
import uniffi.roche_core_ffi.hrwNextPhaseSlotAtOrAfter
import uniffi.roche_core_ffi.hrwNextScheduledPollEpochSecs
import uniffi.roche_core_ffi.hrwRendezvousUniformUnit
import uniffi.roche_core_ffi.hrwSelectFeedPoller
import uniffi.roche_core_ffi.hrwShouldPeerPoll
import uniffi.roche_core_ffi.hrwTargetPollIntervalSecs
import uniffi.roche_core_ffi.hrwUpdateThroughputEwma

internal const val SERVER_PEER_ID = "server"
internal const val DEFAULT_POLL_INTERVAL_MINUTES = 30
internal const val DEFAULT_ONLINE_PEER_WEIGHT = 1.0
internal const val MIN_PEER_WEIGHT = 0.2
internal const val MAX_PEER_WEIGHT = 10.0

fun interface NetworkTierProvider {
    fun currentNetworkTier(): NetworkTier

    fun isVpnTransportActive(): Boolean = false

    fun activeTailnetDomains(): List<String> = emptyList()
}

internal fun rendezvousUniformUnit(peerId: String, feedUrl: String, epoch: Long): Double =
    hrwRendezvousUniformUnit(peerId, feedUrl, epoch)

internal fun feedPhaseOffsetSecs(feedUrl: String, pollIntervalMinutes: Int): Long =
    hrwFeedPhaseOffsetSecs(feedUrl, pollIntervalMinutes)

internal fun nextPhaseSlotAtOrAfter(
    earliestEpochSeconds: Long,
    phaseOffsetSecs: Long,
    intervalSecs: Long,
): Long = hrwNextPhaseSlotAtOrAfter(earliestEpochSeconds, phaseOffsetSecs, intervalSecs)

internal fun targetPollIntervalSecs(pollIntervalMinutes: Int, consecutiveFailures: Int): Long =
    hrwTargetPollIntervalSecs(pollIntervalMinutes, consecutiveFailures)

internal fun nextScheduledPollEpochSecs(
    feedUrl: String,
    pollIntervalMinutes: Int,
    lastPolledEpochSeconds: Long,
    consecutiveFailures: Int,
): Long =
    hrwNextScheduledPollEpochSecs(
        feedUrl = feedUrl,
        pollIntervalMins = pollIntervalMinutes,
        lastPolledEpochSecs = lastPolledEpochSeconds,
        consecutiveFailures = consecutiveFailures,
    )

internal fun computeThroughputWeight(
    feedsCompleted: Int,
    itemsProcessed: Int,
    elapsedSeconds: Double,
): Double = hrwComputeThroughputWeight(feedsCompleted, itemsProcessed, elapsedSeconds)

internal fun updateThroughputEwma(currentWeight: Double, sampleWeight: Double): Double =
    hrwUpdateThroughputEwma(currentWeight, sampleWeight)

internal fun effectivePeerWeight(
    peer: PeerNodeDto,
    lastPolledBy: String?,
    lastError: String?,
    lastErrorBy: String?,
): Double = hrwEffectivePeerWeight(peer.toFfiPeerNode(), lastPolledBy, lastError, lastErrorBy)

internal fun selectFeedPoller(
    activePeers: List<PeerNodeDto>,
    feedUrl: String,
    pollIntervalMinutes: Int,
    nowEpochSeconds: Long,
    lastPolledBy: String?,
    lastError: String?,
    lastErrorBy: String?,
    localBoostPeerId: String? = null,
    localBoostFactor: Double = 1.0,
): String? =
    hrwSelectFeedPoller(
        activePeers = activePeers.map(PeerNodeDto::toFfiPeerNode),
        feedUrl = feedUrl,
        pollIntervalMins = pollIntervalMinutes,
        nowEpochSecs = nowEpochSeconds,
        lastPolledBy = lastPolledBy,
        lastError = lastError,
        lastErrorBy = lastErrorBy,
        localBoostPeerId = localBoostPeerId,
        localBoostFactor = localBoostFactor,
    )

internal fun isFeedDueOrRescueForPeer(
    localPeerId: String,
    feed: FeedRow,
    nowInstant: Instant,
): Boolean = hrwIsFeedDueOrRescue(localPeerId, feed.toFfiPollableSource(), nowInstant.epochSecond)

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

private fun FeedRow.toFfiPollableSource(): FfiPollableSource =
    FfiPollableSource(
        url = url,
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
