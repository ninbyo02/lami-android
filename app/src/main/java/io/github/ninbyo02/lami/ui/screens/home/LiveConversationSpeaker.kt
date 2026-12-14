package io.github.ninbyo02.lami.ui.screens.home

import android.content.res.AssetManager
import androidx.annotation.Keep
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import io.github.ninbyo02.lami.asr.foundation.vad.VadEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.sqrt

/** The mic worker writes one capture. PCM is read only after that worker has joined. */
internal class LiveSpeakerAudio {
    private val samples = ShortArray(MAX_SAMPLES + STABILITY_TAIL_SAMPLES)
    private val previous = ShortArray(FRAME_SAMPLES)
    @Volatile private var written = 0
    private var transcriptEnd: Int? = null

    fun accept(frame: ShortArray, activity: VadEvent) {
        if (activity == VadEvent.SpeechStarted) append(previous)
        if (activity == VadEvent.SpeechStarted || activity == VadEvent.Speech) append(frame)
        frame.copyInto(previous)
    }

    private fun append(frame: ShortArray) {
        val offset = written
        frame.copyInto(samples, offset % samples.size)
        written = offset + frame.size
    }

    fun position(): Int = written

    /** Exclude background audio during the wait after a stable transcript. */
    fun endNear(position: Int) { transcriptEnd = position + TRANSCRIPT_PADDING_SAMPLES }

    fun waveform(): FloatArray? = waveform(MIN_REFERENCE_SAMPLES)

    fun followUpWaveform(): FloatArray? = waveform(MIN_FOLLOW_UP_SAMPLES)

    private fun waveform(minimum: Int): FloatArray? {
        val end = minOf(written, transcriptEnd ?: written)
        val start = maxOf(0, written - samples.size, end - MAX_SAMPLES)
        if (end - start < minimum) return null
        return FloatArray(end - start) { samples[(start + it) % samples.size] / 32768f }
    }

    fun clear() {
        samples.fill(0)
        previous.fill(0)
        written = 0
        transcriptEnd = null
    }

    private companion object {
        const val FRAME_SAMPLES = 320
        const val MIN_REFERENCE_SAMPLES = 9_600 // 600 ms of speech with pre-roll.
        const val MIN_FOLLOW_UP_SAMPLES = 7_680 // 480 ms with a reference already available.
        const val MAX_SAMPLES = 51_200 // 3.2 s from the current utterance.
        const val STABILITY_TAIL_SAMPLES = 19_200 // Preserve the sample through the 1.2 s stability wait.
        const val TRANSCRIPT_PADDING_SAMPLES = 4_800 // Allow the end of a word to follow a partial result.
    }
}

internal enum class LiveSpeakerMatch { SAME, DIFFERENT, UNCERTAIN }

internal data class LiveFollowUpSpeakerCheck(
    val match: LiveSpeakerMatch,
    val overlap: Boolean = false,
    val retryResult: ChatLiveSpeechResult? = null,
)

internal interface LiveSpeakerVerification {
    val canSeparate: Boolean get() = false
    suspend fun replaceReference(waveform: FloatArray?)
    suspend fun match(waveform: FloatArray?): LiveSpeakerMatch
    suspend fun checkFollowUp(
        waveform: FloatArray?,
        unclearTranscript: Boolean,
        retry: (suspend (FloatArray) -> ChatLiveSpeechResult?)?,
    ): LiveFollowUpSpeakerCheck = LiveFollowUpSpeakerCheck(match(waveform))
}

internal fun liveSpeakerSimilarity(reference: FloatArray?, sample: FloatArray?): Double? {
    if (reference == null || sample == null || reference.size != sample.size) return null
    var dot = 0.0
    var referencePower = 0.0
    var samplePower = 0.0
    for (i in reference.indices) {
        val a = reference[i].toDouble()
        val b = sample[i].toDouble()
        dot += a * b
        referencePower += a * a
        samplePower += b * b
    }
    return (dot / sqrt(referencePower * samplePower)).takeIf(Double::isFinite)
}

