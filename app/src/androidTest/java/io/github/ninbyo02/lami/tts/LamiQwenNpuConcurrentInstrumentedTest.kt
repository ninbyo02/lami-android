package io.github.ninbyo02.lami.tts

import android.content.Context
import android.content.ContextWrapper
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.ui.screens.home.NpuKotlinConversationProductRoute
import io.github.ninbyo02.lami.ui.screens.home.NpuRealtimeSpeechEmission
import io.github.ninbyo02.lami.ui.screens.home.NpuRealtimeSpeechIdentity
import io.github.ninbyo02.lami.ui.screens.home.NpuRealtimeSpeechOwner
import io.github.ninbyo02.lami.ui.screens.home.NpuStandardRouteS5TtsBridge
import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantTextForTts
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ChannelIterator
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Real NPU generation with the production speech owner/controller/player; no paced replay. */
class LamiQwenNpuConcurrentInstrumentedTest {
    @Test
    @Suppress("DEPRECATION")
    fun runsActualNpuWithRealtimeSpeech(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e qwenNpuConcurrent true", args.getString("qwenNpuConcurrent") == "true")
        assumeTrue("Requires SM8750 arm64", Build.SOC_MODEL.equals("SM8750", true) &&
            "arm64-v8a" in Build.SUPPORTED_ABIS)
        val context = instrumentation.targetContext
        val rounds = args.getString("qwenNpuRounds")?.toInt() ?: 1
        val voiceId = args.getString("qwenNpuVoice") ?: QWEN_LAMI_REALTIME_VOICE_MODEL_ID
        require(voiceId in setOf(QWEN_LAMI_REALTIME_VOICE_MODEL_ID,
            LamiSupertonicNpuBundle.CPU_MODEL_ID, LamiSupertonicNpuBundle.MODEL_ID))
        val bufferedReply = voiceId == QWEN_LAMI_REALTIME_VOICE_MODEL_ID
        val maxTokens = args.getString("qwenNpuMaxTokens")?.toInt() ?: 256
        require(rounds in 1..3 && maxTokens in 32..1024)
        val foregroundRequested = QwenBenchmarkForeground.requested(args, "qwenNpuForeground")
        val runtimeOptions = QwenBenchmarkRuntimeOptions.from(args, "qwenNpu", allowSamplerOverride = false)
        val talkerSelector = args.getString("qwenNpuTalker") ?: LamiQwenRealtimeAssets.DEFAULT_TALKER_VARIANT
        require(talkerSelector == "full" || talkerSelector == "delta")
        val previousTalker = System.getProperty(LamiQwenRealtimeAssets.TALKER_PROPERTY)
        val audible = args.getString("qwenNpuAudible") == "true"
        val strictGaps = args.getString("qwenNpuRequireContinuous") == "true"
        val strictOverlap = args.getString("qwenNpuRequirePlaybackOverlap") == "true"
        val prompt = args.getString("qwenNpuPrompt") ?: DEFAULT_PROMPT
        require(prompt.isNotBlank() && prompt.length <= 2048)
        val requestedModel = File(args.getString("qwenNpuModel") ?: context.filesDir.resolve(DEFAULT_MODEL).path)
        require(requestedModel.isAbsolute) { "An absolute NPU model path is required" }
        val modelFile = requestedModel.canonicalFile
        require(modelFile.isFile) { "NPU model file unavailable: requested=$requestedModel canonical=$modelFile" }
        val output = checkNotNull(context.getSystemService(AudioManager::class.java)
            .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER })
        val directory = context.filesDir.resolve("diagnostics/qwen-realtime/npu-run-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        val llmFiles = directory.resolve("llm-files").apply { check(mkdirs()) }
        val llmContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = llmFiles
        }
        val rows = JSONArray()
        val report = JSONObject()
            .put("scope", "Real production NPU route + shared speech owner + selected local voice engine + AudioTrack; not a ChatScreen UI test")
            .put("foreground_requested", foregroundRequested)
            .put("foreground_scope", if (foregroundRequested) QwenBenchmarkForeground.SCOPE
                else "No Activity launched by this test")
            .put("voice_id", voiceId).put("buffer_complete_reply", bufferedReply)
            .put("prepare_phrase_audio", !bufferedReply)
            .put("talker_requested_selector", talkerSelector)
            .put("llm_model", modelFile.path).put("llm_model_bytes", modelFile.length())
            .put("llm_model_last_modified", modelFile.lastModified())
            .put("device", Build.MODEL).put("soc", Build.SOC_MODEL)
            .put("prompt", prompt).put("rounds", rounds).put("requested_max_output_tokens", maxTokens)
            .put("native_llm_stop_reason_exposed", false)
            .put("llm_completion_note", "The production API exposes successful stream completion and its output-quality gate, not model EOS/length stop reason or exact output-token count.")
            .put("audible", audible).put("artificial_token_pacing", false)
            .put("ordinary_preferences_modified", false).put("chat_database_modified", false)
            .put("chat_screen_phase_eligibility_evaluated", false)
            .put("selection_source", "Explicit opt-in test configuration; no production phase/voice/LLM preferences are changed")
            .put("observation_note", "PCM is copied for diagnostics without an extra transport queue. Source RTF includes production queue backpressure and input waiting.")
            .put("runs", rows)
        runtimeOptions.recordRequested(report)
        val wake = context.getSystemService(PowerManager::class.java)
            .newWakeLock(
                if (foregroundRequested) PowerManager.PARTIAL_WAKE_LOCK else PowerManager.SCREEN_DIM_WAKE_LOCK,
                "LAMI:QwenNpuConcurrent")
        wake.acquire(20 * 60_000L)
        val current = AtomicReference<Attempt?>(null)
        val session = AtomicReference<ObservedSession?>(null)
        val ready = CompletableDeferred<Boolean>()
        val fallback = AtomicBoolean(false)
        var selected: LamiSelectedVoiceEngine? = null
        var foreground: QwenBenchmarkForeground? = null
        var runtimeProperties: AutoCloseable? = null
        try {
            runtimeProperties = runtimeOptions.install()
            System.setProperty(LamiQwenRealtimeAssets.TALKER_PROPERTY, talkerSelector)
            if (foregroundRequested) {
                foreground = QwenBenchmarkForeground.launch(context)
                report.put("foreground_activity_start", foreground.requireVisible())
            }
            report.put("scheduler_before_prewarm", QwenBenchmarkForeground.schedulerSnapshot())
            withTimeout(18 * 60_000L) {
                val model = withContext(Dispatchers.IO) {
                    (if (bufferedReply) qwenAuditionModels(context, normalChatPlayback = true)
                    else supertonicAuditionModels(context, profileStages = true, normalChatPlayback = true)).single { it.id == voiceId }
                }
                assertNull(model.unavailableReason, model.unavailableReason)
                val observed = model.copy(open = {
                    ObservedSession(model.open(), current).also { session.set(it) }
                })
                val controller = LamiSelectedVoiceEngine(
                    MutableStateFlow(voiceId),
                    create = { requested ->
                        check(requested == voiceId)
                        LamiChatModelVoiceEngine(
                            context, requested,
                            fallback = {
                                fallback.set(true)
                                current.get()?.fail(IllegalStateException("Unexpected Android TTS fallback"))
                                SilentVoice
                            },
                            resolveModel = { observed }, keepResident = true, readAheadCompleteReply = true,
                            onLocalVoiceAvailable = { available ->
                                ready.complete(available)
                                if (!available) current.get()?.fail(IllegalStateException("Local Qwen became unavailable"))
                            },
                            playPcm = { chunks, started ->
                                val attempt = checkNotNull(current.get())
                                try {
                                    val presentation = currentCoroutineContext()[ChatReplyAudioPresentation]
                                    suspend fun play() {
                                        playVoicePcm(ObservedPcm(chunks, attempt::playbackPcm), started, output,
                                            onTrackReady = { track ->
                                                check(track.setVolume(if (audible) 1f else 0f) == AudioTrack.SUCCESS)
                                            },
                                            onTrackDrained = { track ->
                                                attempt.underruns = track.underrunCount
                                                attempt.playedFrames = track.playbackHeadPosition.toUInt().toLong()
                                                attempt.outputType = track.routedDevice?.type
                                            })
                                    }
                                    if (presentation == null) play()
                                    else withContext(ChatReplyAudioPresentation(presentation.playedFrames) {
                                        attempt.presentedAtMs = SystemClock.elapsedRealtime()
                                        presentation.onPresented()
                                    }) { play() }
                                    check(started.isCompleted) { "No AudioTrack start" }
                                    attempt.playbackStartedMs = started.await()
                                    attempt.playbackEndedNs = SystemClock.elapsedRealtimeNanos()
                                    attempt.playbackDone.complete(Unit)
                                } catch (error: Throwable) {
                                    attempt.fail(error)
                                    throw error
                                }
                            },
                        )
                    },
                )
                selected = controller
                val preparation = SystemClock.elapsedRealtimeNanos()
                controller.prepareForReply()
                assertTrue("Qwen prewarm failed", withTimeout(180_000) { ready.await() })
                val active = checkNotNull(session.get())
                active.enableAttemptDiagnostics()
                report.put("tts_load_and_prepare_ms", msSince(preparation))
                val warmTts = SystemClock.elapsedRealtimeNanos()
                withContext(Dispatchers.Default) { active.stream("準備はこれで大丈夫です。") {} }
                report.put("tts_warm_generation_ms", msSince(warmTts))
                    .put("tts_warmed_diagnostics", active.diagnostics())
                val warmLlm = SystemClock.elapsedRealtimeNanos()
                val warmed = NpuKotlinConversationProductRoute.run(
                    llmContext, -1_701_000, "準備できたと短い日本語で一文だけ答えてください。",
                    emptyList(), modelFile.path, 64, onPartial = {},
                    trace = { line -> appendTrace(directory, "warm", line) },
                )
                report.put("llm_warmup_ms", msSince(warmLlm))
                    .put("llm_warmup_success", warmed.succeeded).put("llm_warmup_failure", warmed.failureReason)
                save(directory, report)
                assertTrue("Actual NPU warmup failed: ${warmed.failureReason}", warmed.succeeded)
                repeat(rounds) { index ->
                    val attempt = Attempt(index + 1, active.diagnostics())
                    current.set(attempt)
                    val identity = NpuRealtimeSpeechIdentity(attempt.anchorNs, -1_701_001 - index, -1_702_001 - index)
                    val owner = NpuRealtimeSpeechOwner(identity, shortPhrases = !bufferedReply)
                    fun emit(value: NpuRealtimeSpeechEmission) {
                        synchronized(attempt) {
                            attempt.ownerEvents.put(JSONObject().put("t_ms", msSince(attempt.anchorNs))
                                .put("reason", value.reason).put("chunks", JSONArray(value.chunks))
                                .put("close", value.closeStream).put("stop", value.stopPlayback)
                                .put("suppress_fallback", value.suppressFallback))
                            attempt.acceptedChunks += value.chunks
                        }
                        value.chunks.forEach { controller.appendReplySpeech(identity.assistantId, it) }
                        if (value.closeStream) controller.finishReplySpeech()
                        if (value.stopPlayback) controller.stop()
                    }
                    try {
                        val llm = NpuKotlinConversationProductRoute.run(
                            llmContext, identity.chatId, prompt, emptyList(), modelFile.path, maxTokens,
                            onPartial = { partial ->
                                require(partial.length <= 8192) { "NPU reply exceeds diagnostic bound" }
                                val now = SystemClock.elapsedRealtimeNanos()
                                attempt.firstPartialNs.compareAndSet(0, now)
                                synchronized(attempt) {
                                    attempt.partials.put(JSONObject().put("t_ms", (now - attempt.anchorNs) / 1e6)
                                        .put("text", partial))
                                }
                                emit(owner.append(sanitizeAssistantTextForTts(partial), identity))
                            },
                            trace = { line -> appendTrace(directory, "round-${index + 1}", line) },
                        )
                        attempt.llmDoneNs = SystemClock.elapsedRealtimeNanos()
                        attempt.llm = JSONObject().put("succeeded", llm.succeeded).put("failure", llm.failureReason)
                            .put("engine_reused", llm.engineReused).put("conversation_reused", llm.conversationReused)
                            .put("native_streaming_used", llm.nativeStreamingUsed)
                            .put("native_chunks", llm.nativeStreamingChunkCount).put("visible_chunks", llm.streamingChunkCount)
                            .put("native_ttft_ms", llm.timeToFirstNativeChunkMs ?: JSONObject.NULL)
                            .put("visible_ttft_ms", llm.timeToFirstChunkMs ?: JSONObject.NULL)
                        val result = llm.result
                        if (!llm.succeeded || result == null) {
                            emit(owner.cancel("llm_failed", identity))
                            error("Actual NPU generation failed: ${llm.failureReason}")
                        }
                        val finalText = result.ttsText.ifBlank { result.actualDisplayText }.ifBlank { result.preparedOutput }.trim()
                        val mapping = NpuStandardRouteS5TtsBridge().prepareTtsCandidate(
                            result, finalText, ttsEnabled = true, streamingActive = false,
                            sanitizeForTts = ::sanitizeAssistantTextForTts,
                        )
                        val candidate = mapping.ttsCandidate
                        emit(owner.finish(candidate?.speakText.orEmpty(), identity, mapping.hasTtsCandidate))
                        attempt.finalText = candidate?.speakText.orEmpty()
                        attempt.queuedPrefix = owner.queuedPrefix
                        assertFalse("The shared speech owner cancelled/revised the accepted prefix", owner.cancelled)
                        assertTrue("Final S5 validation rejected the speech candidate", mapping.hasTtsCandidate)
                        assertEquals("Lossless, nonduplicated final owner prefix", attempt.finalText.trimStart(), owner.queuedPrefix)
                        assertEquals("Accepted chunks must reconstruct the owner prefix",
                            owner.queuedPrefix, attempt.acceptedChunks.joinToString(""))
                        assertTrue("Actual native streaming was not used", llm.nativeStreamingUsed && llm.nativeStreamingChunkCount > 0)
                        withTimeout(300_000) {
                            awaitOrFail(attempt.generationDone, attempt.failure)
                            awaitOrFail(attempt.playbackDone, attempt.failure)
                            controller.isSpeaking.first { !it }
                        }
                        attempt.after = active.diagnostics(includeAttempt = true)
                        foreground?.let {
                            report.put("foreground_activity_latest", it.requireVisible())
                        }
                        attempt.assertComplete(strictGaps, strictOverlap, bufferedReply)
                        assertEquals(identity.assistantId, controller.replyPresentationReadyMessageId.value)
                        attempt.passed = true
                    } catch (error: Throwable) {
                        emit(owner.cancel("measurement_failed", identity))
                        controller.stop()
                        attempt.error = "${error.javaClass.simpleName}: ${error.message}"
                        throw error
                    } finally {
                        if (attempt.after == null) attempt.after = runCatching { active.diagnostics() }
                            .getOrElse { JSONObject().put("diagnostic_error", it.toString()) }
                        rows.put(attempt.toJson())
                        save(directory, report)
                        writeWave(directory.resolve("round-${index + 1}.wav"), attempt.playbackSamples())
                        if (attempt.passed) current.compareAndSet(attempt, null)
                    }
                }
                assertFalse("Fallback was ever used", fallback.get())
                report.put("passed", true)
            }
        } catch (error: Throwable) {
            report.put("passed", false).put("failure", "${error.javaClass.simpleName}: ${error.message}")
            throw error
        } finally {
            withContext(NonCancellable) {
                val wasSuccessful = report.optBoolean("passed")
                var cleanupFailure: Throwable? = null
                runCatching { withTimeout(60_000) { selected?.shutdownAndAwait() } }
                    .onFailure { report.put("tts_cleanup_failure", it.toString()); cleanupFailure = it }
                runCatching { withTimeout(60_000) { NpuKotlinConversationProductRoute.reset("qwen-concurrent-test-complete") } }
                    .onFailure { report.put("llm_cleanup_failure", it.toString()); cleanupFailure = cleanupFailure ?: it }
                runCatching { foreground?.close() }
                    .onSuccess { report.put("foreground_activity_closed", foreground != null) }
                    .onFailure { report.put("foreground_cleanup_failure", it.toString()); cleanupFailure = cleanupFailure ?: it }
                runCatching { runtimeProperties?.close() }
                    .onFailure { report.put("runtime_property_cleanup_failure", it.toString()); cleanupFailure = cleanupFailure ?: it }
                runCatching {
                    if (previousTalker == null) System.clearProperty(LamiQwenRealtimeAssets.TALKER_PROPERTY)
                    else System.setProperty(LamiQwenRealtimeAssets.TALKER_PROPERTY, previousTalker)
                }.onFailure { report.put("talker_property_cleanup_failure", it.toString()); cleanupFailure = cleanupFailure ?: it }
                current.set(null)
                if (cleanupFailure != null) report.put("passed", false)
                try {
                    save(directory, report)
                } finally {
                    if (wake.isHeld) wake.release()
                }
                if (wasSuccessful && cleanupFailure != null) {
                    throw IllegalStateException("Concurrent test cleanup failed", cleanupFailure)
                }
            }
        }
        Unit
    }

    private class ObservedSession(
        private val delegate: LamiResidentPcmSession,
        private val current: AtomicReference<Attempt?>,
    ) : LamiResidentPcmSession {
        fun enableAttemptDiagnostics() {
            (delegate as? LamiQwenRealtimeDiagnostics)?.setAttemptDiagnosticsEnabled(true)
        }

        fun diagnostics(includeAttempt: Boolean = false): JSONObject =
            (delegate as? LamiQwenRealtimeDiagnostics)?.realtimeDiagnostics(includeAttempt)
                ?: JSONObject().put("backend", "supertonic")
        override val canReuseAfterCancellation: Boolean get() = delegate.canReuseAfterCancellation
        override suspend fun prewarm() = delegate.prewarm()
        override suspend fun synthesize(text: String): FloatArray = delegate.synthesize(text)
        override suspend fun stream(text: String, emit: suspend (FloatArray) -> Unit) {
            val a = current.get()
            a?.input(text)
            try {
                delegate.stream(text) { pcm -> a?.pcm(pcm, diagnostics()); emit(pcm) }
                a?.generationDoneNs?.set(SystemClock.elapsedRealtimeNanos())
                a?.generationDone?.complete(Unit)
            } catch (error: Throwable) { a?.fail(error); throw error }
        }
        override suspend fun streamReply(phrases: Flow<String>, emit: suspend (FloatArray) -> Unit) {
            val a = current.get()
            try {
                delegate.streamReply(phrases.onEach { a?.input(it) }) { pcm ->
                    a?.pcm(pcm, diagnostics()); emit(pcm)
                }
                a?.generationDoneNs?.set(SystemClock.elapsedRealtimeNanos())
                a?.generationDone?.complete(Unit)
            } catch (error: Throwable) { a?.fail(error); throw error }
        }
        override fun cancel() = delegate.cancel()
        override suspend fun close() = delegate.close()
    }

    private class Attempt(val round: Int, val before: JSONObject) {
        val anchorNs = SystemClock.elapsedRealtimeNanos()
        val anchorMs = SystemClock.elapsedRealtime()
        val firstPartialNs = AtomicLong()
        val firstInputNs = AtomicLong()
        val firstPcmNs = AtomicLong()
        val generationDoneNs = AtomicLong()
        val receivedFrames = AtomicLong()
        val generationDone = CompletableDeferred<Unit>()
        val playbackDone = CompletableDeferred<Unit>()
        val failure = CompletableDeferred<Throwable>()
        val partials = JSONArray()
        val ownerEvents = JSONArray()
        val acceptedChunks = mutableListOf<String>()
        private val inputTexts = mutableListOf<String>()
        private val pieces = mutableListOf<FloatArray>()
        private val playbackPieces = mutableListOf<FloatArray>()
        private val playbackArrivals = JSONArray()
        private val pcmArrivals = JSONArray()
        var firstPcmEosSegments: Long? = null
        var llmDoneNs = 0L
        var playbackStartedMs = 0L
        var presentedAtMs = 0L
        var playbackEndedNs = 0L
        var underruns: Int? = null
        var playedFrames: Long? = null
        var outputType: Int? = null
        var finalText = ""
        var queuedPrefix = ""
        var llm = JSONObject()
        var after: JSONObject? = null
        var passed = false
        var error: String? = null
        fun fail(error: Throwable) { failure.complete(error) }
        @Synchronized fun input(text: String) {
            firstInputNs.compareAndSet(0, SystemClock.elapsedRealtimeNanos()); inputTexts += text
        }
        @Synchronized fun pcm(samples: FloatArray, counters: JSONObject) {
            require(samples.isNotEmpty() && samples.all { it.isFinite() && it in -1f..1f })
            val now = SystemClock.elapsedRealtimeNanos()
            if (firstPcmNs.compareAndSet(0, now)) firstPcmEosSegments = counters.optLong("eos_segments")
            pieces += samples.copyOf()
            pcmArrivals.put(JSONObject().put("t_ms", (now - anchorNs) / 1e6).put("samples", samples.size))
        }
        @Synchronized fun samples(): FloatArray {
            return join(pieces)
        }
        @Synchronized fun playbackPcm(samples: FloatArray) {
            playbackPieces += samples.copyOf()
            receivedFrames.addAndGet(samples.size.toLong())
            playbackArrivals.put(JSONObject().put("t_ms", msSince(anchorNs)).put("samples", samples.size))
        }
        @Synchronized fun playbackSamples(): FloatArray = join(playbackPieces)

        private fun join(blocks: List<FloatArray>): FloatArray {
            val all = FloatArray(blocks.sumOf(FloatArray::size))
            var offset = 0
            for (block in blocks) {
                block.copyInto(all, offset)
                offset += block.size
            }
            return all
        }

        private fun longestQuietMs(audio: FloatArray): Int {
            val frame = LamiPcmContract.SAMPLE_RATE / 100
            var quiet = 0
            var longest = 0
            for (start in 0 until audio.size - frame + 1 step frame) {
                var energy = 0.0
                for (index in start until start + frame) energy += audio[index].toDouble() * audio[index]
                quiet = if (energy < 0.00001 * frame) quiet + 10 else 0
                longest = maxOf(longest, quiet)
            }
            return longest
        }
        fun delta(key: String): Long = checkNotNull(after).getLong(key) - before.getLong(key)
        fun playbackOverlapMs(): Double = if (playbackStartedMs == 0L || llmDoneNs == 0L) 0.0 else
            ((minOf(llmDoneNs, playbackEndedNs) - maxOf(anchorNs, playbackStartedMs * 1_000_000L))
                .coerceAtLeast(0)) / 1e6
        fun assertComplete(strictGaps: Boolean, strictOverlap: Boolean, bufferedReply: Boolean) {
            val d = checkNotNull(after); val pcm = samples()
            val played = playbackSamples()
            if (bufferedReply) {
                assertEquals("native_adaptive64_128_256", d.getString("backend"))
                assertEquals(16, d.getInt("codebooks"))
                assertTrue("No TTS natural EOS", delta("eos_segments") > 0)
                assertEquals(delta("completed_segments"), delta("eos_segments"))
                assertEquals(0L, delta("full_decoder_fallbacks"))
                assertEquals(delta("codec_frames") * 1920, pcm.size.toLong())
                assertEquals(delta("waveform_samples"), pcm.size.toLong())
                assertTrue("Unexpected PCM after pause shortening", join(ChatReplyPcm.prepare(pieces).blocks().toList()).contentEquals(played))
                assertTrue("Prepared reply has excessive silence", longestQuietMs(played) <= 280)
                assertTrue("Audio did not wait for synthesis to finish", playbackStartedMs * 1_000_000L >= generationDoneNs.get() - 1_000_000L)
                assertTrue("No audible playback-head confirmation", presentedAtMs > playbackStartedMs)
            } else {
                assertTrue("Streaming playback must preserve every generated sample in order", pcm.contentEquals(played))
                assertTrue("Prepared phrases have excessive silence", longestQuietMs(played) <= 280)
                assertTrue("No audible playback-head confirmation", presentedAtMs > playbackStartedMs)
            }
            assertEquals(played.size.toLong(), receivedFrames.get())
            assertTrue("Prepared reply clips", played.none { abs(it) >= 1f })
            assertTrue("Generated waveform must contain sound", pcm.any { abs(it) > 0.00001f })
            assertNotNull("AudioTrack did not drain", underruns)
            assertEquals(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, outputType)
            assertTrue("AudioTrack did not play all PCM", checkNotNull(playedFrames) >= played.size)
            assertEquals("Model inputs preserve accepted speech after the production text renderer",
                normalizeSpeech(finalText), normalizeSpeech(inputTexts.joinToString("")))
            if (strictGaps) assertEquals("AudioTrack underruns", 0, underruns)
            if (strictOverlap) assertTrue("No actual NPU request overlapped AudioTrack playback", playbackOverlapMs() > 0)
        }
        @Synchronized fun toJson(): JSONObject {
            val pcm = samples(); val duration = pcm.size / 24000.0
            val bytes = ByteBuffer.allocate(pcm.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            pcm.forEach { bytes.putFloat(it) }
            val synthesisStart = firstInputNs.get()
            val synthesisEnd = generationDoneNs.get()
            val synthesisOverlap = if (synthesisStart > 0 && synthesisEnd > 0 && llmDoneNs > 0)
                (minOf(synthesisEnd, llmDoneNs) - maxOf(synthesisStart, anchorNs)).coerceAtLeast(0) / 1e6 else 0.0
            return JSONObject().put("round", round).put("passed", passed).put("error", error ?: JSONObject.NULL)
                .put("llm", llm).put("llm_ms", if (llmDoneNs > 0) (llmDoneNs - anchorNs) / 1e6 else JSONObject.NULL)
                .put("first_visible_partial_ms", relative(firstPartialNs.get()))
                .put("first_tts_input_ms", relative(synthesisStart)).put("first_pcm_ms", relative(firstPcmNs.get()))
                .put("audio_track_start_ms", if (playbackStartedMs > 0) playbackStartedMs - anchorMs else JSONObject.NULL)
                .put("audio_presented_ms", if (presentedAtMs > 0) presentedAtMs - anchorMs else JSONObject.NULL)
                .put("wall_ms", if (playbackEndedNs > 0) (playbackEndedNs - anchorNs) / 1e6 else JSONObject.NULL)
                .put("llm_tts_request_overlap_ms", synthesisOverlap).put("llm_playback_overlap_ms", playbackOverlapMs())
                .put("source_rtf_including_backpressure", if (duration > 0 && synthesisEnd > synthesisStart && synthesisStart > 0)
                    (synthesisEnd - synthesisStart) / 1e9 / duration else JSONObject.NULL)
                .put("audio_seconds", duration).put("pcm_samples", pcm.size)
                .put("pcm_sha256", MessageDigest.getInstance("SHA-256").digest(bytes.array()).joinToString("") { "%02x".format(it) })
                .put("received_pcm_samples", receivedFrames.get()).put("played_frames", playedFrames ?: JSONObject.NULL)
                .put("longest_playback_quiet_ms", longestQuietMs(playbackSamples()))
                .put("underruns", underruns ?: JSONObject.NULL).put("output_type", outputType ?: JSONObject.NULL)
                .put("first_pcm_before_first_eos", firstPcmEosSegments?.let { before.has("eos_segments") && it == before.getLong("eos_segments") } ?: false)
                .put("final_speech_text", finalText).put("owner_queued_prefix", queuedPrefix)
                .put("accepted_chunks", JSONArray(acceptedChunks)).put("model_input_texts", JSONArray(inputTexts))
                .put("partials", partials).put("owner_events", ownerEvents).put("pcm_arrivals", pcmArrivals)
                .put("playback_arrivals", playbackArrivals)
                .put("before", before).put("after", after ?: JSONObject.NULL)
        }
        private fun relative(ns: Long): Any = if (ns > 0) (ns - anchorNs) / 1e6 else JSONObject.NULL
    }

    private class ObservedPcm(
        private val source: ReceiveChannel<FloatArray>, private val observe: (FloatArray) -> Unit,
    ) : ReceiveChannel<FloatArray> by source {
        override suspend fun receiveCatching(): ChannelResult<FloatArray> = source.receiveCatching().also {
            it.getOrNull()?.let(observe)
        }
        override fun iterator(): ChannelIterator<FloatArray> = object : ChannelIterator<FloatArray> {
            private val inner = source.iterator()
            override suspend fun hasNext() = inner.hasNext()
            override fun next() = inner.next().also(observe)
        }
    }
    private object SilentVoice : LamiVoiceEngine {
        override val isSpeaking = MutableStateFlow(false)
        override fun setOnPlaybackStateChanged(listener: (Boolean) -> Unit) = Unit
        override fun speak(text: String) = Unit
        override fun speakQueued(text: String) = Unit
        override fun stop() = Unit
        override fun shutdown() = Unit
    }
    private companion object {
        const val DEFAULT_MODEL = "local_models/1794784198851_ninbyo02-gemma-4-E2B-it-SM8750-NPU.litertlm"
        const val DEFAULT_PROMPT = "休日に公園へ散歩に行く人へ、準備と楽しみ方を日本語で案内してください。前置きや箇条書きを使わず、三文、八十字から百二十字程度の自然な本文だけを返してください。"
        fun msSince(ns: Long) = (SystemClock.elapsedRealtimeNanos() - ns) / 1e6
        fun normalizeSpeech(text: String) = text.filterNot(Char::isWhitespace)
        suspend fun awaitOrFail(done: CompletableDeferred<Unit>, failed: CompletableDeferred<Throwable>) {
            select<Unit> { done.onAwait { }; failed.onAwait { throw it } }
        }
        fun save(dir: File, report: JSONObject) {
            dir.resolve("report.json").writeText(report.toString(2) + "\n")
            InstrumentationRegistry.getInstrumentation().sendStatus(0,
                Bundle().apply { putString("qwen_npu_report", dir.resolve("report.json").absolutePath) })
        }
        fun appendTrace(dir: File, label: String, text: String) = synchronized(LamiQwenNpuConcurrentInstrumentedTest::class.java) {
            dir.resolve("llm-trace.txt").appendText("${SystemClock.elapsedRealtime()} [$label] $text\n")
        }
        fun writeWave(file: File, pcm: FloatArray) {
            val b = ByteBuffer.allocate(44 + pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            b.put("RIFF".toByteArray()).putInt(36 + pcm.size * 2).put("WAVEfmt ".toByteArray())
                .putInt(16).putShort(1).putShort(1).putInt(24000).putInt(48000)
                .putShort(2).putShort(16).put("data".toByteArray()).putInt(pcm.size * 2)
            pcm.forEach { b.putShort((it.coerceIn(-1f, 1f) * 32767).roundToInt().toShort()) }
            file.writeBytes(b.array())
        }
    }
}
