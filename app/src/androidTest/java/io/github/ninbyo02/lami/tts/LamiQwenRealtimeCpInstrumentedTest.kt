package io.github.ninbyo02.lami.tts

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.pytorch.executorch.Tensor

/** Diagnostic comparison with frozen PC inputs; cross-architecture equality is measured, not assumed. */
class LamiQwenRealtimeCpInstrumentedTest {
    @Test
    fun recordsTeacherForcedCodePredictorAndHeadDifferences() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e qwenCpParity true with staged first-frame fixtures",
            args.getString("qwenCpParity") == "true")
        val context = instrumentation.targetContext
        val directory = context.filesDir.resolve("diagnostics/qwen-realtime").apply { mkdirs() }
        val fixture = args.getString("qwenCpFixture")?.let(::File)
            ?: directory.resolve("cp-hello-fixture")
        val reportFile = directory.resolve("cp-first-frame-comparison.json")
        val report = JSONObject().put("completed", false)
            .put("scope", "Diagnostic teacher-forced CP and same-input head comparison; no perceptual or EOS acceptance")
            .put("reference", "PC x86-64 Q4/native output").put("candidate", "Android ARM64 Q4/native")
        try {
            withTimeout(180_000L) {
                withContext(Dispatchers.IO) {
                    val manifest = JSONObject(fixture.resolve("manifest.json").readText())
                    val metadata = manifest.getJSONObject("files")
                    fun floats(name: String): FloatArray {
                        val bytes = fixture.resolve(name).readBytes()
                        require(bytes.size == metadata.getJSONObject(name).getInt("bytes"))
                        require(sha256(bytes) == metadata.getJSONObject(name).getString("sha256"))
                        return FloatArray(bytes.size / 4).also {
                            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it)
                        }.also { require(it.all(Float::isFinite)) }
                    }
                    val inputs = floats("inputs.f32")
                    val expected = floats("expected-outputs.f32")
                    val headExpected = floats("cp-head-logits.f32")
                    val mainExpected = floats("main-head-logits.f32")
                    val mainHidden = floats("first-main-hidden.f32")
                    require(inputs.size == 16 * 1024 && expected.size == inputs.size)
                    require(headExpected.size == 15 * 2048 && mainExpected.size == 3072)
                    val root = context.filesDir.canonicalFile.resolve("local_models/tts_audition/qwen3")
                    val voice = LamiQwenBundleContract.read(root.resolve("lami-cute"))
                    val assets = LamiQwenRealtimeAssets.read(voice.root,
                        root.resolve(LamiQwenRealtimeAssets.DIRECTORY_NAME))
                    val checkActive: suspend () -> Unit = { currentCoroutineContext().ensureActive() }
                    assets.verify(checkActive)
                    val output = FloatArray(expected.size)
                    val allowed = (0 until 2048).toSet()
                    val expectedCodes = manifest.getJSONArray("first_frame_codes")
                    val rawSampler = LamiVoiceCodecSampler(42L)
                    val rawCodes = JSONArray().put(rawSampler.choose(mainExpected, allowed))
                    for (group in 0 until 15) {
                        rawCodes.put(rawSampler.choose(headExpected.copyOfRange(group * 2048, (group + 1) * 2048), allowed))
                    }
                    report.put("pc_logits_java_sampler_codes", rawCodes)
                        .put("all_pc_logits_java_sampler_codes_equal", (0 until 16).all {
                            rawCodes.getInt(it) == expectedCodes.getInt(it)
                        })
                    val serialSampler = LamiVoiceCodecSampler(42L)
                    val actualSampler = LamiVoiceCodecSampler(42L)
                    val mainScores = LamiVoiceMatrixKernels.logits(map(voice.root.resolve("main.head.f32")), mainHidden, 3072)
                    val mainCode = serialSampler.choose(mainScores, allowed)
                    val actualMainCode = actualSampler.choose(mainScores, allowed)
                    report.put("main_head_same_input", compare(mainExpected, mainScores))
                        .put("main_code_android_from_pc_hidden", mainCode)
                        .put("main_code_pc", expectedCodes.getInt(0))
                        .put("main_code_equal", mainCode == expectedCodes.getInt(0))
                        .put("fixture_manifest", manifest)
                    val stage = LamiQwenRealtimePredictorStage.open(assets.predictor, voice.manifest)
                    val rows = JSONArray()
                    report.put("steps", rows)
                    try {
                        stage.reset()
                        for (position in 0 until 16) {
                            checkActive()
                            val actual = if (position == 15) {
                                stage.lastStep(inputs.copyOfRange(position * 1024, (position + 1) * 1024),
                                    position, checkActive)
                            } else {
                                stage.step(inputs.copyOfRange(position * 1024, (position + 1) * 1024),
                                    position, checkActive)
                            }
                            actual.copyInto(output, position * 1024)
                            val reference = expected.copyOfRange(position * 1024, (position + 1) * 1024)
                            val row = compare(reference, actual).put("position", position)
                            if (position >= 1) {
                                val group = position - 1
                                val source = map(voice.root.resolve("cp.head.$group.f32"))
                                val packed = Tensor.allocateFloatBuffer(2048 * 1024)
                                LamiVoiceMatrixKernels.pack4(source, packed, 2048)
                                val referenceParallel = stage.scorePackedHead(packed, reference)
                                val actualParallel = stage.scorePackedHead(packed, actual)
                                val referenceScores = referenceParallel ?: LamiVoiceMatrixKernels.logitsPacked4(packed, reference, 2048)
                                val actualScores = actualParallel ?: LamiVoiceMatrixKernels.logitsPacked4(packed, actual, 2048)
                                row.put("parallel_head_available", referenceParallel != null && actualParallel != null)
                                val pcScores = headExpected.copyOfRange(group * 2048, (group + 1) * 2048)
                                val referenceCode = serialSampler.choose(referenceScores, allowed)
                                val actualCode = actualSampler.choose(actualScores, allowed)
                                row.put("head_same_input", compare(pcScores, referenceScores))
                                    .put("head_actual_cp", compare(pcScores, actualScores))
                                    .put("sample_pc", expectedCodes.getInt(position))
                                    .put("sample_android_pc_hidden", referenceCode)
                                    .put("sample_android_actual_cp", actualCode)
                                    .put("sample_same_input_equal", referenceCode == expectedCodes.getInt(position))
                                    .put("sample_actual_equal", actualCode == expectedCodes.getInt(position))
                            }
                            rows.put(row)
                        }
                        report.put("predictor_after", JSONObject(stage.diagnostics()))
                    } finally {
                        stage.close()
                    }
                    val bytes = ByteBuffer.allocate(output.size * 4).order(ByteOrder.LITTLE_ENDIAN)
                    bytes.asFloatBuffer().put(output)
                    directory.resolve("cp-first-frame-android-outputs.f32").writeBytes(bytes.array())
                    report.put("outputs_sha256", sha256(bytes.array()))
                        .put("all_hidden_bit_exact", (0 until rows.length()).all { rows.getJSONObject(it).getBoolean("bit_exact") })
                        .put("hidden_max_abs", (0 until rows.length()).maxOf { rows.getJSONObject(it).getDouble("max_abs") })
                        .put("all_head_same_input_codes_equal", mainCode == expectedCodes.getInt(0) &&
                            (1 until rows.length()).all { rows.getJSONObject(it).getBoolean("sample_same_input_equal") })
                        .put("all_actual_codes_equal", actualMainCode == expectedCodes.getInt(0) &&
                            (1 until rows.length()).all { rows.getJSONObject(it).getBoolean("sample_actual_equal") })
                    val statistics = report.getJSONObject("predictor_after")
                    require(statistics.getString("kernel") == "q4_k")
                    require(statistics.getInt("cache_hits") == 35 && statistics.getInt("quantization_calls") == 0)
                }
            }
            report.put("completed", true)
        } catch (failure: Throwable) {
            report.put("failure", failure.javaClass.name + ": " + failure.message.orEmpty())
            throw failure
        } finally {
            reportFile.writeText(report.toString(2) + "\n")
            instrumentation.sendStatus(0, Bundle().apply {
                putString("qwen_cp_comparison_report", reportFile.path)
                putString("qwen_cp_comparison", report.toString())
            })
        }
        Unit
    }

    private fun map(file: File): FloatBuffer = RandomAccessFile(file, "r").use {
        it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length())
            .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
    }

    private fun compare(expected: FloatArray, actual: FloatArray): JSONObject {
        require(expected.size == actual.size && expected.all(Float::isFinite) && actual.all(Float::isFinite))
        var maximum = 0.0
        var sum = 0.0
        var dot = 0.0
        var left = 0.0
        var right = 0.0
        var bits = true
        for (index in expected.indices) {
            val a = expected[index].toDouble()
            val b = actual[index].toDouble()
            val delta = a - b
            maximum = maxOf(maximum, abs(delta))
            sum += delta * delta
            dot += a * b
            left += a * a
            right += b * b
            bits = bits && expected[index].toRawBits() == actual[index].toRawBits()
        }
        return JSONObject().put("bit_exact", bits).put("max_abs", maximum)
            .put("rms", sqrt(sum / expected.size))
            .put("cosine", if (left == 0.0 && right == 0.0) 1.0 else if (left == 0.0 || right == 0.0) 0.0 else dot / sqrt(left * right))
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
