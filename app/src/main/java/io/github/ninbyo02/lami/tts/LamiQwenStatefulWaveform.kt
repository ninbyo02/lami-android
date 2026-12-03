package io.github.ninbyo02.lami.tts

import java.io.File
import org.pytorch.executorch.EValue
import org.pytorch.executorch.Module
import org.pytorch.executorch.Tensor

/** Owns the Qwen waveform decoder state for one utterance at a time. */
internal class LamiQwenStatefulWaveform private constructor(
    private val module: Module,
    val precision: String,
) : AutoCloseable {
    private var current = State()
    private var spare = State()
    private var closed = false

    var decodedFrames: Int = 0
        private set

    /** Accepts only new codec frames, in codebook-major order, and returns only their PCM. */
    fun append(codes: LongArray): FloatArray {
        check(!closed) { "The stateful Qwen waveform decoder is closed" }
        require(codes.size % CODEBOOKS == 0)
        val frames = codes.size / CODEBOOKS
        require(frames in 1..MAX_BATCH_FRAMES && decodedFrames + frames <= MAX_FRAMES)
        require(codes.all { it in 0L..2047L })

        val input = EValue.from(Tensor.fromBlob(codes, longArrayOf(1, CODEBOOKS.toLong(), frames.toLong())))
        val output = module.forward(input, *current.inputs)
        require(output.size == STATE_SHAPES.size + 2) { "Unexpected Qwen waveform decoder output count" }
        val pcm = output[0].toTensor()
        val sampleCount = frames * LamiQwenBundleContract.SAMPLES_PER_FRAME
        require(pcm.shape().contentEquals(longArrayOf(1, 1, sampleCount.toLong()))) {
            "Unexpected Qwen waveform decoder output shape"
        }
        val samples = pcm.dataAsFloatArray
        require(samples.size == sampleCount && samples.all { it.isFinite() && it in -1f..1f }) {
            "Invalid Qwen waveform decoder output"
        }

        val nextFrame = decodedFrames + frames
        spare.copyOutput(output, nextFrame)
        val previous = current
        current = spare
        spare = previous
        decodedFrames = nextFrame
        return samples
    }

    fun reset() {
        check(!closed) { "The stateful Qwen waveform decoder is closed" }
        if (decodedFrames == 0) return
        current.reset()
        decodedFrames = 0
    }

    override fun close() {
        if (closed) return
        closed = true
        module.close()
    }

    private class State {
        private val floats = Array(STATE_SHAPES.size) { index ->
            Tensor.allocateFloatBuffer(Tensor.numel(STATE_SHAPES[index]).toInt())
        }
        private val position = Tensor.allocateLongBuffer(1)
        val inputs = Array(STATE_SHAPES.size + 1) { index ->
            val tensor = if (index == STATE_SHAPES.size) Tensor.fromBlob(position, POSITION_SHAPE)
                else Tensor.fromBlob(floats[index], STATE_SHAPES[index])
            EValue.from(tensor)
        }

        fun reset() {
            for (buffer in floats) {
                buffer.clear()
                while (buffer.hasRemaining()) buffer.put(ZEROS, 0, minOf(ZEROS.size, buffer.remaining()))
                buffer.rewind()
            }
            position.put(0, 0L)
        }

        fun copyOutput(output: Array<EValue>, nextFrame: Int) {
            // A native forward can overwrite its returned state on the next call.
            val nextPosition = output.last().toTensor()
            require(nextPosition.shape().contentEquals(POSITION_SHAPE)) { "Unexpected Qwen decoder position shape" }
            position.clear()
            nextPosition.copyDataInto(position)
            position.rewind()
            require(position.get(0) == nextFrame.toLong()) { "Unexpected Qwen decoder position" }
            for (index in floats.indices) {
                val buffer = floats[index]
                val tensor = output[index + 1].toTensor()
                require(tensor.shape().contentEquals(STATE_SHAPES[index])) { "Unexpected Qwen decoder state shape" }
                buffer.clear()
                tensor.copyDataInto(buffer)
                buffer.rewind()
            }
        }
    }

    companion object {
        const val MAX_FRAMES = 128
        const val MAX_BATCH_FRAMES = 8
        const val FILE_NAME = "speech-decoder-stateful-v7-t8.pte"
        const val FP16_FILE_NAME = "speech-decoder-stateful-v7-t8-fp16.pte"
        const val DIAGNOSTIC_RELATIVE_PATH = "diagnostics/qwen-runtime/stateful-waveform/$FILE_NAME"

        internal data class ModelIdentity(
            val fileName: String,
            val bytes: Long,
            val sha256: String,
            val precision: String,
        )
        internal val FP32_IDENTITY = ModelIdentity(
            FILE_NAME, 491_275_908L,
            "996e570fda4f970c3e4d4fbd6ba093dd35c91f5b089b154ae2bbd445fa14d3d6", "fp32",
        )
        // Internal compute is FP16; PCM and all external floating states remain FP32.
        internal val FP16_IDENTITY = ModelIdentity(
            FP16_FILE_NAME, 362_775_940L,
            "a4c4dff2500bc8dce5870684b9959da34f80098fea715c1461ce0f4e9ab7eed0", "fp16",
        )
        private const val CODEBOOKS = 16
        private val KV_SHAPE = longArrayOf(8, 1, CODEBOOKS.toLong(), MAX_FRAMES.toLong(), 64)
        private val STATE_SHAPES = arrayOf(KV_SHAPE, KV_SHAPE, longArrayOf(132352), longArrayOf(9120))
        private val POSITION_SHAPE = longArrayOf(1)
        private val ZEROS = FloatArray(8192)

        suspend fun open(file: File, checkActive: suspend () -> Unit, threads: Int? = null): LamiQwenStatefulWaveform {
            require(threads == null || threads in 1..8)
            val identity = when (file.name) {
                FILE_NAME -> FP32_IDENTITY
                FP16_FILE_NAME -> FP16_IDENTITY
                else -> throw IllegalArgumentException("Unknown pinned Qwen stateful waveform model")
            }
            require(file == file.canonicalFile && file.isFile && file.length() == identity.bytes) {
                "The pinned Qwen stateful waveform model is missing or invalid"
            }
            verifyQwenAssets(requireNotNull(file.parentFile), mapOf(file to identity.sha256), checkActive)
            checkActive()
            val module = if (threads == null) Module.load(file.path, Module.LOAD_MODE_MMAP)
                else Module.load(file.path, Module.LOAD_MODE_MMAP, threads)
            try {
                module.loadMethod("forward")
                checkActive()
                return LamiQwenStatefulWaveform(module, identity.precision)
            } catch (failure: Throwable) {
                runCatching { module.close() }
                throw failure
            }
        }
    }
}
