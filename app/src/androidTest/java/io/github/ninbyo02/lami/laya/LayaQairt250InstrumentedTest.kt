package io.github.ninbyo02.lami.laya

import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Opt-in direct JNI parity check. It does not start an Activity, bind the lighting
 * workflow, or execute a decision. Run only this class in a fresh target process.
 *
 * Arguments:
 * - layaQairt250Parity=true
 * - bundlePath: absolute directory containing router.bin and the runtime directory
 * - fixturesPath: absolute directory containing cases.json and frozen *.raw inputs
 * - tolerance: absolute logit tolerance (default 0.001)
 *
 * cases.json is an array of {name, input_prefix, expected_logits:[five numbers]}.
 * A prefix "0000" names 0000_input_ids.raw, 0000_attention_mask.raw,
 * 0000_marker_pos.raw (little-endian int32), and 0000_marker_mask.raw (five bytes).
 * Expected logits must come from this exact 2.50 context with qnn-net-run.
 */
class LayaQairt250InstrumentedTest {
    @Test
    fun frozenInputsMatchQairt250ReferenceWithoutRunningActions() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e layaQairt250Parity true",
            arguments.getString("layaQairt250Parity") == "true")
        assertEquals("This bundle is compiled for SM8750", "SM8750", Build.SOC_MODEL.uppercase())

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bundle = absoluteDirectory(arguments.getString("bundlePath")
            ?: File(context.filesDir, "laya/qairt-2.50.40.260831").absolutePath)
        val fixtures = absoluteDirectory(arguments.getString("fixturesPath")
            ?: File(bundle, "fixtures").absolutePath)
        val runtime = File(bundle, "runtime").canonicalFile
        assertTrue("Missing versioned runtime directory", runtime.isDirectory)
        val model = requiredFile(bundle, "router.bin")
        val toleranceText = arguments.getString("tolerance") ?: "0.001"
        val tolerance = toleranceText.toDoubleOrNull()
            ?: throw IllegalArgumentException("Invalid tolerance: $toleranceText")
        require(tolerance.isFinite() && tolerance >= 0.0) { "Tolerance must be finite and non-negative" }
        val cases = loadCases(fixtures)
        val runs = JSONArray()
        val report = JSONObject()
            .put("package", context.packageName)
            .put("pid", Process.myPid())
            .put("soc", Build.SOC_MODEL)
            .put("bundle", bundle.absolutePath)
            .put("context_sha256", sha256(model))
            .put("tolerance", tolerance)
            .put("case_count", cases.size)
            .put("runs", runs)
            .put("reference", "QAIRT 2.50 qnn-net-run on the same context")
            .put("actions_executed", false)
            .put("passed", false)
        val output = File(context.getExternalFilesDir(null) ?: context.filesDir,
            "laya-qairt250-parity.json")
        try {
            val before = mappedQnnLibraries()
            report.put("qnn_maps_before", JSONArray(before))
            assertTrue("QNN was already loaded; use a fresh instrumentation process: $before",
                before.isEmpty())
            val bridge = requiredFile(File(context.applicationInfo.nativeLibraryDir),
                "liblami_laya_htp_jni.so")
            report.put("bridge_sha256", sha256(bridge))
            val start = SystemClock.elapsedRealtime()
            LayaHtpSession.open(model, runtime).use { session ->
                report.put("open_ms", SystemClock.elapsedRealtime() - start)
                val mappings = mappedQnnLibraries()
                report.put("qnn_maps_during", JSONArray(mappings))
                assertBundleMappings(runtime, mappings)
                repeat(2) { round ->
                    cases.forEach { fixture ->
                        verifyCase(session, fixture, tolerance, "round_$round", runs)
                    }
                }
            }
            // Exercise close/open as well as repeated execution in one context.
            LayaHtpSession.open(model, runtime).use { session ->
                assertBundleMappings(runtime, mappedQnnLibraries())
                verifyCase(session, cases.first(), tolerance, "reopened", runs)
            }
            report.put("passed", true)
        } catch (error: Throwable) {
            report.put("error", error.toString())
            throw error
        } finally {
            output.parentFile?.mkdirs()
            output.writeText(report.toString(2))
        }
    }

    private data class Fixture(
        val name: String,
        val ids: IntArray,
        val attention: IntArray,
        val positions: IntArray,
        val markers: BooleanArray,
        val expected: FloatArray,
    )

    private fun loadCases(directory: File): List<Fixture> {
        val json = JSONArray(requiredFile(directory, "cases.json").readText())
        require(json.length() > 0) { "No frozen parity cases" }
        return (0 until json.length()).map { index ->
            val entry = json.getJSONObject(index)
            val prefix = entry.getString("input_prefix")
            require(prefix.matches(Regex("[A-Za-z0-9_-]+"))) { "Invalid flat input prefix: $prefix" }
            val expectedJson = entry.getJSONArray("expected_logits")
            require(expectedJson.length() == 5) { "Expected five logits" }
            val expected = FloatArray(5) { expectedJson.getDouble(it).toFloat() }
            require(expected.all(Float::isFinite)) { "Reference logits must be finite" }
            val mask = readBytes(directory, "${prefix}_marker_mask.raw", 5)
            require(mask.all { it.toInt() == 0 || it.toInt() == 1 }) { "Marker masks must be 0 or 1" }
            Fixture(
                entry.getString("name"),
                readInts(directory, "${prefix}_input_ids.raw", 256),
                readInts(directory, "${prefix}_attention_mask.raw", 256),
                readInts(directory, "${prefix}_marker_pos.raw", 5),
                BooleanArray(5) { mask[it].toInt() != 0 },
                expected,
            )
        }
    }

    private fun verifyCase(
        session: LayaHtpSession,
        fixture: Fixture,
        tolerance: Double,
        stage: String,
        runs: JSONArray,
    ) {
        val start = SystemClock.elapsedRealtimeNanos()
        val actual = session.run(fixture.ids, fixture.attention, fixture.positions, fixture.markers)
        val elapsed = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0
        assertEquals("Logit count for ${fixture.name}", fixture.expected.size, actual.size)
        assertTrue("Non-finite logits for ${fixture.name}", actual.all(Float::isFinite))
        val maxError = actual.indices.maxOf { abs(actual[it].toDouble() - fixture.expected[it]) }
        runs.put(JSONObject().put("name", fixture.name).put("stage", stage)
            .put("elapsed_ms", elapsed).put("max_abs_error", maxError)
            .put("actual_logits", JSONArray(actual.toList()))
            .put("expected_logits", JSONArray(fixture.expected.toList())))
        assertTrue("${fixture.name} ($stage): logit error $maxError exceeds $tolerance",
            maxError <= tolerance)
    }

    private fun absoluteDirectory(path: String): File {
        val file = File(path)
        require(file.isAbsolute) { "Fixture and bundle paths must be absolute" }
        return file.canonicalFile.also { require(it.isDirectory) { "Missing directory: $it" } }
    }

    private fun requiredFile(directory: File, name: String): File =
        File(directory, name).canonicalFile.also {
            require(it.parentFile == directory.canonicalFile && it.isFile && it.length() > 0L) {
                "Missing or invalid file: $it"
            }
        }

    private fun readBytes(directory: File, name: String, size: Int): ByteArray {
        val file = requiredFile(directory, name)
        require(file.length() == size.toLong()) { "$name must contain exactly $size bytes" }
        return file.readBytes()
    }

    private fun readInts(directory: File, name: String, count: Int): IntArray {
        val buffer = ByteBuffer.wrap(readBytes(directory, name, count * 4)).order(ByteOrder.LITTLE_ENDIAN)
        return IntArray(count) { buffer.int }
    }

    private fun mappedQnnLibraries(): List<String> =
        File("/proc/self/maps").readLines()
            .filter { it.contains(Regex("/libQnn[^ /]*\\.so(?: |$)")) }
            .map { line -> line.substring(line.indexOf('/')) }
            .distinct().sorted()

    private fun assertBundleMappings(runtime: File, mappings: List<String>) {
        for (name in listOf("libQnnHtp.so", "libQnnHtpV79Stub.so")) {
            assertTrue("$name was not mapped from the selected runtime: $mappings",
                mappings.contains(File(runtime, name).absolutePath))
        }
        assertTrue("Unexpected QNN library outside versioned bundle: $mappings",
            mappings.all { it.startsWith(runtime.absolutePath + "/") && !it.endsWith(" (deleted)") })
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val size = input.read(buffer)
                if (size < 0) break
                digest.update(buffer, 0, size)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
