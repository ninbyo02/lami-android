package io.github.ninbyo02.lami.tts

import android.content.Context
import android.media.AudioTrack
import android.os.Bundle
import android.os.SystemClock
import androidx.datastore.preferences.PreferencesProto
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.geniex.GenieXClient
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.geniex.GenieXTurn
import io.github.ninbyo02.lami.geniex.readGenieXDeviceCapabilities
import io.github.ninbyo02.lami.ui.screens.home.LiveConversationFollowUp
import io.github.ninbyo02.lami.ui.screens.home.LiveConversationMemory
import io.github.ninbyo02.lami.ui.screens.home.LiveConversationTurnTakingPolicy
import io.github.ninbyo02.lami.ui.screens.home.LiveMemoryScope
import io.github.ninbyo02.lami.ui.screens.home.LiveSpeechAddress
import io.github.ninbyo02.lami.ui.screens.home.LiveSpeechIntent
import io.github.ninbyo02.lami.ui.screens.home.LiveVisualSearchStage
import io.github.ninbyo02.lami.ui.screens.home.LocalInferenceOutputDisposition
import io.github.ninbyo02.lami.ui.screens.home.LocalInferenceOutputPolicy
import io.github.ninbyo02.lami.ui.screens.home.NpuStandardRoutePreferences
import io.github.ninbyo02.lami.ui.screens.home.liveAudioOnlyPrompt
import io.github.ninbyo02.lami.ui.screens.home.liveConversationGenieXTurns
import io.github.ninbyo02.lami.ui.screens.home.resolveConfiguredGenieXRoute
import io.github.ninbyo02.lami.ui.screens.home.withLiveConversationMemory
import io.github.ninbyo02.lami.ui.screens.settings.GenieXModelSelection
import io.github.ninbyo02.lami.ui.screens.settings.LocalModelRoutingSettings
import io.github.ninbyo02.lami.ui.screens.settings.NpuStandardRouteSelectionSource
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import io.github.ninbyo02.lami.util.ChatAttachmentImagePreparer
import java.text.Normalizer
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Real selected model and NPU voice after empty-frame preparation. No ASR, camera, chat writes or IR. */
class LiveAudioOnlyModelInstrumentedTest {
    @Test(timeout = 360_000)
    fun audioOnlyQuestionsReachTheSelectedModelAndMutedVoice() = runBlocking {
        assumeTrue("Pass -e liveAudioOnlyModel true with staged GenieX/Supertonic models",
            InstrumentationRegistry.getArguments().getString("liveAudioOnlyModel") == "true")
        val compareAddressing = InstrumentationRegistry.getArguments().getString("liveAddressingComparison") == "true"
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        // Normal SettingsPreferences deliberately isolates instrumentation into a temporary
        // store. This opt-in hardware check only reads the actual registration from disk.
        val stored = context.filesDir.resolve("datastore/ollama_settings.preferences_pb").inputStream()
            .use { PreferencesProto.PreferenceMap.parseFrom(it) }
        val path = stored.getPreferencesOrThrow("geniex_selected_model_path").string
        val model = GenieXModel.fromJson(JSONObject(stored.getPreferencesOrThrow("geniex_models").string).getJSONObject(path))
        val settings = LocalModelRoutingSettings(
            genieX = GenieXModelSelection(shared = model, sharedExplicit = true),
            preferredBackend = PreferredBackendDryRunSetting.fromStorage(stored.preferencesMap["lami_dev_preferred_backend_dry_run"]?.string),
            npuStandardRouteMode = NpuStandardRoutePreferences.fromDataStoreValue(stored.preferencesMap["npu_standard_route_mode"]?.string),
            npuStandardRouteSelectionSource = NpuStandardRouteSelectionSource.fromStorage(stored.preferencesMap["npu_standard_route_selection_source"]?.string),
        )
        val route = requireNotNull(resolveConfiguredGenieXRoute(settings, readGenieXDeviceCapabilities(context), false))
        val voice = withContext(Dispatchers.IO) {
            supertonicAuditionModels(context, npuPreparation = liveSupertonicNpuPreparation())
                .single { it.id == LamiSupertonicNpuBundle.MODEL_ID }
        }
        check(voice.unavailableReason == null)
        val foreground = QwenBenchmarkForeground.launch(context)
        var session: LamiResidentPcmSession? = null
        try {
            val active = withContext(Dispatchers.IO) { voice.open().also { session = it; it.prewarm() } }
            val client = GenieXClient(context)
            val firstBeforeStop = CompletableDeferred<Unit>()
            val cancelledReply = launch {
                val turns = liveConversationGenieXTurns(listOf(GenieXTurn("user",
                    liveAudioOnlyPrompt("朝の支度の工夫を15個、理由も付けて詳しく説明してください。"))))
                client.generateReplyTraced(route, turns, {}, { if (it.isNotBlank()) firstBeforeStop.complete(Unit) })
            }
            withTimeout(90_000) { firstBeforeStop.await() }
            val cancelAt = SystemClock.elapsedRealtime()
            withTimeout(10_000) { cancelledReply.cancelAndJoin() }
            assertTrue(cancelledReply.isCancelled)
            instrumentation.sendStatus(0, Bundle().apply {
                putString("live_geniex_cancelled", JSONObject().put("cleanup_ms", SystemClock.elapsedRealtime() - cancelAt)
                    .put("success", true).toString())
            })
            val memory = LiveConversationMemory(SystemClock::elapsedRealtime)
            val memoryScope = LiveMemoryScope(1, 1, "device-model")
            fun confirm(text: String) {
                val turn = memory.prepare(memoryScope, text, emptyList(), allowImages = false)
                memory.complete(turn.turn, "分かりました。")
            }
            confirm("朝の支度は7時まで")
            repeat(10) { confirm("別の話題その${it + 1}を説明してください。") }
            val addressingOrder = listOf(false, true, true, false).takeIf { compareAddressing }.orEmpty()
            repeat(3 + addressingOrder.size) { round ->
                val followUpMode = addressingOrder.getOrNull(round - 3)
                val currentMemory = if (followUpMode == null) memory else LiveConversationMemory(SystemClock::elapsedRealtime)
                val followUp = followUpMode?.let {
                    val prior = currentMemory.prepare(memoryScope, "朝の支度の工夫を教えて", emptyList(), allowImages = false)
                    val turn = currentMemory.complete(prior.turn, "前日に服を選び、必要な物を玄関に置いておくと準備が早まります。")
                    LiveConversationFollowUp(SystemClock::elapsedRealtime).apply { observe(turn, ready = true) }
                }
                val began = SystemClock.elapsedRealtime()
                // This is the shared preparation used by local and server live turns.
                val images = ChatAttachmentImagePreparer.saveCapturedJpegs(context, emptyList())
                assertTrue(images.isEmpty())
                if (round == 1) confirm("7時半に変更")
                val question = when {
                    followUpMode != null -> {
                        val spoken = if (followUpMode) "もう少し短く" else "ラミィ、もう少し短く"
                        val decision = LiveConversationTurnTakingPolicy().decide(spoken, final = true, requireAddress = true,
                            followUpMode = followUpMode, followUpInTime = followUp?.let { it.accepts(it.atSpeechStart()) } == true)
                        assertEquals(LiveSpeechIntent.REQUEST, decision.intent)
                        assertEquals(if (followUpMode) LiveSpeechAddress.FOLLOW_UP else LiveSpeechAddress.EXPLICIT, decision.address)
                        assertEquals("もう少し短く", decision.text)
                        decision.text
                    }
                    round < 2 -> "最初に決めた朝の支度の締切は何時ですか？時刻を含む短い一文で答えてください。"
                    else -> "朝の支度を三つ、六十字以内の日本語で教えてください。"
                }
                val memoryTurn = currentMemory.prepare(memoryScope, question, emptyList(), allowImages = false).turn
                val turns = liveConversationGenieXTurns(listOf(GenieXTurn("user",
                    withLiveConversationMemory(memoryTurn?.context, liveAudioOnlyPrompt(question)))))
                assertTrue(turns.all { it.orderedImagePaths.isEmpty() && it.audioPath == null })
                val firstToken = AtomicLong(-1L)
                val reply = withTimeout(90_000) {
                    client.generateReplyTraced(route, turns, {}, {
                        firstToken.compareAndSet(-1L, SystemClock.elapsedRealtime())
                    })
                }
                val candidate = LocalInferenceOutputPolicy.evaluateLocalCandidate(question, reply.text)
                assertEquals(LocalInferenceOutputDisposition.ACCEPT, candidate.disposition)
                assertTrue(candidate.acceptedText.isNotBlank())
                if (round < 2) {
                    val expected = if (round == 0) Regex("(?<![0-9])(?:0?7時(?!半|30分)|七時(?!半|三十分)|0?7:00)")
                    else Regex("(?<![0-9])(?:0?7時(?:半|30分)|七時(?:半|三十分)|0?7:30)")
                    assertTrue("The real model answered with the retained deadline for round $round", expected.containsMatchIn(
                        Normalizer.normalize(candidate.acceptedText, Normalizer.Form.NFKC)))
                    instrumentation.sendStatus(0, Bundle().apply {
                        putInt("live_memory_recall_round", round)
                    })
                }
                currentMemory.complete(memoryTurn, candidate.acceptedText)
                assertTrue(firstToken.get() >= began)
                val answerAt = SystemClock.elapsedRealtime()
                val latency = LiveConversationLatency(SystemClock::elapsedRealtime)
                val trace = LiveConversationTtsTrace(began, latency.begin(began, true))
                trace.questionAccepted(null)
                val pcmAt = AtomicLong(-1L)
                coroutineScope {
                    val pcm = Channel<FloatArray>(2)
                    val producer = async(Dispatchers.IO + trace) {
                        try {
                            active.stream(candidate.acceptedText) { samples ->
                                if (samples.isNotEmpty()) {
                                    pcmAt.compareAndSet(-1L, SystemClock.elapsedRealtime())
                                    pcm.send(samples)
                                }
                            }
                            pcm.close()
                        } catch (failure: Throwable) { pcm.close(failure); throw failure }
                    }
                    val player = async(Dispatchers.IO + trace) {
                        playVoicePcm(pcm, CompletableDeferred(), null, onTrackReady = {
                            check(it.setVolume(0f) == AudioTrack.SUCCESS)
                        }, onTrackDrained = {}, prepareTrackBeforePcm = true)
                    }
                    try { withTimeout(90_000) { producer.await(); player.await() } }
                    finally {
                        withContext(NonCancellable) { producer.cancelAndJoin(); player.cancelAndJoin() }
                        pcm.cancel()
                    }
                }
                assertTrue(pcmAt.get() >= answerAt)
                val requests = requireNotNull(latency.snapshot.value?.voiceRequests)
                assertTrue(requests.npu > 0)
                instrumentation.sendStatus(0, Bundle().apply {
                    if (followUpMode != null) putString("live_addressing_output", JSONObject()
                        .put("mode", if (followUpMode) "follow_up" else "strict")
                        .put("final_to_output_ms", requireNotNull(latency.snapshot.value?.durationsMs?.get(LiveLatencyMetric.OUTPUT_START)))
                        .put("round", round).toString())
                    putString("live_audio_only_model", JSONObject().put("round", round)
                        .put("compute", route.compute.value).put("images", images.size)
                        .put("first_token_ms", firstToken.get() - began).put("answer_ms", answerAt - began)
                        .put("first_pcm_ms", pcmAt.get() - answerAt)
                        .put("npu_requests", requests.npu).put("cpu_requests", requests.cpu)
                        .put("output_observed", latency.snapshot.value?.outputObserved == true)
                        .put("muted", true).put("success", true).toString())
                })
            }
            withContext(NonCancellable + Dispatchers.IO) {
                session = null
                active.close()
            }
            verifyAnnouncements(context, voice.id)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { session?.close() }
            foreground.close()
        }
    }

