package io.github.ninbyo02.lami.tts

import android.content.Context
import kotlinx.coroutines.flow.StateFlow

/** Experimental local neural TTS boundary.
 *
 * Model discovery is live; synthesis intentionally delegates to Android TTS until
 * the ExecuTorch runtime path is wired and validated on-device.
 */
class LamiNeuralVoiceEngine(
    context: Context,
    val bundle: LamiNeuralModelBundle = LamiNeuralModelBundle.managed(context),
) : LamiVoiceEngine {
    private val fallback = AndroidTtsController(context.applicationContext)

    val missingModelFiles: List<String> get() = bundle.missingFiles()
    val isModelReady: Boolean get() = bundle.isComplete

    override val isSpeaking: StateFlow<Boolean> get() = fallback.isSpeaking
    override fun setOnPlaybackStateChanged(listener: (Boolean) -> Unit) = fallback.setOnPlaybackStateChanged(listener)
    override fun speak(text: String) = fallback.speak(text)
    override fun speakQueued(text: String) = fallback.speakQueued(text)
    override fun isInCooldown(): Boolean = fallback.isInCooldown()
    override fun stop() = fallback.stop()
    override fun shutdown() = fallback.shutdown()
}
