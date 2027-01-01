package io.github.ninbyo02.lami.asr.platform.sherpa

import io.github.ninbyo02.lami.asr.foundation.audio.Pcm16Frame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class SherpaOfflineAsrPcmCleanupTest {
    private val pcm = ShortArray(8)
    private val frame = Pcm16Frame(16_000, shortArrayOf(16_384, -8_192))
    private var normalized: FloatArray? = null

    @Test
    fun `finish clears the accumulated and normalized PCM on success`() = runBlocking {
        session().use { session ->
            session.accept(frame)

            assertEquals("transcript", session.finish().finalText)
            assertPcmErased()
        }
    }

    @Test
    fun `cancel clears buffered PCM before opening a stream`() = runBlocking {
        session(createStream = { error("a canceled session must not open a stream") }).use { session ->
            session.accept(frame)
            assertEquals(16_384.toShort(), pcm[0])

            session.cancel()

            assertArrayEquals(ShortArray(pcm.size), pcm)
            assertNull(normalized)
        }
    }

    @Test
    fun `stream creation failure clears the accumulated and normalized PCM`() = runBlocking {
        val failure = IllegalStateException("stream creation failed")
        session(createStream = { throw failure }, decode = { error("stream was not created") }).use { session ->
            session.accept(frame)

            assertSame(failure, runCatching { session.finish() }.exceptionOrNull())
            assertPcmErased()
        }
    }

    @Test
    fun `native decode failure clears the accumulated and normalized PCM`() = runBlocking {
        val failure = IllegalStateException("native decode failed")
        session(decode = { throw failure }).use { session ->
            session.accept(frame)

            assertSame(failure, runCatching { session.finish() }.exceptionOrNull())
            assertPcmErased()
        }
    }

    @Test
    fun `cancellation during recognition clears the accumulated and normalized PCM`() = runBlocking {
        val failure = CancellationException("recognition canceled")
        session(decode = { throw failure }).use { session ->
            session.accept(frame)

            assertSame(failure, runCatching { session.finish() }.exceptionOrNull())
            assertPcmErased()
        }
    }

    private fun session(
        createStream: () -> Unit = {},
        decode: () -> String = { " transcript " },
    ) = SherpaOfflineAsrSession(
        resources = OfflineSessionResources(
            fingerprint = "model-fingerprint",
            pcm = pcm,
            recognizer = object : SherpaOfflineRecognizer {
                override fun transcribe(samples: FloatArray): String {
                    normalized = samples
                    assertArrayEquals(floatArrayOf(0.5f, -0.25f), samples, 0.0f)
                    assertArrayEquals(ShortArray(pcm.size), pcm)
                    createStream()
                    return decode()
                }

                override fun close() = Unit
            },
        ),
        modelId = "model",
        modelVersion = "1",
        elapsedRealtime = { 1_000L },
        releaseResources = OfflineSessionResources::close,
    )

    private fun assertPcmErased() {
        assertArrayEquals(ShortArray(pcm.size), pcm)
        assertArrayEquals(FloatArray(frame.sampleCount), checkNotNull(normalized), 0.0f)
    }
}
