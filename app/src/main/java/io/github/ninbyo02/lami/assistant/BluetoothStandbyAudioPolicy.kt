package io.github.ninbyo02.lami.assistant

import android.media.AudioManager

internal fun bluetoothStandbyAudioInterruption(
    musicActive: Boolean,
    mode: Int,
    assistantActive: Boolean,
    armed: Boolean = true,
): String? = when {
    mode != AudioManager.MODE_NORMAL &&
        !(mode == AudioManager.MODE_IN_COMMUNICATION && assistantActive) -> "通話のため待機を終了しました"
    armed && musicActive && !assistantActive -> "音楽・音声再生のため待機を終了しました"
    else -> null
}

/** Let Android finish retiring LAMI's audio output before classifying playback as external. */
internal class BluetoothStandbyAudioPolicy(private val elapsedMillis: () -> Long) {
    private var lastAssistantAudioMillis: Long? = null

    fun interruption(musicActive: Boolean, mode: Int, assistantActive: Boolean, armed: Boolean): String? {
        val now = elapsedMillis()
        if (assistantActive) lastAssistantAudioMillis = now
        val settling = lastAssistantAudioMillis?.let { now - it in 0..OUTPUT_SETTLE_MS } == true
        return bluetoothStandbyAudioInterruption(musicActive && !settling, mode, assistantActive, armed)
    }

    private companion object {
        const val OUTPUT_SETTLE_MS = 2000L
    }
}
