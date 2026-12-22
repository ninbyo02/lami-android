package io.github.ninbyo02.lami.tts

import io.github.ninbyo02.lami.data.JapaneseVowel
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs

internal enum class LiveVoiceOutput { PCM_REPLY, ANDROID_REPLY, CUE }
internal enum class LiveVoiceMouth { CLOSED, SMALL, OPEN }

internal data class LiveVoicePlaybackState(
    val output: LiveVoiceOutput? = null,
    val mouth: LiveVoiceMouth = LiveVoiceMouth.CLOSED,
    val isSentencePause: Boolean = false,
    val replyExpression: LiveReplyExpressionCue? = null,
    val vowel: JapaneseVowel? = null,
)

/** Output workers and the UI share ownership only for the current reply or cue. */
internal class LiveVoicePlayback(private val loadVowelModel: () -> JapaneseVowelModel? = { null }) {
    private val mutableState = MutableStateFlow(LiveVoicePlaybackState())
    val state = mutableState.asStateFlow()
    private var current: Track? = null

    fun vowelModel(): JapaneseVowelModel? = loadVowelModel()

    inner class Track internal constructor(val output: LiveVoiceOutput) : AbstractCoroutineContextElement(Key), AutoCloseable {
        fun vowelEstimator(sampleRate: Int): JapaneseVowelModel.Estimator? = vowelModel()?.estimator(sampleRate)

        fun present(
            mouth: LiveVoiceMouth,
            isSentencePause: Boolean = false,
            replyExpression: LiveReplyExpressionCue? = null,
            vowel: JapaneseVowel? = null,
        ) = update(this, mouth, isSentencePause, replyExpression, vowel)

        override fun close() = release(this)
    }

    @Synchronized fun begin(output: LiveVoiceOutput): Track? {
        if (output == LiveVoiceOutput.CUE && current?.output?.let { it != LiveVoiceOutput.CUE } == true) return null
        mutableState.value = LiveVoicePlaybackState()
        return Track(output).also { current = it }
    }

    @Synchronized private fun update(
        track: Track,
        mouth: LiveVoiceMouth,
        isSentencePause: Boolean,
        replyExpression: LiveReplyExpressionCue?,
        vowel: JapaneseVowel?,
    ) {
        if (current !== track || mutableState.value.output == null && mouth == LiveVoiceMouth.CLOSED) return
        mutableState.value = LiveVoicePlaybackState(track.output, mouth, isSentencePause,
            replyExpression.takeIf { track.output == LiveVoiceOutput.PCM_REPLY },
            vowel.takeIf { mouth != LiveVoiceMouth.CLOSED && !isSentencePause })
    }

    @Synchronized private fun release(track: Track) {
        if (current === track) clear()
    }

    @Synchronized fun clear() {
        current = null
        mutableState.value = LiveVoicePlaybackState()
    }

    companion object Key : CoroutineContext.Key<Track>
}

