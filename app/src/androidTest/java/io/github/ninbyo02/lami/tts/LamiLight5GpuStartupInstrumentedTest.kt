package io.github.ninbyo02.lami.tts

import android.media.AudioTrack
import android.os.Bundle
import android.os.SystemClock
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.ui.screens.settings.resolvedSettingsDataStoreNameForTesting
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class LamiLight5GpuStartupInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun firstReplyUsesTheStartupSessionInChatAndLiveConversation() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("light5Startup") == "true")
        assertTrue(resolvedSettingsDataStoreNameForTesting().startsWith("ollama_settings_android_test_run_"))
        val context = instrumentation.targetContext
        val voiceId = LamiSupertonicGpuBundle.MODEL_ID
        assertTrue(LamiSupertonicGpuBundle.supportedDevice())
        val preferences = SettingsPreferences(context)
        preferences.saveInferenceTarget(InferenceTarget.SERVER)
        preferences.setTtsVoiceModelId(voiceId)
        // Keep the visible chat's automatic warmup idle. Feed deterministic replies below.
        preferences.setTtsEnabled(false)

        val cases = listOf(Triple("cold_live", false, true), Triple("preloaded_live", true, true),
            Triple("preloaded_chat", true, false))
        val requested = args.getString("light5StartupCase")
        val selectedCases = cases.filter { requested == null || it.first == requested }
        require(selectedCases.isNotEmpty()) { "Unknown Light5 startup case: $requested" }
        for ((name, preloaded, live) in selectedCases) {
            preferences.setLiveConversationReadAloud(preloaded)
            val launchedAt = SystemClock.elapsedRealtime()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                compose.waitUntil(20_000) {
                    compose.onAllNodes(hasTestTag("chat-composer-input") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                val composerReady = SystemClock.elapsedRealtime() - launchedAt
                lateinit var preload: LamiLight5GpuStartupPreload
                scenario.onActivity { preload = it.light5GpuStartupPreload }
                // Use the same interval from launch to the first reply in all cases.
                delay((12_000 - (SystemClock.elapsedRealtime() - launchedAt)).coerceAtLeast(0))
                scenario.onActivity {
                    assertTrue("LAMI must be focused for the playback measurement", it.hasWindowFocus())
                    assertEquals(preloaded, preload.isPending)
                }

                val audio = PlaybackMeasurement()
                val beginReply = SystemClock.elapsedRealtime()
                withContext(Dispatchers.Main.immediate) {
                    val text = "はい。窓の外を眺めてゆっくり深呼吸しましょう。"
                    if (live) {
                        val voice = LiveConversationModelTts(context, voiceId, true, { null },
                            earlyPlaybackEnabled = true, captureFactory = { _, _ -> null }, startupPreload = preload,
                            playPcm = { frames, started, _ -> audio.play(frames, started, live = true) })
                        try {
                            voice.speakStream(Channel<String>(1).apply { trySend(text).getOrThrow(); close() })
                            audio.awaitPlayback(voice.isSpeaking)
                        } finally {
                            voice.shutdown()
                        }
                    } else {
                        val voice = LamiVoiceEngineFactory.createForChat(context, preferences.ttsVoiceModelIdFlow,
                            playPcm = { frames, started -> audio.play(frames, started, live = false) }, startupPreload = preload)
                        try {
                            voice.speakForReply(1, text)
                            audio.awaitPlayback(voice.isSpeaking)
                        } finally {
                            voice.shutdownAndAwait()
                        }
                    }
                    assertFalse(preload.isPending)
                }
                val report = JSONObject()
                    .put("case", name).put("preloaded", preloaded).put("live", live)
                    .put("composer_ready_ms", composerReady)
                    .put("launch_to_reply_ms", beginReply - launchedAt)
                    .put("reply_to_track_start_ms", audio.startedAt.await() - beginReply)
                    .put("startup_buffer_ms", audio.bufferMs)
                    .put("pcm_samples", audio.samples)
                    .put("underruns_before_source_eos", audio.underrunsBeforeEos)
                instrumentation.sendStatus(0, Bundle().apply { putString("light5_startup_playback", report.toString()) })
                assertTrue(audio.samples > 0)
                assertEquals(if (preloaded) 1_000 else 2_400, audio.bufferMs)
                assertEquals(0, audio.underrunsBeforeEos)
            }
        }
    }

    private class PlaybackMeasurement {
        val startedAt = CompletableDeferred<Long>()
        private val drained = CompletableDeferred<Unit>()
        var bufferMs = 0
            private set
        var samples = 0
            private set
        var underrunsBeforeEos = -1
            private set

        suspend fun awaitPlayback(speaking: StateFlow<Boolean>) = withTimeout(30_000) {
            drained.await()
            speaking.first { !it }
        }

        @OptIn(ExperimentalCoroutinesApi::class)
        suspend fun play(frames: ReceiveChannel<FloatArray>, started: CompletableDeferred<Long>, live: Boolean) = coroutineScope {
            bufferMs = currentCoroutineContext()[LamiPcmStartupBuffer]?.minimumMs ?: 0
            var track: AudioTrack? = null
            val metered = produce<FloatArray>(capacity = Channel.RENDEZVOUS) {
                for (part in frames) {
                    check(part.isNotEmpty() && part.all { it.isFinite() && it in -1f..1f })
                    samples += part.size
                    send(part)
                }
                underrunsBeforeEos = track?.underrunCount ?: -1
            }
            playVoicePcm(metered, started, null,
                onTrackReady = { track = it; check(it.setVolume(0f) == AudioTrack.SUCCESS) }, onTrackDrained = {},
                prepareTrackBeforePcm = true, communicationUsage = live)
            startedAt.complete(started.await())
            drained.complete(Unit)
        }
    }
}
