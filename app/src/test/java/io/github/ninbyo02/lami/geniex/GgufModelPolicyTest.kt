package io.github.ninbyo02.lami.geniex

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GgufModelPolicyTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `vision and audio flags are independent of file name and GGUF projector variant`() = runBlocking {
        val legacyVision = gguf(
            "input.gguf",
            "general.architecture" to "clip",
            "general.type" to "clip-vision",
            "clip.has_vision_encoder" to true,
            "clip.vision.projection_dim" to 512,
        )
        val audio = gguf(
            "other.gguf",
            "general.architecture" to "clip",
            "general.type" to "mmproj",
            "clip.has_vision_encoder" to false,
            "clip.has_audio_encoder" to true,
            "clip.audio.projection_dim" to 2048,
        )
        val audioOutputOnly = gguf(
            "speech.gguf",
            "general.architecture" to "clip",
            "general.type" to "mmproj",
            "clip.has_gen_audio_encoder" to true,
        )

        assertEquals(GgufProjectorCapabilities(true, false), GgufModelPolicy.inspectProjector(legacyVision))
        assertEquals(GgufProjectorCapabilities(false, true, audioProjectionDim = 2048), GgufModelPolicy.inspectProjector(audio))
        assertEquals(GgufProjectorCapabilities(false, false), GgufModelPolicy.inspectProjector(audioOutputOnly))
    }

    @Test
    fun `a GGUF body is never classified from the name or a modality flag alone`() = runBlocking {
        val model = gguf(
            "mmproj-filename.gguf",
            "general.architecture" to "llama",
            "general.type" to "model",
            "clip.has_audio_encoder" to true,
        )

        assertNull(GgufModelPolicy.inspectProjector(model))
    }

    @Test
    fun `projector embedding dimensions must agree when metadata is available`() = runBlocking {
        val body = gguf(
            "model.gguf",
            "gemma4.embedding_length" to 1536,
            "general.architecture" to "gemma4",
        )
        GgufModelPolicy.requireCompatibleProjector(
            body, GgufProjectorCapabilities(true, true, visionProjectionDim = 1536, audioProjectionDim = 1536),
        )
        assertRejected("モデル本体と mmproj の埋め込み次元が一致しません") {
            GgufModelPolicy.requireCompatibleProjector(
                body, GgufProjectorCapabilities(true, true, visionProjectionDim = 1536, audioProjectionDim = 2048),
            )
        }
    }

    @Test
    fun `truncated projector weight data is rejected`() = runBlocking {
        val projector = gguf(
            "truncated.gguf",
            "general.architecture" to "clip",
            "clip.has_audio_encoder" to true,
            includeTensor = false,
        )

        assertRejected("GGUFの重みデータが途中で切れています") { GgufModelPolicy.inspectProjector(projector) }
    }

    @Test
    fun `Gemma 3 Q4_K_M reaches the NPU selection while other K-quant architectures remain gated`() = runBlocking {
        val gemma = gguf("gemma.gguf", "general.architecture" to "gemma3", "general.file_type" to 15, tensorType = 12)
        val other = gguf("other.gguf", "general.architecture" to "llama", "general.file_type" to 15, tensorType = 12)
        assertEquals(true, GgufModelPolicy.requireUsableModel(gemma, ComputeTarget.NPU))
        assertEquals(false, GgufModelPolicy.requireUsableModel(other, ComputeTarget.CPU))
        assertRejected("NPU指定にはQ4_0、またはGemma 3のQ4_K_MのGGUFが必要です") {
            GgufModelPolicy.requireUsableModel(other, ComputeTarget.NPU)
        }
    }

    @Test
    fun `ordinary Q4_0 GGUF remains NPU selectable`() = runBlocking {
        val model = gguf("q4.gguf", "general.architecture" to "llama", "general.file_type" to 2, tensorType = 2)
        assertEquals(true, GgufModelPolicy.requireUsableModel(model, ComputeTarget.NPU))
    }

    @Test
    fun `metadata and tensor counts are limited even when all entries fit in the file`() = runBlocking {
        val model = gguf(
            "two-tensors.gguf", "general.architecture" to "llama", "general.file_type" to 2,
            tensorType = 2, tensorCount = 2,
        )
        val limits = GgufModelPolicy.InspectionLimits(metadataEntries = 2, tensors = 2)
        assertTrue(GgufModelPolicy.requireUsableModel(model, ComputeTarget.NPU, limits))
        assertRejected("GGUFのメタデータ項目が多すぎます") {
            GgufModelPolicy.requireUsableModel(model, ComputeTarget.NPU, limits.copy(metadataEntries = 1))
        }
        assertRejected("GGUFのテンソルが多すぎます") {
            GgufModelPolicy.requireUsableModel(model, ComputeTarget.NPU, limits.copy(tensors = 1))
        }
    }

    @Test
    fun `string and scalar arrays share the directory element limit`() = runBlocking {
        val model = gguf(
            "arrays.gguf",
            "general.architecture" to "llama",
            "tokenizer.ggml.tokens" to listOf("one", "two", "three"),
            "tokenizer.ggml.token_type" to intArrayOf(1, 1, 1),
            tensorType = 2,
        )
        val limits = GgufModelPolicy.InspectionLimits(arrayElements = 6)
        assertTrue(GgufModelPolicy.requireUsableModel(model, ComputeTarget.NPU, limits))
        assertRejected("GGUFのメタデータ配列の要素が多すぎます") {
            GgufModelPolicy.requireUsableModel(model, ComputeTarget.NPU, limits.copy(arrayElements = 5))
        }
    }

    @Test
    fun `the byte limit counts skipped metadata and allows large weight data in GGUF v2`() = runBlocking {
        val limits = GgufModelPolicy.InspectionLimits(directoryBytes = 192)
        val weights = gguf("weights-v2.gguf", "general.architecture" to "llama", version = 2, f32Values = 65_536)
        assertTrue(weights.length() > limits.directoryBytes)
        assertFalse(GgufModelPolicy.requireUsableModel(weights, ComputeTarget.CPU, limits))

        val metadata = gguf("metadata.gguf", "general.architecture" to "llama", "general.description" to "a".repeat(512))
        assertFalse(GgufModelPolicy.requireUsableModel(metadata, ComputeTarget.CPU))
        assertRejected("GGUFのディレクトリが大きすぎます") {
            GgufModelPolicy.requireUsableModel(metadata, ComputeTarget.CPU, limits)
        }
    }

    @Test
    fun `a directory count within the budget still has to fit in the file`() = runBlocking {
        val model = gguf("truncated-directory.gguf", "general.architecture" to "llama")
        RandomAccessFile(model, "rw").use { file ->
            file.seek(16) // Metadata count follows the magic, version and tensor count.
            file.writeLong(java.lang.Long.reverseBytes(100L))
        }
        assertRejected("無効なGGUFヘッダーです") { GgufModelPolicy.requireUsableModel(model, ComputeTarget.CPU) }
    }

    @Test
    fun `inspection times out during a string array scan`() = runBlocking {
        val model = gguf("slow.gguf", "tokenizer.ggml.tokens" to List(128) { "token$it" }, "general.architecture" to "llama")
        val limits = GgufModelPolicy.InspectionLimits(durationNanos = 40)
        var ticks = 0L
        assertRejected("GGUFの検査が制限時間を超えました") {
            GgufModelPolicy.requireUsableModel(model, ComputeTarget.CPU, limits, nanoTime = { ticks++ })
        }
    }

    @Test
    fun `job cancellation stops inspection during a string array scan`() = runBlocking {
        val model = gguf("cancel.gguf", "tokenizer.ggml.tokens" to List(128) { "token$it" }, "general.architecture" to "llama")
        val job = Job()
        var checkpoints = 0
        var finished = false
        val failure = runCatching {
            withContext(job) {
                GgufModelPolicy.requireUsableModel(model, ComputeTarget.CPU, nanoTime = {
                    if (++checkpoints == 40) job.cancel(CancellationException("stop"))
                    0L
                })
                finished = true
            }
        }.exceptionOrNull()
        assertTrue("Expected cancellation, got $failure", failure is CancellationException)
        assertFalse(finished)
        assertEquals(40, checkpoints)
    }

    private suspend fun assertRejected(message: String, inspect: suspend () -> Unit) {
        val failure = runCatching { inspect() }.exceptionOrNull()
        assertTrue("Expected GGUF validation failure, got $failure", failure is IllegalArgumentException)
        assertEquals(message, failure?.message)
    }

    private fun gguf(
        name: String,
        vararg metadata: Pair<String, Any>,
        includeTensor: Boolean = true,
        tensorType: Int = 0,
        tensorCount: Int = 1,
        version: Int = 3,
        f32Values: Int = 1,
    ): File {
        val contents = ByteArrayOutputStream().apply {
            fun int(value: Int) = write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array())
            fun long(value: Long) = write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array())
            fun string(value: String) {
                val bytes = value.toByteArray()
                long(bytes.size.toLong())
                write(bytes)
            }

            write("GGUF".toByteArray())
            int(version)
            long(tensorCount.toLong())
            long(metadata.size.toLong())
            for ((key, value) in metadata) {
                string(key)
                when (value) {
                    is Boolean -> {
                        int(7)
                        write(if (value) 1 else 0)
                    }
                    is Int -> {
                        int(4)
                        int(value)
                    }
                    is String -> {
                        int(8)
                        string(value)
                    }
                    is List<*> -> {
                        int(9)
                        int(8)
                        long(value.size.toLong())
                        value.forEach { string(it as String) }
                    }
                    is IntArray -> {
                        int(9)
                        int(4)
                        long(value.size.toLong())
                        value.forEach(::int)
                    }
                    else -> error("Unsupported fixture type")
                }
            }
            val elements = when (tensorType) {
                2 -> 32
                12 -> 256
                else -> f32Values
            }
            val weightBytes = when (tensorType) {
                2 -> 18
                12 -> 144
                else -> 4 * elements
            }
            val stride = (weightBytes + 31) / 32 * 32
            repeat(tensorCount) { index ->
                string("weight.$index")
                int(1)
                long(elements.toLong())
                int(tensorType)
                long(index.toLong() * stride)
            }
            write(ByteArray((32 - size() % 32) % 32))
            if (includeTensor) write(ByteArray((tensorCount - 1) * stride + weightBytes))
        }.toByteArray()
        return folder.newFile(name).apply { writeBytes(contents) }
    }
}
