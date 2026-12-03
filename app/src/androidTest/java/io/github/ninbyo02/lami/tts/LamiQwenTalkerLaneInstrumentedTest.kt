package io.github.ninbyo02.lami.tts

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.PowerManager
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LamiQwenTalkerLaneInstrumentedTest {
    @Test
    @Suppress("DEPRECATION")
    fun interleavedGpuTalkerMatchesSerialResets() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e qwenTalkerTwoLane true with the Qwen GPU bundle installed",
            args.getString("qwenTalkerTwoLane") == "true")
        assumeTrue(Build.SOC_MODEL.equals("SM8750", ignoreCase = true) && "arm64-v8a" in Build.SUPPORTED_ABIS)
        val context = instrumentation.targetContext
        val power = context.getSystemService(PowerManager::class.java)
        val wake = power.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "LAMI:QwenTalkerLaneParity")
        wake.acquire(180_000L)
        try {
            withTimeout(180_000L) {
                val report = withContext(Dispatchers.IO) { measure(context) }
                instrumentation.sendStatus(0, Bundle().apply { putString("qwen_talker_two_lane", report.toString()) })
            }
        } finally {
            if (wake.isHeld) wake.release()
        }
    }

    private suspend fun measure(context: Context): JSONObject {
        val root = context.filesDir.canonicalFile.resolve("local_models/tts_audition/qwen3")
        val voice = LamiQwenBundleContract.read(root.resolve("lami-cute"))
        val gpu = LamiQwenGpuBundle.read(root.resolve(LamiQwenGpuBundle.DIRECTORY_NAME))
        val checkActive: suspend () -> Unit = { currentCoroutineContext().ensureActive() }
        voice.verify(checkActive)
        gpu.verify(checkActive)
        val (short, long) = actualPrefillInputs(voice.root).sortedBy { it.size }
        assertTrue("The fixture must have unequal prefill lengths", short.size < long.size)
        assertTrue("The two prefills must diverge before the pivot",
            (0 until short.lastIndex).any { !short[it].contentEquals(long[it]) })

        return gpu.openTalker().use { talker ->
            val evidence = talker.hardwareEvidence
            assertTrue("The fixture must run on the fully delegated GPU Talker", "full delegation" in evidence)
            val expectedShort = serial(talker, short, checkActive)
            val expectedLong = serial(talker, long, checkActive)
            val beforeSecondLanePss = pssKiB()
            talker.reset()
            talker.resetSecondary()
            var compared = 0

            suspend fun compare(inputs: List<FloatArray>, expected: List<FloatArray>, position: Int, secondary: Boolean) {
                checkActive()
                val output = if (secondary) talker.stepSecondary(inputs[position], position)
                    else talker.step(inputs[position], position)
                val lane = if (secondary) "secondary" else "primary"
                assertEquals("$lane position $position hidden size", WIDTH, output.size)
                val same = output.indices.all { output[it].toRawBits() == expected[position][it].toRawBits() }
                assertTrue("$lane position $position hidden bits differ", same)
                compared++
            }

            val pivot = short.lastIndex
            for (position in 0 until pivot) {
                compare(short, expectedShort, position, secondary = false)
                compare(long, expectedLong, position, secondary = true)
            }

            // Restart primary while secondary is mid-prefill, then restart secondary while primary is active.
            talker.reset()
            compare(short, expectedShort, 0, secondary = false)
            compare(long, expectedLong, pivot, secondary = true)
            talker.resetSecondary()
            for (position in long.indices) {
                if (position + 1 < short.size) compare(short, expectedShort, position + 1, secondary = false)
                compare(long, expectedLong, position, secondary = true)
            }

            // A normal primary-only pass must still match after mixed dispatch.
            talker.reset()
            for (position in short.indices) compare(short, expectedShort, position, secondary = false)
            JSONObject()
                .put("fixture", "production_frontend_prefills")
                .put("short_positions", short.size).put("long_positions", long.size)
                .put("compared_positions", compared).put("compared_hidden_words", compared * WIDTH)
                .put("hidden_bit_exact", true).put("hardware_evidence", evidence)
                .put("pss_before_secondary_kib", beforeSecondLanePss).put("pss_after_secondary_kib", pssKiB())
        }
    }

    private suspend fun serial(
        talker: LamiQwenLiteRtTalker, inputs: List<FloatArray>, checkActive: suspend () -> Unit,
    ): List<FloatArray> {
        talker.reset()
        return inputs.mapIndexed { position, input -> talker.step(input, position, checkActive) }
    }

    private fun actualPrefillInputs(root: File): List<List<FloatArray>> {
        val text = root.resolve("text_frontend")
        val tokenizer = LamiQwenTokenizer.load(text)
        return RandomAccessFile(text.resolve("projected-text.f32"), "r").use { projected ->
            RandomAccessFile(root.resolve("main.embedding.f32"), "r").use { codec ->
                val frontend = LamiVoiceTextFrontend(tokenizer, { projected.floatRow(it) }, { codec.floatRow(it) })
                listOf("こんにちは。", "窓の左側に青い箱が見えます。")
                    .map { frontend.prepare(it, LamiQwenBundleContract.MAIN_CAPACITY).prefill }
            }
        }
    }

    private fun RandomAccessFile.floatRow(index: Int): FloatArray {
        val bytes = ByteArray(WIDTH * Float.SIZE_BYTES)
        seek(index.toLong() * bytes.size)
        readFully(bytes)
        return FloatArray(WIDTH).also { ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it) }
    }

    private fun pssKiB(): Int = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }.totalPss

    private companion object {
        const val WIDTH = 1024
    }
}
