package com.grayvines.roche.ui.reader

import com.grayvines.roche.core.FoundInSource
import com.grayvines.roche.core.buildFoundInSource
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.canonicalizeUrlMatchKey
import com.grayvines.roche.core.cleanFoundInSourceName
import com.grayvines.roche.core.containsFoundInSource
import com.grayvines.roche.core.extractCleanDomain
import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.isLikelyFeedUrl
import com.grayvines.roche.core.isLocalDocumentUrl
import com.grayvines.roche.core.isSelfFoundInReference
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.isYoutubeChannelOrFeed
import com.grayvines.roche.core.sanitizePublicHttpUrl
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.UrlLibraryMatch
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ReaderRebroadcastBundle
import com.grayvines.roche.model.ReaderSimulcastBundle
import com.grayvines.roche.model.inferContentType
import com.grayvines.roche.playback.smarttube.shouldCastVideoToSmartTube
import java.net.URI
import java.util.Locale

private const val DEFAULT_ORIGIN_NOUN = "article"
private const val LABEL_ADD_TO_QUEUE = "Add to Queue"

data class TappedReaderLink(
    val url: String,
    val anchorText: String? = null,
)

data class ReaderLinkOrigin(
    val entryId: String?,
    val title: String,
    val url: String?,
    val sourceName: String?,
    val selfEntryIds: Set<String> = emptySet(),
    val selfUrls: Set<String> = emptySet(),
    val originNoun: String = DEFAULT_ORIGIN_NOUN,
) {
    fun toFoundInSource(): FoundInSource? =
        buildFoundInSource(
            entryId = entryId,
            title = title,
            url = url,
            sourceName = sourceName,
        )

    fun allNonLocalSelfUrls(): List<String> = buildList {
        url?.trim()?.takeIf { it.isNotEmpty() && !isLocalDocumentUrl(it) }?.let(::add)
        for (raw in selfUrls) {
            raw.trim().takeIf { it.isNotEmpty() && !isLocalDocumentUrl(it) }?.let(::add)
        }
    }
}

internal fun buildReaderLinkOrigin(
    entry: InboxEntry,
    simulcastBundle: ReaderSimulcastBundle? = null,
    rebroadcastBundle: ReaderRebroadcastBundle? = null,
): ReaderLinkOrigin {
    val cleanUrl = entry.url.trim().takeIf { it.isNotEmpty() && !isLocalDocumentUrl(it) }
    val selfIds = LinkedHashSet<String>()
    val selfUrlSet = LinkedHashSet<String>()
    fun addId(raw: String?) {
        raw?.trim()?.takeIf { it.isNotEmpty() }?.let(selfIds::add)
    }
    fun addUrl(raw: String?) {
        raw?.trim()?.takeIf { it.isNotEmpty() && !isLocalDocumentUrl(it) }?.let(selfUrlSet::add)
    }
    addId(entry.id)
    addUrl(cleanUrl)
    collectSimulcastSelfRefs(simulcastBundle, ::addId, ::addUrl)
    collectRebroadcastSelfRefs(rebroadcastBundle, ::addId, ::addUrl)
    return ReaderLinkOrigin(
        entryId = entry.id,
        title = entry.title,
        url = cleanUrl,
        sourceName = cleanFoundInSourceName(entry.feedTitle),
        selfEntryIds = selfIds,
        selfUrls = selfUrlSet,
        originNoun = resolveReaderOriginNoun(entry),
    )
}

private fun collectSimulcastSelfRefs(
    simulcastBundle: ReaderSimulcastBundle?,
    addId: (String?) -> Unit,
    addUrl: (String?) -> Unit,
) {
    val sim = simulcastBundle ?: return
    addId(sim.entryId)
    sim.linkedSources.forEach { src ->
        addId(src.entryId)
        addUrl(src.url)
    }
    addId(sim.audioEntry?.id)
    addUrl(sim.audioEntry?.url)
    addId(sim.videoEntry?.id)
    addUrl(sim.videoEntry?.url)
    addId(sim.richerProseEntryId)
    addUrl(sim.richerProseBaseUrl)
}

