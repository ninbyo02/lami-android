package io.github.ninbyo02.lami.asr.platform.sherpa

import io.github.ninbyo02.lami.asr.foundation.audio.Pcm16Frame
import io.github.ninbyo02.lami.asr.foundation.testing.fixtureVerifiedModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SherpaOfflineAsrEngineTest {
    private val recognizers = mutableListOf<RecordingRecognizer>()
    private val engine = SherpaOfflineAsrEngine(
        createRecognizer = {
            RecordingRecognizer("transcript ${recognizers.size + 1}").also(recognizers::add)
        },
        elapsedRealtime = { 1_000L },
    )
    private val model = fixtureVerifiedModel()

    @Test
    fun `overlapping sessions keep independent audio and closing one leaves the other usable`() = runBlocking {
        engine.use {
            val first = engine.open(model)
            val second = engine.open(model)
            first.accept(frame(16_384))
            second.accept(frame(-8_192))
            first.accept(frame(8_192))

            assertEquals("transcript 1", first.finish().finalText)
            first.close()
            second.accept(frame(-16_384))
            assertEquals("transcript 2", second.finish().finalText)
            second.close()

            assertArrayEquals(floatArrayOf(0.5f, 0.25f), recognizers[0].audio, 0.0f)
            assertArrayEquals(floatArrayOf(-0.25f, -0.5f), recognizers[1].audio, 0.0f)
        }
        assertEquals(listOf(1, 1), recognizers.map { it.closeCalls })
    }

    @Test
    fun `closing engine releases the idle recognizer and leaves active sessions owned by the caller`() = runBlocking {
        val idle = engine.open(model)
        val active = engine.open(model)
        idle.close()
        active.accept(frame(16_384))

        engine.close()
        engine.close()

        assertEquals(listOf(1, 0), recognizers.map { it.closeCalls })
        assertThrows(IllegalStateException::class.java) { runBlocking { engine.open(model) } }
        active.accept(frame(-8_192))
        assertEquals("transcript 2", active.finish().finalText)
        active.close()
        active.close()
        assertArrayEquals(floatArrayOf(0.5f, -0.25f), recognizers[1].audio, 0.0f)
        assertEquals(listOf(1, 1), recognizers.map { it.closeCalls })
    }

    @Test
    fun `closing a session allows safe warm reuse for the next utterance`() = runBlocking {
        engine.use {
            val first = engine.open(model)
            first.accept(frame(8_192, 16_384))
            first.cancel()
            first.close()
            first.close()
            assertThrows(IllegalStateException::class.java) { runBlocking { first.accept(frame(0)) } }

            engine.open(model).use { next ->
                next.accept(frame(-8_192))
                assertEquals("transcript 1", next.finish().finalText)
            }
            assertArrayEquals(floatArrayOf(-0.25f), recognizers.single().audio, 0.0f)
            assertEquals(0, recognizers.single().closeCalls)
        }
        assertEquals(1, recognizers.single().closeCalls)
    }

    @Test
    fun `a failed release can be retried and retires the recognizer`() = runBlocking {
        engine.use {
            val first = engine.open(model)
            val second = engine.open(model)
            first.close()
            recognizers[1].failNextClose = true
            assertThrows(IllegalStateException::class.java) { second.close() }

            engine.open(model).use {
                // Retry the release with an empty idle slot.
                second.close()
                engine.open(model).use { next ->
                    next.accept(frame(16_384))
                    assertEquals("transcript 3", next.finish().finalText)
                }
            }
        }
        assertEquals(listOf(1, 2, 1), recognizers.map { it.closeCalls })
    }

    private fun frame(vararg samples: Short) = Pcm16Frame(16_000, samples)

    private class RecordingRecognizer(private val text: String) : SherpaOfflineRecognizer {
        var audio = FloatArray(0)
            private set
        var closeCalls = 0
            private set
        var failNextClose = false
        private var closed = false

        override fun transcribe(samples: FloatArray): String {
            check(!closed)
            audio = samples.copyOf()
            return text
        }

        override fun close() {
            check(!closed)
            closeCalls++
            if (failNextClose) {
                failNextClose = false
                error("release failed")
            }
            closed = true
        }
    }
}
