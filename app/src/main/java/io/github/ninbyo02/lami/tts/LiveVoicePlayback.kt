package io.github.ninbyo02.lami.tts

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
)

/** Output workers and the UI share ownership only for the current reply or cue. */
internal class LiveVoicePlayback {
    private val mutableState = MutableStateFlow(LiveVoicePlaybackState())
    val state = mutableState.asStateFlow()
    private var current: Track? = null

    inner class Track internal constructor(val output: LiveVoiceOutput) : AbstractCoroutineContextElement(Key), AutoCloseable {
        fun present(mouth: LiveVoiceMouth) = update(this, mouth)
        override fun close() = release(this)
    }

    @Synchronized fun begin(output: LiveVoiceOutput): Track? {
        if (output == LiveVoiceOutput.CUE && current?.output?.let { it != LiveVoiceOutput.CUE } == true) return null
        mutableState.value = LiveVoicePlaybackState()
        return Track(output).also { current = it }
    }

    @Synchronized private fun update(track: Track, mouth: LiveVoiceMouth) {
        if (current !== track || mutableState.value.output == null && mouth == LiveVoiceMouth.CLOSED) return
        mutableState.value = LiveVoicePlaybackState(track.output, mouth)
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
internal class LivePcmSentencePauses(val resumeAfterSentence: Int? = null) : AbstractCoroutineContextElement(Key) {
    private class Pause(val firstQuietFrame: Long, val sentence: Int) {
        @Volatile var nextVoiceFrame: Long = Long.MAX_VALUE
    }

    private val pauses = ConcurrentLinkedQueue<Pause>()
    // Only the PCM producer updates these. Playback consumes the published pauses.
    private var sentFrames = 0L
    private var lastVoiceFrame = 0L
    private var pending: Pause? = null
    private var sentence = resumeAfterSentence ?: 0
    @Volatile private var presentedFrames = false
    @Volatile private var plannedSentences: Int? = null
    @Volatile private var finished = false
    @Volatile var completedSentences = sentence
        private set

    fun interruptionPoint(): Int? = completedSentences.takeIf { completed ->
        !finished && (presentedFrames || resumeAfterSentence != null) &&
            (plannedSentences?.let { completed < it } != false)
    }

    fun queue(samples: FloatArray) {
        val last = samples.indexOfLast { abs(it) >= LIVE_PCM_VOICE_THRESHOLD }
        if (last >= 0) {
            pending?.let { pause ->
                val first = samples.indexOfFirst { abs(it) >= LIVE_PCM_VOICE_THRESHOLD }
                pause.nextVoiceFrame = sentFrames + first + 1
                pending = null
            }
            lastVoiceFrame = sentFrames + last + 1
        }
        sentFrames += samples.size
    }

    fun endSentence() {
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

    fun isPausedAt(playedFrame: Long): Boolean {
        if (playedFrame > 0L) presentedFrames = true
        while (true) {
            val pause = pauses.peek() ?: return false
            if (playedFrame >= pause.firstQuietFrame - 1) completedSentences = pause.sentence
            if (playedFrame < pause.nextVoiceFrame) return playedFrame >= pause.firstQuietFrame
            pauses.poll()
        }
    }

    companion object Key : CoroutineContext.Key<LivePcmSentencePauses>
}

/** Summarize the frames accepted by AudioTrack. The queue holds levels and offsets only. */
internal class LivePcmMouthTimeline(
    private val sampleRate: Int = LamiPcmContract.SAMPLE_RATE,
    private val sentencePauses: LivePcmSentencePauses? = null,
) {
    private data class Segment(val first: Long, val last: Long, val mouth: LiveVoiceMouth)

    private val queued = ArrayDeque<Segment>()
    private var submitted = 0L
    private var latest: Segment? = null
    private var played = 0L
    private var advancedAt = 0L

    fun queue(samples: FloatArray, offset: Int, count: Int) {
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
            if (first >= 0) {
                val meanSquare = energy / (endOfSegment - start)
                val mouth = if (meanSquare >= WIDE_MOUTH_MEAN_SQUARE) LiveVoiceMouth.OPEN else LiveVoiceMouth.SMALL
                queued.addLast(Segment(submitted + first - offset + 1, submitted + last - offset + 1, mouth))
            }
            start = endOfSegment
        }
        submitted += count
    }

    fun presented(frame: Long, now: Long): LiveVoiceMouth {
        if (frame > played) {
            played = frame
            advancedAt = now
        }
        while (queued.firstOrNull()?.let { it.first <= played } == true) latest = queued.removeFirst()
        if (sentencePauses?.isPausedAt(played) == true) return LiveVoiceMouth.CLOSED
        val segment = latest ?: return LiveVoiceMouth.CLOSED
        return if (played - segment.last <= sampleRate * SILENCE_HOLD_MS / 1_000 && now - advancedAt < STALL_MS) {
            segment.mouth
        } else LiveVoiceMouth.CLOSED
    }

    private companion object {
        const val WIDE_MOUTH_MEAN_SQUARE = 0.01f
        const val SILENCE_HOLD_MS = 55L
        const val STALL_MS = 80L
    }
}
