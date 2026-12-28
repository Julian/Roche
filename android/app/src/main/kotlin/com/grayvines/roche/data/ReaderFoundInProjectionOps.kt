package com.grayvines.roche.data

import com.grayvines.roche.core.FoundInSource
import com.grayvines.roche.core.ResolvedFoundInLink
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.canonicalizeUrlMatchKey
import com.grayvines.roche.core.cleanFoundInSourceName
import com.grayvines.roche.core.extractFoundInSources
import com.grayvines.roche.core.isPlaceholderEntryTitle
import com.grayvines.roche.core.isSelfFoundInReference
import com.grayvines.roche.core.mergeFoundInSourceLists
import com.grayvines.roche.core.sanitizeFoundInExternalUrl
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.collectLiveRebroadcastComponent
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.data.local.getLiveLinkedComponentSiblingIds
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ReaderRebroadcastBundle
import com.grayvines.roche.model.ReaderSimulcastBundle

internal suspend fun resolveReaderGroupFoundInLinksInDao(
    dao: RocheDao,
    targetSpec: ReaderTargetSpec,
    resolvedReaderId: String?,
    simulcastBundles: Map<String, ReaderSimulcastBundle>,
    rebroadcastBundles: Map<String, ReaderRebroadcastBundle>,
    byId: Map<String, InboxEntry>,
): Map<String, List<ResolvedFoundInLink>> {
    val seedGroupIds =
        collectReaderGroupIds(
            targetSpec = targetSpec,
            resolvedReaderId = resolvedReaderId,
            simulcastBundles = simulcastBundles,
            rebroadcastBundles = rebroadcastBundles,
        )
    if (seedGroupIds.isEmpty()) return emptyMap()
    val orderedGroupIds = expandWithLinkedSimulcastSiblingsInDao(dao, seedGroupIds)
    val extraGroupUrls = orderedGroupIds.mapNotNull { id ->
        byId[id]?.url?.takeIf { it.isNotBlank() }
    }
    val links = resolveFoundInLinksForGroupIdsInDao(dao, orderedGroupIds, extraGroupUrls)
    return orderedGroupIds.associateWith { links }
}

internal suspend fun resolveContextEntryFoundInLinksInDao(
    dao: RocheDao,
    entryId: String,
): List<ResolvedFoundInLink> {
    val trimmed = entryId.trim()
    if (trimmed.isEmpty()) return emptyList()
    val canonId = followMergedIdInDao(dao, trimmed) ?: trimmed
    val (rebroadcastIds, _) = dao.collectLiveRebroadcastComponent(canonId)
    val seedGroupIds = LinkedHashSet<String>()
    seedGroupIds.add(canonId)
    seedGroupIds.add(trimmed)
    seedGroupIds.addAll(rebroadcastIds)
    val orderedGroupIds = expandWithLinkedSimulcastSiblingsInDao(dao, seedGroupIds.toList())
    return resolveFoundInLinksForGroupIdsInDao(dao, orderedGroupIds)
}

private suspend fun expandWithLinkedSimulcastSiblingsInDao(
    dao: RocheDao,
    seedIds: List<String>,
): List<String> {
    val expanded = LinkedHashSet<String>(seedIds)
    for (id in seedIds) {
        expanded.addAll(dao.getLiveLinkedComponentSiblingIds(id))
    }
    return expanded.toList()
}

private fun collectReaderGroupIds(
    targetSpec: ReaderTargetSpec,
    resolvedReaderId: String?,
    simulcastBundles: Map<String, ReaderSimulcastBundle>,
    rebroadcastBundles: Map<String, ReaderRebroadcastBundle>,
): List<String> {
    val seedKeys =
        listOfNotNull(resolvedReaderId, targetSpec.readerEntryId, targetSpec.readerRequestedEntryId)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    if (seedKeys.isEmpty()) return emptyList()
    val groupIds = LinkedHashSet<String>(seedKeys)
    for (key in seedKeys) {
        rebroadcastBundles[key]?.let { bundle ->
            groupIds.add(bundle.resolvedEntryId)
            groupIds.add(bundle.requestedEntryId)
            bundle.editions.forEach { groupIds.add(it.entryId) }
        }
        simulcastBundles[key]?.let { bundle ->
            bundle.linkedSources.forEach { groupIds.add(it.entryId) }
            bundle.audioEntry?.let { groupIds.add(it.id) }
            bundle.videoEntry?.let { groupIds.add(it.id) }
            bundle.richerProseEntryId?.let { groupIds.add(it) }
        }
    }
    return groupIds.toList()
}

internal suspend fun resolveFoundInLinksForGroupIdsInDao(
    dao: RocheDao,
    orderedGroupIds: List<String>,
    extraGroupUrls: List<String> = emptyList(),
): List<ResolvedFoundInLink> {
    if (orderedGroupIds.isEmpty()) return emptyList()
    val entitiesById = dao.getEntriesByIds(orderedGroupIds).associateBy { it.id }
    val allRawSources = ArrayList<FoundInSource>()
    for (id in orderedGroupIds) {
        entitiesById[id]?.let { entity ->
            allRawSources.addAll(extractFoundInSources(entity.metadataJson))
        }
    }
    val merged =
        if (allRawSources.isEmpty()) emptyList() else mergeFoundInSourceLists(allRawSources)
    val groupIds = orderedGroupIds.toHashSet()
    val groupUrls =
        (entitiesById.values.mapNotNull { it.url?.takeIf { u -> u.isNotBlank() } } + extraGroupUrls)
            .distinct()
    val filtered = merged.filterNot { src -> isGroupSelfReference(src, groupIds, groupUrls) }
    return if (filtered.isEmpty()) {
        emptyList()
    } else {
        projectAndDeduplicateFoundInLinksInDao(dao, filtered, groupIds)
    }
}

