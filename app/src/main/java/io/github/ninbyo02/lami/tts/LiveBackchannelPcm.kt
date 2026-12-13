package io.github.ninbyo02.lami.tts

import kotlin.math.abs

/** Keep whole, short words and remove synthesis padding; never truncate a spoken word to fit. */
internal fun liveBackchannelPcm(samples: FloatArray, maxDurationMs: Int = 1_200): FloatArray? {
    if (samples.isEmpty() || samples.any { !it.isFinite() || it !in -1f..1f }) return null
    val first = samples.indexOfFirst { abs(it) >= 0.005f }
    if (first < 0) return null
    val last = samples.indexOfLast { abs(it) >= 0.005f }
    val start = (first - LamiPcmContract.SAMPLE_RATE / 100).coerceAtLeast(0)
    val end = (last + LamiPcmContract.SAMPLE_RATE / 40 + 1).coerceAtMost(samples.size)
    if (end - start > LamiPcmContract.SAMPLE_RATE * maxDurationMs / 1_000) return null
    val clip = samples.copyOfRange(start, end)
    val fade = minOf(LamiPcmContract.SAMPLE_RATE / 200, clip.size / 2)
    for (index in 0 until fade) {
        val gain = index.toFloat() / fade
        clip[index] *= gain
        clip[clip.lastIndex - index] *= gain
    }
    return clip
}
