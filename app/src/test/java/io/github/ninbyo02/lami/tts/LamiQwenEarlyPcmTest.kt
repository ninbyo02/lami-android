package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LamiQwenEarlyPcmTest {
    // Preserve the model's 80 ms/frame timeline using fewer synthetic samples.
    private val config = QwenEarlyPcmConfig(sampleRate = 50, samplesPerFrame = 4, codeGroups = 1)
    private fun pcm(codes: LongArray): FloatArray =
        codes.flatMap { f -> (0..3).map { (f * 4 + it + 1).toFloat() / 10_000 } }.toFloatArray()
    private data class Outcome(
        val report: QwenEarlyPcmReport, val emitted: FloatArray,
        val arrivals: List<Pair<Long, Int>>, val fallbackCalls: Int,
    )
    private suspend fun TestScope.trace(
        frames: Int = 24, interval: Long = 100, prefill: Long = 0,
        stallAfterBatch: Int = -1, stallMillis: Long = 0,
        decoderFailureFrame: Int = -1, sink: suspend (FloatArray) -> Unit = {},
    ): Outcome {
        val output = mutableListOf<Float>()
        val arrivals = mutableListOf<Pair<Long, Int>>()
        var fallbackCalls = 0
        val report = streamQwenEarlyPcm(
            config = config, checkActive = {},
            generate = { send ->
                delay(prefill)
                for (frame in 0 until frames step 2) {
                    delay(interval)
                    if (frame / 2 == stallAfterBatch) delay(stallMillis)
                    send(LongArray(minOf(2, frames - frame)) { (frame + it).toLong() })
                }
                LongArray(frames) { it.toLong() }
            },
            resetDecoder = {},
            decodeBatch = { batch ->
                if (batch[0] >= decoderFailureFrame && decoderFailureFrame >= 0) error("decoder failure")
                pcm(batch)
            },
            decodeFull = { codes -> fallbackCalls++; pcm(codes) },
            emit = { samples ->
                sink(samples)
                arrivals.add(testScheduler.currentTime to samples.size)
                output.addAll(samples.toList())
            },
            nowNanos = { testScheduler.currentTime * 1_000_000L },
            workerContext = StandardTestDispatcher(testScheduler),
        )
        println("TRACE frames=$frames interval_ms=$interval prefill_ms=$prefill stall_ms=$stallMillis " +
            "first_emit_ms=${report.firstEmitMillis} before_eos=${report.startedBeforeEos} " +
            "fallback_offset=${report.fullDecoderOffsetSamples}")
        return Outcome(report, output.toFloatArray(), arrivals, fallbackCalls)
    }

    @Test fun fastProducerEmitsBeforeEosWithoutChangingSamples() = runTest {
        val out = trace()
        assertTrue(out.report.startedBeforeEos)
        assertEquals(400L, out.report.firstEmitMillis)
        assertEquals(0, out.fallbackCalls)
        assertArrayEquals(pcm(LongArray(24) { it.toLong() }), out.emitted, 0f)
    }
    @Test fun fourAndEightTimesRealtimeStillOpenTheMeasuredGate() = runTest {
        for (interval in listOf(40L, 20L)) {
            val out = trace(frames = 40, interval = interval)
            assertTrue("interval=$interval", out.report.startedBeforeEos)
            assertEquals(if (interval == 40L) 280L else 260L, out.report.firstEmitMillis)
        }
    }
    @Test fun slowProducerWaitsForEos() = runTest {
        val out = trace(interval = 200)
        assertFalse(out.report.startedBeforeEos)
        assertEquals(2_400L, out.report.firstEmitMillis)
        assertEquals(0, out.fallbackCalls)
    }
    @Test fun startupBudgetExpiryRetainsEosBuffering() = runTest {
        val out = trace(prefill = 2_100)
        assertFalse(out.report.startedBeforeEos)
        assertEquals(3_300L, out.report.firstEmitMillis)
    }
    @Test fun shortUtteranceReachesEosBeforeRateObservations() = runTest {
        val out = trace(frames = 2)
        assertFalse(out.report.startedBeforeEos)
        assertEquals(100L, out.report.firstEmitMillis)
        assertEquals(8, out.emitted.size)
    }
    @Test fun overflowAfterEarlyPlaybackEmitsOnlyFullDecoderSuffix() = runTest {
        val out = trace(frames = 132)
        assertTrue(out.report.startedBeforeEos)
        assertEquals(128 * 4, out.report.fullDecoderOffsetSamples)
        assertEquals(1, out.fallbackCalls)
        assertArrayEquals(pcm(LongArray(132) { it.toLong() }), out.emitted, 0f)
    }
    @Test fun overflowBeforePlaybackEmitsFullDecoderOnce() = runTest {
        val out = trace(frames = 132, interval = 200)
        assertFalse(out.report.startedBeforeEos)
        assertEquals(0, out.report.fullDecoderOffsetSamples)
        assertEquals(1, out.fallbackCalls)
        assertArrayEquals(pcm(LongArray(132) { it.toLong() }), out.emitted, 0f)
    }
    @Test fun decoderFailureBeforeOutputFallsBackOnce() = runTest {
        val out = trace(decoderFailureFrame = 0)
        assertFalse(out.report.startedBeforeEos)
        assertEquals(1, out.fallbackCalls)
        assertArrayEquals(pcm(LongArray(24) { it.toLong() }), out.emitted, 0f)
    }
    @Test fun decoderFailureAfterOutputPropagates() = runTest {
        assertEquals("decoder failure", failureOf { trace(decoderFailureFrame = 10) }.message)
    }
    @Test fun sinkFailureNeverRetriesPossiblyDeliveredPcm() = runTest {
        var calls = 0
        val failure = failureOf { trace(sink = { calls++; error("sink failed after accepting") }) }
        assertEquals("sink failed after accepting", failure.message)
        assertEquals(1, calls)
    }
    @Test fun postStartStallDoesNotDuplicateSamples() = runTest {
        val out = trace(stallAfterBatch = 4, stallMillis = 2_000)
        assertTrue(out.report.startedBeforeEos)
        assertEquals(400L, out.report.firstEmitMillis)
        assertTrue(out.arrivals.zipWithNext().any { (a, b) -> b.first - a.first > 1_000 })
        assertArrayEquals(pcm(LongArray(24) { it.toLong() }), out.emitted, 0f)
        // Past throughput cannot guarantee no future underrun; this trace intentionally stalls.
    }
    @Test fun gateRejectsSlowDecoderEvenWhenProducerIsFast() {
        val gate = QwenEarlyPcmGate(config, 0)
        for (batch in 1..4) {
            gate.produced(batch * 2, batch * 100_000_000L)
            gate.decoded(batch * 8L, batch * 200_000_000L)
        }
        assertFalse(gate.ready(32, 800_000_000L))
    }
    @Test fun gateRejectsStaleMeasurementsAndInsufficientReserve() {
        val gate = QwenEarlyPcmGate(config, 0)
        for (batch in 1..4) {
            gate.produced(batch * 2, batch * 100_000_000L)
            gate.decoded(batch * 8L, batch * 100_000_000L)
        }
        assertFalse(gate.ready(16, 400_000_000L))
        assertTrue(gate.ready(32, 400_000_000L))
        assertFalse(gate.ready(32, 1_200_000_000L))
    }
    @Test fun producerCallbackCancellationWakesCoordinator() = runTest { cancellationCase("producer") }
    @Test fun resetCancellationWakesCoordinator() = runTest { cancellationCase("reset") }
    @Test fun decoderCancellationWakesCoordinator() = runTest { cancellationCase("decoder") }
    @Test fun checkActiveCancellationWakesCoordinator() = runTest { cancellationCase("check") }
    @Test fun producerFailurePropagatesWithoutFullFallback() = runTest {
        var fullCalls = 0
        val failure = failureOf {
            streamQwenEarlyPcm(config, {}, { error("producer failed") }, {}, ::pcm,
                { fullCalls++; pcm(it) }, {}, workerContext = StandardTestDispatcher(testScheduler))
        }
        assertEquals("producer failed", failure.message)
        assertEquals(0, fullCalls)
    }
    @Test fun directProducerCancellationDiscardsQueuedPcm() = runTest {
        var cancelled = false
        var emittedSamples = 0
        val failure = failureOf {
            streamQwenEarlyPcm(
                config = config, checkActive = {},
                generate = { send ->
                    for (frame in 0..8 step 2) {
                        delay(100)
                        send(longArrayOf(frame.toLong(), frame + 1L))
                    }
                    cancelled = true
                    throw CancellationException("cancel queued output")
                },
                resetDecoder = {}, decodeBatch = ::pcm,
                decodeFull = { error("Cancellation must never decode fallback") },
                emit = { samples ->
                    assertFalse("Delivered queued PCM after producer cancellation", cancelled)
                    emittedSamples += samples.size
                },
                nowNanos = { testScheduler.currentTime * 1_000_000L },
                workerContext = UnconfinedTestDispatcher(testScheduler),
            )
        }
        assertEquals("cancel queued output", failure.message)
        assertEquals(32, emittedSamples)
    }
    @Test fun parentCancellationAfterEarlyOutputStopsAllChildren() = runTest {
        var deliveries = 0
        val failure = failureOf { withTimeout(450) { trace(sink = { deliveries++ }) } }
        assertTrue(failure is CancellationException)
        assertEquals(4, deliveries)
    }
    private suspend fun TestScope.cancellationCase(where: String) {
        var calls = 0
        var fullCalls = 0
        val failure = failureOf {
            withTimeout(1_000) {
                streamQwenEarlyPcm(
                    config = config,
                    checkActive = {
                        if (where == "check" && ++calls == 2) throw CancellationException("cancel-check")
                    },
                    generate = { send ->
                        if (where == "producer") throw CancellationException("cancel-producer")
                        send(longArrayOf(0, 1))
                        delay(100)
                        longArrayOf(0, 1)
                    },
                    resetDecoder = { if (where == "reset") throw CancellationException("cancel-reset") },
                    decodeBatch = {
                        if (where == "decoder") throw CancellationException("cancel-decoder")
                        pcm(it)
                    },
                    decodeFull = { fullCalls++; pcm(it) }, emit = {},
                    workerContext = StandardTestDispatcher(testScheduler),
                )
            }
        }
        assertTrue(failure is CancellationException)
        assertEquals("cancel-$where", failure.message)
        assertEquals(0, fullCalls)
    }
    private suspend fun failureOf(block: suspend () -> Unit): Throwable {
        try { block() } catch (failure: Throwable) { return failure }
        throw AssertionError("Expected failure")
    }
}