private fun isGroupSelfReference(
    source: FoundInSource,
    groupIds: Set<String>,
    groupUrls: List<String>,
): Boolean {
    if (groupIds.any { gid -> isSelfFoundInReference(source, gid, null) }) return true
    if (!source.entryId.isNullOrBlank()) return false
    return groupUrls.any { gurl -> isSelfFoundInReference(source, null, gurl) }
}

private suspend fun projectAndDeduplicateFoundInLinksInDao(
    dao: RocheDao,
    sources: List<FoundInSource>,
    groupIds: Set<String>,
): List<ResolvedFoundInLink> {
    val resolvedPairs = sources.map { source ->
        source to resolveFoundInTargetEntryIdInDao(dao, source)
    }
    val targetIds =
        resolvedPairs.mapNotNull { (_, tid) -> tid?.takeUnless { it in groupIds } }.distinct()
    val targetsById =
        if (targetIds.isEmpty()) {
            emptyMap()
        } else {
            dao.getEntriesByIds(targetIds).associateBy { it.id }
        }
    val realFeedTitleByTargetId = loadRealFeedTitlesByEntryIdInDao(dao, targetIds)

    val links = ArrayList<ResolvedFoundInLink>(sources.size)
    val indexByKey = HashMap<String, Int>(sources.size)
    for ((source, resolvedTargetId) in resolvedPairs) {
        if (resolvedTargetId == null || resolvedTargetId !in groupIds) {
            val target = resolvedTargetId?.let { targetsById[it] }
            val projected =
                projectResolvedFoundInLink(
                    source = source,
                    target = target,
                    targetFeedTitle = resolvedTargetId?.let { realFeedTitleByTargetId[it] },
                )
            if (projected != null) {
                pushDedupedFoundInLink(links, indexByKey, projected)
            }
        }
    }
    return links
}

private suspend fun loadRealFeedTitlesByEntryIdInDao(
    dao: RocheDao,
    entryIds: List<String>,
): Map<String, String> {
    if (entryIds.isEmpty()) return emptyMap()
    val rows = dao.getPrimaryFeedTitlesForEntries(entryIds)
    val result = HashMap<String, String>(entryIds.size)
    for (row in rows) {
        if (row.entryId in result) continue
        val clean = cleanFoundInSourceName(row.feedTitle, row.feedUrl)
        if (clean != null) {
            result[row.entryId] = clean
        }
    }
    return result
}

private fun projectResolvedFoundInLink(
    source: FoundInSource,
    target: EntryEntity?,
    targetFeedTitle: String?,
): ResolvedFoundInLink? {
    val snapTitle = stripInlineMathDelimiters(source.title).trim()
    val title = resolveProjectedFoundInTitle(snapTitle, source.url, target)
    if (title.isEmpty()) return null
    val url = sanitizeFoundInExternalUrl(source.url) ?: sanitizeFoundInExternalUrl(target?.url)
    val sourceName = cleanFoundInSourceName(source.sourceName) ?: targetFeedTitle
    val cleanSavedAt = source.savedAt?.trim()?.takeIf { it.isNotEmpty() }
    return ResolvedFoundInLink(
        source =
            FoundInSource(
                entryId = source.entryId?.trim()?.takeIf { it.isNotEmpty() },
                title = title,
                url = url,
                sourceName = sourceName,
                savedAt = cleanSavedAt,
            ),
        targetEntryId = target?.id,
    )
}

private fun resolveProjectedFoundInTitle(
    snapTitle: String,
    sourceUrl: String?,
    target: EntryEntity?,
): String {
    if (target == null) return snapTitle
    val liveClean = stripInlineMathDelimiters(target.title).trim()
    if (liveClean.isEmpty()) return snapTitle
    val liveIsPlaceholder = isPlaceholderEntryTitle(liveClean, target.url)
    val snapIsReal = snapTitle.isNotEmpty() && !isPlaceholderEntryTitle(snapTitle, sourceUrl)
    return if (liveIsPlaceholder && snapIsReal) snapTitle else liveClean
}

private fun pushDedupedFoundInLink(
    links: MutableList<ResolvedFoundInLink>,
    indexByKey: MutableMap<String, Int>,
    candidate: ResolvedFoundInLink,
) {
    val dedupKey = foundInDedupKey(candidate)
    if (dedupKey != null) {
        val existingIdx = indexByKey[dedupKey]
        if (existingIdx != null) {
            links[existingIdx] = mergeDedupedFoundInLink(links[existingIdx], candidate)
            return
        }
        indexByKey[dedupKey] = links.size
    }
    links.add(candidate)
}

private fun foundInDedupKey(link: ResolvedFoundInLink): String? =
    link.targetEntryId?.let { "id:$it" }
        ?: link.source.url
            ?.let { url ->
                canonicalizeUrlMatchKey(url) ?: canonicalizeSyncUrl(url).takeIf { it.isNotEmpty() }
            }
            ?.let { "url:$it" }

private fun mergeDedupedFoundInLink(
    existing: ResolvedFoundInLink,
    incoming: ResolvedFoundInLink,
): ResolvedFoundInLink {
    val mergedSource =
        existing.source.copy(
            url = existing.source.url ?: incoming.source.url,
            sourceName = existing.source.sourceName ?: incoming.source.sourceName,
            savedAt = existing.source.savedAt ?: incoming.source.savedAt,
        )
    return existing.copy(source = mergedSource)
}
