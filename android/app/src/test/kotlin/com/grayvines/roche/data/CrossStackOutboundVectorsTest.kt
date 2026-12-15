package com.grayvines.roche.data

import com.grayvines.roche.core.isLocalPdfUrl
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.isSyncableTombstone
import com.grayvines.roche.data.sync.computeMembershipsDigest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import uniffi.roche_core_ffi.FfiMembershipPair
import uniffi.roche_core_ffi.FfiPollTelemetrySnapshot
import uniffi.roche_core_ffi.canonicalizeAndDigestMemberships
import uniffi.roche_core_ffi.crdtNormalizePollTelemetry
import uniffi.roche_core_ffi.syncProtocolLimits
import uniffi.roche_core_ffi.urlIsLocalPdf
import uniffi.roche_core_ffi.urlIsSyncableItem
import uniffi.roche_core_ffi.urlIsSyncablePublic
import uniffi.roche_core_ffi.urlIsSyncableTombstone

@Serializable
internal data class MembershipPairVector(
    @SerialName("collection_id") val collectionId: String,
    @SerialName("entry_id") val entryId: String,
)

@Serializable
internal data class CollectionMembershipsDigestVector(
    val name: String,
    val pairs: List<MembershipPairVector>,
    @SerialName("expected_digest") val expectedDigest: String,
)

@Serializable
internal data class SyncUrlFilterVector(
    val url: String,
    val expected: Boolean,
)

@Serializable
internal data class SyncTombstoneFilterVector(
    @SerialName("entity_type") val entityType: String,
    @SerialName("natural_key") val naturalKey: String,
    val expected: Boolean,
)

@Serializable
internal data class SyncUrlAndTombstoneFilteringSuite(
    @SerialName("item_urls") val itemUrls: List<SyncUrlFilterVector>,
    @SerialName("public_urls") val publicUrls: List<SyncUrlFilterVector>,
    val tombstones: List<SyncTombstoneFilterVector>,
)

@Serializable
internal data class OutboundCrossStackVectors(
    @SerialName("collection_memberships_digest")
    val collectionMembershipsDigest: List<CollectionMembershipsDigestVector>,
    @SerialName("sync_url_and_tombstone_filtering")
    val syncUrlAndTombstoneFiltering: SyncUrlAndTombstoneFilteringSuite,
)

class CrossStackOutboundVectorsTest {
    @Test
    fun `collection memberships digest vectors match Rust core via UniFFI`() {
        val cases = loadOutboundVectors().collectionMembershipsDigest
        assertTrue(cases.size >= MIN_MEMBERSHIP_DIGEST_VECTORS)
        val caseNames = cases.mapTo(HashSet()) { it.name }
        assertTrue("utf8_vs_utf16_collection_id_order" in caseNames)
        assertTrue("utf8_vs_utf16_entry_id_order" in caseNames)
        for (case in cases) {
            val ffiPairs = case.pairs.map { FfiMembershipPair(it.collectionId, it.entryId) }
            assertEquals(
                case.expectedDigest,
                canonicalizeAndDigestMemberships(ffiPairs),
                "canonicalizeAndDigestMemberships mismatch for '${case.name}'",
            )
            val kotlinPairs = case.pairs.map { it.collectionId to it.entryId }
            assertEquals(
                case.expectedDigest,
                computeMembershipsDigest(kotlinPairs),
                "computeMembershipsDigest mismatch for '${case.name}'",
            )
        }
    }

    @Test
    fun `sync url and tombstone filtering vectors match Rust core via UniFFI`() {
        val suite = loadOutboundVectors().syncUrlAndTombstoneFiltering
        assertTrue(suite.itemUrls.size >= MIN_SYNC_ITEM_URL_VECTORS)
        for (case in suite.itemUrls) {
            assertEquals(
                case.expected,
                urlIsSyncableItem(case.url),
                "urlIsSyncableItem mismatch for '${case.url}'",
            )
            assertEquals(
                case.expected,
                isSyncableItemUrl(case.url),
                "isSyncableItemUrl mismatch for '${case.url}'",
            )
        }

        assertTrue(suite.publicUrls.size >= MIN_SYNC_PUBLIC_URL_VECTORS)
        for (case in suite.publicUrls) {
            assertEquals(
                case.expected,
                urlIsSyncablePublic(case.url),
                "urlIsSyncablePublic mismatch for '${case.url}'",
            )
            assertEquals(
                case.expected,
                isSyncablePublicUrl(case.url),
                "isSyncablePublicUrl mismatch for '${case.url}'",
            )
        }

        assertTrue(suite.tombstones.size >= MIN_SYNC_TOMBSTONE_VECTORS)
        for (case in suite.tombstones) {
            assertEquals(
                case.expected,
                urlIsSyncableTombstone(case.entityType, case.naturalKey),
                "urlIsSyncableTombstone mismatch for (${case.entityType}, ${case.naturalKey})",
            )
            assertEquals(
                case.expected,
                isSyncableTombstone(case.entityType, case.naturalKey),
                "isSyncableTombstone mismatch for (${case.entityType}, ${case.naturalKey})",
            )
        }
    }

    @Test
    fun `syncProtocolLimits urlIsLocalPdf and crdtNormalizePollTelemetry match Rust core`() {
        val limits = syncProtocolLimits()
        assertEquals(64u, limits.maxGenerators)
        assertEquals(256u, limits.maxBoards)
        assertEquals(500u, limits.maxBoardSnapshotItems)
        assertEquals(512_000u, limits.maxInlineHtmlBytes)
        assertEquals(2_048u, limits.maxUrlLen)

        val localPdfUrls =
            listOf("localpdf://doc-1", "  LOCALPDF://Doc-2.pdf  ", "LocalPdf://nested/file")
        for (raw in localPdfUrls) {
            assertTrue(urlIsLocalPdf(raw), "expected urlIsLocalPdf=true for '$raw'")
            assertTrue(isLocalPdfUrl(raw), "expected isLocalPdfUrl=true for '$raw'")
        }
        val nonLocalPdfUrls =
            listOf("localpdf:/doc-1", "https://example.com/localpdf://doc-1", "", "   ")
        for (raw in nonLocalPdfUrls) {
            assertFalse(urlIsLocalPdf(raw), "expected urlIsLocalPdf=false for '$raw'")
            assertFalse(isLocalPdfUrl(raw), "expected isLocalPdfUrl=false for '$raw'")
        }

        val cleaned =
            crdtNormalizePollTelemetry(
                FfiPollTelemetrySnapshot(
                    lastPolledAt = "  2026-12-10T10:00:00Z  ",
                    lastPolledBy = "  peer-a  ",
                    lastError = "   ",
                    lastErrorBy = "peer-stale",
                    consecutiveFailures = 4,
                )
            )
        assertEquals("2026-12-10T10:00:00Z", cleaned.lastPolledAt)
        assertEquals("peer-a", cleaned.lastPolledBy)
        assertNull(cleaned.lastError)
        assertNull(cleaned.lastErrorBy)
        assertEquals(0, cleaned.consecutiveFailures)
    }
}

private const val MIN_MEMBERSHIP_DIGEST_VECTORS = 5
private const val MIN_SYNC_ITEM_URL_VECTORS = 15
private const val MIN_SYNC_PUBLIC_URL_VECTORS = 10
private const val MIN_SYNC_TOMBSTONE_VECTORS = 25

private fun loadOutboundVectors(): OutboundCrossStackVectors =
    loadCrossStackVectors(OutboundCrossStackVectors.serializer())
