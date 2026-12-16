package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.data.local.FeedRow
import uniffi.roche_core_ffi.FfiOpmlExportEntry
import uniffi.roche_core_ffi.opmlExportXml

private const val LOCAL_OPML_HEAD_TITLE = "Roche Feeds Export"

internal fun buildLocalOpmlXml(feeds: List<FeedRow>): String =
    opmlExportXml(
        entries =
            feeds.map { feed ->
                FfiOpmlExportEntry(
                    feedType = feed.feedType,
                    xmlUrl = feed.url,
                    title = feed.title,
                    htmlUrl = feed.siteUrl?.trim()?.takeIf(::isSyncablePublicUrl),
                    showInInbox = feed.showInInbox,
                )
            },
        headTitle = LOCAL_OPML_HEAD_TITLE,
    )
