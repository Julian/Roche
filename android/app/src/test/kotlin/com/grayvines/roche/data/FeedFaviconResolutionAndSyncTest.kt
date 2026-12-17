package com.grayvines.roche.data

import com.grayvines.roche.core.coreJson
import com.grayvines.roche.data.feeds.buildLocalOpmlXml
import com.grayvines.roche.data.feeds.importOpmlOutlinesInDao
import com.grayvines.roche.data.feeds.parseOpmlDocument
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.remote.isAllowedImageContentType
import com.grayvines.roche.data.remote.looksLikeMarkupPayload
import com.grayvines.roche.data.sync.PeerSyncRequestConfig
import com.grayvines.roche.data.sync.buildTrackedPeerSyncRequest
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FeedFaviconResolutionAndSyncTest {

    @Test
    fun `FeedItem and InboxEntry faviconCandidates skip SVG, avoid proxy hosts, and upgrade HTTP`() {
        val svgProxyFeed =
            FeedItem(
                id = "feed-proxy",
                title = "Tech Blog",
                url = "https://feeds.feedburner.com/TechBlog",
                siteUrl = "http://www.techblog.example.com/posts",
                feedType = FeedType.RSS,
                unreadCount = 2,
                thumbnailUrl = "https://www.techblog.example.com/logo.svg?v=2",
            )
        assertEquals(
            listOf(
                "https://www.techblog.example.com/favicon.ico",
                "https://www.techblog.example.com/apple-touch-icon.png",
                "https://icons.duckduckgo.com/ip3/techblog.example.com.ico",
            ),
            svgProxyFeed.faviconCandidates,
        )
        assertEquals("https://www.techblog.example.com/favicon.ico", svgProxyFeed.faviconUrl)
        assertEquals(
            "https://www.techblog.example.com/apple-touch-icon.png",
            svgProxyFeed.fallbackFaviconUrl,
        )

        val rasterIcoFeed =
            svgProxyFeed.copy(thumbnailUrl = "https://cdn.example.com/icons/brand.ico")
        assertEquals("https://cdn.example.com/icons/brand.ico", rasterIcoFeed.faviconCandidates[0])
        assertEquals(
            "https://www.techblog.example.com/favicon.ico",
            rasterIcoFeed.faviconCandidates[1],
        )

        val proxyEntry =
            InboxEntry(
                id = "entry-1",
                feedId = "feed-proxy",
                feedTitle = "Tech Blog",
                title = "Deep Dive",
                url = "https://www.techblog.example.com/2026/deep-dive",
                author = null,
                summary = null,
                contentText = null,
                contentHtml = null,
                contentType = ContentType.ARTICLE,
                status = ItemStatus.UNREAD,
                isFavorite = false,
                isCachedOffline = false,
                publishedAt = "2026-06-01T10:00:00Z",
                createdAt = "2026-06-01T10:00:00Z",
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = null,
                tags = emptyList(),
                feedThumbnailUrl = "https://www.techblog.example.com/mark.svg",
                feedUrl = "https://feeds.feedburner.com/TechBlog",
                feedSiteUrl = "https://www.techblog.example.com/",
            )
        assertEquals(
            listOf(
                "https://www.techblog.example.com/favicon.ico",
                "https://www.techblog.example.com/apple-touch-icon.png",
                "https://icons.duckduckgo.com/ip3/techblog.example.com.ico",
            ),
            proxyEntry.faviconCandidates,
        )
    }

    @Test
    fun `InboxItemRow hydrates feedSiteUrl and feedThumbnailUrl from Room and maps to InboxEntry`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                dao.upsertFeed(
                    FeedRow(
                        id = "feed-blog",
                        title = "Systems Notes",
                        url = "https://feeds.feedburner.com/SystemsNotes",
                        siteUrl = "https://systems.example.com/",
                        feedType = "rss",
                        thumbnailUrl = "https://systems.example.com/favicon.ico",
                    )
                )
                dao.upsertItem(
                    InboxItemRow(
                        id = "item-1",
                        feedId = "feed-blog",
                        feedTitle = "Systems Notes",
                        title = "Lock-Free Rings",
                        url = "https://proxy.redirect.example.net/r/123",
                        author = "Jane",
                        summary = null,
                        contentText = null,
                        contentHtml = null,
                        contentType = "article",
                        status = "unread",
                        isFavorite = false,
                        isCachedOffline = false,
                        publishedAt = "2026-06-01T10:00:00Z",
                        createdAt = "2026-06-01T10:00:00Z",
                        readProgress = 0.0,
                        thumbnailMediaId = null,
                        duration = null,
                        feedUrl = "https://feeds.feedburner.com/SystemsNotes",
                    )
                )

                val row = dao.loadAllPreviewItemsForTest().single()
                assertEquals("https://systems.example.com/", row.feedSiteUrl)
                assertEquals("https://systems.example.com/favicon.ico", row.feedThumbnailUrl)

                val snap =
                    buildSnapshot(
                        items = listOf(row),
                        feeds = dao.getAllFeeds(),
                        tags = emptyList(),
                        itemTags = emptyList(),
                    )
                val entry = snap.entries.single()
                assertEquals("https://systems.example.com/", entry.feedSiteUrl)
                assertEquals("https://feeds.feedburner.com/SystemsNotes", entry.feedUrl)
                assertEquals(
                    "https://systems.example.com/favicon.ico",
                    entry.faviconCandidates.first(),
                )
            }
        }

    @Test
    fun `SyncFeedSourceDto omits null site_url and PeerSync round-trips siteUrl and ico thumbnails`() =
        runTest {
            val withoutSite =
                SyncFeedSourceDto(feedUrl = "https://blog.example.com/rss.xml", sourceType = "rss")
            val encodedNull = coreJson.encodeToString(SyncFeedSourceDto.serializer(), withoutSite)
            assertFalse("site_url" in encodedNull)

            val withSite = withoutSite.copy(siteUrl = "https://blog.example.com/")
            val encodedSite = coreJson.encodeToString(SyncFeedSourceDto.serializer(), withSite)
            val jsonObj = coreJson.parseToJsonElement(encodedSite) as JsonObject
            assertEquals(
                "https://blog.example.com/",
                jsonObj["site_url"]?.jsonPrimitive?.contentOrNull,
            )

            ManagedTestDatabase().use { peerA ->
                ManagedTestDatabase().use { peerB ->
                    val daoA = peerA.database.dao()
                    val daoB = peerB.database.dao()
                    val hlc1 = "001795000000000-0001-peerA"
                    val hlc2 = "001796000000000-0001-peerB"
                    val hlc3 = "001797000000000-0001-peerA"

                    daoA.upsertFeed(
                        FeedRow(
                            id = "feed-sync-1",
                            title = "Systems Blog",
                            url = "https://blog.example.com/feed.xml",
                            siteUrl = "https://blog.example.com/",
                            feedType = "rss",
                            thumbnailUrl = "https://blog.example.com/favicon.ico",
                        ),
                        markDirty = true,
                        hlcOverride = hlc1,
                    )
                    val out =
                        buildTrackedPeerSyncRequest(
                            dao = daoA,
                            config = PeerSyncRequestConfig(peerId = "peerA", deviceName = "Pixel"),
                        )
                    val wireEntry = out.request.entries.single { it.id == "feed-sync-1" }
                    assertEquals("https://blog.example.com/", wireEntry.feedSource?.siteUrl)
                    assertEquals("https://blog.example.com/favicon.ico", wireEntry.thumbnailUrl)

                    reconcilePeerSyncResponse(
                        dao = daoB,
                        writeLock = peerB.database.writeLock,
                        response =
                            PeerSyncResponseDto(
                                serverPeerId = "srv",
                                entries = out.request.entries,
                            ),
                    )
                    assertEquals(
                        "https://blog.example.com/",
                        daoB.getFeedSourceById("feed-sync-1")?.siteUrl,
                    )
                    assertEquals(
                        "https://blog.example.com/favicon.ico",
                        daoB.getEntryById("feed-sync-1")?.thumbnailUrl,
                    )

                    // Legacy peer with null siteUrl must preserve existing siteUrl
                    reconcilePeerSyncResponse(
                        dao = daoB,
                        writeLock = peerB.database.writeLock,
                        response =
                            PeerSyncResponseDto(
                                serverPeerId = "srv",
                                entries =
                                    listOf(
                                        SyncEntryRecordDto(
                                            id = "feed-sync-1",
                                            kind = "publication",
                                            title = "Systems Blog",
                                            thumbnailUrl = null,
                                            hlc = hlc2,
                                            feedSource =
                                                SyncFeedSourceDto(
                                                    feedUrl = "https://blog.example.com/feed.xml",
                                                    sourceType = "rss",
                                                    feedTitle = "Systems Blog",
                                                    siteUrl = null,
                                                    hlc = hlc2,
                                                ),
                                        )
                                    ),
                            ),
                    )
                    assertEquals(
                        "https://blog.example.com/",
                        daoB.getFeedSourceById("feed-sync-1")?.siteUrl,
                    )
                    assertEquals(
                        "https://blog.example.com/favicon.ico",
                        daoB.getEntryById("feed-sync-1")?.thumbnailUrl,
                    )

                    // Changing feedUrl clears stale siteUrl and stale thumbnailUrl
                    reconcilePeerSyncResponse(
                        dao = daoB,
                        writeLock = peerB.database.writeLock,
                        response =
                            PeerSyncResponseDto(
                                serverPeerId = "srv",
                                entries =
                                    listOf(
                                        SyncEntryRecordDto(
                                            id = "feed-sync-1",
                                            kind = "publication",
                                            title = "Moved Blog",
                                            thumbnailUrl = null,
                                            hlc = hlc3,
                                            feedSource =
                                                SyncFeedSourceDto(
                                                    feedUrl = "https://moved.example.org/rss.xml",
                                                    sourceType = "rss",
                                                    feedTitle = "Moved Blog",
                                                    siteUrl = null,
                                                    hlc = hlc3,
                                                ),
                                        )
                                    ),
                            ),
                    )
                    assertNull(daoB.getFeedSourceById("feed-sync-1")?.siteUrl)
                    assertNull(daoB.getEntryById("feed-sync-1")?.thumbnailUrl)
                }
            }
        }

    @Test
    fun `PeerSyncIn strips hostile private siteUrl and emoji tracking feed thumbnails`() = runTest {
        ManagedTestDatabase().use { managed ->
            val dao = managed.database.dao()
            val hlc = "001798000000000-0001-srv"
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = managed.database.writeLock,
                response =
                    PeerSyncResponseDto(
                        serverPeerId = "srv",
                        entries =
                            listOf(
                                SyncEntryRecordDto(
                                    id = "feed-hostile",
                                    kind = "publication",
                                    title = "Hostile",
                                    thumbnailUrl =
                                        "https://s.w.org/images/core/emoji/15/72x72/1f600.png",
                                    hlc = hlc,
                                    feedSource =
                                        SyncFeedSourceDto(
                                            feedUrl = "https://clean.example.com/feed.xml",
                                            sourceType = "rss",
                                            feedTitle = "Hostile",
                                            siteUrl = "http://127.0.0.1/admin",
                                            hlc = hlc,
                                        ),
                                )
                            ),
                    ),
            )
            assertNull(dao.getFeedSourceById("feed-hostile")?.siteUrl)
            assertNull(dao.getEntryById("feed-hostile")?.thumbnailUrl)
        }
    }

    @Test
    fun `OPML import and export round-trip htmlUrl into FeedSourceEntity siteUrl`() = runTest {
        val opmlXml =
            listOf(
                    """<?xml version="1.0" encoding="UTF-8"?>""",
                    """<opml version="2.0"><body>""",
                    """<outline type="rss" text="Essays" title="Essays" xmlUrl="https://feeds.feedburner.com/Essays" htmlUrl="https://essays.example.com/" />""",
                    """<outline type="rss" text="Unsafe" xmlUrl="https://safe.example.org/rss.xml" htmlUrl="http://127.0.0.1/local" />""",
                    """</body></opml>""",
                )
                .joinToString("\n")
        val outlines = parseOpmlDocument(opmlXml)
        assertEquals(2, outlines.size)
        assertEquals("https://essays.example.com/", outlines[0].htmlUrl)
        assertNull(outlines[1].htmlUrl)

        ManagedTestDatabase().use { managed ->
            val dao = managed.database.dao()
            val imported = importOpmlOutlinesInDao(dao, outlines, nodeId = "android-test")
            assertEquals(2, imported)

            val feeds = dao.getAllFeeds()
            val essays = feeds.single { it.url == "https://feeds.feedburner.com/Essays" }
            val safe = feeds.single { it.url == "https://safe.example.org/rss.xml" }
            assertEquals("https://essays.example.com/", essays.siteUrl)
            assertNull(safe.siteUrl)

            val exported = buildLocalOpmlXml(feeds)
            assertTrue(exported.contains("""htmlUrl="https://essays.example.com/""""))
            val reparsed = parseOpmlDocument(exported)
            assertEquals(
                "https://essays.example.com/",
                reparsed.single { it.xmlUrl == essays.url }.htmlUrl,
            )
        }
    }

    @Test
    fun `isAllowedImageContentType accepts ICO MIME types while rejecting SVG and HTML`() {
        assertTrue(isAllowedImageContentType("application/ico"))
        assertTrue(isAllowedImageContentType("application/x-ico"))
        assertTrue(isAllowedImageContentType("image/ico"))
        assertTrue(isAllowedImageContentType("image/x-icon"))
        assertTrue(isAllowedImageContentType("image/vnd.microsoft.icon; charset=binary"))
        assertTrue(isAllowedImageContentType("application/octet-stream"))
        assertFalse(isAllowedImageContentType("image/svg+xml"))
        assertFalse(isAllowedImageContentType("image/svg+xml; charset=utf-8"))
        assertFalse(isAllowedImageContentType("text/html; charset=utf-8"))

        val icoMagic = byteArrayOf(0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x10, 0x10)
        assertFalse(looksLikeMarkupPayload(icoMagic))
        assertTrue(
            looksLikeMarkupPayload("<svg xmlns='http://www.w3.org/2000/svg'></svg>".toByteArray())
        )
        assertTrue(looksLikeMarkupPayload("<!DOCTYPE html><html></html>".toByteArray()))
    }
}
