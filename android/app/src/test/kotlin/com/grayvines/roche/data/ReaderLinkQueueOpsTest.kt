package com.grayvines.roche.data

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.core.FoundInSource
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.extractFoundInSources
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.UndoActionKind
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderLinkQueueOpsTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `lookup excludes non-content feed homepages and matches inbox finished dismissed starred`() =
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
                        id = "feed-blog",
                        title = "Dan Luu",
                        url = "https://danluu.com/atom.xml",
                        siteUrl = "https://danluu.com/",
                        feedType = "rss",
                        isActive = true,
                        showInInbox = true,
                    )
                )
                // Also ensure publication entity has homepage url directly.
                val pubEntry = dao.getEntryById("feed-blog")!!
                dao.upsertEntry(pubEntry.copy(url = "https://danluu.com/"))

                // Tapping subscribed blog homepage must NOT falsely match the feed entity.
                assertNull(env.repository.feeds.lookupUrlInLibrary("https://danluu.com/"))

                // Insert an unread inbox article from that feed.
                dao.upsertItem(
                    InboxItemRow(
                        id = "article-1",
                        feedId = "feed-blog",
                        feedTitle = "Dan Luu",
                        title = "Computer Latency",
                        url = "https://danluu.com/input-lag/",
                        author = "Dan Luu",
                        summary = "Latency tests",
                        contentText = "Body",
                        contentHtml = "<p>Body</p>",
                        contentType = "article",
                        status = "unread",
                        isFavorite = true,
                        isCachedOffline = false,
                        publishedAt = "2026-05-01T00:00:00Z",
                        createdAt = "2026-05-01T00:00:00Z",
                        readProgress = 0.0,
                        thumbnailMediaId = null,
                        duration = null,
                        inboxState = "unread",
                    )
                )

                val inboxMatch =
                    env.repository.feeds.lookupUrlInLibrary(
                        "http://www.danluu.com/input-lag?utm_source=rss#top"
                    )
                assertNotNull(inboxMatch)
                assertEquals("article-1", inboxMatch?.entryId)
                assertEquals("Dan Luu", inboxMatch?.feedTitle)
                assertTrue(inboxMatch?.inInbox == true)
                assertTrue(inboxMatch?.isStarred == true)
                assertFalse(inboxMatch?.inQueue == true)
                assertFalse(inboxMatch?.isFinished == true)
                assertFalse(inboxMatch?.isDismissed == true)

                // Mark dismissed and confirm lookup reflects dismissed.
                env.repository.inbox.setArchiveStateWithSnapshot("article-1", archived = true)
                val dismissedMatch =
                    env.repository.feeds.lookupUrlInLibrary("https://danluu.com/input-lag/")
                assertTrue(dismissedMatch?.isDismissed == true)
                assertFalse(dismissedMatch?.inInbox == true)

                // Mark finished and confirm lookup reflects finished.
                env.repository.catalog.logExistingEntry("article-1", ConsumptionStatus.CONSUMED)
                val finishedMatch =
                    env.repository.feeds.lookupUrlInLibrary("https://danluu.com/input-lag/")
                assertTrue(finishedMatch?.isFinished == true)
            } finally {
                env.close()
            }
        }

    @Test
    fun `lookup resolves arxiv pdf-abs youtube short links and merged entries`() = runTest {
        val env =
            TestRocheEnv(
                tempDir,
                dispatchers = testDispatchers(UnconfinedTestDispatcher(testScheduler)),
            )
        try {
            val dao = env.database.dao()
            env.repository.catalog.ensureSystemSeeded()

            // arXiv paper saved via /abs/
            val arxivSaved =
                env.repository.feeds.addUrlToWantToRead(
                    inputUrl = "https://arxiv.org/abs/2301.07041v1",
                    titleOverride = "Attention Paper",
                )
            val arxivMatch =
                env.repository.feeds.lookupUrlInLibrary("https://arxiv.org/pdf/2301.07041v2.pdf")
            assertNotNull(arxivMatch)
            assertEquals(arxivSaved.entryId, arxivMatch?.entryId)
            assertTrue(arxivMatch?.inQueue == true)

            // YouTube video saved via watch URL, looked up via youtu.be short URL.
            val ytSaved =
                env.repository.feeds.addUrlToWantToRead(
                    inputUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                    titleOverride = "Demo Video",
                )
            val ytMatch =
                env.repository.feeds.lookupUrlInLibrary("https://youtu.be/dQw4w9WgXcQ?t=42")
            assertNotNull(ytMatch)
            assertEquals(ytSaved.entryId, ytMatch?.entryId)
            assertEquals(EntryKind.VIDEO, ytMatch?.entryKind)
            assertTrue(ytMatch?.inQueue == true)

            // Merged entry redirects to canonical live reader entry.
            dao.upsertItem(
                InboxItemRow(
                    id = "canon-entry",
                    feedId = null,
                    feedTitle = "Saved",
                    title = "Canonical Article",
                    url = "https://example.com/canonical",
                    author = null,
                    summary = "Canonical summary",
                    contentText = "Canonical body",
                    contentHtml = "<p>Canonical body</p>",
                    contentType = "article",
                    status = "unread",
                    isFavorite = false,
                    isCachedOffline = false,
                    publishedAt = "2026-01-01T00:00:00Z",
                    createdAt = "2026-01-01T00:00:00Z",
                    readProgress = 0.0,
                    thumbnailMediaId = null,
                    duration = null,
                    inboxState = "none",
                )
            )
            dao.upsertEntry(
                EntryEntity(
                    id = "dup-entry",
                    kind = "article",
                    title = "Duplicate Article",
                    url = "https://example.com/old-alias",
                    mergedIntoId = "canon-entry",
                    createdAt = "2026-01-01T00:00:00Z",
                    updatedAt = "2026-01-01T00:00:00Z",
                )
            )
            val mergedMatch =
                env.repository.feeds.lookupUrlInLibrary("https://example.com/old-alias")
            assertNotNull(mergedMatch)
            assertEquals("canon-entry", mergedMatch?.entryId)
            assertEquals("Canonical Article", mergedMatch?.title)
        } finally {
            env.close()
        }
    }

    @Test
    fun `saveWantToReadUrl merges found_in on insert and resave skips self-ref and marks dirty`() =
        runTest {
            val env =
                TestRocheEnv(
                    tempDir,
                    dispatchers = testDispatchers(UnconfinedTestDispatcher(testScheduler)),
                )
            try {
                val dao = env.database.dao()
                val sourceA =
                    FoundInSource(
                        entryId = "source-a",
                        title = "Source Article A",
                        url = "https://example.com/source-a",
                        sourceName = "Blog A",
                    )
                val sourceB =
                    FoundInSource(
                        entryId = "source-b",
                        title = "Source Article B",
                        url = "https://example.com/source-b",
                    )

                val saved1 =
                    env.repository.feeds.addUrlToWantToRead(
                        inputUrl = "https://example.com/target-post",
                        titleOverride = null,
                        foundIn = sourceA,
                    )
                assertTrue(saved1.wasNewlyInserted)
                val saved1Id = requireNotNull(saved1.entryId)
                assertEquals(WANT_TO_READ_COLLECTION_ID, saved1.queueCollectionId)

                val entryAfter1 = requireNotNull(dao.getEntryById(saved1Id))
                assertTrue(entryAfter1.isLocalDirty)
                assertTrue(entryAfter1.hlc.isNotBlank())
                val sources1 = extractFoundInSources(entryAfter1.metadataJson)
                assertEquals(1, sources1.size)
                assertEquals("source-a", sources1[0].entryId)
                assertNotNull(sources1[0].savedAt)

                // Resave same URL from sourceB merges both sources.
                val saved2 =
                    env.repository.feeds.addUrlToWantToRead(
                        inputUrl = "https://example.com/target-post",
                        titleOverride = null,
                        foundIn = sourceB,
                    )
                assertFalse(saved2.wasNewlyInserted)
                assertEquals(saved1Id, saved2.entryId)
                val entryAfter2 = requireNotNull(dao.getEntryById(saved1Id))
                val sources2 = extractFoundInSources(entryAfter2.metadataJson)
                assertEquals(2, sources2.size)
                assertEquals(
                    setOf("source-a", "source-b"),
                    sources2.mapNotNull { it.entryId }.toSet(),
                )

                // Self-reference is suppressed.
                val selfSource =
                    FoundInSource(
                        entryId = saved1Id,
                        title = "Self",
                        url = "https://example.com/target-post",
                    )
                env.repository.feeds.addUrlToWantToRead(
                    inputUrl = "https://example.com/target-post",
                    titleOverride = null,
                    foundIn = selfSource,
                )
                val sourcesAfterSelf =
                    extractFoundInSources(requireNotNull(dao.getEntryById(saved1Id)).metadataJson)
                assertEquals(2, sourcesAfterSelf.size)
            } finally {
                env.close()
            }
        }

    @Test
    fun `attachFoundInProvenance preserves feed inbox and finished consumption log`() = runTest {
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
                    id = "feed-1",
                    title = "Systems Blog",
                    url = "https://systems.example.com/rss.xml",
                    siteUrl = "https://systems.example.com",
                    feedType = "rss",
                    isActive = true,
                    showInInbox = true,
                )
            )
            dao.upsertItem(
                InboxItemRow(
                    id = "feed-entry-1",
                    feedId = "feed-1",
                    feedTitle = "Systems Blog",
                    title = "Lock-Free Queues",
                    url = "https://systems.example.com/lock-free",
                    author = "Author",
                    summary = "Summary",
                    contentText = "Text",
                    contentHtml = "<p>Text</p>",
                    contentType = "article",
                    status = "unread",
                    isFavorite = false,
                    isCachedOffline = false,
                    publishedAt = "2026-05-01T00:00:00Z",
                    createdAt = "2026-05-01T00:00:00Z",
                    readProgress = 0.0,
                    thumbnailMediaId = null,
                    duration = null,
                    inboxState = "unread",
                )
            )
            env.repository.catalog.logExistingEntry("feed-entry-1", ConsumptionStatus.CONSUMED)
            val prevHlc = dao.getEntryById("feed-entry-1")!!.hlc

            val origin =
                FoundInSource(
                    entryId = "other-article",
                    title = "Concurrency Overview",
                    url = "https://example.com/concurrency",
                )
            val result =
                env.repository.feeds.attachFoundInProvenance(
                    entryId = "feed-entry-1",
                    foundIn = origin,
                    addToQueue = true,
                )
            assertNotNull(result)
            assertTrue(result?.addedToQueue == true)
            assertTrue(result?.provenanceUpdated == true)
            assertEquals(WANT_TO_READ_COLLECTION_ID, result?.queueCollectionId)

            val updatedEntry = dao.getEntryById("feed-entry-1")!!
            assertTrue(updatedEntry.isLocalDirty)
            assertNotEquals(prevHlc, updatedEntry.hlc)
            assertEquals(1, extractFoundInSources(updatedEntry.metadataJson).size)
            // Feed inbox state and consumption log preserved!
            assertEquals("unread", dao.getEntryStateById("feed-entry-1")?.inboxState)
            assertTrue(dao.hasConsumedLogForEntry("feed-entry-1"))
            assertTrue(dao.getWantEntryIdsIn(listOf("feed-entry-1")).isNotEmpty())
        } finally {
            env.close()
        }
    }

    @Test
    fun `resolveFoundInTargetEntryId follows merges and falls back to urlMatchKey for promoted boards`() =
        runTest {
            val env =
                TestRocheEnv(
                    tempDir,
                    dispatchers = testDispatchers(UnconfinedTestDispatcher(testScheduler)),
                )
            try {
                val dao = env.database.dao()
                env.repository.catalog.ensureSystemSeeded()
                val liveSaved =
                    env.repository.feeds.addUrlToWantToRead(
                        inputUrl = "https://example.com/promoted-story",
                        titleOverride = "Promoted Board Story",
                    )
                val liveId = liveSaved.entryId!!

                // 1) Direct live entryId resolves.
                assertEquals(
                    liveId,
                    env.repository.feeds.resolveFoundInTargetEntryId(
                        FoundInSource(entryId = liveId, title = "Promoted Board Story")
                    ),
                )

                // 2) Merged entryId redirects to live entryId.
                dao.upsertEntry(
                    EntryEntity(
                        id = "merged-source",
                        kind = "article",
                        title = "Old Source",
                        url = "https://example.com/old-story",
                        mergedIntoId = liveId,
                        createdAt = "2026-01-01T00:00:00Z",
                        updatedAt = "2026-01-01T00:00:00Z",
                    )
                )
                assertEquals(
                    liveId,
                    env.repository.feeds.resolveFoundInTargetEntryId(
                        FoundInSource(entryId = "merged-source", title = "Old Source")
                    ),
                )

                // 3) Unpromoted board story (entryId == null) promoted later resolves by
                // urlMatchKey!
                assertEquals(
                    liveId,
                    env.repository.feeds.resolveFoundInTargetEntryId(
                        FoundInSource(
                            entryId = null,
                            title = "Promoted Board Story",
                            url = "http://www.example.com/promoted-story/?utm_source=hn",
                        )
                    ),
                )

                // 4) Missing entry with unknown URL resolves to null.
                assertNull(
                    env.repository.feeds.resolveFoundInTargetEntryId(
                        FoundInSource(
                            entryId = "deleted-entry",
                            title = "Deleted",
                            url = "https://example.com/gone-forever",
                        )
                    )
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun `viewmodel QueueReaderLink undo deletes newly inserted item and keeps existing item`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(testDispatcher)
            val env = TestRocheEnv(tempDir, dispatchers = testDispatchers(testDispatcher))
            var vm: MainViewModel? = null
            try {
                val createdVm = MainViewModel(env.repository, env.settings).also { vm = it }
                val dao = env.database.dao()
                val source =
                    FoundInSource(
                        entryId = "origin-1",
                        title = "Origin Article",
                        url = "https://example.com/origin",
                    )

                // 1) Queue brand-new inline link -> Undo removes and deletes the newly created
                // entry.
                createdVm.dispatch(
                    MainAction.QueueReaderLink(
                        url = "https://example.com/brand-new-article",
                        foundIn = source,
                    )
                )
                val undoEvent1 =
                    createdVm.shellState
                        .first { it.undoEvent?.kind is UndoActionKind.UndoQueueInlineLink }
                        .undoEvent
                assertNotNull(undoEvent1)
                assertEquals("Added to Queue", undoEvent1?.message)
                val undoKind1 = undoEvent1?.kind as? UndoActionKind.UndoQueueInlineLink
                assertNotNull(undoKind1)
                assertTrue(undoKind1?.wasNewlyInserted == true)
                val newEntryId = requireNotNull(undoKind1).entryId
                assertNotNull(dao.getEntryById(newEntryId))

                createdVm.dispatch(MainAction.UndoLastArchive)
                createdVm.shellState.first {
                    it.undoEvent == null && it.statusBanner == "Removed from Queue"
                }
                assertNull(dao.getEntryById(newEntryId))

                // 2) Queue existing library entry -> Undo removes from queue but keeps entry &
                // star.
                dao.upsertItem(
                    InboxItemRow(
                        id = "existing-inbox-item",
                        feedId = null,
                        feedTitle = "Saved",
                        title = "Existing Entry",
                        url = "https://example.com/existing-entry",
                        author = null,
                        summary = null,
                        contentText = "Body",
                        contentHtml = "<p>Body</p>",
                        contentType = "article",
                        status = "unread",
                        isFavorite = true,
                        isCachedOffline = false,
                        publishedAt = "2026-05-01T00:00:00Z",
                        createdAt = "2026-05-01T00:00:00Z",
                        readProgress = 0.0,
                        thumbnailMediaId = null,
                        duration = null,
                        inboxState = "unread",
                    )
                )
                dao.upsertCollectionEntry(
                    CollectionEntryEntity(
                        collectionId = STARRED_COLLECTION_ID,
                        entryId = "existing-inbox-item",
                        position = null,
                        addedAt = "2026-05-01T00:00:00Z",
                    )
                )

                createdVm.dispatch(
                    MainAction.QueueReaderLink(
                        url = "https://example.com/existing-entry",
                        foundIn = source,
                        existingEntryId = "existing-inbox-item",
                    )
                )
                val undoKind2 =
                    createdVm.shellState
                        .first {
                            (it.undoEvent?.kind as? UndoActionKind.UndoQueueInlineLink)?.entryId ==
                                "existing-inbox-item"
                        }
                        .undoEvent
                        ?.kind as? UndoActionKind.UndoQueueInlineLink
                assertNotNull(undoKind2)
                assertFalse(undoKind2?.wasNewlyInserted == true)
                assertTrue(dao.getWantEntryIdsIn(listOf("existing-inbox-item")).isNotEmpty())

                createdVm.dispatch(MainAction.UndoLastArchive)
                createdVm.shellState.first {
                    it.undoEvent == null && it.statusBanner == "Removed from Queue"
                }
                assertTrue(dao.getWantEntryIdsIn(listOf("existing-inbox-item")).isEmpty())
                assertNotNull(dao.getEntryById("existing-inbox-item"))
                assertTrue(dao.getStarredEntryIdsIn(listOf("existing-inbox-item")).isNotEmpty())
            } finally {
                withContext(NonCancellable) {
                    vm?.let {
                        it.playerController.releaseController()
                        it.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
                    }
                }
                env.close()
                Dispatchers.resetMain()
            }
        }
}
