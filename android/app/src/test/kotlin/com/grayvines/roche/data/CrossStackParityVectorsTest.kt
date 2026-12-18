package com.grayvines.roche.data

import com.grayvines.roche.core.canonicalArxivAbstractUrl
import com.grayvines.roche.core.extractArxivIdFromText
import com.grayvines.roche.core.extractDoiFromText
import com.grayvines.roche.core.extractMetadataFromPlainText
import com.grayvines.roche.core.mergeEntryMetadataJson
import com.grayvines.roche.core.normalizeIsbn
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.parseMetadataJsonObject
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.boards.HackerNewsBoardAdapter
import com.grayvines.roche.data.sync.BoardItemStateSnapshot
import com.grayvines.roche.data.sync.resolveMergedBoardItemState
import java.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@Serializable
internal data class BoardItemStateVectorFixture(
    @SerialName("seen_at") val seenAt: String? = null,
    @SerialName("dismissed_at") val dismissedAt: String? = null,
    @SerialName("last_seen_in_snapshot_at") val lastSeenInSnapshotAt: String,
    @SerialName("updated_at") val updatedAt: String,
    val hlc: String,
)

@Serializable
internal data class BoardItemStateScenarioVector(
    val name: String,
    val now: String,
    val existing: BoardItemStateVectorFixture,
    val incoming: BoardItemStateVectorFixture,
    val expected: BoardItemStateVectorFixture,
)

@Serializable
internal data class InlineMathVector(
    val input: String,
    val expected: String,
)

@Serializable
internal data class TextIdentifierVector(
    val text: String,
    val expected: String? = null,
)

@Serializable
internal data class IsbnVector(
    val raw: String,
    val expected: String? = null,
)

@Serializable
internal data class DocumentIdentifiersSuite(
    val dois: List<TextIdentifierVector>,
    @SerialName("arxiv_from_text") val arxivFromText: List<TextIdentifierVector>,
    @SerialName("isbn_normalizations") val isbnNormalizations: List<IsbnVector>,
)

@Serializable
internal data class PlainTextAuthorsVector(
    val name: String,
    val text: String,
    @SerialName("expected_authors") val expectedAuthors: List<String>,
)

@Serializable
internal data class DocumentHeuristicsSuite(
    @SerialName("plain_text_authors") val plainTextAuthors: List<PlainTextAuthorsVector>
)

@Serializable
internal data class ExpectedHnItemVector(
    @SerialName("external_id") val externalId: String,
    val title: String,
    val url: String,
    @SerialName("discussion_url") val discussionUrl: String,
    val author: String? = null,
    val domain: String? = null,
    val score: Int? = null,
    @SerialName("comment_count") val commentCount: Int? = null,
    @SerialName("published_at") val publishedAt: String? = null,
)

@Serializable
internal data class HackerNewsItemVector(
    val name: String,
    @SerialName("raw_json") val rawJson: String,
    val expected: ExpectedHnItemVector? = null,
)

@Serializable
internal data class ArxivCanonicalUrlVector(
    val input: String,
    val expected: String? = null,
)

@Serializable
internal data class ExpectedDiscussionItemVector(
    val source: String,
    val url: String,
    @SerialName("external_id") val externalId: String? = null,
    val label: String? = null,
)

@Serializable
internal data class DiscussionMergeVector(
    val name: String,
    val existing: List<JsonElement>,
    val incoming: List<JsonElement>,
    @SerialName("expected_items") val expectedItems: List<ExpectedDiscussionItemVector>,
)

@Serializable
internal data class BoardAdaptersSuite(
    @SerialName("hacker_news_items") val hackerNewsItems: List<HackerNewsItemVector>,
    @SerialName("arxiv_canonical_urls") val arxivCanonicalUrls: List<ArxivCanonicalUrlVector>,
    @SerialName("discussion_merges") val discussionMerges: List<DiscussionMergeVector>,
)

