package com.grayvines.roche.data

import com.grayvines.roche.data.feeds.buildLocalOpmlXml
import com.grayvines.roche.data.feeds.importOpmlOutlinesInDao
import com.grayvines.roche.data.feeds.parseOpmlDocument
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.model.FeedType
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class OpmlExplicitFeedTypeReactivationTest {
    @TempDir lateinit var tempDir: File

    @Test
    internal fun `buildLocalOpmlXml roundtrips custom RSS feed with explicitFeedType true`() {
        val customUrl = "https://custom-site.example.org/feed.xml"
        val xml =
            buildLocalOpmlXml(
                listOf(
                    FeedRow(
                        id = "feed-custom-rss",
                        title = "Custom Blog",
                        url = customUrl,
                        feedType = FeedType.RSS.wireValue,
                    )
                )
            )
        val parsed = parseOpmlDocument(xml)
        assertEquals(1, parsed.size)
        assertEquals(FeedType.RSS, parsed[0].feedType)
        assertTrue(parsed[0].explicitFeedType)
    }

    @Test
    internal fun `reactivating archived podcast honors explicit rocheFeedType rss while generic rss preserves podcast`() =
        runTest {
            val env = TestRocheEnv(tempDir, "opml_explicit_reactivation.preferences_pb")
            try {
                val dao = env.database.dao()
                val genericUrl = "https://custom-pod-a.example.org/feed.xml"
                val explicitUrl = "https://custom-pod-b.example.org/feed.xml"
                dao.upsertFeed(
                    FeedRow(
                        id = "pod-generic",
                        title = "Generic Pod",
                        url = genericUrl,
                        feedType = FeedType.PODCAST.wireValue,
                        isActive = false,
                    ),
                    markDirty = false,
                )
                dao.upsertFeed(
                    FeedRow(
                        id = "pod-explicit",
                        title = "Explicit Pod",
                        url = explicitUrl,
                        feedType = FeedType.PODCAST.wireValue,
                        isActive = false,
                    ),
                    markDirty = false,
                )

                val opml =
                    """
                        <opml version="2.0"><body>
                          <outline type="rss" text="Generic Pod" xmlUrl="$genericUrl" />
                          <outline type="rss" rocheFeedType="rss" text="Explicit Pod" xmlUrl="$explicitUrl" />
                        </body></opml>
                    """
                        .trimIndent()
                val outlines = parseOpmlDocument(opml)
                assertFalse(outlines[0].explicitFeedType)
                assertTrue(outlines[1].explicitFeedType)

                val imported = importOpmlOutlinesInDao(dao, outlines, nodeId = "android-test")
                assertEquals(2, imported)
                assertEquals(FeedType.PODCAST.wireValue, dao.getFeedById("pod-generic")?.feedType)
                assertEquals(FeedType.RSS.wireValue, dao.getFeedById("pod-explicit")?.feedType)
            } finally {
                env.close()
            }
        }
}