private const val DIRECT_SPEAKER_MATCH = 0.62
private const val MIN_RAW_FOLLOW_UP_MATCH = 0.55
private const val MIN_SPEAKER_SIMILARITY = 0.12
private const val MIN_ISOLATED_LEVEL = 0.50
private const val MIN_RAW_OVERLAP_MATCH = 0.32
private const val MIN_ISOLATED_OVERLAP_MATCH = 0.31
private const val MIN_OVERLAP_MATCH_ADVANTAGE = 0.10
private const val MIN_BACKGROUND_LEVEL_SQUARED = 0.25 * 0.25
private const val MIN_QUIET_CALLER_LEVEL = 0.35
private const val MIN_QUIET_CALLER_MATCH = 0.50
private const val MIN_QUIET_CALLER_BACKGROUND_MARGIN = 0.28
private const val MIN_QUIET_CALLER_ISOLATION_GAIN = 0.18
private const val MIN_DOMINANT_BACKGROUND_LEVEL = 0.73
private const val MIN_DOMINANT_BACKGROUND_CALLER_LEVEL = 0.30
private const val MIN_DOMINANT_BACKGROUND_CALLER_MATCH = 0.44
private const val MIN_FOCUSED_FULL_MATCH = 0.38
private const val MIN_FOCUSED_CALLER_MATCH = 0.50
private const val MIN_FOCUSED_GAIN = 0.05
private const val MIN_FOCUSED_BACKGROUND_MARGIN = 0.25
private const val MIN_FOCUSED_MIX_MARGIN = 0.22

internal fun liveSpeakerDecision(
    rawScore: Double?,
    isolatedScore: Double? = null,
    retainedLevel: Double? = null,
    backgroundScore: Double? = null,
): LiveSpeakerMatch {
    val score = rawScore?.takeIf(Double::isFinite) ?: return LiveSpeakerMatch.UNCERTAIN
    if (score >= DIRECT_SPEAKER_MATCH) return LiveSpeakerMatch.SAME
    if (score < MIN_SPEAKER_SIMILARITY) return LiveSpeakerMatch.DIFFERENT
    if (retainedLevel == null) return when {
        score >= MIN_RAW_FOLLOW_UP_MATCH -> LiveSpeakerMatch.SAME
        score < 0.29 -> LiveSpeakerMatch.DIFFERENT
        else -> LiveSpeakerMatch.UNCERTAIN
    }
    return when {
        retainedLevel >= MIN_ISOLATED_LEVEL && isolatedScore != null && isolatedScore >= 0.48 -> LiveSpeakerMatch.SAME
        retainedLevel >= MIN_ISOLATED_LEVEL && score >= MIN_RAW_OVERLAP_MATCH &&
            isolatedScore != null && isolatedScore >= MIN_ISOLATED_OVERLAP_MATCH &&
            backgroundScore != null && isolatedScore - backgroundScore >= MIN_OVERLAP_MATCH_ADVANTAGE -> LiveSpeakerMatch.SAME
        retainedLevel < MIN_ISOLATED_LEVEL && score < 0.29 -> LiveSpeakerMatch.DIFFERENT
        score < 0.29 && isolatedScore != null && isolatedScore < 0.33 -> LiveSpeakerMatch.DIFFERENT
        else -> LiveSpeakerMatch.UNCERTAIN
    }
}

