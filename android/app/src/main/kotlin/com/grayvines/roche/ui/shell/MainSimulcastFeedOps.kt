package com.grayvines.roche.ui.shell

import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.remote.ProblemDetailsException
import com.grayvines.roche.data.remote.formatProblemDetailsMessage
import com.grayvines.roche.model.FeedLinkOrigin
import com.grayvines.roche.model.RebroadcastScanOutcome
import com.grayvines.roche.model.SimulcastScanOutcome

internal suspend fun executeSimulcastFeedAction(
    host: MainViewModel,
    action: MainAction.SimulcastFeedAction,
) {
    when (action) {
        is MainAction.LinkFeeds ->
            performLinkFeeds(host, action.feedAId, action.feedBId, action.staticVideoFeedId)
        is MainAction.UpdateFeedLinkStaticVideo ->
            performUpdateFeedLinkStaticVideo(
                host,
                action.feedAId,
                action.feedBId,
                action.staticVideoFeedId,
            )
        is MainAction.UnlinkFeeds ->
            performUnlinkFeeds(host, action.feedAId, action.feedBId, action.isDismissingSuggestion)
        MainAction.ScanSimulcasts -> performScanSimulcasts(host)
        MainAction.ScanRebroadcasts -> performScanRebroadcasts(host)
    }
}

private data class FeedLinksOutcomeFeedback(
    val message: String,
    val isError: Boolean = false,
)

private fun tryAcquireFeedLinksBusy(
    host: MainViewModel,
    setBusy: (TransientUiState) -> TransientUiState,
): Boolean {
    var acquired = false
    host.updateTransient { current ->
        if (current.isFeedLinksBusy) {
            acquired = false
            current
        } else {
            acquired = true
            setBusy(current)
        }
    }
    return acquired
}

private suspend fun runExclusiveFeedLinksOp(
    host: MainViewModel,
    setBusy: (TransientUiState) -> TransientUiState,
    clearBusy: (TransientUiState) -> TransientUiState,
    block: suspend () -> FeedLinksOutcomeFeedback,
) {
    if (!tryAcquireFeedLinksBusy(host, setBusy)) return
    var completed = false
    try {
        val feedback = block()
        // Clear the busy flag and emit completion feedback in a single atomic state transition so
        // observers (UI and tests) never see completion feedback while `isFeedLinksBusy` is still
        // true and immediately-dispatched follow-up actions are never dropped.
        host.updateTransient { current ->
            applyFeedLinksFeedbackToTransientState(
                current = clearBusy(current),
                message = feedback.message,
                isError = feedback.isError,
            )
        }
        completed = true
    } finally {
        if (!completed) {
            host.updateTransient(clearBusy)
        }
    }
}

private suspend fun runExclusiveFeedLinkMutation(
    host: MainViewModel,
    block: suspend () -> FeedLinksOutcomeFeedback,
) {
    runExclusiveFeedLinksOp(
        host = host,
        setBusy = { it.copy(isMutatingFeedLinks = true) },
        clearBusy = { it.copy(isMutatingFeedLinks = false) },
        block = block,
    )
}

