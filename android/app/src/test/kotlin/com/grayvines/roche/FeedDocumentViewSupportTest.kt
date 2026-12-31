package com.grayvines.roche

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.grayvines.roche.model.FeedType
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element

class FeedDocumentViewSupportTest {

    @Test
    fun `isLocalFeedDocumentViewIntent matches content and file ACTION_VIEW intents only`() {
        assertTrue(isLocalFeedDocumentViewIntent(Intent.ACTION_VIEW, "content"))
        assertTrue(isLocalFeedDocumentViewIntent(Intent.ACTION_VIEW, "CONTENT"))
        assertTrue(isLocalFeedDocumentViewIntent(Intent.ACTION_VIEW, "file"))
        assertTrue(isLocalFeedDocumentViewIntent(Intent.ACTION_VIEW, "FILE"))
        assertFalse(isLocalFeedDocumentViewIntent(Intent.ACTION_VIEW, "https"))
        assertFalse(isLocalFeedDocumentViewIntent(Intent.ACTION_VIEW, "http"))
        assertFalse(isLocalFeedDocumentViewIntent(Intent.ACTION_VIEW, null))
        assertFalse(isLocalFeedDocumentViewIntent(Intent.ACTION_SEND, "content"))
        assertFalse(isLocalFeedDocumentViewIntent(Intent.ACTION_SEND, "file"))
    }

    @Test
    fun `resolveLocalFeedDocumentTarget extracts VSI RSS, Atom, JSON Feed, and homepage fallbacks`() {
        val vsiRss =
            """<?xml version="1.0" encoding="UTF-8"?>""" +
                """<rss version="2.0" xmlns:atom="http://www.w3.org/2005/Atom" """ +
                """xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel>""" +
                "<title>The Very Short Introductions Podcast</title>" +
                """<atom:link rel="self" type="application/rss+xml" """ +
                """href="https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/"/>""" +
                "<link>https://oxfordacademic.blubrry.net/subscribe-to-the-vsi-podcast/</link>" +
                """<itunes:category text="Education"/><itunes:explicit>false</itunes:explicit>""" +
                "<item><title>Ep 1</title>" +
                """<enclosure url="https://media.blubrry.com/vsi/ep1.mp3" """ +
                """type="audio/mpeg" length="12345"/></item></channel></rss>"""
        assertEquals(
            SharedContentPayload(
                url =
                    "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/",
                title = "The Very Short Introductions Podcast",
                hintedFeedType = FeedType.PODCAST,
            ),
            resolveLocalFeedDocumentTarget(
                    ByteArrayInputStream(vsiRss.toByteArray(StandardCharsets.UTF_8)),
                    mimeType = "application/rss+xml",
                )
                .getOrThrow(),
        )

        val atomXml =
            """<?xml version="1.0" encoding="UTF-8"?>""" +
                """<feed xmlns="http://www.w3.org/2005/Atom"><title>Systems Blog</title>""" +
                """<link rel="hub" href="https://pubsubhubbub.appspot.com/"/>""" +
                """<link rel="self" type="application/atom+xml" """ +
                """href="https://systems.example.com/atom.xml"/>""" +
                """<link rel="alternate" href="https://systems.example.com/"/></feed>"""
        assertEquals(
            SharedContentPayload(
                url = "https://systems.example.com/atom.xml",
                title = "Systems Blog",
                hintedFeedType = null,
            ),
            resolveLocalFeedDocumentTarget(
                    ByteArrayInputStream(atomXml.toByteArray(StandardCharsets.UTF_8)),
                    mimeType = "application/atom+xml",
                )
                .getOrThrow(),
        )

        val jsonFeed =
            """{"version":"https://jsonfeed.org/version/1.1","title":"JSON Notes","home_page_url":"https://notes.example.com/","feed_url":"https://notes.example.com/feed.json","items":[]}"""
        assertEquals(
            SharedContentPayload(
                url = "https://notes.example.com/feed.json",
                title = "JSON Notes",
                hintedFeedType = null,
            ),
            resolveLocalFeedDocumentTarget(
                    ByteArrayInputStream(jsonFeed.toByteArray(StandardCharsets.UTF_8)),
                    mimeType = "application/feed+json",
                )
                .getOrThrow(),
        )

        // Homepage fallback (`isDirectFeedUrl = false`) clears hintedFeedType so discovery runs
        // cleanly
        val homeFallbackRss =
            """<?xml version="1.0" encoding="UTF-8"?>""" +
                """<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">""" +
                "<channel><title>Homepage Only Show</title>" +
                "<link>https://show.example.com/</link>" +
                """<itunes:category text="Science"/><itunes:explicit>false</itunes:explicit>""" +
                "</channel></rss>"
        val homePayload =
            resolveLocalFeedDocumentTarget(
                    ByteArrayInputStream(homeFallbackRss.toByteArray(StandardCharsets.UTF_8)),
                    mimeType = null,
                )
                .getOrThrow()
        assertEquals("https://show.example.com/", homePayload.url)
        assertEquals("Homepage Only Show", homePayload.title)
        assertNull(homePayload.hintedFeedType)
    }

