package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LamiQwenEarlyPcmSourceClockTest {
    private val config = QwenEarlyPcmConfig(sampleRate = 50, samplesPerFrame = 4, codeGroups = 1)
    private fun pcm(batch: LongArray) = FloatArray(batch.size * 4) { (it + 1) / 100f }

    @Test fun waitingForPreviousSegmentDoesNotRestartStartupBudget() = runTest {
        delay(2_100)
        val output = mutableListOf<Float>()
        val report = streamQwenEarlyPcm(
            config, {}, generate = { send ->
                repeat(12) { delay(100); send(longArrayOf(0, 1)) }
                LongArray(24)
            },
            resetDecoder = {}, decodeBatch = ::pcm,
            decodeFull = { error("No full decoder fallback") },
            emit = { output.addAll(it.toList()) },
            nowNanos = { testScheduler.currentTime * 1_000_000L },
            workerContext = StandardTestDispatcher(testScheduler),
            generationStartedNanos = 0L,
        )
        assertFalse(report.startedBeforeEos)
        assertEquals(3_300L, report.firstEmitMillis)
        assertArrayEquals(List(12) { pcm(longArrayOf(0, 1)).toList() }.flatten().toFloatArray(),
            output.toFloatArray(), 0f)
    }

    @Test fun drainingPrefetchedCodesCannotInventRecentProductionThroughput() = runTest {
        delay(1_000)
        var sourceTime = 0L
        val report = streamQwenEarlyPcm(
            config.copy(startupBudgetMillis = 10_000), {}, generate = { send ->
                repeat(8) { index ->
                    delay(100)
                    sourceTime = (index + 1) * 100_000_000L
                    send(longArrayOf(0, 1))
                }
                LongArray(16)
            },
            resetDecoder = {}, decodeBatch = ::pcm,
            decodeFull = { error("No full decoder fallback") }, emit = {},
            nowNanos = { testScheduler.currentTime * 1_000_000L },
            workerContext = StandardTestDispatcher(testScheduler),
            generationStartedNanos = 0L,
            producedNanos = { sourceTime },
        )
        assertFalse(report.startedBeforeEos)
        assertEquals(1_800L, report.firstEmitMillis)
    }

    @Test fun actualSourceEosPreventsFalseBeforeEosTelemetryDuringQueueDrain() = runTest {
        delay(200)
        var sourceTime = 0L
        var earlyCallbacks = 0
        val report = streamQwenEarlyPcm(
            config.copy(reserveMillis = 160, rateIntervals = 2, minimumObservationMillis = 20),
            {}, generate = { send ->
                repeat(6) { index ->
                    delay(10)
                    sourceTime = (index + 1) * 20_000_000L
                    send(longArrayOf(0, 1))
                }
                LongArray(12)
            },
            resetDecoder = {}, decodeBatch = ::pcm,
            decodeFull = { error("No full decoder fallback") }, emit = {},
            onEarlyStart = { earlyCallbacks++ },
            nowNanos = { testScheduler.currentTime * 1_000_000L },
            workerContext = StandardTestDispatcher(testScheduler),
            generationStartedNanos = 0L,
            producedNanos = { sourceTime },
            producerEosNanos = { 150_000_000L },
        )
        assertEquals(230L, report.firstEmitMillis)
        assertFalse(report.startedBeforeEos)
        assertEquals(0, earlyCallbacks)
        assertEquals(48, report.emittedSamples)
    }
}
