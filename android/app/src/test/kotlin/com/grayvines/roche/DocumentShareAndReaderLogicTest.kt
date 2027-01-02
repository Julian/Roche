package com.grayvines.roche

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import com.grayvines.roche.core.LOCAL_EPUB_SCHEME
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.ui.reader.EpubJumpLocation
import com.grayvines.roche.ui.reader.EpubScrollRestoreTarget
import com.grayvines.roche.ui.reader.ParsedArticleBlocksState
import com.grayvines.roche.ui.reader.READER_AUTO_FINISH_SCROLL_THRESHOLD
import com.grayvines.roche.ui.reader.buildHighlightedSearchSnippet
import com.grayvines.roche.ui.reader.pushEpubJumpHistory
import com.grayvines.roche.ui.reader.resolveEpubAnchorBlockIndex
import com.grayvines.roche.ui.reader.resolveEpubScrollRestoreTarget
import com.grayvines.roche.ui.reader.resolveInitialEpubSpineIndex
import com.grayvines.roche.ui.reader.shouldAutoFinishEpubChapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import uniffi.roche_core.EpubReadingPosition
import uniffi.roche_core.EpubSpineItem

private const val MIME_EPUB = "application/epub+zip"
private const val MIME_TEXT_PLAIN = "text/plain"
private const val EPUB_STREAM_URI = "content://downloads/documents/55"
private const val ORIGIN_EPUB_URL = "https://books.example.com/handbook.epub"
private const val MEDIA_TYPE_XHTML = "application/xhtml+xml"
private const val FRAG_PROSE_SEC_TWO = "prose-sec-2"
private const val FRAG_BARE_SEC_TWO = "sec-2"
private const val ANCHOR_BLOCK_SEC_TWO = 4
private const val ANCHOR_BLOCK_LEGACY = 1
private const val PROGRESS_MID_RESTORE = 0.45
private const val PROGRESS_BELOW_THRESHOLD = 0.005
private const val PROGRESS_HALF = 0.5
private const val PROGRESS_TINY_DELTA = 0.004
private const val PROGRESS_DISTINCT = 0.25
private const val EXPECTED_NONCE_HEX_LENGTH = 32
private const val JUMP_HISTORY_CAP = 20
private const val JUMP_HISTORY_PUSH_COUNT = 25
private const val JUMP_HISTORY_EVICTED_COUNT = 5
private const val HIGHLIGHT_FIRST_START = 4
private const val HIGHLIGHT_FIRST_END = 9
private const val HIGHLIGHT_SECOND_START = 23
private const val HIGHLIGHT_SECOND_END = 28
private const val OUT_OF_BOUNDS_SPINE = 99u

private class ShareStubContext : ContextWrapper(null) {
    override fun getApplicationContext(): Context = this
}

class DocumentShareAndReaderLogicTest {

    @Test
    fun `resolveShareTarget routes document opml and feed view aliases without misrouting documents`() {
        val docTarget =
            resolveShareTarget(Intent.ACTION_VIEW, "com.grayvines.roche.ViewImportDocumentAlias")
        assertEquals(ShareTarget.IMPORT_DOCUMENT, docTarget)
        assertNotEquals(ShareTarget.SUBSCRIBE_FEED, docTarget)
        assertEquals(
            ShareTarget.IMPORT_DOCUMENT,
            resolveShareTarget(Intent.ACTION_VIEW, "com.grayvines.roche.viewimportdocumentalias"),
        )
        assertEquals(
            ShareTarget.IMPORT_OPML,
            resolveShareTarget(Intent.ACTION_VIEW, "com.grayvines.roche.ViewImportOpmlAlias"),
        )
        assertEquals(
            ShareTarget.SUBSCRIBE_FEED,
            resolveShareTarget(Intent.ACTION_VIEW, "com.grayvines.roche.ViewSubscribeFeedAlias"),
        )
        assertEquals(
            ShareTarget.CATALOG_QUEUE,
            resolveShareTarget(Intent.ACTION_SEND, "com.grayvines.roche.ShareCatalogQueueAlias"),
        )
        assertEquals(
            ShareTarget.WANT_TO_READ,
            resolveShareTarget(Intent.ACTION_SEND, "com.grayvines.roche.ShareWantToReadAlias"),
        )
    }