private fun collectRebroadcastSelfRefs(
    rebroadcastBundle: ReaderRebroadcastBundle?,
    addId: (String?) -> Unit,
    addUrl: (String?) -> Unit,
) {
    val reb = rebroadcastBundle ?: return
    addId(reb.requestedEntryId)
    addId(reb.resolvedEntryId)
    reb.editions.forEach { ed -> addId(ed.entryId) }
    addId(reb.richerProseEntryId)
    addUrl(reb.richerProseBaseUrl)
}

private fun resolveReaderOriginNoun(entry: InboxEntry): String =
    when {
        entry.contentType == ContentType.EPUB || entry.entryKind == EntryKind.BOOK -> "book"
        entry.isVideo -> "video"
        entry.isPodcastEpisode || entry.isPlayableAudio -> "episode"
        entry.entryKind == EntryKind.PAPER -> "paper"
        else -> DEFAULT_ORIGIN_NOUN
    }

enum class ReaderLinkTargetState {
    LOADING,
    NON_QUEUEABLE,
    SELF_LINK,
    NOT_IN_LIBRARY,
    ALREADY_IN_QUEUE,
    IN_INBOX,
    DISMISSED,
    FINISHED,
    IN_LIBRARY_OTHER,
}

enum class ReaderLinkStatusTone {
    ACCENT_BLUE,
    ACCENT_VERDIGRIS,
    MUTED,
}

data class ReaderLinkStatusBadge(
    val label: String,
    val tone: ReaderLinkStatusTone,
)

enum class ReaderLinkActionId {
    ADD_TO_QUEUE,
    ADD_EXISTING_TO_QUEUE,
    READD_TO_QUEUE,
    OPEN_IN_READER,
    VIEW_DETAILS,
    NOTE_FOUND_IN,
    REMOVE_FROM_QUEUE,
    CAST_TO_TV,
    QUEUE_ON_TV,
    OPEN_IN_BROWSER,
    OPEN_EXTERNALLY,
    COPY_LINK,
    SHARE_LINK,
    SUBSCRIBE_FEED,
}

enum class ReaderLinkActionEmphasis {
    PRIMARY,
    NORMAL,
    DESTRUCTIVE,
}

data class ReaderLinkActionItem(
    val id: ReaderLinkActionId,
    val label: String,
    val emphasis: ReaderLinkActionEmphasis = ReaderLinkActionEmphasis.NORMAL,
    val testTag: String,
)

data class ReaderLinkActionSheetPresentation(
    val url: String,
    val targetState: ReaderLinkTargetState,
    val displayAnchorText: String?,
    val domainLabel: String,
    val displayUrlPreview: String,
    val statusBadge: ReaderLinkStatusBadge?,
    val libraryTitle: String?,
    val libraryFeedTitle: String?,
    val isVideoUrl: Boolean,
    val match: UrlLibraryMatch?,
    val originSource: FoundInSource?,
    val primaryActions: List<ReaderLinkActionItem>,
    val secondaryActions: List<ReaderLinkActionItem>,
)

internal fun isQueueableReaderLinkUrl(rawUrl: String): Boolean {
    val clean = sanitizePublicHttpUrl(rawUrl) ?: return false
    return isSyncablePublicUrl(clean)
}

internal fun isBareHomepageUrl(rawUrl: String): Boolean {
    val parsed = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return false
    val host = parsed.host?.trim().orEmpty()
    if (host.isEmpty()) return false
    val path = parsed.rawPath.orEmpty()
    val query = parsed.rawQuery
    return (path.isEmpty() || path == "/") && query.isNullOrEmpty()
}

internal fun isSubscribableFeedOrHomepageUrl(rawUrl: String): Boolean {
    if (!isQueueableReaderLinkUrl(rawUrl)) return false
    if (extractYoutubeVideoId(rawUrl) != null) return false
    return isLikelyFeedUrl(rawUrl) || isYoutubeChannelOrFeed(rawUrl) || isBareHomepageUrl(rawUrl)
}

