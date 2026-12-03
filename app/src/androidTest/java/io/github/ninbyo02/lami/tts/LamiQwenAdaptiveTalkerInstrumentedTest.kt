package io.github.ninbyo02.lami.tts

import android.os.Bundle
import android.os.Debug
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.pytorch.executorch.EValue
import org.pytorch.executorch.Module
import org.pytorch.executorch.Tensor

/** Opt-in, device-to-device comparison; no PC hidden states are accepted as the oracle. */
class LamiQwenAdaptiveTalkerInstrumentedTest {
    @Test
    fun adaptiveCacheMatchesStockTalkerAndReplaysPrefix() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e qwenAdaptiveTalkerParity true with staged models and forced inputs",
            args.getString("qwenAdaptiveTalkerParity") == "true")
        val talkerSelector = args.getString("qwenAdaptiveTalker") ?: "full"
        require(talkerSelector == "full" || talkerSelector == "delta")
        val previousTalker = System.getProperty(LamiQwenRealtimeAssets.TALKER_PROPERTY)
        val context = instrumentation.targetContext
        val directory = context.filesDir.resolve("diagnostics/qwen-realtime").apply { mkdirs() }
        val reportFile = directory.resolve("adaptive-talker-parity.json")
        val report = JSONObject().put("passed", false).put("reference", "Android stock ExecuTorch 1.4 cache256")
            .put("candidate", "Android native adaptive64/128/256 selected-slot KV")
            .put("talker_requested_selector", talkerSelector)
            .put("absolute_tolerance", ATOL).put("relative_tolerance", RTOL)
            .put("minimum_cosine", MIN_COSINE)
        try {
            System.setProperty(LamiQwenRealtimeAssets.TALKER_PROPERTY, talkerSelector)
            withTimeout(240_000L) {
                withContext(Dispatchers.IO) {
                    val root = context.filesDir.canonicalFile.resolve("local_models/tts_audition/qwen3")
                    val voice = LamiQwenBundleContract.read(root.resolve("lami-cute"))
                    val assets = LamiQwenRealtimeAssets.read(voice.root,
                        root.resolve(LamiQwenRealtimeAssets.DIRECTORY_NAME))
                    val checkActive: suspend () -> Unit = { currentCoroutineContext().ensureActive() }
                    assets.verify(checkActive)
                    val inputFile = args.getString("qwenAdaptiveInputs")?.let(::File)
                        ?: directory.resolve("forced-inputs-144.f32")
                    val bytes = inputFile.readBytes()
                    require(bytes.size == STEPS * WIDTH * Float.SIZE_BYTES) {
                        "Expected exactly 144 x 1024 little-endian FP32 input values"
                    }
                    val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                    val inputs = List(STEPS) { FloatArray(WIDTH).also { buffer.get(it) } }
                    require(inputs.all { row -> row.all(Float::isFinite) })
                    report.put("input_path", inputFile.path).put("input_sha256", sha256(bytes))
                        .put("steps", STEPS).put("pss_before_load_kib", pssKiB())
                    measure(voice.manifest, assets, inputs, report, checkActive)
                }
            }
            report.put("passed", true)
        } catch (failure: Throwable) {
            report.put("failure_class", failure.javaClass.name).put("failure", failure.message.orEmpty())
            throw failure
        } finally {
            if (previousTalker == null) System.clearProperty(LamiQwenRealtimeAssets.TALKER_PROPERTY)
            else System.setProperty(LamiQwenRealtimeAssets.TALKER_PROPERTY, previousTalker)
            report.put("pss_final_kib", pssKiB())
            reportFile.writeText(report.toString(2) + "\n")
            instrumentation.sendStatus(0, Bundle().apply {
                putString("qwen_adaptive_talker_report", reportFile.path)
                putString("qwen_adaptive_talker_parity", report.toString())
            })
        }
        Unit
    }

    private suspend fun measure(
        manifest: JSONObject, assets: LamiQwenRealtimeAssets, inputs: List<FloatArray>,
        report: JSONObject, checkActive: suspend () -> Unit,
    ) {
        val referenceMs = JSONArray()
        val nativeMs = JSONArray()
        val rows = JSONArray()
        report.put("reference_call_ms", referenceMs).put("native_call_ms", nativeMs)
            .put("comparison", rows)
        val expected = mutableListOf<FloatArray>()
        val referenceModel = assets.referenceRoot.resolve("stateless-28-int4-cache256-et14.pte")
        val referenceIdentity = LamiQwenRealtimeAssets.TALKER_IDENTITIES.getValue(256)
        require(referenceModel.length() == referenceIdentity.first)
        verifyQwenAssets(assets.referenceRoot, mapOf(referenceModel to referenceIdentity.second), checkActive)
        report.put("reference_model", referenceModel.path).put("reference_model_sha256", referenceIdentity.second)
            .put("talker_selected_variant", assets.talkerVariant)
        val reference = StockTalker(referenceModel, manifest)
        try {
            for ((position, input) in inputs.withIndex()) {
                checkActive()
                val start = System.nanoTime()
                expected += reference.step(input, position)
                referenceMs.put((System.nanoTime() - start) / 1e6)
            }
        } finally {
            reference.close()
        }
        val headFile = assets.referenceRoot.resolve("main.head.f32")
        val headHash = manifest.getJSONObject("sha256").getString("main.head.f32")
        verifyQwenAssets(assets.referenceRoot, mapOf(headFile to headHash), checkActive)
        report.put("main_head_sha256", headHash)
        val head = RandomAccessFile(headFile, "r").use {
            require(it.length() == HEAD_ROWS.toLong() * WIDTH * Float.SIZE_BYTES)
            it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length())
                .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        }
        val talker = LamiQwenAdaptiveTalker.open(assets, manifest)
        val actual = mutableListOf<FloatArray>()
        try {
            report.put("pss_native_loaded_kib", pssKiB())
            talker.reset()
            assertTrue("A fresh session must not report prefix reuse", talker.preparePrefill(inputs.take(12)) == null)
            var bitExact = true
            var maxAbsolute = 0.0
            var minimumCosine = 1.0
            var withinTolerance = true
            var headArgmaxMatches = true
            for ((position, input) in inputs.withIndex()) {
                val start = System.nanoTime()
                val output = talker.step(input, position, checkActive)
                nativeMs.put((System.nanoTime() - start) / 1e6)
                actual += output.copyOf()
                val metrics = compare(expected[position], output)
                metrics.put("position", position)
                if (position in CHECKPOINTS) {
                    val referenceScores = LamiVoiceMatrixKernels.logits(head, expected[position], HEAD_ROWS)
                    val nativeScores = LamiVoiceMatrixKernels.logits(head, output, HEAD_ROWS)
                    val referenceArgmax = argmax(referenceScores)
                    val nativeArgmax = argmax(nativeScores)
                    headArgmaxMatches = headArgmaxMatches && referenceArgmax == nativeArgmax
                    metrics.put("head_argmax_reference", referenceArgmax)
                        .put("head_argmax_native", nativeArgmax)
                        .put("head_argmax_equal", referenceArgmax == nativeArgmax)
                        .put("head_max_abs", referenceScores.indices.maxOf {
                            abs(referenceScores[it].toDouble() - nativeScores[it].toDouble())
                        })
                }
                rows.put(metrics)
                bitExact = bitExact && metrics.getBoolean("bit_exact")
                maxAbsolute = max(maxAbsolute, metrics.getDouble("max_abs"))
                minimumCosine = minOf(minimumCosine, metrics.getDouble("cosine"))
                withinTolerance = withinTolerance && metrics.getBoolean("within_tolerance")
            }
            report.put("all_hidden_bit_exact", bitExact).put("hidden_max_abs", maxAbsolute)
                .put("hidden_min_cosine", minimumCosine).put("all_hidden_within_tolerance", withinTolerance)
                .put("all_checkpoint_head_argmax_equal", headArgmaxMatches)
            assertEquals("Both cache growth boundaries must execute", 2, talker.cacheGrowths)

            talker.reset()
            val reuse = checkNotNull(talker.preparePrefill(inputs.take(12)))
            assertEquals(9, reuse.frames)
            assertBits(actual[8], reuse.hidden, "restored prefix hidden")
            for (position in 9 until STEPS) {
                assertBits(actual[position], talker.step(inputs[position], position, checkActive),
                    "prefix replay at $position")
            }
            assertEquals(1, talker.prefixHits)
            assertEquals("Replaying the prefix must preserve both growth boundaries", 4, talker.cacheGrowths)
            report.put("prefix_replay_bit_exact", true).put("prefix_replay_steps", STEPS - 9)

            talker.reset()
            val changed = inputs.take(12).map(FloatArray::copyOf)
            changed[0][0] = Float.fromBits(changed[0][0].toRawBits() xor 1)
            assertTrue("A changed prefix bit must prevent cache reuse", talker.preparePrefill(changed) == null)
            talker.reset()
            assertTrue("A rejected prefix must not destroy the saved checkpoint",
                talker.preparePrefill(inputs.take(12)) != null)
            report.put("changed_prefix_rejected", true)

            talker.reset()
            val invalid = runCatching { talker.step(inputs[0], 1, checkActive) }.exceptionOrNull()
            assertTrue("An out-of-sequence position must be rejected", invalid is IllegalArgumentException)
            assertBits(actual[0], talker.step(inputs[0], 0, checkActive), "reset after invalid input")
            talker.reset()
            var cancellationChecks = 0
            val cancelled = runCatching {
                talker.step(inputs[0], 0) {
                    if (++cancellationChecks == 2) throw CancellationException("test cancellation after native return")
                }
            }.exceptionOrNull()
            assertTrue("Cancellation after native execution must propagate", cancelled is CancellationException)
            talker.reset()
            assertBits(actual[0], talker.step(inputs[0], 0, checkActive), "reset after cancellation")
            report.put("invalid_position_rejected", true).put("cancel_reset_bit_exact", true)
        } finally {
            talker.close()
        }
        talker.close()
        assertTrue("A closed session must reject reset", runCatching { talker.reset() }.isFailure)
        report.put("close_idempotent_and_use_after_close_rejected", true)
        if (assets.talkerVariant == "delta") {
            assertTrue("Delta Talker must preserve every hidden output bit", report.getBoolean("all_hidden_bit_exact"))
            assertTrue("Delta Talker changed a sampled head argmax", report.getBoolean("all_checkpoint_head_argmax_equal"))
        }
        assertTrue("Android hidden tolerance exceeded; see comparison rows", report.getBoolean("all_hidden_within_tolerance"))
        assertTrue("Android hidden cosine decreased; see comparison rows", report.getDouble("hidden_min_cosine") >= MIN_COSINE)
    }

    private class StockTalker(model: File, private val manifest: JSONObject) : AutoCloseable {
        private val shape = longArrayOf(28, 1, 8, 256, 128)
        private val keys = Tensor.allocateFloatBuffer(28 * 8 * 256 * 128)
        private val values = Tensor.allocateFloatBuffer(keys.capacity())
        private val k = EValue.from(Tensor.fromBlob(keys, shape))
        private val v = EValue.from(Tensor.fromBlob(values, shape))
        private val module = Module.load(model.path, Module.LOAD_MODE_MMAP, 2)
        init {
            try {
            module.loadMethod("forward")
            val zero = FloatArray(8 * 256 * 128)
            for (buffer in listOf(keys, values)) {
                buffer.clear()
                repeat(28) { buffer.put(zero) }
                buffer.rewind()
            }
            } catch (failure: Throwable) {
                runCatching { module.close() }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
        }
        fun step(hidden: FloatArray, position: Int): FloatArray {
            fun rotary(name: String): EValue {
                val row = manifest.getJSONArray(name).getJSONArray(position)
                val data = FloatArray(3 * 128) { row.getDouble(it % 128).toFloat() }
                return EValue.from(Tensor.fromBlob(data, longArrayOf(3, 1, 1, 128)))
            }
            val mask = FloatArray(256) { if (it <= position) 0f else -1e9f }
            val output = module.forward(
                EValue.from(Tensor.fromBlob(hidden, longArrayOf(1, 1, 1024))), k, v,
                rotary("rope_cos"), rotary("rope_sin"),
                EValue.from(Tensor.fromBlob(mask, longArrayOf(1, 1, 1, 256))),
                EValue.from(Tensor.fromBlob(longArrayOf(position.toLong()), longArrayOf(1))),
            )
            require(output.size == 3)
            val result = output[0].toTensor().dataAsFloatArray
            require(result.size == WIDTH && result.all(Float::isFinite))
            for ((tensor, buffer) in listOf(output[1].toTensor() to keys, output[2].toTensor() to values)) {
                buffer.clear()
                tensor.copyDataInto(buffer)
                buffer.rewind()
            }
            return result
        }
        override fun close() = module.close()
    }

    private fun compare(reference: FloatArray, candidate: FloatArray): JSONObject {
        require(reference.size == candidate.size && candidate.all(Float::isFinite))
        var maxAbs = 0.0
        var dot = 0.0
        var left = 0.0
        var right = 0.0
        var different = 0
        var within = true
        for (index in reference.indices) {
            val a = reference[index].toDouble()
            val b = candidate[index].toDouble()
            val delta = abs(a - b)
            maxAbs = max(maxAbs, delta)
            within = within && delta <= ATOL + RTOL * abs(a)
            dot += a * b
            left += a * a
            right += b * b
            if (reference[index].toRawBits() != candidate[index].toRawBits()) different++
        }
        val cosine = if (left == 0.0 || right == 0.0) {
            if (left == right) 1.0 else 0.0
        } else (dot / sqrt(left * right)).coerceIn(-1.0, 1.0)
        return JSONObject().put("max_abs", maxAbs).put("cosine", cosine)
            .put("different_words", different).put("bit_exact", different == 0)
            .put("within_tolerance", within)
    }
    private fun assertBits(expected: FloatArray, actual: FloatArray, detail: String) =
        assertTrue(detail, expected.size == actual.size &&
            expected.indices.all { expected[it].toRawBits() == actual[it].toRawBits() })
    private fun argmax(values: FloatArray): Int = values.indices.maxBy { values[it] }
    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }
    private fun pssKiB(): Int = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }.totalPss

    private companion object {
        const val WIDTH = 1024
        const val STEPS = 144
        const val HEAD_ROWS = 3072
        const val ATOL = 1e-4
        const val RTOL = 1e-4
        const val MIN_COSINE = 0.999999
        val CHECKPOINTS = setOf(0, 8, 63, 64, 127, 128, 143)
    }
}