    @Test
    fun `resolveLocalFeedDocumentTarget rejects oversized, private, and non-feed files and local URI security blocks private paths`() {
        val oversized =
            resolveLocalFeedDocumentTarget(
                input = ByteArrayInputStream("x".repeat(256).toByteArray(StandardCharsets.UTF_8)),
                mimeType = "application/rss+xml",
                maxBytes = 64,
            )
        assertTrue(oversized.isFailure)
        assertEquals(ERROR_FEED_FILE_TOO_LARGE, oversized.exceptionOrNull()?.message)

        for (badDoc in
            listOf(
                "",
                "<html><head><title>Web Page</title></head><body>Hi</body></html>",
                """<opml version="2.0"><body><outline xmlUrl="https://example.com/rss.xml"/></body></opml>""",
                """<rss version="2.0" xmlns:atom="http://www.w3.org/2005/Atom"><channel><atom:link rel="self" href="http://127.0.0.1/feed.xml"/></channel></rss>""",
            )) {
            val res =
                resolveLocalFeedDocumentTarget(
                    input = ByteArrayInputStream(badDoc.toByteArray(StandardCharsets.UTF_8)),
                    mimeType = "application/rss+xml",
                )
            assertTrue(res.isFailure, "Expected failure for $badDoc")
            assertEquals(ERROR_NO_FEED_URL_IN_FILE, res.exceptionOrNull()?.message)
        }

        // Security checks block own FileProvider authority and private/system file paths
        assertFalse(
            isAllowedSharedContentUri(
                scheme = "content",
                authority = "com.grayvines.roche.fileprovider",
                ownPackageName = "com.grayvines.roche",
            )
        )
        assertTrue(
            isAllowedSharedContentUri(
                scheme = "content",
                authority = "org.mozilla.firefox.fileprovider",
                ownPackageName = "com.grayvines.roche",
            )
        )
        assertFalse(
            isAllowedOpmlFilePath(
                canonicalPath = "/data/user/0/com.grayvines.roche/files/feed.rss",
                blockedPrivateDirs = listOf("/data/user/0/com.grayvines.roche"),
            )
        )
        assertFalse(isAllowedOpmlFilePath("/proc/self/fd/0", emptyList()))
        assertFalse(isAllowedOpmlFilePath("/dev/zero", emptyList()))
        assertFalse(isAllowedOpmlFilePath("/dev/null", emptyList()))
        assertTrue(
            isAllowedOpmlFilePath(
                canonicalPath = "/storage/emulated/0/Download/feed.rss",
                blockedPrivateDirs = listOf("/data/user/0/com.grayvines.roche"),
            )
        )

        val tempDir = Files.createTempDirectory("roche-local-feed-test").toFile()
        val regularFile = File(tempDir, "show.rss").apply { writeText("<rss/>") }
        val missingFile = File(tempDir, "missing.rss")
        try {
            val canonicalTempDir = tempDir.canonicalFile
            val canonicalRegular = regularFile.canonicalFile
            assertTrue(isAllowedLocalFile(canonicalRegular, emptyList()))
            assertFalse(isAllowedLocalFile(canonicalRegular, listOf(canonicalTempDir.path)))
            assertFalse(isAllowedLocalFile(canonicalTempDir, emptyList()))
            assertFalse(isAllowedLocalFile(missingFile.canonicalFile, emptyList()))
            val devNull = File("/dev/null")
            if (devNull.exists()) {
                assertFalse(isAllowedLocalFile(devNull.canonicalFile, emptyList()))
            }
        } finally {
            regularFile.delete()
            tempDir.delete()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `ShareConfirmActivityViewModel loads local feed document once, consumes failures once, and cancels on clear`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(testDispatcher)
            val factory =
                object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>): T =
                        ShareConfirmActivityViewModel() as T
                }
            try {
                val store1 = ViewModelStore()
                val vm1 =
                    ViewModelProvider(store1, factory)[ShareConfirmActivityViewModel::class.java]
                val gate = CompletableDeferred<Result<SharedContentPayload>>()
                val calls = AtomicInteger(0)
                vm1.loadLocalFeedDocument(this, testDispatcher) {
                    calls.incrementAndGet()
                    gate.await()
                }
                assertEquals(LocalFeedDocumentLoadState.Loading, vm1.localDocumentState.value)
                // Second call (e.g. after rotation) is ignored while loading
                vm1.loadLocalFeedDocument(this, testDispatcher) {
                    calls.incrementAndGet()
                    Result.failure(IllegalStateException("should not run twice"))
                }
                assertEquals(1, calls.get())
                val expected =
                    SharedContentPayload(
                        url = "https://example.com/feed.xml",
                        title = "Demo",
                        hintedFeedType = FeedType.PODCAST,
                    )
                gate.complete(Result.success(expected))
                assertEquals(
                    LocalFeedDocumentLoadState.Ready(expected),
                    vm1.localDocumentState.value,
                )
                assertNull(vm1.consumeLocalDocumentFailure())
                store1.clear()

                val store2 = ViewModelStore()
                val vm2 =
                    ViewModelProvider(store2, factory)[ShareConfirmActivityViewModel::class.java]
                vm2.loadLocalFeedDocument(this, testDispatcher) {
                    Result.failure(IllegalArgumentException(ERROR_FEED_FILE_TOO_LARGE))
                }
                assertEquals(
                    LocalFeedDocumentLoadState.Failed(ERROR_FEED_FILE_TOO_LARGE),
                    vm2.localDocumentState.value,
                )
                assertEquals(ERROR_FEED_FILE_TOO_LARGE, vm2.consumeLocalDocumentFailure())
                assertEquals(
                    LocalFeedDocumentLoadState.ConsumedFailure,
                    vm2.localDocumentState.value,
                )
                assertNull(vm2.consumeLocalDocumentFailure())
                // ConsumedFailure prevents accidental re-trigger on recreation
                val rerunCalls = AtomicInteger(0)
                vm2.loadLocalFeedDocument(this, testDispatcher) {
                    rerunCalls.incrementAndGet()
                    Result.success(expected)
                }
                assertEquals(0, rerunCalls.get())
                store2.clear()

                // Clearing the ViewModel cancels an in-flight preview read on viewModelScope
                val store3 = ViewModelStore()
                val vm3 =
                    ViewModelProvider(store3, factory)[ShareConfirmActivityViewModel::class.java]
                val cancelGate = CompletableDeferred<Result<SharedContentPayload>>()
                val wasCancelled = AtomicBoolean(false)
                vm3.loadLocalFeedDocument(workerDispatcher = testDispatcher) {
                    try {
                        cancelGate.await()
                    } catch (e: CancellationException) {
                        wasCancelled.set(true)
                        throw e
                    }
                }
                assertEquals(LocalFeedDocumentLoadState.Loading, vm3.localDocumentState.value)
                store3.clear()
                assertTrue(wasCancelled.get())
            } finally {
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `AndroidManifest ViewSubscribeFeedAlias claims local feed MIME and extensions without generic XML`() {
        val localFilters = readLocalFeedManifestFilters()
        assertEquals(3, localFilters.size)
        assertTrue(localFilters.all { "content" in it.schemes && "file" in it.schemes })
        assertTrue(
            localFilters.none { "android.intent.category.BROWSABLE" in it.categories },
            "Local content/file filters must not declare BROWSABLE",
        )

        val localMimeTypes =
            localFilters.filter { it.suffixes.isEmpty() }.flatMapTo(mutableSetOf()) { it.mimes }
        val expectedMimes =
            listOf(
                "application/rss+xml",
                "application/atom+xml",
                "application/rdf+xml",
                "application/feed+json",
                "text/rss+xml",
                "text/atom+xml",
            )
        assertTrue(localMimeTypes.containsAll(expectedMimes))
        assertFalse("application/xml" in localMimeTypes)
        assertFalse("text/xml" in localMimeTypes)

        val suffixFilters = localFilters.filter { it.suffixes.isNotEmpty() }
        val expectedSuffixes = setOf(".rss", ".RSS", ".atom", ".ATOM")
        assertTrue(suffixFilters.all { it.suffixes.containsAll(expectedSuffixes) })
        assertTrue(suffixFilters.any { "*/*" in it.mimes })
        assertTrue(suffixFilters.any { it.mimes.isEmpty() })
    }
}

private data class LocalManifestFilterSpec(
    val schemes: Set<String>,
    val mimes: Set<String>,
    val suffixes: Set<String>,
    val categories: Set<String>,
)

private fun readLocalFeedManifestFilters(): List<LocalManifestFilterSpec> {
    val manifestFile =
        listOf(
                File("src/main/AndroidManifest.xml"),
                File("app/src/main/AndroidManifest.xml"),
                File("android/app/src/main/AndroidManifest.xml"),
            )
            .first { it.isFile }
    val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifestFile)
    val aliases = doc.getElementsByTagName("activity-alias")
    val alias =
        (0 until aliases.length)
            .map { aliases.item(it) as Element }
            .first { it.getAttribute("android:name") == ".ViewSubscribeFeedAlias" }
    val filters = alias.getElementsByTagName("intent-filter")
    return (0 until filters.length)
        .map { parseManifestFilter(filters.item(it) as Element) }
        .filter { "content" in it.schemes || "file" in it.schemes }
}

private fun parseManifestFilter(filter: Element): LocalManifestFilterSpec {
    val dataNodes = filter.getElementsByTagName("data")
    val dataElements = (0 until dataNodes.length).map { dataNodes.item(it) as Element }
    val catNodes = filter.getElementsByTagName("category")
    val categories =
        (0 until catNodes.length)
            .mapNotNull {
                (catNodes.item(it) as Element).getAttribute("android:name").ifEmpty { null }
            }
            .toSet()
    return LocalManifestFilterSpec(
        schemes =
            dataElements.mapNotNull { it.getAttribute("android:scheme").ifEmpty { null } }.toSet(),
        mimes =
            dataElements
                .mapNotNull { it.getAttribute("android:mimeType").ifEmpty { null } }
                .toSet(),
        suffixes =
            dataElements
                .mapNotNull { it.getAttribute("android:pathSuffix").ifEmpty { null } }
                .toSet(),
        categories = categories,
    )
}