internal fun formatDisplayAnchorText(anchorText: String?, url: String): String? {
    val cleanAnchor =
        anchorText?.replace(WHITESPACE_REGEX, " ")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
    val normAnchor = normalizeForAnchorComparison(cleanAnchor)
    val normUrl = normalizeForAnchorComparison(url)
    return if (normAnchor.isEmpty() || normAnchor == normUrl) null else cleanAnchor
}

private fun normalizeForAnchorComparison(raw: String): String =
    raw.trim()
        .lowercase(Locale.ROOT)
        .removePrefix(PREFIX_HTTPS)
        .removePrefix(PREFIX_HTTP)
        .removePrefix(PREFIX_MAILTO)
        .removePrefix("www.")
        .trimEnd('/')

internal fun resolveReaderLinkActionSheetPresentation(
    tappedLink: TappedReaderLink,
    origin: ReaderLinkOrigin?,
    lookupResult: UrlLibraryMatch?,
    isSmartTubeConnected: Boolean,
    isLoading: Boolean = false,
): ReaderLinkActionSheetPresentation {
    val url = tappedLink.url.trim()
    val originSource = origin?.toFoundInSource()
    val isQueueable = isQueueableReaderLinkUrl(url)
    val isSelf = isSelfReaderLink(url, origin, originSource, lookupResult)
    val targetState = resolveTargetState(isQueueable, isSelf, isLoading, lookupResult)
    val isVideoUrl = isVideoLinkUrl(url, lookupResult)
    val canCastSmartTube =
        isQueueable &&
            !isSelf &&
            shouldCastVideoToSmartTube(
                isSmartTubeConnected = isSmartTubeConnected,
                url = url,
                entryKind = lookupResult?.entryKind,
            )
    val alreadyHasSource =
        lookupResult != null &&
            originSource != null &&
            lookupResult.foundIn.containsFoundInSource(originSource)
    val originNoun = origin?.originNoun ?: DEFAULT_ORIGIN_NOUN
    val (primary, secondary) =
        buildActionGroups(
            targetState = targetState,
            url = url,
            canCastSmartTube = canCastSmartTube,
            lookupResult = lookupResult,
            canNoteFoundIn = !alreadyHasSource && originSource != null,
            originNoun = originNoun,
        )
    val effectiveMatch = lookupResult.takeUnless {
        targetState == ReaderLinkTargetState.LOADING ||
            targetState == ReaderLinkTargetState.NON_QUEUEABLE ||
            targetState == ReaderLinkTargetState.SELF_LINK
    }
    return ReaderLinkActionSheetPresentation(
        url = url,
        targetState = targetState,
        displayAnchorText = formatDisplayAnchorText(tappedLink.anchorText, url),
        domainLabel = resolveDomainOrSchemeLabel(url),
        displayUrlPreview = formatUrlPreview(url),
        statusBadge = resolveStatusBadge(targetState, originNoun),
        libraryTitle =
            effectiveMatch?.title?.let(::stripInlineMathDelimiters)?.trim()?.takeIf {
                it.isNotEmpty()
            },
        libraryFeedTitle = cleanFoundInSourceName(effectiveMatch?.feedTitle),
        isVideoUrl = isVideoUrl,
        match = effectiveMatch,
        originSource = originSource,
        primaryActions = primary,
        secondaryActions = secondary,
    )
}

private fun isSelfReaderLink(
    url: String,
    origin: ReaderLinkOrigin?,
    originSource: FoundInSource?,
    lookupResult: UrlLibraryMatch?,
): Boolean {
    if (origin == null) return false
    val originId = origin.entryId?.trim()?.takeIf { it.isNotEmpty() }
    val matchedId = lookupResult?.entryId?.trim()?.takeIf { it.isNotEmpty() }
    val matchesEntryId =
        matchedId != null &&
            (matchedId == originId || origin.selfEntryIds.any { it.trim() == matchedId })
    val matchesSelfRef =
        originSource != null && isSelfFoundInReference(originSource, matchedId, url)
    val matchesSelfUrl =
        origin.allNonLocalSelfUrls().any { selfUrl -> urlsShareSameIdentity(selfUrl, url) }
    return matchesEntryId || matchesSelfRef || matchesSelfUrl
}

