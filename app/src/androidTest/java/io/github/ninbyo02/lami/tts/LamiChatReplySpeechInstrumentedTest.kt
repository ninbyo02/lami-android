package io.github.ninbyo02.lami.tts

import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.ui.screens.home.assistantStreamingSpeechText
import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantStreamingProseForTts
import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantTextForTts
import io.github.ninbyo02.lami.ui.screens.home.splitQwenRealtimeStreamingText
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LamiChatReplySpeechInstrumentedTest {
    @Test
    fun bufferedReplyDrainsEachBoundedBatchOnAudioTrack() = runBlocking {
        val progress = LocalSpeechPlayback()
        val framesPerPhrase = LamiPcmContract.SAMPLE_RATE / 10
        val session = object : LamiResidentPcmSession {
            override suspend fun synthesize(text: String) = FloatArray(framesPerPhrase) { index ->
                if (index % 96 < 48) 0.06f else -0.06f
            }

            override suspend fun close() = Unit
        }
        val tracks = AtomicInteger()
        val drainedTracks = AtomicInteger()
        val phrases = listOf("一文目です。", "二文目です。", "三文目です。", "四文目です。", "五文目です。")

        withTimeout(15_000) {
            withContext(progress) {
                playBufferedChatReply(session, progress, CompletableDeferred(), {}, trimPauses = false,
                    maxBatchFrames = 2 * framesPerPhrase, playPcm = { chunks, started ->
                        playVoicePcm(chunks, started, output = null, onTrackReady = { track ->
                            check(track.setVolume(0f) == AudioTrack.SUCCESS)
                            tracks.incrementAndGet()
                        }, onTrackDrained = { drainedTracks.incrementAndGet() })
                    }) { render ->
                    for ((index, phrase) in phrases.withIndex()) render(progress.enqueue(phrase, index))
                }
            }
        }

        assertEquals(3, tracks.get())
        assertEquals(3, drainedTracks.get())
        assertTrue(progress.continuation().fragments.isEmpty())
    }

    @Test
    fun bufferedQwenSplitsAStandaloneLongReplyBeforeSynthesis() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val text = "ひらがな".repeat(25)
        val generated = CopyOnWriteArrayList<String>()
        val fallbackRequested = AtomicBoolean()
        val engine = LamiChatModelVoiceEngine(
            context, QWEN_LAMI_VOICE_MODEL_ID,
            fallback = {
                fallbackRequested.set(true)
                error("The test supplies a local voice")
            },
            resolveModel = {
                VoiceAuditionModel(QWEN_LAMI_VOICE_MODEL_ID, "Fixture", "Fixture", null, open = {
                    object : LamiResidentPcmSession {
                        override suspend fun synthesize(text: String): FloatArray {
                            generated += text
                            return floatArrayOf(0.1f)
                        }

                        override suspend fun close() = Unit
                    }
                })
            },
            playPcm = { chunks, started -> for (chunk in chunks) started.complete(SystemClock.elapsedRealtime()) },
        )

        try {
            withTimeout(15_000) {
                withContext(Dispatchers.Main.immediate) { engine.speak(text) }
                engine.isSpeaking.first { !it }
            }
            assertFalse(fallbackRequested.get())
            assertTrue(generated.size > 1)
            assertTrue(generated.all { it.codePointCount(0, it.length) <= QwenRealtimePhrasePolicy.MAX_CODE_POINTS })
            assertEquals(text, generated.joinToString(""))
        } finally {
            withContext(NonCancellable) { engine.shutdownAndAwait() }
        }
    }

    @Test
    fun androidReadAlongReportsPlaybackForEachQueuedSentence() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("readAlongAndroidTts") == "true")
        val engine = AndroidTtsController(instrumentation.targetContext, requireOfflineJapanese = true)
        val request = ChatReadAlongSpeech(listOf("一文目を読み上げます。", "続けて二文目を読み上げます。"))
        try {
            withTimeout(30_000) {
                val presented = mutableListOf<Int>()
                engine.speakReadAlong(request)
                request.state.first { stage ->
                    if (stage is ChatReadAlongPlayback.Reading) presented += stage.sentence
                    stage == ChatReadAlongPlayback.Ended
                }
                assertEquals(listOf(0, 1), presented.distinct())
            }
        } finally {
            withContext(Dispatchers.Main.immediate) { engine.shutdown() }
        }
    }

    @Test
    fun readAlongWaitsForPresentedAudioAndAdvancesBySentence() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val playerReady = CompletableDeferred<Unit>()
        val permitPlayback = CompletableDeferred<Unit>()
        val engine = LamiChatModelVoiceEngine(
            context, LamiSupertonicNpuBundle.CPU_MODEL_ID,
            fallback = { error("The test supplies a local voice") },
            resolveModel = {
                VoiceAuditionModel("fixture", "Fixture", "Fixture", null, open = {
                    object : LamiResidentPcmSession {
                        override suspend fun synthesize(text: String) =
                            FloatArray(LamiPcmContract.SAMPLE_RATE / 2) { index ->
                                if (index % 96 < 48) 0.06f else -0.06f
                            }

                        override suspend fun close() = Unit
                    }
                })
            },
            playPcm = { chunks, started ->
                playerReady.complete(Unit)
                permitPlayback.await()
                playVoicePcm(chunks, started)
            },
        )
        val request = ChatReadAlongSpeech(listOf("一文目です。", "二文目です。"))
        try {
            withTimeout(15_000) {
                engine.speakReadAlong(request)
                playerReady.await()
                assertEquals(ChatReadAlongPlayback.Waiting, request.state.value)
                permitPlayback.complete(Unit)
                request.state.first { it == ChatReadAlongPlayback.Reading(0) }
                request.state.first { it == ChatReadAlongPlayback.Reading(1) }
                assertEquals(ChatReadAlongPlayback.Ended, request.state.first { it == ChatReadAlongPlayback.Ended })
            }
        } finally {
            withContext(NonCancellable) { engine.shutdownAndAwait() }
        }
    }

    @Test
    fun transportFragmentsAreJoinedIntoACompleteJapaneseWordBeforeSynthesis() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefix = "私たちの生活に役立つ最新の技術をわかりやすく説明するために"
        val prefixRendered = CompletableDeferred<Unit>()
        val phrases = Channel<String>(Channel.UNLIMITED)
        val generated = CopyOnWriteArrayList<String>()
        val engine = LamiChatModelVoiceEngine(
            context, LamiSupertonicNpuBundle.CPU_MODEL_ID,
            fallback = { error("The local test session is available") },
            resolveModel = {
                VoiceAuditionModel("fixture", "Fixture", "Fixture", null, open = {
                    object : LamiResidentPcmSession {
                        override suspend fun synthesize(text: String): FloatArray {
                            generated += text
                            prefixRendered.complete(Unit)
                            return floatArrayOf(0.1f)
                        }
                        override suspend fun close() = Unit
                    }
                })
            },
            idleRetentionMillis = 15_000,
            playPcm = { chunks, started -> for (chunk in chunks) started.complete(SystemClock.elapsedRealtime()) },
        )
        try {
            withTimeout(15_000) {
                phrases.send(prefix + "人工知")
                engine.speakReplyStream(phrases)
                prefixRendered.await()
                assertEquals(listOf(prefix), generated.toList())
                phrases.send("能を例にします。")
                phrases.close()
                engine.isSpeaking.first { !it }
                assertEquals(listOf(prefix, "人工知能を例にします。"), generated.toList())
            }
        } finally {
            phrases.cancel()
            withContext(NonCancellable) { engine.shutdownAndAwait() }
        }
    }

    @Test
    fun aReplyYieldsPrewarmingWithoutDiscardingThePreparedSession() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for (resident in listOf(false, true)) {
            val warming = CompletableDeferred<Unit>()
            val priority = CompletableDeferred<Unit>()
            val generated = CompletableDeferred<Unit>()
            val resumed = CompletableDeferred<Unit>()
            val fullyPrepared = AtomicBoolean()
            val warmCalls = AtomicInteger()
            val sessions = AtomicInteger()
            val closes = AtomicInteger()
            val engine = LamiChatModelVoiceEngine(
                context, LamiSupertonicNpuBundle.CPU_MODEL_ID,
                fallback = { error("A ready local session must not fall back") },
                resolveModel = {
                    VoiceAuditionModel("fixture", "Fixture", "Fixture", null, open = {
                        sessions.incrementAndGet()
                        object : LamiResidentPcmSession {
                            override val hasPendingPrewarm: Boolean get() = !fullyPrepared.get()
                            override suspend fun prewarm() {
                                if (warmCalls.incrementAndGet() == 1) { warming.complete(Unit); priority.await() }
                                else { fullyPrepared.set(true); resumed.complete(Unit) }
                            }
                            override fun requestSpeechPriority() { priority.complete(Unit) }
                            override suspend fun synthesize(text: String): FloatArray {
                                generated.complete(Unit)
                                return floatArrayOf(0.1f)
                            }
                            override suspend fun close() { closes.incrementAndGet() }
                        }
                    })
                },
                keepResident = resident,
                idleRetentionMillis = 15_000,
                playPcm = { chunks, started -> for (chunk in chunks) started.complete(SystemClock.elapsedRealtime()) },
            )
            try {
                withTimeout(10_000) {
                    engine.prewarm()
                    warming.await()
                    if (resident) engine.speakLive(FIRST, LiveConversationTtsTrace()) else engine.speak(FIRST)
                    generated.await()
                    engine.isSpeaking.first { !it }
                    resumed.await()
                    assertTrue(priority.isCompleted)
                    assertEquals("A reply must reuse the session opened during warmup", 1, sessions.get())
                    assertEquals("Yielding warmup must not release the model", 0, closes.get())
                    assertEquals("The remaining warmup resumes once after playback", 2, warmCalls.get())
                }
            } finally {
                withContext(NonCancellable) { engine.shutdownAndAwait() }
            }
            assertEquals(1, closes.get())
        }
    }

    @Test
    fun reusesPreparedSessionAndReleasesItAfterPlaybackAndIdleTimeout() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prepared = Channel<Int>(Channel.UNLIMITED)
        val released = Channel<Int>(Channel.UNLIMITED)
        val generated = Channel<Int>(Channel.UNLIMITED)
        val finishPlayback = CompletableDeferred<Unit>()
        val sessions = AtomicInteger()
        val engine = LamiChatModelVoiceEngine(
            context = context,
            modelId = LamiSupertonicNpuBundle.CPU_MODEL_ID,
            fallback = { error("The local test session is always available") },
            resolveModel = {
                VoiceAuditionModel("fixture", "Fixture", "Fixture", null, open = {
                    val id = sessions.incrementAndGet()
                    object : LamiResidentPcmSession {
                        override suspend fun prewarm() { prepared.send(id) }
                        override suspend fun synthesize(text: String): FloatArray {
                            generated.send(id)
                            return floatArrayOf(0.1f)
                        }
                        override suspend fun close() { released.send(id) }
                    }
                })
            },
            idleRetentionMillis = 1_000,
            playPcm = { chunks, started ->
                for (chunk in chunks) started.complete(SystemClock.elapsedRealtime())
                finishPlayback.await()
            },
        )
        try {
            withTimeout(15_000) {
                engine.prewarm()
                assertEquals(1, prepared.receive())
                assertFalse("Preparation must not appear as playback", engine.isSpeaking.value)

                withContext(Dispatchers.Main) {
                    engine.stopForNewReply()
                    engine.speak(FIRST)
                }
                assertEquals("Ordinary reply cleanup must preserve the prepared session", 1, generated.receive())
                withContext(Dispatchers.Main) { engine.releaseWhenIdle() }
                assertTrue("Releasing for the background lets active playback finish", engine.isSpeaking.value)
                assertFalse(released.tryReceive().isSuccess)
                finishPlayback.complete(Unit)
                assertEquals(1, released.receive())
                engine.isSpeaking.first { !it }

                engine.prewarm()
                assertEquals(2, prepared.receive())
                assertFalse(engine.isSpeaking.value)
                assertEquals("An unused prepared session must expire", 2, released.receive())
            }
        } finally {
            withContext(NonCancellable) { engine.shutdownAndAwait() }
        }
    }

    @Test
    fun assistantMicrophoneKeepsIdleLight5GpuButWaitsForActivePlaybackCleanup() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val modelId = LamiSupertonicGpuBundle.MODEL_ID
        val prepared = Channel<Int>(Channel.UNLIMITED)
        val generated = Channel<Int>(Channel.UNLIMITED)
        val sessions = AtomicInteger()
        val closes = AtomicInteger()
        val holdPlayback = AtomicBoolean()
        val playbackHeld = CompletableDeferred<Unit>()
        val cleanupStarted = CompletableDeferred<Unit>()
        val allowCleanup = CompletableDeferred<Unit>()
        val voice = LamiSelectedVoiceEngine(MutableStateFlow(modelId), create = {
            LamiChatModelVoiceEngine(
                context, modelId,
                fallback = { error("The local test voice is available") },
                resolveModel = {
                    VoiceAuditionModel(modelId, "Fixture", "Fixture", null, open = {
                        val id = sessions.incrementAndGet()
                        object : LamiResidentPcmSession, LamiGpuExperimentSession {
                            override val gpuPreparationState = 1
                            override suspend fun refreshGpuPreparation() = Unit
                            override suspend fun releaseGpuMemory() = Unit
                            override suspend fun prewarm() { prepared.send(id) }
                            override suspend fun synthesize(text: String): FloatArray {
                                generated.send(id)
                                return floatArrayOf(0.1f)
                            }
                            override suspend fun close() { closes.incrementAndGet() }
                        }
                    })
                },
                idleRetentionMillis = chatVoiceIdleRetentionMillis(modelId),
                captureFactory = { _, _ -> null },
                playPcm = { chunks, started ->
                    for (chunk in chunks) started.complete(SystemClock.elapsedRealtime())
                    if (holdPlayback.get()) {
                        playbackHeld.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            cleanupStarted.complete(Unit)
                            withContext(NonCancellable) { allowCleanup.await() }
                        }
                    }
                },
            )
        })
        try {
            withTimeout(15_000) {
                voice.prepareForReply()
                assertEquals(1, prepared.receive())
                repeat(3) {
                    // The assistant first clears previous speech, then waits before opening the mic.
                    voice.stopForNewReply()
                    voice.stopForVoiceInput()
                    assertEquals(0, closes.get())
                    assertFalse(voice.isSpeaking.value)

                    voice.speakQueued(FIRST)
                    assertEquals("The next answer uses the same GPU session", 1, generated.receive())
                    voice.isSpeaking.first { !it }
                }
                assertEquals(1, sessions.get())

                holdPlayback.set(true)
                voice.speakQueued(FIRST)
                assertEquals(1, generated.receive())
                playbackHeld.await()
                val microphone = async {
                    voice.stopForNewReply()
                    voice.stopForVoiceInput()
                }
                cleanupStarted.await()
                assertFalse("The microphone must wait for active audio cleanup", microphone.isCompleted)
                assertEquals(0, closes.get())
                allowCleanup.complete(Unit)
                microphone.await()
                assertEquals(1, closes.get())
                assertFalse(voice.isSpeaking.value)
            }
        } finally {
            allowCleanup.complete(Unit)
            withContext(NonCancellable) { voice.shutdownAndAwait() }
        }
    }

    @Test
    fun realSupertonicStartsBeforeReplyFinishesAndPlaysContinuationOnOneTrack() = runBlocking {
        compareRealChatReply(LamiSupertonicNpuBundle.CPU_MODEL_ID, "chatSupertonicStream", "chat_supertonic_stream", 120_000)
    }

    @Test
    fun realLight5PlaysTheSameAudioForOrderedListAndPlainText() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Pass -e chatSupertonicOrderedList true with Light5 installed",
            InstrumentationRegistry.getArguments().getString("chatSupertonicOrderedList") == "true")
        val context = instrumentation.targetContext
        val modelId = LamiSupertonicNpuBundle.CPU_MODEL_ID
        val foreground = QwenBenchmarkForeground.launch(context)
        val completed = Channel<Pair<List<FloatArray>, Int>>(capacity = 1)
        val engine = LamiVoiceEngineFactory.createForChat(context, MutableStateFlow(modelId), playPcm = { chunks, started ->
            coroutineScope {
                val pcm = mutableListOf<FloatArray>()
                val observed = Channel<FloatArray>(Channel.RENDEZVOUS)
                val forward = launch {
                    try {
                        for (samples in chunks) {
                            pcm += samples.copyOf()
                            observed.send(samples)
                        }
                    } finally {
                        observed.close()
                    }
                }
                var tracks = 0
                var underruns = -1
                try {
                    playVoicePcm(observed, started, output = null, prepareTrackBeforePcm = true,
                        onTrackReady = { track ->
                            check(track.sampleRate == LamiPcmContract.SAMPLE_RATE)
                            check(track.setVolume(0f) == AudioTrack.SUCCESS)
                            tracks++
                        },
                        onTrackDrained = { track -> underruns = track.underrunCount })
                    check(tracks == 1 && underruns >= 0) { "Expected one AudioTrack to drain" }
                    completed.send(pcm to underruns)
                } finally {
                    forward.cancel()
                    observed.cancel()
                }
            }
        })
        try {
            val lines = listOf("手順を説明します。", "5分待ちます。", "3.14を確認します。")
            val plain = "${lines[0]}\n\n${lines[1]}\n${lines[2]}"
            val ordered = "${lines[0]}\n\n1. ${lines[1]}\n2. ${lines[2]}"
            suspend fun render(text: String, streaming: Boolean): Pair<List<FloatArray>, Int> = withTimeout(60_000) {
                if (streaming) {
                    var consumed = 0
                    var prefix: String? = null
                    fun feed(partial: String, final: Boolean) {
                        val speechText = assistantStreamingSpeechText(partial, final)
                        val ready = checkNotNull(splitQwenRealtimeStreamingText(speechText, final, consumed, prefix, shortPhrases = true))
                        consumed = ready.consumedLength
                        prefix = speechText.trimStart().take(consumed)
                        for (chunk in ready.texts) {
                            val speech = sanitizeAssistantStreamingProseForTts(chunk, preserveLayout = true)
                            if (speech.isNotEmpty()) engine.appendReplySpeech(messageId = 1, text = speech)
                        }
                    }
                    for (length in 1..text.length) feed(text.take(length), final = false)
                    feed(text, final = true)
                    engine.finishReplySpeech()
                } else {
                    engine.speak(sanitizeAssistantTextForTts(text, preserveLayout = true))
                }
                completed.receive().also { engine.isSpeaking.first { speaking -> !speaking } }
            }
            for (streaming in listOf(false, true)) {
                val (reference, _) = render(plain, streaming)
                val (actual, underruns) = render(ordered, streaming)
                val pcm = mergeTtsSweepPcm(actual)
                assertTrue("Light5 must render audible speech", pcm.any { abs(it) >= 0.01f })
                assertTrue("Ordered list must sound the same as its item text in streaming=$streaming",
                    mergeTtsSweepPcm(reference).contentEquals(pcm))
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("light5_ordered_list", JSONObject().put("streaming", streaming)
                        .put("samples", pcm.size).put("pcm16_sha256", pcm16Sha256(actual))
                        .put("tracks", 1).put("raw_underruns", underruns).toString())
                })
            }
        } finally {
            completed.cancel()
            withContext(NonCancellable) {
                engine.shutdownAndAwait()
                foreground.close()
            }
        }
    }

    @Test
    fun realQwenCpuBuffersTheReplyAndDrainsOneTrackWithoutUnderruns() = runBlocking {
        compareRealChatReply(QWEN_LAMI_VOICE_MODEL_ID, "chatQwenCpuStream", "chat_qwen_cpu_stream", 240_000,
            waitForCompleteReply = true)
    }

    @Test
    fun realQwenGpuStartsBeforeReplyFinishesAndPlaysContinuationOnOneTrack() = runBlocking {
        assumeTrue("Requires an SM8750 arm64 device",
            Build.SOC_MODEL.equals("SM8750", ignoreCase = true) && "arm64-v8a" in Build.SUPPORTED_ABIS)
        compareRealChatReply(QWEN_LAMI_GPU_VOICE_MODEL_ID, "chatQwenGpuStream", "chat_qwen_gpu_stream", 240_000)
    }

    private suspend fun compareRealChatReply(modelId: String, enableArgument: String, reportKey: String, timeoutMs: Long,
        waitForCompleteReply: Boolean = false) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Pass -e $enableArgument true with $modelId installed",
            InstrumentationRegistry.getArguments().getString(enableArgument) == "true")
        val context = instrumentation.targetContext
        val model = withContext(Dispatchers.IO) { checkNotNull(resolveVoiceAuditionModel(context, modelId)) }
        check(model.id == modelId && model.unavailableReason == null) { model.unavailableReason ?: "$modelId is unavailable" }

        val captured = CopyOnWriteArrayList<FloatArray>()
        val tracks = AtomicInteger()
        val firstPcmAt = CompletableDeferred<Long>()
        val playback = CompletableDeferred<CompletableDeferred<Long>>()
        val drained = CompletableDeferred<Int>()
        val engine = LamiVoiceEngineFactory.createForChat(context, MutableStateFlow(modelId), playPcm = { chunks, started -> coroutineScope {
            playback.complete(started)
            // Playback receives later blocks through select/onReceiveCatching when tracking
            // presentation. A forwarding channel observes those blocks as well as the first.
            val observed = Channel<FloatArray>(Channel.RENDEZVOUS)
            val tee = launch {
                try {
                    for (samples in chunks) {
                        captured.add(samples.copyOf())
                        firstPcmAt.complete(SystemClock.elapsedRealtime())
                        observed.send(samples)
                    }
                } finally {
                    observed.close()
                }
            }
            try {
                playVoicePcm(observed, started, output = null, prepareTrackBeforePcm = true,
                    onTrackReady = { track ->
                        check(track.sampleRate == LamiPcmContract.SAMPLE_RATE)
                        check(track.setVolume(0f) == AudioTrack.SUCCESS)
                        tracks.incrementAndGet()
                    },
                    onTrackDrained = { track -> drained.complete(track.underrunCount) })
            } finally {
                tee.cancel()
                observed.cancel()
            }
        } })
        val foreground = if (InstrumentationRegistry.getArguments().getString("chatStreamForeground") == "true") {
            QwenBenchmarkForeground.launch(context)
        } else null
        try {
            withTimeout(timeoutMs) {
                val preparationRequestedAt = SystemClock.elapsedRealtime()
                engine.prepareForReply()
                val speechRequestedAt = SystemClock.elapsedRealtime()
                engine.appendReplySpeech(messageId = 1, text = FIRST)
                if (!waitForCompleteReply) {
                    playback.await().await()
                    assertTrue("The reply must still be playing before its continuation arrives", engine.isSpeaking.value)
                    assertFalse("The track drained while the reply was still open", drained.isCompleted)
                }

                engine.appendReplySpeech(messageId = 1, text = CONTINUATION)
                val finishedAt = SystemClock.elapsedRealtime()
                engine.finishReplySpeech()
                val playedAt = playback.await().await()
                val pcmAt = firstPcmAt.await()
                assertTrue("The selected voice must generate PCM before playback", pcmAt in speechRequestedAt..playedAt)
                val underruns = drained.await()
                if (waitForCompleteReply) {
                    assertTrue("The entire reply must be available before playback", finishedAt <= pcmAt)
                    assertEquals("AudioTrack must play the complete reply without starving", 0, underruns)
                }
                engine.isSpeaking.first { !it }
                assertEquals("Both portions must use one AudioTrack", 1, tracks.get())
                val playedPcm = captured.toList()
                assertTrue("The Japanese reply must deliver non-silent PCM", playedPcm.any { chunk -> chunk.any { it != 0f } })

                // Qwen's model files are large. Release the chat session before opening the standalone reference.
                engine.releasePreparedModel()
                withTimeout(20_000) { engine.shutdownAndAwait() }
                val referencePcm = mutableListOf<FloatArray>()
                val session = model.open()
                try {
                    for (text in listOf(FIRST, CONTINUATION)) {
                        val spoken = TtsSummaryBuilder.build(text, SpeechTextBuilder.build(text)).trim()
                        for (phrase in model.splitText(spoken)) {
                            val parts = mutableListOf<FloatArray>()
                            session.stream(phrase) { parts += it.copyOf() }
                            if (modelId == LamiSupertonicNpuBundle.CPU_MODEL_ID || modelId == LamiSupertonicNpuBundle.MODEL_ID) {
                                referencePcm += ChatReplyPacing.prepare(phrase, parts).blocks().toList()
                            } else referencePcm += parts
                        }
                    }
                } finally {
                    withContext(NonCancellable) { session.close() }
                }
                val samples = playedPcm.sumOf { it.size }
                val hash = pcm16Sha256(playedPcm)
                val referenceSamples = referencePcm.sumOf { it.size }
                val referenceHash = pcm16Sha256(referencePcm)

                val report = JSONObject().put("model", modelId).put("sample_rate", LamiPcmContract.SAMPLE_RATE)
                    .put("foreground", foreground != null)
                    .put("prepare_request_to_play_ms", playedAt - preparationRequestedAt)
                    .put("first_pcm_ms", pcmAt - speechRequestedAt).put("first_playback_ms", playedAt - speechRequestedAt)
                    .put("playback_before_reply_finished_ms", finishedAt - playedAt)
                    .put("tracks", tracks.get()).put("underruns", underruns).put("samples", samples)
                    .put("pcm16_sha256", hash).put("reference_samples", referenceSamples).put("reference_pcm16_sha256", referenceHash)
                instrumentation.sendStatus(0, Bundle().apply { putString(reportKey, report.toString()) })
                if (modelId.usesShortChatPhrases()) {
                    assertTtsReplyWithShortenedTail(mergeTtsSweepPcm(referencePcm), mergeTtsSweepPcm(playedPcm))
                } else {
                    assertEquals("The reply must play both portions in order and in full", referenceSamples, samples)
                    assertEquals("PCM must match standalone synthesis of the same ordered phrases", referenceHash, hash)
                }
            }
        } finally {
            withContext(NonCancellable) {
                engine.stop()
                engine.releasePreparedModel()
                withTimeout(20_000) { engine.shutdownAndAwait() }
                foreground?.close()
            }
        }
    }

    private fun pcm16Sha256(chunks: List<FloatArray>): String {
        val bytes = ByteBuffer.allocate(chunks.sumOf { it.size } * Short.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (chunk in chunks) for (sample in chunk) bytes.putShort((sample * Short.MAX_VALUE).toInt().toShort())
        return MessageDigest.getInstance("SHA-256").digest(bytes.array()).toHexString()
    }

    private companion object {
        const val FIRST = "こんにちは。"
        const val CONTINUATION = "ラミィがお手伝いします。"
    }
}

/** Compare standalone synthesis with the PCM sent to playback, including every internal pause. */
internal fun assertTtsReplyWithShortenedTail(reference: FloatArray, actual: FloatArray) {
    val lastSignal = reference.indexOfLast { abs(it) >= 0.0005f }
    check(lastSignal >= 0) { "Test reply must contain speech" }
    val expectedFrames = minOf(reference.size, lastSignal + 1 + LamiPcmContract.SAMPLE_RATE / 10)
    assertEquals("Keep at most 100 ms of quiet PCM at the end", expectedFrames, actual.size)
    assertTrue("All retained PCM must match standalone synthesis", actual.contentEquals(reference.copyOf(expectedFrames)))
}