internal fun liveSeparatedFollowUpMatches(
    rawScore: Double,
    isolatedScore: Double?,
    retainedLevel: Double,
    backgroundScore: Double?,
    backgroundLevel: Double = 0.0,
): Boolean {
    if (isolatedScore == null || backgroundScore == null) return false
    val backgroundMargin = isolatedScore - backgroundScore
    val clearerCaller = backgroundMargin >= MIN_QUIET_CALLER_BACKGROUND_MARGIN &&
        isolatedScore - rawScore >= MIN_QUIET_CALLER_ISOLATION_GAIN
    // When the residual accounts for most of the input energy, require both
    // comparisons to support the caller before decoding the separated signal.
    val strongCallerInBoth = rawScore >= 0.40 && isolatedScore >= DIRECT_SPEAKER_MATCH &&
        backgroundMargin >= MIN_QUIET_CALLER_BACKGROUND_MARGIN
    if ((clearerCaller || strongCallerInBoth) && backgroundLevel >= MIN_DOMINANT_BACKGROUND_LEVEL &&
        retainedLevel >= MIN_DOMINANT_BACKGROUND_CALLER_LEVEL &&
        isolatedScore >= MIN_DOMINANT_BACKGROUND_CALLER_MATCH
    ) return true
    if (retainedLevel < MIN_ISOLATED_LEVEL) {
        return clearerCaller && retainedLevel >= MIN_QUIET_CALLER_LEVEL && isolatedScore >= MIN_QUIET_CALLER_MATCH
    }
    if (backgroundMargin < MIN_OVERLAP_MATCH_ADVANTAGE) return false
    if (rawScore < MIN_SPEAKER_SIMILARITY) return isolatedScore >= DIRECT_SPEAKER_MATCH
    return liveSpeakerDecision(rawScore.coerceAtMost(MIN_RAW_FOLLOW_UP_MATCH),
        isolatedScore, retainedLevel, backgroundScore) == LiveSpeakerMatch.SAME
}

/** Remove the best-fitting level of the isolated voice to recover the competing audio. */
internal fun liveSpeakerBackground(mixed: FloatArray, isolated: FloatArray): FloatArray? {
    if (mixed.size != isolated.size) return null
    var mixedPower = 0.0
    var isolatedPower = 0.0
    var crossPower = 0.0
    for (index in mixed.indices) {
        val input = mixed[index].toDouble()
        val voice = isolated[index].toDouble()
        mixedPower += input * input
        isolatedPower += voice * voice
        crossPower += input * voice
    }
    if (isolatedPower <= 0.0 || crossPower <= 0.0) return null
    val projection = crossPower / isolatedPower
    val residualPower = mixedPower - crossPower * projection
    if (!residualPower.isFinite() || residualPower < mixedPower * MIN_BACKGROUND_LEVEL_SQUARED) return null
    val gain = projection.toFloat()
    return FloatArray(mixed.size) { mixed[it] - isolated[it] * gain }
}

/** The strongest sustained voice in the separation, measured against the same window of residual audio. */
internal fun liveCallerFocusRange(voice: FloatArray, background: FloatArray): IntRange? {
    val frameSize = 320
    val frames = voice.size / frameSize
    if (voice.size != background.size || frames < 57) return null
    val window = maxOf(40, frames * 58 / 100)
    val voiceEnergy = DoubleArray(frames + 1)
    val backgroundEnergy = DoubleArray(frames + 1)
    for (frame in 0 until frames) {
        val start = frame * frameSize
        var voicePower = 0.0
        var backgroundPower = 0.0
        for (i in start until start + frameSize) {
            voicePower += voice[i].toDouble() * voice[i]
            backgroundPower += background[i].toDouble() * background[i]
        }
        voiceEnergy[frame + 1] = voiceEnergy[frame] + voicePower
        backgroundEnergy[frame + 1] = backgroundEnergy[frame] + backgroundPower
    }
    val starts = 0..(frames - window)
    val strongest = starts.maxOf { voiceEnergy[it + window] - voiceEnergy[it] }
    if (strongest <= 0.0) return null
    val start = starts.asSequence().filter { voiceEnergy[it + window] - voiceEnergy[it] >= strongest * 0.50 }
        .maxByOrNull { (voiceEnergy[it + window] - voiceEnergy[it]) /
            (backgroundEnergy[it + window] - backgroundEnergy[it]).coerceAtLeast(1e-7) } ?: return null
    return (start * frameSize) until (start + window) * frameSize
}

/** Owned by one listening loop. No input, embeddings or identifiers leave the process. */
internal class LiveConversationSpeaker(private val assets: AssetManager) : LiveSpeakerVerification {
    private var extractor: SpeakerEmbeddingExtractor? = null
    private var unavailable = false
    private var reference: FloatArray? = null
    private var isolation: LiveSpeakerIsolation? = null
    private var isolationUnavailable = false

    override val canSeparate: Boolean get() = reference != null && isolation != null