private fun urlsShareSameIdentity(firstUrl: String, secondUrl: String): Boolean {
    val firstKey = canonicalizeUrlMatchKey(firstUrl)
    val secondKey = canonicalizeUrlMatchKey(secondUrl)
    if (firstKey != null && firstKey == secondKey) return true
    val firstCanon = canonicalizeSyncUrl(firstUrl)
    val secondCanon = canonicalizeSyncUrl(secondUrl)
    return firstCanon.isNotEmpty() && firstCanon == secondCanon
}

private fun resolveTargetState(
    isQueueable: Boolean,
    isSelf: Boolean,
    isLoading: Boolean,
    match: UrlLibraryMatch?,
): ReaderLinkTargetState =
    when {
        !isQueueable -> ReaderLinkTargetState.NON_QUEUEABLE
        isSelf -> ReaderLinkTargetState.SELF_LINK
        isLoading -> ReaderLinkTargetState.LOADING
        match == null -> ReaderLinkTargetState.NOT_IN_LIBRARY
        match.inQueue -> ReaderLinkTargetState.ALREADY_IN_QUEUE
        match.isFinished -> ReaderLinkTargetState.FINISHED
        match.inInbox -> ReaderLinkTargetState.IN_INBOX
        match.isDismissed -> ReaderLinkTargetState.DISMISSED
        else -> ReaderLinkTargetState.IN_LIBRARY_OTHER
    }

private fun isVideoLinkUrl(url: String, match: UrlLibraryMatch?): Boolean =
    match?.entryKind == EntryKind.VIDEO ||
        match?.contentType == ContentType.VIDEO ||
        extractYoutubeVideoId(url) != null ||
        inferContentType(url) == ContentType.VIDEO

private fun resolveDomainOrSchemeLabel(url: String): String {
    if (url.startsWith(PREFIX_MAILTO, ignoreCase = true)) return "Email"
    val cleanDomain = extractCleanDomain(url)
    if (cleanDomain.isNotBlank()) return cleanDomain
    val scheme = url.substringBefore(':', "").trim()
    return if (scheme.isNotEmpty()) scheme.lowercase(Locale.ROOT) else url
}

private fun formatUrlPreview(url: String): String =
    url.removePrefix(PREFIX_HTTPS).removePrefix(PREFIX_HTTP).removePrefix(PREFIX_MAILTO)

private fun resolveStatusBadge(
    state: ReaderLinkTargetState,
    originNoun: String = DEFAULT_ORIGIN_NOUN,
): ReaderLinkStatusBadge? =
    when (state) {
        ReaderLinkTargetState.LOADING ->
            ReaderLinkStatusBadge("Checking library…", ReaderLinkStatusTone.MUTED)
        ReaderLinkTargetState.ALREADY_IN_QUEUE ->
            ReaderLinkStatusBadge("In Queue", ReaderLinkStatusTone.ACCENT_BLUE)
        ReaderLinkTargetState.FINISHED ->
            ReaderLinkStatusBadge("✓ Finished", ReaderLinkStatusTone.ACCENT_VERDIGRIS)
        ReaderLinkTargetState.IN_INBOX ->
            ReaderLinkStatusBadge("In Inbox", ReaderLinkStatusTone.ACCENT_BLUE)
        ReaderLinkTargetState.DISMISSED ->
            ReaderLinkStatusBadge("Dismissed", ReaderLinkStatusTone.MUTED)
        ReaderLinkTargetState.IN_LIBRARY_OTHER ->
            ReaderLinkStatusBadge("In Library", ReaderLinkStatusTone.MUTED)
        ReaderLinkTargetState.SELF_LINK ->
            ReaderLinkStatusBadge("Current $originNoun", ReaderLinkStatusTone.MUTED)
        ReaderLinkTargetState.NOT_IN_LIBRARY,
        ReaderLinkTargetState.NON_QUEUEABLE -> null
    }

