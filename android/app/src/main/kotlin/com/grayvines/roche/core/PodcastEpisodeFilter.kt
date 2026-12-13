package com.grayvines.roche.core

import com.grayvines.roche.model.PodcastFeedSettings
import java.util.Locale

internal fun parsePodcastFilterTerms(raw: String): List<String> {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return emptyList()
    val tokens =
        if (trimmed.any { it == ',' || it == '\n' || it == '\r' }) {
            splitDelimitedFilterTerms(trimmed)
        } else {
            tokenizeWhitespaceFilterTerms(trimmed)
        }
    return tokens.map { it.lowercase(Locale.ROOT) }.distinct()
}

internal fun matchesPodcastEpisodeFilter(
    settings: PodcastFeedSettings,
    title: String,
    durationSecs: Long?,
): Boolean {
    val minDur = settings.minDurationSecs
    val passesDuration =
        minDur == null ||
            minDur <= 0 ||
            durationSecs == null ||
            durationSecs <= 0L ||
            durationSecs >= minDur.toLong()
    if (!passesDuration) return false
    val titleLower = title.lowercase(Locale.ROOT)
    val includeTerms = parsePodcastFilterTerms(settings.includeFilter)
    val passesInclude = includeTerms.isEmpty() || includeTerms.any { titleLower.contains(it) }
    val excludeTerms = parsePodcastFilterTerms(settings.excludeFilter)
    val blockedByExclude = excludeTerms.any { titleLower.contains(it) }
    return passesInclude && !blockedByExclude
}

private fun splitDelimitedFilterTerms(input: String): List<String> =
    input.split(',', '\n', '\r').mapNotNull { raw ->
        val trimmed = raw.trim()
        val unquoted =
            if (trimmed.length >= 2 && trimmed.startsWith('"') && trimmed.endsWith('"')) {
                trimmed.substring(1, trimmed.length - 1).trim()
            } else {
                trimmed
            }
        unquoted.takeIf { it.isNotEmpty() }
    }

private fun tokenizeWhitespaceFilterTerms(input: String): List<String> {
    val tokens = ArrayList<String>()
    val current = StringBuilder()
    var inQuotes = false
    for (ch in input) {
        when {
            ch == '"' -> {
                flushFilterToken(current, tokens)
                inQuotes = !inQuotes
            }
            !inQuotes && ch.isWhitespace() -> {
                flushFilterToken(current, tokens)
            }
            else -> {
                current.append(ch)
            }
        }
    }
    flushFilterToken(current, tokens)
    return tokens
}

private fun flushFilterToken(buffer: StringBuilder, tokens: MutableList<String>) {
    if (buffer.isNotEmpty()) {
        val term = buffer.toString().trim()
        if (term.isNotEmpty()) {
            tokens.add(term)
        }
        buffer.setLength(0)
    }
}
