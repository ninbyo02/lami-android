package io.github.ninbyo02.lami.tts

import org.pytorch.executorch.EValue
import org.pytorch.executorch.Module
import org.pytorch.executorch.Tensor
import java.io.File

object LamiExecuTorchForwardProbe {
    fun run(modelFile: File): String {
        val h = Tensor.fromBlob(FloatArray(1024), longArrayOf(1, 1, 1024))
        val kvShape = longArrayOf(28, 1, 8, 64, 128)
        val k = Tensor.fromBlob(FloatArray(28 * 1 * 8 * 64 * 128), kvShape)
        val v = Tensor.fromBlob(FloatArray(28 * 1 * 8 * 64 * 128), kvShape)
        val ropeShape = longArrayOf(3, 1, 1, 128)
        val cos = Tensor.fromBlob(FloatArray(3 * 128) { 1f }, ropeShape)
        val sin = Tensor.fromBlob(FloatArray(3 * 128), ropeShape)
        val maskData = FloatArray(64) { if (it == 0) 0f else -1e9f }
        val mask = Tensor.fromBlob(maskData, longArrayOf(1, 1, 1, 64))
        val pos = Tensor.fromBlob(longArrayOf(0), longArrayOf(1))
        val started = System.nanoTime()
        Module.load(modelFile.absolutePath, Module.LOAD_MODE_MMAP).use { module ->
            val out = module.forward(EValue.from(h), EValue.from(k), EValue.from(v), EValue.from(cos), EValue.from(sin), EValue.from(mask), EValue.from(pos))
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            return "forward=success elapsed_ms=$elapsedMs outputs=${out.size} shapes=" + out.joinToString(";") { it.toTensor().shape().joinToString("x") }
        }
    }
}
