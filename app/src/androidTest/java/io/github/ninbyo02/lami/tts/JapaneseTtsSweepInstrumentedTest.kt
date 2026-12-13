package io.github.ninbyo02.lami.tts

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.genieXNpuActivity
import io.github.ninbyo02.lami.ui.screens.home.sanitizeAssistantTextForTts
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

internal fun mergeTtsSweepPcm(parts: Collection<FloatArray>): FloatArray {
    val result = FloatArray(parts.sumOf(FloatArray::size))
    var cursor = 0
    for (part in parts) { part.copyInto(result, cursor); cursor += part.size }
    return result
}

internal fun ttsSweepPcmSha(samples: FloatArray): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val bytes = ByteBuffer.allocate(24_000 * 4).order(ByteOrder.LITTLE_ENDIAN)
    for (sample in samples) {
        if (bytes.remaining() < 4) { digest.update(bytes.array(), 0, bytes.position()); bytes.clear() }
        bytes.putFloat(sample)
    }
    digest.update(bytes.array(), 0, bytes.position())
    return digest.digest().toHexString()
}

internal fun writeTtsSweepWav(file: File, samples: FloatArray) {
    check(samples.isNotEmpty() && samples.all { it.isFinite() && it in -1f..1f })
    file.parentFile?.mkdirs()
    val rate = LamiPcmContract.SAMPLE_RATE
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".encodeToByteArray()).putInt(samples.size * 2 + 36).put("WAVEfmt ".encodeToByteArray())
        .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2)
        .putShort(2).putShort(16).put("data".encodeToByteArray()).putInt(samples.size * 2)
    file.outputStream().use { output ->
        output.write(header.array())
        val buffer = ByteBuffer.allocate(rate * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in samples) {
            if (buffer.remaining() < 2) { output.write(buffer.array(), 0, buffer.position()); buffer.clear() }
            buffer.putShort((sample * Short.MAX_VALUE).toInt().toShort())
        }
        output.write(buffer.array(), 0, buffer.position())
    }
}

/** Opt-in finite corpus audit. The three providers use the installed model files read-only. */
class JapaneseTtsSweepInstrumentedTest {
    private data class Case(val id: String, val term: String, val style: String, val target: String, val reading: String, val text: String)
    private data class Prepared(val pcm: ChatReplyPcm, val blocks: List<FloatArray>)

