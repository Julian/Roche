package com.grayvines.roche.data.dearrow

import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.PublicWebFetcher
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uniffi.roche_core_ffi.dearrowVideoHashPrefix

private const val TEST_TIMEOUT_MS = 5_000L
private const val HTTP_OK = 200
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val THIRTY_ONE_DAYS_MS = 31L * 24L * 60L * 60L * 1000L
private const val ONE_HOUR_MS = 60L * 60L * 1000L
private const val SMALL_CACHE_CHAR_LIMIT = 900
private const val SEMAPHORE_PERMITS = 4

private fun makeSyntheticVideoId(index: Int): String = "vid${index.toString().padStart(8, '0')}"

private fun findDistinctPrefixVideoIds(count: Int): List<Pair<String, String>> {
    val seen = HashSet<String>()
    val result = ArrayList<Pair<String, String>>(count)
    var idx = 0
    while (result.size < count) {
        val vid = makeSyntheticVideoId(idx++)
        val prefix = requireNotNull(dearrowVideoHashPrefix(vid))
        if (seen.add(prefix)) {
            result.add(vid to prefix)
        }
    }
    return result
}

private fun findCollidingPrefixVideoIds(): Triple<String, String, String> {
    val firstByPrefix = HashMap<String, String>()
    var idx = 0
    while (true) {
        val vid = makeSyntheticVideoId(idx++)
        val prefix = requireNotNull(dearrowVideoHashPrefix(vid))
        val existing = firstByPrefix.putIfAbsent(prefix, vid)
        if (existing != null) {
            return Triple(existing, vid, prefix)
        }
    }
}

class DeArrowDiskCacheAndConcurrencyTest {

    @TempDir lateinit var tempDir: File

    @Test
    fun `DeArrowDiskCache enforces maxCacheChars on save, prunes stale entries, and handles corrupt files`() {
        val nowMs = 10_000_000_000L
        val cache = DeArrowDiskCache(tempDir, maxCacheChars = SMALL_CACHE_CHAR_LIMIT)
        val buckets =
            (1..20).associate { i ->
                val prefix = i.toString(16).padStart(4, '0')
                val vid = makeSyntheticVideoId(i)
                prefix to
                    PersistedDeArrowBucket(
                        fetchedAtMs = nowMs - (20 - i) * 1_000L,
                        entries =
                            mapOf(
                                vid to
                                    PersistedDeArrowBranding(
                                        videoId = vid,
                                        title = "Clean Title Number $i With Padding",
                                    )
                            ),
                    )
            }

        cache.save(buckets, nowMs)
        val file = File(tempDir, "dearrow_branding_cache.json")
        assertTrue(file.isFile)
        assertTrue(file.readText(Charsets.UTF_8).length <= SMALL_CACHE_CHAR_LIMIT)

        // Newest buckets are retained and reload cleanly without silent truncation wipe.
        val reloaded = cache.load(nowMs)
        assertTrue(reloaded.isNotEmpty())
        assertTrue(reloaded.size < buckets.size)
        assertTrue(reloaded.containsKey("0014"))
        assertFalse(reloaded.containsKey("0001"))

        // Entries older than 30 days or in the future (clock skew) are pruned.
        val skewed =
            mapOf(
                "aaaa" to PersistedDeArrowBucket(fetchedAtMs = nowMs - THIRTY_ONE_DAYS_MS),
                "bbbb" to PersistedDeArrowBucket(fetchedAtMs = nowMs + ONE_HOUR_MS),
                "cccc" to PersistedDeArrowBucket(fetchedAtMs = nowMs - 1_000L),
            )
        cache.save(skewed, nowMs)
        assertEquals(setOf("cccc"), cache.load(nowMs).keys)

        // Corrupt JSON and unsupported versions recover cleanly to emptyMap.
        file.writeText("{not valid json", Charsets.UTF_8)
        assertTrue(cache.load(nowMs).isEmpty())
        file.writeText("""{"version":999,"buckets":{}}""", Charsets.UTF_8)
        assertTrue(cache.load(nowMs).isEmpty())
    }

