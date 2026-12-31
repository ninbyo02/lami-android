package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BufferedChatReplyPlaybackTest {
    @Test
    fun longReplyDrainsOrderedBatchesBeforeSynthesisFinishes() = runBlocking {
        val progress = LocalSpeechPlayback()
        val session = TestSession()
        val renderedAtPlayback = mutableListOf<Int>()
        val batches = mutableListOf<List<Float>>()

        play(session, progress, 1..7, limit = 10) { chunks, started ->
            renderedAtPlayback += session.generated.size
            batches += drain(chunks, started)
        }

        assertEquals(listOf(3, 5, 7, 7), renderedAtPlayback)
        assertEquals(listOf(8, 8, 8, 4), batches.map(List<Float>::size))
        assertEquals((1..7).flatMap { value -> List(4) { value / 10f } }, batches.flatten())
        assertEquals(emptyList<String>(), progress.continuation().fragments)
    }

    @Test
    fun replyBelowTheLimitWaitsForTheLastPhraseAndUsesOneTrack() = runBlocking {
        val session = TestSession()
        val batches = mutableListOf<List<Float>>()

        play(session, LocalSpeechPlayback(), 1..2, limit = 10) { chunks, started ->
            assertEquals(listOf(1, 2), session.generated)
            batches += drain(chunks, started)
        }

        assertEquals(listOf(List(4) { 0.1f } + List(4) { 0.2f }), batches)
    }

    @Test
    fun productionLimitPlaysThirtySecondsAtATime() = runBlocking {
        val phraseFrames = 15 * LamiPcmContract.SAMPLE_RATE
        val session = TestSession { phrase, emit -> emit(FloatArray(phraseFrames) { phrase / 10f }) }
        val progress = LocalSpeechPlayback()
        val trackFrames = mutableListOf<Int>()

        withContext(progress) {
            playBufferedChatReply(session, progress, CompletableDeferred(), {}, trimPauses = false,
                playPcm = { chunks, started ->
                    var frames = 0
                    for (block in chunks) {
                        started.complete(0L)
                        frames += block.size
                    }
                    trackFrames += frames
                }) { render ->
                for (phrase in 1..5) render(progress.enqueue(phrase.toString(), phrase))
            }
        }

        assertEquals(listOf(720_000, 720_000, 360_000), trackFrames)
        assertEquals(emptyList<String>(), progress.continuation().fragments)
    }

    @Test
    fun cancellationOfBlockedPlaybackCancelsSynthesisAndReleasesItsBatch() = runBlocking {
        val progress = LocalSpeechPlayback()
        val session = TestSession()
        val playback = CompletableDeferred<ReceiveChannel<FloatArray>>()
        val request = launch {
            play(session, progress, 1..7, limit = 8) { chunks, _ ->
                playback.complete(chunks)
                awaitCancellation()
            }
        }

        val channel = try {
            withTimeout(5_000) { playback.await() }.also {
                assertEquals(listOf(1, 2), session.generated)
            }
        } finally {
            request.cancelAndJoin()
        }

        assertTrue(channel.tryReceive().isClosed)
        assertEquals(listOf(1, 2), session.generated)
        assertEquals(1, session.cancels)
        assertEquals(LocalSpeechPlayback.Continuation(emptyList(), emptyList()), progress.continuation())
    }

    @Test
    fun oversizedPhraseIsRejectedWithoutPlayingItsPartialPcm() = runBlocking {
        val progress = LocalSpeechPlayback()
        val session = TestSession { phrase, emit ->
            if (phrase == 1) {
                emit(FloatArray(8) { 0.1f })
            } else {
                emit(FloatArray(6) { 0.2f })
                emit(FloatArray(3) { 0.2f })
                error("The renderer should reject the block that exceeds the phrase budget")
            }
        }
        val batches = mutableListOf<List<Float>>()

        val result = runCatching {
            play(session, progress, 1..3, limit = 8) { chunks, started -> batches += drain(chunks, started) }
        }

        assertEquals("Voice model exceeded the PCM limit for one phrase", result.exceptionOrNull()?.message)
        assertEquals(listOf(List(8) { 0.1f }), batches)
        assertEquals(listOf(1, 2), session.generated)
        assertEquals(1, session.cancels)
        assertEquals(LocalSpeechPlayback.Continuation(emptyList(), listOf("2")), progress.continuation())
    }

    @Test
    fun failedSynthesisLeavesOnlyUnreadPhrasesForFallback() = runBlocking {
        val progress = LocalSpeechPlayback()
        val failure = IllegalStateException("Decoder failed")
        val session = TestSession { phrase, emit ->
            emit(FloatArray(4) { phrase / 10f })
            if (phrase == 3) throw failure
        }
        val batches = mutableListOf<List<Float>>()

        val result = runCatching {
            play(session, progress, 1..4, limit = 8) { chunks, started -> batches += drain(chunks, started) }
        }

        val reportedFailure = result.exceptionOrNull()
        assertEquals(failure.javaClass, reportedFailure?.javaClass)
        assertEquals(failure.message, reportedFailure?.message)
        assertEquals(listOf(List(4) { 0.1f } + List(4) { 0.2f }), batches)
        assertEquals(listOf(1, 2, 3), session.generated)
        assertEquals(1, session.cancels)
        assertEquals(LocalSpeechPlayback.Continuation(emptyList(), listOf("3")), progress.continuation())
    }

    @Test
    fun failedOutputKeepsOnlyTheCurrentUnplayedPcmAndUnreadText() = runBlocking {
        val progress = LocalSpeechPlayback()
        val session = TestSession()
        val failure = IllegalStateException("Output failed")
        val batches = mutableListOf<List<Float>>()

        val result = runCatching {
            play(session, progress, 1..7, limit = 12) { chunks, started ->
                batches += drain(chunks, started)
                if (batches.size == 2) {
                    progress.presented(6)
                    throw failure
                }
            }
        }

        val reportedFailure = result.exceptionOrNull()
        assertEquals(failure.javaClass, reportedFailure?.javaClass)
        assertEquals(failure.message, reportedFailure?.message)
        assertEquals(listOf(12, 12), batches.map(List<Float>::size))
        assertEquals((1..6).toList(), session.generated)
        assertEquals(1, session.cancels)
        val continuation = progress.continuation()
        assertArrayEquals(floatArrayOf(0.5f, 0.5f), continuation.localTail.single(), 0f)
        assertEquals(listOf("6"), continuation.fragments)
    }

    private suspend fun play(
        session: TestSession,
        progress: LocalSpeechPlayback,
        phrases: IntRange,
        limit: Int,
        output: suspend (ReceiveChannel<FloatArray>, CompletableDeferred<Long>) -> Unit,
    ) = withContext(progress) {
        playBufferedChatReply(session, progress, CompletableDeferred(), {}, trimPauses = false, playPcm = output,
            maxBatchFrames = limit) { render ->
            for (phrase in phrases) render(progress.enqueue(phrase.toString(), phrase))
        }
    }

    private suspend fun drain(chunks: ReceiveChannel<FloatArray>, started: CompletableDeferred<Long>): List<Float> {
        val pcm = mutableListOf<Float>()
        for (block in chunks) {
            started.complete(0L)
            pcm.addAll(block.asList())
        }
        return pcm
    }

    private class TestSession(
        private val render: suspend (Int, suspend (FloatArray) -> Unit) -> Unit = { phrase, emit ->
            val block = FloatArray(2) { phrase / 10f }
            repeat(2) { emit(block) }
        },
    ) : LamiResidentPcmSession {
        val generated = mutableListOf<Int>()
        var cancels = 0
            private set

        override suspend fun synthesize(text: String): FloatArray = error("The fixture emits streaming PCM")

        override suspend fun stream(text: String, emit: suspend (FloatArray) -> Unit) {
            val phrase = text.toInt()
            generated += phrase
            render(phrase, emit)
        }

        override fun cancel() { cancels++ }

        override suspend fun close() = Unit
    }
}
