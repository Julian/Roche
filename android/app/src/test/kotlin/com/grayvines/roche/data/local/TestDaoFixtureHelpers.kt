package com.grayvines.roche.data.local

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE

internal suspend fun RocheDao.upsertFeeds(
    feeds: List<FeedRow>,
    markDirty: Boolean = false,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    if (feeds.isEmpty()) return
    executeInTransaction {
        for (feed in feeds) {
            upsertFeed(feed, markDirty = markDirty, nodeId = nodeId)
        }
    }
}

internal suspend fun RocheDao.upsertTags(
    tags: List<TagRow>,
    markDirty: Boolean = false,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    if (tags.isEmpty()) return
    executeInTransaction {
        for (tag in tags) {
            upsertTag(tag, markDirty = markDirty, nodeId = nodeId)
        }
    }
}

internal suspend fun RocheDao.insertItemTags(
    itemTags: List<ItemTagRow>,
    markDirty: Boolean = false,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    if (itemTags.isEmpty()) return
    executeInTransaction {
        for (itemTag in itemTags) {
            insertItemTag(itemTag, markDirty = markDirty, nodeId = nodeId)
        }
    }
}

internal suspend fun RebroadcastDao.upsertRebroadcastLink(link: RebroadcastLinkEntity) {
    upsertRebroadcastLinks(listOf(link))
}
