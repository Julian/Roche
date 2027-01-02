package com.grayvines.roche.core

import uniffi.roche_core_ffi.entityBoardNaturalKey
import uniffi.roche_core_ffi.entityCanonicalOrderingJson
import uniffi.roche_core_ffi.entityCanonicalizeLegacyWantCollectionId
import uniffi.roche_core_ffi.entityCollectionEntryNaturalKey
import uniffi.roche_core_ffi.entityDeterministicAutoLogId
import uniffi.roche_core_ffi.entityDeterministicBoardId
import uniffi.roche_core_ffi.entityDeterministicComparisonId
import uniffi.roche_core_ffi.entityDeterministicConsumptionLogId
import uniffi.roche_core_ffi.entityDeterministicFeedGuidItemId
import uniffi.roche_core_ffi.entityDeterministicFeedId
import uniffi.roche_core_ffi.entityDeterministicItemId
import uniffi.roche_core_ffi.entityDeterministicTagId
import uniffi.roche_core_ffi.entityDeterministicTitleEntryId
import uniffi.roche_core_ffi.entityFeedNaturalKey
import uniffi.roche_core_ffi.entityIsLegacyWantCollectionId
import uniffi.roche_core_ffi.entityItemNaturalKey
import uniffi.roche_core_ffi.entityLegacyWantSlugForCollectionId
import uniffi.roche_core_ffi.entityLegacyWantSlugs
import uniffi.roche_core_ffi.entitySystemCollectionUuid
import uniffi.roche_core_ffi.entityTagNaturalKey
import uniffi.roche_core_ffi.hrwNormalizeConsecutiveFailures

internal const val DEFAULT_LOCAL_HLC_NODE = "android"
internal const val FLAG_LOCAL_HLC = "local_hlc"
internal const val SEED_EPOCH_ISO = "1970-01-01T00:00:00Z"

internal const val ENTRY_KIND_COLLECTION = "collection"
internal const val ENTRY_KIND_CHANNEL = "channel"
internal const val ENTRY_KIND_PODCAST = "podcast"
internal const val ENTRY_KIND_PUBLICATION = "publication"
internal const val ENTRY_KIND_PODCAST_EPISODE = "podcast_episode"
internal const val ENTRY_KIND_PAPER = "paper"
internal const val ENTRY_KIND_BOOK = "book"
internal const val ENTRY_KIND_VIDEO = "video"
internal const val ENTRY_KIND_ARTICLE = "article"

internal const val STARRED_SLUG = "starred"
internal const val STARRED_TITLE = "Starred"
internal const val STARRED_COLLECTION_ID = "533b1315-6e2e-57d3-ba85-dc88531c5a0b"

internal const val UP_NEXT_SLUG = "up_next"
internal const val UP_NEXT_TITLE = "Up Next"
internal const val UP_NEXT_COLLECTION_ID = "3864ff37-5ed3-5256-9380-f85ff8054f1c"

internal const val WANT_SLUG_PREFIX = "want:"
const val WANT_TO_READ_SLUG = "want:read"
const val WANT_TO_READ_TITLE = "Queue"
const val WANT_TO_READ_COLLECTION_ID = "2ef71101-a716-5331-9515-cb7b5ce8b3c3"

internal val PROTECTED_SYSTEM_COLLECTION_IDS: Set<String> =
    setOf(STARRED_COLLECTION_ID, UP_NEXT_COLLECTION_ID, WANT_TO_READ_COLLECTION_ID)

internal const val TOMBSTONE_ENTITY_ENTRY = "entry"
internal const val TOMBSTONE_ENTITY_FEED = "feed"
internal const val TOMBSTONE_ENTITY_ITEM = "item"
internal const val TOMBSTONE_ENTITY_TAG = "tag"
internal const val TOMBSTONE_ENTITY_COLLECTION_ENTRY = "collection_entry"
internal const val TOMBSTONE_ENTITY_COLLECTION_GENERATOR = "collection_generator"
internal const val TOMBSTONE_ENTITY_CONSUMPTION_LOG = "consumption_log"
internal const val TOMBSTONE_ENTITY_COMPARISON = "comparison"
internal const val TOMBSTONE_TYPE_BOARD = "board"

internal const val MAX_CONSECUTIVE_FAILURES = 20

internal fun normalizeConsecutiveFailures(lastError: String?, consecutiveFailures: Int): Int =
    hrwNormalizeConsecutiveFailures(lastError, consecutiveFailures)

internal fun feedNaturalKey(url: String): String = entityFeedNaturalKey(url)

internal fun itemNaturalKey(feedUrl: String?, itemUrl: String): String =
    entityItemNaturalKey(feedUrl, itemUrl)

internal fun tagNaturalKey(name: String): String = entityTagNaturalKey(name)

internal fun boardNaturalKey(adapterType: String, sourceKey: String): String =
    entityBoardNaturalKey(adapterType, sourceKey)

internal fun collectionEntryNaturalKey(collectionId: String, entryId: String): String =
    entityCollectionEntryNaturalKey(collectionId, entryId)

internal fun deterministicFeedId(url: String): String = entityDeterministicFeedId(url)

internal fun deterministicBoardId(adapterType: String, sourceKey: String): String =
    entityDeterministicBoardId(adapterType, sourceKey)

internal fun deterministicItemId(feedUrl: String?, itemUrl: String): String =
    entityDeterministicItemId(feedUrl, itemUrl)

internal fun deterministicFeedGuidItemId(feedUrl: String, guid: String): String =
    entityDeterministicFeedGuidItemId(feedUrl, guid)

internal fun deterministicTagId(name: String): String = entityDeterministicTagId(name)

internal fun systemCollectionUuid(slug: String): String = entitySystemCollectionUuid(slug)

internal fun legacyWantSlugs(): List<String> = entityLegacyWantSlugs()

internal fun legacyWantSlugForCollectionId(id: String): String? =
    entityLegacyWantSlugForCollectionId(id)

internal fun isLegacyWantCollectionId(id: String): Boolean = entityIsLegacyWantCollectionId(id)

internal fun canonicalizeLegacyWantCollectionId(id: String): String =
    entityCanonicalizeLegacyWantCollectionId(id)

internal fun deterministicTitleEntryId(kind: String, title: String): String =
    entityDeterministicTitleEntryId(kind, title)

internal fun deterministicConsumptionLogId(
    entryId: String,
    tsMillis: Long,
    status: String,
): String = entityDeterministicConsumptionLogId(entryId, tsMillis, status)

internal fun deterministicAutoLogId(entryId: String): String = entityDeterministicAutoLogId(entryId)

internal fun canonicalOrderingJson(ordering: List<List<String>>): String =
    entityCanonicalOrderingJson(ordering)

internal fun deterministicComparisonId(
    scopeCollectionId: String?,
    tsMillis: Long,
    ordering: List<List<String>>,
): String = entityDeterministicComparisonId(scopeCollectionId, tsMillis, ordering)
