package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LamiSupertonicPcmStreamTest {
    @Test
    fun queuesTheThirdNativeChunkWhileTheSecondIsBeingConsumed() = runBlocking {
        withTimeout(5_000) {
            val consumingFirst = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val firstReturned = CompletableDeferred<Unit>()
            val consumingSecond = CompletableDeferred<Unit>()
            val releaseSecond = CompletableDeferred<Unit>()
            val nativeFinished = CompletableDeferred<Unit>()
            val received = mutableListOf<Float>()
            val rendered = async {
                streamSupertonicNativePcm(
                    nativeDispatcher = Dispatchers.IO,
                    generate = { callback ->
                        val reused = FloatArray(1)
                        for (index in 1..3) {
                            reused[0] = index.toFloat()
                            callback(reused)
                            if (index == 1) firstReturned.complete(Unit)
                        }
                        reused[0] = -1f
                        nativeFinished.complete(Unit)
                        3
                    },
                    consume = { chunk ->
                        when (chunk.single()) {
                            1f -> {
                                consumingFirst.complete(Unit)
                                releaseFirst.await()
                            }
                            2f -> {
                                consumingSecond.complete(Unit)
                                releaseSecond.await()
                            }
                        }
                        received += chunk.single()
                    },
                )
            }

            consumingFirst.await()
            assertNull(withTimeoutOrNull(100) { firstReturned.await() })
            releaseFirst.complete(Unit)
            consumingSecond.await()
            nativeFinished.await()
            releaseSecond.complete(Unit)
            assertEquals(3, rendered.await())
            assertEquals(listOf(1f, 2f, 3f), received)
        }
    }

    @Test
    fun cancellingUnblocksNativeDeliveryAndWaitsForNativeReturn() = runBlocking {
        withTimeout(5_000) {
            val deliveringFourth = CompletableDeferred<Unit>()
            val deliveryReleased = CompletableDeferred<Unit>()
            val allowNativeReturn = CompletableDeferred<Unit>()
            val nativeFinished = CompletableDeferred<Unit>()
            val rendered = launch {
                streamSupertonicNativePcm(
                    nativeDispatcher = Dispatchers.IO,
                    generate = { callback ->
                        for (index in 1..4) {
                            if (index == 4) deliveringFourth.complete(Unit)
                            callback(floatArrayOf(index.toFloat()))
                        }
                        deliveryReleased.complete(Unit)
                        withContext(NonCancellable) { allowNativeReturn.await() }
                        nativeFinished.complete(Unit)
                    },
                    consume = { if (it.single() == 2f) awaitCancellation() },
                )
            }

            try {
                deliveringFourth.await()
                assertNull(withTimeoutOrNull(100) { deliveryReleased.await() })
                rendered.cancel()
                deliveryReleased.await()
                assertFalse(rendered.isCompleted)
            } finally {
                allowNativeReturn.complete(Unit)
            }
            rendered.join()
            assertTrue(nativeFinished.isCompleted)
        }
    }

    @Test
    fun consumerFailureIsPropagatedAfterNativeReturns() = runBlocking {
        withTimeout(5_000) {
            val failure = IllegalStateException("PCM write failed")
            val nativeFinished = CompletableDeferred<Unit>()
            val result = runCatching {
                streamSupertonicNativePcm(
                    nativeDispatcher = Dispatchers.IO,
                    generate = { callback ->
                        for (index in 1..4) callback(floatArrayOf(index.toFloat()))
                        nativeFinished.complete(Unit)
                    },
                    consume = { if (it.single() == 2f) throw failure },
                )
            }

            val thrown = result.exceptionOrNull()
            assertEquals(failure.javaClass, thrown?.javaClass)
            assertEquals(failure.message, thrown?.message)
            assertTrue(nativeFinished.isCompleted)
        }
    }
}
