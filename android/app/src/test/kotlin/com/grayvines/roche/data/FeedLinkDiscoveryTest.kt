package com.grayvines.roche.data

import androidx.room3.Room
import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.catalog.CatalogSeeder
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.ConfiguredBundledSQLiteDriver
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.ProblemDetailsException
import com.grayvines.roche.data.remote.RocheProblemTypes
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.remote.SimulcastScanReportDto
import com.grayvines.roche.model.EntryLinkOrigin
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedLinkOrigin
import com.grayvines.roche.model.FeedLinkView
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.LinkStatus
import com.grayvines.roche.model.SimulcastScanOutcome
import com.grayvines.roche.ui.feeds.eligibleFeedBCandidates
import com.grayvines.roche.ui.shell.formatSimulcastError
import com.grayvines.roche.ui.shell.formatSimulcastScanMessage
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FeedLinkDiscoveryTest {
    @Test
    fun `loadFeedLinksOverview discovers auto candidates and suggestions via UniFFI`() = runTest {
        withDiscoveryDb { db, repo, _ ->
            val feeds = seedDiscoveryFeedCatalog(db.dao())
            val syntheticSaved =
                FeedItem(
                    id = "feed-saved-pseudo",
                    title = "aboutlogic",
                    url = "https://example.org/saved",
                    siteUrl = null,
                    feedType = FeedType.SAVED,
                    unreadCount = 0,
                )

            val overview = repo.loadFeedLinksOverview(feeds + syntheticSaved)
            assertTrue(overview.links.isEmpty())
            assertTrue(overview.availableFeeds.none { it.feedType == FeedType.SAVED })

            val byPair = overview.suggestions.associateBy { setOf(it.feedAId, it.feedBId) }

            val aboutLogic = byPair[setOf(FEED_ABOUT_POD, FEED_ABOUT_YT)]
            assertNotNull(aboutLogic, "aboutlogic should be auto-discovered by YouTube site_url")
            assertTrue(requireNotNull(aboutLogic).isAutoCandidate)
            assertEquals("Channel URL match", aboutLogic.reasonLabel)

            val btb = byPair[setOf(FEED_BTB_POD, FEED_BTB_YT)]
            assertNotNull(btb, "Behind the Bastards should be auto-discovered by exact title")
            assertTrue(requireNotNull(btb).isAutoCandidate)
            assertEquals("Matching title", btb.reasonLabel)

            val quanta = byPair[setOf(FEED_QUANTA_RSS, FEED_JOY_POD)]
            assertNotNull(quanta, "Quanta Magazine <-> The Joy of Why should be suggested")
            assertFalse(requireNotNull(quanta).isAutoCandidate)
            assertEquals("Shared site", quanta.reasonLabel)

            val blue1Brown = byPair[setOf(FEED_3B1B_YT, FEED_3B1B_POD)]
            assertNotNull(blue1Brown, "3Blue1Brown <-> The 3b1b Podcast should be suggested")
            assertFalse(requireNotNull(blue1Brown).isAutoCandidate)

            // Confidence ordering: highest confidence first.
            val confidences = overview.suggestions.map { it.confidence }
            assertEquals(confidences.sortedDescending(), confidences)
        }
    }

    @Test
    fun `dismissing suggestion or unlinking persists rejected and blocks future discovery`() =
        runTest {
            withDiscoveryDb { db, repo, mutations ->
                val feeds = seedDiscoveryFeedCatalog(db.dao())

                // Dismiss suggestion (3Blue1Brown <-> The 3b1b Podcast)
                assertTrue(repo.unlinkFeeds(FEED_3B1B_YT, FEED_3B1B_POD))
                val rejectedSuggestion =
                    db.dao()
                        .getFeedLink(
                            minOf(FEED_3B1B_YT, FEED_3B1B_POD),
                            maxOf(FEED_3B1B_YT, FEED_3B1B_POD),
                        )
                assertNotNull(rejectedSuggestion)
                assertEquals(LinkStatus.REJECTED.wireValue, rejectedSuggestion!!.status)
                assertTrue(rejectedSuggestion.isLocalDirty)
                assertTrue(rejectedSuggestion.hlc.isNotBlank())

                // Reject an auto-candidate (aboutlogic)
                assertTrue(repo.unlinkFeeds(FEED_ABOUT_POD, FEED_ABOUT_YT))

                val overview = repo.loadFeedLinksOverview(feeds)
                val suggestedPairs =
                    overview.suggestions.map { setOf(it.feedAId, it.feedBId) }.toSet()
                assertFalse(setOf(FEED_3B1B_YT, FEED_3B1B_POD) in suggestedPairs)
                assertFalse(setOf(FEED_ABOUT_POD, FEED_ABOUT_YT) in suggestedPairs)
                assertTrue(setOf(FEED_BTB_POD, FEED_BTB_YT) in suggestedPairs)

                // applyDiscoveredAutoFeedLinks must skip rejected aboutlogic and only apply BTB.
                val mutationsBefore = mutations.get()
                val created = repo.applyDiscoveredAutoFeedLinks(feeds)
                assertEquals(1, created)
                assertEquals(mutationsBefore + 1, mutations.get())

                val aboutAfter =
                    db.dao()
                        .getFeedLink(
                            minOf(FEED_ABOUT_POD, FEED_ABOUT_YT),
                            maxOf(FEED_ABOUT_POD, FEED_ABOUT_YT),
                        )
                assertEquals(LinkStatus.REJECTED.wireValue, aboutAfter?.status)

                val btbAfter =
                    db.dao()
                        .getFeedLink(
                            minOf(FEED_BTB_POD, FEED_BTB_YT),
                            maxOf(FEED_BTB_POD, FEED_BTB_YT),
                        )
                assertEquals(LinkStatus.LINKED.wireValue, btbAfter?.status)
                assertEquals(FeedLinkOrigin.AUTO.wireValue, btbAfter?.origin)
                assertTrue(btbAfter?.isLocalDirty == true)
            }
        }

    @Test
    fun `applyDiscoveredAutoFeedLinks persists auto links idempotently and populates overview`() =
        runTest {
            withDiscoveryDb { db, repo, mutations ->
                val feeds = seedDiscoveryFeedCatalog(db.dao())

                val createdFirst = repo.applyDiscoveredAutoFeedLinks(feeds)
                assertEquals(2, createdFirst)
                assertEquals(1, mutations.get())

                val createdSecond = repo.applyDiscoveredAutoFeedLinks(feeds)
                assertEquals(0, createdSecond)
                assertEquals(1, mutations.get())

                val overview = repo.loadFeedLinksOverview(feeds)
                assertEquals(2, overview.links.size)
                assertTrue(overview.links.all { it.origin == FeedLinkOrigin.AUTO })
                val aboutLink =
                    overview.links.first {
                        setOf(it.feedAId, it.feedBId) == setOf(FEED_ABOUT_POD, FEED_ABOUT_YT)
                    }
                assertEquals(FEED_ABOUT_YT, aboutLink.youtubeFeedId)
                assertFalse(aboutLink.isStaticVideoEnabled)
                // Active links no longer appear in suggestions.
                val suggestedPairs =
                    overview.suggestions.map { setOf(it.feedAId, it.feedBId) }.toSet()
                assertFalse(setOf(FEED_ABOUT_POD, FEED_ABOUT_YT) in suggestedPairs)
                assertFalse(setOf(FEED_BTB_POD, FEED_BTB_YT) in suggestedPairs)
            }
        }

    @Test
    fun `updateFeedLinkStaticVideo toggles staticVideoFeedId and marks row dirty`() = runTest {
        withDiscoveryDb { db, repo, _ ->
            val feeds = seedDiscoveryFeedCatalog(db.dao())
            repo.linkFeeds(FEED_ABOUT_POD, FEED_ABOUT_YT, FeedLinkOrigin.MANUAL, null)
            val a = minOf(FEED_ABOUT_POD, FEED_ABOUT_YT)
            val b = maxOf(FEED_ABOUT_POD, FEED_ABOUT_YT)
            val initialRow = requireNotNull(db.dao().getFeedLink(a, b))
            db.dao().markFeedLinksCleanByCompositeKeys(listOf("$a\u001F$b\u001F${initialRow.hlc}"))
            assertFalse(requireNotNull(db.dao().getFeedLink(a, b)).isLocalDirty)

            val enabledView =
                repo.updateFeedLinkStaticVideo(FEED_ABOUT_POD, FEED_ABOUT_YT, FEED_ABOUT_YT)
            assertEquals(FEED_ABOUT_YT, enabledView.staticVideoFeedId)
            val afterEnable = requireNotNull(db.dao().getFeedLink(a, b))
            assertEquals(FEED_ABOUT_YT, afterEnable.staticVideoFeedId)
            assertTrue(afterEnable.isLocalDirty)
            assertTrue(afterEnable.hlc > initialRow.hlc)
            assertTrue(repo.loadFeedLinksOverview(feeds).links.single().isStaticVideoEnabled)

            db.dao().markFeedLinksCleanByCompositeKeys(listOf("$a\u001F$b\u001F${afterEnable.hlc}"))
            val clearedView = repo.updateFeedLinkStaticVideo(FEED_ABOUT_POD, FEED_ABOUT_YT, null)
            assertNull(clearedView.staticVideoFeedId)
            val afterClear = requireNotNull(db.dao().getFeedLink(a, b))
            assertNull(afterClear.staticVideoFeedId)
            assertTrue(afterClear.isLocalDirty)
            assertTrue(afterClear.hlc > afterEnable.hlc)
            assertFalse(repo.loadFeedLinksOverview(feeds).links.single().isStaticVideoEnabled)
        }
    }

    @Test
    fun `observed cross-feed entry links drive auto discovery and offline scan fallback`() =
        runTest {
            withDiscoveryDb { db, repo, _ ->
                val dao = db.dao()
                val alphaFeed =
                    FeedRow(
                        id = "feed-alpha-pod",
                        title = "Alpha Dispatch",
                        url = "https://feeds.example.org/alpha.xml",
                        siteUrl = "https://alpha.example.org/",
                        feedType = FeedType.PODCAST.wireValue,
                    )
                val betaFeed =
                    FeedRow(
                        id = "feed-beta-yt",
                        title = "Beta Broadcasts",
                        url =
                            "https://www.youtube.com/feeds/videos.xml?channel_id=UC9999999999999999999999",
                        siteUrl = null,
                        feedType = FeedType.YOUTUBE.wireValue,
                    )
                dao.upsertFeed(alphaFeed)
                dao.upsertFeed(betaFeed)
                repeat(5) { idx ->
                    val podId = "ep-alpha-$idx"
                    val ytId = "ep-beta-$idx"
                    dao.upsertItem(
                        testSimulcastItemRow(
                            id = podId,
                            feedId = alphaFeed.id,
                            feedTitle = alphaFeed.title,
                            title = "Episode $idx",
                            url = "https://alpha.example.org/ep-$idx",
                            contentType = "audio",
                            entryKind = "podcast_episode",
                            audioUrl = "https://cdn.example.org/ep-$idx.mp3",
                        )
                    )
                    dao.upsertItem(
                        testSimulcastItemRow(
                            id = ytId,
                            feedId = betaFeed.id,
                            feedTitle = betaFeed.title,
                            title = "Video $idx",
                            url = "https://www.youtube.com/watch?v=vid0000000$idx",
                            contentType = "video",
                            entryKind = "video",
                        )
                    )
                    repo.linkEntries(podId, ytId, EntryLinkOrigin.MANUAL)
                }

                val observedCounts = dao.countObservedCrossFeedEntryLinks()
                assertEquals(1, observedCounts.size)
                assertEquals(5, observedCounts.single().linkCount)

                val feeds =
                    listOf(
                        alphaFeed.toDomainFeedItem(unreadCount = 0),
                        betaFeed.toDomainFeedItem(unreadCount = 0),
                    )
                val overviewBefore = repo.loadFeedLinksOverview(feeds)
                val discovered = overviewBefore.suggestions.single()
                assertTrue(discovered.isAutoCandidate)
                assertEquals("5 cross-links", discovered.reasonLabel)
                assertEquals(5, discovered.observedCrossLinks)

                val outcome = repo.scanSimulcasts(feeds)
                assertFalse(outcome.usedServer)
                assertEquals(1, outcome.feedLinksCreated)
                assertEquals(0, outcome.entryLinksCreated)
                assertEquals(
                    "Auto-linked 1 feed pair (offline)",
                    formatSimulcastScanMessage(outcome),
                )
                assertEquals(1, repo.loadFeedLinksOverview(feeds).links.size)
            }
        }

    @Test
    fun `eligibleFeedBCandidates sorts cross-type before same-type and FeedLinkView handles YouTube pairs`() =
        runTest {
            withDiscoveryDb { db, repo, _ ->
                val feeds = seedDiscoveryFeedCatalog(db.dao())
                repo.linkFeeds(FEED_ABOUT_POD, FEED_ABOUT_YT, FeedLinkOrigin.MANUAL, null)
                val overview = repo.loadFeedLinksOverview(feeds)
                val aboutPod = overview.availableFeeds.first { it.id == FEED_ABOUT_POD }

                val candidates =
                    eligibleFeedBCandidates(
                        feedA = aboutPod,
                        availableFeeds = overview.availableFeeds,
                        activeLinks = overview.links,
                    )
                val ids = candidates.map { it.id }
                assertFalse(FEED_ABOUT_POD in ids)
                assertFalse(FEED_ABOUT_YT in ids)
                // Cross-type feeds are included AND sorted before same-type podcast feeds.
                assertTrue(FEED_BTB_YT in ids)
                assertTrue(FEED_QUANTA_RSS in ids)
                assertTrue(FEED_3B1B_YT in ids)
                assertTrue(FEED_BTB_POD in ids)
                assertTrue(FEED_JOY_POD in ids)
                val firstSameTypeIndex = candidates.indexOfFirst { it.feedType == FeedType.PODCAST }
                val lastCrossTypeIndex = candidates.indexOfLast { it.feedType != FeedType.PODCAST }
                assertTrue(firstSameTypeIndex > lastCrossTypeIndex)

                // YouTube <-> YouTube pair must leave youtubeFeedId null (ambiguous).
                val ytPair =
                    FeedLinkView(
                        feedAId = FEED_ABOUT_YT,
                        feedATitle = "aboutlogic",
                        feedAType = FeedType.YOUTUBE,
                        feedBId = FEED_BTB_YT,
                        feedBTitle = "Behind the Bastards",
                        feedBType = FeedType.YOUTUBE,
                        status = LinkStatus.LINKED,
                        origin = FeedLinkOrigin.MANUAL,
                        staticVideoFeedId = null,
                        updatedAt = "2026-12-01T12:00:00Z",
                    )
                assertNull(ytPair.toViewModel().youtubeFeedId)
                assertFalse(ytPair.toViewModel().isStaticVideoEnabled)

                val podYtPair =
                    ytPair.copy(
                        feedAId = FEED_ABOUT_POD,
                        feedAType = FeedType.PODCAST,
                        staticVideoFeedId = FEED_BTB_YT,
                    )
                assertEquals(FEED_BTB_YT, podYtPair.toViewModel().youtubeFeedId)
                assertTrue(podYtPair.toViewModel().isStaticVideoEnabled)
            }
        }

    @Test
    fun `linkFeeds with AUTO origin preserves existing manual link origin and staticVideoFeedId`() =
        runTest {
            withDiscoveryDb { db, repo, mutations ->
                seedDiscoveryFeedCatalog(db.dao())
                val manual =
                    repo.linkFeeds(
                        feedAId = FEED_ABOUT_POD,
                        feedBId = FEED_ABOUT_YT,
                        origin = FeedLinkOrigin.MANUAL,
                        staticVideoFeedId = FEED_ABOUT_YT,
                    )
                assertEquals(FeedLinkOrigin.MANUAL, manual.origin)
                assertEquals(FEED_ABOUT_YT, manual.staticVideoFeedId)
                val mutationsAfterManual = mutations.get()
                val a = minOf(FEED_ABOUT_POD, FEED_ABOUT_YT)
                val b = maxOf(FEED_ABOUT_POD, FEED_ABOUT_YT)
                val rowBefore = requireNotNull(db.dao().getFeedLink(a, b))

                val preserved =
                    repo.linkFeeds(
                        feedAId = FEED_ABOUT_POD,
                        feedBId = FEED_ABOUT_YT,
                        origin = FeedLinkOrigin.AUTO,
                        staticVideoFeedId = null,
                    )
                assertEquals(FeedLinkOrigin.MANUAL, preserved.origin)
                assertEquals(FEED_ABOUT_YT, preserved.staticVideoFeedId)
                assertEquals(mutationsAfterManual, mutations.get())
                val rowAfter = requireNotNull(db.dao().getFeedLink(a, b))
                assertEquals(rowBefore.hlc, rowAfter.hlc)
                assertEquals(FeedLinkOrigin.MANUAL.wireValue, rowAfter.origin)
                assertEquals(FEED_ABOUT_YT, rowAfter.staticVideoFeedId)
            }
        }

    @Test
    fun `countObservedCrossFeedEntryLinks excludes rejected, merged, deleted, and non-feed links`() =
        runTest {
            withDiscoveryDb { db, repo, _ ->
                val dao = db.dao()
                CatalogSeeder(dao, db.writeLock, localPeerIdProvider = { "android-peer-1" })
                    .ensureSystemSeeded()
                seedDiscoveryFeedCatalog(dao)

                // 1. Live active cross-feed link -> counted (1)
                dao.upsertItem(
                    testSimulcastItemRow(
                        id = "ep-live-pod",
                        feedId = FEED_ABOUT_POD,
                        feedTitle = "aboutlogic",
                        title = "Live Pod",
                        url = "https://aboutlogic.example.org/live",
                        contentType = "audio",
                        entryKind = "podcast_episode",
                    )
                )
                dao.upsertItem(
                    testSimulcastItemRow(
                        id = "ep-live-yt",
                        feedId = FEED_ABOUT_YT,
                        feedTitle = "aboutlogic",
                        title = "Live YT",
                        url = "https://www.youtube.com/watch?v=live0000001",
                        contentType = "video",
                        entryKind = "video",
                    )
                )
                repo.linkEntries("ep-live-pod", "ep-live-yt", EntryLinkOrigin.MANUAL)

                // 2. Rejected link -> excluded
                dao.upsertItem(
                    testSimulcastItemRow(
                        id = "ep-rej-pod",
                        feedId = FEED_ABOUT_POD,
                        feedTitle = "aboutlogic",
                        title = "Rej Pod",
                        url = "https://aboutlogic.example.org/rej",
                        contentType = "audio",
                        entryKind = "podcast_episode",
                    )
                )
                dao.upsertItem(
                    testSimulcastItemRow(
                        id = "ep-rej-yt",
                        feedId = FEED_ABOUT_YT,
                        feedTitle = "aboutlogic",
                        title = "Rej YT",
                        url = "https://www.youtube.com/watch?v=reje0000001",
                        contentType = "video",
                        entryKind = "video",
                    )
                )
                repo.linkEntries("ep-rej-pod", "ep-rej-yt", EntryLinkOrigin.MANUAL)
                repo.unlinkEntryPair("ep-rej-pod", "ep-rej-yt")

                // 3. Soft-deleted entry -> excluded
                dao.upsertItem(
                    testSimulcastItemRow(
                        id = "ep-del-pod",
                        feedId = FEED_ABOUT_POD,
                        feedTitle = "aboutlogic",
                        title = "Del Pod",
                        url = "https://aboutlogic.example.org/del",
                        contentType = "audio",
                        entryKind = "podcast_episode",
                    )
                )
                dao.upsertItem(
                    testSimulcastItemRow(
                        id = "ep-del-yt",
                        feedId = FEED_ABOUT_YT,
                        feedTitle = "aboutlogic",
                        title = "Del YT",
                        url = "https://www.youtube.com/watch?v=dele0000001",
                        contentType = "video",
                        entryKind = "video",
                    )
                )
                repo.linkEntries("ep-del-pod", "ep-del-yt", EntryLinkOrigin.MANUAL)
                val delState = requireNotNull(dao.getEntryStateById("ep-del-pod"))
                dao.upsertEntryState(delState.copy(inboxState = "deleted"))

                // 4. Merged entry -> excluded
                dao.upsertItem(
                    testSimulcastItemRow(
                        id = "ep-mrg-pod",
                        feedId = FEED_ABOUT_POD,
                        feedTitle = "aboutlogic",
                        title = "Merged Pod",
                        url = "https://aboutlogic.example.org/mrg",
                        contentType = "audio",
                        entryKind = "podcast_episode",
                    )
                )
                dao.upsertItem(
                    testSimulcastItemRow(
                        id = "ep-mrg-yt",
                        feedId = FEED_ABOUT_YT,
                        feedTitle = "aboutlogic",
                        title = "Merged YT",
                        url = "https://www.youtube.com/watch?v=merg0000001",
                        contentType = "video",
                        entryKind = "video",
                    )
                )
                repo.linkEntries("ep-mrg-pod", "ep-mrg-yt", EntryLinkOrigin.MANUAL)
                val mrgEntry = requireNotNull(dao.getEntryById("ep-mrg-pod"))
                dao.upsertEntry(mrgEntry.copy(mergedIntoId = "ep-live-pod"))

                // 5. Non-feed Want / Starred collections only -> excluded
                dao.upsertItem(
                    testSimulcastItemRow(
                        id = "ep-want-only",
                        feedId = null,
                        feedTitle = "Saved",
                        title = "Manual Want Article",
                        url = "https://manual.example.org/want",
                        contentType = "article",
                        entryKind = "article",
                        inboxState = "none",
                    )
                )
                dao.upsertCollectionEntry(
                    CollectionEntryEntity(
                        collectionId = WANT_TO_READ_COLLECTION_ID,
                        entryId = "ep-want-only",
                        addedAt = "2026-12-01T12:00:00Z",
                    )
                )
                dao.upsertCollectionEntry(
                    CollectionEntryEntity(
                        collectionId = STARRED_COLLECTION_ID,
                        entryId = "ep-want-only",
                        addedAt = "2026-12-01T12:00:00Z",
                    )
                )
                repo.linkEntries("ep-want-only", "ep-live-yt", EntryLinkOrigin.MANUAL)

                val counts = dao.countObservedCrossFeedEntryLinks()
                assertEquals(1, counts.size)
                assertEquals(1, counts.single().linkCount)

                // 6. Merging the feed's collection entry excludes its observed cross-links too.
                val podFeedEntry = requireNotNull(dao.getEntryById(FEED_ABOUT_POD))
                dao.upsertEntry(podFeedEntry.copy(mergedIntoId = FEED_BTB_POD))
                assertTrue(dao.countObservedCrossFeedEntryLinks().isEmpty())
            }
        }

    @Test
    fun `runSimulcastScanWithFallback propagates 401 and 409, falls back on 404 and IO, and formats syncWarning`() =
        runTest {
            val endpoint = AuthorizedServerEndpoint("http://127.0.0.1:8080", "tok-123")
            val localFallbackCalls = AtomicInteger(0)
            val localAuto: suspend (List<FeedItem>) -> LocalAutoFeedLinkResult = {
                localFallbackCalls.incrementAndGet()
                LocalAutoFeedLinkResult(createdCount = 1, remainingSuggestionCount = 2)
            }

            // 1. Success: calls syncPeerStateOnly twice (pre + post) and surfaces postSync warning
            val syncCalls = AtomicInteger(0)
            val successBridge =
                FakeSimulcastScanBridge(
                    endpoint = endpoint,
                    onSyncPeerStateOnly = {
                        if (syncCalls.incrementAndGet() == 1) {
                            Result.success(0)
                        } else {
                            Result.failure(IOException("wifi dropped"))
                        }
                    },
                    onScan = {
                        SimulcastScanReportDto(
                            feedsScanned = 4,
                            feedLinksCreated = 1,
                            entryLinksCreated = 3,
                            suggestedFeedLinks = listOf(JsonPrimitive("s1")),
                        )
                    },
                )
            val okOutcome = runSimulcastScanWithFallback(emptyList(), successBridge, localAuto)
            assertTrue(okOutcome.usedServer)
            assertEquals(2, syncCalls.get())
            assertEquals(1, okOutcome.feedLinksCreated)
            assertEquals(3, okOutcome.entryLinksCreated)
            assertEquals("wifi dropped", okOutcome.syncWarning)
            assertEquals(
                "Linked 1 feed pair and 3 entry pairs · sync pending — refresh to pull",
                formatSimulcastScanMessage(okOutcome),
            )
            assertEquals(0, localFallbackCalls.get())

            // 2. 401 auth error: records auth failure and rethrows without local fallback
            val authErr =
                ProblemDetailsException(
                    statusCode = 401,
                    title = "Unauthorized",
                    detail = "Token revoked",
                    problemType = RocheProblemTypes.TOKEN_INVALID,
                )
            val authBridge =
                FakeSimulcastScanBridge(endpoint = endpoint, onScan = { throw authErr })
            assertSuspendThrows<ProblemDetailsException> {
                runSimulcastScanWithFallback(emptyList(), authBridge, localAuto)
            }
            assertEquals(1, authBridge.authFailures.get())
            assertEquals(0, authBridge.transportFailures.get())
            assertEquals(0, localFallbackCalls.get())
            assertEquals(
                "Device token revoked or expired — re-pair in Settings",
                formatSimulcastError(authErr),
            )

            // 3. 409 Conflict (scan already running) and 500 server error: rethrow without fallback
            val conflictErr =
                ProblemDetailsException(
                    statusCode = 409,
                    title = "Conflict",
                    detail = "A simulcast scan is already running",
                    problemType = RocheProblemTypes.CONFLICT,
                )
            val conflictBridge =
                FakeSimulcastScanBridge(endpoint = endpoint, onScan = { throw conflictErr })
            assertSuspendThrows<ProblemDetailsException> {
                runSimulcastScanWithFallback(emptyList(), conflictBridge, localAuto)
            }
            assertEquals(0, localFallbackCalls.get())

            val server500Bridge =
                FakeSimulcastScanBridge(
                    endpoint = endpoint,
                    onScan = { throw HttpStatusException(500, "Internal Server Error") },
                )
            assertSuspendThrows<HttpStatusException> {
                runSimulcastScanWithFallback(emptyList(), server500Bridge, localAuto)
            }
            assertEquals(0, localFallbackCalls.get())

            // 4. 404 legacy server (null report) and IOException / 503 -> fall back cleanly
            val legacyBridge = FakeSimulcastScanBridge(endpoint = endpoint, onScan = { null })
            val legacyOutcome = runSimulcastScanWithFallback(emptyList(), legacyBridge, localAuto)
            assertFalse(legacyOutcome.usedServer)
            assertEquals(1, legacyOutcome.feedLinksCreated)
            assertEquals(2, legacyOutcome.suggestedCount)
            assertEquals(1, localFallbackCalls.get())

            val ioBridge =
                FakeSimulcastScanBridge(
                    endpoint = endpoint,
                    onScan = { throw IOException("timeout") },
                )
            val ioOutcome = runSimulcastScanWithFallback(emptyList(), ioBridge, localAuto)
            assertFalse(ioOutcome.usedServer)
            assertEquals(1, ioBridge.transportFailures.get())
            assertEquals(2, localFallbackCalls.get())
            assertFalse(isSimulcastScanFallbackFailure(HttpStatusException(403, "Forbidden")))
            assertTrue(
                isSimulcastScanFallbackFailure(HttpStatusException(503, "Service Unavailable"))
            )
            assertEquals(
                "Offline scan · 2 suggestions ready",
                formatSimulcastScanMessage(
                    SimulcastScanOutcome(
                        usedServer = false,
                        feedLinksCreated = 0,
                        entryLinksCreated = 0,
                        suggestedCount = 2,
                    )
                ),
            )
        }

    @Test
    fun `RocheServerApi scanSimulcasts parses scan report and returns null on 404`() = runTest {
        var lastRequest: HttpRequest? = null
        val okTransport =
            object : HttpTransport {
                override suspend fun execute(request: HttpRequest): HttpResponse {
                    lastRequest = request
                    return HttpResponse(
                        statusCode = 200,
                        body =
                            """{"dry_run":false,"feeds_scanned":8,"feed_links_created":2,"entry_links_created":5,"proposed_feed_links":[],"suggested_feed_links":[{"feed_a_id":"a","feed_b_id":"b"}],"proposed_entry_links":[]}""",
                    )
                }

                override suspend fun streamToFile(
                    request: HttpRequest,
                    targetFile: File,
                    maxBytes: Long,
                ): Boolean = false
            }
        val api = RocheServerApi(transport = okTransport)
        val report = api.scanSimulcasts("http://127.0.0.1:8080", "tok-123")
        assertNotNull(report)
        assertEquals("POST", lastRequest?.method)
        assertEquals("http://127.0.0.1:8080/api/v1/simulcast/scan", lastRequest?.url)
        assertEquals(8, report!!.feedsScanned)
        assertEquals(2, report.feedLinksCreated)
        assertEquals(5, report.entryLinksCreated)
        assertEquals(1, report.suggestedFeedLinks.size)

        val notFoundApi =
            RocheServerApi(
                transport =
                    object : HttpTransport {
                        override suspend fun execute(request: HttpRequest): HttpResponse =
                            HttpResponse(statusCode = 404, body = "")

                        override suspend fun streamToFile(
                            request: HttpRequest,
                            targetFile: File,
                            maxBytes: Long,
                        ): Boolean = false
                    }
            )
        assertNull(notFoundApi.scanSimulcasts("http://127.0.0.1:8080", "tok-123"))
    }

    private suspend fun seedDiscoveryFeedCatalog(dao: RocheDao): List<FeedItem> {
        val rows =
            listOf(
                FeedRow(
                    id = FEED_ABOUT_POD,
                    title = "aboutlogic",
                    url = "https://feeds.example.org/aboutlogic.xml",
                    siteUrl = "https://www.youtube.com/@aboutlogic",
                    feedType = FeedType.PODCAST.wireValue,
                ),
                FeedRow(
                    id = FEED_ABOUT_YT,
                    title = "aboutlogic",
                    url =
                        "https://www.youtube.com/feeds/videos.xml?channel_id=UC1234567890123456789012",
                    siteUrl = null,
                    feedType = FeedType.YOUTUBE.wireValue,
                ),
                FeedRow(
                    id = FEED_BTB_POD,
                    title = "Behind the Bastards",
                    url = "https://feeds.megaphone.fm/behindthebastards",
                    siteUrl = "https://www.iheart.com/podcast/behind-the-bastards/",
                    feedType = FeedType.PODCAST.wireValue,
                ),
                FeedRow(
                    id = FEED_BTB_YT,
                    title = "Behind the Bastards",
                    url =
                        "https://www.youtube.com/feeds/videos.xml?channel_id=UC2234567890123456789012",
                    siteUrl = null,
                    feedType = FeedType.YOUTUBE.wireValue,
                ),
                FeedRow(
                    id = FEED_QUANTA_RSS,
                    title = "Quanta Magazine",
                    url = "https://www.quantamagazine.org/feed/",
                    siteUrl = "https://www.quantamagazine.org/",
                    feedType = FeedType.RSS.wireValue,
                ),
                FeedRow(
                    id = FEED_JOY_POD,
                    title = "The Joy of Why",
                    url = "https://feeds.simplecast.com/joy-of-why",
                    siteUrl = "https://www.quantamagazine.org/tag/the-joy-of-why/",
                    feedType = FeedType.PODCAST.wireValue,
                ),
                FeedRow(
                    id = FEED_3B1B_YT,
                    title = "3Blue1Brown",
                    url =
                        "https://www.youtube.com/feeds/videos.xml?channel_id=UC3234567890123456789012",
                    siteUrl = null,
                    feedType = FeedType.YOUTUBE.wireValue,
                ),
                FeedRow(
                    id = FEED_3B1B_POD,
                    title = "The 3b1b Podcast",
                    url = "https://feeds.simplecast.com/3b1b",
                    siteUrl = "https://www.3blue1brown.com/",
                    feedType = FeedType.PODCAST.wireValue,
                ),
            )
        rows.forEach { dao.upsertFeed(it) }
        return rows.map { it.toDomainFeedItem(unreadCount = 0) }
    }

    private suspend fun withDiscoveryDb(
        block: suspend (RocheDatabase, SimulcastRepository, AtomicInteger) -> Unit
    ) {
        val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val db =
            Room.inMemoryDatabaseBuilder<RocheDatabase>()
                .setDriver(ConfiguredBundledSQLiteDriver())
                .setQueryCoroutineContext(roomScope.coroutineContext)
                .addCallback(RocheDatabase.schemaCallback())
                .build()
        val mutations = AtomicInteger(0)
        val repo =
            SimulcastRepository(
                database = db,
                localPeerIdProvider = { "android-peer-1" },
                mutationNotifier = LocalMutationNotifier { mutations.incrementAndGet() },
            )
        try {
            block(db, repo, mutations)
        } finally {
            db.close()
            runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
        }
    }

    private companion object {
        private const val FEED_ABOUT_POD = "feed-about-pod"
        private const val FEED_ABOUT_YT = "feed-about-yt"
        private const val FEED_BTB_POD = "feed-btb-pod"
        private const val FEED_BTB_YT = "feed-btb-yt"
        private const val FEED_QUANTA_RSS = "feed-quanta-rss"
        private const val FEED_JOY_POD = "feed-joy-pod"
        private const val FEED_3B1B_YT = "feed-3b1b-yt"
        private const val FEED_3B1B_POD = "feed-3b1b-pod"
    }
}

private class FakeSimulcastScanBridge(
    private val endpoint: AuthorizedServerEndpoint?,
    private val onSyncPeerStateOnly: suspend () -> Result<Int> = { Result.success(0) },
    private val onScan: suspend () -> SimulcastScanReportDto?,
) : SimulcastScanServerBridge {
    val authFailures = AtomicInteger(0)
    val transportFailures = AtomicInteger(0)

    override suspend fun resolveEndpointIfAvailable(): AuthorizedServerEndpoint? = endpoint

    override suspend fun syncPeerStateOnly(): Result<Int> = onSyncPeerStateOnly()

    override suspend fun scanSimulcasts(
        serverUrl: String,
        token: String,
    ): SimulcastScanReportDto? = onScan()

    override suspend fun recordAuthFailure(error: Throwable) {
        authFailures.incrementAndGet()
    }

    override fun recordTransportFailure() {
        transportFailures.incrementAndGet()
    }
}

private suspend inline fun <reified T : Throwable> assertSuspendThrows(
    crossinline block: suspend () -> Unit
): T {
    val err = runSuspendCatching { block() }.exceptionOrNull()
    if (err is T) return err
    throw AssertionError("Expected ${T::class.simpleName} to be thrown, got $err", err)
}
