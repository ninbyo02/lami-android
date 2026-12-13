package io.github.ninbyo02.lami.tts

internal const val LIVE_PCM_VOICE_THRESHOLD = 0.001f

/** Keep only a frame index, never waveform data. Leading silence is not reported as voice output. */
internal class LivePcmOutputOnset {
    private var firstVoiceFrame: Long? = null
    private var reported = false
    fun queued(samples: FloatArray, offset: Long) {
        if (firstVoiceFrame != null) return
        val first = samples.indexOfFirst { kotlin.math.abs(it) >= LIVE_PCM_VOICE_THRESHOLD }
        if (first >= 0) firstVoiceFrame = offset + first + 1
    }
    fun presented(head: Long, timestampFrame: Long? = null): Boolean {
        val target = firstVoiceFrame ?: return false
        if (reported || head < target || timestampFrame != null && timestampFrame < target) return false
        reported = true
        return true
    }
}