internal suspend fun performLinkFeeds(
    host: MainViewModel,
    feedAId: String,
    feedBId: String,
    staticVideoFeedId: String?,
) {
    runExclusiveFeedLinkMutation(host) {
        runSuspendCatching {
                host.repository.simulcast.linkFeeds(
                    feedAId = feedAId,
                    feedBId = feedBId,
                    origin = FeedLinkOrigin.MANUAL,
                    staticVideoFeedId = staticVideoFeedId,
                )
            }
            .fold(
                onSuccess = { view ->
                    val titleA =
                        stripInlineMathDelimiters(view.feedATitle).take(FEED_LINK_TITLE_LIMIT)
                    val titleB =
                        stripInlineMathDelimiters(view.feedBTitle).take(FEED_LINK_TITLE_LIMIT)
                    FeedLinksOutcomeFeedback("""Linked "$titleA" and "$titleB"""")
                },
                onFailure = { error ->
                    FeedLinksOutcomeFeedback(
                        message = "Could not link feeds (${formatSimulcastError(error)})",
                        isError = true,
                    )
                },
            )
    }
}

internal suspend fun performUpdateFeedLinkStaticVideo(
    host: MainViewModel,
    feedAId: String,
    feedBId: String,
    staticVideoFeedId: String?,
) {
    runExclusiveFeedLinkMutation(host) {
        runSuspendCatching {
                host.repository.simulcast.updateFeedLink(
                    feedAId = feedAId,
                    feedBId = feedBId,
                    staticVideoFeedId = staticVideoFeedId,
                )
            }
            .fold(
                onSuccess = { view ->
                    val msg =
                        if (view.staticVideoFeedId != null) {
                            "Marked video feed as static image"
                        } else {
                            "Restored full video preview"
                        }
                    FeedLinksOutcomeFeedback(msg)
                },
                onFailure = { error ->
                    FeedLinksOutcomeFeedback(
                        message = "Could not update feed link (${formatSimulcastError(error)})",
                        isError = true,
                    )
                },
            )
    }
}

internal suspend fun performUnlinkFeeds(
    host: MainViewModel,
    feedAId: String,
    feedBId: String,
    isDismissingSuggestion: Boolean,
) {
    runExclusiveFeedLinkMutation(host) {
        runSuspendCatching { host.repository.simulcast.unlinkFeeds(feedAId, feedBId) }
            .fold(
                onSuccess = {
                    val msg =
                        if (isDismissingSuggestion) {
                            "Dismissed feed link suggestion"
                        } else {
                            "Unlinked feeds"
                        }
                    FeedLinksOutcomeFeedback(msg)
                },
                onFailure = { error ->
                    FeedLinksOutcomeFeedback(
                        message = "Could not update feed link (${formatSimulcastError(error)})",
                        isError = true,
                    )
                },
            )
    }
}

internal suspend fun performScanSimulcasts(host: MainViewModel) {
    runExclusiveFeedLinksOp(
        host = host,
        setBusy = { it.copy(isScanningSimulcasts = true) },
        clearBusy = { it.copy(isScanningSimulcasts = false) },
    ) {
        runSuspendCatching { host.repository.simulcast.scanSimulcasts() }
            .fold(
                onSuccess = { outcome ->
                    FeedLinksOutcomeFeedback(formatSimulcastScanMessage(outcome))
                },
                onFailure = { error ->
                    FeedLinksOutcomeFeedback(
                        message = "Simulcast scan failed (${formatSimulcastError(error)})",
                        isError = true,
                    )
                },
            )
    }
}

internal suspend fun performScanRebroadcasts(host: MainViewModel) {
    runExclusiveFeedLinksOp(
        host = host,
        setBusy = { it.copy(isScanningRebroadcasts = true) },
        clearBusy = { it.copy(isScanningRebroadcasts = false) },
    ) {
        runSuspendCatching { host.repository.rebroadcast.scanRebroadcasts() }
            .fold(
                onSuccess = { outcome ->
                    FeedLinksOutcomeFeedback(
                        message = formatRebroadcastScanMessage(outcome),
                        isError = !outcome.usedServer,
                    )
                },
                onFailure = { error ->
                    FeedLinksOutcomeFeedback(
                        message = "Rebroadcast scan failed (${formatSimulcastError(error)})",
                        isError = true,
                    )
                },
            )
    }
}

internal fun formatRebroadcastScanMessage(outcome: RebroadcastScanOutcome): String {
    if (!outcome.usedServer) {
        return if (outcome.serverConfigured) {
            "Roche server is temporarily unreachable — try again shortly"
        } else {
            "Connect to your Roche server to scan for rebroadcasts"
        }
    }
    val parts = buildRebroadcastScanSummaryParts(outcome)
    val base =
        if (parts.isNotEmpty()) {
            parts.joinToString(" · ")
        } else {
            "Rebroadcast scan complete · everything is up to date"
        }
    return if (!outcome.syncWarning.isNullOrBlank()) {
        "$base · sync pending — refresh to pull"
    } else {
        base
    }
}

private fun buildRebroadcastScanSummaryParts(outcome: RebroadcastScanOutcome): List<String> =
    buildList {
        if (outcome.linksCreated > 0) {
            add("Linked ${pluralizeCount(outcome.linksCreated, "rebroadcast", "rebroadcasts")}")
        }
        if (outcome.linksUpdated > 0) {
            add("Updated ${pluralizeCount(outcome.linksUpdated, "link", "links")}")
        }
        if (outcome.cuesCreated > 0) {
            add(
                "Flagged ${pluralizeCount(outcome.cuesCreated, "self-declared rebroadcast", "self-declared rebroadcasts")}"
            )
        }
        if (outcome.queueSwapped > 0) {
            add("${outcome.queueSwapped} Up Next updated")
        }
        if (outcome.queuePruned > 0) {
            add("${outcome.queuePruned} Up Next pruned")
        }
    }

private fun pluralizeCount(count: Int, singular: String, plural: String): String =
    if (count == 1) "1 $singular" else "$count $plural"

internal fun formatSimulcastScanMessage(outcome: SimulcastScanOutcome): String =
    when {
        outcome.usedServer -> formatServerScanMessage(outcome)
        outcome.feedLinksCreated > 0 ->
            "Auto-linked ${pluralizePair(outcome.feedLinksCreated, "feed")} (offline)"
        outcome.suggestedCount > 0 ->
            "Offline scan · ${pluralizeSuggestion(outcome.suggestedCount)}"
        else -> "Offline scan · no new simulcast feed links found"
    }

private fun formatServerScanMessage(outcome: SimulcastScanOutcome): String {
    val parts = buildList {
        if (outcome.feedLinksCreated > 0) {
            add(pluralizePair(outcome.feedLinksCreated, "feed"))
        }
        if (outcome.entryLinksCreated > 0) {
            add(pluralizePair(outcome.entryLinksCreated, "entry"))
        }
    }
    val base =
        when {
            parts.isNotEmpty() -> "Linked ${parts.joinToString(" and ")}"
            outcome.suggestedCount > 0 ->
                "Scan complete · ${pluralizeSuggestion(outcome.suggestedCount)}"
            else -> "Simulcast scan complete · everything is up to date"
        }
    return if (!outcome.syncWarning.isNullOrBlank()) {
        "$base · sync pending — refresh to pull"
    } else {
        base
    }
}

internal fun formatSimulcastError(error: Throwable): String =
    if (error is ProblemDetailsException) {
        formatProblemDetailsMessage(error)
    } else {
        error.message?.takeIf { it.isNotBlank() } ?: "error"
    }

private fun pluralizePair(count: Int, noun: String): String =
    if (count == 1) "1 $noun pair" else "$count $noun pairs"

private fun pluralizeSuggestion(count: Int): String =
    if (count == 1) "1 suggestion ready" else "$count suggestions ready"

private const val FEED_LINK_TITLE_LIMIT = 24
