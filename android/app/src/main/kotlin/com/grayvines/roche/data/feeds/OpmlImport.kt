package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.TOMBSTONE_ENTITY_FEED
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.extractHostTitle
import com.grayvines.roche.core.feedNaturalKey
import com.grayvines.roche.core.isPlaceholderFeedTitle
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.isUrlPlaceholderFeedTitle
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.updateFeedActiveGraph
import com.grayvines.roche.data.local.updateFeedShowInInboxGraph
import com.grayvines.roche.data.local.updateFeedSiteUrlIfMissingInTx
import com.grayvines.roche.data.local.updateFeedTitleGraph
import com.grayvines.roche.data.local.updateFeedTypeGraph
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.model.FeedType
import java.util.UUID
import uniffi.roche_core.FeedType as CoreFeedType
import uniffi.roche_core.OpmlExportEntry
import uniffi.roche_core_ffi.FfiFeedException
import uniffi.roche_core_ffi.opmlExportXml
import uniffi.roche_core_ffi.opmlParseDocument

private const val LOCAL_OPML_HEAD_TITLE = "Roche Feeds Export"
internal const val MAX_OPML_INPUT_CHARS = 10 * 1024 * 1024

internal data class ParsedOpmlOutline(
    val feedType: FeedType,
    val xmlUrl: String,
    val title: String?,
    val htmlUrl: String? = null,
    val showInInbox: Boolean = true,
    val explicitFeedType: Boolean = false,
)

internal fun parseOpmlDocument(opmlXml: String): List<ParsedOpmlOutline> {
    require(opmlXml.length <= MAX_OPML_INPUT_CHARS) { "OPML file is too large" }
    if (opmlXml.isBlank()) return emptyList()
    val parsed =
        try {
            opmlParseDocument(opmlXml)
        } catch (err: FfiFeedException) {
            throw IllegalArgumentException(err.message ?: "Invalid OPML document", err)
        }
    return parsed.map { outline ->
        ParsedOpmlOutline(
            feedType = outline.feedType.toDomain(),
            xmlUrl = outline.xmlUrl,
            title = outline.title,
            htmlUrl = outline.htmlUrl?.trim()?.takeIf(::isSyncablePublicUrl),
            showInInbox = outline.showInInbox,
            explicitFeedType = outline.explicitFeedType,
        )
    }
}

internal suspend fun importOpmlOutlinesInDao(
    dao: RocheDao,
    outlines: List<ParsedOpmlOutline>,
    nodeId: String,
): Int {
    if (outlines.isEmpty()) return 0
    val existingFeeds = dao.getAllFeeds()
    val existingByCanonUrl = HashMap<String, FeedRow>(existingFeeds.size)
    val existingIds = HashSet<String>(existingFeeds.size)
    for (feed in existingFeeds) {
        existingIds.add(feed.id)
        val key = canonicalizeSyncUrl(feed.url)
        val previous = existingByCanonUrl[key]
        if (previous == null || !previous.isActive && feed.isActive) {
            existingByCanonUrl[key] = feed
        }
    }

    var importedCount = 0
    for (outline in outlines) {
        val imported =
            importSingleOpmlOutlineInDao(
                dao = dao,
                outline = outline,
                nodeId = nodeId,
                existingByCanonUrl = existingByCanonUrl,
                existingIds = existingIds,
            )
        if (imported) {
            importedCount += 1
        }
    }
    return importedCount
}

private suspend fun importSingleOpmlOutlineInDao(
    dao: RocheDao,
    outline: ParsedOpmlOutline,
    nodeId: String,
    existingByCanonUrl: MutableMap<String, FeedRow>,
    existingIds: MutableSet<String>,
): Boolean {
    val canonUrl = canonicalizeSyncUrl(outline.xmlUrl)
    val detId = deterministicFeedId(canonUrl)
    val cleanTitle = outline.title?.trim()?.takeIf { it.isNotEmpty() }

    dao.deleteTombstone(TOMBSTONE_ENTITY_FEED, feedNaturalKey(canonUrl))
    dao.deleteTombstone(TOMBSTONE_ENTITY_FEED, detId)

    val existing = existingByCanonUrl[canonUrl]
    return when {
        existing != null && existing.isActive -> {
            false
        }
        existing != null -> {
            existingByCanonUrl[canonUrl] =
                reactivateArchivedOpmlFeed(dao, existing, outline, cleanTitle, nodeId)
            true
        }
        else -> {
            val inserted = insertNewOpmlFeed(dao, outline, detId, nodeId, existingIds)
            existingIds.add(inserted.id)
            existingByCanonUrl[canonUrl] = inserted
            true
        }
    }
}

