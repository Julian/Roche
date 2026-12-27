package com.grayvines.roche.data

import com.grayvines.roche.core.detectBotChallengeProvider
import com.grayvines.roche.core.extractEntryFetchError
import com.grayvines.roche.data.feeds.enrichWantToReadItemOnDevice
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.recordEntryFetchError
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.BotChallengeException
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.flattenOkHttpHeaders
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.media.fetchFullArticleOnDevice
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.ui.reader.resolveReaderFetchErrorPresentation
import java.io.File
import java.io.IOException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.Headers
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uniffi.roche_core.ArticleFetchError
import uniffi.roche_core.ArticleFetchErrorKind

private const val SYNC_HLC_LOW = "000000000000001-0000-peer-old"
private const val SYNC_HLC_HIGH = "009999999999999-0000-peer-new"
private const val SYNC_TS = "2026-12-21T08:00:00Z"

class ArticleFetchErrorTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "article_fetch_error.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `public web fetcher classifies cf-mitigated challenge separately from plain 403`() =
        runTest {
            val challengeFetcher =
                PublicWebFetcher(
                    HttpTransport {
                        HttpResponse(
                            statusCode = 403,
                            body = "<html>challenge</html>",
                            headers =
                                mapOf("server" to "cloudflare", "cf-mitigated" to "challenge"),
                        )
                    }
                )
            val challengeErr =
                challengeFetcher
                    .fetchHtml("https://www.science.org/content/blog-post/example")
                    .exceptionOrNull()
            assertTrue(challengeErr is BotChallengeException)
            val botErr = challengeErr as BotChallengeException
            assertEquals(403, botErr.statusCode)
            assertEquals("Cloudflare", botErr.provider)
            assertTrue(botErr.message.orEmpty().contains("Cloudflare anti-bot challenge"))

            val plainFetcher =
                PublicWebFetcher(
                    HttpTransport {
                        HttpResponse(
                            statusCode = 403,
                            body = "forbidden",
                            headers = mapOf("server" to "cloudflare"),
                        )
                    }
                )
            val plainErr =
                plainFetcher
                    .fetchHtml("https://www.science.org/content/blog-post/example")
                    .exceptionOrNull()
            assertTrue(plainErr is HttpStatusException)
            assertFalse(plainErr is BotChallengeException)
            assertEquals(403, (plainErr as HttpStatusException).statusCode)
        }

    @Test
    fun `flattenOkHttpHeaders joins repeated challenge headers without losing tokens`() {
        val okHeaders =
            Headers.Builder()
                .add("cf-mitigated", "challenge")
                .add("CF-Mitigated", "other")
                .add("Server", "cloudflare")
                .build()
        val flattened = flattenOkHttpHeaders(okHeaders)
        assertEquals("Cloudflare", detectBotChallengeProvider(403, flattened))
    }

    @Test
    fun `enrichment persists bot challenge error and full-article recovery clears it`() = runTest {
        val dao = env.database.dao()
        val url = "https://www.science.org/content/blog-post/was-it-picasso-s-work-it-yours"
        val savedRow =
            createSavedItemEntity(
                url = url,
                title = "science.org — Saved Entry",
                hostTitle = "science.org",
                type = ContentType.ARTICLE,
                inboxState = "none",
            )
        env.database.inWriteTx { dao.upsertItem(savedRow, markDirty = true, nodeId = "android-1") }

        var shouldSucceed = false
        val fetcher = buildToggleFetcher { shouldSucceed }

        val enriched =
            enrichWantToReadItemOnDevice(
                dao = dao,
                publicWebFetcher = fetcher,
                itemId = savedRow.id,
                url = url,
                hasUserTitleOverride = false,
                writeLock = env.database.writeLock,
                nodeId = "android-1",
            )
        assertFalse(enriched)

        val afterFail = checkNotNull(dao.getItemById(savedRow.id))
        val storedErr = extractEntryFetchError(afterFail.metadataJson)
        assertNotNull(storedErr)
        assertEquals(ArticleFetchErrorKind.BOT_CHALLENGE, storedErr?.kind)
        assertEquals(403.toUShort(), storedErr?.status)
        assertEquals("Cloudflare", storedErr?.provider)

        val thrown = runCatching {
            fetchFullArticleOnDevice(
                dao = dao,
                writeLock = env.database.writeLock,
                publicWebFetcher = fetcher,
                item = afterFail,
                markDirty = true,
                nodeId = "android-1",
                throwOnFetchFailure = true,
            )
        }
            .exceptionOrNull()
        assertTrue(thrown is IOException)
        assertTrue(thrown?.message.orEmpty().contains("Cloudflare anti-bot challenge"))

        shouldSucceed = true
        val recovered =
            fetchFullArticleOnDevice(
                dao = dao,
                writeLock = env.database.writeLock,
                publicWebFetcher = fetcher,
                item = afterFail,
                markDirty = true,
                nodeId = "android-1",
                throwOnFetchFailure = true,
            )
        assertNotNull(recovered)
        assertTrue(recovered?.contentHtml.orEmpty().contains("Full article body recovered cleanly"))
        assertNull(extractEntryFetchError(recovered?.metadataJson))
    }

    @Test
    fun `upsertItem with contentHtml clears persisted fetch_error`() = runTest {
        val dao = env.database.dao()
        val url = "https://example.com/upsert-clears-error"
        val row =
            createSavedItemEntity(
                url = url,
                title = "Saved Item",
                hostTitle = "example.com",
                type = ContentType.ARTICLE,
                inboxState = "none",
            )
        env.database.inWriteTx {
            dao.upsertItem(row, markDirty = true, nodeId = "android-1")
            dao.recordEntryFetchError(
                entryId = row.id,
                error = sampleBotChallengeError(),
                markDirty = true,
                nodeId = "android-1",
            )
        }
        assertNotNull(extractEntryFetchError(dao.getItemById(row.id)?.metadataJson))

        env.database.inWriteTx {
            dao.upsertItem(
                row.copy(contentHtml = "<p>Hydrated article body from server</p>"),
                markDirty = false,
                nodeId = "android-1",
            )
        }
        assertNull(extractEntryFetchError(dao.getItemById(row.id)?.metadataJson))
    }

    @Test
    fun `peer sync does not persist fetch_error onto entry with local html`() = runTest {
        val dao = env.database.dao()
        val htmlUrl = "https://example.com/local-html-protected"
        val htmlItem =
            createSavedItemEntity(
                url = htmlUrl,
                title = "Local HTML Entry",
                hostTitle = "example.com",
                type = ContentType.ARTICLE,
                inboxState = "none",
            )
        env.database.inWriteTx {
            dao.upsertItem(
                htmlItem.copy(contentHtml = "<p>Local readable article body</p>"),
                markDirty = false,
                nodeId = "android-1",
            )
        }
        reconcilePeerSyncResponse(
            dao = dao,
            writeLock = env.database.writeLock,
            response =
                PeerSyncResponseDto(
                    serverPeerId = "srv",
                    syncTimestamp = SYNC_TS,
                    entries =
                        listOf(
                            SyncEntryRecordDto(
                                id = htmlItem.id,
                                kind = "article",
                                title = "Local HTML Entry",
                                url = htmlUrl,
                                metadata = sampleChallengeMetadataJson(),
                                hlc = SYNC_HLC_HIGH,
                            )
                        ),
                ),
        )
        assertNull(extractEntryFetchError(dao.getEntryById(htmlItem.id)?.metadataJson))
    }

    @Test
    fun `peer sync honors LWW clearing of fetch_error without stale revival`() = runTest {
        val dao = env.database.dao()
        val blockedUrl = "https://example.com/blocked-sync-clear"
        val blockedItem =
            createSavedItemEntity(
                url = blockedUrl,
                title = "Blocked Sync Entry",
                hostTitle = "example.com",
                type = ContentType.ARTICLE,
                inboxState = "none",
            )
        env.database.inWriteTx {
            dao.upsertItem(blockedItem, markDirty = false, nodeId = "android-1")
            dao.upsertEntryContent(
                EntryContentEntity(entryId = blockedItem.id, contentType = "article")
            )
            dao.recordEntryFetchError(
                entryId = blockedItem.id,
                error = sampleBotChallengeError(),
                markDirty = false,
                nodeId = "android-1",
            )
        }
        assertNotNull(extractEntryFetchError(dao.getEntryById(blockedItem.id)?.metadataJson))

        reconcilePeerSyncResponse(
            dao = dao,
            writeLock = env.database.writeLock,
            response =
                PeerSyncResponseDto(
                    serverPeerId = "srv",
                    syncTimestamp = SYNC_TS,
                    entries =
                        listOf(
                            SyncEntryRecordDto(
                                id = blockedItem.id,
                                kind = "article",
                                title = "Blocked Sync Entry",
                                url = blockedUrl,
                                metadata = null,
                                hlc = SYNC_HLC_HIGH,
                            )
                        ),
                ),
        )
        assertNull(extractEntryFetchError(dao.getEntryById(blockedItem.id)?.metadataJson))

        reconcilePeerSyncResponse(
            dao = dao,
            writeLock = env.database.writeLock,
            response =
                PeerSyncResponseDto(
                    serverPeerId = "srv",
                    syncTimestamp = SYNC_TS,
                    entries =
                        listOf(
                            SyncEntryRecordDto(
                                id = blockedItem.id,
                                kind = "article",
                                title = "Blocked Sync Entry",
                                url = blockedUrl,
                                metadata = sampleChallengeMetadataJson(),
                                hlc = SYNC_HLC_LOW,
                            )
                        ),
                ),
        )
        assertNull(extractEntryFetchError(dao.getEntryById(blockedItem.id)?.metadataJson))
    }

    private fun sampleChallengeMetadataJson() =
        Json.parseToJsonElement(
            """{"fetch_error":{"kind":"bot_challenge","message":"Blocked by Cloudflare.","status":403,"provider":"Cloudflare"}}"""
        )

    @Test
    fun `reader fetch error presentation formats challenge and http errors`() {
        val cfPresentation = resolveReaderFetchErrorPresentation(sampleBotChallengeError())
        assertEquals("Blocked by Cloudflare anti-bot challenge", cfPresentation?.heading)
        assertEquals(
            "Blocked by Cloudflare anti-bot challenge. Open in browser or subscribe via RSS.",
            cfPresentation?.explanation,
        )

        val httpPresentation =
            resolveReaderFetchErrorPresentation(
                ArticleFetchError(
                    kind = ArticleFetchErrorKind.HTTP_STATUS,
                    message = "Upstream server returned HTTP 403",
                    status = 403u,
                    provider = null,
                    at = null,
                )
            )
        assertEquals("Couldn't fetch article (HTTP 403)", httpPresentation?.heading)
        assertEquals("Upstream server returned HTTP 403", httpPresentation?.explanation)
    }

    private fun sampleBotChallengeError(): ArticleFetchError =
        ArticleFetchError(
            kind = ArticleFetchErrorKind.BOT_CHALLENGE,
            message =
                "Blocked by Cloudflare anti-bot challenge. Open in browser or subscribe via RSS.",
            status = 403u,
            provider = "Cloudflare",
            at = "2026-12-21T07:30:00Z",
        )

    private fun buildToggleFetcher(shouldSucceed: () -> Boolean): PublicWebFetcher =
        PublicWebFetcher(
            HttpTransport {
                if (shouldSucceed()) {
                    HttpResponse(
                        statusCode = 200,
                        body =
                            "<html><head><title>Was It Picasso's Work?</title></head>" +
                                "<body><article><p>Full article body recovered cleanly.</p></article></body></html>",
                        headers = mapOf("content-type" to "text/html; charset=UTF-8"),
                    )
                } else {
                    HttpResponse(
                        statusCode = 403,
                        body = "<html>challenge</html>",
                        headers = mapOf("server" to "cloudflare", "cf-mitigated" to "challenge"),
                    )
                }
            }
        )
}
