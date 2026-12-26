package com.grayvines.roche.core

import java.io.File
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.encoding.encodeStructure

private const val VERSION_FIELD_NAME = "version"
private const val VERSION_ELEMENT_INDEX = 0
private const val ENTRIES_ELEMENT_INDEX = 1
private const val LEGACY_IMPLICIT_VERSION = 1

private data class VersionedMapEnvelope<V>(
    val version: Int,
    val entries: Map<String, V>,
)

private class VersionedMapEnvelopeSerializer<V>(
    entriesFieldName: String,
    valueSerializer: KSerializer<V>,
) : KSerializer<VersionedMapEnvelope<V>> {
    private val mapSerializer = MapSerializer(String.serializer(), valueSerializer)

    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("BoundedJsonDiskCache.$entriesFieldName") {
            element<Int>(VERSION_FIELD_NAME, isOptional = true)
            element(entriesFieldName, mapSerializer.descriptor, isOptional = true)
        }

    override fun serialize(encoder: Encoder, value: VersionedMapEnvelope<V>) {
        encoder.encodeStructure(descriptor) {
            encodeIntElement(descriptor, VERSION_ELEMENT_INDEX, value.version)
            encodeSerializableElement(
                descriptor,
                ENTRIES_ELEMENT_INDEX,
                mapSerializer,
                value.entries,
            )
        }
    }

    override fun deserialize(decoder: Decoder): VersionedMapEnvelope<V> =
        decoder.decodeStructure(descriptor) {
            // Earlier caches used `@Serializable` data classes with `version: Int = 1` under
            // `encodeDefaults = false`, so existing v1 files on disk may omit `"version"`.
            var version = LEGACY_IMPLICIT_VERSION
            var entries: Map<String, V> = emptyMap()
            while (true) {
                when (val index = decodeElementIndex(descriptor)) {
                    VERSION_ELEMENT_INDEX ->
                        version = decodeIntElement(descriptor, VERSION_ELEMENT_INDEX)
                    ENTRIES_ELEMENT_INDEX ->
                        entries =
                            decodeSerializableElement(
                                descriptor,
                                ENTRIES_ELEMENT_INDEX,
                                mapSerializer,
                            )
                    CompositeDecoder.DECODE_DONE -> break
                    else -> error("Unexpected index: $index")
                }
            }
            VersionedMapEnvelope(version = version, entries = entries)
        }
}

/**
 * Bounded, versioned JSON disk cache storing a `Map<String, V>` envelope with retention pruning,
 * newest-first entry count capping, UTF-8 character budget enforcement, and atomic writes.
 */
internal class BoundedJsonDiskCache<V>(
    cacheDir: File?,
    fileName: String,
    private val version: Int,
    entriesFieldName: String,
    valueSerializer: KSerializer<V>,
    private val maxEntries: Int,
    private val maxCacheChars: Int,
    private val timestampMs: (V) -> Long,
    private val maxAgeMs: (V) -> Long,
) {
    init {
        require(fileName.isNotBlank()) { "fileName must not be blank" }
        require(entriesFieldName.isNotBlank() && entriesFieldName != VERSION_FIELD_NAME) {
            "entriesFieldName must be non-blank and distinct from \"$VERSION_FIELD_NAME\""
        }
        require(maxEntries >= 0) { "maxEntries must be non-negative" }
        require(maxCacheChars >= 0) { "maxCacheChars must be non-negative" }
    }

    private val envelopeSerializer =
        VersionedMapEnvelopeSerializer(entriesFieldName, valueSerializer)

    private val cacheFile: File? = cacheDir?.let { File(it, fileName) }

    fun load(nowMs: Long = System.currentTimeMillis()): Map<String, V> {
        val file = cacheFile?.takeIf { it.isFile } ?: return emptyMap()
        val parsed = runCatching {
            val raw = file.inputStream().use { input -> readBoundedText(input, maxCacheChars) }
            coreJson.decodeFromString(envelopeSerializer, raw)
        }
            .getOrNull()
        if (parsed == null || parsed.version != version) {
            return emptyMap()
        }
        return pruneAndSort(parsed.entries, nowMs).associateBy({ it.key }, { it.value })
    }

    fun save(entries: Map<String, V>, nowMs: Long = System.currentTimeMillis()) {
        val target = cacheFile ?: return
        val ordered = pruneAndSort(entries, nowMs)
        runCatchingIgnoring {
            val encoded = encodeWithinCharLimit(ordered)
            if (encoded != null) {
                writeBytesAtomicallyToFile(encoded.toByteArray(Charsets.UTF_8), target)
            }
        }
    }

    private fun encodeWithinCharLimit(newestFirst: List<Map.Entry<String, V>>): String? {
        val full = encodeEntries(newestFirst)
        if (full.length <= maxCacheChars) {
            return full
        }
        var low = 0
        var high = (newestFirst.size - 1).coerceAtLeast(0)
        var bestEncoded: String? = null
        while (low < high) {
            val mid = low + (high - low + 1) / 2
            val candidate = encodeEntries(newestFirst.subList(0, mid))
            if (candidate.length <= maxCacheChars) {
                bestEncoded = candidate
                low = mid
            } else {
                high = mid - 1
            }
        }
        return when {
            bestEncoded != null -> bestEncoded
            newestFirst.isEmpty() -> null
            else -> encodeEntries(emptyList()).takeIf { it.length <= maxCacheChars }
        }
    }

    private fun encodeEntries(entries: List<Map.Entry<String, V>>): String =
        coreJson.encodeToString(
            envelopeSerializer,
            VersionedMapEnvelope(
                version = version,
                entries = entries.associateBy({ it.key }, { it.value }),
            ),
        )

    private fun pruneAndSort(
        entries: Map<String, V>,
        nowMs: Long,
    ): List<Map.Entry<String, V>> =
        entries.entries
            .filter { (_, value) ->
                val ageMs = nowMs - timestampMs(value)
                ageMs in 0L..maxAgeMs(value)
            }
            .sortedByDescending { timestampMs(it.value) }
            .take(maxEntries)
}
