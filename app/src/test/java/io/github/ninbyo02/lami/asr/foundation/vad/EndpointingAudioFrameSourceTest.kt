package io.github.ninbyo02.lami.asr.foundation.vad

import io.github.ninbyo02.lami.asr.foundation.audio.AudioFrameSource
import io.github.ninbyo02.lami.asr.foundation.audio.Pcm16Frame
import java.util.ArrayDeque
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EndpointingAudioFrameSourceTest {
    @Test
    fun `cancelling during silence stops the internal loop and clears pre-roll`() = runBlocking {
        val interrupted = frame(2)
        val source = QueueSource(listOf(frame(1), interrupted, frame(3)))
        val policy = VadEndpointPolicy()
        val capture = launch {
            val job = currentCoroutineContext().job
            val vad = object : VadEngine {
                override fun accept(frame: Pcm16Frame): VadEvent {
                    if (frame === interrupted) job.cancel()
                    return VadEvent.Silence
                }

                override fun reset() = Unit
                override fun close() = Unit
            }
            EndpointingAudioFrameSource(source, vad, policy).use { it.read() }
        }
        withTimeout(2_000) { capture.join() }
        assertTrue(capture.isCancelled)
        assertEquals(2, source.readCount)
        assertEquals(1, source.stopCount)
        assertEquals(1, source.closeCount)
        assertEquals(0, policy.retainedFrameCountForTest)
        assertEquals(1, policy.lastZeroizedFrameCountForTest)
        assertTrue(policy.lastZeroizeVerifiedForTest)
        assertTrue(interrupted.copySamples().all { it == 0.toShort() })
    }

    @Test
    fun `confirmed speech emits pre-roll and speech frames in order`() = runBlocking {
        val frames = (1..28).map(::frame)
        val events = List(15) { VadEvent.Silence } +
            listOf(VadEvent.SpeechStarted) +
            List(12) { VadEvent.Speech }
        val source = QueueSource(frames)
        val vad = QueueVad(events)
        val endpointing = EndpointingAudioFrameSource(source, vad, VadEndpointPolicy())

        val emitted = List(28) { endpointing.read()!!.copySamples()[0].toInt() }

        assertEquals((1..28).toList(), emitted)
        endpointing.close()
        assertEquals(1, source.stopCount)
        assertEquals(1, source.closeCount)
        assertEquals(1, vad.closeCount)
    }

    @Test
    fun `no speech terminates as discard and cannot publish an empty final`() {
        val config = VadEndpointConfig(
            preRollFrames = 1,
            postRollFrames = 1,
            minimumSpeechFrames = 1,
            endSilenceFrames = 2,
            noSpeechTimeoutFrames = 3,
            hardLimitFrames = 10,
        )
        val endpointing = EndpointingAudioFrameSource(
            QueueSource(List(3) { frame(it + 1) }),
            QueueVad(List(3) { VadEvent.Silence }),
            VadEndpointPolicy(config),
        )

        val failure = assertThrows(VadInputDiscardedException::class.java) {
            runBlocking { endpointing.read() }
        }

        assertEquals(DiscardReason.NO_SPEECH, failure.reason)
        endpointing.close()
    }

    @Test
    fun `terminal observer distinguishes no speech and cannot alter capture`() = runBlocking {
        val terminals = mutableListOf<VadEndpointTerminal>()
        val config = VadEndpointConfig(preRollFrames = 1, postRollFrames = 1,
            minimumSpeechFrames = 1, endSilenceFrames = 2, noSpeechTimeoutFrames = 3, hardLimitFrames = 10)
        val endpointing = EndpointingAudioFrameSource(
            QueueSource(List(3) { frame(it + 1) }), QueueVad(List(3) { VadEvent.Silence }),
            VadEndpointPolicy(config, onTerminal = { terminals += it; error("observer failure") }),
        )
        assertThrows(VadInputDiscardedException::class.java) { runBlocking { endpointing.read() } }
        endpointing.close()
        assertEquals(listOf(VadEndpointTerminal.Discard(DiscardReason.NO_SPEECH)), terminals)
    }

    @Test
    fun `end silence drains post-roll and then ends the ASR stream`() = runBlocking {
        val config = VadEndpointConfig(
            preRollFrames = 1,
            postRollFrames = 1,
            minimumSpeechFrames = 1,
            endSilenceFrames = 2,
            noSpeechTimeoutFrames = 5,
            hardLimitFrames = 10,
        )
        val endpointing = EndpointingAudioFrameSource(
            QueueSource(listOf(frame(1), frame(2), frame(3))),
            QueueVad(listOf(VadEvent.SpeechStarted, VadEvent.SpeechEnded, VadEvent.Silence)),
            VadEndpointPolicy(config),
        )

        assertEquals(1, endpointing.read()!!.copySamples()[0].toInt())
        assertEquals(2, endpointing.read()!!.copySamples()[0].toInt())
        assertNull(endpointing.read())
        endpointing.close()
    }

    private fun frame(value: Int) = Pcm16Frame(16_000, ShortArray(320) { value.toShort() })

    private class QueueSource(frames: List<Pcm16Frame>) : AudioFrameSource {
        private val frames = ArrayDeque(frames)
        var readCount = 0
            private set
        var stopCount = 0
        var closeCount = 0

        override suspend fun read(): Pcm16Frame? {
            readCount++
            return frames.pollFirst()
        }

        override fun stop() {
            stopCount += 1
        }

        override fun close() {
            closeCount += 1
        }
    }

    private class QueueVad(events: List<VadEvent>) : VadEngine {
        private val events = ArrayDeque(events)
        var closeCount = 0

        override fun accept(frame: Pcm16Frame): VadEvent =
            checkNotNull(events.pollFirst())

        override fun reset() = Unit

        override fun close() {
            closeCount += 1
        }
    }
}
