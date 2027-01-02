package io.github.ninbyo02.lami.tts

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Bundle
import android.os.Debug
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.GenieXClient
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.geniex.GenieXModelPair
import io.github.ninbyo02.lami.geniex.GenieXProjector
import io.github.ninbyo02.lami.geniex.GenieXRoute
import io.github.ninbyo02.lami.geniex.GenieXTurn
import io.github.ninbyo02.lami.geniex.GgufModelPolicy
import io.github.ninbyo02.lami.geniex.isGgufModelName
import io.github.ninbyo02.lami.geniex.readGenieXDeviceCapabilities
import io.github.ninbyo02.lami.ui.screens.home.LiveConversationSpeechChunks
import io.github.ninbyo02.lami.ui.screens.home.liveConversationGenieXTurns
import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantTextForTts
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LamiLiveOverlapInstrumentedTest {
    @Test
    fun fixedJapaneseReplyQwenPlayback() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e liveOverlapFixedReply true with the selected voice installed",
            args.getString("liveOverlapFixedReply") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val short = args.getString("liveOverlapFixedShort") == "true"
        val integratedEarlyPlayback = args.getString("liveOverlapIntegratedEarlyPlayback") == "true"
        val voiceId = args.getString("liveOverlapVoice") ?: QWEN_LAMI_GPU_VOICE_MODEL_ID
        require(voiceId == QWEN_LAMI_GPU_VOICE_MODEL_ID || voiceId == SUPERTONIC_LIGHT5 || voiceId == LamiSupertonicGpuBundle.MODEL_ID) {
            "The fixed reply supports the Qwen GPU and Supertonic Light5 voices"
        }
        val supertonic = if (voiceId == SUPERTONIC_LIGHT5 || voiceId == LamiSupertonicGpuBundle.MODEL_ID) supertonicOptions(args) else null
        val paired = "paired" to LamiQwenWaveformPolicy.PAIRED
        val perSegment = "per-segment" to LamiQwenWaveformPolicy.PER_SEGMENT
        val policies = if (supertonic != null) listOf(null) else when (args.getString("liveOverlapWaveformPolicy") ?: "compare") {
            "paired" -> listOf(paired)
            "per-segment" -> listOf(perSegment)
            "compare" -> if (args.getString("liveOverlapWaveformReverse") == "true") {
                listOf(perSegment, paired)
            } else {
                listOf(paired, perSegment)
            }
            else -> error("liveOverlapWaveformPolicy must be paired, per-segment or compare")
        }
        if (supertonic == null) withContext(Dispatchers.IO) {
            val bundle = LamiQwenGpuBundle.read(context.filesDir.canonicalFile
                .resolve("local_models/tts_audition/qwen3/${LamiQwenGpuBundle.DIRECTORY_NAME}"))
            check(bundle.hasStatefulWaveform()) { "The waveform comparison requires a stateful decoder" }
            check(bundle.verifiedBf16Predictor {} != null) { "The waveform comparison requires the BF16 predictor" }
        }
        withScreenAwake(context, policies.size) {
            var reference: OverlapRun? = null
            for ((index, entry) in policies.withIndex()) {
                val model = withContext(Dispatchers.IO) {
                    if (supertonic != null) {
                        supertonicModel(context, supertonic)
                    } else {
                        qwenAuditionModels(context, waveformPolicy = checkNotNull(entry).second,
                            liveLaneDelivery = integratedEarlyPlayback).single { it.id == voiceId }
                    }
                }
                assertNull(model.unavailableReason, model.unavailableReason)
                val trace = LiveConversationTtsTrace()
                val run = exerciseOverlap(context, model, 240_000, replyStream = true, pacedOutput = true,
                    concurrentPrewarm = short, trace = trace, meterPreparedPcm = true,
                    prepareTrackBeforePcm = integratedEarlyPlayback,
                    reportPss = args.getString("liveOverlapPss") == "true") { _, onToken ->
                    if (short) {
                        FIXED_SHORT_REPLY.also(onToken)
                    } else {
                        onToken(FIXED_REPLY_OPENING)
                        onToken(FIXED_REPLY_TAIL)
                        FIXED_REPLY_OPENING + FIXED_REPLY_TAIL
                    }
                }
                sendReport(run, "fixed_reply", voice = model.id, concurrentPrewarm = short,
                    turnIndex = index + 1, waveformPolicy = entry?.first, supertonic = supertonic)
                assertCommonResults(run)
                if (short) {
                    assertTrue("The short fixture must queue one complete utterance", run.queued == listOf(FIXED_SHORT_REPLY))
                } else if (supertonic == null) {
                    assertTrue("The first queued sentence must exercise multiple Qwen text chunks",
                        run.queued.first().length > LamiQwenTextChunks.MAX_CODE_POINTS)
                }
                assertEquals("The muted AudioTrack must play and drain the complete reply", 1, run.trackTimings.size)
                assertTrue("Prepared PCM must reach the engine before playback", run.firstPreparedPcmNs in 0..run.firstPcmNs)
                val previous = reference
                if (previous == null) {
                    reference = run
                } else {
                    assertTrue("Both policies must synthesize the same text", previous.queued == run.queued)
                    assertEquals("PCM sample count must match", previous.pcmSamples, run.pcmSamples)
                    assertEquals("PCM16 must match", previous.pcm16Hash, run.pcm16Hash)
                }
            }
        }
    }

    @Test
    fun supertonicStreamingMatchesWholeSynthesis() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e liveOverlapSupertonicParity true with Supertonic Light5 installed",
            args.getString("liveOverlapSupertonicParity") == "true")
        val context = instrumentation.targetContext
        val options = supertonicOptions(args)
        val model = withContext(Dispatchers.IO) { supertonicModel(context, options) }
        assertNull(model.unavailableReason, model.unavailableReason)
        withScreenAwake(context, 1) {
            withTimeout(120_000L) {
                val session = model.open()
                try {
                    session.prewarm()
                    val fixtures = listOf(
                        "short" to FIXED_SHORT_REPLY,
                        "medium" to FIXED_REPLY_OPENING,
                        "long_clause" to SUPERTONIC_LONG_CLAUSE,
                    )
                    for ((fixture, input) in fixtures) {
                        val text = model.splitText(input).single()
                        val full = session.synthesize(text)
                        val streamed = mutableListOf<FloatArray>()
                        session.stream(text) { samples -> if (samples.isNotEmpty()) streamed += samples }
                        assertEquals("$fixture sample count", full.size, streamed.sumOf { it.size })
                        var offset = 0
                        var maxDelta = 0f
                        for (chunk in streamed) for (sample in chunk) {
                            maxDelta = maxOf(maxDelta, abs(full[offset++] - sample))
                        }
                        val report = JSONObject().put("fixture", fixture).put("samples", full.size)
                            .put("pcm_chunks", streamed.size).put("max_abs_pcm_error", maxDelta.toDouble())
                            .put("whole_pcm16_sha256", pcm16Sha256(listOf(full)))
                            .put("streamed_pcm16_sha256", pcm16Sha256(streamed))
                        reportSupertonicOptions(report, options)
                        instrumentation.sendStatus(0, Bundle().apply { putString("live_supertonic_parity", report.toString()) })
                        assertTrue("$fixture PCM difference is $maxDelta", maxDelta <= SUPERTONIC_MAX_PCM_DELTA)
                    }
                } finally {
                    withContext(NonCancellable) { session.close() }
                }
            }
        }
    }

    @Test
    fun hardwareGenieXFeedsQwenBeforeCompletion() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e liveOverlapHardware true with the GenieX and Qwen models installed",
            args.getString("liveOverlapHardware") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val computeName = args.getString("liveOverlapCompute") ?: "npu"
        val compute = requireNotNull(ComputeTarget.entries.find { it.value == computeName }) {
            "liveOverlapCompute must be npu, gpu or cpu"
        }
        val withImage = args.getString("liveOverlapImage") == "true"
        val replyStream = args.getString("liveOverlapReplyStream") == "true"
        val pacedOutput = args.getString("liveOverlapPacedOutput") == "true"
        val concurrentPrewarm = args.getString("liveOverlapConcurrentPrewarm") == "true"
        val naturalPrompt = args.getString("liveOverlapNaturalPrompt") == "true"
        val promptGuidance = args.getString("liveOverlapPromptGuidance") == "true"
        val prewarmVision = args.getString("liveOverlapPrewarmVision") == "true"
        val residentVision = prewarmVision || args.getString("liveOverlapResidentVision") == "true"
        val listeningMs = args.getString("liveOverlapListeningMs")?.toLong() ?: if (prewarmVision) 12_000L else 0L
        val captureVisionPreparation = prewarmVision || listeningMs > 0
        val residentVoice = args.getString("liveOverlapResidentVoice") == "true"
        val integratedEarlyPlayback = args.getString("liveOverlapIntegratedEarlyPlayback") == "true"
        val cpuOpening = integratedEarlyPlayback || args.getString("liveOverlapSupertonicCpuOpening") == "true"
        val earlySentenceLimit = if (args.getString("liveOverlapSecondConfirmedSentence") == "true") 2 else 1
        val voiceId = args.getString("liveOverlapVoice") ?: QWEN_LAMI_GPU_VOICE_MODEL_ID
        val reportPss = args.getString("liveOverlapPss") == "true"
        val turnCount = (args.getString("liveOverlapTurns") ?: "1").toIntOrNull()
        val naturalQuestion = args.getString("liveOverlapQuestion") ?: "detail"
        require(turnCount != null && turnCount in 1..2) { "liveOverlapTurns must be 1 or 2" }
        require(naturalQuestion in setOf("detail", "short")) { "liveOverlapQuestion must be detail or short" }
        require(withImage || (!naturalPrompt && !residentVision)) {
            "Natural image prompts and resident vision require -e liveOverlapImage true"
        }
        require(listeningMs in 0..45_000L) { "liveOverlapListeningMs must be between 0 and 45000" }
        require(!captureVisionPreparation || (residentVision && compute == ComputeTarget.NPU && withImage)) {
            "Vision preparation comparisons require a resident GenieX NPU image model"
        }
        check(!captureVisionPreparation || Log.isLoggable("LamiLiveTiming", Log.DEBUG)) {
            "Enable preparation evidence with adb shell setprop log.tag.LamiLiveTiming DEBUG"
        }
        require(!cpuOpening || (replyStream && compute == ComputeTarget.NPU &&
            voiceId in setOf(LamiSupertonicNpuBundle.MODEL_ID, LamiSupertonicGpuBundle.MODEL_ID))) {
            "Early playback requires a live GenieX NPU stream with a Supertonic accelerator route"
        }
        require(earlySentenceLimit == 1 || cpuOpening) { "Early second sentence requires the CPU opening fixture" }
        val route = withContext(Dispatchers.IO) {
            hardwareRoute(context, compute, args.getString("liveOverlapGguf"), withImage)
        }
        val model = withContext(Dispatchers.IO) {
            val available = if (voiceId == LamiSupertonicGpuBundle.MODEL_ID) {
                supertonicAuditionModels(context, normalChatPlayback = true, profileStages = true,
                    preparedPhraseCacheEnabled = false, gpuAccelerationEnabled = args.getString("liveOverlapSupertonicGpuEnabled") != "false")
            } else if (voiceId == LamiSupertonicNpuBundle.MODEL_ID) {
                supertonicAuditionModels(context, npuPreparation = liveSupertonicNpuPreparation())
            } else readVoiceAuditionModels(context)
            available.single { it.id == voiceId }
        }
        assertNull(model.unavailableReason, model.unavailableReason)

        var sharedVoiceSession: LamiResidentPcmSession? = null
        val trialModel = if (residentVoice) model.copy(open = {
            val active = sharedVoiceSession ?: model.open().also { sharedVoiceSession = it }
            object : LamiResidentPcmSession by active {
                // The fixture owns the session; each turn owns only its playback engine.
                override suspend fun close() = Unit
            }
        }) else model

        val image = if (withImage) withContext(Dispatchers.IO) { createTestImage(context) } else null
        try {
            if (voiceId == LamiSupertonicGpuBundle.MODEL_ID && args.getString("liveOverlapAwaitGpu") == "true") {
                require(residentVoice) { "Awaiting GPU preparation requires residentVoice" }
                val active = sharedVoiceSession ?: model.open().also { sharedVoiceSession = it }
                val began = SystemClock.elapsedRealtime()
                withTimeout(90_000) {
                    do { active.prewarm(); if (active.hasPendingPrewarm) delay(100) } while (active.hasPendingPrewarm)
                }
                if (args.getString("liveOverlapSupertonicGpuEnabled") != "false")
                    assertEquals("GPU preparation must succeed", 1, (active as LamiGpuExperimentSession).gpuPreparationState)
                InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
                    putString("light5_gpu_preparation", JSONObject().put("elapsed_ms", SystemClock.elapsedRealtime() - began).toString())
                })
            }
            val fixturePrompt = when {
                naturalPrompt && naturalQuestion == "short" -> SHORT_IMAGE_PROMPT
                naturalPrompt -> NATURAL_IMAGE_PROMPT
                withImage -> HARDWARE_IMAGE_PROMPT
                else -> HARDWARE_PROMPT
            }
            val prompt = fixturePrompt
            val client = GenieXClient(context)
            withScreenAwake(context, turnCount) {
                val listeningStartedMs = SystemClock.elapsedRealtime()
                val resident = if (residentVision) client.bindResidentVision(prewarmRoute = route.takeIf { prewarmVision }) else null
                // Keep the service observable after the tested dialog lease closes.
                val releaseObserver = if (resident != null) client.bindResidentVision() else null
                try {
                    if (listeningMs > 0) delay(listeningMs)
                    for (turnIndex in 1..turnCount) {
                        val trace = LiveConversationTtsTrace()
                        val (genieXNpu, trialEarlySentenceLimit, allowOpeningClause) = if (integratedEarlyPlayback) {
                            withContext(Dispatchers.Main.immediate) {
                                val controller = LiveConversationModelTts(context, voiceId, allowDefaultOutput = true,
                                    preferredOutput = { null }, earlyPlaybackEnabled = true)
                                try {
                                    val activity = controller.newGenieXNpuActivity()
                                    if (voiceId != LamiSupertonicGpuBundle.MODEL_ID) checkNotNull(activity)
                                    val limit = controller.maxEarlySpeechSentences(activity)
                                    assertEquals("Integrated early playback must enable the second sentence", 2, limit)
                                    Triple(activity, limit, controller.allowsOpeningClause(activity))
                                } finally {
                                    controller.shutdown()
                                }
                            }
                        } else {
                            Triple(if (cpuOpening) LiveConversationGenieXNpu() else null, earlySentenceLimit, false)
                        }
                        val requestId = AtomicLong()
                        val run = exerciseOverlap(context, trialModel, 240_000, measureTerminalOnlyControl = !pacedOutput,
                            replyStream = replyStream, pacedOutput = pacedOutput, concurrentPrewarm = concurrentPrewarm,
                            trace = trace, reportPss = reportPss, genieXNpu = genieXNpu,
                            prepareTrackBeforePcm = integratedEarlyPlayback,
                            maxEarlySentences = trialEarlySentenceLimit, allowOpeningClause = allowOpeningClause) { _, onToken ->
                            val inputTurns = listOf(GenieXTurn("user", prompt, imagePath = image?.absolutePath))
                            val turns = if (promptGuidance) liveConversationGenieXTurns(inputTurns) else inputTurns
                            val onRequestSubmitted: (Long) -> Unit = {
                                requestId.set(it)
                                trace.mark("geniex_request", requestId = it)
                            }
                            trace.mark("fixture_inference_start")
                            suspend fun generate(): String = if (resident != null) {
                                resident.generateTraced(route, turns, onRequestSubmitted, onToken)
                            } else {
                                client.generateTraced(route, turns, onRequestSubmitted, onToken)
                            }
                            if (genieXNpu == null) generate() else genieXNpu.duringRequest { generate() }
                        }
                        val preparation = if (captureVisionPreparation) {
                            measureVisionPreparation(prewarmVision, listeningStartedMs, listeningMs,
                                run.beganNs / 1_000_000L, requestId.get())
                        } else null
                        sendReport(run, compute.value, withImage, model.id,
                            naturalQuestion = naturalQuestion.takeIf { naturalPrompt }, promptGuidance = promptGuidance,
                            concurrentPrewarm = concurrentPrewarm, residentVision = residentVision,
                            residentVoice = residentVoice, turnIndex = turnIndex, genieXNpu = genieXNpu,
                            maxEarlySentences = trialEarlySentenceLimit, allowOpeningClause = allowOpeningClause,
                            visionPreparation = preparation)
                        assertCommonResults(run)
                        if (prewarmVision && turnIndex == 1 && listeningMs > 0) {
                            assertTrue("The first turn must use the model prepared by the resident lease",
                                checkNotNull(preparation).getBoolean("prepared_model_used"))
                        }
                        if (!naturalPrompt && !promptGuidance) {
                            assertTrue("A completed sentence should enqueue before the terminal response",
                                run.firstEnqueueNs < run.terminalNs)
                        }
                    }
                } finally {
                    try {
                        resident?.close()
                        if (releaseObserver != null) withContext(NonCancellable) { delay(2_000) }
                    } finally {
                        releaseObserver?.close()
                    }
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                try {
                    sharedVoiceSession?.close()
                } finally {
                    image?.delete()
                }
            }
        }
    }

    private fun measureVisionPreparation(
        requested: Boolean,
        listeningStartedMs: Long,
        listeningMs: Long,
        turnStartedMs: Long,
        requestId: Long,
    ): JSONObject {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val command = "logcat -d -v brief -s LamiLiveTiming:D"
        val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
        val lines = ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readLines() }
        val events = lines.mapNotNull { line ->
            val match = VISION_EVENT.find(line) ?: return@mapNotNull null
            val (stage, eventId, elapsed) = match.destructured
            VisionEvent(stage, eventId.toLong(), elapsed.toLong())
        }.filter { it.elapsedMs >= listeningStartedMs }
        val started = events.firstOrNull { it.stage == "geniex_session_prepare_start" }
        val prepared = events.firstOrNull { it.stage == "geniex_session_prepared" && it.requestId == started?.requestId }
        val generation = events.filter { it.requestId == requestId }
        val openStart = generation.firstOrNull { it.stage == "geniex_session_open_start" }
        val openEnd = generation.firstOrNull { it.stage == "geniex_session_open_end" }
        return JSONObject().put("requested", requested).put("listening_ms", listeningMs)
            .put("turn_started_after_listening_ms", turnStartedMs - listeningStartedMs)
            .put("prepared_after_listening_ms", prepared?.elapsedMs?.minus(listeningStartedMs) ?: JSONObject.NULL)
            .put("prepare_duration_ms", if (prepared != null && started != null) prepared.elapsedMs - started.elapsedMs else JSONObject.NULL)
            .put("prepared_before_turn", prepared != null && prepared.elapsedMs <= turnStartedMs)
            .put("request_model_open_ms", if (openStart != null && openEnd != null) openEnd.elapsedMs - openStart.elapsedMs else JSONObject.NULL)
            .put("prepared_model_used", generation.any { it.stage == "geniex_session_prepared_used" })
            .put("resident_model_reused", generation.any { it.stage == "geniex_session_reused" })
    }

    private data class VisionEvent(val stage: String, val requestId: Long, val elapsedMs: Long)

    @Test
    fun hardwareGenieXFeedsFixedReplyForRealtimeComparison() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val comparison = args.getString("liveOverlapRealtimeComparison")
        assumeTrue("Pass -e liveOverlapRealtimeComparison with the models installed", comparison != null)
        val allowOpeningClause = comparison == "supertonic-opening-clause"
        val compareOpeningClause = allowOpeningClause || comparison == "supertonic-sentence"
        val warmCpu = args.getString("liveOverlapRealtimeWarmCpu") == "true"
        require(!warmCpu || comparison == "supertonic-two-phrases") { "CPU warm-up requires the two-phrase route" }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val voiceId = when (comparison) {
            "supertonic-opening", "supertonic-two-phrases", "supertonic-opening-clause", "supertonic-sentence" ->
                LamiSupertonicNpuBundle.MODEL_ID
            "kokoro-trained" -> "kokoro-trained-lami-shared12"
            "android-tts" -> ANDROID_VOICE_MODEL_ID
            else -> error("Unknown liveOverlapRealtimeComparison: $comparison")
        }
        val withImage = args.getString("liveOverlapImage") == "true"
        val (route, model) = withContext(Dispatchers.IO) {
            hardwareRoute(context, ComputeTarget.NPU, args.getString("liveOverlapGguf"), withImage) to
                readVoiceAuditionModels(context).single { it.id == voiceId }
        }
        assertNull(model.unavailableReason, model.unavailableReason)
        val trialModel = if (!warmCpu) model else model.copy(open = {
            val session = model.open()
            object : LamiResidentPcmSession by session {
                override suspend fun prewarm() {
                    session.prewarm()
                    val probe = LiveConversationGenieXNpu()
                    withContext(probe) {
                        session.streamReply(flow { probe.duringRequest { emit("ラミィです。") } }) {}
                    }
                    check(probe.cpuOpeningSelected) { "The discarded warm-up did not run on CPU" }
                }
            }
        })
        val image = if (withImage) withContext(Dispatchers.IO) { createTestImage(context) } else null
        val activity = when (comparison) {
            "supertonic-opening" -> LiveConversationGenieXNpu()
            "supertonic-two-phrases", "supertonic-opening-clause", "supertonic-sentence" ->
                withContext(Dispatchers.Main.immediate) {
                    val controller = LiveConversationModelTts(context, voiceId, allowDefaultOutput = true,
                        preferredOutput = { null }, earlyPlaybackEnabled = true)
                    try {
                        checkNotNull(controller.newGenieXNpuActivity())
                    } finally {
                        controller.shutdown()
                    }
                }
            else -> null
        }
        try {
            withScreenAwake(context, 1) {
                val trace = LiveConversationTtsTrace()
                val client = GenieXClient(context)
                var openingClauseReadyNs = 0L
                var firstSentenceReadyNs = 0L
                val run = exerciseOverlap(context, trialModel, 240_000L, replyStream = true, pacedOutput = true,
                    trace = trace, meterPreparedPcm = true, recordPlaybackSupply = true, genieXNpu = activity,
                    maxEarlySentences = 2, allowOpeningClause = allowOpeningClause) { _, onToken ->
                    val turn = GenieXTurn("user", if (withImage) HARDWARE_IMAGE_PROMPT else HARDWARE_PROMPT,
                        imagePath = image?.absolutePath)
                    var hardwareTokens = 0
                    suspend fun generate() {
                        trace.mark("fixture_inference_start")
                        client.generateTraced(route, listOf(turn), { trace.mark("geniex_request", requestId = it) }) {
                            // Real NPU work sets the schedule. Every voice reads the same fixed phrases.
                            hardwareTokens++
                            if (compareOpeningClause) {
                                when (hardwareTokens) {
                                    1 -> {
                                        openingClauseReadyNs = SystemClock.elapsedRealtimeNanos()
                                        trace.mark("fixture_opening_clause_ready")
                                        onToken(REALTIME_OPENING_CLAUSE + REALTIME_SECOND.take(1))
                                    }
                                    12 -> {
                                        firstSentenceReadyNs = SystemClock.elapsedRealtimeNanos()
                                        trace.mark("fixture_first_sentence_ready")
                                        onToken(REALTIME_SECOND.drop(1))
                                    }
                                    24 -> onToken(REALTIME_CLAUSE_SECOND_SENTENCE)
                                }
                            } else {
                                when (hardwareTokens) {
                                    1 -> onToken(FIXED_SHORT_REPLY)
                                    8 -> onToken(REALTIME_SECOND)
                                }
                            }
                        }
                    }
                    if (activity != null) activity.duringRequest { generate() } else generate()
                    val requiredTokens = if (compareOpeningClause) 24 else 8
                    check(hardwareTokens >= requiredTokens) { "The GenieX load did not produce $requiredTokens tokens" }
                    if (compareOpeningClause) {
                        REALTIME_OPENING_CLAUSE + REALTIME_SECOND + REALTIME_CLAUSE_SECOND_SENTENCE + REALTIME_CLAUSE_TAIL
                    } else {
                        FIXED_SHORT_REPLY + REALTIME_SECOND + REALTIME_TAIL
                    }
                }
                val openingEvents = if (compareOpeningClause) {
                    OpeningClauseTrial(openingClauseReadyNs, firstSentenceReadyNs, allowOpeningClause)
                } else null
                sendReport(run, ComputeTarget.NPU.value, withImage, voiceId, genieXNpu = activity,
                    maxEarlySentences = 2, comparison = if (warmCpu) "supertonic-two-phrases-warm-cpu" else comparison,
                    openingClauseTrial = openingEvents)
                assertCommonResults(run)
                val expected = when {
                    allowOpeningClause -> listOf(REALTIME_OPENING_CLAUSE, REALTIME_SECOND,
                        REALTIME_CLAUSE_SECOND_SENTENCE + REALTIME_CLAUSE_TAIL)
                    compareOpeningClause -> listOf(REALTIME_OPENING_CLAUSE + REALTIME_SECOND,
                        REALTIME_CLAUSE_SECOND_SENTENCE, REALTIME_CLAUSE_TAIL)
                    else -> listOf(FIXED_SHORT_REPLY, REALTIME_SECOND, REALTIME_TAIL)
                }
                assertEquals(expected, run.queued)
                if (openingEvents != null) {
                    val firstEnqueueNs = run.beganNs + run.firstEnqueueNs
                    if (allowOpeningClause) {
                        assertTrue("Opening clause must queue before the first sentence completes",
                            firstEnqueueNs in openingClauseReadyNs until firstSentenceReadyNs)
                    } else {
                        assertTrue("The sentence control must wait for the sentence ending",
                            firstEnqueueNs >= firstSentenceReadyNs)
                    }
                }
                assertEquals("Every comparison must play one complete AudioTrack", 1, run.trackTimings.size)
                assertEquals("Measured PCM must be supplied in its entirety",
                    run.pcmSamples, run.trackTimings.single().arrivals.sumOf { it.second.toLong() })
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { image?.delete() }
        }
    }

    @Test
    fun simulatedStreamStartsPcmBeforeTerminal() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val model = VoiceAuditionModel(QWEN_LAMI_GPU_VOICE_MODEL_ID, "Test voice", "", null, open = {
            object : LamiResidentPcmSession {
                override suspend fun synthesize(text: String) = floatArrayOf(0.25f)
                override suspend fun close() = Unit
            }
        })
        val run = exerciseOverlap(context, model, 10_000, replyStream = true) { firstPcm, onToken ->
            onToken("こんにちは")
            onToken("。")
            firstPcm.await()
            onToken("続きです。")
            onToken("もう少し")
            "こんにちは。続きです。もう少し"
        }
        sendReport(run, "simulated")
        assertCommonResults(run)
        assertEquals(listOf("こんにちは。", "続きです。もう少し"), run.queued)
        assertEquals(1, run.pcmRequests)
        assertTrue("First PCM should arrive while the simulated response is still streaming", run.firstPcmNs < run.terminalNs)
    }

    @Test
    fun simulatedOpeningClausePlaysBeforeSentenceCompletes() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val model = VoiceAuditionModel(LamiSupertonicNpuBundle.MODEL_ID, "Test voice", "", null, open = {
            object : LamiResidentPcmSession {
                override suspend fun synthesize(text: String) = FloatArray(2_400) { 0.25f }
                override suspend fun close() = Unit
            }
        })
        val playbackStarted = CompletableDeferred<Unit>()
        val run = exerciseOverlap(context, model, 10_000, replyStream = true, pacedOutput = true,
            maxEarlySentences = 2, allowOpeningClause = true,
            onPlaybackStarted = { playbackStarted.complete(Unit) }) { _, onToken ->
            onToken(REALTIME_OPENING_CLAUSE)
            onToken(REALTIME_SECOND.take(1))
            playbackStarted.await()
            onToken(REALTIME_SECOND.drop(1))
            REALTIME_OPENING_CLAUSE + REALTIME_SECOND + REALTIME_CLAUSE_TAIL
        }
        sendReport(run, "simulated-opening-clause")
        assertCommonResults(run)
        assertEquals(listOf(REALTIME_OPENING_CLAUSE, REALTIME_SECOND, REALTIME_CLAUSE_TAIL), run.queued)
        val playbackNs = run.trackTimings.single().beganNs - run.beganNs
        assertTrue("The AudioTrack must start before the first full sentence arrives", playbackNs < run.lastDeltaNs)
    }

    @Suppress("DEPRECATION")
    private suspend fun <T> withScreenAwake(context: Context, turnCount: Int, block: suspend () -> T): T {
        val power = context.getSystemService(PowerManager::class.java)
        val lock = power.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "LAMI:LiveSpeechOverlap")
        lock.acquire(turnCount * 5 * 60_000L)
        return try {
            block()
        } finally {
            if (lock.isHeld) lock.release()
        }
    }

    private suspend fun hardwareRoute(
        context: Context,
        compute: ComputeTarget,
        filename: String?,
        withImage: Boolean,
    ): GenieXRoute {
        val caps = readGenieXDeviceCapabilities(context)
        check(when (compute) {
            ComputeTarget.NPU -> caps.npu
            ComputeTarget.GPU -> caps.gpu
            ComputeTarget.CPU -> caps.cpu
        }) { "The GenieX ${compute.value} route is unavailable on this device" }
        val root = context.filesDir.resolve("local_models/geniex").canonicalFile
        val settings = SettingsPreferences(context)
        val model = if (filename != null) {
            require(filename == File(filename).name && isGgufModelName(filename) &&
                !filename.endsWith(".mmproj.gguf", ignoreCase = true)) {
                "liveOverlapGguf must name a GGUF language model in the app's local_models/geniex directory"
            }
            val file = root.resolve(filename).canonicalFile
            require(file.parentFile == root && file.isFile && file.canRead()) { "GGUF file not found in $root" }
            val canRequestNpu = GgufModelPolicy.requireUsableModel(file, compute)
            val registered = if (withImage) settings.genieXModelsFlow.first().values
                .firstOrNull { it.modelFile.canonicalFile == file && it.imageInputSupported } else null
            val explicit = registered ?: GenieXModel(file.name, file.path, canRequestNpu)
            if (withImage && registered == null) pairKnownProjector(explicit) else explicit
        } else {
            val selection = settings.genieXModelSelectionFlow.first()
            val legacy = if (compute == ComputeTarget.NPU) selection.legacyNpu else selection.legacyGeneric
            checkNotNull(selection.shared ?: legacy) {
                "Select a GenieX model in the app or pass -e liveOverlapGguf <filename>"
            }.also {
                val file = it.modelFile.canonicalFile
                require(file.toPath().startsWith(root.toPath()) && file.isFile && file.canRead()) {
                    "The selected GenieX model is missing from $root"
                }
                require(compute != ComputeTarget.NPU || it.canRequestNpu) {
                    "The selected GenieX model is not registered for NPU inference"
                }
            }
        }
        require(!withImage || model.imageInputSupported) {
            "Register an image-capable projector for the selected GenieX GGUF"
        }
        return GenieXRoute(model, compute)
    }

    private suspend fun pairKnownProjector(model: GenieXModel): GenieXModel {
        val pair = GenieXModelPair.entries.firstOrNull { model.modelFile.nameWithoutExtension == it.modelSha256 }
            ?: return model
        val root = model.modelFile.parentFile ?: return model
        val legacy = pair.projectorIn(root)
        val paired = root.resolve("${pair.modelSha256}-${pair.projectorSha256}.mmproj.gguf")
        val file = listOf(legacy, paired).firstOrNull { it.isFile && it.length() == pair.projectorBytes }
            ?: return model
        val caps = GgufModelPolicy.inspectProjector(file)?.takeIf { it.supportsImage } ?: return model
        if (file == legacy) return model.copy(projectorName = file.name)
        return model.copy(projectorName = file.name,
            projector = GenieXProjector(pair.projectorSha256, pair.projectorBytes, caps.supportsImage, caps.supportsAudio))
    }

    private fun createTestImage(context: Context): File {
        val directory = context.filesDir.resolve("chat_attachments")
        check(directory.isDirectory || directory.mkdirs()) { "Could not create the test attachment directory" }
        val file = File.createTempFile("live-overlap-", ".jpg", directory)
        val bitmap = Bitmap.createBitmap(384, 256, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            paint.color = Color.RED
            canvas.drawCircle(108f, 128f, 64f, paint)
            paint.color = Color.BLUE
            canvas.drawRect(218f, 64f, 346f, 192f, paint)
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
            return file
        } catch (failure: Throwable) {
            file.delete()
            throw failure
        } finally {
            bitmap.recycle()
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun exerciseOverlap(
        context: Context,
        model: VoiceAuditionModel,
        timeoutMs: Long,
        measureTerminalOnlyControl: Boolean = false,
        replyStream: Boolean = false,
        pacedOutput: Boolean = false,
        concurrentPrewarm: Boolean = false,
        trace: LiveConversationTtsTrace? = null,
        reportPss: Boolean = false,
        meterPreparedPcm: Boolean = false,
        recordPlaybackSupply: Boolean = false,
        prepareTrackBeforePcm: Boolean = false,
        genieXNpu: LiveConversationGenieXNpu? = null,
        maxEarlySentences: Int = 1,
        allowOpeningClause: Boolean = false,
        onPlaybackStarted: (() -> Unit)? = null,
        generate: suspend (CompletableDeferred<Long>, onToken: (String) -> Unit) -> String,
    ): OverlapRun {
        val audible = InstrumentationRegistry.getArguments().getString("liveOverlapSpeaker") == "true"
        val speaker = if (audible) {
            check(pacedOutput) { "The speaker check needs paced playback" }
            val audio = context.getSystemService(AudioManager::class.java)
            check(!audio.isStreamMute(AudioManager.STREAM_MUSIC) && audio.getStreamVolume(AudioManager.STREAM_MUSIC) > 0) {
                "Unmute the device media volume before the speaker check"
            }
            checkNotNull(audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }) { "Built-in speaker is unavailable" }
        } else null
        val firstPcm = CompletableDeferred<Long>()
        val firstPreparedPcm = AtomicLong()
        val lastPreparedPcm = AtomicLong()
        val controlPcm = CompletableDeferred<Long>()
        val playingControl = AtomicBoolean(false)
        val localReady = CompletableDeferred<Boolean>()
        val warmDoneNs = AtomicLong()
        val fallbackUsed = AtomicBoolean(false)
        val pcmRequests = AtomicInteger()
        val pcmChunks = AtomicInteger()
        val pcmSamples = AtomicLong()
        val timings = CopyOnWriteArrayList<TrackTiming>()
        val capturedPcm = CopyOnWriteArrayList<FloatArray>()
        val measuredModel = if (meterPreparedPcm) model.copy(open = {
            val active = model.open()
            object : LamiResidentPcmSession by active {
                override suspend fun stream(text: String, emit: suspend (FloatArray) -> Unit) {
                    active.stream(text) { samples ->
                        markPrepared(samples)
                        emit(samples)
                    }
                }

                override suspend fun streamReply(phrases: Flow<String>, emit: suspend (FloatArray) -> Unit) {
                    active.streamReply(phrases) { samples ->
                        markPrepared(samples)
                        emit(samples)
                    }
                }

                private fun markPrepared(samples: FloatArray) {
                    if (samples.isEmpty()) return
                    val timestamp = SystemClock.elapsedRealtimeNanos()
                    firstPreparedPcm.compareAndSet(0L, timestamp)
                    lastPreparedPcm.set(timestamp)
                }
            }
        }) else model
        val engine = LamiChatModelVoiceEngine(
            context = context,
            modelId = model.id,
            fallback = {
                fallbackUsed.set(true)
                SilentVoice
            },
            resolveModel = { measuredModel },
            keepResident = true,
            playPcm = { chunks, started ->
                if (onPlaybackStarted != null) {
                    started.invokeOnCompletion { failure -> if (failure == null) onPlaybackStarted() }
                }
                var hasPcm = false
                val arrivals = mutableListOf<Pair<Long, Int>>()
                val observe: (FloatArray) -> Unit = { chunk ->
                    if (chunk.isNotEmpty()) {
                        val timestamp = SystemClock.elapsedRealtimeNanos()
                        if (!hasPcm) {
                            hasPcm = true
                            if (playingControl.get()) controlPcm.complete(timestamp)
                            else firstPcm.complete(timestamp)
                        }
                        pcmChunks.incrementAndGet()
                        pcmSamples.addAndGet(chunk.size.toLong())
                        if (pacedOutput) arrivals += timestamp to chunk.size
                        if (!playingControl.get()) capturedPcm += chunk.copyOf()
                    }
                }
                if (pacedOutput) coroutineScope {
                    var drainedNs = -1L
                    var underruns = 0
                    var underrunsBeforeDrain: Int? = null
                    var outputType: Int? = null
                    var trackForMeter: AudioTrack? = null
                    // A rendezvous forwarder also observes receives performed through select.
                    val metered = produce<FloatArray>(capacity = Channel.RENDEZVOUS) {
                        for (chunk in chunks) { observe(chunk); send(chunk) }
                        if (recordPlaybackSupply) underrunsBeforeDrain = trackForMeter?.underrunCount
                    }
                    playVoicePcm(metered, started, output = speaker,
                        onTrackReady = { track ->
                            if (recordPlaybackSupply) trackForMeter = track
                            val gain = if (audible) SPEAKER_TEST_GAIN else 0f
                            check(track.setVolume(gain) == AudioTrack.SUCCESS) { "Could not set test playback gain" }
                        }, onTrackDrained = { track ->
                            drainedNs = SystemClock.elapsedRealtimeNanos()
                            underruns = track.underrunCount
                            outputType = track.routedDevice?.type
                        },
                        prepareTrackBeforePcm = prepareTrackBeforePcm,
                    )
                    if (drainedNs >= 0L) {
                        val began = started.await() * 1_000_000L
                        var cursor = began
                        var maxSupplyGap = 0L
                        for ((readyNs, samples) in arrivals) {
                            maxSupplyGap = maxOf(maxSupplyGap, readyNs - cursor)
                            cursor = maxOf(cursor, readyNs) + samples * 1_000_000_000L / LamiPcmContract.SAMPLE_RATE
                        }
                        timings += TrackTiming(began, drainedNs, maxSupplyGap, underruns, outputType,
                            underrunsBeforeDrain, if (recordPlaybackSupply) arrivals.toList() else emptyList())
                    }
                } else {
                    for (chunk in chunks) {
                        observe(chunk)
                        if (hasPcm) started.complete(SystemClock.elapsedRealtime())
                    }
                }
                if (hasPcm) pcmRequests.incrementAndGet()
            },
            onLocalVoiceAvailable = {
                if (warmDoneNs.compareAndSet(0L, SystemClock.elapsedRealtimeNanos())) {
                    trace?.mark("fixture_voice_prewarmed")
                }
                localReady.complete(it)
            },
        )
        try {
            return withContext(Dispatchers.Main.immediate) {
                withTimeout(timeoutMs) {
                    val beforePrewarmPss = if (reportPss) processPssKiB() else null
                    val warmStart = SystemClock.elapsedRealtimeNanos()
                    engine.prewarm()
                    if (!concurrentPrewarm) check(localReady.await()) { "The local speech model could not be prewarmed" }
                    val beforeInferencePss = if (reportPss) processPssKiB() else null
                    val start = if (concurrentPrewarm) warmStart else SystemClock.elapsedRealtimeNanos()
                    trace?.mark("fixture_turn_started")
                    val partial = StringBuilder()
                    val speech = LiveConversationSpeechChunks(maxEarlySentences, allowOpeningClause = allowOpeningClause)
                    val queued = mutableListOf<String>()
                    val phrases = if (replyStream) Channel<String>(capacity = maxEarlySentences + 1) else null
                    var firstEnqueue = -1L
                    val enqueue: (String) -> Unit = { text ->
                        if (firstEnqueue < 0L) {
                            firstEnqueue = SystemClock.elapsedRealtimeNanos() - start
                            trace?.mark("first_sentence_queued")
                        }
                        queued += text
                        if (queued.size == 2) trace?.mark("second_speech_piece_queued")
                        if (phrases == null) {
                            engine.speakQueued(text)
                        } else {
                            check(phrases.trySend(text).isSuccess)
                            if (queued.size == 1) engine.speakStream(phrases, trace, genieXNpu)
                        }
                    }
                    var tokenCount = 0
                    var firstDelta = -1L
                    var lastDelta = -1L
                    val answer = generate(firstPcm) { token ->
                        lastDelta = SystemClock.elapsedRealtimeNanos() - start
                        if (tokenCount++ == 0) {
                            firstDelta = lastDelta
                            trace?.mark("inference_first_token")
                        }
                        speech.onPartial(partial.append(token).toString(), enqueue)
                    }
                    val terminal = SystemClock.elapsedRealtimeNanos() - start
                    trace?.mark("inference_finished")
                    speech.finish(answer, enqueue)
                    phrases?.close()
                    engine.isSpeaking.first { !it }
                    if (audible) {
                        check(timings.size == 1 && timings.single().outputType == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                            "Playback did not drain on the built-in speaker"
                        }
                    }
                    check(localReady.await()) { "The local speech model could not be prewarmed" }
                    val pcm16Hash = withContext(Dispatchers.Default) { pcm16Sha256(capturedPcm) }
                    if (model.id == LamiSupertonicGpuBundle.MODEL_ID &&
                        InstrumentationRegistry.getArguments().getString("liveOverlapSavePcm") == "true") {
                        withContext(Dispatchers.IO) {
                            val folder = context.filesDir.resolve("diagnostics/light5-gpu/live-${start / 1_000_000L}")
                            check(folder.mkdirs())
                            java.io.DataOutputStream(folder.resolve("reply.f32le").outputStream().buffered()).use { output ->
                                for (block in capturedPcm) for (value in block) {
                                    output.writeInt(Integer.reverseBytes(value.toRawBits()))
                                }
                            }
                            folder.resolve("reply.json").writeText(JSONObject()
                                .put("sample_rate", LamiPcmContract.SAMPLE_RATE).put("began_elapsed_ms", start / 1_000_000L)
                                .put("answer", answer).put("queued_speech", JSONArray(queued))
                                .put("pcm16_sha256", pcm16Hash).toString(2))
                            InstrumentationRegistry.getInstrumentation().sendStatus(0,
                                Bundle().apply { putString("light5_gpu_audio", folder.absolutePath) })
                        }
                    }
                    val overlapRun = OverlapRun(
                        warmNs = warmDoneNs.get() - warmStart,
                        firstEnqueueNs = firstEnqueue,
                        firstPcmNs = if (firstPcm.isCompleted) firstPcm.await() - start else -1,
                        firstPreparedPcmNs = firstPreparedPcm.get().takeIf { it != 0L }?.minus(start) ?: -1,
                        lastPreparedPcmNs = lastPreparedPcm.get().takeIf { it != 0L }?.minus(start) ?: -1,
                        terminalNs = terminal,
                        firstDeltaNs = firstDelta,
                        lastDeltaNs = lastDelta,
                        tokenCount = tokenCount,
                        queued = queued.toList(),
                        answer = answer,
                        pcmRequests = pcmRequests.get(),
                        pcmChunks = pcmChunks.get(),
                        pcmSamples = pcmSamples.get(),
                        pcm16Hash = pcm16Hash,
                        fallbackUsed = fallbackUsed.get(),
                        replyStream = replyStream,
                        trackTimings = timings.toList(),
                        beganNs = start,
                        beforePrewarmPssKiB = beforePrewarmPss,
                        beforeInferencePssKiB = beforeInferencePss,
                        afterPlaybackPssKiB = if (reportPss) processPssKiB() else null,
                    )
                    val controlText = queued.firstOrNull()
                    if (measureTerminalOnlyControl && controlText != null && !overlapRun.fallbackUsed) {
                        playingControl.set(true)
                        val controlFirstPcm = withTimeoutOrNull(30_000) {
                            val controlStart = SystemClock.elapsedRealtimeNanos()
                            engine.speakQueued(controlText)
                            val latency = controlPcm.await() - controlStart
                            engine.isSpeaking.first { !it }
                            latency
                        }
                        overlapRun.copy(terminalOnlyControlNs = controlFirstPcm)
                    } else {
                        overlapRun
                    }
                }
            }
        } finally {
            withContext(NonCancellable) { withTimeout(20_000) { engine.shutdownAndAwait() } }
        }
    }

    private fun assertCommonResults(run: OverlapRun) {
        assertTrue("The stream must deliver deltas", run.tokenCount > 0)
        assertTrue("At least one utterance must be submitted", run.firstEnqueueNs >= 0)
        assertTrue("The muted sink must receive local PCM", run.firstPcmNs >= run.firstEnqueueNs &&
            run.pcmChunks > 0 && run.pcmSamples > 0)
        assertFalse("The test must synthesize without an Android TTS fallback", run.fallbackUsed)
        assertEquals(if (run.replyStream) 1 else run.queued.size, run.pcmRequests)
        assertTrue("The audio queue must cover the fixture reply",
            sanitizeAssistantTextForTts(run.answer).filterNot(Char::isWhitespace) ==
                run.queued.joinToString("").filterNot(Char::isWhitespace))
    }

    private fun sendReport(
        run: OverlapRun,
        compute: String,
        withImage: Boolean = false,
        voice: String? = null,
        naturalQuestion: String? = null,
        promptGuidance: Boolean = false,
        concurrentPrewarm: Boolean = false,
        residentVision: Boolean = false,
        residentVoice: Boolean = false,
        turnIndex: Int = 1,
        waveformPolicy: String? = null,
        supertonic: SupertonicOptions? = null,
        genieXNpu: LiveConversationGenieXNpu? = null,
        maxEarlySentences: Int = 1,
        comparison: String? = null,
        openingClauseTrial: OpeningClauseTrial? = null,
        allowOpeningClause: Boolean? = null,
        visionPreparation: JSONObject? = null,
    ) {
        val trackTimings = run.trackTimings
        val report = JSONObject()
            .put("geniex_compute", compute)
            .put("image_input", withImage)
            .put("voice", voice ?: JSONObject.NULL)
            .put("natural_prompt", naturalQuestion != null)
            .put("natural_question", naturalQuestion ?: JSONObject.NULL)
            .put("prompt_guidance", promptGuidance)
            .put("concurrent_prewarm", concurrentPrewarm)
            .put("resident_vision", residentVision)
            .put("resident_voice", residentVoice)
            .put("turn", turnIndex)
            .put("reply_stream", run.replyStream)
            .put("qwen_prewarm_ms", run.warmNs / 1_000_000.0)
            .put("first_enqueue_ms", run.firstEnqueueNs.takeIf { it >= 0 }?.div(1_000_000.0) ?: JSONObject.NULL)
            .put("first_pcm_ms", run.firstPcmNs.takeIf { it >= 0 }?.div(1_000_000.0) ?: JSONObject.NULL)
            .put("llm_first_delta_ms", run.firstDeltaNs.takeIf { it >= 0 }?.div(1_000_000.0) ?: JSONObject.NULL)
            .put("llm_last_delta_ms", run.lastDeltaNs.takeIf { it >= 0 }?.div(1_000_000.0) ?: JSONObject.NULL)
            .put("llm_terminal_ms", run.terminalNs / 1_000_000.0)
            .put("enqueue_lead_ms", run.firstEnqueueNs.takeIf { it >= 0 }?.let {
                (run.terminalNs - it) / 1_000_000.0
            } ?: JSONObject.NULL)
            .put("pcm_before_terminal", run.firstPcmNs in 0 until run.terminalNs)
            .put("pcm_before_last_delta", run.firstPcmNs in 0 until run.lastDeltaNs)
            .put("warm_control_first_utterance_ms", run.terminalOnlyControlNs?.div(1_000_000.0) ?: JSONObject.NULL)
            .put("estimated_terminal_only_first_pcm_ms", run.terminalOnlyControlNs?.let {
                (run.terminalNs + it) / 1_000_000.0
            } ?: JSONObject.NULL)
            .put("llm_delta_count", run.tokenCount)
            .put("first_enqueued_chars", run.queued.firstOrNull()?.length ?: JSONObject.NULL)
            .put("utterance_count", run.queued.size)
            .put("pcm_request_count", run.pcmRequests)
            .put("pcm_chunk_count", run.pcmChunks)
            .put("pcm_sample_count", run.pcmSamples)
            .put("pcm16_sha256", run.pcm16Hash)
            .put("queued_speech_sha256", MessageDigest.getInstance("SHA-256")
                .digest(run.queued.joinToString("\u0000").toByteArray()).toHexString())
            .put("audio_track_count", if (trackTimings.isEmpty()) JSONObject.NULL else trackTimings.size)
            .put("first_audio_track_start_ms", trackTimings.firstOrNull()?.let {
                (it.beganNs - run.beganNs) / 1_000_000.0
            } ?: JSONObject.NULL)
            .put("last_audio_track_drain_ms", trackTimings.lastOrNull()?.let {
                (it.drainedNs - run.beganNs) / 1_000_000.0
            } ?: JSONObject.NULL)
            .put("audio_track_underruns", if (trackTimings.isEmpty()) JSONObject.NULL else trackTimings.sumOf { it.underruns })
            .put("max_inter_track_gap_ms", trackTimings.zipWithNext().maxOfOrNull { (previous, next) ->
                (next.beganNs - previous.drainedNs).coerceAtLeast(0L) / 1_000_000.0
            } ?: JSONObject.NULL)
            .put("estimated_max_pcm_supply_gap_ms", trackTimings.maxOfOrNull {
                it.maxSupplyGapNs / 1_000_000.0
            } ?: JSONObject.NULL)
            .put("fallback_used", run.fallbackUsed)
        if (InstrumentationRegistry.getArguments().getString("liveOverlapSpeaker") == "true") {
            report.put("speaker_gain", SPEAKER_TEST_GAIN.toDouble())
                .put("audio_output_type", trackTimings.single().outputType)
        }
        if (genieXNpu != null) {
            report.put("supertonic_cpu_opening_selected", genieXNpu.cpuOpeningSelected)
                .put("supertonic_cpu_second_phrase_selected", genieXNpu.cpuSecondPhraseSelected)
                .put("max_early_sentences", maxEarlySentences)
                .put("spoken_answer_sha256", MessageDigest.getInstance("SHA-256")
                    .digest(sanitizeAssistantTextForTts(run.answer).filterNot(Char::isWhitespace).toByteArray())
                    .toHexString())
        }
        if (waveformPolicy != null) report.put("waveform_policy", waveformPolicy)
        supertonic?.let { reportSupertonicOptions(report, it) }
        if (waveformPolicy != null || supertonic != null || comparison != null) {
            report.put("first_prepared_pcm_ms", run.firstPreparedPcmNs.takeIf { it >= 0 }?.div(1_000_000.0) ?: JSONObject.NULL)
                .put("last_prepared_pcm_ms", run.lastPreparedPcmNs.takeIf { it >= 0 }?.div(1_000_000.0) ?: JSONObject.NULL)
        }
        if (comparison != null) {
            val track = trackTimings.single()
            val enqueued = run.beganNs + run.firstEnqueueNs
            report.put("comparison", comparison)
                .put("pcm_sample_rate", LamiPcmContract.SAMPLE_RATE)
                .put("audio_underruns_before_drain", track.underrunsBeforeDrain ?: JSONObject.NULL)
                .put("pcm_supply_chunks", JSONArray().apply {
                    for ((timestamp, samples) in track.arrivals) {
                        put(JSONArray().put((timestamp - enqueued) / 1_000_000.0).put(samples))
                    }
                })
        }
        allowOpeningClause?.let { report.put("opening_clause_enabled", it) }
        visionPreparation?.let { report.put("vision_preparation", it) }
        openingClauseTrial?.let { trial ->
            report.put("opening_clause_enabled", trial.enabled)
                .put("eligible_opening_clause_ms", (trial.openingClauseReadyNs - run.beganNs) / 1_000_000.0)
                .put("first_sentence_ready_ms", (trial.firstSentenceReadyNs - run.beganNs) / 1_000_000.0)
                .put("queued_speech", JSONArray(run.queued))
        }
        if (withImage) {
            val first = run.queued.firstOrNull().orEmpty()
            report.put("fixture_mentions_red", "赤" in run.answer)
                .put("fixture_mentions_blue", "青" in run.answer)
                .put("fixture_mentions_circle", "円" in run.answer || "丸" in run.answer)
                .put("fixture_mentions_rectangle", "四角" in run.answer || "長方形" in run.answer)
                .put("opener_mentions_fixture", listOf("赤", "青", "円", "丸", "四角", "長方形", "図形").any { it in first })
        }
        if (run.beforePrewarmPssKiB != null) {
            report.put("app_pss_before_prewarm_kib", run.beforePrewarmPssKiB)
                .put("app_pss_before_inference_kib", run.beforeInferencePssKiB)
                .put("app_pss_after_playback_kib", run.afterPlaybackPssKiB)
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(0,
            Bundle().apply { putString("live_overlap", report.toString()) })
    }

    private data class OverlapRun(
        val warmNs: Long,
        val firstEnqueueNs: Long,
        val firstPcmNs: Long,
        val firstPreparedPcmNs: Long,
        val lastPreparedPcmNs: Long,
        val terminalNs: Long,
        val firstDeltaNs: Long,
        val lastDeltaNs: Long,
        val tokenCount: Int,
        val queued: List<String>,
        val answer: String,
        val pcmRequests: Int,
        val pcmChunks: Int,
        val pcmSamples: Long,
        val pcm16Hash: String,
        val fallbackUsed: Boolean,
        val replyStream: Boolean,
        val trackTimings: List<TrackTiming>,
        val beganNs: Long,
        val beforePrewarmPssKiB: Int?,
        val beforeInferencePssKiB: Int?,
        val afterPlaybackPssKiB: Int?,
        val terminalOnlyControlNs: Long? = null,
    )

    private data class TrackTiming(
        val beganNs: Long, val drainedNs: Long, val maxSupplyGapNs: Long, val underruns: Int, val outputType: Int?,
        val underrunsBeforeDrain: Int?, val arrivals: List<Pair<Long, Int>>,
    )

    private data class OpeningClauseTrial(
        val openingClauseReadyNs: Long,
        val firstSentenceReadyNs: Long,
        val enabled: Boolean,
    )

    private data class SupertonicOptions(
        val threads: Int,
        val vocoderFrames: Int?,
        val vocoderTailFrames: Int?,
        val profileStages: Boolean,
        val gpu: Boolean,
    )

    private fun supertonicOptions(args: Bundle) = SupertonicOptions(
        threads = args.getString("liveOverlapSupertonicThreads")?.toInt() ?: 4,
        vocoderFrames = args.getString("liveOverlapSupertonicVocoderFrames")?.toInt(),
        vocoderTailFrames = args.getString("liveOverlapSupertonicVocoderTailFrames")?.toInt(),
        profileStages = args.getString("liveOverlapSupertonicProfileStages") == "true",
        gpu = args.getString("liveOverlapVoice") == LamiSupertonicGpuBundle.MODEL_ID,
    )

    private fun supertonicModel(context: Context, options: SupertonicOptions): VoiceAuditionModel =
        supertonicAuditionModels(context, numThreads = options.threads, vocoderFrames = options.vocoderFrames,
            vocoderTailFrames = options.vocoderTailFrames, profileStages = options.profileStages)
            .single { it.id == if (options.gpu) LamiSupertonicGpuBundle.MODEL_ID else SUPERTONIC_LIGHT5 }

    private fun reportSupertonicOptions(report: JSONObject, options: SupertonicOptions) {
        val available = LamiSupertonicStreamingRuntime.available
        report.put("supertonic_threads", options.threads)
            .put("supertonic_vocoder_frames", options.vocoderFrames ?: JSONObject.NULL)
            .put("supertonic_vocoder_tail_frames", options.vocoderTailFrames ?: JSONObject.NULL)
            .put("supertonic_native_streaming_available", available)
            .put("supertonic_native_streaming", available && options.vocoderFrames != 0)
    }

    private fun processPssKiB(): Int = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }.totalPss

    private fun pcm16Sha256(chunks: List<FloatArray>): String {
        val bytes = ByteBuffer.allocate(16_384).order(ByteOrder.LITTLE_ENDIAN)
        val digest = MessageDigest.getInstance("SHA-256")
        for (chunk in chunks) {
            for (sample in chunk) {
                if (!bytes.hasRemaining()) {
                    digest.update(bytes.array(), 0, bytes.position())
                    bytes.clear()
                }
                bytes.putShort((sample * Short.MAX_VALUE).toInt().toShort())
            }
        }
        digest.update(bytes.array(), 0, bytes.position())
        return digest.digest().toHexString()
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
        val VISION_EVENT = Regex(
            """(geniex_session_(?:prepare_start|prepared(?:_used)?|open_start|open_end|reused)) request_id=(\d+) elapsed_ms=(\d+)""",
        )
        const val SPEAKER_TEST_GAIN = 0.35f
        const val SUPERTONIC_LIGHT5 = "supertonic3-light5"
        const val SUPERTONIC_MAX_PCM_DELTA = 1e-5f
        const val SUPERTONIC_LONG_CLAUSE = "窓から入るやわらかな光で白い机の上に並んだ赤い丸と青い四角の色がくっきり見えています。"
        const val FIXED_SHORT_REPLY = "こんにちは。"
        const val REALTIME_SECOND = "赤い丸が見えます。"
        const val REALTIME_OPENING_CLAUSE = "画面の左には、"
        const val REALTIME_CLAUSE_SECOND_SENTENCE = "右側には青い四角があります。"
        const val REALTIME_CLAUSE_TAIL = "背景は白く、二つの図形は横に並んでいます。"
        const val REALTIME_TAIL = "右側には青い四角があります。背景は白く、二つの図形は横に並んでいます。"
        const val FIXED_REPLY_OPENING = "画面の左側には赤い丸が大きく写っていて、右側には青い四角が見えています。"
        const val FIXED_REPLY_TAIL = "背景は白く、どちらの図形も中心に近い高さに並んでいます。" +
            "赤い丸は輪郭がなめらかで、青い四角は四つの角がはっきりしています。" +
            "二つの図形は離れているので、色と形の違いを見分けやすいです。"
        const val NATURAL_IMAGE_PROMPT = "カメラに何が映っていますか。色や位置も詳しく教えてください。"
        const val SHORT_IMAGE_PROMPT = "カメラには何が映っていますか。"
        const val HARDWARE_PROMPT = "最初に「こんにちは。」と書いてください。そのあと、朝の散歩の楽しさを日本語の短い文で五文続けてください。" +
            "見出しや箇条書きや引用符は付けず、すべての文を「。」で終えてください。"
        const val HARDWARE_IMAGE_PROMPT = "最初に「こんにちは。」と書いてください。そのあと、画像に見える色、形、位置を短い日本語の文で説明し、" +
            "感想を二文続けてください。見出しや箇条書きや引用符は付けず、すべての文を「。」で終えてください。"
    }
}