/** Shows the existing quiet interval after a sentence, using frame offsets in the emitted PCM. */
internal class LivePcmSentencePauses(
    val resumeAfterSentence: Int? = null,
    val trackSynthesisPace: Boolean = false,
) : AbstractCoroutineContextElement(Key) {
    private class Pause(val firstQuietFrame: Long, val sentence: Int) {
        @Volatile var nextVoiceFrame: Long = Long.MAX_VALUE
    }
    private data class ExpressionStart(val frame: Long, val cue: LiveReplyExpressionCue?)
    private data class SynthesisTiming(val codePoints: Int, val firstAudioMs: Long)

    private val pauses = ConcurrentLinkedQueue<Pause>()
    private val expressionStarts = ConcurrentLinkedQueue<ExpressionStart>()
    // Only the PCM producer updates offsets and pending markers. Playback consumes the published markers.
    @Volatile private var sentFrames = 0L
    @Volatile private var playedFrames = 0L
    @Volatile private var synthesisTiming: SynthesisTiming? = null
    private var lastVoiceFrame = 0L
    private var pending: Pause? = null
    private var sentence = resumeAfterSentence ?: 0
    private var pendingExpression: LiveReplyExpressionCue? = null
    private var publishExpression = false
    var needsSentenceOpening = true
        private set
    private var presentedExpression: LiveReplyExpressionCue? = null
    @Volatile private var presentedFrames = false
    @Volatile private var plannedSentences: Int? = null
    @Volatile private var finished = false
    @Volatile var completedSentences = sentence
        private set

    fun interruptionPoint(): Int? = completedSentences.takeIf { completed ->
        !finished && (presentedFrames || resumeAfterSentence != null) &&
            (plannedSentences?.let { completed < it } != false)
    }

    fun prepareSentenceOpening(text: String) {
        if (!needsSentenceOpening) return
        needsSentenceOpening = false
        pendingExpression = liveReplyExpressionCue(text)
        publishExpression = true
    }

    fun queue(samples: FloatArray) {
        val last = samples.indexOfLast { abs(it) >= LIVE_PCM_VOICE_THRESHOLD }
        if (last >= 0) {
            if (pending != null || publishExpression) {
                val first = samples.indexOfFirst { abs(it) >= LIVE_PCM_VOICE_THRESHOLD }
                val firstVoiceFrame = sentFrames + first + 1
                pending?.nextVoiceFrame = firstVoiceFrame
                pending = null
                if (publishExpression) {
                    expressionStarts.add(ExpressionStart(firstVoiceFrame, pendingExpression))
                    pendingExpression = null
                    publishExpression = false
                }
            }
            lastVoiceFrame = sentFrames + last + 1
        }
        sentFrames += samples.size
    }

    fun endSentence() {
        needsSentenceOpening = true
        pendingExpression = null
        publishExpression = false
        sentence++
        if (lastVoiceFrame == 0L || pending != null) return
        val pause = Pause(lastVoiceFrame + 1, sentence)
        pending = pause
        pauses.add(pause)
    }

    fun finishSpeech() {
        // An unpunctuated final sentence is also complete once its last voice frame has played.
        if (lastVoiceFrame > 0L && pending == null) endSentence()
        plannedSentences = sentence
    }

    fun finishPlayback() {
        finished = true
    }

    fun recordFirstAudioTime(codePoints: Int, elapsedMs: Long) {
        if (trackSynthesisPace && codePoints >= MIN_CONTINUATION_CODE_POINTS && elapsedMs > 0) {
            synthesisTiming = SynthesisTiming(codePoints, elapsedMs)
        }
    }

    fun nextClauseLimit(): Int? {
        val timing = synthesisTiming ?: return null
        val played = playedFrames.takeIf { it > 0 } ?: return null
        val bufferedMs = (sentFrames - played).coerceAtLeast(0) * 1_000 / LamiPcmContract.SAMPLE_RATE
        // Keep a short margin for playback progress and synthesis scheduling.
        val room = (bufferedMs - 80).coerceAtLeast(0) * timing.codePoints / timing.firstAudioMs
        // With enough queued audio, give the decoder time to finish the whole sentence.
        return if (room >= MAX_CONTINUATION_CODE_POINTS) null else room.coerceAtLeast(MIN_CONTINUATION_CODE_POINTS.toLong()).toInt()
    }

    fun isPausedAt(playedFrame: Long): Boolean {
        if (playedFrame > 0L) {
            presentedFrames = true
            if (trackSynthesisPace) playedFrames = playedFrame
        }
        while (true) {
            val pause = pauses.peek() ?: return false
            if (playedFrame >= pause.firstQuietFrame - 1) completedSentences = pause.sentence
            if (playedFrame < pause.nextVoiceFrame) return playedFrame >= pause.firstQuietFrame
            pauses.poll()
        }
    }

    fun expressionAt(playedFrame: Long): LiveReplyExpressionCue? {
        while (true) {
            val start = expressionStarts.peek() ?: break
            if (playedFrame < start.frame) break
            presentedExpression = start.cue
            expressionStarts.poll()
        }
        return presentedExpression
    }

    companion object Key : CoroutineContext.Key<LivePcmSentencePauses> {
        const val MIN_CONTINUATION_CODE_POINTS = 6
        const val MAX_CONTINUATION_CODE_POINTS = 32
    }
}