@Serializable
internal data class ParityCrossStackVectors(
    @SerialName("board_item_states") val boardItemStates: List<BoardItemStateScenarioVector>,
    @SerialName("inline_math") val inlineMath: List<InlineMathVector>,
    @SerialName("document_identifiers") val documentIdentifiers: DocumentIdentifiersSuite,
    @SerialName("document_heuristics") val documentHeuristics: DocumentHeuristicsSuite,
    @SerialName("board_adapters") val boardAdapters: BoardAdaptersSuite,
)

class CrossStackParityVectorsTest {
    @Test
    fun `board item state CRDT merges match Rust golden vectors`() {
        val cases = loadCrossStackVectors(ParityCrossStackVectors.serializer()).boardItemStates
        assertTrue(cases.size >= MIN_BOARD_ITEM_STATE_VECTORS)
        for (case in cases) {
            val nowInstant = Instant.parse(case.now)
            val existing = case.existing.toSnapshot()
            val incoming = case.incoming.toSnapshot()
            val expected = case.expected.toSnapshot()
            val actual = resolveMergedBoardItemState(existing, incoming, nowInstant)
            assertBoardItemStateEquals(expected, actual, case.name)
            if (existing.hlc == incoming.hlc) {
                val reversed = resolveMergedBoardItemState(incoming, existing, nowInstant)
                assertBoardItemStateEquals(expected, reversed, "${case.name} (commutative)")
            }
        }
    }

    @Test
    fun `inline math plain-text stripping matches Rust golden vectors`() {
        val cases = loadCrossStackVectors(ParityCrossStackVectors.serializer()).inlineMath
        assertTrue(cases.size >= MIN_INLINE_MATH_VECTORS)
        for (case in cases) {
            assertEquals(
                case.expected,
                stripInlineMathDelimiters(case.input),
                "inline_math mismatch for '${case.input}'",
            )
        }
    }

    @Test
    fun `document identifiers and heuristics match Rust golden vectors`() {
        val vectors = loadCrossStackVectors(ParityCrossStackVectors.serializer())
        val ids = vectors.documentIdentifiers
        assertTrue(ids.dois.size >= MIN_DOI_VECTORS)
        for (case in ids.dois) {
            assertEquals(case.expected, extractDoiFromText(case.text), "doi '${case.text}'")
        }
        assertTrue(ids.arxivFromText.size >= MIN_ARXIV_TEXT_VECTORS)
        for (case in ids.arxivFromText) {
            assertEquals(
                case.expected,
                extractArxivIdFromText(case.text),
                "arxiv '${case.text}'",
            )
        }
        assertTrue(ids.isbnNormalizations.size >= MIN_ISBN_VECTORS)
        for (case in ids.isbnNormalizations) {
            assertEquals(case.expected, normalizeIsbn(case.raw), "isbn '${case.raw}'")
        }

        val heuristics = vectors.documentHeuristics.plainTextAuthors
        assertTrue(heuristics.size >= MIN_HEURISTICS_VECTORS)
        for (case in heuristics) {
            assertEquals(
                case.expectedAuthors,
                extractMetadataFromPlainText(case.text).authors,
                "document_heuristics '${case.name}'",
            )
        }
    }

    @Test
    fun `board adapters arXiv canonicalization and discussion merges match Rust golden vectors`() {
        val suite = loadCrossStackVectors(ParityCrossStackVectors.serializer()).boardAdapters
        assertTrue(suite.hackerNewsItems.size >= MIN_HN_ITEM_VECTORS)
        for (case in suite.hackerNewsItems) {
            assertHackerNewsItemVector(case)
        }

        assertTrue(suite.arxivCanonicalUrls.size >= MIN_ARXIV_CANON_VECTORS)
        for (case in suite.arxivCanonicalUrls) {
            assertEquals(
                case.expected,
                canonicalArxivAbstractUrl(case.input),
                "arxiv_canonical_urls '${case.input}'",
            )
        }

        assertTrue(suite.discussionMerges.isNotEmpty())
        for (case in suite.discussionMerges) {
            assertDiscussionMergeVector(case)
        }
    }
}

