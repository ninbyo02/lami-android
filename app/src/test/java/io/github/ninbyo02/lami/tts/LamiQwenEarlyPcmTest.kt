package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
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
        val arrivals: List<Pair<Long, Int>>, val fallbackCalls: Int, val finishCalls: Int,
    )
    private suspend fun TestScope.trace(
        frames: Int = 24, interval: Long = 100, prefill: Long = 0,
        stallAfterBatch: Int = -1, stallMillis: Long = 0,
        decoderFailureFrame: Int = -1, silent: Boolean = false, sink: suspend (FloatArray) -> Unit = {},
    ): Outcome {
        val output = mutableListOf<Float>()
        val arrivals = mutableListOf<Pair<Long, Int>>()
        var fallbackCalls = 0
        var finishCalls = 0
        var closed = false
        val waveformOwner = ThreadLocal<Boolean>()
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
            resetDecoder = {
                assertTrue(waveformOwner.get() == true)
                assertFalse(closed)
            },
            decodeBatch = { batch ->
                assertTrue(waveformOwner.get() == true)
                assertFalse(closed)
                if (batch[0] >= decoderFailureFrame && decoderFailureFrame >= 0) error("decoder failure")
                if (silent) FloatArray(batch.size * config.samplesPerFrame) else pcm(batch)
            },
            decodeFull = { codes ->
                assertFalse(waveformOwner.get() == true)
                closed = true
                fallbackCalls++
                pcm(codes)
            },
            emit = { samples ->
                sink(samples)
                arrivals.add(testScheduler.currentTime to samples.size)
                output.addAll(samples.toList())
            },
            finishDecoder = {
                assertTrue(waveformOwner.get() == true)
                assertFalse("Decoder was already closed", closed)
                finishCalls++
            },
            onDecoderFailure = { closed = true },
            nowNanos = { testScheduler.currentTime * 1_000_000L },
            workerContext = StandardTestDispatcher(testScheduler) + waveformOwner.asContextElement(true),
        )
        println("TRACE frames=$frames interval_ms=$interval prefill_ms=$prefill stall_ms=$stallMillis " +
            "first_emit_ms=${report.firstEmitMillis} before_eos=${report.startedBeforeEos} " +
            "fallback_offset=${report.fullDecoderOffsetSamples}")
        return Outcome(report, output.toFloatArray(), arrivals, fallbackCalls, finishCalls)
    }

    @Test fun fastProducerEmitsBeforeEosWithoutChangingSamples() = runTest {
        val out = trace()
        assertTrue(out.report.startedBeforeEos)
        assertEquals(400L, out.report.firstEmitMillis)
        assertEquals(0, out.fallbackCalls)
        assertEquals(1, out.finishCalls)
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
        assertEquals(1, out.finishCalls)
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
        assertEquals(0, out.finishCalls)
        assertArrayEquals(pcm(LongArray(132) { it.toLong() }), out.emitted, 0f)
    }
    @Test fun overflowBeforePlaybackEmitsFullDecoderOnce() = runTest {
        val out = trace(frames = 132, interval = 200)
        assertFalse(out.report.startedBeforeEos)
        assertEquals(0, out.report.fullDecoderOffsetSamples)
        assertEquals(1, out.fallbackCalls)
        assertEquals(0, out.finishCalls)
        assertArrayEquals(pcm(LongArray(132) { it.toLong() }), out.emitted, 0f)
    }
    @Test fun decoderFailureBeforeOutputFallsBackOnce() = runTest {
        val out = trace(decoderFailureFrame = 0)
        assertFalse(out.report.startedBeforeEos)
        assertEquals(1, out.fallbackCalls)
        assertEquals(0, out.finishCalls)
        assertArrayEquals(pcm(LongArray(24) { it.toLong() }), out.emitted, 0f)
    }
    @Test fun silentDecoderFallsBackWithoutFinishingClosedDecoder() = runTest {
        val out = trace(silent = true)
        assertEquals(0, out.report.fullDecoderOffsetSamples)
        assertEquals(1, out.fallbackCalls)
        assertEquals(0, out.finishCalls)
        assertEquals(1, out.arrivals.size)
        assertArrayEquals(pcm(LongArray(24) { it.toLong() }), out.emitted, 0f)
    }
    @Test fun pipelineContinuesWithFullDecoderAfterStatefulFallback() = runTest {
        for (appendFails in listOf(false, true)) {
            var statefulAvailable = true
            var resets = 0
            var decoderFailures = 0
            var finishes = 0
            val fullCalls = mutableListOf<Long>()
            val output = mutableListOf<FloatArray>()
            streamQwenCodecPipeline(
                inputs = flowOf(0L, 2L),
                generate = { _, firstFrame, send -> send(longArrayOf(firstFrame, firstFrame + 1)) },
                consume = { sequence, firstFrame, feed ->
                    val decodeBatch: ((LongArray) -> FloatArray)? = if (statefulAvailable) {
                        { batch ->
                            if (appendFails) error("decoder failure")
                            FloatArray(batch.size * config.samplesPerFrame)
                        }
                    } else null
                    val report = streamQwenEarlyPcm(
                        config = config, checkActive = {}, generate = feed::forward,
                        resetDecoder = { assertTrue(statefulAvailable); resets++ },
                        decodeBatch = decodeBatch,
                        decodeFull = { codes ->
                            assertArrayEquals(longArrayOf(firstFrame, firstFrame + 1), codes)
                            assertFalse(statefulAvailable)
                            fullCalls += sequence
                            pcm(codes)
                        },
                        emit = { output += it },
                        finishDecoder = { assertTrue(statefulAvailable); finishes++ },
                        onDecoderFailure = {
                            assertTrue(statefulAvailable)
                            decoderFailures++
                            statefulAvailable = false
                        },
                        nowNanos = { testScheduler.currentTime * 1_000_000L },
                        workerContext = StandardTestDispatcher(testScheduler),
                    )
                    assertEquals(0, report.fullDecoderOffsetSamples)
                    assertEquals(2 * config.samplesPerFrame, report.emittedSamples)
                },
                checkActive = {},
                config = QwenCodecPipelineConfig(codeGroups = 1, batchFrames = 2),
                producerContext = StandardTestDispatcher(testScheduler),
            )
            assertEquals(1, resets)
            assertEquals(1, decoderFailures)
            assertEquals(0, finishes)
            assertEquals(listOf(0L, 1L), fullCalls)
            assertEquals(2, output.size)
            assertArrayEquals(pcm(longArrayOf(0, 1)), output[0], 0f)
            assertArrayEquals(pcm(longArrayOf(2, 3)), output[1], 0f)
        }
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
    @Test fun finishCancellationWakesCoordinator() = runTest { cancellationCase("finish") }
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
    @Test fun finishFailurePropagatesWithoutReplayingDeliveredPcm() = runTest {
        val codes = longArrayOf(0, 1)
        val output = mutableListOf<Float>()
        val failure = failureOf {
            streamQwenEarlyPcm(
                config = config, checkActive = {}, generate = { send -> send(codes); codes },
                resetDecoder = {}, decodeBatch = ::pcm,
                decodeFull = { error("No full decoder fallback") },
                emit = { output.addAll(it.toList()) },
                finishDecoder = { error("finish failure") },
                workerContext = StandardTestDispatcher(testScheduler),
            )
        }
        assertEquals("finish failure", failure.message)
        assertArrayEquals(pcm(codes), output.toFloatArray(), 0f)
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
                    finishDecoder = { if (where == "finish") throw CancellationException("cancel-finish") },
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
