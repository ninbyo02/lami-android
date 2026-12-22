package io.github.ninbyo02.lami.tts

import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object NeuralTtsStartupDiagnostics {
    private const val EXTRA_MAIN_LOAD_PROBE = "lami_neural_tts_main_load_probe"
    private val probeMutex = Mutex()

    fun start(activity: ComponentActivity, savedInstanceState: Bundle?) {
        if (savedInstanceState != null || !activity.intent.getBooleanExtra(EXTRA_MAIN_LOAD_PROBE, false)) return
        activity.intent.removeExtra(EXTRA_MAIN_LOAD_PROBE)
        activity.lifecycleScope.launch { runProbe(activity.applicationContext) }
    }

    suspend fun runProbe(context: Context): Unit = withContext(Dispatchers.IO) {
        probeMutex.withLock {
            try {
                val probeFile = context.filesDir.resolve("neural_tts_probe.txt")
                probeFile.writeText("probe_on_create requested=true\n")
                val probe: (String) -> Unit = { line ->
                    probeFile.appendText("${System.currentTimeMillis()} $line\n")
                }
                val root = LamiNeuralModelBundle.managed(context).root
                val model = root.resolve("stateless-28-int4-cache64.pte")
                probe("probe_model exists=${model.isFile} bytes=${model.length()} path=${model.absolutePath}")
                val load = runCatching {
                    probe("probe_module_load=start")
                    LamiExecuTorchModelLoader().use { loader ->
                        loader.loadMainTalker(model)
                        check(loader.isMainTalkerLoaded)
                    }
                    probe("probe_module_load=loaded")
                }
                currentCoroutineContext().ensureActive()
                val failure = load.exceptionOrNull()
                if (failure != null) {
                    if (failure is CancellationException) throw failure
                    probe("main_pte_load_probe=failure class=${failure.javaClass.name} message=${failure.message.orEmpty()}")
                    probeFile.appendText(failure.stackTraceToString() + "\n")
                    return@withLock
                }

                probe("main_pte_load_probe=success bytes=${model.length()}")
                runForwardProbe("main_pte_forward_probe", probe) { LamiExecuTorchForwardProbe.run(model) }
                val cpModel = root.resolve("cp-stateless-fp32-cache32.pte")
                probe("cp_probe_model exists=${cpModel.isFile} bytes=${cpModel.length()}")
                if (cpModel.isFile) {
                    runForwardProbe("cp_pte_forward_probe", probe) { LamiExecuTorchCodePredictorProbe.run(cpModel) }
                }
                val decoderModel = root.resolve("speech-decoder-fp32-et14.pte")
                probe("decoder_probe_model exists=${decoderModel.isFile} bytes=${decoderModel.length()}")
                if (decoderModel.isFile) {
                    runForwardProbe("decoder_audio_probe", probe) { LamiSpeechDecoderAudioProbe.run(decoderModel) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // All report writes, including the first write, are best effort.
                Log.w("LamiNeuralTts", "Main load probe failed", failure)
            } catch (failure: LinkageError) {
                Log.w("LamiNeuralTts", "Main load probe failed", failure)
            }
        }
    }

    private suspend fun runForwardProbe(label: String, probe: (String) -> Unit, forward: () -> String) {
        runCatching { withContext(Dispatchers.Default) { forward() } }
            .onSuccess { probe("$label $it") }
            .onFailure { failure ->
                if (failure is CancellationException) throw failure
                probe("$label=failure class=${failure.javaClass.name} message=${failure.message.orEmpty()}")
            }
    }
}
