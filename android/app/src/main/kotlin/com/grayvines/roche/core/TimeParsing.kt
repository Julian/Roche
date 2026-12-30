package com.grayvines.roche.core

import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField
import java.util.Locale
import uniffi.roche_core_ffi.hlcClampIncomingTimestampIso

private const val YEAR_PREFIX_LEN = 4
private const val MIN_YEAR = 1_000
private const val MAX_YEAR = 2_999
private const val MAX_FRACTION_DIGITS = 9
private val FIXED_UTC_MILLIS_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).withZone(ZoneOffset.UTC)
private val SQLITE_SPACE_UTC_FORMATTER: DateTimeFormatter = buildStrictSqliteUtcFormatter(' ')
private val SQLITE_T_UTC_FORMATTER: DateTimeFormatter = buildStrictSqliteUtcFormatter('T')

private fun buildStrictSqliteUtcFormatter(separator: Char): DateTimeFormatter =
    DateTimeFormatterBuilder()
        .appendPattern("yyyy-MM-dd")
        .appendLiteral(separator)
        .appendPattern("HH:mm")
        .optionalStart()
        .appendPattern(":ss")
        .optionalStart()
        .appendFraction(ChronoField.NANO_OF_SECOND, 1, MAX_FRACTION_DIGITS, true)
        .optionalEnd()
        .optionalEnd()
        .toFormatter(Locale.US)

internal fun formatUtcMillisIso(instant: Instant): String =
    FIXED_UTC_MILLIS_FORMATTER.format(instant)

internal fun nowUtcIso(): String = formatUtcMillisIso(Instant.now())

internal fun parseIsoInstant(raw: String?): Instant? {
    val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return runCatching { Instant.parse(clean) }.getOrNull()
        ?: runCatching { OffsetDateTime.parse(clean).toInstant() }.getOrNull()
}

internal fun parseSqliteOrRfc3339Instant(raw: String?): Instant? {
    val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val isoWithT =
        if (clean.length > DATE_PREFIX_LEN && clean[DATE_PREFIX_LEN] == ' ') {
            "${clean.substring(0, DATE_PREFIX_LEN)}T${clean.substring(DATE_PREFIX_LEN + 1)}"
        } else {
            null
        }
    return parseIsoInstant(clean) ?: isoWithT?.let(::parseIsoInstant) ?: parseNaiveSqliteUtc(clean)
}

private fun parseNaiveSqliteUtc(clean: String): Instant? {
    val formatter =
        when (clean.getOrNull(DATE_PREFIX_LEN)) {
            ' ' -> SQLITE_SPACE_UTC_FORMATTER
            'T' -> SQLITE_T_UTC_FORMATTER
            else -> return null
        }
    return runCatching { LocalDateTime.parse(clean, formatter).toInstant(ZoneOffset.UTC) }
        .getOrNull()
}

private const val DATE_PREFIX_LEN = 10

internal fun convergeEarlierCreatedAtIso(
    existingRaw: String?,
    incomingRaw: String?,
    nowMs: Long,
    fallbackIso: String,
): String {
    val cleanExisting = existingRaw?.trim()?.takeIf { it.isNotEmpty() }
    val clampedIncoming = hlcClampIncomingTimestampIso(incomingRaw, nowMs)
    val existingInst = parseSqliteOrRfc3339Instant(cleanExisting)
    val incomingInst = parseSqliteOrRfc3339Instant(clampedIncoming)
    return when {
        existingInst != null && incomingInst != null ->
            if (incomingInst.isBefore(existingInst)) {
                checkNotNull(clampedIncoming)
            } else {
                checkNotNull(cleanExisting)
            }
        existingInst == null && incomingInst != null -> checkNotNull(clampedIncoming)
        cleanExisting != null -> cleanExisting
        else -> fallbackIso
    }
}

internal fun parseIsoEpochSecs(raw: String?): Long? = parseIsoInstant(raw)?.epochSecond

internal fun Instant.toSafeEpochMilli(): Long = runCatching {
    toEpochMilli()
}
    .getOrElse { if (isBefore(Instant.EPOCH)) Long.MIN_VALUE else Long.MAX_VALUE }

/**
 * Clamps an incoming peer wall-clock ISO timestamp into `[1970-01-01T00:00:00Z, now +
 * MAX_CLOCK_DRIFT_MS]`, delegating to `roche_core::hlc::clamp_incoming_timestamp_iso`.
 */
internal fun clampIncomingTimestampIso(rawIso: String?, nowInstant: Instant): String? =
    hlcClampIncomingTimestampIso(rawIso, nowInstant.toSafeEpochMilli())

internal fun extractYearPrefix(rawDate: String?): Int? =
    rawDate
        ?.trim()
        ?.take(YEAR_PREFIX_LEN)
        ?.takeIf { it.length == YEAR_PREFIX_LEN && it.all(Char::isDigit) }
        ?.toIntOrNull()
        ?.takeIf { it in MIN_YEAR..MAX_YEAR }

internal fun newerIsoTimestamp(a: String?, b: String?): String? {
    val cleanA = a?.trim()?.takeIf { it.isNotEmpty() }
    val cleanB = b?.trim()?.takeIf { it.isNotEmpty() }
    return when {
        cleanA == null -> cleanB
        cleanB == null -> cleanA
        else -> pickNewerIso(cleanA, cleanB)
    }
}

private fun pickNewerIso(a: String, b: String): String {
    val instA = parseIsoInstant(a)
    val instB = parseIsoInstant(b)
    return if (instA != null && instB != null) {
        if (instA >= instB) a else b
    } else if (a >= b) {
        a
    } else {
        b
    }
}
