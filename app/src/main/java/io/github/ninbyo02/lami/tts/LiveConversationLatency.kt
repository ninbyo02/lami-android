package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class LiveLatencyPhase { PREPARING, OBSERVING, SEARCHING, ANSWERING, ACTION }
internal enum class LiveLatencyStatus { PROCESSING, COMPLETED, NO_AUDIO, INTERRUPTED, FAILED }
internal enum class LiveLatencyMetric {
    RECOGNITION, PREPARATION, OBSERVATION, SEARCH, ANSWER, ACTION, FIRST_TOKEN, VOICE_PREPARATION,
    VOICE_SYNTHESIS, OUTPUT_WAIT, ANSWER_READY, OUTPUT_START, VOICE_QUEUE, VOICE_EXECUTION_WAIT,
}
internal data class LiveVoiceRequests(val npu: Int, val cpu: Int)
internal data class LiveLatencySnapshot(
    val status: LiveLatencyStatus,
    val phase: LiveLatencyPhase?,
    val durationsMs: Map<LiveLatencyMetric, Long>,
    val searchAttempts: Int,
    val answerAttempts: Int,
    val outputObserved: Boolean,
    val underruns: Int?,
    val anchorKnown: Boolean,
    val voiceRequests: LiveVoiceRequests? = null,
)

/** Numeric, memory-only measurements for the latest turn. Old or stopped turns cannot update the screen. */
internal class LiveConversationLatency(private val clock: () -> Long) {
    private class Turn(val id: Long, val anchor: Long?, val startedAt: Long, var audioExpected: Boolean) {
        val events = mutableMapOf<String, Long>()
        val durations = mutableMapOf<LiveLatencyMetric, Long>()
        var phase: LiveLatencyPhase? = null
        var phaseAt = startedAt
        var searches = 0
        var answers = 0
        var output = false
        var underruns: Int? = null
        var npuRequests = 0
        var cpuRequests = 0
        var status = LiveLatencyStatus.PROCESSING
    }
    private var serial = 0L
    private var turn: Turn? = null
    private val mutable = MutableStateFlow<LiveLatencySnapshot?>(null)
    val snapshot: StateFlow<LiveLatencySnapshot?> = mutable.asStateFlow()

    @Synchronized fun begin(anchor: Long?, audioExpected: Boolean): LiveLatencyTurn {
        val now = clock()
        val current = Turn(++serial, anchor?.takeIf { it in 0..now }, now, audioExpected)
        turn = current
        publish(current)
        return LiveLatencyTurn(this, current.id, clock)
    }

    @Synchronized fun clear() { serial++; turn = null; mutable.value = null }

    @Synchronized internal fun phase(id: Long, next: LiveLatencyPhase, at: Long) {
        val current = current(id, at) ?: return
        if (at < current.phaseAt) return
        closePhase(current, at)
        current.phase = next; current.phaseAt = at
        if (next == LiveLatencyPhase.SEARCHING) current.searches++
        if (next == LiveLatencyPhase.ANSWERING) {
            current.answers++
            current.events.remove("answer_first_token")
            current.durations.remove(LiveLatencyMetric.FIRST_TOKEN)
        }
        publish(current)
    }

