package com.grayvines.roche.data

import com.grayvines.roche.core.parseIsoInstant
import java.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import uniffi.roche_core_ffi.FfiCollectionEntryMergeSnapshot
import uniffi.roche_core_ffi.FfiEditMergeAuthority
import uniffi.roche_core_ffi.FfiEntryBibliographicSnapshot
import uniffi.roche_core_ffi.FfiFeedTitleMergeInput
import uniffi.roche_core_ffi.FfiGeneratorMergeSnapshot
import uniffi.roche_core_ffi.FfiMergedEntryFields
import uniffi.roche_core_ffi.FfiPollTelemetrySnapshot
import uniffi.roche_core_ffi.crdtResolveEditMergeAuthority
import uniffi.roche_core_ffi.crdtResolveIncomingConsumptionLogId
import uniffi.roche_core_ffi.crdtResolveMergedCollectionEntry
import uniffi.roche_core_ffi.crdtResolveMergedEntryFields
import uniffi.roche_core_ffi.crdtResolveMergedFeedSourceTitle
import uniffi.roche_core_ffi.crdtResolveMergedPollTelemetry
import uniffi.roche_core_ffi.crdtResolveWinningGeneratorState

@Serializable
internal data class EntryBibliographicVectorFixture(
    val kind: String,
    val title: String,
    val creators: List<String>,
    val url: String? = null,
    @SerialName("published_at") val publishedAt: String? = null,
    @SerialName("release_year") val releaseYear: Int? = null,
    val summary: String? = null,
    @SerialName("thumbnail_url") val thumbnailUrl: String? = null,
    @SerialName("edited_hlc") val editedHlc: String? = null,
    val hlc: String,
)

@Serializable
internal data class ExpectedMergedEntryFieldsVector(
    val authority: String,
    val kind: String,
    val title: String,
    val creators: List<String>,
    val url: String? = null,
    @SerialName("published_at") val publishedAt: String? = null,
    @SerialName("release_year") val releaseYear: Int? = null,
    val summary: String? = null,
    @SerialName("thumbnail_url") val thumbnailUrl: String? = null,
    @SerialName("edited_hlc") val editedHlc: String? = null,
    val hlc: String,
    @SerialName("metadata_incoming_wins") val metadataIncomingWins: Boolean,
    @SerialName("content_incoming_wins") val contentIncomingWins: Boolean,
)

@Serializable
internal data class EntryBibliographicMergeVector(
    val name: String,
    val now: String,
    @SerialName("local_dirty") val localDirty: Boolean,
    val existing: EntryBibliographicVectorFixture,
    val incoming: EntryBibliographicVectorFixture,
    val expected: ExpectedMergedEntryFieldsVector,
)

@Serializable
internal data class PollTelemetryVectorFixture(
    @SerialName("last_polled_at") val lastPolledAt: String? = null,
    @SerialName("last_polled_by") val lastPolledBy: String? = null,
    @SerialName("last_error") val lastError: String? = null,
    @SerialName("last_error_by") val lastErrorBy: String? = null,
    @SerialName("consecutive_failures") val consecutiveFailures: Int,
)

@Serializable
internal data class PollTelemetryMergeVector(
    val name: String,
    val now: String,
    @SerialName("config_wins") val configWins: Boolean,
    @SerialName("url_changed") val urlChanged: Boolean,
    val unarchived: Boolean,
    val existing: PollTelemetryVectorFixture,
    val incoming: PollTelemetryVectorFixture,
    val expected: PollTelemetryVectorFixture,
)

@Serializable
internal data class ExpectedFeedTitleOutcomeVector(
    @SerialName("feed_title") val feedTitle: String? = null,
    val title: String,
    @SerialName("needs_heal_hlc_bump") val needsHealHlcBump: Boolean,
)

