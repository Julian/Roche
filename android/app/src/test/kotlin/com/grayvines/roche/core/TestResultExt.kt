package com.grayvines.roche.core

/** Rethrows any failure inside this [Result] without returning a value. */
internal fun Result<*>.throwIfFailure() {
    exceptionOrNull()?.let { throw it }
}