    override suspend fun replaceReference(waveform: FloatArray?) {
        withContext(Dispatchers.Default) {
            reference?.fill(0f)
            reference = waveform?.let(::embed)
            useIsolation {
                if (waveform != null && reference != null) {
                    val engine = isolation ?: LiveSpeakerIsolation(assets).also { isolation = it }
                    engine.enroll(waveform)
                } else isolation?.enroll(null)
            }
        }
    }

    override suspend fun match(waveform: FloatArray?): LiveSpeakerMatch =
        checkFollowUp(waveform, unclearTranscript = false, retry = null).match

    override suspend fun checkFollowUp(
        waveform: FloatArray?,
        unclearTranscript: Boolean,
        retry: (suspend (FloatArray) -> ChatLiveSpeechResult?)?,
    ): LiveFollowUpSpeakerCheck = withContext(Dispatchers.Default) {
        val uncertain = LiveFollowUpSpeakerCheck(LiveSpeakerMatch.UNCERTAIN)
        val profile = reference ?: return@withContext uncertain
        if (waveform == null) return@withContext uncertain
        val raw = score(profile, waveform) ?: return@withContext uncertain
        val rawDecision = LiveFollowUpSpeakerCheck(liveSpeakerDecision(raw))
        val unclearWords = retry != null && unclearTranscript
        if (retry == null && raw < MIN_SPEAKER_SIMILARITY ||
            !unclearWords && raw >= DIRECT_SPEAKER_MATCH
        ) return@withContext rawDecision
        val separated = useIsolation { isolation?.isolate(waveform) }
            ?: return@withContext rawDecision
        try {
            val mixedPower = power(waveform).coerceAtLeast(1e-12)
            val remaining = sqrt(power(separated) / mixedPower)
            if (!remaining.isFinite()) return@withContext rawDecision
            val minLevel = if (retry == null) MIN_ISOLATED_LEVEL else MIN_DOMINANT_BACKGROUND_CALLER_LEVEL
            val confirmed = if (remaining >= minLevel) score(profile, separated) else null
            val initial = LiveFollowUpSpeakerCheck(liveSpeakerDecision(raw, confirmed, remaining))
            val needsContrast = initial.match == LiveSpeakerMatch.UNCERTAIN && raw >= MIN_RAW_OVERLAP_MATCH &&
                remaining >= MIN_ISOLATED_LEVEL && confirmed != null && confirmed >= MIN_ISOLATED_OVERLAP_MATCH
            val checkForRetry = retry != null && (unclearTranscript || initial.match != LiveSpeakerMatch.SAME)
            if (!needsContrast && !checkForRetry) return@withContext initial

            val background = liveSpeakerBackground(waveform, separated) ?: return@withContext initial
            val (match, callerIsolated) = try {
                val comparable = confirmed != null && confirmed >= MIN_ISOLATED_OVERLAP_MATCH
                val backgroundScore = if (comparable) score(profile, background) else null
                val backgroundLevel = if (retry != null && confirmed != null && confirmed >= MIN_FOCUSED_FULL_MATCH) {
                    sqrt(power(background) / mixedPower)
                } else 0.0
                val match = liveSpeakerDecision(raw, confirmed, remaining, backgroundScore)
                val callerIsolated = liveSeparatedFollowUpMatches(raw, confirmed, remaining, backgroundScore, backgroundLevel) ||
                    checkForRetry && (unclearTranscript || match != LiveSpeakerMatch.SAME) &&
                    confirmed != null && confirmed >= MIN_FOCUSED_FULL_MATCH &&
                    remaining >= MIN_DOMINANT_BACKGROUND_CALLER_LEVEL &&
                    backgroundLevel >= MIN_DOMINANT_BACKGROUND_LEVEL &&
                    focusConfirmsCaller(profile, waveform, separated, background, confirmed)
                match to callerIsolated
            } finally {
                background.fill(0f)
            }
            ensureActive()
            val retryResult = if (callerIsolated && (unclearTranscript || match != LiveSpeakerMatch.SAME)) {
                retry?.invoke(separated)
            } else null
            val checkedMatch = when {
                retryResult != null -> LiveSpeakerMatch.SAME
                unclearWords && match == LiveSpeakerMatch.SAME && !callerIsolated -> LiveSpeakerMatch.UNCERTAIN
                else -> match
            }
            LiveFollowUpSpeakerCheck(checkedMatch, overlap = true, retryResult = retryResult)
        } finally {
            separated.fill(0f)
        }
    }

