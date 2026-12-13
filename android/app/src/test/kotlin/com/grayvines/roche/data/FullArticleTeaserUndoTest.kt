package com.grayvines.roche.data

import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.ui.reader.ReaderFeatureModel
import java.io.File
import java.time.Instant
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class FullArticleTeaserUndoTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `fetchFullArticleContent resets unread partial progress and undoes recent auto-finish`() =
        runTest {
            val env = TestRocheEnv(tempDir, "teaser_undo.preferences_pb")
            try {
                val dao = env.database.dao()
                val url1 = "https://example.com/partial"
                val id1 = "entry-partial"
                val url2 = "https://example.com/auto-finished"
                val id2 = "entry-auto-finished"
                val nowIso = nowUtcIso()
                seedArticleEntry(dao, id1, url1, "Partial", progress = 0.62)
                seedArticleEntry(
                    dao = dao,
                    itemId = id2,
                    url = url2,
                    title = "Teaser",
                    inboxState = "dismissed",
                    progress = 1.0,
                    readAt = nowIso,
                )
                dao.upsertConsumptionLog(
                    ConsumptionLogEntity(
                        id = "log-recent-auto",
                        entryId = id2,
                        ts = nowIso,
                        status = ConsumptionStatus.CONSUMED.wireValue,
                        notes = null,
                        createdAt = nowIso,
                        hlc = "0000000002000-0000-phone",
                    )
                )
                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = fullArticleTransport(setOf(url1, url2)),
                    )

                val res1 = repo.inbox.fetchFullArticleContent(id1) { false }.getOrThrow()
                assertFalse(res1.second)
                assertEquals(0.0, dao.getEntryStateById(id1)!!.progress)

                val res2 = repo.inbox.fetchFullArticleContent(id2) { true }.getOrThrow()
                assertTrue(res2.second)
                val state2 = dao.getItemStateById(id2)!!
                assertFalse(state2.isFinished)
                assertEquals("unread", state2.status)
                assertEquals(0.0, state2.readProgress)
                assertTrue(dao.getConsumptionLogsForEntry(id2).isEmpty())
            } finally {
                env.close()
            }
        }

    @Test
    fun `fetchFullArticleContent preserves annotated logs, old logs, already-finished items, and failed fetches`() =
        runTest {
            val env = TestRocheEnv(tempDir, "teaser_undo_guards.preferences_pb")
            try {
                val dao = env.database.dao()
                val nowIso = nowUtcIso()
                val oldIso = Instant.now().minusSeconds(3600).toString()
                val annotatedUrl = "https://example.com/annotated"
                val annotatedId = "entry-annotated"
                val oldUrl = "https://example.com/old"
                val oldId = "entry-old"
                val priorUrl = "https://example.com/prior"
                val priorId = "entry-prior"
                val failingUrl = "https://example.com/failing"
                val failingId = "entry-failing"

                seedArticleEntry(dao, annotatedId, annotatedUrl, "Annotated", readAt = nowIso)
                dao.upsertConsumptionLog(
                    ConsumptionLogEntity(
                        id = "log-annotated",
                        entryId = annotatedId,
                        ts = nowIso,
                        status = ConsumptionStatus.CONSUMED.wireValue,
                        notes = "Great notes",
                        createdAt = nowIso,
                        hlc = "0000000002000-0000-phone",
                    )
                )
                seedArticleEntry(dao, oldId, oldUrl, "Old", readAt = oldIso)
                dao.upsertConsumptionLog(
                    ConsumptionLogEntity(
                        id = "log-old",
                        entryId = oldId,
                        ts = oldIso,
                        status = ConsumptionStatus.CONSUMED.wireValue,
                        notes = null,
                        createdAt = oldIso,
                        hlc = "0000000002000-0000-phone",
                    )
                )
                seedArticleEntry(dao, priorId, priorUrl, "Prior", readAt = nowIso)
                dao.upsertConsumptionLog(
                    ConsumptionLogEntity(
                        id = "log-prior",
                        entryId = priorId,
                        ts = nowIso,
                        status = ConsumptionStatus.CONSUMED.wireValue,
                        notes = null,
                        createdAt = nowIso,
                        hlc = "0000000002000-0000-phone",
                    )
                )
                seedArticleEntry(dao, failingId, failingUrl, "Failing", readAt = nowIso)
                dao.upsertConsumptionLog(
                    ConsumptionLogEntity(
                        id = "log-failing",
                        entryId = failingId,
                        ts = nowIso,
                        status = ConsumptionStatus.CONSUMED.wireValue,
                        notes = null,
                        createdAt = nowIso,
                        hlc = "0000000002000-0000-phone",
                    )
                )

                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = fullArticleTransport(setOf(annotatedUrl, oldUrl, priorUrl)),
                    )

                assertFalse(
                    repo.inbox.fetchFullArticleContent(annotatedId) { true }.getOrThrow().second
                )
                assertEquals(1, dao.getConsumptionLogsForEntry(annotatedId).size)
                assertEquals("Great notes", dao.getConsumptionLogsForEntry(annotatedId)[0].notes)
                assertTrue(dao.getItemStateById(annotatedId)!!.isFinished)

                assertFalse(repo.inbox.fetchFullArticleContent(oldId) { true }.getOrThrow().second)
                assertEquals(1, dao.getConsumptionLogsForEntry(oldId).size)
                assertTrue(dao.getItemStateById(oldId)!!.isFinished)

                assertFalse(
                    repo.inbox.fetchFullArticleContent(priorId) { false }.getOrThrow().second
                )
                assertTrue(dao.getItemStateById(priorId)!!.isFinished)

                assertTrue(repo.inbox.fetchFullArticleContent(failingId) { true }.isFailure)
                assertTrue(dao.getItemStateById(failingId)!!.isFinished)
            } finally {
                env.close()
            }
        }

    @Test
    fun `ReaderFeatureModel tracks single-flight fetch, contentResetSeq, and clears sessionAutoFinishedEntryId`() =
        runTest {
            val env = TestRocheEnv(tempDir, "reader_feature_model.preferences_pb")
            try {
                val model =
                    ReaderFeatureModel(
                        scope = backgroundScope,
                        inbox = env.repository.inbox,
                        activePlayerIdProvider = { null },
                        onActivePlayerNotesUpdated = { _, _ -> },
                    )
                model.openReader("e1")
                model.markSessionAutoFinished("e1")
                assertEquals("e1", model.state.value.sessionAutoFinishedEntryId)

                assertTrue(model.tryStartFetchingFull("e1"))
                assertFalse(model.tryStartFetchingFull("e1"))
                assertTrue("e1" in model.state.value.activeHydratingIds)
                model.finishFetchingFull("e1")
                assertFalse("e1" in model.state.value.fetchingFullEntryIds)

                model.bumpContentResetSeq()
                assertEquals(1L, model.state.value.contentResetSeq)

                model.clearRemovedEntries(setOf("e1"))
                assertNull(model.state.value.sessionAutoFinishedEntryId)

                model.openReader("e2")
                model.markSessionAutoFinished("e2")
                model.pruneMissingReader("e2")
                assertNull(model.state.value.sessionAutoFinishedEntryId)

                model.openReader("e3")
                model.markSessionAutoFinished("e3")
                model.clearIfEntryMatches("e3")
                assertNull(model.state.value.sessionAutoFinishedEntryId)
            } finally {
                env.close()
            }
        }
}

private fun fullArticleTransport(validUrls: Set<String>): HttpTransport = HttpTransport { req ->
    if (req.url in validUrls) {
        HttpResponse(
            statusCode = 200,
            body =
                "<html><body><article><p>Full article content fetched cleanly from the source " +
                    "page with enough text to pass readability checks.</p></article></body></html>",
            headers = mapOf("Content-Type" to "text/html"),
        )
    } else {
        HttpResponse(statusCode = 500, body = "error")
    }
}