    @Test
    fun `ShareIntentParser extracts application epub stream and blocks localepub scheme in text`() {
        val localStream =
            checkNotNull(
                extractSharedContent(
                    action = Intent.ACTION_SEND,
                    mimeType = MIME_EPUB,
                    streamUri = EPUB_STREAM_URI,
                    streamDisplayName = "Designing_Data_Intensive.epub",
                )
            )
        assertTrue(localStream.url.startsWith(LOCAL_EPUB_SCHEME))
        assertTrue(localStream.url.endsWith(".epub"))
        assertEquals("Designing_Data_Intensive", localStream.title)
        assertEquals(ContentType.EPUB, localStream.forcedContentType)
        assertEquals(EPUB_STREAM_URI, localStream.epubStreamUri)
        assertEquals(EPUB_STREAM_URI, localStream.documentStreamUri)
        assertNull(localStream.pdfStreamUri)

        val withOriginUrl =
            checkNotNull(
                extractSharedContent(
                    action = Intent.ACTION_SEND,
                    mimeType = MIME_EPUB,
                    originatingUri = ORIGIN_EPUB_URL,
                    streamUri = EPUB_STREAM_URI,
                    streamDisplayName = "Handbook.epub",
                )
            )
        assertEquals(ORIGIN_EPUB_URL, withOriginUrl.url)
        assertEquals(ContentType.EPUB, withOriginUrl.forcedContentType)
        assertEquals(EPUB_STREAM_URI, withOriginUrl.epubStreamUri)

        assertTrue("localepub:" in DISALLOWED_SHARE_URI_SCHEMES)
        assertNull(
            extractSharedContent(
                action = Intent.ACTION_SEND,
                mimeType = MIME_TEXT_PLAIN,
                extraText = "localepub://book-1/doc.epub",
            )
        )
        assertNull(
            extractSharedContent(
                action = Intent.ACTION_SEND,
                mimeType = MIME_TEXT_PLAIN,
                extraText = "localepub://https://example.com/spoof",
            )
        )
    }

    @Test
    fun `open reader nonce extras and AppGraph pending handoff are single-use and reject forged nonces`() {
        val extras = mutableMapOf(EXTRA_OPEN_READER_NONCE to "  nonce-abc-123  ")
        assertEquals("nonce-abc-123", consumeOpenReaderNonceExtras(extras::get, extras::remove))
        assertNull(extras[EXTRA_OPEN_READER_NONCE])
        assertNull(consumeOpenReaderNonceExtras(extras::get, extras::remove))

        val blankExtras = mutableMapOf(EXTRA_OPEN_READER_NONCE to "   ")
        assertNull(consumeOpenReaderNonceExtras(blankExtras::get, blankExtras::remove))
        assertNull(blankExtras[EXTRA_OPEN_READER_NONCE])

        AppGraph(ShareStubContext()).use { graph ->
            assertThrows(IllegalArgumentException::class.java) {
                graph.enqueuePendingReaderOpen("   ")
            }
            val nonce = graph.enqueuePendingReaderOpen("  entry-epub-7  ", "  Imported \"Book\"  ")
            assertEquals(EXPECTED_NONCE_HEX_LENGTH, nonce.length)
            assertNull(graph.consumePendingReaderOpen(null))
            assertNull(graph.consumePendingReaderOpen(""))
            assertNull(graph.consumePendingReaderOpen("   "))
            assertNull(graph.consumePendingReaderOpen("forged-nonce-0000"))

            val consumed = checkNotNull(graph.consumePendingReaderOpen(nonce))
            assertEquals(
                PendingReaderOpenRequest(
                    nonce = nonce,
                    entryId = "entry-epub-7",
                    statusMessage = "Imported \"Book\"",
                ),
                consumed,
            )
            assertNull(graph.consumePendingReaderOpen(nonce))
        }
    }

