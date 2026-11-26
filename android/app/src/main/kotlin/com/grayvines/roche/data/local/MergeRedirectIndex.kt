package com.grayvines.roche.data.local

private const val REDIRECT_VISITED_CAPACITY = 4

@JvmInline
internal value class MergeRedirectIndex(val redirects: Map<String, String>) {
    val isEmpty: Boolean
        get() = redirects.isEmpty()

    fun resolve(entryId: String): String {
        val start = entryId.trim()
        if (start.isEmpty() || redirects.isEmpty()) return start
        val first = redirects[start] ?: return start
        val visited = HashSet<String>(REDIRECT_VISITED_CAPACITY)
        visited.add(start)
        var current = first
        while (visited.add(current)) {
            val next = redirects[current] ?: break
            current = next
        }
        return current
    }

    fun mergedWith(other: MergeRedirectIndex): MergeRedirectIndex =
        when {
            other.isEmpty -> this
            redirects.isEmpty() -> other
            else -> MergeRedirectIndex(redirects + other.redirects)
        }

    companion object {
        val EMPTY = MergeRedirectIndex(emptyMap())

        fun fromRows(rows: Collection<MergeRedirectRow>): MergeRedirectIndex {
            if (rows.isEmpty()) return EMPTY
            var map: HashMap<String, String>? = null
            for (row in rows) {
                val target = row.mergedIntoId.trim().takeIf { it.isNotEmpty() && it != row.id }
                if (target != null) {
                    val resolvedMap = map ?: HashMap<String, String>(rows.size).also { map = it }
                    resolvedMap[row.id] = target
                }
            }
            return map?.let(::MergeRedirectIndex) ?: EMPTY
        }

        suspend fun load(dao: CatalogEntryDao): MergeRedirectIndex =
            fromRows(dao.getMergedEntryRedirects())
    }
}

internal suspend fun followMergedIdInDao(dao: CatalogEntryDao, entryId: String): String? {
    var current = entryId.trim()
    if (current.isEmpty()) return null
    val visited = HashSet<String>()
    var result: String? = null
    var keepWalking = true
    while (keepWalking && visited.add(current)) {
        val row = dao.getEntryById(current)
        if (row == null) {
            keepWalking = false
        } else {
            val next = row.mergedIntoId?.trim()?.takeIf { it.isNotEmpty() }
            if (next == null) {
                result = row.id
                keepWalking = false
            } else {
                current = next
            }
        }
    }
    return result
}
