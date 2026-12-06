package io.github.ninbyo02.lami.tts

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Bounded diagnostic scheduler. Past decode timing cannot guarantee against a future stall. */
internal data class QwenCodesFirstPcmConfig(
    val sampleRate: Int = 24_000,
    val samplesPerFrame: Int = 1_920,
    val codeGroups: Int = 16,
    val maxFrames: Int = 128,
    val batchFrames: Int = 8,
    val reserveMillis: Long = 1_280,
    val safetyFactor: Double = 1.25,
    val schedulingMarginMillis: Long = 480,
) {
    init {
        require(sampleRate > 0 && samplesPerFrame > 0)
        require(maxFrames in 1..128 && codeGroups in 1..16)
        require(batchFrames in 1..min(8, maxFrames))
        require(samplesPerFrame <= Int.MAX_VALUE / maxFrames)
        require(reserveMillis > 0 && schedulingMarginMillis >= 0)
        require(safetyFactor.isFinite() && safetyFactor >= 1.0)
    }
}

internal data class QwenCodesFirstPcmReport(
    val totalFrames: Int,
    val firstEmitAfterDecodedFrames: Int,
    val emittedSamples: Int,
    val observedFullBatchesAtRelease: Int,
    val worstNanosPerFrameAtRelease: Double,
)

/**
 * Collects codebook-major codec batches before any waveform work, retaining at most128×16 codes.
 * Decoder state spans all8-frame batches. No sample alteration, fallback or emission retry occurs.
 */
internal suspend fun streamQwenCodesFirstPcm(
    config: QwenCodesFirstPcmConfig = QwenCodesFirstPcmConfig(),
    checkActive: suspend () -> Unit,
    generate: suspend (suspend (LongArray) -> Unit) -> Unit,
    resetDecoder: () -> Unit,
    decodeBatch: (LongArray) -> FloatArray,
    emit: suspend (FloatArray) -> Unit,
    allowPartialPlayback: Boolean = true,
    nowNanos: () -> Long = System::nanoTime,
): QwenCodesFirstPcmReport {
    suspend fun active() {
        currentCoroutineContext().ensureActive()
        checkActive()
    }
    val codes = LongArray(config.maxFrames * config.codeGroups)
    var totalFrames = 0
    active()
    generate { batch ->
        active()
        require(batch.isNotEmpty() && batch.size % config.codeGroups == 0) { "Malformed codec batch" }
        val count = batch.size / config.codeGroups
        require(count <= config.maxFrames - totalFrames) { "Codes-first codec capacity exceeded" }
        for (group in 0 until config.codeGroups) {
            batch.copyInto(codes, group * config.maxFrames + totalFrames,
                group * count, (group + 1) * count)
        }
        totalFrames += count
    }
    active()
    require(totalFrames > 0) { "No codec frames produced" }
    resetDecoder()
    active()

    val buffered = ArrayList<FloatArray>((totalFrames + config.batchFrames - 1) / config.batchFrames)
    var bufferedSamples = 0
    var decodedFrames = 0
    var fullObservations = 0
    var worstNanosPerFrame = 0.0
    var started = false
    var hasAudiblePcm = false
    var firstEmitAfterFrames = 0
    var observationsAtRelease = 0
    var worstAtRelease = 0.0
    var emittedSamples = 0

    fun ready(): Boolean {
        if (!hasAudiblePcm) return false
        if (decodedFrames == totalFrames) return true
        if (!allowPartialPlayback || fullObservations < 2 ||
            bufferedSamples.toDouble() * 1000.0 < config.reserveMillis * config.sampleRate.toDouble()) return false
        val predictedPerFrame = worstNanosPerFrame * config.safetyFactor
        if (!predictedPerFrame.isFinite() || predictedPerFrame <= 0.0) return false
        val audioNanosPerFrame = config.samplesPerFrame.toDouble() * 1e9 / config.sampleRate
        val margin = config.schedulingMarginMillis.toDouble() * 1e6
        val predictedRemaining = (totalFrames - decodedFrames) * predictedPerFrame
        if (!predictedRemaining.isFinite() ||
            predictedRemaining > totalFrames * audioNanosPerFrame - margin) return false
        // Every remaining chunk must arrive before playback exhausts the preceding chunks.
        var futureDecodedFrames = decodedFrames
        var predictedWall = 0.0
        while (futureDecodedFrames < totalFrames) {
            val nextCount = min(config.batchFrames, totalFrames - futureDecodedFrames)
            predictedWall += nextCount * predictedPerFrame
            if (!predictedWall.isFinite() ||
                predictedWall > futureDecodedFrames * audioNanosPerFrame - margin) return false
            futureDecodedFrames += nextCount
        }
        return true
    }

    suspend fun deliver(samples: FloatArray) {
        active()
        emit(samples)
        emittedSamples += samples.size
    }

    while (decodedFrames < totalFrames) {
        active()
        val count = min(config.batchFrames, totalFrames - decodedFrames)
        val batch = LongArray(count * config.codeGroups)
        for (group in 0 until config.codeGroups) {
            val from = group * config.maxFrames + decodedFrames
            codes.copyInto(batch, group * count, from, from + count)
        }
        val start = nowNanos()
        val samples = decodeBatch(batch)
        val end = nowNanos()
        require(end >= start) { "Decoder clock moved backwards" }
        require(samples.size == count * config.samplesPerFrame) { "Unexpected decoder sample count" }
        for (sample in samples) {
            require(sample.isFinite()) { "Non-finite decoder sample" }
            if (abs(sample) > 0.00001f) hasAudiblePcm = true
        }
        active()
        decodedFrames += count
        if (count == config.batchFrames) {
            fullObservations++
            worstNanosPerFrame = max(worstNanosPerFrame, (end - start).toDouble() / count)
        }
        if (started) {
            deliver(samples)
        } else {
            buffered += samples
            bufferedSamples += samples.size
            if (ready()) {
                started = true
                firstEmitAfterFrames = decodedFrames
                observationsAtRelease = fullObservations
                worstAtRelease = worstNanosPerFrame
                for (part in buffered) deliver(part)
                buffered.clear()
                bufferedSamples = 0
            }
        }
    }
    check(hasAudiblePcm) { "Decoder produced entirely silent audio" }
    check(started && emittedSamples == totalFrames * config.samplesPerFrame)
    return QwenCodesFirstPcmReport(totalFrames, firstEmitAfterFrames, emittedSamples,
        observationsAtRelease, worstAtRelease)
}
