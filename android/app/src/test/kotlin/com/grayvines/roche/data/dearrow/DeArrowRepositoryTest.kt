package com.grayvines.roche.data.dearrow

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.settings.SettingsRepository
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uniffi.roche_core.DeArrowBranding
import uniffi.roche_core.DeArrowThumbnailSource
import uniffi.roche_core.DeArrowTitleSource
import uniffi.roche_core_ffi.dearrowParsePrefixBrandingJson
import uniffi.roche_core_ffi.dearrowResolveVideoPresentation
import uniffi.roche_core_ffi.dearrowVideoHashPrefix

private const val TEST_VIDEO_ID = "dQw4w9WgXcQ"
private const val MISS_VIDEO_ID = "9bZkp7q19f0"
private const val THIRD_VIDEO_ID = "jNQXAC9IVRw"
private const val WAIT_TIMEOUT_MS = 5_000L
private const val THREE_MINUTES_MS = 3L * 60L * 1000L
private const val TWO_HOURS_MS = 2L * 60L * 60L * 1000L
private const val SEVENTY_SECONDS_MS = 70L * 1000L
private const val HTTP_OK = 200
private const val HTTP_NOT_FOUND = 404
private const val HTTP_TOO_MANY_REQUESTS = 429

private fun brandingPayload(videoId: String, title: String, timestamp: Double = 42.5): String =
    """{"$videoId":{"titles":[{"title":"$title","original":false,"votes":5,"locked":false}],"thumbnails":[{"timestamp":$timestamp,"original":false,"votes":4,"locked":false}]}}"""

@Serializable private data class FallbackTitleVector(val raw: String, val expected: String)

@Serializable
private data class ThumbnailUrlVector(
    @SerialName("video_id") val videoId: String,
    val timestamp: Double? = null,
    val expected: String? = null,
)

@Serializable
private data class BrandingFixture(
    @SerialName("video_id") val videoId: String,
    val title: String? = null,
    @SerialName("title_is_original") val titleIsOriginal: Boolean,
    @SerialName("thumbnail_timestamp") val thumbnailTimestamp: Double? = null,
    @SerialName("thumbnail_is_original") val thumbnailIsOriginal: Boolean,
    @SerialName("thumbnail_is_crowdsourced") val thumbnailIsCrowdsourced: Boolean,
    @SerialName("thumbnail_url") val thumbnailUrl: String? = null,
) {
    fun toCore(): DeArrowBranding =
        DeArrowBranding(
            videoId = videoId,
            title = title,
            titleIsOriginal = titleIsOriginal,
            thumbnailTimestamp = thumbnailTimestamp,
            thumbnailIsOriginal = thumbnailIsOriginal,
            thumbnailIsCrowdsourced = thumbnailIsCrowdsourced,
            thumbnailUrl = thumbnailUrl,
        )
}

@Serializable
private data class PresentationExpected(
    @SerialName("video_id") val videoId: String,
    @SerialName("display_title") val displayTitle: String,
    @SerialName("title_source") val titleSource: String,
    @SerialName("primary_thumbnail_url") val primaryThumbnailUrl: String? = null,
    @SerialName("fallback_thumbnail_url") val fallbackThumbnailUrl: String? = null,
    @SerialName("thumbnail_source") val thumbnailSource: String,
    @SerialName("has_override") val hasOverride: Boolean,
)

@Serializable
private data class PresentationVector(
    val name: String,
    @SerialName("video_id") val videoId: String,
    @SerialName("original_title") val originalTitle: String,
    @SerialName("original_thumbnail_url") val originalThumbnailUrl: String? = null,
    @SerialName("branding_loaded") val brandingLoaded: Boolean,
    val branding: BrandingFixture? = null,
    @SerialName("show_original") val showOriginal: Boolean,
    val expected: PresentationExpected,
)

@Serializable
private data class CrossStackDeArrowEnvelope(
    @SerialName("dearrow_fallback_titles")
    val dearrowFallbackTitles: List<FallbackTitleVector> = emptyList(),
    @SerialName("dearrow_thumbnail_urls")
    val dearrowThumbnailUrls: List<ThumbnailUrlVector> = emptyList(),
    @SerialName("dearrow_presentations")
    val dearrowPresentations: List<PresentationVector> = emptyList(),
)

