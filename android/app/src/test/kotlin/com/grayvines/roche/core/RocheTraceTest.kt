package com.grayvines.roche.core

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test

class RocheTraceTest {

    @Test
    fun `formatTraceSectionName preserves short, empty, and 127-char labels and truncates longer labels`() {
        assertEquals("", formatTraceSectionName(""))
        assertEquals("roche.inbox.loadWindow", formatTraceSectionName("roche.inbox.loadWindow"))

        val exactBoundary = "a".repeat(127)
        assertEquals(exactBoundary, formatTraceSectionName(exactBoundary))
        assertEquals(127, formatTraceSectionName(exactBoundary).length)

        val overlong = "b".repeat(127) + "overflow"
        val truncated = formatTraceSectionName(overlong)
        assertEquals(127, truncated.length)
        assertEquals("b".repeat(127), truncated)
    }

    @Test
    fun `rocheTrace returns block value and propagates exceptions cleanly on JVM`() {
        assertFalse(isAndroidTraceRuntime)

        val result = rocheTrace("roche.test.sync") { 42 }
        assertEquals(42, result)

        val overlongLabelResult = rocheTrace("x".repeat(200)) { "ok" }
        assertEquals("ok", overlongLabelResult)

        val thrown =
            assertThrows(IllegalStateException::class.java) {
                rocheTrace("roche.test.sync.error") { throw IllegalStateException("sync failure") }
            }
        assertEquals("sync failure", thrown.message)
    }

    @Test
    fun `rocheAsyncTrace returns value across suspension and propagates exceptions cleanly on JVM`() =
        runTest {
            val result =
                rocheAsyncTrace("roche.test.async") {
                    yield()
                    "async-ok"
                }
            assertEquals("async-ok", result)

            try {
                rocheAsyncTrace("roche.test.async.error") {
                    yield()
                    throw IllegalArgumentException("async failure")
                }
                fail("Expected IllegalArgumentException to be propagated")
            } catch (err: IllegalArgumentException) {
                assertEquals("async failure", err.message)
            }
        }

    @Test
    fun `traceAsyncCookieCounter monotonically increments`() {
        val first = traceAsyncCookieCounter.getAndIncrement()
        val second = traceAsyncCookieCounter.getAndIncrement()
        val third = traceAsyncCookieCounter.getAndIncrement()

        assertTrue(first >= 1)
        assertEquals(first + 1, second)
        assertEquals(second + 1, third)
    }
}
