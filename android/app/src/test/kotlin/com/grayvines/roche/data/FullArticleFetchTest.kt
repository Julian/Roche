@file:Suppress("LongMethod", "MagicNumber", "StringLiteralDuplication")

package com.grayvines.roche.data

import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.sync.PeerSyncRequestConfig
import com.grayvines.roche.data.sync.buildPeerSyncRequest
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.media.fetchFullArticleOnDevice
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class FullArticleFetchTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `fetchFullArticleOnDevice upgrades teaser, protects metadata and entry_state, and guards richer RSS`() =
        runTest {
            val env = TestRocheEnv(tempDir, "full_article_fetch.preferences_pb")
            try {
                val dao = env.database.dao()
                val articleUrl = "https://blog.example.com/posts/deep-dive"
                val itemId = "entry-deep-dive"
                seedArticleEntry(
                    dao = dao,
                    itemId = itemId,
                    url = articleUrl,
                    title = "User Custom Title",
                    creatorsJson = """["Alice","Bob"]""",
                    metadataJson = """{"user_edited":true}""",
                    contentHtml = "<p>Short teaser summary.</p>",
                    stateHlc = "0000000001000-0000-seed",
                )
                val fullPage =
                    """<!DOCTYPE html><html><head><title>Site Title</title>""" +
                        """<meta name="author" content="Eve"></head><body><article>""" +
                        """<p>This is the complete multi-paragraph article fetched from the """ +
                        """original web page with plenty of detail and substance.</p>""" +
                        """<p>Second paragraph of the full essay explaining every single point.</p>""" +
                        """</article></body></html>"""
                val fetcher = PublicWebFetcher(htmlTransport(mapOf(articleUrl to fullPage)))

                val upgraded =
                    fetchFullArticleOnDevice(
                        dao = dao,
                        writeLock = env.database.writeLock,
                        publicWebFetcher = fetcher,
                        item = dao.getItemById(itemId)!!,
                        onlyIfRicher = true,
                        markDirty = true,
                        nodeId = "phone-1",
                    )
                assertNotNull(upgraded)
                assertTrue(upgraded!!.contentHtml.orEmpty().contains("complete multi-paragraph"))

                val entryAfter = dao.getEntryById(itemId)!!
                assertEquals("User Custom Title", entryAfter.title)
                assertEquals("""["Alice","Bob"]""", entryAfter.creatorsJson)
                val stateAfter = dao.getEntryStateById(itemId)!!
                assertEquals("0000000001000-0000-seed", stateAfter.hlc)
                assertFalse(stateAfter.isLocalDirty)

                val paywallFetcher =
                    PublicWebFetcher(
                        htmlTransport(
                            mapOf(articleUrl to "<html><body><p>Sign in.</p></body></html>")
                        )
                    )
                val blocked =
                    fetchFullArticleOnDevice(
                        dao = dao,
                        writeLock = env.database.writeLock,
                        publicWebFetcher = paywallFetcher,
                        item = dao.getItemById(itemId)!!,
                        onlyIfRicher = true,
                        markDirty = true,
                        nodeId = "phone-1",
                    )
                assertNull(blocked)
                assertTrue(
                    dao.getItemById(itemId)!!
                        .contentHtml
                        .orEmpty()
                        .contains("complete multi-paragraph")
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun `fetchFullArticleOnDevice rejects non-article, private URLs, and textless HTML shells`() =
        runTest {
            val env = TestRocheEnv(tempDir, "full_article_reject.preferences_pb")
            try {
                val dao = env.database.dao()
                val fetcher =
                    PublicWebFetcher(
                        htmlTransport(
                            mapOf(
                                "https://blog.example.com/empty" to
                                    "<html><body><article><div></div></article></body></html>"
                            )
                        )
                    )
                val cases =
                    listOf(
                        Triple("item-pdf", "https://example.com/paper.pdf", "article"),
                        Triple("item-vid", "https://example.com/clip", "video"),
                        Triple("item-ssrf", "http://127.0.0.1/secret", "article"),
                        Triple("item-local", "localpdf://doc-1", "article"),
                        Triple("item-empty", "https://blog.example.com/empty", "article"),
                    )
                for ((id, url, contentType) in cases) {
                    seedArticleEntry(
                        dao = dao,
                        itemId = id,
                        url = url,
                        title = id,
                        contentHtml = "<p>Teaser</p>",
                        contentType = contentType,
                    )
                    val res =
                        fetchFullArticleOnDevice(
                            dao = dao,
                            writeLock = env.database.writeLock,
                            publicWebFetcher = fetcher,
                            item = dao.getItemById(id)!!,
                            onlyIfRicher = false,
                            markDirty = true,
                            nodeId = "phone-1",
                        )
                    assertNull(res, "Expected null for $id ($url)")
                }
            } finally {
                env.close()
            }
        }

    @Test
    fun `LocalFeedPoller enriches new RSS articles only when fetchFullContent is enabled`() =
        runTest {
            val env = TestRocheEnv(tempDir, "poller_full_content.preferences_pb")
            try {
                val dao = env.database.dao()
                val feedUrl = "https://feeds.example.com/summary.xml"
                val articleUrl = "https://feeds.example.com/post-1"
                val feedId = deterministicFeedId(feedUrl)
                val requestedUrls = mutableListOf<String>()
                val rssXml =
                    """<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel>""" +
                        """<title>Summary Blog</title><link>https://feeds.example.com/</link>""" +
                        """<item><title>Post One</title><link>$articleUrl</link>""" +
                        """<description>Short teaser.</description></item></channel></rss>"""
                val fullHtml =
                    "<html><body><article><p>Full article body fetched during poll with rich " +
                        "content far longer than the RSS teaser snippet.</p></article></body></html>"
                val fetcher =
                    PublicWebFetcher(
                        HttpTransport { req ->
                            requestedUrls += req.url
                            when (req.url) {
                                feedUrl ->
                                    HttpResponse(
                                        200,
                                        rssXml,
                                        mapOf("Content-Type" to "application/rss+xml"),
                                    )
                                articleUrl ->
                                    HttpResponse(
                                        200,
                                        fullHtml,
                                        mapOf("Content-Type" to "text/html"),
                                    )
                                else -> HttpResponse(404, "")
                            }
                        }
                    )

                dao.upsertFeed(
                    FeedRow(
                        id = feedId,
                        title = "Summary Blog",
                        url = feedUrl,
                        feedType = "rss",
                        fetchFullContent = false,
                    )
                )
                assertTrue(
                    LocalFeedPoller.pollFeed(
                            dao = dao,
                            publicWebFetcher = fetcher,
                            feed = dao.getFeedById(feedId)!!,
                            localPeerId = "phone-1",
                            writeLock = env.database.writeLock,
                        )
                        .isSuccess
                )
                assertFalse(articleUrl in requestedUrls)

                val feedUrl2 = "https://feeds.example.com/full.xml"
                val articleUrl2 = "https://feeds.example.com/post-2"
                val feedId2 = deterministicFeedId(feedUrl2)
                val rssXml2 = rssXml.replace(articleUrl, articleUrl2)
                val fetcher2 =
                    PublicWebFetcher(
                        HttpTransport { req ->
                            requestedUrls += req.url
                            when (req.url) {
                                feedUrl2 ->
                                    HttpResponse(
                                        200,
                                        rssXml2,
                                        mapOf("Content-Type" to "application/rss+xml"),
                                    )
                                articleUrl2 ->
                                    HttpResponse(
                                        200,
                                        fullHtml,
                                        mapOf("Content-Type" to "text/html"),
                                    )
                                else -> HttpResponse(404, "")
                            }
                        }
                    )
                dao.upsertFeed(
                    FeedRow(
                        id = feedId2,
                        title = "Full Blog",
                        url = feedUrl2,
                        feedType = "rss",
                        fetchFullContent = true,
                    )
                )
                assertTrue(
                    LocalFeedPoller.pollFeed(
                            dao = dao,
                            publicWebFetcher = fetcher2,
                            feed = dao.getFeedById(feedId2)!!,
                            localPeerId = "phone-1",
                            writeLock = env.database.writeLock,
                        )
                        .isSuccess
                )
                assertTrue(articleUrl2 in requestedUrls)
                val item2 = dao.getItemsForFeed(feedId2, feedUrl2).single()
                assertTrue(item2.contentHtml.orEmpty().contains("Full article body fetched"))
            } finally {
                env.close()
            }
        }

    @Test
    fun `peer sync exports and LWW-merges fetch_full_content on feed_sources`() = runTest {
        val env = TestRocheEnv(tempDir, "peer_sync_full_content.preferences_pb")
        try {
            val dao = env.database.dao()
            val feedUrl = "https://sync.example.com/rss.xml"
            val feedId = deterministicFeedId(feedUrl)
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = { HttpResponse(200, "{}") },
                )
            dao.upsertFeed(
                FeedRow(
                    id = feedId,
                    title = "Sync Feed",
                    url = feedUrl,
                    feedType = "rss",
                    fetchFullContent = false,
                )
            )
            assertTrue(repo.feeds.setFeedFetchFullContent(feedId, true).isSuccess)
            val req =
                buildPeerSyncRequest(
                    dao = dao,
                    config = PeerSyncRequestConfig(peerId = "phone-1", deviceName = "Phone"),
                )
            val exported = req.entries.single { it.id == feedId }.feedSource!!
            assertTrue(exported.fetchFullContent)

            val olderHlc = HlcTimestamp.create(1_700_000_000_000L, 0, "server-1").encode()
            val newerHlc = HlcTimestamp.create(4_000_000_000_000L, 0, "server-1").encode()
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                response =
                    PeerSyncResponseDto(
                        serverPeerId = "server-1",
                        syncSeq = 1,
                        serverHlc = olderHlc,
                        syncTimestamp = "2026-06-01T00:00:00Z",
                        entries =
                            listOf(
                                SyncEntryRecordDto(
                                    id = feedId,
                                    kind = "publication",
                                    title = "Sync Feed",
                                    hlc = olderHlc,
                                    feedSource =
                                        SyncFeedSourceDto(
                                            feedUrl = feedUrl,
                                            sourceType = "rss",
                                            feedTitle = "Sync Feed",
                                            fetchFullContent = false,
                                            hlc = olderHlc,
                                        ),
                                )
                            ),
                    ),
            )
            assertTrue(dao.getFeedSourceById(feedId)!!.fetchFullContent)

            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                response =
                    PeerSyncResponseDto(
                        serverPeerId = "server-1",
                        syncSeq = 2,
                        serverHlc = newerHlc,
                        syncTimestamp = "2026-06-01T00:01:00Z",
                        entries =
                            listOf(
                                SyncEntryRecordDto(
                                    id = feedId,
                                    kind = "publication",
                                    title = "Sync Feed",
                                    hlc = newerHlc,
                                    feedSource =
                                        SyncFeedSourceDto(
                                            feedUrl = feedUrl,
                                            sourceType = "rss",
                                            feedTitle = "Sync Feed",
                                            fetchFullContent = false,
                                            hlc = newerHlc,
                                        ),
                                )
                            ),
                    ),
            )
            assertFalse(dao.getFeedSourceById(feedId)!!.fetchFullContent)
        } finally {
            env.close()
        }
    }
}