private fun DeArrowTitleSource.wireName(): String =
    when (this) {
        DeArrowTitleSource.CROWDSOURCED -> "crowdsourced"
        DeArrowTitleSource.FORMATTED -> "formatted"
        DeArrowTitleSource.ORIGINAL -> "original"
    }

private fun DeArrowThumbnailSource.wireName(): String =
    when (this) {
        DeArrowThumbnailSource.CROWDSOURCED -> "crowdsourced"
        DeArrowThumbnailSource.FALLBACK_FRAME -> "fallback_frame"
        DeArrowThumbnailSource.ORIGINAL -> "original"
    }

class DeArrowRepositoryTest {

    @TempDir lateinit var tempDir: File

    private suspend fun waitForCacheFile(dir: File, vararg expectedTokens: String): File {
        val cacheFile = File(dir, "dearrow_branding_cache.json")
        withTimeout(WAIT_TIMEOUT_MS) {
            while (!isCacheFileReady(cacheFile, expectedTokens)) {
                delay(10L)
            }
        }
        return cacheFile
    }

    private fun isCacheFileReady(cacheFile: File, expectedTokens: Array<out String>): Boolean {
        if (!cacheFile.isFile) return false
        val contents = runCatching { cacheFile.readText(Charsets.UTF_8) }.getOrNull()
        return contents != null && expectedTokens.all { it in contents }
    }

    private fun newRepo(
        scope: CoroutineScope,
        transport: HttpTransport,
        clock: AtomicLong,
        initialEnabled: Boolean = true,
        diskSaveDebounceMs: Long = 0L,
    ): DeArrowRepository =
        DeArrowRepository(
            publicWebFetcher = PublicWebFetcher(transport),
            scope = scope,
            diskCache = DeArrowDiskCache(tempDir),
            ioDispatcher = Dispatchers.IO,
            clockMs = clock::get,
            initialEnabled = initialEnabled,
            diskSaveDebounceMs = diskSaveDebounceMs,
        )

