package io.github.ninbyo02.lami.tts

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.genieXNpuActivity
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LamiSupertonicNpuInstrumentedTest {
    @Test
    fun ordinaryChatWarmupPreservesCpuReplyPcm() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Pass -e supertonicChatWarmupParity true",
            InstrumentationRegistry.getArguments().getString("supertonicChatWarmupParity") == "true")
        val context = instrumentation.targetContext
        val foreground = QwenBenchmarkForeground.launch(context)
        try {
            withAwakeDevice(context, 60_000) {
                val plain = supertonicAuditionModels(context).single { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }
                val warmed = supertonicAuditionModels(context, normalChatPlayback = true)
                    .single { it.id == LamiSupertonicNpuBundle.MODEL_ID }
                val phrases = listOf("こんにちは。", "歴史と科学についてお話しします。")
                    .flatMap(plain.splitText)
                val reference = plain.open().let { session ->
                    try {
                        session.prewarm()
                        phrases.flatMap { phrase ->
                            val raw = capturePcm { session.stream(phrase, it) }
                            ChatReplyPcm.prepare(listOf(raw), trailingPauseMillis = 160).blocks().toList()
                        }.fold(FloatArray(0)) { all, next -> all + next }
                    } finally {
                        withContext(NonCancellable) { session.close() }
                    }
                }
                val presentation = ChatReplyAudioPresentation(-1L) {}
                val session = warmed.open()
                try {
                    session.prewarm()
                    val actual = withContext(presentation) {
                        genieXNpuActivity.during(ComputeTarget.NPU) {
                            capturePcm { session.streamReply(kotlinx.coroutines.flow.flow { phrases.forEach { emit(it) } }, it) }
                        }
                    }
                    assertTrue("Silent warmup must preserve every speech sample", reference.contentEquals(actual))
                    assertEquals(650L, presentation.startupReserveMillis)
                    assertTrue(presentation.followingPhraseReady.isCompleted)
                    val singlePresentation = ChatReplyAudioPresentation(-1L) {}
                    val single = withContext(singlePresentation) {
                        genieXNpuActivity.during(ComputeTarget.NPU) {
                            capturePcm { session.streamReply(kotlinx.coroutines.flow.flowOf(phrases.first()), it) }
                        }
                    }
                    assertTrue(single.contentEquals(reference.copyOf(single.size)))
                    assertTrue("A complete short reply must release its startup wait", singlePresentation.followingPhraseReady.isCompleted)
                    instrumentation.sendStatus(0, Bundle().apply {
                        putString("supertonic_chat_warmup", JSONObject().put("cpu_pcm_bit_exact", true)
                            .put("complete_short_reply_ready", true)
                            .put("startup_reserve_ms", presentation.startupReserveMillis).put("samples", actual.size).toString())
                    })
                } finally {
                    withContext(NonCancellable) { session.close() }
                }
            }
        } finally {
            foreground.close()
        }
    }

    @Test
    fun pronunciationOverridesMatchKanaReferences() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e supertonicPronunciation true", args.getString("supertonicPronunciation") == "true")
        val context = instrumentation.targetContext
        val directory = context.filesDir.resolve("diagnostics/supertonic-pronunciation-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        val rows = JSONArray()
        val spoken = JSONArray()
        val cases = if (args.getString("supertonicPronunciationSet") == "example-pause") linkedMapOf(
            "label" to ("例：文章を要約します。" to "れい、文章をようやくします。"),
            "label-ascii" to ("例:映画や音楽など。" to "れい、えいがやおんがくなど。"),
            "parenthetical" to ("（例：文章の作成、要約、翻訳、アイデア出しなど）" to "（れい、文章の作成、ようやく、翻訳、アイデア出しなど）"),
            "combined" to ("例：歴史や科学の話をします。" to "れい、れきしやかがくの話をします。"),
        ) else if (args.getString("supertonicPronunciationSet") == "summary") linkedMapOf(
            "summary" to ("要約" to "ようやく"),
            "summary-period" to ("要約。" to "ようやく。"),
            "summary-context" to ("文章を要約します。" to "文章をようやくします。"),
            "summary-list" to ("（例：文章の作成、要約、翻訳、アイデア出しなど）" to "（れい、文章の作成、ようやく、翻訳、アイデア出しなど）"),
            "combined" to ("文章の作成、要約、翻訳をお手伝いします。" to "文章の作成、ようやく、翻訳をお手伝いします。"),
        ) else if (args.getString("supertonicPronunciationSet") == "conversation") linkedMapOf(
            "gladly" to ("喜んで。" to "よろこんで。"),
            "movie" to ("映画。" to "えいが。"),
            "music" to ("音楽。" to "おんがく。"),
            "gladly-context" to ("はい、喜んでお話し相手になりますよ" to "はい、よろこんでお話し相手になりますよ"),
            "movie-context" to ("映画のお話をしましょう。" to "えいがのお話をしましょう。"),
            "music-context" to ("音楽のお話をしましょう。" to "おんがくのお話をしましょう。"),
            "hobby-list" to ("興味のある趣味（読書、映画、音楽、ゲームなど）" to "興味のある趣味（読書、えいが、おんがく、ゲームなど）"),
            "combined" to ("喜んで、映画や音楽のお話をします。" to "よろこんで、えいがやおんがくのお話をします。"),
        ) else linkedMapOf(
            "history" to ("歴史。" to "れきし。"),
            "science" to ("科学。" to "かがく。"),
            "history-context" to ("歴史についてお話しします。" to "れきしについてお話しします。"),
            "science-context" to ("科学についてお話しします。" to "かがくについてお話しします。"),
            "combined" to ("歴史と科学についてお話しします。" to "れきしとかがくについてお話しします。"),
        )
        fun savePcm(name: String, samples: FloatArray) {
            val pcm = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            samples.forEach { pcm.putShort((it * Short.MAX_VALUE).toInt().toShort()) }
            val rate = LamiPcmContract.SAMPLE_RATE
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".encodeToByteArray()).putInt(pcm.capacity() + 36).put("WAVEfmt ".encodeToByteArray())
                .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2)
                .putShort(2).putShort(16).put("data".encodeToByteArray()).putInt(pcm.capacity())
            directory.resolve(name).outputStream().use { it.write(header.array()); it.write(pcm.array()) }
        }
        val foreground = QwenBenchmarkForeground.launch(context)
        try {
            withAwakeDevice(context, 120_000L) {
                val models = withContext(Dispatchers.IO) { supertonicAuditionModels(context) }
                val speaker = if (args.getString("supertonicPronunciationAudible") == "true") {
                    context.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                        .first { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                } else null
                for (id in listOf(LamiSupertonicNpuBundle.CPU_MODEL_ID, LamiSupertonicNpuBundle.MODEL_ID)) {
                    val model = models.single { it.id == id }
                    check(model.unavailableReason == null) { "$id: ${model.unavailableReason}" }
                    val backend = if (id == LamiSupertonicNpuBundle.CPU_MODEL_ID) "cpu" else "npu"
                    val session = model.open()
                    try {
                        session.prewarm()
                        for ((name, texts) in cases) {
                            val (written, kana) = texts
                            val kanaPhrases = model.splitText(kana)
                            assertEquals(kanaPhrases, model.splitText(written))
                            // The raw spelling bypasses the app frontend solely for the baseline.
                            val baseline = capturePcm { session.stream(written, it) }
                            val expected = capturePcm { emit -> kanaPhrases.forEach { session.stream(it, emit) } }
                            val actual = capturePcm { emit ->
                                for (phrase in model.splitText(written)) session.stream(phrase, emit)
                            }
                            assertTrue("$backend $name must synthesize the explicit kana reading", actual.contentEquals(expected))
                            savePcm("$backend-$name-before.wav", baseline)
                            savePcm("$backend-$name-after.wav", actual)
                            rows.put(JSONObject().put("backend", backend).put("case", name)
                                .put("written", written).put("spoken", kana).put("kana_reference_bit_exact", true)
                                .put("samples", actual.size).put("baseline_samples", baseline.size))
                        }
                        val preview = measure(session, model.splitText(cases.getValue("combined").first), speaker)
                        preview.writeWav(directory.resolve("$backend-played.wav"))
                        spoken.put(preview.report(0, NativeEvents(emptyList(), emptyList())).put("backend", backend))
                    } finally {
                        withContext(NonCancellable) { session.close() }
                    }
                }
            }
        } finally {
            foreground.close()
        }
        val result = JSONObject().put("directory", directory.path).put("cases", rows)
            .put("playback", spoken).put("audible", args.getString("supertonicPronunciationAudible") == "true")
        directory.resolve("report.json").writeText(result.toString(2))
        instrumentation.sendStatus(0, Bundle().apply { putString("supertonic_pronunciation", result.toString()) })
    }

    @Test
    fun shortCpuOpeningPreservesMixedPcmAndClearsOnCancellation() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Pass -e supertonicCpuOpeningParity true with the Light5 NPU model installed",
            InstrumentationRegistry.getArguments().getString("supertonicCpuOpeningParity") == "true")
        val context = instrumentation.targetContext
        withAwakeDevice(context, 90_000L) {
            val models = withContext(Dispatchers.IO) { supertonicAuditionModels(context, profileStages = true) }
            val cpu = models.single { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }
            val npu = models.single { it.id == LamiSupertonicNpuBundle.MODEL_ID }
            check(cpu.unavailableReason == null && npu.unavailableReason == null)
            val opening = fixtures.getValue("short")
            val second = "赤い丸が見えます。"
            val tail = "ラミィがお手伝いします。"
            val longOpening = "窓の左に赤い丸と青い四角が並んでいます。"
            val (cpuOpening, cpuSecond) = cpu.open().let { session ->
                try {
                    session.prewarm()
                    capturePcm { session.stream(opening, it) } to capturePcm { session.stream(second, it) }
                } finally {
                    withContext(NonCancellable) { session.close() }
                }
            }

            val session = npu.open()
            val marker = "cpu-opening ${UUID.randomUUID()}"
            try {
                session.prewarm()
                val npuTail = capturePcm { session.stream(tail, it) }
                val npuOpening = capturePcm { session.stream(opening, it) }
                val npuLongOpening = capturePcm { session.stream(longOpening, it) }

                val activity = LiveConversationGenieXNpu()
                Log.i(TAG, "begin $marker mixed")
                val mixed = try {
                    withContext(activity) {
                        capturePcm { emit ->
                            session.streamReply(flow {
                                activity.duringRequest { emit(opening) }
                                emit(tail)
                            }, emit)
                        }
                    }
                } finally {
                    Log.i(TAG, "end $marker mixed")
                }
                assertTrue("The first short piece must choose CPU", activity.cpuOpeningSelected)
                assertFalse("NPU request leaked after the first piece", activity.isActive)
                assertTrue("Mixed PCM must equal CPU opening followed by NPU tail", mixed.contentEquals(cpuOpening + npuTail))
                val proof = nativeEvents(readTrace(), "$marker mixed")
                assertTrue("Expected one completed NPU tail, got ${proof.backend}",
                    proof.backend.singleOrNull()?.startsWith("backend=npu ") == true)

                val twoPhrases = LiveConversationGenieXNpu(useCpuForSecondShortPhrase = true)
                val twoPhrasesPcm = withContext(twoPhrases) {
                    capturePcm { emit ->
                        session.streamReply(flow {
                            twoPhrases.duringRequest {
                                emit(opening)
                                emit(second)
                            }
                            emit(tail)
                        }, emit)
                    }
                }
                assertTrue("The second short piece must choose CPU during the request", twoPhrases.cpuSecondPhraseSelected)
                assertFalse("The overlapping request must end before the tail", twoPhrases.isActive)
                assertTrue("The two CPU pieces and NPU tail must keep their PCM in order",
                    twoPhrasesPcm.contentEquals(cpuOpening + cpuSecond + npuTail))

                val longActivity = LiveConversationGenieXNpu()
                val longOutput = withContext(longActivity) {
                    capturePcm { emit ->
                        session.streamReply(flow { longActivity.duringRequest { emit(longOpening) } }, emit)
                    }
                }
                assertFalse("A long opening must stay on NPU", longActivity.cpuOpeningSelected)
                assertTrue("Long opening changed PCM", longOutput.contentEquals(npuLongOpening))

                val interrupted = LiveConversationGenieXNpu()
                val stop = CancellationException("fixture stop after first CPU PCM")
                try {
                    withContext(interrupted) {
                        session.streamReply(flow { interrupted.duringRequest { emit(opening) } }) {
                            session.cancel()
                            throw stop
                        }
                    }
                    error("The fixture did not interrupt playback")
                } catch (failure: CancellationException) {
                    if (failure !== stop) throw failure
                }
                assertTrue("Cancelled piece did not select CPU", interrupted.cpuOpeningSelected)
                assertFalse("Cancellation left the old request active", interrupted.isActive)
                val restarted = withContext(LiveConversationGenieXNpu()) {
                    capturePcm { session.streamReply(flowOf(opening), it) }
                }
                assertTrue("Restart must use the ordinary NPU output", restarted.contentEquals(npuOpening))
                report(JSONObject().put("experiment", "cpu_opening_parity")
                    .put("mixed_pcm_bit_exact", true).put("long_opening_npu_bit_exact", true)
                    .put("two_cpu_pieces_npu_tail_bit_exact", true)
                    .put("restart_npu_bit_exact", true).put("cpu_opening_samples", cpuOpening.size)
                    .put("npu_tail_samples", npuTail.size).put("samples", mixed.size)
                    .put("native_backend_events", JSONArray(proof.backend)))
            } finally {
                withContext(NonCancellable) { session.close() }
            }
        }
    }

    private suspend fun capturePcm(produce: suspend (suspend (FloatArray) -> Unit) -> Unit): FloatArray {
        val chunks = mutableListOf<FloatArray>()
        produce { chunks += it }
        val result = FloatArray(chunks.sumOf { it.size })
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(result, offset)
            offset += chunk.size
        }
        return result.also(LamiPcmContract::validate)
    }

    @Test
    fun comparesSameOwnerNpuPreparation() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e supertonicNpuPrewarmCompare true with the NPU warm runtime installed",
            arguments.getString("supertonicNpuPrewarmCompare") == "true")
        check(LamiSupertonicStreamingRuntime.npuPreparationAvailable) { "Requires the Supertonic NPU warm AAR" }
        val rounds = arguments.getString("supertonicNpuPrewarmRounds")?.toInt() ?: 3
        val idleMs = arguments.getString("supertonicNpuPrewarmIdleMs")?.toLong() ?: 1_000L
        require(rounds in 1..6 && idleMs in 0L..10_000L)
        val context = instrumentation.targetContext
        val mark = UUID.randomUUID()
        withAwakeDevice(context, 50_000L * rounds) {
            var reference: FloatArray? = null
            val modes = LamiSupertonicNpuPreparation.entries
            repeat(rounds) { round ->
                val shift = round % modes.size
                for (mode in modes.drop(shift) + modes.take(shift)) {
                    val model = withContext(Dispatchers.IO) {
                        supertonicAuditionModels(context, profileStages = true, npuPreparation = mode)
                            .single { it.id == LamiSupertonicNpuBundle.MODEL_ID }
                    }
                    check(model.unavailableReason == null) { requireNotNull(model.unavailableReason) }
                    val session = model.open()
                    try {
                        val name = mode.name.lowercase()
                        val prepareMarker = "$mark $round $name prepare"
                        val playbackMarker = "$mark $round $name playback"
                        val started = SystemClock.elapsedRealtime()
                        Log.i(TAG, "begin $prepareMarker")
                        try {
                            session.prewarm()
                        } finally {
                            Log.i(TAG, "end $prepareMarker")
                        }
                        val preparationMs = SystemClock.elapsedRealtime() - started
                        delay(idleMs)
                        Log.i(TAG, "begin $playbackMarker")
                        val playback = try {
                            measure(session, model.splitText(fixtures.getValue("short")), output = null)
                        } finally {
                            Log.i(TAG, "end $playbackMarker")
                        }
                        val trace = readTrace()
                        val preparation = nativeEvents(trace, prepareMarker)
                        val synthesis = nativeEvents(trace, playbackMarker)
                        val baseline = reference ?: playback.samples.also { reference = it }
                        val sameAudio = baseline.contentEquals(playback.samples)
                        report(playback.report(preparationMs, synthesis)
                            .put("fixture", "short").put("experiment", "npu_prewarm").put("mode", name)
                            .put("round", round + 1).put("idle_ms", idleMs).put("pcm_bit_exact", sameAudio)
                            .put("native_prepare_events", JSONArray(preparation.backend)))
                        assertTrue("Preparation changed the generated PCM", sameAudio)
                        val first = synthesis.backend.single()
                        val prepared = mode != LamiSupertonicNpuPreparation.NONE
                        assertTrue("Expected native NPU playback after $name, got $first", first.startsWith("backend=npu "))
                        assertTrue("Unexpected first-utterance context reuse after $name, got $first",
                            "warm=${if (prepared) 1 else 0} " in first)
                        assertEquals(if (prepared) 1 else 0, preparation.backend.size)
                        if (prepared) {
                            val proof = preparation.backend.single()
                            assertTrue("Native preparation did not complete: $proof", "prepare mode=$name status=ready" in proof)
                        }
                    } finally {
                        withContext(NonCancellable) { session.close() }
                    }
                }
            }
        }
    }

    @Test
    fun comparesCpuAndNpuPlayback() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e supertonicNpuCompare true with the Light5 NPU model installed",
            arguments.getString("supertonicNpuCompare") == "true")
        val context = instrumentation.targetContext
        val rounds = arguments.getString("supertonicNpuRounds")?.toInt() ?: 2
        require(rounds in 1..6)
        val requested = arguments.getString("supertonicNpuFixtures")?.split(',') ?: fixtures.keys.toList()
        require(requested.isNotEmpty() && requested.distinct().size == requested.size && requested.all(fixtures::containsKey))
        val audible = arguments.getString("supertonicNpuAudible") == "true"
        val output = if (!audible) null else requireNotNull(
            context.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER },
        ) { "Device has no built-in speaker output" }
        val artifacts = if (arguments.getString("supertonicNpuSaveWav") != "true") null
            else context.filesDir.resolve("diagnostics/supertonic-npu").apply {
                check(isDirectory || mkdirs())
            }
        val modes = if (arguments.getString("supertonicNpuFirst") == "true") listOf("npu", "cpu") else listOf("cpu", "npu")
        val timeoutMs = 60_000L + 40_000L * rounds * requested.size * modes.size
        withAwakeDevice(context, timeoutMs) {
            compare(context, modes, requested, rounds, output, artifacts)
        }
    }

    @Test
    fun oversizedInputFallsBackToIdenticalCpuAudio() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Pass -e supertonicNpuFallback true with the Light5 NPU model installed",
            InstrumentationRegistry.getArguments().getString("supertonicNpuFallback") == "true")
        val context = instrumentation.targetContext
        withAwakeDevice(context, 90_000L) {
            val models = withContext(Dispatchers.IO) { supertonicAuditionModels(context, profileStages = true) }
            val marker = "${UUID.randomUUID()} oversized"
            val outputs = listOf(LamiSupertonicNpuBundle.CPU_MODEL_ID, LamiSupertonicNpuBundle.MODEL_ID).map { id ->
                val model = models.singleOrNull { it.id == id } ?: error("Voice model $id is unavailable")
                check(model.unavailableReason == null) { "$id: ${model.unavailableReason}" }
                val session = model.open()
                try {
                    session.prewarm()
                    if (id == LamiSupertonicNpuBundle.MODEL_ID) Log.i(TAG, "begin $marker")
                    // Send the full text to the native model so the app's regular sentence splitting cannot shrink it.
                    session.synthesize(OVERSIZED)
                } finally {
                    if (id == LamiSupertonicNpuBundle.MODEL_ID) Log.i(TAG, "end $marker")
                    withContext(NonCancellable) { session.close() }
                }
            }
            val proof = nativeEvents(readTrace(), marker)
            val identical = outputs[0].contentEquals(outputs[1])
            report(JSONObject().put("fixture", "forced_oversize").put("bit_identical", identical)
                .put("samples", outputs[1].size).put("native_backend_events", JSONArray(proof.backend)))
            assertTrue("Expected explicit unsupported-shape CPU fallback, got ${proof.backend}",
                proof.backend.size == 1 && proof.backend.single().startsWith("backend=cpu ") &&
                    "reason=unsupported_shape" in proof.backend.single())
            assertTrue("Fallback audio differs from the CPU reference", identical)
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun withAwakeDevice(context: Context, timeoutMs: Long, block: suspend () -> Unit) {
        val power = context.getSystemService(PowerManager::class.java)
        val wake = power.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "LAMI:SupertonicNpuComparison")
        wake.acquire(timeoutMs)
        try {
            withTimeout(timeoutMs) { block() }
        } finally {
            if (wake.isHeld) wake.release()
        }
    }

    private suspend fun compare(
        context: Context,
        modes: List<String>,
        requested: List<String>,
        rounds: Int,
        output: AudioDeviceInfo?,
        artifacts: File?,
    ) {
        val run = UUID.randomUUID().toString()
        val models = withContext(Dispatchers.IO) { supertonicAuditionModels(context, profileStages = true) }
        val selected = modes.associateWith { mode ->
            val id = if (mode == "cpu") LamiSupertonicNpuBundle.CPU_MODEL_ID else LamiSupertonicNpuBundle.MODEL_ID
            val model = models.singleOrNull { it.id == id } ?: error("Voice model $id is unavailable")
            check(model.unavailableReason == null) { "$id: ${model.unavailableReason}" }
            model
        }
        val measurements = mutableMapOf<String, Map<String, List<Measurement>>>()
        val preparationTimes = mutableMapOf<String, Long>()
        // Use one resident model at a time so its peer does not consume device memory.
        for ((mode, model) in selected) {
            val preparing = SystemClock.elapsedRealtime()
            val session = model.open()
            try {
                session.prewarm()
                preparationTimes[mode] = SystemClock.elapsedRealtime() - preparing
                measurements[mode] = requested.associateWith { fixture ->
                    val phrases = model.splitText(fixtures.getValue(fixture))
                    check(phrases.isNotEmpty())
                    List(rounds) { round ->
                        val marker = "$run $mode $fixture ${round + 1}"
                        Log.i(TAG, "begin $marker")
                        val measured = try {
                            measure(session, phrases, output)
                        } finally {
                            Log.i(TAG, "end $marker")
                        }
                        if (round == 0) artifacts?.resolve("$fixture-$mode.wav")?.let(measured::writeWav)
                        measured
                    }
                }
            } finally {
                withContext(NonCancellable) { session.close() }
            }
        }

        val trace = readTrace()
        val failures = mutableListOf<String>()
        for (fixture in requested) {
            val control = measurements.getValue("cpu").getValue(fixture)
            val candidate = measurements.getValue("npu").getValue(fixture)
            for ((index, cpu) in control.withIndex()) {
                val npu = candidate[index]
                val round = index + 1
                val cpuProof = nativeEvents(trace, "$run cpu $fixture $round")
                val npuProof = nativeEvents(trace, "$run npu $fixture $round")
                val npuRuns = npuProof.backend.count { it.startsWith("backend=npu ") }
                val cpuFallbacks = npuProof.backend.count { it.startsWith("backend=cpu ") }
                if (cpuProof.backend.any { it.startsWith("backend=npu ") }) failures += "$fixture $round ran NPU in CPU mode"
                if (npuRuns == 0) failures += "$fixture $round had no completed NPU denoising (${npuProof.backend})"
                if (npuRuns + cpuFallbacks != npu.phrases.size) {
                    failures += "$fixture $round did not account for all NPU model phrases (${npuProof.backend})"
                }
                assertEquals("CPU and NPU text chunks for $fixture", cpu.phrases, npu.phrases)
                assertEquals("CPU and NPU sample count for $fixture", cpu.samples.size, npu.samples.size)
                report(JSONObject().put("fixture", fixture).put("round", round)
                    .put("phrases", JSONArray(cpu.phrases)).put("muted", output == null)
                    .put("order", JSONArray(modes))
                    .put("cpu", cpu.report(preparationTimes.getValue("cpu"), cpuProof))
                    .put("npu", npu.report(preparationTimes.getValue("npu"), npuProof))
                    .put("pcm_comparison", compareSamples(cpu.samples, npu.samples)))
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    private suspend fun measure(
        session: LamiResidentPcmSession,
        phrases: List<String>,
        output: AudioDeviceInfo?,
    ): Measurement = coroutineScope {
        // The fixed fixtures are bounded. Avoid blocking the producer on AudioTrack when measuring generation rate.
        val chunks = Channel<FloatArray>(Channel.UNLIMITED)
        val arrivals = mutableListOf<PcmArrival>()
        val audioStarted = CompletableDeferred<Long>()
        var underruns = -1
        var outputType: Int? = null
        val started = SystemClock.elapsedRealtime()
        val synthesis = launch(Dispatchers.Default) {
            try {
                for (phrase in phrases) session.stream(phrase) { pcm ->
                    if (pcm.isNotEmpty()) {
                        arrivals += PcmArrival(SystemClock.elapsedRealtime() - started, pcm)
                        chunks.send(pcm)
                    }
                }
            } finally {
                chunks.close()
            }
        }
        withContext(Dispatchers.IO) {
            playVoicePcm(chunks, audioStarted, output,
                onTrackReady = { track -> if (output == null) check(track.setVolume(0f) == AudioTrack.SUCCESS) },
                onTrackDrained = { track ->
                    underruns = track.underrunCount
                    outputType = track.routedDevice?.type
                },
            )
        }
        val drained = SystemClock.elapsedRealtime() - started
        synthesis.join()
        check(arrivals.isNotEmpty() && audioStarted.isCompleted && underruns >= 0) { "AudioTrack did not drain" }
        if (output != null) check(outputType == output.type) { "AudioTrack did not use the built-in speaker" }
        val samples = FloatArray(arrivals.sumOf { it.samples.size })
        var offset = 0
        for ((_, chunk) in arrivals) {
            check(chunk.all { it.isFinite() && it in -1f..1f }) { "Invalid Supertonic PCM samples" }
            chunk.copyInto(samples, offset)
            offset += chunk.size
        }
        Measurement(phrases, samples, arrivals.map { it.atMs to it.samples.size },
            audioStarted.await() - started, drained, underruns, outputType)
    }

    private fun readTrace(): List<String> {
        val command = "logcat -d --pid=${Process.myPid()} -v brief -s $TAG:I $NATIVE_TAG:I $PROFILE_TAG:I"
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readLines() }
    }

    private fun nativeEvents(lines: List<String>, marker: String): NativeEvents {
        val start = lines.indexOfFirst { it.startsWith("I/$TAG") && it.endsWith("begin $marker") }
        val end = lines.indexOfFirst { it.startsWith("I/$TAG") && it.endsWith("end $marker") }
        check(start >= 0 && end > start) { "Missing Android log markers for $marker" }
        val run = lines.subList(start + 1, end)
        fun from(tag: String): List<String> = run.filter { it.startsWith("/$tag(", startIndex = 1) }
            .map { it.substringAfter("): ").trim() }
        return NativeEvents(from(NATIVE_TAG), from(PROFILE_TAG))
    }

    private fun compareSamples(cpu: FloatArray, npu: FloatArray): JSONObject {
        var peak = 0.0
        var error = 0.0
        var signal = 0.0
        var candidateSignal = 0.0
        var cross = 0.0
        for (index in cpu.indices) {
            val reference = cpu[index].toDouble()
            val candidate = npu[index].toDouble()
            val delta = reference - candidate
            peak = maxOf(peak, abs(delta))
            error += delta * delta
            signal += reference * reference
            candidateSignal += candidate * candidate
            cross += reference * candidate
        }
        check(signal > 0 && candidateSignal > 0) { "CPU and NPU must both produce non-silent PCM" }
        return JSONObject().put("max_abs_error", peak).put("rms_error", sqrt(error / cpu.size))
            .put("snr_db", if (error == 0.0) JSONObject.NULL else 10 * log10(signal / error))
            .put("normalized_dot_product", cross / sqrt(signal * candidateSignal))
    }

    private fun report(values: JSONObject) {
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
            putString("supertonic_npu_comparison", values.toString())
        })
    }

    private data class PcmArrival(val atMs: Long, val samples: FloatArray)
    private data class NativeEvents(val backend: List<String>, val stages: List<String>)

    private class Measurement(
        val phrases: List<String>,
        val samples: FloatArray,
        private val arrivals: List<Pair<Long, Int>>,
        private val playbackStartedMs: Long,
        private val playbackDrainedMs: Long,
        private val underruns: Int,
        private val outputType: Int?,
    ) {
        private fun pcm16() = ByteBuffer.allocate(samples.size * Short.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
            for (sample in samples) putShort((sample * Short.MAX_VALUE).toInt().toShort())
        }.array()

        fun report(preparationMs: Long, nativeEvents: NativeEvents): JSONObject {
            val rate = LamiPcmContract.SAMPLE_RATE
            val audioMs = samples.size * 1_000.0 / rate
            var readyAudioMs = 0.0
            var latestStartNeededMs = 0.0
            var playbackCursorMs = playbackStartedMs.toDouble()
            var maxGapMs = 0.0
            for ((atMs, count) in arrivals) {
                val chunkMs = count * 1_000.0 / rate
                latestStartNeededMs = maxOf(latestStartNeededMs, atMs - readyAudioMs)
                maxGapMs = maxOf(maxGapMs, atMs - playbackCursorMs)
                playbackCursorMs = maxOf(playbackCursorMs, atMs.toDouble()) + chunkMs
                readyAudioMs += chunkMs
            }
            return JSONObject().put("prepare_ms", preparationMs).put("first_pcm_ms", arrivals.first().first)
                .put("all_pcm_ms", arrivals.last().first).put("playback_started_ms", playbackStartedMs)
                .put("playback_drained_ms", playbackDrainedMs).put("underruns", underruns)
                .put("output_type", outputType ?: JSONObject.NULL)
                .put("pcm_chunks", arrivals.size).put("samples", samples.size).put("audio_ms", audioMs)
                .put("generation_rtf", arrivals.last().first / audioMs)
                .put("earliest_continuous_start_ms_estimate", latestStartNeededMs)
                .put("max_supply_gap_ms_estimate", maxGapMs)
                .put("pcm16_sha256", MessageDigest.getInstance("SHA-256").digest(pcm16()).toHexString())
                .put("native_backend_events", JSONArray(nativeEvents.backend))
                .put("native_stage_events", JSONArray(nativeEvents.stages))
        }

        fun writeWav(file: File) {
            val rate = LamiPcmContract.SAMPLE_RATE
            val pcm16 = pcm16()
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".encodeToByteArray()).putInt(pcm16.size + 36).put("WAVEfmt ".encodeToByteArray())
                .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * Short.SIZE_BYTES)
                .putShort(2).putShort(16).put("data".encodeToByteArray()).putInt(pcm16.size)
            file.outputStream().use { output ->
                output.write(header.array())
                output.write(pcm16)
            }
        }
    }

    private companion object {
        const val TAG = "LamiSupertonicBench"
        const val NATIVE_TAG = "LamiSupertonicNpu"
        const val PROFILE_TAG = "LamiSupertonicProfile"
        const val OVERSIZED = "こんにちは。ラミィがお手伝いします。音声認識と読み上げの動作を確認しています。" +
            "引き続き、日本語の読み上げを実機で確認します。"
        val fixtures = linkedMapOf(
            "short" to "こんにちは。",
            "clause" to "窓から入る光で白い机の上に並んだ赤い丸と青い四角がよく見えています。",
            "reply" to "こんにちは。ラミィがお手伝いします。画面の左側には大きな赤い丸があり、右側には少し小さな青い四角が見えます。" +
                "二つの図形の間には白い余白が広がっています。赤い丸が左、青い四角が右です。必要なら、色や位置をもう少し詳しく説明します。",
        )
    }
}
