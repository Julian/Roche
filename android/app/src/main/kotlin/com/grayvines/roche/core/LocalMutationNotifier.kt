package com.grayvines.roche.core

/** Signals that a local persistent mutation occurred so background sync can be scheduled. */
fun interface LocalMutationNotifier {
    fun notifyLocalMutation()

    companion object {
        val NO_OP: LocalMutationNotifier = LocalMutationNotifier {}
    }
}