private suspend fun reactivateArchivedOpmlFeed(
    dao: RocheDao,
    existing: FeedRow,
    outline: ParsedOpmlOutline,
    cleanTitle: String?,
    nodeId: String,
): FeedRow {
    dao.deleteTombstone(TOMBSTONE_ENTITY_FEED, existing.id)
    dao.updateFeedActiveGraph(
        feedId = existing.id,
        isActive = true,
        markDirty = true,
        nodeId = nodeId,
    )
    val titleToFill = resolveReactivatedOpmlTitle(dao, existing, cleanTitle)
    if (titleToFill != null) {
        dao.updateFeedTitleGraph(
            feedId = existing.id,
            cleanTitle = titleToFill,
            markDirty = true,
            nodeId = nodeId,
            recordUserEdit = false,
        )
    }
    val existingType = FeedType.fromWireValue(existing.feedType)
    val targetFeedType =
        when {
            outline.feedType == FeedType.PODCAST && existingType == FeedType.RSS -> FeedType.PODCAST
            outline.explicitFeedType &&
                outline.feedType == FeedType.RSS &&
                existingType == FeedType.PODCAST -> FeedType.RSS
            else -> null
        }
    if (targetFeedType != null) {
        dao.updateFeedTypeGraph(
            feedId = existing.id,
            targetFeedType = targetFeedType.wireValue,
            markDirty = true,
            nodeId = nodeId,
            recordUserEdit = outline.explicitFeedType,
        )
    }
    val siteUrlToFill = applyReactivatedOpmlSiteAndVisibility(dao, existing, outline, nodeId)
    val nextShowInInbox = if (!outline.showInInbox) false else existing.showInInbox
    return existing.copy(
        isActive = true,
        title = titleToFill ?: existing.title,
        siteUrl = existing.siteUrl ?: siteUrlToFill,
        feedType = targetFeedType?.wireValue ?: existing.feedType,
        showInInbox = nextShowInInbox,
    )
}

private suspend fun resolveReactivatedOpmlTitle(
    dao: RocheDao,
    existing: FeedRow,
    cleanTitle: String?,
): String? {
    val existingFeedTitle = dao.getFeedSourceById(existing.id)?.feedTitle
    val hasOnlyPlaceholderTitle =
        isPlaceholderFeedTitle(existingFeedTitle, existing.url) &&
            isPlaceholderFeedTitle(existing.title, existing.url)
    return cleanTitle
        ?.takeUnless { isUrlPlaceholderFeedTitle(it, existing.url) }
        ?.takeIf { hasOnlyPlaceholderTitle }
}

private suspend fun applyReactivatedOpmlSiteAndVisibility(
    dao: RocheDao,
    existing: FeedRow,
    outline: ParsedOpmlOutline,
    nodeId: String,
): String? {
    val siteUrlToFill =
        outline.htmlUrl?.trim()?.takeIf(::isSyncablePublicUrl)?.takeIf {
            existing.siteUrl.isNullOrBlank()
        }
    if (siteUrlToFill != null) {
        dao.updateFeedSiteUrlIfMissingInTx(
            feedId = existing.id,
            siteUrl = siteUrlToFill,
            markDirty = true,
            nodeId = nodeId,
        )
    }
    if (!outline.showInInbox && existing.showInInbox) {
        dao.updateFeedShowInInboxGraph(
            feedId = existing.id,
            showInInbox = false,
            markDirty = true,
            nodeId = nodeId,
        )
    }
    return siteUrlToFill
}

private suspend fun insertNewOpmlFeed(
    dao: RocheDao,
    outline: ParsedOpmlOutline,
    detId: String,
    nodeId: String,
    existingIds: Set<String>,
): FeedRow {
    val canonicalUrl = canonicalizeSyncUrl(outline.xmlUrl)
    val cleanTitle =
        outline.title?.trim()?.takeIf {
            it.isNotEmpty() && !isUrlPlaceholderFeedTitle(it, canonicalUrl)
        }
    val feedId =
        if (detId in existingIds || dao.getFeedById(detId) != null) {
            UUID.randomUUID().toString()
        } else {
            detId
        }
    val row =
        FeedRow(
            id = feedId,
            title = cleanTitle ?: extractHostTitle(canonicalUrl),
            url = canonicalUrl,
            siteUrl = outline.htmlUrl?.trim()?.takeIf(::isSyncablePublicUrl),
            feedType = outline.feedType.wireValue,
            lastPolled = null,
            showInInbox = outline.showInInbox,
        )
    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
    dao.upsertFeed(
        feed = row,
        markDirty = true,
        hlcOverride = hlc,
        nodeId = nodeId,
    )
    return row
}

private fun CoreFeedType.toDomain(): FeedType =
    when (this) {
        CoreFeedType.PODCAST -> FeedType.PODCAST
        CoreFeedType.YOUTUBE -> FeedType.YOUTUBE
        CoreFeedType.ARXIV -> FeedType.ARXIV
        CoreFeedType.RSS -> FeedType.RSS
    }

private fun FeedType.toCore(): CoreFeedType =
    when (this) {
        FeedType.PODCAST -> CoreFeedType.PODCAST
        FeedType.YOUTUBE -> CoreFeedType.YOUTUBE
        FeedType.ARXIV -> CoreFeedType.ARXIV
        FeedType.RSS,
        FeedType.SAVED -> CoreFeedType.RSS
    }

internal fun buildLocalOpmlXml(feeds: List<FeedRow>): String =
    opmlExportXml(
        entries =
            feeds.map { feed ->
                OpmlExportEntry(
                    feedType = FeedType.fromWireValue(feed.feedType).toCore(),
                    xmlUrl = feed.url,
                    title = feed.title,
                    htmlUrl = feed.siteUrl?.trim()?.takeIf(::isSyncablePublicUrl),
                    showInInbox = feed.showInInbox,
                )
            },
        headTitle = LOCAL_OPML_HEAD_TITLE,
    )
