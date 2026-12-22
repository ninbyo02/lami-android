package io.github.ninbyo02.lami.tts

import io.github.ninbyo02.lami.data.JapaneseVowel
import java.io.DataInputStream
import java.io.InputStream
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.expm1
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.sin

/** A compact six-class acoustic classifier trained with the Japanese phoneme CTC model. */
internal class JapaneseVowelModel private constructor(
    private val layers: List<Layer>,
) {
    private class Layer(val weights: FloatArray, val bias: FloatArray) {
        fun apply(input: FloatArray, output: FloatArray, relu: Boolean) {
            bias.copyInto(output)
            for (i in input.indices) {
                val value = input[i]
                val offset = i * output.size
                for (j in output.indices) output[j] += value * weights[offset + j]
            }
            if (relu) for (j in output.indices) output[j] = output[j].coerceAtLeast(0f)
        }
    }

    fun estimator(sampleRate: Int): Estimator = Estimator(this, sampleRate)

    /** One rolling, downsampled analysis window per playback stream, with reusable FFT scratch. */
    internal class Estimator(private val model: JapaneseVowelModel, private val sampleRate: Int) {
        init { require(sampleRate in RATE..48_000) }

        private val samples = FloatArray(WINDOW)
        private var next = 0
        private var filled = 0
        private var phase = 0
        private var sum = 0.0
        private var count = 0
        private var samplesSinceDecision = 0
        private var lastDecision: JapaneseVowel? = null
        private val real = DoubleArray(FFT)
        private val imaginary = DoubleArray(FFT)
        private val spectrum = DoubleArray(FFT / 2 + 1)
        private val features = FloatArray(BANDS)
        private val hidden1 = FloatArray(HIDDEN1)
        private val hidden2 = FloatArray(HIDDEN2)
        private val logits = FloatArray(CLASSES)

        fun accept(pcm: FloatArray, offset: Int, length: Int, voiced: Boolean): JapaneseVowel? {
            for (index in offset until offset + length) {
                sum += pcm[index]
                count++
                phase += RATE
                if (phase >= sampleRate) {
                    phase -= sampleRate
                    samples[next] = (sum / count).toFloat()
                    next = (next + 1) % WINDOW
                    filled = minOf(WINDOW, filled + 1)
                    samplesSinceDecision = minOf(WINDOW, samplesSinceDecision + 1)
                    sum = 0.0
                    count = 0
                }
            }
            if (!voiced || filled != WINDOW) {
                lastDecision = null
                return null
            }
            if (samplesSinceDecision < RATE / 100) return lastDecision
            samplesSinceDecision = 0
            lastDecision = classifyWindow()
            return lastDecision
        }

        private fun classifyWindow(): JapaneseVowel? {
            val mean = samples.average()
            val variance = samples.sumOf { (it - mean) * (it - mean) } / WINDOW
            if (!variance.isFinite() || variance < MIN_SIGNAL_VARIANCE) return null

            for (i in 0 until FFT) {
                val reversed = BIT_REVERSE[i]
                real[reversed] = if (i < WINDOW) (samples[(next + i) % WINDOW] - mean) * HANN[i] else 0.0
                imaginary[reversed] = 0.0
            }
            transform()
            for (i in spectrum.indices) spectrum[i] = real[i] * real[i] + imaginary[i] * imaginary[i]
            var total = 0.0
            for (band in features.indices) {
                var energy = 0.0
                for (i in spectrum.indices) energy += MEL_FILTERS[band][i] * spectrum[i]
                features[band] = energy.toFloat()
                total += energy
            }
            if (total <= 1e-12 || !total.isFinite()) return null
            for (i in features.indices) features[i] = ln((features[i] / total).coerceAtLeast(1e-7)).toFloat()

            model.layers[0].apply(features, hidden1, relu = true)
            model.layers[1].apply(hidden1, hidden2, relu = true)
            model.layers[2].apply(hidden2, logits, relu = false)
            val best = logits.indices.maxBy { logits[it] }
            if (best == 0) return null
            val probability = 1.0 / logits.sumOf { exp((it - logits[best]).toDouble()) }
            return JapaneseVowel.entries[best - 1].takeIf { probability >= MIN_PROBABILITY }
        }

        private fun transform() {
            var size = 2
            while (size <= FFT) {
                val half = size / 2
                val step = FFT / size
                for (start in 0 until FFT step size) {
                    for (j in 0 until half) {
                        val left = start + j
                        val right = left + half
                        val c = COS[j * step]
                        val s = SIN[j * step]
                        val r = c * real[right] - s * imaginary[right]
                        val i = s * real[right] + c * imaginary[right]
                        real[right] = real[left] - r
                        imaginary[right] = imaginary[left] - i
                        real[left] += r
                        imaginary[left] += i
                    }
                }
                size *= 2
            }
        }
    }

    companion object {
        const val ASSET_PATH = "sprite_vowel_classifier.bin"
        private const val RATE = 8_000
        private const val WINDOW = 256
        private const val FFT = 512
        private const val BANDS = 32
        private const val HIDDEN1 = 48
        private const val HIDDEN2 = 32
        private const val CLASSES = 6
        private const val MIN_PROBABILITY = 0.60
        private const val MIN_SIGNAL_VARIANCE = 0.004 * 0.004
        private val HANN = DoubleArray(WINDOW) { 0.5 - 0.5 * cos(2 * PI * it / (WINDOW - 1)) }
        private val BIT_REVERSE = IntArray(FFT) { Integer.reverse(it) ushr (32 - 9) }
        private val COS = DoubleArray(FFT / 2) { cos(-2 * PI * it / FFT) }
        private val SIN = DoubleArray(FFT / 2) { sin(-2 * PI * it / FFT) }
        // Identical mel bands and window to scripts/voice/train_sprite_vowel_classifier.py.
        private val MEL_FILTERS = run {
            val low = ln1p(80.0 / 700)
            val high = ln1p(3900.0 / 700)
            val edges = DoubleArray(BANDS + 2) { 700 * expm1(low + (high - low) * it / (BANDS + 1)) }
            Array(BANDS) { band ->
                DoubleArray(FFT / 2 + 1) { bin ->
                    val frequency = bin * RATE.toDouble() / FFT
                    minOf(
                        (frequency - edges[band]) / (edges[band + 1] - edges[band]),
                        (edges[band + 2] - frequency) / (edges[band + 2] - edges[band + 1]),
                    ).coerceAtLeast(0.0)
                }
            }
        }

        fun read(input: InputStream): JapaneseVowelModel = DataInputStream(input.buffered()).use { stream ->
            require(stream.readInt() == 0x4c565731) { "Invalid vowel classifier format" }
            val sizes = intArrayOf(BANDS, HIDDEN1, HIDDEN2, CLASSES)
            require(sizes.all { stream.readInt() == it }) { "Invalid vowel classifier dimensions" }
            val layers = sizes.asList().zipWithNext().map { (from, to) ->
                val weights = FloatArray(from * to) { stream.readFloat() }
                val bias = FloatArray(to) { stream.readFloat() }
                require(weights.all(Float::isFinite) && bias.all(Float::isFinite))
                Layer(weights, bias)
            }
            require(stream.read() == -1) { "Unexpected vowel classifier data" }
            JapaneseVowelModel(layers)
        }
    }
}
