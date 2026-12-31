package com.grayvines.roche.data

import com.grayvines.roche.core.FoundInSource
import com.grayvines.roche.core.ResolvedFoundInLink
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.buildFoundInSource
import com.grayvines.roche.core.extractFoundInSources
import com.grayvines.roche.core.mergeFoundInIntoMetadata
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.EntryLinkEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RebroadcastLinkEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.local.upsertRebroadcastLink
import com.grayvines.roche.model.ConsumptionStatus
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderFoundInHardeningTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `reader and context loaders read raw metadataJson aggregate group dedup and refresh title`() =
        runTest {
            val env =
                TestRocheEnv(
                    tempDir,
                    dispatchers = testDispatchers(UnconfinedTestDispatcher(testScheduler)),
                )
            try {
                val dao = env.database.dao()
                env.repository.catalog.ensureSystemSeeded()
                seedLiveArticle(dao, id = "src-live", title = "Updated Live Source Title")
                dao.upsertEntry(
                    EntryEntity(
                        id = "src-merged",
                        kind = "article",
                        title = "Old Merged Source",
                        url = "https://example.com/src-merged",
                        mergedIntoId = "src-live",
                        createdAt = TS,
                        updatedAt = TS,
                    )
                )
                seedLiveArticle(
                    dao,
                    id = "ed-old",
                    title = "Article Edition 1",
                    publishedAt = TS_OLDER,
                )
                seedLiveArticle(dao, id = "ed-new", title = "Article Edition 2", publishedAt = TS)
                seedLiveArticle(dao, id = "sim-sib", title = "Simulcast Podcast")
                attachFoundInRaw(
                    dao,
                    "ed-old",
                    FoundInSource(entryId = "src-live", title = "Stale Snapshot", savedAt = TS),
                )
                attachFoundInRaw(
                    dao,
                    "sim-sib",
                    FoundInSource(
                        entryId = "src-merged",
                        title = "Merged Snapshot",
                        url = "https://example.com/src-live",
                        sourceName = "Origin Blog",
                    ),
                )
                // Self-reference to group sibling must be excluded!
                attachFoundInRaw(
                    dao,
                    "ed-new",
                    FoundInSource(entryId = "sim-sib", title = "Simulcast Podcast"),
                )
                dao.upsertRebroadcastLink(
                    RebroadcastLinkEntity(
                        originalEntryId = "ed-old",
                        rebroadcastEntryId = "ed-new",
                        status = "linked",
                        hasUpdates = false,
                        createdAt = TS,
                        updatedAt = TS,
                    )
                )
                dao.upsertEntryLink(
                    EntryLinkEntity(
                        entryAId = "ed-new",
                        entryBId = "sim-sib",
                        status = "linked",
                        origin = "manual",
                        createdAt = TS,
                        updatedAt = TS,
                    )
                )

                val readerData =
                    loadReaderDomainDataFromDao(
                        dao = dao,
                        recentEntries = RecentEntryCache(),
                        targetSpec = ReaderTargetSpec(readerEntryId = "ed-old"),
                        selectedFeedId = null,
                    )
                val readerLinks = readerData.foundInLinksByEntryId["ed-new"].orEmpty()
                assertEquals(1, readerLinks.size)
                assertEquals("src-live", readerLinks[0].targetEntryId)
                assertEquals("Updated Live Source Title", readerLinks[0].source.title)
                assertEquals("Origin Blog", readerLinks[0].source.sourceName)
                assertEquals(readerLinks, readerData.foundInLinksByEntryId["ed-old"])

                val contextData =
                    loadEntryContextModalDataFromDao(
                        dao = dao,
                        recentEntries = RecentEntryCache(),
                        entryId = "ed-new",
                    )
                val contextLinks = contextData.foundInLinks.orEmpty()
                assertEquals(1, contextLinks.size)
                assertEquals("src-live", contextLinks[0].targetEntryId)
                assertEquals("Updated Live Source Title", contextLinks[0].source.title)
            } finally {
                env.close()
            }
        }

    @Test
    fun `reader loader maps group with only filtered self-ref to non-null emptyList`() = runTest {
        val env =
            TestRocheEnv(
                tempDir,
                dispatchers = testDispatchers(UnconfinedTestDispatcher(testScheduler)),
            )
        try {
            val dao = env.database.dao()
            env.repository.catalog.ensureSystemSeeded()
            seedLiveArticle(dao, id = "self-ed-1", title = "Edition 1", publishedAt = TS_OLDER)
            seedLiveArticle(dao, id = "self-ed-2", title = "Edition 2", publishedAt = TS)
            seedLiveArticle(dao, id = "self-sib", title = "Simulcast Counterpart")
            attachFoundInRaw(
                dao,
                "self-ed-2",
                FoundInSource(entryId = "self-sib", title = "Simulcast Counterpart"),
            )
            dao.upsertRebroadcastLink(
                RebroadcastLinkEntity(
                    originalEntryId = "self-ed-1",
                    rebroadcastEntryId = "self-ed-2",
                    status = "linked",
                    hasUpdates = false,
                    createdAt = TS,
                    updatedAt = TS,
                )
            )
            dao.upsertEntryLink(
                EntryLinkEntity(
                    entryAId = "self-ed-2",
                    entryBId = "self-sib",
                    status = "linked",
                    origin = "manual",
                    createdAt = TS,
                    updatedAt = TS,
                )
            )

            val readerData =
                loadReaderDomainDataFromDao(
                    dao = dao,
                    recentEntries = RecentEntryCache(),
                    targetSpec = ReaderTargetSpec(readerEntryId = "self-ed-1"),
                    selectedFeedId = null,
                )
            assertEquals(
                emptyList<ResolvedFoundInLink>(),
                readerData.foundInLinksByEntryId["self-ed-2"],
            )
            assertEquals(
                emptyList<ResolvedFoundInLink>(),
                readerData.foundInLinksByEntryId["self-ed-1"],
            )
        } finally {
            env.close()
        }
    }

    @Test
    fun `shared URL ambiguity rejects lookup resave mutation and URL-only provenance resolution`() =
        runTest {
            val env =
                TestRocheEnv(
                    tempDir,
                    dispatchers = testDispatchers(UnconfinedTestDispatcher(testScheduler)),
                )
            try {
                val dao = env.database.dao()
                env.repository.catalog.ensureSystemSeeded()
                dao.upsertFeed(
                    FeedRow(
                        id = "pod-feed",
                        title = "Shared Link Podcast",
                        url = "https://pod.example.com/rss.xml",
                        siteUrl = "https://pod.example.com",
                        feedType = "podcast",
                        isActive = true,
                        showInInbox = true,
                    )
                )
                val sharedUrl = "https://pod.example.com/"
                seedPodcastEpisode(dao, id = "ep-1", feedId = "pod-feed", url = sharedUrl)
                seedPodcastEpisode(dao, id = "ep-2", feedId = "pod-feed", url = sharedUrl)

                assertNull(env.repository.feeds.lookupUrlInLibrary(sharedUrl))
                assertNull(
                    env.repository.feeds.resolveFoundInTargetEntryId(
                        FoundInSource(entryId = null, title = "Podcast Home", url = sharedUrl)
                    )
                )

                val saved =
                    env.repository.feeds.addUrlToWantToRead(
                        inputUrl = sharedUrl,
                        titleOverride = null,
                        foundIn = FoundInSource(entryId = "origin", title = "Origin"),
                    )
                assertTrue(saved.wasNewlyInserted)
                assertNotEquals("ep-1", saved.entryId)
                assertNotEquals("ep-2", saved.entryId)
                assertTrue(extractFoundInSources(dao.getEntryById("ep-1")?.metadataJson).isEmpty())
            } finally {
                env.close()
            }
        }

    @Test
    fun `non-live catalog works deleted-history shells and thumbnail-only rows are excluded`() =
        runTest {
            val env =
                TestRocheEnv(
                    tempDir,
                    dispatchers = testDispatchers(UnconfinedTestDispatcher(testScheduler)),
                )
            try {
                val dao = env.database.dao()
                env.repository.catalog.ensureSystemSeeded()

                // Non-live Book catalog work (no entry_content, inbox_state = none).
                dao.upsertEntry(
                    EntryEntity(
                        id = "book-1",
                        kind = "book",
                        title = "DDIA",
                        url = "https://example.com/ddia",
                        createdAt = TS,
                        updatedAt = TS,
                    )
                )
                assertNull(env.repository.feeds.lookupUrlInLibrary("https://example.com/ddia"))
                assertNull(
                    env.repository.feeds.attachFoundInProvenance(
                        entryId = "book-1",
                        foundIn = FoundInSource(entryId = "src", title = "Src"),
                        addToQueue = true,
                    )
                )

                // Deleted-history shell (consumption_log present, inboxState = deleted).
                dao.upsertEntry(
                    EntryEntity(
                        id = "deleted-hist-1",
                        kind = "article",
                        title = "Old Read Article",
                        url = "https://example.com/old-read",
                        createdAt = TS,
                        updatedAt = TS,
                    )
                )
                dao.upsertEntryState(
                    EntryStateEntity(
                        entryId = "deleted-hist-1",
                        inboxState = "deleted",
                        updatedAt = TS,
                    )
                )
                dao.upsertConsumptionLog(
                    ConsumptionLogEntity(
                        id = "log-del-1",
                        entryId = "deleted-hist-1",
                        ts = TS,
                        status = "consumed",
                        createdAt = TS,
                    )
                )
                assertNull(env.repository.feeds.lookupUrlInLibrary("https://example.com/old-read"))
                assertNull(
                    env.repository.feeds.attachFoundInProvenance(
                        entryId = "deleted-hist-1",
                        foundIn = FoundInSource(entryId = "src", title = "Src"),
                        addToQueue = true,
                    )
                )

                // Thumbnail-only entry (no url, no prose/audio/video/pdf).
                dao.upsertEntry(
                    EntryEntity(
                        id = "thumb-only-1",
                        kind = "article",
                        title = "Thumbnail Only",
                        url = null,
                        createdAt = TS,
                        updatedAt = TS,
                    )
                )
                dao.upsertEntryContent(
                    EntryContentEntity(entryId = "thumb-only-1", thumbnailMediaId = "media-1")
                )
                assertNull(
                    env.repository.feeds.resolveFoundInTargetEntryId(
                        FoundInSource(entryId = "thumb-only-1", title = "Thumbnail Only")
                    )
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun `private credentialed untitled feed URL never leaks into lookup feedTitle or sourceName`() =
        runTest {
            val env =
                TestRocheEnv(
                    tempDir,
                    dispatchers = testDispatchers(UnconfinedTestDispatcher(testScheduler)),
                )
            try {
                val dao = env.database.dao()
                env.repository.catalog.ensureSystemSeeded()
                val secretFeedUrl = "https://alice:s3cr3t@private.example.com/feed.xml?token=xyz"
                dao.upsertEntry(
                    EntryEntity(
                        id = "priv-feed",
                        kind = "publication",
                        title = secretFeedUrl,
                        url = secretFeedUrl,
                        createdAt = TS,
                        updatedAt = TS,
                    )
                )
                dao.upsertFeedSource(
                    FeedSourceEntity(
                        collectionId = "priv-feed",
                        feedUrl = secretFeedUrl,
                        feedTitle = null,
                        sourceType = "rss",
                    )
                )
                seedLiveArticle(
                    dao = dao,
                    id = "priv-post",
                    title = "Private Dispatch",
                    url = "https://public.example.com/dispatch",
                    feedId = "priv-feed",
                    feedTitle = secretFeedUrl,
                )

                val match =
                    env.repository.feeds.lookupUrlInLibrary("https://public.example.com/dispatch")
                assertNotNull(match)
                assertNull(match?.feedTitle)

                val built =
                    buildFoundInSource(
                        entryId = "priv-post",
                        title = "Private Dispatch",
                        url = "https://public.example.com/dispatch",
                        sourceName = secretFeedUrl,
                    )
                assertNotNull(built)
                assertNull(built?.sourceName)
            } finally {
                env.close()
            }
        }

    @Test
    fun `re-queueing dismissed manual item clears readAt and stays undismissed after queue removal`() =
        runTest {
            val env =
                TestRocheEnv(
                    tempDir,
                    dispatchers = testDispatchers(UnconfinedTestDispatcher(testScheduler)),
                )
            try {
                val dao = env.database.dao()
                env.repository.catalog.ensureSystemSeeded()
                seedLiveArticle(
                    dao = dao,
                    id = "manual-dismissed",
                    title = "Manual Dismissed",
                    url = "https://example.com/manual-dismissed",
                    inboxState = "none",
                )
                dao.upsertEntryState(
                    EntryStateEntity(
                        entryId = "manual-dismissed",
                        inboxState = "none",
                        readAt = TS,
                        updatedAt = TS,
                    )
                )
                val before =
                    env.repository.feeds.lookupUrlInLibrary("https://example.com/manual-dismissed")
                assertTrue(before?.isDismissed == true)
                assertFalse(before?.inInbox == true)

                val origin = FoundInSource(entryId = "origin-a", title = "Origin A")
                val attached =
                    env.repository.feeds.attachFoundInProvenance(
                        entryId = "manual-dismissed",
                        foundIn = origin,
                        addToQueue = true,
                    )
                assertTrue(attached?.addedToQueue == true)
                assertNull(dao.getEntryStateById("manual-dismissed")?.readAt)

                // After removing from Want queue, item stays un-dismissed!
                env.repository.catalog.removeCollectionEntry(
                    WANT_TO_READ_COLLECTION_ID,
                    "manual-dismissed",
                )
                val afterRemove =
                    env.repository.feeds.lookupUrlInLibrary("https://example.com/manual-dismissed")
                assertFalse(afterRemove?.isDismissed == true)
                assertFalse(afterRemove?.inQueue == true)
            } finally {
                env.close()
            }
        }

    @Test
    fun `secondary arxiv self-ref versioned arxiv lookup inInbox classification and hardened undo`() =
        runTest {
            val env =
                TestRocheEnv(
                    tempDir,
                    dispatchers = testDispatchers(UnconfinedTestDispatcher(testScheduler)),
                )
            try {
                val dao = env.database.dao()
                env.repository.catalog.ensureSystemSeeded()

                // Versioned arXiv lookup + secondary arxiv self-ref guard + lazy HLC.
                seedLiveArticle(
                    dao = dao,
                    id = "paper-1",
                    title = "Systems Paper",
                    url = "https://example.com/paper-mirror",
                )
                dao.upsertEntryIdentifier(
                    EntryIdentifierEntity(
                        entryId = "paper-1",
                        scheme = "arxiv",
                        value = "2401.12345v1",
                    )
                )
                val arxivLookup =
                    env.repository.feeds.lookupUrlInLibrary("https://arxiv.org/abs/2401.12345v2")
                assertEquals("paper-1", arxivLookup?.entryId)

                val prevHlc = requireNotNull(dao.getEntryById("paper-1")).hlc
                val selfRes =
                    env.repository.feeds.attachFoundInProvenance(
                        entryId = "paper-1",
                        foundIn =
                            FoundInSource(
                                entryId = null,
                                title = "Self Mirror",
                                url = "https://arxiv.org/pdf/2401.12345v3.pdf",
                            ),
                        addToQueue = false,
                    )
                assertFalse(selfRes?.provenanceUpdated == true)
                assertEquals(prevHlc, dao.getEntryById("paper-1")?.hlc)

                // inInbox classification: non-feed unread, rebroadcast-shadowed,
                // simulcast-dismissed.
                seedLiveArticle(
                    dao = dao,
                    id = "manual-unread",
                    title = "Manual Unread",
                    url = "https://example.com/manual-unread",
                    inboxState = "unread",
                )
                assertFalse(
                    env.repository.feeds
                        .lookupUrlInLibrary("https://example.com/manual-unread")
                        ?.inInbox == true
                )

                dao.upsertFeed(
                    FeedRow(
                        id = "f-news",
                        title = "News Feed",
                        url = "https://news.example.com/rss",
                        siteUrl = "https://news.example.com",
                        feedType = "rss",
                        isActive = true,
                        showInInbox = true,
                    )
                )
                seedLiveArticle(
                    dao,
                    id = "reb-orig",
                    title = "Orig",
                    url = "https://news.example.com/orig",
                    feedId = "f-news",
                    feedTitle = "News Feed",
                    inboxState = "unread",
                )
                seedLiveArticle(
                    dao,
                    id = "reb-newer",
                    title = "Newer",
                    url = "https://news.example.com/newer",
                    feedId = "f-news",
                    feedTitle = "News Feed",
                    inboxState = "unread",
                )
                dao.upsertRebroadcastLink(
                    RebroadcastLinkEntity(
                        originalEntryId = "reb-orig",
                        rebroadcastEntryId = "reb-newer",
                        status = "linked",
                        hasUpdates = true,
                        createdAt = TS,
                        updatedAt = TS,
                    )
                )
                assertFalse(
                    env.repository.feeds
                        .lookupUrlInLibrary("https://news.example.com/orig")
                        ?.inInbox == true
                )

                // Simulcast sibling dismissed -> inInbox=false, isDismissed=true.
                seedLiveArticle(
                    dao,
                    id = "sim-a",
                    title = "Sim A",
                    url = "https://news.example.com/sim-a",
                    feedId = "f-news",
                    feedTitle = "News Feed",
                    inboxState = "unread",
                )
                seedLiveArticle(
                    dao,
                    id = "sim-b",
                    title = "Sim B",
                    url = "https://news.example.com/sim-b",
                    feedId = "f-news",
                    feedTitle = "News Feed",
                    inboxState = "dismissed",
                )
                dao.upsertEntryLink(
                    EntryLinkEntity(
                        entryAId = "sim-a",
                        entryBId = "sim-b",
                        status = "linked",
                        origin = "manual",
                        createdAt = TS,
                        updatedAt = TS,
                    )
                )
                val simMatch =
                    env.repository.feeds.lookupUrlInLibrary("https://news.example.com/sim-a")
                assertFalse(simMatch?.inInbox == true)
                assertTrue(simMatch?.isDismissed == true)

                // Hardened undo: newly inserted item that gained a star is detached, NOT deleted!
                val savedNew =
                    env.repository.feeds.addUrlToWantToRead(
                        inputUrl = "https://example.com/starred-before-undo",
                        titleOverride = null,
                    )
                val newId = requireNotNull(savedNew.entryId)
                dao.upsertCollectionEntry(
                    CollectionEntryEntity(
                        collectionId = STARRED_COLLECTION_ID,
                        entryId = newId,
                        position = null,
                        addedAt = TS,
                    )
                )
                val undone =
                    env.repository.feeds.undoInlineLinkQueue(
                        entryId = newId,
                        collectionId = WANT_TO_READ_COLLECTION_ID,
                        wasNewlyInserted = true,
                    )
                assertTrue(undone)
                assertNotNull(dao.getEntryById(newId))
                assertTrue(dao.getWantEntryIdsIn(listOf(newId)).isEmpty())
                assertTrue(dao.getStarredEntryIdsIn(listOf(newId)).isNotEmpty())
                // Confirm finished consumption log stays intact when re-queueing finished entry.
                env.repository.catalog.logExistingEntry("paper-1", ConsumptionStatus.CONSUMED)
                env.repository.feeds.attachFoundInProvenance(
                    entryId = "paper-1",
                    foundIn = FoundInSource(entryId = "other", title = "Other"),
                    addToQueue = true,
                )
                assertTrue(dao.hasConsumedLogForEntry("paper-1"))
            } finally {
                env.close()
            }
        }

    @Test
    fun `simulcast and rebroadcast self-groups reject provenance while distinct shared-url episodes allow it`() =
        runTest {
            val env =
                TestRocheEnv(
                    tempDir,
                    dispatchers = testDispatchers(UnconfinedTestDispatcher(testScheduler)),
                )
            try {
                val dao = env.database.dao()
                env.repository.catalog.ensureSystemSeeded()
                dao.upsertFeed(
                    FeedRow(
                        id = "pod-shared",
                        title = "Shared Show",
                        url = "https://show.example.com/rss.xml",
                        siteUrl = "https://show.example.com",
                        feedType = "podcast",
                        isActive = true,
                        showInInbox = true,
                    )
                )

                // 1) Distinct podcast episodes sharing show homepage URL must NOT be treated as
                //    self-references when attaching provenance or projecting Reader Found-in links!
                val sharedShowUrl = "https://show.example.com/"
                seedPodcastEpisode(
                    dao,
                    id = "shared-ep-1",
                    feedId = "pod-shared",
                    url = sharedShowUrl,
                )
                seedPodcastEpisode(
                    dao,
                    id = "shared-ep-2",
                    feedId = "pod-shared",
                    url = sharedShowUrl,
                )
                dao.upsertEntryIdentifier(
                    EntryIdentifierEntity("url", "https://show.example.com", "shared-ep-2")
                )
                val ep1Origin =
                    FoundInSource(
                        entryId = "shared-ep-1",
                        title = "Episode shared-ep-1",
                        url = sharedShowUrl,
                        sourceName = "Shared Show",
                    )
                val attachedDistinct =
                    env.repository.feeds.attachFoundInProvenance(
                        entryId = "shared-ep-2",
                        foundIn = ep1Origin,
                        addToQueue = false,
                    )
                assertTrue(attachedDistinct?.provenanceUpdated == true)
                assertEquals(
                    listOf("shared-ep-1"),
                    extractFoundInSources(dao.getEntryById("shared-ep-2")?.metadataJson)
                        .mapNotNull { it.entryId },
                )
                val projectedForEp2 =
                    loadReaderDomainDataFromDao(
                            dao = dao,
                            recentEntries = RecentEntryCache(),
                            targetSpec = ReaderTargetSpec(readerEntryId = "shared-ep-2"),
                            selectedFeedId = null,
                        )
                        .foundInLinksByEntryId["shared-ep-2"]
                        .orEmpty()
                assertEquals(listOf("shared-ep-1"), projectedForEp2.map { it.targetEntryId })

                // 2) Simulcast counterparts & rebroadcast editions MUST reject self-group
                //    provenance (both by entryId and by URL-only board source).
                seedLiveArticle(
                    dao,
                    id = "grp-audio",
                    title = "Simulcast Audio",
                    url = "https://pod.example.com/ep-99",
                )
                seedLiveArticle(
                    dao,
                    id = "grp-video",
                    title = "Simulcast Video",
                    url = "https://www.youtube.com/watch?v=abc123XYZ99",
                )
                seedLiveArticle(
                    dao,
                    id = "grp-reb-old",
                    title = "Original Edition",
                    url = "https://pod.example.com/ep-99-orig",
                    publishedAt = TS_OLDER,
                )
                dao.upsertEntryLink(
                    EntryLinkEntity(
                        entryAId = "grp-audio",
                        entryBId = "grp-video",
                        status = "linked",
                        origin = "manual",
                        createdAt = TS,
                        updatedAt = TS,
                    )
                )
                dao.upsertRebroadcastLink(
                    RebroadcastLinkEntity(
                        originalEntryId = "grp-reb-old",
                        rebroadcastEntryId = "grp-audio",
                        status = "linked",
                        hasUpdates = false,
                        createdAt = TS,
                        updatedAt = TS,
                    )
                )

                val simSelf =
                    env.repository.feeds.attachFoundInProvenance(
                        entryId = "grp-video",
                        foundIn =
                            FoundInSource(
                                entryId = "grp-audio",
                                title = "Simulcast Audio",
                                url = "https://pod.example.com/ep-99",
                            ),
                        addToQueue = false,
                    )
                assertFalse(simSelf?.provenanceUpdated == true)
                assertTrue(
                    extractFoundInSources(dao.getEntryById("grp-video")?.metadataJson).isEmpty()
                )

                val rebSelf =
                    env.repository.feeds.attachFoundInProvenance(
                        entryId = "grp-video",
                        foundIn =
                            FoundInSource(
                                entryId = "grp-reb-old",
                                title = "Original Edition",
                                url = "https://pod.example.com/ep-99-orig",
                            ),
                        addToQueue = false,
                    )
                assertFalse(rebSelf?.provenanceUpdated == true)
                assertTrue(
                    extractFoundInSources(dao.getEntryById("grp-video")?.metadataJson).isEmpty()
                )

                // URL-only self-group source (e.g. unpromoted board story pointing at simulcast
                // counterpart URL) is also rejected.
                val urlOnlySimSelf =
                    env.repository.feeds.attachFoundInProvenance(
                        entryId = "grp-audio",
                        foundIn =
                            FoundInSource(
                                entryId = null,
                                title = "YouTube Link",
                                url = "https://youtu.be/abc123XYZ99",
                            ),
                        addToQueue = false,
                    )
                assertFalse(urlOnlySimSelf?.provenanceUpdated == true)
                assertTrue(
                    extractFoundInSources(dao.getEntryById("grp-audio")?.metadataJson).isEmpty()
                )
            } finally {
                env.close()
            }
        }
}

private const val TS = "2026-05-01T00:00:00Z"
private const val TS_OLDER = "2026-04-01T00:00:00Z"

private suspend fun seedLiveArticle(
    dao: RocheDao,
    id: String,
    title: String,
    url: String = "https://example.com/$id",
    feedId: String? = null,
    feedTitle: String = "Saved",
    inboxState: String = "none",
    publishedAt: String = TS,
) {
    dao.upsertItem(
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = feedTitle,
            title = title,
            url = url,
            author = null,
            summary = "Summary $id",
            contentText = "Body $id",
            contentHtml = "<p>Body $id</p>",
            contentType = "article",
            status = if (inboxState == "dismissed") "archived" else "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = publishedAt,
            createdAt = publishedAt,
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
            inboxState = inboxState,
        )
    )
}

private suspend fun seedPodcastEpisode(
    dao: RocheDao,
    id: String,
    feedId: String,
    url: String,
) {
    dao.upsertItem(
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = "Shared Link Podcast",
            title = "Episode $id",
            url = url,
            author = null,
            summary = "Episode summary",
            contentText = "Notes",
            contentHtml = "<p>Notes</p>",
            contentType = "audio",
            entryKind = "podcast_episode",
            audioUrl = "https://pod.example.com/$id.mp3",
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = TS,
            createdAt = TS,
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = "30:00",
            inboxState = "unread",
        )
    )
}

private suspend fun attachFoundInRaw(dao: RocheDao, entryId: String, source: FoundInSource) {
    val entry = requireNotNull(dao.getEntryById(entryId))
    dao.upsertEntryPreservingMatchKey(
        entry.copy(metadataJson = mergeFoundInIntoMetadata(entry.metadataJson, source))
    )
}