    private fun focusConfirmsCaller(
        profile: FloatArray,
        mixed: FloatArray,
        isolated: FloatArray,
        background: FloatArray,
        fullMatch: Double,
    ): Boolean {
        val range = liveCallerFocusRange(isolated, background) ?: return false
        val focused = focusedScore(profile, isolated, range) ?: return false
        if (focused < MIN_FOCUSED_CALLER_MATCH || focused - fullMatch < MIN_FOCUSED_GAIN) return false
        val competing = focusedScore(profile, background, range) ?: return false
        if (focused - competing < MIN_FOCUSED_BACKGROUND_MARGIN) return false
        val mixture = focusedScore(profile, mixed, range) ?: return false
        return focused - mixture >= MIN_FOCUSED_MIX_MARGIN
    }

    private fun focusedScore(profile: FloatArray, waveform: FloatArray, range: IntRange): Double? {
        val samples = waveform.copyOfRange(range.first, range.last + 1)
        return try { score(profile, samples) } finally { samples.fill(0f) }
    }

    private fun score(profile: FloatArray, waveform: FloatArray): Double? {
        val sample = embed(waveform)
        return try {
            liveSpeakerSimilarity(profile, sample)
        } finally {
            sample?.fill(0f)
        }
    }

    private fun power(samples: FloatArray): Double = samples.sumOf { value -> value.toDouble() * value }

    private fun <T> useIsolation(block: () -> T): T? {
        if (isolationUnavailable) return null
        return try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            disableIsolation()
            null
        } catch (_: LinkageError) {
            disableIsolation()
            null
        }
    }

    private fun disableIsolation() {
        isolationUnavailable = true
        isolation?.close()
        isolation = null
    }

    private fun embed(waveform: FloatArray): FloatArray? {
        if (unavailable) return null
        return try {
            val engine = extractor ?: load().also { extractor = it }
            val stream = engine.createStream()
            try {
                stream.acceptWaveform(waveform, ChatLiveSpeechAudioSource.SAMPLE_RATE)
                stream.inputFinished()
                if (engine.isReady(stream)) engine.compute(stream) else null
            } finally {
                stream.release()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            unavailable = true
            null
        } catch (_: LinkageError) {
            unavailable = true
            null
        }
    }

    private fun load(): SpeakerEmbeddingExtractor {
        assets.open(MODEL).use { } // Check before invoking the native asset loader.
        return SpeakerEmbeddingExtractor(assets, SpeakerEmbeddingExtractorConfig(
            model = MODEL, numThreads = 1, debug = false, provider = "cpu",
        ))
    }

    suspend fun close() = withContext(Dispatchers.Default) {
        reference?.fill(0f)
        reference = null
        disableIsolation()
        extractor?.release()
        extractor = null
    }

    private companion object {
        const val MODEL = "live_speaker/campplus.onnx"
    }
}

@Keep
internal class LiveSpeakerIsolation(assets: AssetManager) : AutoCloseable {
    private var handle: Long

    init {
        System.loadLibrary("lami_live_speaker_isolation")
        handle = nativeOpen(assets)
        check(handle != 0L)
    }

    fun enroll(waveform: FloatArray?) = nativeEnroll(handle, waveform)
    fun isolate(waveform: FloatArray): FloatArray = nativeIsolate(handle, waveform)

    override fun close() {
        val opened = handle
        handle = 0L
        if (opened != 0L) nativeClose(opened)
    }

    private external fun nativeOpen(assets: AssetManager): Long
    private external fun nativeEnroll(handle: Long, waveform: FloatArray?)
    private external fun nativeIsolate(handle: Long, waveform: FloatArray): FloatArray
    private external fun nativeClose(handle: Long)
}