@Serializable
internal data class FeedTitlePlaceholderMergeVector(
    val name: String,
    @SerialName("existing_feed_title") val existingFeedTitle: String? = null,
    @SerialName("existing_entry_title") val existingEntryTitle: String? = null,
    @SerialName("existing_feed_url") val existingFeedUrl: String,
    @SerialName("incoming_feed_title") val incomingFeedTitle: String? = null,
    @SerialName("incoming_entry_title") val incomingEntryTitle: String? = null,
    @SerialName("incoming_feed_url") val incomingFeedUrl: String,
    @SerialName("target_feed_url") val targetFeedUrl: String,
    @SerialName("config_wins") val configWins: Boolean,
    @SerialName("url_changed") val urlChanged: Boolean,
    @SerialName("deferred_url_collision") val deferredUrlCollision: Boolean,
    val expected: ExpectedFeedTitleOutcomeVector,
)

@Serializable
internal data class ExpectedResolvedLogIdVector(
    @SerialName("log_id") val logId: String,
    @SerialName("auto_log_id") val autoLogId: String,
    @SerialName("is_auto_log") val isAutoLog: Boolean,
    @SerialName("tombstone_keys") val tombstoneKeys: List<String>,
)

@Serializable
internal data class ConsumptionLogIdResolutionVector(
    val name: String,
    @SerialName("raw_log_id") val rawLogId: String,
    @SerialName("raw_entry_id") val rawEntryId: String,
    @SerialName("resolved_entry_id") val resolvedEntryId: String,
    @SerialName("ts_ms") val tsMs: Long,
    val status: String,
    val expected: ExpectedResolvedLogIdVector,
)

@Serializable
internal data class GeneratorStateVectorFixture(
    val enabled: Boolean,
    @SerialName("current_entry_id") val currentEntryId: String? = null,
    @SerialName("drawn_at") val drawnAt: String? = null,
    @SerialName("updated_at") val updatedAt: String,
    val hlc: String,
)

@Serializable
internal data class ExpectedGeneratorMergeVector(
    val state: GeneratorStateVectorFixture,
    @SerialName("incoming_won") val incomingWon: Boolean,
    @SerialName("local_won_conflict") val localWonConflict: Boolean,
)

@Serializable
internal data class GeneratorMergeVector(
    val name: String,
    val now: String,
    val existing: GeneratorStateVectorFixture? = null,
    val incoming: GeneratorStateVectorFixture,
    val expected: ExpectedGeneratorMergeVector,
)

@Serializable
internal data class CollectionEntryStateVectorFixture(
    val position: Double? = null,
    @SerialName("position_special") val positionSpecial: String? = null,
    @SerialName("added_at") val addedAt: String,
    val hlc: String,
)

@Serializable
internal data class ExpectedCollectionEntryMergeVector(
    val state: CollectionEntryStateVectorFixture,
    val changed: Boolean,
)

@Serializable
internal data class CollectionEntryMergeVector(
    val name: String,
    val now: String,
    val existing: CollectionEntryStateVectorFixture? = null,
    val incoming: CollectionEntryStateVectorFixture,
    val expected: ExpectedCollectionEntryMergeVector,
)

@Serializable
internal data class GeneratorAndCollectionEntryMergeSuite(
    val generators: List<GeneratorMergeVector>,
    @SerialName("collection_entries") val collectionEntries: List<CollectionEntryMergeVector>,
)

@Serializable
internal data class CrdtCrossStackVectors(
    @SerialName("entry_bibliographic_merge")
    val entryBibliographicMerge: List<EntryBibliographicMergeVector>,
    @SerialName("poll_telemetry_merge") val pollTelemetryMerge: List<PollTelemetryMergeVector>,
    @SerialName("feed_title_placeholder_merge")
    val feedTitlePlaceholderMerge: List<FeedTitlePlaceholderMergeVector>,
    @SerialName("consumption_log_id_resolution")
    val consumptionLogIdResolution: List<ConsumptionLogIdResolutionVector>,
    @SerialName("generator_and_collection_entry_merge")
    val generatorAndCollectionEntryMerge: GeneratorAndCollectionEntryMergeSuite,
)

