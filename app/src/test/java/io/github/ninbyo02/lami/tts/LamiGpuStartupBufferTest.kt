package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LamiGpuStartupBufferTest {
    private val config = LamiPcmPrebufferConfig(minimumMs = 1_000, maximumMs = 1_000, gapSafetyMarginMs = 0)
    private fun pcm(ms: Int, value: Float) = FloatArray(24 * ms) { value }

    @Test fun cpuBackupKeepsTheGreetingUntilTheSlowerFollowingVoiceArrives() = runTest {
        val greeting = pcm(1_280, .1f)
        val following = listOf(pcm(500, .2f), pcm(500, .3f), pcm(500, .4f))
        val tail = pcm(100, .5f)
        val chunks = Channel<FloatArray>(4)
        val collected = async {
            LamiPcmPrebuffer.collect(chunks,
                LamiPcmPrebufferConfig(minimumMs = 2_400, maximumMs = 2_400, gapSafetyMarginMs = 0),
                { testScheduler.currentTime }, {}, greeting)
        }
        runCurrent()
        assertFalse(collected.isCompleted)
        advanceTimeBy(1_800)
        following.forEach { chunks.send(it) }; chunks.send(tail)
        assertArrayEquals(greeting + following.reduce { a, b -> a + b }, collected.await(), 0f)
        assertEquals(1_800L, testScheduler.currentTime)
        assertSame(tail, chunks.receive())
        chunks.close()
    }

    @Test fun shortOpeningWaitsForTheFollowingVoiceAndKeepsEverySample() = runTest {
        // The hardware failure had 20,870 frames, followed by an 805 ms arrival gap.
        val first = FloatArray(12_000) { .1f }
        val rest = FloatArray(8_870) { .2f }
        val next = pcm(500, .3f)
        val tail = pcm(200, .4f)
        val chunks = Channel<FloatArray>(4).also { it.trySend(rest) }
        val observed = mutableListOf<FloatArray>()
        val collected = async {
            LamiPcmPrebuffer.collect(chunks, config, { testScheduler.currentTime },
                { observed += it }, firstChunk = first)
        }
        runCurrent()
        assertFalse(collected.isCompleted)
        advanceTimeBy(805)
        chunks.send(next); chunks.send(tail)
        val result = collected.await()
        assertEquals(805L, testScheduler.currentTime)
        assertArrayEquals(first + rest + next, result, 0f)
        assertEquals(listOf(first, rest, next), observed)
        assertSame(tail, chunks.receive())
        chunks.close()
    }

    @Test fun fastLongPhraseStartsOnItsBurstWithoutWaitingForReplyCompletion() = runTest {
        val first = pcm(266, .1f)
        val next = pcm(500, .2f)
        val third = pcm(500, .3f)
        val chunks = Channel<FloatArray>(4)
        val collected = async {
            LamiPcmPrebuffer.collect(chunks, config, { testScheduler.currentTime }, {}, first)
        }
        runCurrent()
        advanceTimeBy(90)
        chunks.send(next); chunks.send(third)
        assertArrayEquals(first + next + third, collected.await(), 0f)
        assertEquals(90L, testScheduler.currentTime)
        assertFalse(chunks.isClosedForReceive)
        chunks.close()
    }

    @Test fun standaloneShortReplyFlushesAtEosInsteadOfWaitingForOneSecond() = runTest {
        val first = pcm(500, .1f)
        val tail = floatArrayOf(.2f, .3f)
        val chunks = Channel<FloatArray>(1).also { it.trySend(tail); it.close() }
        val result = LamiPcmPrebuffer.collect(chunks, config, { testScheduler.currentTime }, {}, first)
        assertArrayEquals(first + tail, result, 0f)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun cancellationWhileWaitingDoesNotConsumeFutureVoice() = runTest {
        val chunks = Channel<FloatArray>(1)
        val collected = async {
            LamiPcmPrebuffer.collect(chunks, config, { testScheduler.currentTime }, {}, pcm(500, .1f))
        }
        runCurrent()
        assertFalse(collected.isCompleted)
        collected.cancelAndJoin()
        val later = pcm(500, .2f)
        chunks.send(later)
        assertSame(later, chunks.receive())
        chunks.close()
    }

    @Test fun aFailedSourceCannotReleaseAPartialOpeningAsSuccessfulEos() = runTest {
        val failure = IllegalStateException("GPU stopped")
        val chunks = Channel<FloatArray>(1).also { it.close(failure) }
        val thrown = runCatching {
            LamiPcmPrebuffer.collect(chunks, config, { testScheduler.currentTime }, {}, pcm(500, .1f))
        }.exceptionOrNull()
        assertSame(failure, thrown)
    }
}
