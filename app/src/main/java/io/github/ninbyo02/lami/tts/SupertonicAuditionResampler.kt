package io.github.ninbyo02.lami.tts

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Keeps the original windowed-sinc filter and rational phase across PCM callbacks. */
internal class SupertonicAuditionResampler {
    private var history = FloatArray(0)
    private var historyStart = 0
    private var totalInput = 0
    private var nextOutput = 0

    fun append(input: FloatArray): FloatArray {
        require(input.all { it.isFinite() }) { "Supertonic 3 の合成結果に無効な値があります。" }
        require(totalInput.toLong() + input.size <= 44_100 * 30L) { "合成音声が30秒を超えました。" }
        totalInput += input.size
        history += input
        return render(flush = false)
    }

    fun finish(): FloatArray = if (totalInput == 0) FloatArray(0) else render(flush = true)

    private fun render(flush: Boolean): FloatArray {
        val target = (totalInput.toDouble() * 24_000 / 44_100).roundToInt().coerceAtLeast(1)
        // The last tap must refer to a received sample before we can emit an output.
        val ready = ((totalInput - RADIUS).coerceAtLeast(0).toLong() * PHASES + STEP - 1) / STEP
        val end = if (flush) target else minOf(target, ready.toInt()).coerceAtLeast(nextOutput)
        val output = FloatArray(end - nextOutput)
        for (offset in output.indices) {
            val position = (nextOutput + offset).toLong() * STEP
            val base = (position / PHASES).toInt()
            val phase = (position % PHASES).toInt()
            val coefficients = weights[phase]
            val firstSource = base - RADIUS + 1
            var sum = 0.0
            val firstTap = (-firstSource).coerceAtLeast(0)
            val endTap = minOf(coefficients.size, totalInput - firstSource)
            val startInHistory = firstSource - historyStart
            for (tap in firstTap until endTap) {
                sum += history[startInHistory + tap] * coefficients[tap]
            }
            val normalizer = if (firstTap == 0 && endTap == coefficients.size) {
                normalizers[phase]
            } else {
                var partial = 0.0
                for (tap in firstTap until endTap) partial += coefficients[tap]
                partial
            }
            val value = if (abs(normalizer) > 1e-12) (sum / normalizer).toFloat() else 0f
            output[offset] = value.coerceIn(-1f, 1f)
        }
        nextOutput = end
        val keepFrom = ((nextOutput.toLong() * STEP / PHASES).toInt() - RADIUS + 1).coerceAtLeast(0)
        val discard = (keepFrom - historyStart).coerceIn(0, history.size)
        if (discard > 0) {
            history = history.copyOfRange(discard, history.size)
            historyStart += discard
        }
        return output
    }

    private companion object {
        const val RADIUS = 64
        const val STEP = 147
        const val PHASES = 80
        val weights by lazy {
            val cutoff = 0.90 * (24_000.0 / 44_100)
            Array(PHASES) { phase ->
                val fraction = phase.toDouble() / PHASES
                DoubleArray(RADIUS * 2) { tap ->
                    val x = tap - RADIUS + 1 - fraction
                    val window = if (abs(x) >= RADIUS) 0.0 else
                        0.42 + 0.5 * cos(PI * x / RADIUS) + 0.08 * cos(2 * PI * x / RADIUS)
                    val z = PI * cutoff * x
                    cutoff * (if (abs(z) < 1e-12) 1.0 else sin(z) / z) * window
                }
            }
        }
        val normalizers by lazy { DoubleArray(PHASES) { phase -> weights[phase].sum() } }
    }
}