    @Test fun synthesizeEveryCorpusCondition() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e ttsSweep true", args.getString("ttsSweep") == "true")
        val backend = args.getString("ttsSweepBackend") ?: "cpu"
        require(backend in listOf("cpu", "npu", "android"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val directory = context.filesDir.resolve("diagnostics/tts-sweep-$backend-${System.currentTimeMillis()}")
        check(directory.mkdirs())
        instrumentation.sendStatus(0, Bundle().apply { putString("tts_sweep_directory", directory.path) })
        fun decode(text: String) = text.replace("\\n", "\n").replace("\\t", "\t").replace("\\\\", "\\")
        val prefixes = args.getString("ttsSweepCasePrefixes")?.split(',')?.filter(String::isNotBlank).orEmpty()
        val casesAsset = args.getString("ttsSweepCasesAsset") ?: "tts/cases.tsv"
        require(casesAsset in listOf("tts/cases.tsv", "tts/unidic-cases.tsv", "tts/gloom-context-cases.tsv", "tts/calendar-cases.tsv"))
        val useUniDic = args.getString("ttsSweepUniDic") != "false"
        val generationSteps = args.getString("ttsSweepGenerationSteps")?.toInt()?.also { require(it in 5..10) }
        val allCases = instrumentation.context.assets.open(casesAsset).bufferedReader().use { it.readLines() }
            .drop(1).filter(String::isNotBlank).map { line -> line.split('\t').map(::decode).let {
                Case(it[0], it[1], it[2], it[3], it[4], it[5])
            } }
        val cases = allCases.filter { case -> prefixes.isEmpty() || prefixes.any(case.id::startsWith) }
        check(cases.isNotEmpty())
        if (args.getString("ttsSweepPlanOnly") == "true") {
            if (backend != "android") withContext(Dispatchers.IO) { LamiPostalPronunciation.prepare() }
            val plans = cases.map { case ->
                val clean = sanitizeAssistantTextForTts(case.text, preserveLayout = true)
                val speech = ChatReplyPacing.retainLayout(clean, if (clean.isBlank()) "" else SpeechTextBuilder.build(clean))
                val plan = if (backend == "android") listOf(speech) else LamiSupertonicJapaneseText.split(speech)
                JSONObject().put("id", case.id).put("source", case.text).put("plan", JSONArray(plan)).also { row ->
                    if (backend != "android") row.put("native_inputs", JSONArray(plan.map {
                        LamiSupertonicJapaneseText.nativeInput(it, useUniDic)
                    }))
                }
            }
            directory.resolve("report.json").writeText(JSONObject().put("plan_only", true).put("cases", JSONArray(plans)).toString(2))
            instrumentation.sendStatus(0, Bundle().apply { putString("tts_sweep_report", JSONObject().put("directory", directory.path)
                .put("cases", plans.size).put("plan_only", true).toString()) })
            return@runBlocking
        }
        val foreground = QwenBenchmarkForeground.launch(context)
        val rows = JSONArray()
        val failures = mutableListOf<String>()
        val phraseCache = linkedMapOf<String, Prepared>()
        val planCache = mutableMapOf<List<String>, JSONObject>()
        var model: LamiResidentPcmSession? = null
        try {
            withTimeout(600_000) {
                val options = withContext(Dispatchers.IO) {
                    if (backend == "android") androidAuditionModels(context) else supertonicAuditionModels(context,
                        normalChatPlayback = true, useUniDic = useUniDic, generationStepsOverride = generationSteps)
                }
                val id = when (backend) {
                    "cpu" -> LamiSupertonicNpuBundle.CPU_MODEL_ID
                    "npu" -> LamiSupertonicNpuBundle.MODEL_ID
                    else -> ANDROID_VOICE_MODEL_ID
                }
                val option = options.single { it.id == id }
                check(option.unavailableReason == null) { option.unavailableReason.orEmpty() }
                val active = withContext(Dispatchers.Main) { option.open() }
                model = active
                active.prewarm()
                suspend fun reference(phrases: List<String>): Pair<FloatArray, JSONArray> {
                    val blocks = mutableListOf<FloatArray>()
                    val segments = JSONArray()
                    var frames = 0
                    var quiet = 0
                    var pending = 0
                    var hasSpeech = false
                    var example = false
                    var comma = false
                    for (phrase in phrases) {
                        if (ChatReplyPacing.isComma(phrase)) { comma = true; continue }
                        if (phrase.isBlank()) { pending = (pending + ChatReplyPacing.breakCount(phrase)).coerceAtMost(2); continue }
                        val prepared = phraseCache[phrase] ?: run {
                            val raw = mutableListOf<FloatArray>()
                            active.stream(phrase) { raw += it.copyOf() }
                            val pcm = ChatReplyPacing.prepare(phrase, raw)
                            val value = Prepared(pcm, pcm.blocks().toList())
                            val key = MessageDigest.getInstance("SHA-256").digest(phrase.encodeToByteArray()).toHexString().take(20)
                            writeTtsSweepWav(directory.resolve("phrases/$key-raw.wav"), mergeTtsSweepPcm(raw))
                            writeTtsSweepWav(directory.resolve("phrases/$key.wav"), mergeTtsSweepPcm(value.blocks))
                            phraseCache[phrase] = value
                            value
                        }
                        val padding = ChatReplyPacing.additionalSilenceFrames(pending, quiet, hasSpeech, example, comma)
                        if (padding > 0) { blocks += FloatArray(padding); frames += padding }
                        val start = frames
                        blocks += prepared.blocks
                        frames += prepared.pcm.size
                        segments.put(JSONObject().put("text", phrase).put("start_frame", start).put("end_frame", frames)
                            .put("preceding_breaks", if (hasSpeech) pending else 0).put("preceding_example", hasSpeech && example)
                            .put("preceding_comma", hasSpeech && comma))
                        quiet = prepared.pcm.trailingQuietFrames()
                        pending = 0; hasSpeech = true; example = ChatReplyPacing.isExampleLabel(phrase); comma = false
                    }
                    return mergeTtsSweepPcm(blocks) to segments
                }
                for ((index, case) in cases.withIndex()) {
                    val row = JSONObject().put("id", case.id).put("term", case.term).put("style", case.style)
                        .put("target", case.target).put("reading", case.reading).put("source", case.text)
                    try {
                        val clean = sanitizeAssistantTextForTts(case.text, preserveLayout = true)
                        val speech = ChatReplyPacing.retainLayout(clean, if (clean.isBlank()) "" else SpeechTextBuilder.build(clean))
                        val plan = if (backend == "android") listOf(speech) else option.splitText(speech)
                        row.put("plan", JSONArray(plan))
                        if (backend != "android") row.put("native_inputs", JSONArray(plan.map {
                            LamiSupertonicJapaneseText.nativeInput(it, useUniDic)
                        }))
                        val previous = planCache[plan]
                        if (previous != null) {
                            for (key in listOf("wav", "samples", "clipped_samples", "peak", "pcm_sha256", "pcm_bit_exact", "segments"))
                                if (previous.has(key)) row.put(key, previous.get(key))
                            row.put("same_plan_as", previous.getString("id"))
                        } else {
                            val actual: FloatArray
                            if (backend == "android") {
                                actual = active.synthesize(speech)
                            } else {
                                val captured = mutableListOf<FloatArray>()
                                suspend fun render() = active.streamReply(plan.asFlow()) { captured += it.copyOf() }
                                if (backend == "cpu") genieXNpuActivity.during(ComputeTarget.NPU) { render() } else render()
                                actual = mergeTtsSweepPcm(captured)
                                val (expected, segments) = reference(plan)
                                row.put("pcm_bit_exact", actual.contentEquals(expected)).put("segments", segments)
                                if (!actual.contentEquals(expected)) failures += "${case.id}: PCM order/content mismatch"
                            }
                            check(actual.isNotEmpty() && actual.all { it.isFinite() && it in -1f..1f })
                            val clipped = actual.count { kotlin.math.abs(it) >= 32767f / 32768f }
                            if (backend != "android" && clipped > 0) failures += "${case.id}: $clipped clipped samples"
                            val name = "cases/${case.id}.wav"
                            writeTtsSweepWav(directory.resolve(name), actual)
                            row.put("wav", name).put("samples", actual.size).put("clipped_samples", clipped)
                                .put("peak", actual.maxOf { kotlin.math.abs(it) }.toDouble()).put("pcm_sha256", ttsSweepPcmSha(actual))
                            planCache[plan] = row
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        row.put("error", error.toString()); failures += "${case.id}: $error"
                    }
                    rows.put(row)
                    if ((index + 1) % 12 == 0 || index == cases.lastIndex) {
                        instrumentation.sendStatus(0, Bundle().apply { putString("tts_sweep_progress", "$backend ${index + 1}/${cases.size}; failures=${failures.size}") })
                    }
                }
            }
        } finally {
            withContext(NonCancellable) { withTimeout(20_000) { model?.close() } }
            foreground.close()
            val report = JSONObject().put("directory", directory.path).put("backend", backend).put("cases", rows)
                .put("source_cases", cases.size).put("unique_plans", planCache.size).put("unique_phrases", phraseCache.size)
                .put("failures", JSONArray(failures)).put("unidic", useUniDic && backend != "android")
                .put("generation_steps_override", generationSteps ?: JSONObject.NULL)
                .put("scope", "Synthetic finite corpus synthesis; no AudioTrack playback or LLM timing")
            directory.resolve("report.json").writeText(report.toString(2))
            instrumentation.sendStatus(0, Bundle().apply { putString("tts_sweep_report", JSONObject().put("directory", directory.path)
                .put("backend", backend).put("cases", rows.length()).put("failures", failures.size).toString()) })
        }
        assertTrue("Corpus failures: ${failures.take(10)}; see ${directory.path}", failures.isEmpty())
    }
}
