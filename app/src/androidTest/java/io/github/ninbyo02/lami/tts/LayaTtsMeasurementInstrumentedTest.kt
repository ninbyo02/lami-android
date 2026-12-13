package io.github.ninbyo02.lami.tts

import android.media.AudioTrack
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.laya.LayaChatTrial
import io.github.ninbyo02.lami.laya.LayaDecision
import io.github.ninbyo02.lami.laya.LayaTrialMode
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Actual staged QNN models; classifier only, muted output, no microphone or appliance executor. */
@RunWith(AndroidJUnit4::class)
class LayaTtsMeasurementInstrumentedTest {
    @Test(timeout = 600_000) fun compareVoiceOnlySerialAndConcurrentClassifier() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Opt in with -e liveDuplexProbe true; staged Supertonic NPU and Laya assets required",
            args.getString("liveDuplexProbe") == "true")
        val rounds = (args.getString("liveDuplexRounds") ?: "3").toInt()
        require(rounds in 1..10)
        val context = instrumentation.targetContext
        check(LayaChatTrial.mode(context) != LayaTrialMode.OFF) { "Enable the staged Laya trial first" }
        check(LayaChatTrial.hasPackagedNativeLibraries(context)) { "Laya native libraries are missing" }
        val model = withContext(Dispatchers.IO) {
            supertonicAuditionModels(context, npuPreparation = liveSupertonicNpuPreparation())
                .single { it.id == LamiSupertonicNpuBundle.MODEL_ID }
        }
        check(model.unavailableReason == null) { "The Supertonic NPU model is unavailable" }
        val retained = withContext(Dispatchers.Main.immediate) { LayaChatTrial.retainRouterRuntime(context) }
        checkNotNull(retained) { "Could not retain the Laya runtime" }
        var session: LamiResidentPcmSession? = null
        try {
            val preparingAt = SystemClock.elapsedRealtime()
            val active = withContext(Dispatchers.IO) { model.open().also { session = it; it.prewarm() } }
            val preparationMs = SystemClock.elapsedRealtime() - preparingAt
            // Warm-up is deliberately excluded; no claim of a cold OS cache is made.
            trial(active, "voice_only", -1, preparationMs)
            val phases = listOf("voice_only", "serial", "concurrent")
            for (round in 0 until rounds) for (index in phases.indices) {
                val phase = phases[(index + round) % phases.size]
                val report = trial(active, phase, round, preparationMs)
                instrumentation.sendStatus(0, Bundle().apply { putString("live_duplex_probe", report.toString()) })
                check(report.getBoolean("success")) { "Probe did not complete with the requested NPU voice/classifier" }
            }
        } finally {
            withContext(NonCancellable) {
                withContext(Dispatchers.Main.immediate) { retained.close() }
                withTimeout(30_000) { withContext(Dispatchers.IO) { session?.close() } }
            }
        }
    }

    private suspend fun trial(session: LamiResidentPcmSession, phase: String, round: Int, preparationMs: Long): JSONObject = coroutineScope {
        val began = SystemClock.elapsedRealtime()
        val latency = LiveConversationLatency(SystemClock::elapsedRealtime)
        val trace = LiveConversationTtsTrace(began, latency.begin(null, true))
        trace.questionAccepted(null)
        val firstPcm = AtomicLong(-1L)
        val layaStart = AtomicLong(-1L)
        val layaEnd = AtomicLong(-1L)
        suspend fun classify(): LayaDecision? {
            layaStart.set(SystemClock.elapsedRealtime())
            return try { LayaChatTrial.classifyAppliance(InstrumentationRegistry.getInstrumentation().targetContext,
                "エアコンを暖房27度にして") } finally { layaEnd.set(SystemClock.elapsedRealtime()) }
        }
        val serialDecision = if (phase == "serial") classify() else null
        val pcm = Channel<FloatArray>(2)
        val started = CompletableDeferred<Long>()
        val voiceAt = SystemClock.elapsedRealtime()
        val classifier = if (phase == "concurrent") async(Dispatchers.Default) { classify() } else null
        val producer = async(Dispatchers.IO + trace) {
            try {
                trace.mark("tts_synthesis_start")
                session.stream("こんにちは。今日も一緒に、ゆっくりお話ししましょう。") { samples ->
                    if (samples.isNotEmpty()) {
                        if (firstPcm.compareAndSet(-1L, SystemClock.elapsedRealtime())) trace.mark("tts_first_pcm")
                        pcm.send(samples)
                    }
                }
                pcm.close()
            } catch (failure: Throwable) { pcm.close(failure); throw failure }
        }
        val player = async(Dispatchers.IO + trace) {
            playVoicePcm(pcm, started, null, onTrackReady = {
                check(it.setVolume(0f) == AudioTrack.SUCCESS)
            }, onTrackDrained = {}, prepareTrackBeforePcm = true)
        }
        try {
            withTimeout(90_000) { producer.await(); player.await() }
            val decision = classifier?.let { withTimeout(15_000) { it.await() } } ?: serialDecision
            trace.finish("local_complete")
            val requests = latency.snapshot.value?.voiceRequests
            val npuRequests = requests?.npu ?: 0
            val cpuRequests = requests?.cpu ?: 0
            val success = firstPcm.get() >= voiceAt && npuRequests > 0 &&
                (phase == "voice_only" || decision == LayaDecision.DEVICE_ACTION)
            JSONObject().put("schema", 1).put("phase", phase).put("round", round).put("trace_id", trace.id)
                .put("started_ms", began).put("voice_started_ms", voiceAt)
                .put("first_pcm_ms", firstPcm.get() - voiceAt)
                .put("total_ms", SystemClock.elapsedRealtime() - began)
                .put("session_preparation_ms", preparationMs).put("warmup_excluded", true)
                .put("laya_start_ms", layaStart.get()).put("laya_end_ms", layaEnd.get())
                .put("laya_decision", decision?.name ?: JSONObject.NULL)
                .put("npu_requests", npuRequests).put("cpu_requests", cpuRequests)
                .put("underruns", latency.snapshot.value?.underruns ?: JSONObject.NULL)
                .put("output_observed", latency.snapshot.value?.outputObserved == true)
                .put("muted", true).put("success", success)
        } finally {
            withContext(NonCancellable) { producer.cancelAndJoin(); player.cancelAndJoin(); classifier?.cancelAndJoin() }
            pcm.cancel()
        }
    }
}