private fun buildActionGroups(
    targetState: ReaderLinkTargetState,
    url: String,
    canCastSmartTube: Boolean,
    lookupResult: UrlLibraryMatch?,
    canNoteFoundIn: Boolean,
    originNoun: String = DEFAULT_ORIGIN_NOUN,
): Pair<List<ReaderLinkActionItem>, List<ReaderLinkActionItem>> =
    when (targetState) {
        ReaderLinkTargetState.LOADING -> buildLoadingActions(url)
        ReaderLinkTargetState.NON_QUEUEABLE ->
            listOf(
                actionItem(
                    ReaderLinkActionId.OPEN_EXTERNALLY,
                    "Open Externally ↗",
                    ReaderLinkActionEmphasis.PRIMARY,
                ),
                actionItem(ReaderLinkActionId.COPY_LINK, LABEL_COPY_LINK),
            ) to emptyList()
        ReaderLinkTargetState.SELF_LINK ->
            listOf(
                actionItem(
                    ReaderLinkActionId.OPEN_IN_BROWSER,
                    LABEL_OPEN_IN_BROWSER,
                    ReaderLinkActionEmphasis.PRIMARY,
                ),
                actionItem(ReaderLinkActionId.COPY_LINK, LABEL_COPY_LINK),
                actionItem(ReaderLinkActionId.SHARE_LINK, LABEL_SHARE),
            ) to emptyList()
        ReaderLinkTargetState.NOT_IN_LIBRARY -> buildNotInLibraryActions(url, canCastSmartTube)
        ReaderLinkTargetState.ALREADY_IN_QUEUE ->
            buildAlreadyInQueueActions(lookupResult, canNoteFoundIn, canCastSmartTube, originNoun)
        ReaderLinkTargetState.IN_INBOX,
        ReaderLinkTargetState.DISMISSED,
        ReaderLinkTargetState.IN_LIBRARY_OTHER ->
            buildExistingUnqueuedActions(lookupResult, canCastSmartTube)
        ReaderLinkTargetState.FINISHED -> buildFinishedActions(lookupResult, canCastSmartTube)
    }

private fun buildLoadingActions(
    url: String
): Pair<List<ReaderLinkActionItem>, List<ReaderLinkActionItem>> {
    val secondary = buildList {
        addStandardSecondaryActions()
        if (isSubscribableFeedOrHomepageUrl(url)) {
            add(actionItem(ReaderLinkActionId.SUBSCRIBE_FEED, "Subscribe as Feed…"))
        }
    }
    return emptyList<ReaderLinkActionItem>() to secondary
}

private fun buildNotInLibraryActions(
    url: String,
    canCastSmartTube: Boolean,
): Pair<List<ReaderLinkActionItem>, List<ReaderLinkActionItem>> {
    val primary = buildList {
        add(
            actionItem(
                ReaderLinkActionId.ADD_TO_QUEUE,
                LABEL_ADD_TO_QUEUE,
                ReaderLinkActionEmphasis.PRIMARY,
            )
        )
        addSmartTubeActionItems(canCastSmartTube)
    }
    val secondary = buildList {
        addStandardSecondaryActions()
        if (isSubscribableFeedOrHomepageUrl(url)) {
            add(actionItem(ReaderLinkActionId.SUBSCRIBE_FEED, "Subscribe as Feed…"))
        }
    }
    return primary to secondary
}