private fun assertDiscussionMergeVector(case: DiscussionMergeVector) {
    val existingJson = JsonObject(mapOf("discussions" to JsonArray(case.existing))).toString()
    val incomingObj = JsonObject(mapOf("discussions" to JsonArray(case.incoming)))
    val mergedJson = mergeEntryMetadataJson(existingJson, incomingObj, incomingWins = false)
    val merged =
        parseMetadataJsonObject(mergedJson)?.get("discussions") as? JsonArray
            ?: JsonArray(emptyList())
    assertEquals(case.expectedItems.size, merged.size, "discussion_merges count '${case.name}'")
    for ((actualEl, exp) in merged.zip(case.expectedItems)) {
        val obj = checkNotNull(actualEl as? JsonObject) { "${case.name}: expected JsonObject" }
        assertEquals(
            exp.source,
            obj["source"]?.jsonPrimitive?.contentOrNull,
            "${case.name}: source",
        )
        assertEquals(exp.url, obj["url"]?.jsonPrimitive?.contentOrNull, "${case.name}: url")
        assertEquals(
            exp.externalId,
            obj["external_id"]?.jsonPrimitive?.contentOrNull,
            "${case.name}: external_id",
        )
        assertEquals(exp.label, obj["label"]?.jsonPrimitive?.contentOrNull, "${case.name}: label")
    }
}

private fun assertHackerNewsItemVector(case: HackerNewsItemVector) {
    val parsed = HackerNewsBoardAdapter.parseStoryItem(case.rawJson)
    val exp = case.expected
    if (exp == null) {
        assertNull(parsed, "expected null for '${case.name}'")
        return
    }
    assertNotNull(parsed, "expected non-null for '${case.name}'")
    val item = checkNotNull(parsed)
    assertEquals(exp.externalId, item.externalId, case.name)
    assertEquals(exp.title, item.title, case.name)
    assertEquals(exp.url, item.url, case.name)
    assertEquals(exp.discussionUrl, item.discussionUrl, case.name)
    assertEquals(exp.author, item.author, case.name)
    assertEquals(exp.domain, item.domain, case.name)
    assertEquals(exp.score, item.score, case.name)
    assertEquals(exp.commentCount, item.commentCount, case.name)
    assertOptionalInstantEquals(exp.publishedAt, item.publishedAt, "${case.name}: publishedAt")
}

private fun BoardItemStateVectorFixture.toSnapshot(): BoardItemStateSnapshot =
    BoardItemStateSnapshot(
        seenAt = seenAt,
        dismissedAt = dismissedAt,
        lastSeenInSnapshotAt = lastSeenInSnapshotAt,
        updatedAt = updatedAt,
        hlc = hlc,
    )

private fun assertBoardItemStateEquals(
    expected: BoardItemStateSnapshot,
    actual: BoardItemStateSnapshot,
    label: String,
) {
    assertEquals(expected.hlc, actual.hlc, "$label: hlc")
    assertOptionalInstantEquals(expected.seenAt, actual.seenAt, "$label: seenAt")
    assertOptionalInstantEquals(expected.dismissedAt, actual.dismissedAt, "$label: dismissedAt")
    assertOptionalInstantEquals(
        expected.lastSeenInSnapshotAt,
        actual.lastSeenInSnapshotAt,
        "$label: lastSeenInSnapshotAt",
    )
    assertOptionalInstantEquals(expected.updatedAt, actual.updatedAt, "$label: updatedAt")
}

private fun assertOptionalInstantEquals(expected: String?, actual: String?, label: String) {
    if (expected == null) {
        assertNull(actual, label)
    } else {
        assertNotNull(actual, label)
        val expectedInstant = checkNotNull(parseIsoInstant(expected)) { "$label: invalid expected" }
        val actualInstant = checkNotNull(parseIsoInstant(actual)) { "$label: invalid actual" }
        assertEquals(expectedInstant, actualInstant, label)
    }
}

private const val MIN_BOARD_ITEM_STATE_VECTORS = 5
private const val MIN_INLINE_MATH_VECTORS = 8
private const val MIN_DOI_VECTORS = 4
private const val MIN_ARXIV_TEXT_VECTORS = 5
private const val MIN_ISBN_VECTORS = 4
private const val MIN_HEURISTICS_VECTORS = 4
private const val MIN_HN_ITEM_VECTORS = 7
private const val MIN_ARXIV_CANON_VECTORS = 5
