package com.grayvines.roche.core

import uniffi.roche_core_ffi.urlCanonicalizeMatchKey

/**
 * Computes a loose canonical HTTP(S) match key for linking equivalent URLs across feeds, boards,
 * and saved entries without altering sync identity ([canonicalizeSyncUrl]).
 *
 * Delegates directly to Rust `roche_core::identity::canonicalize_url_match_key`.
 */
internal fun canonicalizeUrlMatchKey(raw: String): String? = urlCanonicalizeMatchKey(raw)