    @Synchronized internal fun mark(id: Long, stage: String, at: Long, status: String? = null, underruns: Int? = null) {
        val current = current(id, at) ?: return
        if (stage !in STAGES) return
        if (stage in setOf("answer_first_token", "inference_finished", "answer_ready") && at < current.phaseAt) return
        val first = current.events.putIfAbsent(stage, at) == null
        fun span(metric: LiveLatencyMetric, from: String, to: String) {
            val start = current.events[from] ?: return
            val end = current.events[to] ?: return
            if (end >= start) current.durations[metric] = end - start
        }
        if (first) when (stage) {
            "question_accepted" -> {
                current.anchor?.let { current.durations[LiveLatencyMetric.RECOGNITION] = at - it }
                current.phase = LiveLatencyPhase.PREPARING; current.phaseAt = at
            }
            "answer_first_token" -> if (current.phase == LiveLatencyPhase.ANSWERING && at >= current.phaseAt) {
                current.durations[LiveLatencyMetric.FIRST_TOKEN] = at - current.phaseAt
            }
            "inference_finished" -> closePhase(current, at)
            "answer_ready" -> {
                closePhase(current, at)
                current.anchor?.let { current.durations[LiveLatencyMetric.ANSWER_READY] = at - it }
            }
            "audio_presented" -> {
                current.output = true
                current.anchor?.let { current.durations[LiveLatencyMetric.OUTPUT_START] = at - it }
            }
        }
        span(LiveLatencyMetric.VOICE_PREPARATION, "tts_prepare_start", "tts_prepare_end")
        span(LiveLatencyMetric.VOICE_QUEUE, "tts_queued", "tts_prepare_start")
        span(LiveLatencyMetric.VOICE_EXECUTION_WAIT, "supertonic_mutex_wait_start", "supertonic_mutex_wait_end")
        span(LiveLatencyMetric.VOICE_SYNTHESIS, "tts_synthesis_start", "tts_first_pcm")
        span(LiveLatencyMetric.OUTPUT_WAIT, "tts_first_pcm", "audio_presented")
        if (underruns != null) current.underruns = maxOf(current.underruns ?: 0, underruns.coerceAtLeast(0))
        when (stage) {
            "cancelled" -> current.status = LiveLatencyStatus.INTERRUPTED
            "inference_failed" -> current.status = LiveLatencyStatus.FAILED
            "no_audio" -> { current.audioExpected = false; current.status = LiveLatencyStatus.NO_AUDIO }
            "answer_ready" -> if (!current.audioExpected) current.status = LiveLatencyStatus.NO_AUDIO
            "tts_finished" -> current.status = when (status) {
                "cancelled", "closed" -> LiveLatencyStatus.INTERRUPTED
                "local_complete", "fallback_complete" -> LiveLatencyStatus.COMPLETED
                "no_speech" -> if (current.output) LiveLatencyStatus.COMPLETED else LiveLatencyStatus.NO_AUDIO
                else -> LiveLatencyStatus.FAILED
            }
        }
        if (current.status != LiveLatencyStatus.PROCESSING) closePhase(current, at)
        publish(current)
    }

    @Synchronized internal fun voiceRequest(id: Long, npu: Boolean, at: Long) {
        val current = current(id, at) ?: return
        if (npu) current.npuRequests = (current.npuRequests + 1).coerceAtMost(10_000)
        else current.cpuRequests = (current.cpuRequests + 1).coerceAtMost(10_000)
        publish(current)
    }

    private fun current(id: Long, at: Long): Turn? = turn?.takeIf {
        it.id == id && it.status == LiveLatencyStatus.PROCESSING && at >= (it.anchor ?: it.startedAt)
    }
    private fun closePhase(current: Turn, at: Long) {
        val phase = current.phase ?: return
        val metric = when (phase) {
            LiveLatencyPhase.PREPARING -> LiveLatencyMetric.PREPARATION
            LiveLatencyPhase.OBSERVING -> LiveLatencyMetric.OBSERVATION
            LiveLatencyPhase.SEARCHING -> LiveLatencyMetric.SEARCH
            LiveLatencyPhase.ANSWERING -> LiveLatencyMetric.ANSWER
            LiveLatencyPhase.ACTION -> LiveLatencyMetric.ACTION
        }
        if (at >= current.phaseAt) current.durations[metric] = (current.durations[metric] ?: 0) + at - current.phaseAt
        current.phase = null
    }
    private fun publish(current: Turn) {
        mutable.value = LiveLatencySnapshot(current.status, current.phase, current.durations.toMap(), current.searches,
            current.answers, current.output, current.underruns, current.anchor != null,
            if (current.npuRequests + current.cpuRequests > 0) LiveVoiceRequests(current.npuRequests, current.cpuRequests) else null)
    }
    private companion object {
        val STAGES = setOf("question_accepted", "answer_first_token", "inference_finished", "answer_ready", "tts_queued",
            "tts_prepare_start", "tts_prepare_end", "tts_synthesis_start", "tts_first_pcm", "audio_track_play",
            "audio_presented", "audio_track_drained", "audio_track_interrupted", "tts_finished", "cancelled", "inference_failed", "no_audio",
            "supertonic_mutex_wait_start", "supertonic_mutex_wait_end")
    }
}

internal class LiveLatencyTurn(
    private val owner: LiveConversationLatency, private val id: Long, private val clock: () -> Long,
) {
    fun mark(stage: String, at: Long = clock(), status: String? = null, underruns: Int? = null) =
        owner.mark(id, stage, at, status, underruns)
    fun beginPhase(phase: LiveLatencyPhase, at: Long = clock()) = owner.phase(id, phase, at)
    fun voiceRequest(npu: Boolean, at: Long = clock()) = owner.voiceRequest(id, npu, at)
}
