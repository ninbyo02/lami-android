package io.github.ninbyo02.lami.tts

import io.github.ninbyo02.lami.BuildConfig
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import org.pytorch.executorch.EValue
import org.pytorch.executorch.Module
import org.pytorch.executorch.Tensor

/** Explicit debug experiment. Normal voice selection never loads a student. */
internal class LamiQwenTailStudent private constructor(
    private val kind: Kind,
    val keepCodebooks: Int,
    private val modules: List<Module>,
    private val artifactHashes: Map<String, String>,
    private val manifestSha256: String,
    private val threads: Int,
) : AutoCloseable {
    private enum class Kind { PARALLEL_MLP, CONDITIONAL_GRU }
    private sealed interface Frame {
        class Parallel(val logits: FloatArray) : Frame
        class Recurrent(val state: FloatArray) : Frame
    }
    private var closed = false
    private var frame: Frame? = null
    private var nextBook = -1
    private var calls = 0L
    private var steps = 0L
    private var completedFrames = 0L
    private var initNanos = 0L
    private var stepNanos = 0L

    /** Starts fresh even if an earlier frame was cancelled partway through. */
    suspend fun beginFrame(
        mainHidden: FloatArray,
        coarseHidden: FloatArray,
        coarseEmbedding: FloatArray,
        checkActive: suspend () -> Unit,
    ) {
        checkActive()
        val inputs = arrayOf(mainHidden, coarseHidden, coarseEmbedding)
        require(inputs.all { it.size == WIDTH && it.all(Float::isFinite) })
        synchronized(this) {
            check(!closed) { "Tail student is closed" }
            frame = null
            nextBook = -1
            val started = System.nanoTime()
            val outputShape = when (kind) {
                Kind.PARALLEL_MLP -> longArrayOf(1, (16 - keepCodebooks).toLong(), VOCAB.toLong())
                Kind.CONDITIONAL_GRU -> STATE_SHAPE
            }
            val values = execute(modules.first(), inputs, Array(3) { HIDDEN_SHAPE }, arrayOf(outputShape)).single()
            frame = when (kind) {
                Kind.PARALLEL_MLP -> Frame.Parallel(values)
                Kind.CONDITIONAL_GRU -> Frame.Recurrent(values)
            }
            nextBook = keepCodebooks
            initNanos += System.nanoTime() - started
            calls++
        }
        checkActive()
    }

    /** Uses the newly sampled previous book's embedding; never teacher-forces later books. */
    suspend fun nextLogits(
        book: Int,
        previousEmbedding: FloatArray,
        checkActive: suspend () -> Unit,
    ): FloatArray {
        checkActive()
        require(previousEmbedding.size == WIDTH && previousEmbedding.all(Float::isFinite))
        val logits = synchronized(this) {
            check(!closed) { "Tail student is closed" }
            require(book == nextBook && book in keepCodebooks until 16) { "Out-of-order tail codebook" }
            val current = checkNotNull(frame) { "Tail frame has not started" }
            // A failed native execution requires beginFrame before reuse.
            frame = null
            val started = System.nanoTime()
            val index = book - keepCodebooks
            val result: FloatArray
            val updated: Frame
            when (current) {
                is Frame.Parallel -> {
                    result = current.logits.copyOfRange(index * VOCAB, (index + 1) * VOCAB)
                    updated = current
                }
                is Frame.Recurrent -> {
                    val outputs = execute(
                        modules[index + 1], arrayOf(current.state, previousEmbedding),
                        arrayOf(STATE_SHAPE, HIDDEN_SHAPE), arrayOf(LOGITS_SHAPE, STATE_SHAPE),
                    )
                    result = outputs[0]
                    updated = Frame.Recurrent(outputs[1])
                }
            }
            nextBook++
            frame = if (nextBook < 16) updated else null
            if (nextBook == 16) completedFrames++
            stepNanos += System.nanoTime() - started
            steps++
            result
        }
        checkActive()
        return logits
    }

    private fun execute(
        module: Module,
        inputs: Array<FloatArray>,
        inputShapes: Array<LongArray>,
        outputShapes: Array<LongArray>,
    ): List<FloatArray> {
        val output = module.forward(*inputs.mapIndexed { index, values ->
            EValue.from(Tensor.fromBlob(values, inputShapes[index]))
        }.toTypedArray())
        require(output.size == outputShapes.size) { "Unexpected tail student output count" }
        return output.mapIndexed { index, value ->
            val tensor = value.toTensor()
            require(tensor.shape().contentEquals(outputShapes[index])) { "Unexpected tail student output shape" }
            tensor.dataAsFloatArray.also { values ->
                require(values.size.toLong() == outputShapes[index].fold(1L) { a, b -> a * b } &&
                    values.all(Float::isFinite)) { "Invalid tail student output" }
            }
        }
    }

    @Synchronized
    fun diagnostics(): JSONObject = JSONObject()
        .put("experimental", true).put("kind", kind.name.lowercase())
        .put("keep_codebooks", keepCodebooks).put("predicted_tail_codebooks", 16 - keepCodebooks)
        .put("artifacts_sha256", JSONObject(artifactHashes)).put("manifest_sha256", manifestSha256)
        .put("threads", threads).put("calls", calls).put("steps", steps)
        .put("completed_frames", completedFrames)
        .put("init_forward_ms", initNanos / 1e6).put("step_forward_ms", stepNanos / 1e6)
        .put("forward_ms", (initNanos + stepNanos) / 1e6)

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        frame = null
        var failure: Throwable? = null
        modules.asReversed().forEach { module ->
            try { module.close() } catch (caught: Throwable) {
                if (failure == null) failure = caught else failure.addSuppressed(caught)
            }
        }
        failure?.let { throw it }
    }

    companion object {
        const val SELECTOR_PROPERTY = "lami.qwen.realtime.experimentalTail"
        const val MANIFEST_PROPERTY = "lami.qwen.realtime.experimentalTailManifestSha256"
        const val THREADS_PROPERTY = "lami.qwen.realtime.experimentalTailThreads"
        private const val WIDTH = 1024
        private const val VOCAB = 2048
        private const val STATE_WIDTH = 256
        private const val MAX_MODEL_BYTES = 128L * 1024 * 1024
        private val HIDDEN_SHAPE = longArrayOf(1, WIDTH.toLong())
        private val STATE_SHAPE = longArrayOf(1, STATE_WIDTH.toLong())
        private val LOGITS_SHAPE = longArrayOf(1, VOCAB.toLong())
        private data class Artifact(val file: String, val bytes: Long, val sha256: String)

        suspend fun openIfRequested(
            realtimeDirectory: File,
            checkActive: suspend () -> Unit,
        ): LamiQwenTailStudent? {
            val selected = System.getProperty(SELECTOR_PROPERTY)
            val expectedManifest = System.getProperty(MANIFEST_PROPERTY)
            if (selected == null && expectedManifest == null) return null
            require(BuildConfig.DEBUG) { "Tail student is a debug-only experiment" }
            require(selected != null && selected.matches(Regex("[a-z0-9][a-z0-9_-]{0,63}")))
            require(expectedManifest != null && expectedManifest.matches(Regex("[0-9a-f]{64}")))
            val threads = System.getProperty(THREADS_PROPERTY)?.let { value ->
                requireNotNull(value.toIntOrNull()) { "Invalid tail student thread count" }
            } ?: 2
            require(threads in setOf(1, 2, 4))
            val directory = realtimeDirectory.resolve("experimental-tail").resolve(selected)
            require(directory.canonicalFile == directory.absoluteFile && directory.isDirectory)
            val manifestFile = directory.resolve("manifest.json")
            require(manifestFile.canonicalFile == manifestFile.absoluteFile && manifestFile.isFile)
            require(manifestFile.length() in 1L..262144L)
            // Parse the same immutable byte snapshot whose SHA was checked.
            checkActive()
            val manifestBytes = manifestFile.readBytes()
            require(manifestBytes.size in 1..262144 &&
                hashBytes(manifestBytes) == expectedManifest) { "Tail manifest hash mismatch" }
            val manifest = JSONObject(manifestBytes.toString(Charsets.UTF_8))
            val exportManifest = manifest.opt("schema") is Number && manifest.getInt("schema") == 1
            val legacyManifest = manifest.optString("schema") == "lami-tail-student-v1"
            require(exportManifest || legacyManifest) { "Unsupported tail manifest schema" }
            val kind = when (manifest.getString("kind")) {
                "experimental hybrid tail student", "parallel_mlp" -> Kind.PARALLEL_MLP
                "experimental hybrid conditional TailGRU", "conditional_gru" -> Kind.CONDITIONAL_GRU
                else -> error("Unsupported tail student kind")
            }
            require(!legacyManifest || kind == Kind.PARALLEL_MLP)
            val keep = manifest.getInt(if (legacyManifest) "keep_codebooks" else "keep_original_codebooks")
            require(keep == 2 || keep == 4)
            val artifacts = when (kind) {
                Kind.PARALLEL_MLP -> {
                    shapes(manifest.getJSONArray("input_shapes"), Array(3) { HIDDEN_SHAPE })
                    shape(manifest.getJSONArray("output_shape"), longArrayOf(1, (16 - keep).toLong(), VOCAB.toLong()))
                    val filename = if (legacyManifest) manifest.getString("model_filename") else "student-tail.pte"
                    require(filename == if (legacyManifest) "model.pte" else "student-tail.pte")
                    listOf(artifact(filename, manifest.getLong(if (legacyManifest) "model_bytes" else "pte_bytes"),
                        manifest.getString(if (legacyManifest) "model_sha256" else "pte_sha256")))
                }
                Kind.CONDITIONAL_GRU -> {
                    require(manifest.getInt("width") == STATE_WIDTH && manifest.getInt("tail_steps") == 16 - keep)
                    shapes(manifest.getJSONArray("init_inputs"), Array(3) { HIDDEN_SHAPE })
                    shape(manifest.getJSONArray("init_output"), STATE_SHAPE)
                    shapes(manifest.getJSONArray("step_inputs"), arrayOf(STATE_SHAPE, HIDDEN_SHAPE))
                    shapes(manifest.getJSONArray("step_outputs_in_order"), arrayOf(LOGITS_SHAPE, STATE_SHAPE))
                    val records = manifest.getJSONArray("artifacts")
                    require(records.length() == 1 + 16 - keep)
                    List(records.length()) { index ->
                        val role = if (index == 0) "init" else "step-${index - 1}"
                        val record = records.getJSONObject(index)
                        require(record.getString("name") == role && record.getString("file") == "$role.pte")
                        artifact(record.getString("file"), record.getLong("bytes"), record.getString("sha256"))
                    }.also { list -> require(list.sumOf { it.bytes } == manifest.getLong("total_pte_bytes")) }
                }
            }
            require(artifacts.sumOf { it.bytes } <= MAX_MODEL_BYTES)
            // Verify every payload before loading any module; reject unlisted or substituted roles.
            for (item in artifacts) {
                val model = directory.resolve(item.file)
                require(model.canonicalFile == model.absoluteFile && model.isFile && model.length() == item.bytes)
                require(digest(model, checkActive) == item.sha256) { "Tail model hash mismatch: ${item.file}" }
            }
            val modules = ArrayList<Module>(artifacts.size)
            try {
                for (item in artifacts) {
                    checkActive()
                    val module = Module.load(directory.resolve(item.file).path, Module.LOAD_MODE_MMAP, threads)
                    modules += module
                    module.loadMethod("forward")
                }
                checkActive()
                return LamiQwenTailStudent(kind, keep, modules.toList(),
                    artifacts.associate { it.file to it.sha256 }, expectedManifest, threads)
            } catch (failure: Throwable) {
                modules.asReversed().forEach { module ->
                    runCatching { module.close() }.exceptionOrNull()?.let(failure::addSuppressed)
                }
                throw failure
            }
        }

        private fun artifact(file: String, bytes: Long, sha256: String): Artifact {
            require(bytes in 1L..MAX_MODEL_BYTES && sha256.matches(Regex("[0-9a-f]{64}")))
            return Artifact(file, bytes, sha256)
        }
        private fun shape(actual: JSONArray, expected: LongArray) {
            require(actual.length() == expected.size && expected.indices.all { actual.getLong(it) == expected[it] })
        }
        private fun shapes(actual: JSONArray, expected: Array<LongArray>) {
            require(actual.length() == expected.size)
            expected.indices.forEach { shape(actual.getJSONArray(it), expected[it]) }
        }
        private fun hashBytes(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        private suspend fun digest(file: File, checkActive: suspend () -> Unit): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(1024 * 1024)
            file.inputStream().use { stream ->
                while (true) {
                    checkActive()
                    val count = stream.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
