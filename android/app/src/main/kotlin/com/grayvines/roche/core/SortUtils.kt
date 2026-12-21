package com.grayvines.roche.core

import java.util.Locale

private const val PREFIX_THE = "the "
private const val PREFIX_AN = "an "
private const val PREFIX_A = "a "

fun stripLeadingSortArticle(title: String): String {
    val trimmed = title.trim()
    val rest =
        when {
            trimmed.startsWith(PREFIX_THE, ignoreCase = true) ->
                trimmed.substring(PREFIX_THE.length).trimStart()
            trimmed.startsWith(PREFIX_AN, ignoreCase = true) ->
                trimmed.substring(PREFIX_AN.length).trimStart()
            trimmed.startsWith(PREFIX_A, ignoreCase = true) ->
                trimmed.substring(PREFIX_A.length).trimStart()
            else -> null
        }
    return rest?.ifEmpty { trimmed } ?: trimmed
}

fun sortTitleKey(title: String): String = stripLeadingSortArticle(title).lowercase(Locale.ROOT)

fun compareTitlesIgnoringArticles(a: String, b: String): Int {
    val keyCmp = sortTitleKey(a).compareTo(sortTitleKey(b))
    return if (keyCmp != 0) {
        keyCmp
    } else {
        a.lowercase(Locale.ROOT).compareTo(b.lowercase(Locale.ROOT))
    }
}

val SORT_TITLE_COMPARATOR: Comparator<String> = Comparator(::compareTitlesIgnoringArticles)