private fun htmlTransport(pages: Map<String, String>): HttpTransport = HttpTransport { req ->
    val body = pages[req.url]
    if (body != null) {
        HttpResponse(200, body, mapOf("Content-Type" to "text/html; charset=utf-8"))
    } else {
        HttpResponse(404, "not found")
    }
}

@Suppress("LongParameterList")
internal suspend fun seedArticleEntry(
    dao: RocheDao,
    itemId: String,
    url: String,
    title: String,
    creatorsJson: String = "[]",
    metadataJson: String = "{}",
    contentHtml: String = "<p>Teaser.</p>",
    contentType: String = "article",
    inboxState: String = "unread",
    progress: Double = 0.0,
    readAt: String? = null,
    stateHlc: String = "0000000001000-0000-seed",
) {
    val now = "2026-06-01T00:00:00Z"
    dao.upsertEntry(
        EntryEntity(
            id = itemId,
            kind = "article",
            title = title,
            creatorsJson = creatorsJson,
            url = url,
            summary = "Teaser.",
            metadataJson = metadataJson,
            createdAt = now,
            updatedAt = now,
            hlc = stateHlc,
            isLocalDirty = false,
        )
    )
    dao.upsertEntryContent(
        EntryContentEntity(
            entryId = itemId,
            contentType = contentType,
            contentHtml = contentHtml,
            contentText = "Teaser.",
        )
    )
    dao.upsertEntryState(
        EntryStateEntity(
            entryId = itemId,
            inboxState = inboxState,
            readAt = readAt,
            progress = progress,
            updatedAt = now,
            hlc = stateHlc,
            isLocalDirty = false,
        )
    )
}
