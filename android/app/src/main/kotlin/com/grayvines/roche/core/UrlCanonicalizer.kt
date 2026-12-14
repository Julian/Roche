package com.grayvines.roche.core

import uniffi.roche_core_ffi.urlCanonicalizeSync
import uniffi.roche_core_ffi.urlParse

internal data class SplitHierarchicalUrl(
    val scheme: String,
    val userInfo: String?,
    val host: String,
    val port: Int,
    val rawPath: String,
    val rawQuery: String?,
    val rawFragment: String?,
)

internal fun canonicalizeSyncUrl(raw: String): String = urlCanonicalizeSync(raw)

internal fun splitHierarchicalUrl(trimmed: String): SplitHierarchicalUrl? =
    urlParse(trimmed)?.let { parsed ->
        SplitHierarchicalUrl(
            scheme = parsed.scheme,
            userInfo = parsed.userInfo,
            host = parsed.host,
            port = parsed.port?.toInt() ?: -1,
            rawPath = parsed.path,
            rawQuery = parsed.query,
            rawFragment = parsed.fragment,
        )
    }
