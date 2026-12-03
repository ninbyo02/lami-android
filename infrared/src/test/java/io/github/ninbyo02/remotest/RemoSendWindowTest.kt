package io.github.ninbyo02.remotest

import org.junit.Assert.*
import org.junit.Test

class RemoSendWindowTest {
    @Test fun outputWindowIncludesTheWholeWaveformAndQuietTimeAndIsBounded() {
        for ((data, expectedNs) in listOf(
            listOf(100_000, 50_000, 100_000) to 350_000_000L,
            listOf(Int.MAX_VALUE, 1, Int.MAX_VALUE) to 2_100_000_000L,
        )) {
            var time = 1_000L
            val waits = mutableListOf<Long>()
            val signal = RemoSignal("us", 38, data)
            RemoSendWindow({ time }, { waits += it; time += it }).await(signal)
            assertEquals(listOf(expectedNs), waits)
            assertEquals(data, signal.data)
        }
    }

    @Test fun quietTimeOmittedFromPayloadIsStillIncludedInTheBoundedWindow() {
        val signal = RemoSignal("us", 38, listOf(140_000, 100, 140_021))
        for ((quietUs, expectedNs) in listOf(
            109_455 to 489_576_000L,
            Int.MAX_VALUE to 2_100_000_000L,
        )) {
            var time = 1_000L
            RemoSendWindow({ time }, { time += it }).await(signal, quietUs)
            assertEquals(expectedNs, time - 1_000L)
        }
    }

    @Test fun spuriousWakeupsAndInterruptionDoNotReleaseTheWindowEarlyOrLoseInterruption() {
        var time = 5_000L
        var calls = 0
        try {
            RemoSendWindow({ time }, { remaining ->
                calls++
                if (calls == 1) throw InterruptedException()
                time += remaining.coerceAtMost(50_000_000L)
            }).await(RemoSignal("us", 38, listOf(100_000)))
            assertEquals(200_000_000L, time - 5_000L)
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(5, calls)
        } finally { Thread.interrupted() }
    }
}