class CrossStackCrdtVectorsTest {
    @Test
    fun `entry bibliographic merge vectors match Rust core via UniFFI`() {
        val cases = loadCrdtVectors().entryBibliographicMerge
        assertTrue(cases.size >= MIN_ENTRY_BIB_VECTORS)
        for (case in cases) {
            val nowMs = Instant.parse(case.now).toEpochMilli()
            val existing = case.existing.toFfi()
            val incoming = case.incoming.toFfi()
            val expectedAuth = parseFfiEditAuthority(case.expected.authority)
            assertEquals(
                expectedAuth,
                crdtResolveEditMergeAuthority(existing.editedHlc, incoming.editedHlc),
                "edit_merge_authority mismatch for '${case.name}'",
            )
            val actual = crdtResolveMergedEntryFields(existing, incoming, nowMs, case.localDirty)
            assertMergedEntryFieldsEquals(case.expected, expectedAuth, actual, case.name)
        }
    }

    @Test
    fun `poll telemetry merge vectors match Rust core via UniFFI`() {
        val cases = loadCrdtVectors().pollTelemetryMerge
        assertTrue(cases.size >= MIN_POLL_TELEMETRY_VECTORS)
        for (case in cases) {
            val nowMs = Instant.parse(case.now).toEpochMilli()
            val actual =
                crdtResolveMergedPollTelemetry(
                    existing = case.existing.toFfi(),
                    incoming = case.incoming.toFfi(),
                    nowMs = nowMs,
                    configWins = case.configWins,
                    urlChanged = case.urlChanged,
                    unarchived = case.unarchived,
                )
            assertPollTelemetryEquals(case.expected, actual, case.name)
        }
    }

    @Test
    fun `feed title placeholder merge vectors match Rust core via UniFFI`() {
        val cases = loadCrdtVectors().feedTitlePlaceholderMerge
        assertTrue(cases.size >= MIN_FEED_TITLE_VECTORS)
        for (case in cases) {
            val actual =
                crdtResolveMergedFeedSourceTitle(
                    FfiFeedTitleMergeInput(
                        existingFeedTitle = case.existingFeedTitle,
                        existingEntryTitle = case.existingEntryTitle,
                        existingFeedUrl = case.existingFeedUrl,
                        incomingFeedTitle = case.incomingFeedTitle,
                        incomingEntryTitle = case.incomingEntryTitle,
                        incomingFeedUrl = case.incomingFeedUrl,
                        targetFeedUrl = case.targetFeedUrl,
                        configWins = case.configWins,
                        urlChanged = case.urlChanged,
                        deferredUrlCollision = case.deferredUrlCollision,
                    )
                )
            assertEquals(case.expected.feedTitle, actual.feedTitle, "${case.name}: feedTitle")
            assertEquals(case.expected.title, actual.title, "${case.name}: title")
            assertEquals(
                case.expected.needsHealHlcBump,
                actual.needsHealHlcBump,
                "${case.name}: needsHealHlcBump",
            )
        }
    }

    @Test
    fun `consumption log ID resolution vectors match Rust core via UniFFI`() {
        val cases = loadCrdtVectors().consumptionLogIdResolution
        assertTrue(cases.size >= MIN_LOG_ID_VECTORS)
        for (case in cases) {
            val actual =
                crdtResolveIncomingConsumptionLogId(
                    rawLogId = case.rawLogId,
                    rawEntryId = case.rawEntryId,
                    resolvedEntryId = case.resolvedEntryId,
                    tsMs = case.tsMs,
                    status = case.status,
                )
            assertEquals(case.expected.logId, actual.logId, "${case.name}: logId")
            assertEquals(case.expected.autoLogId, actual.autoLogId, "${case.name}: autoLogId")
            assertEquals(case.expected.isAutoLog, actual.isAutoLog, "${case.name}: isAutoLog")
            assertEquals(
                case.expected.tombstoneKeys,
                actual.tombstoneKeys,
                "${case.name}: tombstoneKeys",
            )
        }
    }

    @Test
    fun `generator and collection entry merge vectors and equal-HLC commutativity match Rust core`() {
        val suite = loadCrdtVectors().generatorAndCollectionEntryMerge
        assertTrue(suite.generators.size >= MIN_GENERATOR_VECTORS)
        for (case in suite.generators) {
            assertGeneratorMergeVector(case)
        }

        assertTrue(suite.collectionEntries.size >= MIN_COLLECTION_ENTRY_VECTORS)
        for (case in suite.collectionEntries) {
            assertCollectionEntryMergeVector(case)
        }
    }
}