    @Test
    fun `SettingsRepository persists global deArrowEnabled toggle`() = runTest {
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store =
                PreferenceDataStoreFactory.create(
                    scope = dataStoreScope,
                    produceFile = { File(tempDir, "dearrow_settings.preferences_pb") },
                )
            val repository = SettingsRepository(store)
            assertFalse(repository.settings.first().deArrowEnabled)

            repository.update { it.copy(deArrowEnabled = true) }
            assertTrue(repository.settings.first().deArrowEnabled)

            repository.update { it.copy(deArrowEnabled = false) }
            assertFalse(repository.settings.first().deArrowEnabled)
        } finally {
            dataStoreScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun `fetches prefix branding, caches hits and 404s, and reloads from disk offline`() =
        runBlocking {
            val prefix = requireNotNull(dearrowVideoHashPrefix(TEST_VIDEO_ID))
            val callCount = AtomicInteger(0)
            val clock = AtomicLong(1_000_000L)
            val offline = AtomicBoolean(false)
            val transport = HttpTransport { req ->
                callCount.incrementAndGet()
                if (offline.get()) throw IOException("offline")
                if (req.url.endsWith("/$prefix")) {
                    HttpResponse(
                        HTTP_OK,
                        brandingPayload(TEST_VIDEO_ID, "Clean Crowdsourced Title"),
                    )
                } else {
                    HttpResponse(HTTP_NOT_FOUND, "")
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val repo = newRepo(scope, transport, clock)
                repo.requestVideoId(TEST_VIDEO_ID)
                repo.requestVideoId(MISS_VIDEO_ID)

                val hitState =
                    withTimeout(WAIT_TIMEOUT_MS) {
                        repo.observeVideoState(TEST_VIDEO_ID).first { it.brandingLoaded }
                    }
                val missState =
                    withTimeout(WAIT_TIMEOUT_MS) {
                        repo.observeVideoState(MISS_VIDEO_ID).first { it.brandingLoaded }
                    }
                val hit = hitState.branding
                assertEquals("Clean Crowdsourced Title", hit?.title)
                assertEquals(
                    "https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=$TEST_VIDEO_ID&time=42.5",
                    hit?.thumbnailUrl,
                )
                assertNull(missState.branding)
                assertEquals(2, callCount.get())

                repo.requestVideoId(TEST_VIDEO_ID)
                assertEquals(2, callCount.get())

                val missPrefix = requireNotNull(dearrowVideoHashPrefix(MISS_VIDEO_ID))
                waitForCacheFile(tempDir, TEST_VIDEO_ID, "\"$missPrefix\":")
                offline.set(true)

                val reloaded = newRepo(scope, transport, clock)
                reloaded.requestVideoId(TEST_VIDEO_ID)
                val state =
                    withTimeout(WAIT_TIMEOUT_MS) {
                        reloaded.observeVideoState(TEST_VIDEO_ID).first { it.branding != null }
                    }
                assertEquals("Clean Crowdsourced Title", state.branding?.title)
                assertEquals(2, callCount.get())
            } finally {
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    private suspend fun awaitFetchSettled(
        repo: DeArrowRepository,
        callCount: AtomicInteger,
        minCalls: Int,
    ) {
        withTimeout(WAIT_TIMEOUT_MS) {
            while (callCount.get() < minCalls || repo.hasInFlightPrefixesForTest()) {
                delay(10L)
            }
        }
    }

    @Test
    fun `repeated offline retries preserve stale branding and disk cache`() = runBlocking {
        val prefix = requireNotNull(dearrowVideoHashPrefix(TEST_VIDEO_ID))
        val callCount = AtomicInteger(0)
        val clock = AtomicLong(1_000_000L)
        val offline = AtomicBoolean(false)
        val transport = HttpTransport { req ->
            callCount.incrementAndGet()
            if (offline.get()) throw IOException("offline")
            assertTrue(req.url.endsWith("/$prefix"))
            HttpResponse(HTTP_OK, brandingPayload(TEST_VIDEO_ID, "Cached Offline Title"))
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val repo = newRepo(scope, transport, clock)
            repo.requestVideoId(TEST_VIDEO_ID)
            withTimeout(WAIT_TIMEOUT_MS) {
                repo.observeVideoState(TEST_VIDEO_ID).first { it.branding != null }
            }
            waitForCacheFile(tempDir, TEST_VIDEO_ID)

            offline.set(true)
            clock.addAndGet(TWO_HOURS_MS)
            repo.requestVideoId(TEST_VIDEO_ID)
            awaitFetchSettled(repo, callCount, minCalls = 2)
            assertEquals(
                "Cached Offline Title",
                repo.currentVideoState(TEST_VIDEO_ID).branding?.title,
            )

            // Second offline retry after transient backoff must STILL preserve stale branding!
            clock.addAndGet(THREE_MINUTES_MS)
            repo.requestVideoId(TEST_VIDEO_ID)
            awaitFetchSettled(repo, callCount, minCalls = 3)
            assertEquals(
                "Cached Offline Title",
                repo.currentVideoState(TEST_VIDEO_ID).branding?.title,
            )

            val freshOfflineRepo = newRepo(scope, transport, clock)
            freshOfflineRepo.requestVideoId(TEST_VIDEO_ID)
            val persisted =
                withTimeout(WAIT_TIMEOUT_MS) {
                    freshOfflineRepo.observeVideoState(TEST_VIDEO_ID).first { it.branding != null }
                }
            assertEquals("Cached Offline Title", persisted.branding?.title)
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun `corrupt HTML 200 is treated as transient error and retried after backoff`() = runBlocking {
        val callCount = AtomicInteger(0)
        val clock = AtomicLong(1_000_000L)
        val bodyRef = AtomicReference("<html><body>captive portal</body></html>")
        val transport = HttpTransport {
            callCount.incrementAndGet()
            HttpResponse(HTTP_OK, bodyRef.get())
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val repo = newRepo(scope, transport, clock)
            repo.requestVideoId(TEST_VIDEO_ID)
            awaitFetchSettled(repo, callCount, minCalls = 1)
            assertFalse(repo.currentVideoState(TEST_VIDEO_ID).brandingLoaded)
            assertNull(repo.currentVideoState(TEST_VIDEO_ID).branding)

            // Still inside 2m transient backoff -> no second call yet.
            repo.requestVideoId(TEST_VIDEO_ID)
            delay(100L)
            assertEquals(1, callCount.get())

            // After 3m backoff and valid JSON, recovers cleanly.
            bodyRef.set(brandingPayload(TEST_VIDEO_ID, "Recovered Title"))
            clock.addAndGet(THREE_MINUTES_MS)
            repo.requestVideoId(TEST_VIDEO_ID)
            val recovered =
                withTimeout(WAIT_TIMEOUT_MS) {
                    repo.observeVideoState(TEST_VIDEO_ID).first { it.branding != null }
                }
            assertEquals("Recovered Title", recovered.branding?.title)
            assertEquals(2, callCount.get())
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun `HTTP 429 activates host-level cooldown across prefixes`() = runBlocking {
        val callCount = AtomicInteger(0)
        val clock = AtomicLong(1_000_000L)
        val rateLimited = AtomicBoolean(true)
        val transport = HttpTransport { req ->
            callCount.incrementAndGet()
            if (rateLimited.get()) {
                throw HttpStatusException(HTTP_TOO_MANY_REQUESTS, req.url)
            }
            HttpResponse(HTTP_OK, brandingPayload(MISS_VIDEO_ID, "After Cooldown"))
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val repo = newRepo(scope, transport, clock)
            repo.requestVideoId(TEST_VIDEO_ID)
            awaitFetchSettled(repo, callCount, minCalls = 1)

            // Different prefix during 60s cooldown must NOT hit upstream.
            val missPrefix = requireNotNull(dearrowVideoHashPrefix(MISS_VIDEO_ID))
            repo.requestVideoId(MISS_VIDEO_ID)
            withTimeout(WAIT_TIMEOUT_MS) {
                while (!repo.hasCachedPrefixForTest(missPrefix)) {
                    delay(10L)
                }
            }
            assertEquals(1, callCount.get())

            // After cooldown expires, upstream resumes.
            rateLimited.set(false)
            clock.addAndGet(SEVENTY_SECONDS_MS)
            repo.requestVideoId(MISS_VIDEO_ID)
            val resolved =
                withTimeout(WAIT_TIMEOUT_MS) {
                    repo.observeVideoState(MISS_VIDEO_ID).first { it.branding != null }
                }
            assertEquals("After Cooldown", resolved.branding?.title)
            assertEquals(2, callCount.get())
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun `observeVideoState isolates per-video updates and setEnabled false clears overrides`() =
        runBlocking {
            val clock = AtomicLong(1_000_000L)
            val transport = HttpTransport { req ->
                val videoId =
                    when {
                        req.url.endsWith("/${dearrowVideoHashPrefix(TEST_VIDEO_ID)}") ->
                            TEST_VIDEO_ID
                        req.url.endsWith("/${dearrowVideoHashPrefix(THIRD_VIDEO_ID)}") ->
                            THIRD_VIDEO_ID
                        else -> null
                    }
                if (videoId != null) {
                    HttpResponse(HTTP_OK, brandingPayload(videoId, "Title for $videoId"))
                } else {
                    HttpResponse(HTTP_NOT_FOUND, "")
                }
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val repo = newRepo(scope, transport, clock)
                val firstVideoEmissions = AtomicInteger(0)
                val sawFirstBranding = CompletableDeferred<Unit>()
                val collector = scope.launch {
                    repo.observeVideoState(TEST_VIDEO_ID).collect { state ->
                        firstVideoEmissions.incrementAndGet()
                        if (state.branding != null) {
                            sawFirstBranding.complete(Unit)
                        }
                    }
                }

                repo.requestVideoId(TEST_VIDEO_ID)
                withTimeout(WAIT_TIMEOUT_MS) { sawFirstBranding.await() }
                val emissionsBeforeOther = firstVideoEmissions.get()

                // Fetching a completely different video must not re-emit on TEST_VIDEO_ID.
                repo.requestVideoId(THIRD_VIDEO_ID)
                withTimeout(WAIT_TIMEOUT_MS) {
                    repo.observeVideoState(THIRD_VIDEO_ID).first { it.branding != null }
                }
                delay(60L)
                assertEquals(emissionsBeforeOther, firstVideoEmissions.get())

                // Per-item toggle clears on setEnabled(false).
                repo.toggleShowOriginal(TEST_VIDEO_ID)
                assertTrue(repo.currentVideoState(TEST_VIDEO_ID).showOriginal)
                repo.setEnabled(false)
                assertFalse(repo.enabled.value)
                assertFalse(repo.currentVideoState(TEST_VIDEO_ID).showOriginal)
                collector.cancelAndJoin()
            } finally {
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    @Test
    fun `FFI DeArrow functions match all shared cross-stack vectors`() {
        val vectorFile =
            requireNotNull(
                listOf(
                        File("../testdata/cross_stack_vectors.json"),
                        File("../../testdata/cross_stack_vectors.json"),
                        File("testdata/cross_stack_vectors.json"),
                    )
                    .firstOrNull { it.isFile }
            )
        val suite =
            coreJson.decodeFromString(
                CrossStackDeArrowEnvelope.serializer(),
                vectorFile.readText(Charsets.UTF_8),
            )
        assertTrue(suite.dearrowFallbackTitles.size >= 30)
        assertTrue(suite.dearrowThumbnailUrls.size >= 5)
        assertTrue(suite.dearrowPresentations.size >= 5)

        for (vec in suite.dearrowFallbackTitles) {
            val actual =
                dearrowResolveVideoPresentation(
                    videoId = TEST_VIDEO_ID,
                    originalTitle = vec.raw,
                    originalThumbnailUrl = null,
                    brandingLoaded = true,
                    branding = null,
                    showOriginal = false,
                )
            assertEquals(vec.expected, actual.displayTitle, vec.raw)
        }
        for (vec in suite.dearrowThumbnailUrls) {
            val thumbEntry =
                vec.timestamp?.let {
                    """[{"timestamp":$it,"original":false,"votes":1,"locked":false}]"""
                } ?: "[]"
            val parsedBranding =
                dearrowParsePrefixBrandingJson(
                        """{"${vec.videoId}":{"titles":[],"thumbnails":$thumbEntry}}""",
                        null,
                    )
                    ?.get(vec.videoId)
            val resolved =
                dearrowResolveVideoPresentation(
                    videoId = vec.videoId,
                    originalTitle = "Sample Title",
                    originalThumbnailUrl = null,
                    brandingLoaded = true,
                    branding = parsedBranding,
                    showOriginal = false,
                )
            assertEquals(
                vec.expected,
                resolved.primaryThumbnailUrl,
                "${vec.videoId}@${vec.timestamp}",
            )
        }
        for (vec in suite.dearrowPresentations) {
            val actual =
                dearrowResolveVideoPresentation(
                    videoId = vec.videoId,
                    originalTitle = vec.originalTitle,
                    originalThumbnailUrl = vec.originalThumbnailUrl,
                    brandingLoaded = vec.brandingLoaded,
                    branding = vec.branding?.toCore(),
                    showOriginal = vec.showOriginal,
                )
            assertEquals(vec.expected.videoId, actual.videoId, vec.name)
            assertEquals(vec.expected.displayTitle, actual.displayTitle, vec.name)
            assertEquals(vec.expected.titleSource, actual.titleSource.wireName(), vec.name)
            assertEquals(vec.expected.primaryThumbnailUrl, actual.primaryThumbnailUrl, vec.name)
            assertEquals(vec.expected.fallbackThumbnailUrl, actual.fallbackThumbnailUrl, vec.name)
            assertEquals(vec.expected.thumbnailSource, actual.thumbnailSource.wireName(), vec.name)
            assertEquals(vec.expected.hasOverride, actual.hasOverride, vec.name)
        }
    }
}