    @Test
    fun `rapid setEnabled false then true does not wipe newly queued requests`() = runBlocking {
        val vid = "dQw4w9WgXcQ"
        val clock = AtomicLong(1_000_000L)
        val transport = HttpTransport {
            HttpResponse(
                HTTP_OK,
                """{"$vid":{"titles":[{"title":"Survived Rapid Toggle","original":false,"votes":5,"locked":false}],"thumbnails":[]}}""",
            )
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val repo =
                DeArrowRepository(
                    publicWebFetcher = PublicWebFetcher(transport),
                    scope = scope,
                    diskCache = DeArrowDiskCache(tempDir),
                    ioDispatcher = Dispatchers.IO,
                    clockMs = clock::get,
                    initialEnabled = true,
                    diskSaveDebounceMs = 0L,
                )
            repo.setEnabled(false)
            repo.setEnabled(true)
            repo.requestVideoId(vid)

            val resolved =
                withTimeout(TEST_TIMEOUT_MS) {
                    repo.observeVideoState(vid).first { it.branding != null }
                }
            assertEquals("Survived Rapid Toggle", resolved.branding?.title)
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun `semaphore-queued prefix fetches obey host 429 backoff without extra upstream calls`() =
        runBlocking {
            val videos = findDistinctPrefixVideoIds(SEMAPHORE_PERMITS + 4)
            val clock = AtomicLong(1_000_000L)
            val calls = AtomicInteger(0)
            val enteredBatch = CountDownLatch(SEMAPHORE_PERMITS)
            val releaseBatch = CountDownLatch(1)
            val transport = HttpTransport { req ->
                val n = calls.incrementAndGet()
                if (n <= SEMAPHORE_PERMITS) {
                    enteredBatch.countDown()
                    releaseBatch.await(TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
                throw HttpStatusException(HTTP_TOO_MANY_REQUESTS, req.url)
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val repo =
                    DeArrowRepository(
                        publicWebFetcher = PublicWebFetcher(transport),
                        scope = scope,
                        diskCache = DeArrowDiskCache(tempDir),
                        ioDispatcher = Dispatchers.IO,
                        clockMs = clock::get,
                        initialEnabled = true,
                        diskSaveDebounceMs = 0L,
                    )
                videos.forEach { (vid, _) -> repo.requestVideoId(vid) }
                assertTrue(enteredBatch.await(TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS))
                releaseBatch.countDown()
                delay(200L)

                // Only the initial 4 in-flight semaphore slots may hit upstream; the 4 queued
                // prefixes must see hostBackoffUntilMs inside withPermit and skip network calls.
                assertEquals(SEMAPHORE_PERMITS, calls.get())
            } finally {
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    @Test
    fun `two videos sharing one 4-hex prefix coalesce into a single fetch including in-flight arrival`() =
        runBlocking {
            val (vid1, vid2, prefix) = findCollidingPrefixVideoIds()
            val clock = AtomicLong(1_000_000L)
            val calls = AtomicInteger(0)
            val fetchStarted = CountDownLatch(1)
            val releaseFetch = CountDownLatch(1)
            val transport = HttpTransport { req ->
                assertTrue(req.url.endsWith("/$prefix"))
                calls.incrementAndGet()
                fetchStarted.countDown()
                releaseFetch.await(TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                HttpResponse(
                    HTTP_OK,
                    """{"$vid1":{"titles":[{"title":"First Video","original":false,"votes":5,"locked":false}],"thumbnails":[]},"$vid2":{"titles":[{"title":"Second Video","original":false,"votes":5,"locked":false}],"thumbnails":[]}}""",
                )
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val repo =
                    DeArrowRepository(
                        publicWebFetcher = PublicWebFetcher(transport),
                        scope = scope,
                        diskCache = DeArrowDiskCache(tempDir),
                        ioDispatcher = Dispatchers.IO,
                        clockMs = clock::get,
                        initialEnabled = true,
                        diskSaveDebounceMs = 0L,
                    )
                repo.requestVideoId(vid1)
                assertTrue(fetchStarted.await(TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS))

                // vid2 arrives while the shared prefix is already in-flight!
                repo.requestVideoId(vid2)
                delay(60L)
                releaseFetch.countDown()

                val state1 =
                    withTimeout(TEST_TIMEOUT_MS) {
                        repo.observeVideoState(vid1).first { it.branding != null }
                    }
                val state2 =
                    withTimeout(TEST_TIMEOUT_MS) {
                        repo.observeVideoState(vid2).first { it.branding != null }
                    }
                assertEquals("First Video", state1.branding?.title)
                assertEquals("Second Video", state2.branding?.title)
                assertEquals(1, calls.get())
            } finally {
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    @Test
    fun `concurrent 200 completion does not clobber active 429 host backoff`() = runBlocking {
        val videos = findDistinctPrefixVideoIds(3)
        val (vid429, prefix429) = videos[0]
        val (vid200, prefix200) = videos[1]
        val (vidBlocked, _) = videos[2]
        val clock = AtomicLong(1_000_000L)
        val calls = AtomicInteger(0)
        val okStarted = CountDownLatch(1)
        val releaseOk = CountDownLatch(1)
        val rateLimitDone = CountDownLatch(1)

        val transport = HttpTransport { req ->
            calls.incrementAndGet()
            when {
                req.url.endsWith("/$prefix200") -> {
                    okStarted.countDown()
                    releaseOk.await(TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    HttpResponse(
                        HTTP_OK,
                        """{"$vid200":{"titles":[{"title":"Concurrent OK","original":false,"votes":5,"locked":false}],"thumbnails":[]}}""",
                    )
                }
                req.url.endsWith("/$prefix429") -> {
                    rateLimitDone.countDown()
                    throw HttpStatusException(HTTP_TOO_MANY_REQUESTS, req.url)
                }
                else -> {
                    HttpResponse(HTTP_OK, "{}")
                }
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val repo =
                DeArrowRepository(
                    publicWebFetcher = PublicWebFetcher(transport),
                    scope = scope,
                    diskCache = DeArrowDiskCache(tempDir),
                    ioDispatcher = Dispatchers.IO,
                    clockMs = clock::get,
                    initialEnabled = true,
                    diskSaveDebounceMs = 0L,
                )
            repo.requestVideoId(vid200)
            assertTrue(okStarted.await(TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS))

            repo.requestVideoId(vid429)
            assertTrue(rateLimitDone.await(TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS))
            delay(80L)

            // Let pre-429 vid200 finish with 200 OK; host backoff MUST remain active!
            releaseOk.countDown()
            withTimeout(TEST_TIMEOUT_MS) {
                repo.observeVideoState(vid200).first { it.branding != null }
            }
            val callsBeforeThird = calls.get()
            repo.requestVideoId(vidBlocked)
            delay(120L)
            assertEquals(callsBeforeThird, calls.get())
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun `stale disk cache publishes immediately on cold start while background refresh updates it`() =
        runBlocking {
            val vid = "dQw4w9WgXcQ"
            val prefix = requireNotNull(dearrowVideoHashPrefix(vid))
            val initialTime = 1_000_000L
            val diskCache = DeArrowDiskCache(tempDir)
            diskCache.save(
                mapOf(
                    prefix to
                        PersistedDeArrowBucket(
                            fetchedAtMs = initialTime,
                            entries =
                                mapOf(
                                    vid to
                                        PersistedDeArrowBranding(
                                            videoId = vid,
                                            title = "Instant Stale Title",
                                        )
                                ),
                        )
                ),
                nowMs = initialTime,
            )

            val clock = AtomicLong(initialTime + 2L * ONE_HOUR_MS)
            val fetchStarted = CountDownLatch(1)
            val releaseRefresh = CountDownLatch(1)
            val transport = HttpTransport {
                fetchStarted.countDown()
                releaseRefresh.await(TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                HttpResponse(
                    HTTP_OK,
                    """{"$vid":{"titles":[{"title":"Fresh Network Title","original":false,"votes":5,"locked":false}],"thumbnails":[]}}""",
                )
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val repo =
                    DeArrowRepository(
                        publicWebFetcher = PublicWebFetcher(transport),
                        scope = scope,
                        diskCache = diskCache,
                        ioDispatcher = Dispatchers.IO,
                        clockMs = clock::get,
                        initialEnabled = true,
                        diskSaveDebounceMs = 0L,
                    )
                repo.requestVideoId(vid)

                // Stale cached branding is published immediately before the network fetch releases.
                val immediate =
                    withTimeout(TEST_TIMEOUT_MS) {
                        repo.observeVideoState(vid).first { it.branding != null }
                    }
                assertEquals("Instant Stale Title", immediate.branding?.title)
                assertTrue(fetchStarted.await(TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS))

                // Once the network fetch completes, state upgrades cleanly to fresh branding.
                releaseRefresh.countDown()
                val refreshed =
                    withTimeout(TEST_TIMEOUT_MS) {
                        repo.observeVideoState(vid).first {
                            it.branding?.title == "Fresh Network Title"
                        }
                    }
                assertEquals("Fresh Network Title", refreshed.branding?.title)
            } finally {
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
        }
}