internal const val PCM_MOUTH_SILENCE_HOLD_MS = 55L
internal const val PCM_MOUTH_STALL_MS = 80L

internal data class PcmMouthSegment(
    val first: Long,
    val last: Long,
    val mouth: LiveVoiceMouth,
    val vowel: JapaneseVowel?,
)

/** Summarize PCM already submitted for playback, in its native sample coordinates. */
internal class PcmMouthAnalyzer(
    private val sampleRate: Int,
    private val vowelEstimator: JapaneseVowelModel.Estimator? = null,
) {
    var submittedFrames = 0L
        private set

    fun queue(samples: FloatArray, offset: Int, count: Int, onSegment: (PcmMouthSegment) -> Unit) {
        val end = offset + count
        var start = offset
        while (start < end) {
            val endOfSegment = minOf(end, start + sampleRate / 50)
            var first = -1
            var last = -1
            var energy = 0f
            for (index in start until endOfSegment) {
                val sample = samples[index]
                if (abs(sample) >= LIVE_PCM_VOICE_THRESHOLD) {
                    if (first < 0) first = index
                    last = index
                }
                energy += sample * sample
            }
            val vowel = vowelEstimator?.accept(samples, start, endOfSegment - start, voiced = first >= 0)
            if (first >= 0) {
                val meanSquare = energy / (endOfSegment - start)
                val mouth = if (meanSquare >= WIDE_MOUTH_MEAN_SQUARE) LiveVoiceMouth.OPEN else LiveVoiceMouth.SMALL
                onSegment(PcmMouthSegment(submittedFrames + first - offset + 1,
                    submittedFrames + last - offset + 1, mouth, vowel))
            }
            start = endOfSegment
        }
        submittedFrames += count
    }

    private companion object {
        const val WIDE_MOUTH_MEAN_SQUARE = 0.01f
    }
}

/** The streaming AudioTrack queue retains only poses which have not yet been presented. */
internal class LivePcmMouthTimeline(
    private val sampleRate: Int = LamiPcmContract.SAMPLE_RATE,
    private val sentencePauses: LivePcmSentencePauses? = null,
    vowelEstimator: JapaneseVowelModel.Estimator? = null,
) {
    private val analyzer = PcmMouthAnalyzer(sampleRate, vowelEstimator)
    private val queued = ArrayDeque<PcmMouthSegment>()
    private var latest: PcmMouthSegment? = null
    private var played = 0L
    private var advancedAt = 0L
    var isSentencePause = false
        private set
    var replyExpression: LiveReplyExpressionCue? = null
        private set
    var vowel: JapaneseVowel? = null
        private set

    fun queue(samples: FloatArray, offset: Int, count: Int) {
        analyzer.queue(samples, offset, count, queued::addLast)
    }

    fun presented(frame: Long, now: Long): LiveVoiceMouth {
        vowel = null
        if (frame > played) {
            played = frame
            advancedAt = now
        }
        while (queued.firstOrNull()?.let { it.first <= played } == true) latest = queued.removeFirst()
        val canonicalFrame = played * LamiPcmContract.SAMPLE_RATE / sampleRate
        isSentencePause = sentencePauses?.isPausedAt(canonicalFrame) == true
        replyExpression = sentencePauses?.expressionAt(canonicalFrame)
        if (isSentencePause) return LiveVoiceMouth.CLOSED
        val segment = latest ?: return LiveVoiceMouth.CLOSED
        return if (played - segment.last <= sampleRate * PCM_MOUTH_SILENCE_HOLD_MS / 1_000 && now - advancedAt < PCM_MOUTH_STALL_MS) {
            vowel = segment.vowel
            segment.mouth
        } else LiveVoiceMouth.CLOSED
    }

}
