package com.grayvines.roche.ui.components

import com.grayvines.roche.data.dearrow.DeArrowVideoState
import com.grayvines.roche.media.ImageSecurityInterceptor
import com.grayvines.roche.media.RocheImageModel
import com.grayvines.roche.media.buildEntryImageModels
import java.io.IOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import uniffi.roche_core.DeArrowBranding

private const val HTTP_OK = 200
private const val HTTP_NO_CONTENT = 204
private const val DEARROW_THUMB =
    "https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=42.5"
private const val YT_THUMB = "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"
private const val FEED_FALLBACK_THUMB = "https://cdn.example.com/fallback.jpg"

class DeArrowUiAndImageTest {

    @Test
    fun `replaceAccessibilityTitle handles inline math delimiters and avoids replacing channel name`() {
        assertEquals(
            "Clean Title, Veritasium, 5 minutes ago",
            replaceAccessibilityTitle(
                accessibilityLabel = "SHOCKING x^2 VIDEO, Veritasium, 5 minutes ago",
                originalTitle = "SHOCKING \$x^2\$ VIDEO",
                displayTitle = "Clean Title",
            ),
        )
        assertEquals(
            "Clean Title, Channel Name, 2 hours ago",
            replaceAccessibilityTitle(
                accessibilityLabel = "Channel Name, Channel Name, 2 hours ago",
                originalTitle = "Channel Name",
                displayTitle = "Clean Title",
            ),
        )
        assertEquals(
            "Original Label",
            replaceAccessibilityTitle(
                accessibilityLabel = "Original Label",
                originalTitle = "Same",
                displayTitle = "Same",
            ),
        )
        // Short titles must not corrupt earlier metadata prefixes like "A tier" or "Now playing".
        assertEquals(
            "#1, A tier, Clean Title, Channel",
            replaceAccessibilityTitle(
                accessibilityLabel = "#1, A tier, A, Channel",
                originalTitle = "A",
                displayTitle = "Clean Title",
            ),
        )
        assertEquals(
            "Now playing, Clean Title, Channel",
            replaceAccessibilityTitle(
                accessibilityLabel = "Now playing, Now, Channel",
                originalTitle = "Now",
                displayTitle = "Clean Title",
            ),
        )
    }

    @Test
    fun `buildActiveDeArrowUiResult preserves override flags in showOriginal and ignores wrong videoId`() {
        val hitBranding =
            DeArrowBranding(
                videoId = "dQw4w9WgXcQ",
                title = "Crowdsourced Clean Title",
                titleIsOriginal = false,
                thumbnailTimestamp = 42.5,
                thumbnailIsOriginal = false,
                thumbnailIsCrowdsourced = true,
                thumbnailUrl = DEARROW_THUMB,
            )
        val active =
            buildActiveDeArrowUiResult(
                videoId = "dQw4w9WgXcQ",
                originalTitle = "SHOCKING VIDEO!!!",
                originalThumbnailUrl = YT_THUMB,
                videoState = DeArrowVideoState(brandingLoaded = true, branding = hitBranding),
            )
        assertEquals("Crowdsourced Clean Title", active.displayTitle)
        assertEquals(DEARROW_THUMB, active.primaryThumbnailUrl)
        assertEquals(YT_THUMB, active.fallbackThumbnailUrl)
        assertTrue(active.hasTitleOverride)
        assertTrue(active.hasThumbnailOverride)
        assertTrue(active.isDeArrowThumbnail)
        assertNotNull(active.onToggleShowOriginal)

        val showingOriginal =
            buildActiveDeArrowUiResult(
                videoId = "dQw4w9WgXcQ",
                originalTitle = "SHOCKING VIDEO!!!",
                originalThumbnailUrl = YT_THUMB,
                videoState =
                    DeArrowVideoState(
                        brandingLoaded = true,
                        branding = hitBranding,
                        showOriginal = true,
                    ),
            )
        assertEquals("SHOCKING VIDEO!!!", showingOriginal.displayTitle)
        assertEquals(YT_THUMB, showingOriginal.primaryThumbnailUrl)
        assertTrue(showingOriginal.hasTitleOverride)
        assertTrue(showingOriginal.hasThumbnailOverride)
        assertFalse(showingOriginal.isDeArrowThumbnail)
        assertTrue(showingOriginal.isShowingOriginal)
        assertNotNull(showingOriginal.onToggleShowOriginal)

        // Mismatched branding videoId must be ignored by core presentation resolver.
        val mismatched =
            buildActiveDeArrowUiResult(
                videoId = "9bZkp7q19f0",
                originalTitle = "Clean Original",
                originalThumbnailUrl = YT_THUMB,
                videoState = DeArrowVideoState(brandingLoaded = true, branding = hitBranding),
            )
        assertEquals("Clean Original", mismatched.displayTitle)
        assertFalse(mismatched.hasTitleOverride)
    }