private fun buildAlreadyInQueueActions(
    match: UrlLibraryMatch?,
    canNoteFoundIn: Boolean,
    canCastSmartTube: Boolean,
    originNoun: String,
): Pair<List<ReaderLinkActionItem>, List<ReaderLinkActionItem>> {
    val primary = buildList {
        add(openLibraryEntryAction(match, emphasis = ReaderLinkActionEmphasis.PRIMARY))
        if (canNoteFoundIn) {
            add(actionItem(ReaderLinkActionId.NOTE_FOUND_IN, "Note \"Found in this $originNoun\""))
        }
        add(actionItem(ReaderLinkActionId.REMOVE_FROM_QUEUE, "Remove from Queue"))
        addSmartTubeActionItems(canCastSmartTube)
    }
    val secondary = buildList { addStandardSecondaryActions() }
    return primary to secondary
}

private fun buildExistingUnqueuedActions(
    match: UrlLibraryMatch?,
    canCastSmartTube: Boolean,
): Pair<List<ReaderLinkActionItem>, List<ReaderLinkActionItem>> {
    val primary = buildList {
        add(
            actionItem(
                ReaderLinkActionId.ADD_EXISTING_TO_QUEUE,
                LABEL_ADD_TO_QUEUE,
                ReaderLinkActionEmphasis.PRIMARY,
            )
        )
        add(openLibraryEntryAction(match, emphasis = ReaderLinkActionEmphasis.NORMAL))
        addSmartTubeActionItems(canCastSmartTube)
    }
    val secondary = buildList { addStandardSecondaryActions() }
    return primary to secondary
}

private fun buildFinishedActions(
    match: UrlLibraryMatch?,
    canCastSmartTube: Boolean,
): Pair<List<ReaderLinkActionItem>, List<ReaderLinkActionItem>> {
    val primary = buildList {
        add(openLibraryEntryAction(match, emphasis = ReaderLinkActionEmphasis.PRIMARY))
        add(actionItem(ReaderLinkActionId.READD_TO_QUEUE, "Re-add to Queue"))
        addSmartTubeActionItems(canCastSmartTube)
    }
    val secondary = buildList { addStandardSecondaryActions() }
    return primary to secondary
}

private fun openLibraryEntryAction(
    match: UrlLibraryMatch?,
    emphasis: ReaderLinkActionEmphasis,
): ReaderLinkActionItem =
    if (match?.isReadable != false) {
        actionItem(ReaderLinkActionId.OPEN_IN_READER, "Open in Reader", emphasis)
    } else {
        actionItem(ReaderLinkActionId.VIEW_DETAILS, "View Details", emphasis)
    }

private fun MutableList<ReaderLinkActionItem>.addSmartTubeActionItems(canCastSmartTube: Boolean) {
    if (!canCastSmartTube) return
    add(actionItem(ReaderLinkActionId.CAST_TO_TV, "Cast to TV", ReaderLinkActionEmphasis.PRIMARY))
    add(actionItem(ReaderLinkActionId.QUEUE_ON_TV, "Queue on TV", ReaderLinkActionEmphasis.PRIMARY))
}

private fun MutableList<ReaderLinkActionItem>.addStandardSecondaryActions() {
    add(actionItem(ReaderLinkActionId.OPEN_IN_BROWSER, LABEL_OPEN_IN_BROWSER))
    add(actionItem(ReaderLinkActionId.COPY_LINK, LABEL_COPY_LINK))
    add(actionItem(ReaderLinkActionId.SHARE_LINK, LABEL_SHARE))
}

private fun actionItem(
    id: ReaderLinkActionId,
    label: String,
    emphasis: ReaderLinkActionEmphasis = ReaderLinkActionEmphasis.NORMAL,
): ReaderLinkActionItem =
    ReaderLinkActionItem(
        id = id,
        label = label,
        emphasis = emphasis,
        testTag = "reader_link_action_${id.name.lowercase(Locale.ROOT)}",
    )

private const val PREFIX_HTTPS = "https://"
private const val PREFIX_HTTP = "http://"
private const val PREFIX_MAILTO = "mailto:"
private const val LABEL_OPEN_IN_BROWSER = "Open in Browser ↗"
private const val LABEL_COPY_LINK = "Copy Link"
private const val LABEL_SHARE = "Share…"
private val WHITESPACE_REGEX = Regex("""\s+""")