private const val MIN_ENTRY_BIB_VECTORS = 9
private const val MIN_POLL_TELEMETRY_VECTORS = 6
private const val MIN_FEED_TITLE_VECTORS = 5
private const val MIN_LOG_ID_VECTORS = 5
private const val MIN_GENERATOR_VECTORS = 5
private const val MIN_COLLECTION_ENTRY_VECTORS = 5

private fun loadCrdtVectors(): CrdtCrossStackVectors =
    loadCrossStackVectors(CrdtCrossStackVectors.serializer())

private fun parseFfiEditAuthority(raw: String): FfiEditMergeAuthority =
    when (raw) {
        "incoming_edit" -> FfiEditMergeAuthority.INCOMING_EDIT
        "existing_edit" -> FfiEditMergeAuthority.EXISTING_EDIT
        "unedited" -> FfiEditMergeAuthority.UNEDITED
        else -> error("Unknown FfiEditMergeAuthority: $raw")
    }

private fun EntryBibliographicVectorFixture.toFfi(): FfiEntryBibliographicSnapshot =
    FfiEntryBibliographicSnapshot(
        kind = kind,
        title = title,
        creators = creators,
        url = url,
        publishedAt = publishedAt,
        releaseYear = releaseYear,
        summary = summary,
        thumbnailUrl = thumbnailUrl,
        editedHlc = editedHlc,
        hlc = hlc,
    )

private fun PollTelemetryVectorFixture.toFfi(): FfiPollTelemetrySnapshot =
    FfiPollTelemetrySnapshot(
        lastPolledAt = lastPolledAt,
        lastPolledBy = lastPolledBy,
        lastError = lastError,
        lastErrorBy = lastErrorBy,
        consecutiveFailures = consecutiveFailures,
    )

private fun GeneratorStateVectorFixture.toFfi(): FfiGeneratorMergeSnapshot =
    FfiGeneratorMergeSnapshot(
        enabled = enabled,
        currentEntryId = currentEntryId,
        drawnAt = drawnAt,
        updatedAt = updatedAt,
        hlc = hlc,
    )

private fun CollectionEntryStateVectorFixture.toFfi(): FfiCollectionEntryMergeSnapshot {
    val resolvedPosition =
        when (positionSpecial) {
            "nan" -> Double.NaN
            "inf" -> Double.POSITIVE_INFINITY
            "neg_inf" -> Double.NEGATIVE_INFINITY
            else -> position
        }
    return FfiCollectionEntryMergeSnapshot(
        position = resolvedPosition,
        addedAt = addedAt,
        hlc = hlc,
    )
}

private fun assertMergedEntryFieldsEquals(
    expected: ExpectedMergedEntryFieldsVector,
    expectedAuthority: FfiEditMergeAuthority,
    actual: FfiMergedEntryFields,
    label: String,
) {
    assertEquals(expectedAuthority, actual.authority, "$label: authority")
    assertEquals(expected.kind, actual.kind, "$label: kind")
    assertEquals(expected.title, actual.title, "$label: title")
    assertEquals(expected.creators, actual.creators, "$label: creators")
    assertEquals(expected.url, actual.url, "$label: url")
    assertCrdtOptionalInstantEquals(expected.publishedAt, actual.publishedAt, "$label: publishedAt")
    assertEquals(expected.releaseYear, actual.releaseYear, "$label: releaseYear")
    assertEquals(expected.summary, actual.summary, "$label: summary")
    assertEquals(expected.thumbnailUrl, actual.thumbnailUrl, "$label: thumbnailUrl")
    assertEquals(expected.editedHlc, actual.editedHlc, "$label: editedHlc")
    assertEquals(expected.hlc, actual.hlc, "$label: hlc")
    assertEquals(
        expected.metadataIncomingWins,
        actual.metadataIncomingWins,
        "$label: metadataIncomingWins",
    )
    assertEquals(
        expected.contentIncomingWins,
        actual.contentIncomingWins,
        "$label: contentIncomingWins",
    )
}

