package io.github.ninbyo02.lami.tts

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LamiLiveVoiceResidentInstrumentedTest {
    @Test
    fun nextPhraseSynthesizesWhileOnePlaybackIsStillActive() = runBlocking {
        val playingFirst = CompletableDeferred<Unit>()
        val releasePlayback = CompletableDeferred<Unit>()
        val synthesizedSecond = CompletableDeferred<Unit>()
        val playbackCalls = AtomicInteger()
        val played = CopyOnWriteArrayList<Float>()
        val model = VoiceAuditionModel(QWEN_LAMI_GPU_VOICE_MODEL_ID, "Qwen", "", null, open = {
            object : LamiResidentPcmSession {
                override suspend fun synthesize(text: String): FloatArray = when (text) {
                    "こんにちは。" -> floatArrayOf(0.25f)
                    "続きです。" -> floatArrayOf(0.5f).also { synthesizedSecond.complete(Unit) }
                    else -> error("Unexpected synthesis input: $text")
                }

                override suspend fun close() = Unit
            }
        })
        val engine = LamiChatModelVoiceEngine(
            InstrumentationRegistry.getInstrumentation().targetContext,
            model.id,
            fallback = { error("The test must play through the local model") },
            resolveModel = { model },
            keepResident = true,
            playPcm = { chunks, started ->
                playbackCalls.incrementAndGet()
                played += chunks.receive().single()
                started.complete(SystemClock.elapsedRealtime())
                playingFirst.complete(Unit)
                releasePlayback.await()
                for (chunk in chunks) played += chunk.single()
            },
        )
        val phrases = Channel<String>(capacity = 2)
        try {
            withContext(Dispatchers.Main.immediate) {
                withTimeout(5_000) {
                    phrases.send("こんにちは。")
                    engine.speakStream(phrases)
                    playingFirst.await()
                    phrases.send("続きです。")
                    synthesizedSecond.await()
                    assertTrue(engine.isSpeaking.value)
                    assertFalse(releasePlayback.isCompleted)
                    assertEquals(listOf(0.25f), played.toList())
                    phrases.close()
                    releasePlayback.complete(Unit)
                    engine.isSpeaking.first { !it }
                }
            }
            assertEquals(1, playbackCalls.get())
            assertEquals(listOf(0.25f, 0.5f), played.toList())
        } finally {
            phrases.cancel()
            withTimeout(5_000) { engine.shutdownAndAwait() }
        }
    }

    @Test
    fun stoppingAnActiveStreamCancelsItsTailAndLetsTheNextReplyPlay() = runBlocking {
        val nextPhraseStarted = CompletableDeferred<Unit>()
        val nextPhraseCancelled = CompletableDeferred<Unit>()
        val playingFirst = CompletableDeferred<Unit>()
        val firstPlaybackStopped = CompletableDeferred<Unit>()
        val playbackCalls = AtomicInteger()
        val synthesized = CopyOnWriteArrayList<String>()
        val played = CopyOnWriteArrayList<Float>()
        val model = VoiceAuditionModel(QWEN_LAMI_GPU_VOICE_MODEL_ID, "Qwen", "", null, open = {
            object : LamiResidentPcmSession {
                override val canReuseAfterCancellation = true

                override suspend fun synthesize(text: String): FloatArray {
                    synthesized += text
                    return when (text) {
                        "こんにちは。" -> floatArrayOf(0.25f)
                        "次を合成中です。" -> {
                            nextPhraseStarted.complete(Unit)
                            try {
                                awaitCancellation()
                            } finally {
                                nextPhraseCancelled.complete(Unit)
                            }
                        }
                        "新しい返答です。" -> floatArrayOf(0.75f)
                        else -> error("Unexpected synthesis input: $text")
                    }
                }

                override suspend fun close() = Unit
            }
        })
        val engine = LamiChatModelVoiceEngine(
            InstrumentationRegistry.getInstrumentation().targetContext,
            model.id,
            fallback = { error("The test must play through the local model") },
            resolveModel = { model },
            keepResident = true,
            playPcm = { chunks, started ->
                val firstPlayback = playbackCalls.incrementAndGet() == 1
                try {
                    for (chunk in chunks) {
                        started.complete(SystemClock.elapsedRealtime())
                        played += chunk.single()
                        if (firstPlayback) playingFirst.complete(Unit)
                    }
                } finally {
                    if (firstPlayback) firstPlaybackStopped.complete(Unit)
                }
            },
        )
        val stopped = Channel<String>(capacity = 2)
        val replacement = Channel<String>(capacity = 1)
        try {
            withContext(Dispatchers.Main.immediate) {
                withTimeout(5_000) {
                    stopped.send("こんにちは。")
                    engine.speakStream(stopped)
                    playingFirst.await()
                    stopped.send("次を合成中です。")
                    nextPhraseStarted.await()
                    stopped.send("中止された返答です。")
                    engine.stop()
                    nextPhraseCancelled.await()
                    firstPlaybackStopped.await()
                    engine.isSpeaking.first { !it }

                    replacement.send("新しい返答です。")
                    replacement.close()
                    engine.speakStream(replacement)
                    engine.isSpeaking.first { !it }
                }
            }
            assertEquals(2, playbackCalls.get())
            assertEquals(listOf("こんにちは。", "次を合成中です。", "新しい返答です。"), synthesized.toList())
            assertEquals(listOf(0.25f, 0.75f), played.toList())
        } finally {
            stopped.cancel()
            replacement.cancel()
            withTimeout(5_000) { engine.shutdownAndAwait() }
        }
    }

    @Test
    fun failureBeforeSoundFallsBackToConsumedAndPendingPhrasesInOrder() = runBlocking {
        val firstPcmReceived = CompletableDeferred<Unit>()
        val allowLocalFailure = CompletableDeferred<Unit>()
        val fallbackPhrases = mutableListOf<String>()
        val fallback = object : LamiVoiceEngine {
            override val isSpeaking = MutableStateFlow(false)
            override fun setOnPlaybackStateChanged(listener: (Boolean) -> Unit) = Unit
            override fun speak(text: String) { fallbackPhrases += text }
            override fun speakQueued(text: String) = speak(text)
            override fun stop() = Unit
            override fun shutdown() = Unit
        }
        val model = VoiceAuditionModel(QWEN_LAMI_GPU_VOICE_MODEL_ID, "Qwen", "", null, open = {
            object : LamiResidentPcmSession {
                override suspend fun synthesize(text: String): FloatArray {
                    if (text == "こんにちは。") return floatArrayOf(0.25f)
                    check(text == "続きです。")
                    allowLocalFailure.await()
                    error("Local synthesis failed before playback started")
                }

                override suspend fun close() = Unit
            }
        })
        val engine = LamiChatModelVoiceEngine(
            InstrumentationRegistry.getInstrumentation().targetContext,
            model.id,
            fallback = { fallback },
            resolveModel = { model },
            keepResident = true,
            playPcm = { chunks, _ ->
                assertEquals(0.25f, chunks.receive().single(), 0f)
                firstPcmReceived.complete(Unit)
                assertTrue(chunks.receiveCatching().isClosed)
            },
        )
        val phrases = Channel<String>(capacity = 2)
        try {
            withContext(Dispatchers.Main.immediate) {
                withTimeout(5_000) {
                    phrases.send("こんにちは。")
                    engine.speakStream(phrases)
                    firstPcmReceived.await()
                    phrases.send("続きです。")
                    phrases.send("これで終わりです。")
                    phrases.close()
                    allowLocalFailure.complete(Unit)
                    engine.isSpeaking.first { !it }
                    assertEquals(listOf("こんにちは。", "続きです。", "これで終わりです。"), fallbackPhrases)
                }
            }
        } finally {
            phrases.cancel()
            withTimeout(5_000) { engine.shutdownAndAwait() }
        }
    }

    @Test
    fun selectedSupertonicPlaysLocalPcmForTwoLiveReplies() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveSupertonicModel") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val samples = AtomicLong()
        val firstPcmMs = AtomicLong()
        val context = instrumentation.targetContext
        withContext(Dispatchers.Main.immediate) {
            val controller = LiveConversationModelTts(
                context = context,
                modelId = "supertonic3-light5",
                allowDefaultOutput = true,
                preferredOutput = { null },
                playPcm = { chunks, started, _ ->
                    for (chunk in chunks) {
                        if (chunk.isNotEmpty()) {
                            val now = SystemClock.elapsedRealtime()
                            if (firstPcmMs.compareAndSet(0L, now)) started.complete(now)
                            samples.addAndGet(chunk.size.toLong())
                        }
                    }
                },
            )
            try {
                withTimeout(30_000) {
                    val firstRequestStarted = SystemClock.elapsedRealtime()
                    controller.prewarm()
                    for ((index, text) in listOf("こんにちは。", "ラミィがお手伝いします。").withIndex()) {
                        samples.set(0L)
                        firstPcmMs.set(0L)
                        val started = if (index == 0) firstRequestStarted else SystemClock.elapsedRealtime()
                        controller.speak(text)
                        controller.isSpeaking.first { !it }
                        assertTrue("Live reply ${index + 1} must deliver PCM from the selected Supertonic model",
                            samples.get() > 0 && firstPcmMs.get() >= started)
                        val report = JSONObject()
                            .put("model", "supertonic3-light5")
                            .put("round", index + 1)
                            .put("includes_prewarm", index == 0)
                            .put("first_pcm_ms", firstPcmMs.get() - started)
                            .put("samples", samples.get())
                        instrumentation.sendStatus(0, Bundle().apply { putString("live_supertonic_model", report.toString()) })
                    }
                }
            } finally {
                controller.shutdown()
            }
        }
    }

    @Test
    fun prewarmAndTwoRepliesShareOneSessionUntilShutdown() = runBlocking {
        val opens = AtomicInteger()
        val warms = AtomicInteger()
        val closes = AtomicInteger()
        val played = AtomicInteger()
        val model = VoiceAuditionModel(QWEN_LAMI_VOICE_MODEL_ID, "Qwen", "", null, open = {
            opens.incrementAndGet()
            object : LamiResidentPcmSession {
                override suspend fun prewarm() { warms.incrementAndGet() }
                override suspend fun synthesize(text: String) = floatArrayOf(0.25f)
                override suspend fun close() { closes.incrementAndGet() }
            }
        })
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val engine = LamiChatModelVoiceEngine(context, model.id,
            fallback = { error("The resident test must play through the local model") },
            resolveModel = { model }, keepResident = true,
            playPcm = { chunks, started ->
                for (chunk in chunks) assertEquals(0.25f, chunk.single(), 0f)
                played.incrementAndGet()
                started.complete(0L)
            })
        try {
            withContext(Dispatchers.Main.immediate) {
                engine.prewarm()
                engine.speak("こんにちは。")
                withTimeout(5_000) { engine.isSpeaking.first { !it } }
                engine.speak("続きです。")
                withTimeout(5_000) { engine.isSpeaking.first { !it } }
            }
            assertEquals(1, opens.get())
            assertEquals(1, warms.get())
            assertEquals(2, played.get())
            assertEquals(0, closes.get())
        } finally {
            withTimeout(5_000) { engine.shutdownAndAwait() }
        }
        assertEquals(1, closes.get())
    }

    @Test
    fun releasingIdleModelAllowsPrewarmAndPlaybackAgain() = runBlocking {
        val opens = AtomicInteger()
        val closes = AtomicInteger()
        val played = AtomicInteger()
        val warmed = List(2) { CompletableDeferred<Unit>() }
        val firstClosed = CompletableDeferred<Unit>()
        val model = VoiceAuditionModel(QWEN_LAMI_GPU_VOICE_MODEL_ID, "Qwen GPU", "", null, open = {
            val index = opens.getAndIncrement()
            object : LamiResidentPcmSession {
                override suspend fun prewarm() { warmed[index].complete(Unit) }
                override suspend fun synthesize(text: String) = floatArrayOf(0.25f)
                override suspend fun close() {
                    closes.incrementAndGet()
                    if (index == 0) firstClosed.complete(Unit)
                }
            }
        })
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val engine = LamiChatModelVoiceEngine(context, model.id,
            fallback = { error("The resident test must play through the local model") },
            resolveModel = { model }, keepResident = true,
            playPcm = { chunks, started ->
                for (chunk in chunks) assertEquals(0.25f, chunk.single(), 0f)
                played.incrementAndGet()
                started.complete(0L)
            })
        try {
            withContext(Dispatchers.Main.immediate) {
                withTimeout(5_000) {
                    engine.prewarm()
                    warmed[0].await()
                    engine.speakQueued("こんにちは。")
                    engine.isSpeaking.first { !it }

                    engine.releaseResidentModel()
                    firstClosed.await()
                    assertEquals(1, opens.get())
                    assertEquals(1, closes.get())

                    engine.prewarm()
                    warmed[1].await()
                    engine.speakQueued("おかえりなさい。")
                    engine.isSpeaking.first { !it }
                }
            }
            assertEquals(2, opens.get())
            assertEquals(2, played.get())
            assertEquals(1, closes.get())
        } finally {
            withTimeout(5_000) { engine.shutdownAndAwait() }
        }
        assertEquals(2, closes.get())
    }
}