    @Test
    fun `resolveInitialEpubSpineIndex and scroll restore target prioritize chapter progress over fragment`() {
        val spine =
            listOf(
                spineItem(0, linear = false),
                spineItem(1, linear = true),
                spineItem(2, linear = true),
            )
        assertEquals(0, resolveInitialEpubSpineIndex(emptyList(), savedPosition = null))
        assertEquals(1, resolveInitialEpubSpineIndex(spine, savedPosition = null))
        assertEquals(
            0,
            resolveInitialEpubSpineIndex(
                listOf(spineItem(0, linear = false), spineItem(1, linear = false)),
                savedPosition = null,
            ),
        )
        assertEquals(
            2,
            resolveInitialEpubSpineIndex(
                spine,
                EpubReadingPosition(2u, PROGRESS_MID_RESTORE, null, null),
            ),
        )
        assertEquals(
            2,
            resolveInitialEpubSpineIndex(
                spine,
                EpubReadingPosition(OUT_OF_BOUNDS_SPINE, 0.0, null, null),
            ),
        )

        assertEquals(
            EpubScrollRestoreTarget.Fraction(PROGRESS_MID_RESTORE),
            resolveEpubScrollRestoreTarget(PROGRESS_MID_RESTORE, FRAG_PROSE_SEC_TWO),
        )
        assertEquals(
            EpubScrollRestoreTarget.Fragment(FRAG_BARE_SEC_TWO),
            resolveEpubScrollRestoreTarget(0.0, "#$FRAG_BARE_SEC_TWO"),
        )
        assertEquals(
            EpubScrollRestoreTarget.Fragment(FRAG_PROSE_SEC_TWO),
            resolveEpubScrollRestoreTarget(PROGRESS_BELOW_THRESHOLD, FRAG_PROSE_SEC_TWO),
        )
        assertEquals(
            EpubScrollRestoreTarget.Fragment(FRAG_PROSE_SEC_TWO),
            resolveEpubScrollRestoreTarget(Double.NaN, FRAG_PROSE_SEC_TWO),
        )
        assertEquals(EpubScrollRestoreTarget.Top, resolveEpubScrollRestoreTarget(0.0, null))
        assertEquals(EpubScrollRestoreTarget.Top, resolveEpubScrollRestoreTarget(0.0, "  #  "))
    }

    @Test
    fun `resolveEpubAnchorBlockIndex resolves exact bare hash-prefixed and prose-stripped anchors`() {
        val parsedState =
            ParsedArticleBlocksState(
                blocks = emptyList(),
                isParsing = false,
                anchorBlockIndices =
                    mapOf(
                        FRAG_PROSE_SEC_TWO to ANCHOR_BLOCK_SEC_TWO,
                        "legacy" to ANCHOR_BLOCK_LEGACY,
                    ),
            )
        assertEquals(
            ANCHOR_BLOCK_SEC_TWO,
            resolveEpubAnchorBlockIndex(FRAG_PROSE_SEC_TWO, parsedState),
        )
        assertEquals(
            ANCHOR_BLOCK_SEC_TWO,
            resolveEpubAnchorBlockIndex(FRAG_BARE_SEC_TWO, parsedState),
        )
        assertEquals(
            ANCHOR_BLOCK_SEC_TWO,
            resolveEpubAnchorBlockIndex("#$FRAG_BARE_SEC_TWO", parsedState),
        )
        assertEquals(ANCHOR_BLOCK_LEGACY, resolveEpubAnchorBlockIndex("prose-legacy", parsedState))
        assertNull(resolveEpubAnchorBlockIndex("missing", parsedState))
        assertNull(resolveEpubAnchorBlockIndex("   ", parsedState))
    }

    @Test
    fun `shouldAutoFinishEpubChapter respects last linear spine index and session guards`() {
        val linearFlags = listOf(true, true, false)
        assertTrue(evalAutoFinish(linearFlags, spineIndex = 1))
        assertTrue(
            evalAutoFinish(
                linearFlags,
                spineIndex = 1,
                chapterProgress = PROGRESS_HALF,
                atBottom = true,
            )
        )
        assertFalse(evalAutoFinish(linearFlags, spineIndex = 1, suppressAutoFinish = true))
        assertFalse(evalAutoFinish(linearFlags, spineIndex = 1, isAlreadyFinished = true))
        assertFalse(evalAutoFinish(linearFlags, spineIndex = 1, hasAutoFinishedThisSession = true))
        assertFalse(evalAutoFinish(linearFlags, spineIndex = 1, hasUserScrolled = false))
        assertFalse(evalAutoFinish(linearFlags, spineIndex = 0, atBottom = true))
        assertFalse(evalAutoFinish(linearFlags, spineIndex = 2, atBottom = true))
    }

