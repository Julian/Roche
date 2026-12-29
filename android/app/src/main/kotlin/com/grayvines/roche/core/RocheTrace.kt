package com.grayvines.roche.core

import android.os.Trace
import java.util.concurrent.atomic.AtomicInteger

private const val MAX_TRACE_SECTION_LENGTH = 127

internal val isAndroidTraceRuntime: Boolean =
    System.getProperty("java.vm.name").orEmpty().contains("Dalvik", ignoreCase = true)

internal val traceAsyncCookieCounter: AtomicInteger = AtomicInteger(1)

internal fun formatTraceSectionName(label: String): String =
    if (label.length <= MAX_TRACE_SECTION_LENGTH) {
        label
    } else {
        label.substring(0, MAX_TRACE_SECTION_LENGTH)
    }

/**
 * Lightweight synchronous Perfetto/systrace section wrapper. Use only for non-suspending,
 * single-thread work; use [rocheAsyncTrace] for `suspend` functions that may resume on another
 * thread.
 */
internal inline fun <T> rocheTrace(label: String, block: () -> T): T {
    if (!isAndroidTraceRuntime || !Trace.isEnabled()) {
        return block()
    }
    val sectionName = formatTraceSectionName(label)
    try {
        Trace.beginSection(sectionName)
        return block()
    } finally {
        Trace.endSection()
    }
}

/**
 * Coroutine-safe Perfetto async trace section wrapper using `Trace.beginAsyncSection` /
 * `Trace.endAsyncSection` so suspension across threads never skews thread-local trace stacks.
 */
internal suspend inline fun <T> rocheAsyncTrace(
    label: String,
    crossinline block: suspend () -> T,
): T {
    if (!isAndroidTraceRuntime || !Trace.isEnabled()) {
        return block()
    }
    val sectionName = formatTraceSectionName(label)
    val cookie = traceAsyncCookieCounter.getAndIncrement()
    try {
        Trace.beginAsyncSection(sectionName, cookie)
        return block()
    } finally {
        Trace.endAsyncSection(sectionName, cookie)
    }
}