    @Test
    fun `inactiveDeArrowUiResult falls back to deterministic YouTube thumbnail when DeArrow is disabled`() {
        val missingThumb =
            inactiveDeArrowUiResult(
                videoId = "dQw4w9WgXcQ",
                originalTitle = "Video Title",
                originalThumbnailUrl = null,
            )
        assertEquals(YT_THUMB, missingThumb.primaryThumbnailUrl)
        assertEquals(null, missingThumb.fallbackThumbnailUrl)
        assertFalse(missingThumb.hasOverride)
        assertFalse(missingThumb.isDeArrowThumbnail)

        val customThumb =
            inactiveDeArrowUiResult(
                videoId = "dQw4w9WgXcQ",
                originalTitle = "Video Title",
                originalThumbnailUrl = FEED_FALLBACK_THUMB,
            )
        assertEquals(FEED_FALLBACK_THUMB, customThumb.primaryThumbnailUrl)
        assertEquals(YT_THUMB, customThumb.fallbackThumbnailUrl)

        val nonYoutube =
            inactiveDeArrowUiResult(
                videoId = null,
                originalTitle = "Article Title",
                originalThumbnailUrl = null,
            )
        assertEquals(null, nonYoutube.primaryThumbnailUrl)
        assertEquals(null, nonYoutube.fallbackThumbnailUrl)
    }

    @Test
    fun `buildEntryImageModels puts leading DeArrow thumbnail ahead of serverMediaId with fallbacks`() {
        val withDeArrow =
            buildEntryImageModels(
                leadingPublicUrls = listOf(DEARROW_THUMB),
                serverMediaId = "media-123",
                fallbackPublicUrls = listOf(YT_THUMB, FEED_FALLBACK_THUMB),
            )
        assertEquals(
            listOf(
                RocheImageModel.PublicImage(DEARROW_THUMB),
                RocheImageModel.ServerMediaImage("media-123"),
                RocheImageModel.PublicImage(YT_THUMB),
                RocheImageModel.PublicImage(FEED_FALLBACK_THUMB),
            ),
            withDeArrow,
        )

        val withoutDeArrow =
            buildEntryImageModels(
                leadingPublicUrls = emptyList(),
                serverMediaId = "media-123",
                fallbackPublicUrls = listOf(YT_THUMB),
            )
        assertEquals(
            listOf(
                RocheImageModel.ServerMediaImage("media-123"),
                RocheImageModel.PublicImage(YT_THUMB),
            ),
            withoutDeArrow,
        )
    }

    @Test
    fun `ImageSecurityInterceptor rejects HTTP 204 and empty bodies for DeArrow thumbnail fallback`() {
        val client =
            OkHttpClient.Builder()
                .addInterceptor(ImageSecurityInterceptor())
                .addInterceptor { chain ->
                    val req = chain.request()
                    when (req.url.encodedPath) {
                        "/no-content" ->
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(HTTP_NO_CONTENT)
                                .message("No Content")
                                .header("Content-Type", "image/webp")
                                .body(ByteArray(0).toResponseBody("image/webp".toMediaType()))
                                .build()
                        "/empty-length" ->
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(HTTP_OK)
                                .message("OK")
                                .header("Content-Type", "image/webp")
                                .body(ByteArray(0).toResponseBody("image/webp".toMediaType()))
                                .build()
                        "/chunked-empty" ->
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(HTTP_OK)
                                .message("OK")
                                .header("Content-Type", "image/webp")
                                .body(
                                    object : ResponseBody() {
                                        override fun contentType() = "image/webp".toMediaType()

                                        override fun contentLength() = -1L

                                        override fun source(): BufferedSource = Buffer()
                                    }
                                )
                                .build()
                        else -> error("unexpected path ${req.url.encodedPath}")
                    }
                }
                .build()

        assertThrows(IOException::class.java) {
            client
                .newCall(Request.Builder().url("https://dearrow-thumb.ajay.app/no-content").build())
                .execute()
        }
        assertThrows(IOException::class.java) {
            client
                .newCall(
                    Request.Builder().url("https://dearrow-thumb.ajay.app/empty-length").build()
                )
                .execute()
        }
        val chunkedResponse =
            client
                .newCall(
                    Request.Builder().url("https://dearrow-thumb.ajay.app/chunked-empty").build()
                )
                .execute()
        assertThrows(IOException::class.java) {
            chunkedResponse.use { it.body.bytes() }
        }
    }
}
