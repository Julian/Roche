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

private suspend fun runExclusiveFeedLinkMutation(
    host: MainViewModel,
    block: suspend () -> Unit,
) {
    if (host.currentTransientState().isFeedLinksBusy) return
    host.updateTransient { it.copy(isMutatingFeedLinks = true) }
    try {
        block()
    } finally {
        host.updateTransient { it.copy(isMutatingFeedLinks = false) }
    }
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
            .onSuccess { view ->
                val titleA = stripInlineMathDelimiters(view.feedATitle).take(FEED_LINK_TITLE_LIMIT)
                val titleB = stripInlineMathDelimiters(view.feedBTitle).take(FEED_LINK_TITLE_LIMIT)
                host.showFeedLinksFeedback("""Linked "$titleA" and "$titleB"""")
            }
            .onFailure { error ->
                host.showFeedLinksFeedback(
                    "Could not link feeds (${formatSimulcastError(error)})",
                    isError = true,
                )
            }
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
            .onSuccess { view ->
                val msg =
                    if (view.staticVideoFeedId != null) {
                        "Marked video feed as static image"
                    } else {
                        "Restored full video preview"
                    }
                host.showFeedLinksFeedback(msg)
            }
            .onFailure { error ->
                host.showFeedLinksFeedback(
                    "Could not update feed link (${formatSimulcastError(error)})",
                    isError = true,
                )
            }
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
            .onSuccess {
                val msg =
                    if (isDismissingSuggestion) {
                        "Dismissed feed link suggestion"
                    } else {
                        "Unlinked feeds"
                    }
                host.showFeedLinksFeedback(msg)
            }
            .onFailure { error ->
                host.showFeedLinksFeedback(
                    "Could not update feed link (${formatSimulcastError(error)})",
                    isError = true,
                )
            }
    }
}

internal suspend fun performScanSimulcasts(host: MainViewModel) {
    if (host.currentTransientState().isFeedLinksBusy) return
    host.updateTransient { it.copy(isScanningSimulcasts = true) }
    try {
        runSuspendCatching { host.repository.simulcast.scanSimulcasts() }
            .onSuccess { outcome ->
                host.showFeedLinksFeedback(formatSimulcastScanMessage(outcome))
            }
            .onFailure { error ->
                host.showFeedLinksFeedback(
                    "Simulcast scan failed (${formatSimulcastError(error)})",
                    isError = true,
                )
            }
    } finally {
        host.updateTransient { it.copy(isScanningSimulcasts = false) }
    }
}

internal suspend fun performScanRebroadcasts(host: MainViewModel) {
    if (host.currentTransientState().isFeedLinksBusy) return
    host.updateTransient { it.copy(isScanningRebroadcasts = true) }
    try {
        runSuspendCatching { host.repository.rebroadcast.scanRebroadcasts() }
            .onSuccess { outcome ->
                host.showFeedLinksFeedback(
                    formatRebroadcastScanMessage(outcome),
                    isError = !outcome.usedServer,
                )
            }
            .onFailure { error ->
                host.showFeedLinksFeedback(
                    "Rebroadcast scan failed (${formatSimulcastError(error)})",
                    isError = true,
                )
            }
    } finally {
        host.updateTransient { it.copy(isScanningRebroadcasts = false) }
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
