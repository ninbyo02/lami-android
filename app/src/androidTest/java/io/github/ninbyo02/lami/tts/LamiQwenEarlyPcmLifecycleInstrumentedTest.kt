package io.github.ninbyo02.lami.tts

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the waveform wrapper and real coroutine workers without requiring native GPU models. */
@RunWith(AndroidJUnit4::class)
class LamiQwenEarlyPcmLifecycleInstrumentedTest {
    private val config = QwenEarlyPcmConfig()

    private enum class Fallback { SILENCE, APPEND_FAILURE, OVERFLOW }

    @Test
    fun eosAtCodecCapacityFinishesWaveformAndDeliversAllPcm() = runBlocking {
        withTimeout(15_000) {
            val prefillSize = 4
            val frameLimit = 8
            var hiddenPosition = prefillSize - 1
            var finishes = 0
            val output = mutableListOf<FloatArray>()
            val report = streamQwenEarlyPcm(
                config = config,
                checkActive = {},
                generate = { send ->
                    generateQwenCodecFrames(
                        budgets = listOf(QwenCodecFrameBudget(prefillSize, prefillSize + frameLimit)),
                        checkActive = {},
                        sampleToken = { _, frame ->
                            assertEquals(prefillSize + frame - 1, hiddenPosition)
                            if (frame == frameLimit) QWEN_CODEC_EOS else frame
                        },
                        onEos = {},
                        onFrameLimit = { error("EOS at the last position must finish the segment") },
                    ) { batch ->
                        val frame = batch.single()
                        send(codes(frame.token, 1))
                        hiddenPosition = frame.position
                    }
                    codes(0, frameLimit)
                },
                resetDecoder = {},
                decodeBatch = ::pcm,
                decodeFull = { error("All PCM should come from the streaming decoder") },
                emit = { output += it },
                finishDecoder = { finishes++ },
                nowNanos = { 0L },
            )

            assertEquals(1, finishes)
            assertFalse(report.startedBeforeEos)
            assertNull(report.fullDecoderOffsetSamples)
            assertEquals(frameLimit * config.samplesPerFrame, report.emittedSamples)
            assertArrayEquals(pcm(codes(0, frameLimit)), output.flatMap { it.asIterable() }.toFloatArray(), 0f)
        }
    }

    @Test
    fun fallbackClosesGpuWaveformWithoutFinishingAndDeliversPcmOnce() = runBlocking {
        for (fallback in Fallback.entries) {
            withTimeout(15_000) {
                val frames = if (fallback == Fallback.OVERFLOW) 132 else 16
                var closes = 0
                var finishes = 0
                var fullDecodes = 0
                val output = mutableListOf<FloatArray>()
                val decoder = LamiQwenFixedBatchWaveform(
                    hardwareEvidence = "instrumented fault injection",
                    resetDecoder = {},
                    decode = { batch, _ ->
                        when (fallback) {
                            Fallback.SILENCE -> FloatArray(batch.size / config.codeGroups * config.samplesPerFrame)
                            Fallback.APPEND_FAILURE -> error("injected append failure")
                            Fallback.OVERFLOW -> pcm(batch)
                        }
                    },
                    finishDecoder = { error("Finishing the stateful waveform during fallback") },
                    closeDecoder = { closes++ },
                )
                var active: LamiQwenStreamingWaveform? = decoder
                val clock = System.nanoTime()
                val report = streamQwenEarlyPcm(
                    config = config, checkActive = {},
                    generate = { send ->
                        for (offset in 0 until frames step 8) {
                            send(codes(offset, minOf(8, frames - offset)))
                        }
                        codes(0, frames)
                    },
                    resetDecoder = decoder::reset,
                    decodeBatch = decoder::append,
                    decodeFull = { all ->
                        active?.close()
                        active = null
                        assertEquals(1, closes)
                        fullDecodes++
                        pcm(all)
                    },
                    emit = { output += it },
                    finishDecoder = { finishes++; decoder.finish() },
                    onDecoderFailure = { active?.close(); active = null },
                    producedNanos = { clock },
                )
                assertNull(active)
                assertEquals(1, closes)
                assertEquals(0, finishes)
                assertEquals(1, fullDecodes)
                assertEquals(1, output.size)
                assertEquals(0, report.fullDecoderOffsetSamples)
                assertEquals(frames * config.samplesPerFrame, report.emittedSamples)
                assertArrayEquals(pcm(codes(0, frames)), output.single(), 0f)
            }
        }
    }

    @Test
    fun nextPipelineSegmentUsesFullDecoderAfterStatefulFallback() = runBlocking {
        withTimeout(15_000) {
            var closes = 0
            var resets = 0
            var fullDecodes = 0
            val output = mutableListOf<FloatArray>()
            var active: LamiQwenStreamingWaveform? = LamiQwenFixedBatchWaveform(
                hardwareEvidence = "instrumented silent waveform",
                resetDecoder = { resets++ },
                decode = { batch, _ -> FloatArray(batch.size / config.codeGroups * config.samplesPerFrame) },
                finishDecoder = { error("Finishing a waveform replaced by the full decoder") },
                closeDecoder = { closes++ },
            )
            streamQwenCodecPipeline(
                inputs = flowOf(0, 8),
                generate = { _, start, send -> send(codes(start, 8)) },
                consume = { _, start, feed ->
                    val decoder = active
                    streamQwenEarlyPcm(
                        config = config, checkActive = {}, generate = feed::forward,
                        resetDecoder = { decoder?.reset() },
                        decodeBatch = decoder?.let { it::append },
                        decodeFull = { all ->
                            assertNull(active)
                            assertArrayEquals(codes(start, 8), all)
                            fullDecodes++
                            pcm(all)
                        },
                        emit = { output += it },
                        finishDecoder = { error("Finishing a waveform replaced by the full decoder") },
                        onDecoderFailure = { active?.close(); active = null },
                    )
                },
                checkActive = {},
            )
            assertEquals(1, resets)
            assertEquals(1, closes)
            assertEquals(2, fullDecodes)
            assertEquals(2, output.size)
            assertArrayEquals(pcm(codes(0, 8)), output[0], 0f)
            assertArrayEquals(pcm(codes(8, 8)), output[1], 0f)
        }
    }

    private fun codes(start: Int, frames: Int) = LongArray(config.codeGroups * frames) { index ->
        start + (index % frames).toLong() + index / frames
    }

    private fun pcm(bookMajor: LongArray): FloatArray {
        val frames = bookMajor.size / config.codeGroups
        return FloatArray(frames * config.samplesPerFrame) { sample ->
            (bookMajor[sample / config.samplesPerFrame] * config.samplesPerFrame +
                sample % config.samplesPerFrame + 1) / 500_000f
        }
    }
}