    @Test
    fun `pushEpubJumpHistory deduplicates consecutive locations and caps at twenty`() {
        val loc1 =
            EpubJumpLocation(spineIndex = 0, chapterProgress = PROGRESS_HALF, fragment = null)
        val nearDup =
            EpubJumpLocation(
                spineIndex = 0,
                chapterProgress = PROGRESS_HALF + PROGRESS_TINY_DELTA,
                fragment = null,
            )
        val distinct =
            EpubJumpLocation(spineIndex = 0, chapterProgress = PROGRESS_DISTINCT, fragment = null)

        var history = pushEpubJumpHistory(emptyList(), loc1)
        history = pushEpubJumpHistory(history, nearDup)
        assertEquals(listOf(loc1), history)
        history = pushEpubJumpHistory(history, distinct)
        assertEquals(listOf(loc1, distinct), history)

        var capped = emptyList<EpubJumpLocation>()
        for (idx in 0..<JUMP_HISTORY_PUSH_COUNT) {
            capped = pushEpubJumpHistory(capped, EpubJumpLocation(idx, 0.0, null))
        }
        assertEquals(JUMP_HISTORY_CAP, capped.size)
        assertEquals(JUMP_HISTORY_EVICTED_COUNT, capped.first().spineIndex)
        assertEquals(JUMP_HISTORY_PUSH_COUNT - 1, capped.last().spineIndex)
        assertTrue(pushEpubJumpHistory(capped, loc1, maxSize = 0).isEmpty())
    }

    @Test
    fun `buildHighlightedSearchSnippet highlights matches and handles Turkish dotted I safely`() {
        val bg = Color.Yellow
        val fg = Color.Black
        val snippet = "The roche reader syncs ROCHE books."
        val highlighted = buildHighlightedSearchSnippet(snippet, "  roche ", bg, fg)
        assertEquals(snippet, highlighted.text)
        assertEquals(2, highlighted.spanStyles.size)
        assertEquals(HIGHLIGHT_FIRST_START, highlighted.spanStyles[0].start)
        assertEquals(HIGHLIGHT_FIRST_END, highlighted.spanStyles[0].end)
        assertEquals(bg, highlighted.spanStyles[0].item.background)
        assertEquals(fg, highlighted.spanStyles[0].item.color)
        assertEquals(FontWeight.SemiBold, highlighted.spanStyles[0].item.fontWeight)
        assertEquals(HIGHLIGHT_SECOND_START, highlighted.spanStyles[1].start)
        assertEquals(HIGHLIGHT_SECOND_END, highlighted.spanStyles[1].end)

        assertTrue(buildHighlightedSearchSnippet(snippet, "   ", bg, fg).spanStyles.isEmpty())
        assertTrue(buildHighlightedSearchSnippet("", "roche", bg, fg).spanStyles.isEmpty())

        val turkishSnippet = "Prefix İSTANBUL target word here."
        val turkishResult = buildHighlightedSearchSnippet(turkishSnippet, "target", bg, fg)
        assertEquals(turkishSnippet, turkishResult.text)
        assertTrue(turkishResult.spanStyles.isEmpty())
    }

    private fun evalAutoFinish(
        linearFlags: List<Boolean>,
        spineIndex: Int,
        chapterProgress: Double = READER_AUTO_FINISH_SCROLL_THRESHOLD,
        atBottom: Boolean = false,
        hasUserScrolled: Boolean = true,
        isAlreadyFinished: Boolean = false,
        suppressAutoFinish: Boolean = false,
        hasAutoFinishedThisSession: Boolean = false,
    ): Boolean =
        shouldAutoFinishEpubChapter(
            linearFlags = linearFlags,
            currentSpineIndex = spineIndex,
            chapterProgress = chapterProgress,
            atBottom = atBottom,
            hasUserScrolled = hasUserScrolled,
            isAlreadyFinished = isAlreadyFinished,
            suppressAutoFinish = suppressAutoFinish,
            hasAutoFinishedThisSession = hasAutoFinishedThisSession,
        )

    private fun spineItem(index: Int, linear: Boolean): EpubSpineItem =
        EpubSpineItem(
            index = index.toUInt(),
            idref = "item-$index",
            path = "OEBPS/ch$index.xhtml",
            mediaType = MEDIA_TYPE_XHTML,
            linear = linear,
        )
}
