package io.github.ninbyo02.lami.assistant

import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ButtonDiagnosticLogTest {
    @Test
    fun burstKeepsTheLatest64EntriesAndCoalescesWrites() = runTest {
        val writes = mutableListOf<List<String>>()
        val log = ButtonDiagnosticLog(backgroundScope, { 42L }) { writes += it }

        repeat(80) { log.record("button $it") }
        val expected = (16 until 80).map { "42 button $it" }
        assertEquals(expected, log.snapshot())
        assertEquals(0, writes.size)

        runCurrent()

        assertEquals(listOf(expected), writes)
    }

    @Test
    fun failedWriteLeavesTheEntriesAvailableAndTheNextEventRetries() = runTest {
        val writes = mutableListOf<List<String>>()
        val log = ButtonDiagnosticLog(backgroundScope, { 42L }) {
            writes += it
            if (writes.size == 1) throw IOException("Storage unavailable")
        }

        log.record("down")
        runCurrent()
        assertEquals(listOf("42 down"), log.snapshot())

        log.record("up")
        runCurrent()
        assertEquals(listOf(listOf("42 down"), listOf("42 down", "42 up")), writes)
    }
}
