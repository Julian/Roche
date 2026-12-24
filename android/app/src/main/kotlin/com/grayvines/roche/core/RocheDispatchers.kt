package com.grayvines.roche.core

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

data class RocheDispatchers(
    val default: CoroutineDispatcher = Dispatchers.Default,
    val io: CoroutineDispatcher = Dispatchers.IO,
) {
    companion object {
        val Default: RocheDispatchers = RocheDispatchers()
    }
}
