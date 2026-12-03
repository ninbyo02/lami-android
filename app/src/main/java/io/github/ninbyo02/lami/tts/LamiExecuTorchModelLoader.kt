package io.github.ninbyo02.lami.tts

import org.pytorch.executorch.Module
import java.io.Closeable
import java.io.File

class LamiExecuTorchModelLoader : Closeable {
    private var mainTalker: Module? = null

    val isMainTalkerLoaded: Boolean get() = mainTalker != null

    fun loadMainTalker(modelFile: File) {
        require(modelFile.isFile) { "Main talker PTE missing: ${modelFile.absolutePath}" }
        if (mainTalker != null) return
        mainTalker = Module.load(modelFile.absolutePath, Module.LOAD_MODE_MMAP)
    }

    override fun close() {
        mainTalker?.destroy()
        mainTalker = null
    }
}