    private suspend fun verifyAnnouncements(context: Context, modelId: String) = withContext(Dispatchers.Main.immediate) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val voice = LiveConversationModelTts(context, modelId, allowDefaultOutput = true, preferredOutput = { null })
        try {
            val cameraNotices = mapOf("on" to "オンです。", "off" to "オフです。", "ask" to "オンにしますか？",
                "unavailable" to "使えません。")
            for ((kind, status) in cameraNotices) {
                val clip = checkNotNull(voice.prepareAnnouncement(status)) { "Camera announcement '$status' was dropped" }
                val playedFrames = if (kind == "unavailable") playMutedCameraNotice(clip) else null
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("live_camera_notice_pcm", JSONObject().put("case", kind).put("samples", clip.size)
                        .put("duration_ms", clip.size * 1_000.0 / LamiPcmContract.SAMPLE_RATE)
                        .put("muted_playback_frames", playedFrames).put("success", true).toString())
                })
            }
            for (phase in LiveVisualSearchStage.entries) {
                val clip = checkNotNull(voice.prepareAnnouncement(phase.progressAnswer)) { "Search announcement for $phase was dropped" }
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("live_search_progress_pcm", JSONObject().put("stage", phase.name)
                        .put("samples", clip.size).put("success", true).toString())
                })
            }
        } finally {
            voice.shutdown()
        }
    }

    private suspend fun playMutedCameraNotice(clip: FloatArray): Long = withContext(Dispatchers.IO) {
        val chunks = Channel<FloatArray>(1)
        chunks.trySend(clip).getOrThrow()
        chunks.close()
        var playedFrames = 0L
        playVoicePcm(chunks, CompletableDeferred(), null,
            onTrackReady = { check(it.setVolume(0f) == AudioTrack.SUCCESS) },
            onTrackDrained = { playedFrames = it.playbackHeadPosition.toUInt().toLong() }, communicationUsage = true)
        assertTrue("Played $playedFrames of ${clip.size} camera announcement frames", playedFrames >= clip.size)
        playedFrames
    }
}