private fun assertPollTelemetryEquals(
    expected: PollTelemetryVectorFixture,
    actual: FfiPollTelemetrySnapshot,
    label: String,
) {
    assertCrdtOptionalInstantEquals(
        expected.lastPolledAt,
        actual.lastPolledAt,
        "$label: lastPolledAt",
    )
    assertEquals(expected.lastPolledBy, actual.lastPolledBy, "$label: lastPolledBy")
    assertEquals(expected.lastError, actual.lastError, "$label: lastError")
    assertEquals(expected.lastErrorBy, actual.lastErrorBy, "$label: lastErrorBy")
    assertEquals(
        expected.consecutiveFailures,
        actual.consecutiveFailures,
        "$label: consecutiveFailures",
    )
}

private fun assertGeneratorMergeVector(case: GeneratorMergeVector) {
    val nowMs = Instant.parse(case.now).toEpochMilli()
    val existing = case.existing?.toFfi()
    val incoming = case.incoming.toFfi()
    val actual = crdtResolveWinningGeneratorState(existing, incoming, nowMs)
    assertEquals(case.expected.incomingWon, actual.incomingWon, "${case.name}: incomingWon")
    assertEquals(
        case.expected.localWonConflict,
        actual.localWonConflict,
        "${case.name}: localWonConflict",
    )
    assertGeneratorStateEquals(case.expected.state, actual.state, case.name)
    if (existing != null && existing.hlc == incoming.hlc) {
        val reversed = crdtResolveWinningGeneratorState(incoming, existing, nowMs)
        assertGeneratorStateEquals(
            case.expected.state,
            reversed.state,
            "${case.name} (commutative)",
        )
    }
}

private fun assertGeneratorStateEquals(
    expected: GeneratorStateVectorFixture,
    actual: FfiGeneratorMergeSnapshot,
    label: String,
) {
    assertEquals(expected.enabled, actual.enabled, "$label: enabled")
    assertEquals(expected.currentEntryId, actual.currentEntryId, "$label: currentEntryId")
    assertCrdtOptionalInstantEquals(expected.drawnAt, actual.drawnAt, "$label: drawnAt")
    assertCrdtOptionalInstantEquals(expected.updatedAt, actual.updatedAt, "$label: updatedAt")
    assertEquals(expected.hlc, actual.hlc, "$label: hlc")
}

private fun assertCollectionEntryMergeVector(case: CollectionEntryMergeVector) {
    val nowMs = Instant.parse(case.now).toEpochMilli()
    val existing = case.existing?.toFfi()
    val incoming = case.incoming.toFfi()
    val actual = crdtResolveMergedCollectionEntry(existing, incoming, nowMs)
    assertEquals(case.expected.changed, actual.changed, "${case.name}: changed")
    assertCollectionEntryStateEquals(case.expected.state, actual.state, case.name)
    if (existing != null && existing.hlc == incoming.hlc) {
        val reversed = crdtResolveMergedCollectionEntry(incoming, existing, nowMs)
        assertCollectionEntryStateEquals(
            case.expected.state,
            reversed.state,
            "${case.name} (commutative)",
        )
    }
}

private fun assertCollectionEntryStateEquals(
    expected: CollectionEntryStateVectorFixture,
    actual: FfiCollectionEntryMergeSnapshot,
    label: String,
) {
    assertOptionalDoubleExactEquals(expected.position, actual.position, "$label: position")
    assertCrdtOptionalInstantEquals(expected.addedAt, actual.addedAt, "$label: addedAt")
    assertEquals(expected.hlc, actual.hlc, "$label: hlc")
}

private fun assertOptionalDoubleExactEquals(expected: Double?, actual: Double?, label: String) {
    if (expected == null) {
        assertNull(actual, label)
    } else {
        assertNotNull(actual, label)
        assertEquals(0, java.lang.Double.compare(expected, checkNotNull(actual)), label)
    }
}

private fun assertCrdtOptionalInstantEquals(expected: String?, actual: String?, label: String) {
    if (expected == null) {
        assertNull(actual, label)
    } else {
        assertNotNull(actual, label)
        val expInstant = checkNotNull(parseIsoInstant(expected)) { "$label: invalid expected" }
        val actInstant = checkNotNull(parseIsoInstant(actual)) { "$label: invalid actual" }
        assertEquals(expInstant, actInstant, label)
    }
}
