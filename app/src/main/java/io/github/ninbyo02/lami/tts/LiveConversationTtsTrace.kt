package io.github.ninbyo02.lami.tts

import android.os.SystemClock
import android.util.Log
import io.github.ninbyo02.lami.BuildConfig
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Timing for one live reply. Events contain stage names and numeric timing only. */
internal class LiveConversationTtsTrace(
    private val anchorElapsedMs: Long = SystemClock.elapsedRealtime(),
    private val diagnostics: LiveLatencyTurn? = null,
    private val logEvent: (String) -> Unit = { Log.i(TAG, it); Unit },
) : AbstractCoroutineContextElement(Key) {
    val id = SystemClock.elapsedRealtimeNanos()
    private val stages = mutableSetOf<Pair<String, Long?>>()

    fun mark(stage: String, requestId: Long? = null) = record(stage, requestId = requestId)

    fun replyPreparationReused(headStartMs: Long) =
        record("reply_preparation_reused", headStartMs = headStartMs)

    fun pcmPreparation(stage: String, preparationId: Long) = record(stage, preparationId = preparationId)

    fun questionAccepted(speechBoundaryElapsedMs: Long?, microphonePauseAt: Long? = null) =
        record("question_accepted", speechBoundaryElapsedMs = speechBoundaryElapsedMs, microphoneAt = microphonePauseAt)

    fun finish(status: String) = record("tts_finished", status = status)

    fun audioTrackStarted(elapsedMs: Long) = record("audio_track_play", elapsedMs = elapsedMs)

    val observesPlayback: Boolean get() = diagnostics != null || Log.isLoggable(TAG, Log.DEBUG)
    fun audioPresented(elapsedMs: Long) = record("audio_presented", elapsedMs = elapsedMs)
    fun beginPhase(phase: LiveLatencyPhase) {
        diagnostics?.beginPhase(phase)
    }
    fun answerReady() = record("answer_ready")
    fun noAudio() = record("no_audio")
    fun cancel(microphoneSpeechStartedAt: Long? = null) = record("cancelled", microphoneAt = microphoneSpeechStartedAt)
    fun fail() = record("inference_failed")
    fun voiceRequest(npu: Boolean) { diagnostics?.voiceRequest(npu) }

    fun audioTrackDrained(underruns: Int) = record("audio_track_drained", underruns = underruns)

    fun audioTrackInterrupted(underruns: Int) = record("audio_track_interrupted", underruns = underruns)

    /** Emitted after the native output handle is released, including cancellation cleanup. */
    fun audioTrackReleased(status: String) = record("audio_track_released", status = status)

    private fun record(
        stage: String,
        elapsedMs: Long = SystemClock.elapsedRealtime(),
        requestId: Long? = null,
        status: String? = null,
        underruns: Int? = null,
        speechBoundaryElapsedMs: Long? = null,
        microphoneAt: Long? = null,
        headStartMs: Long? = null,
        preparationId: Long? = null,
    ) {
        diagnostics?.mark(stage, elapsedMs, status, underruns)
        if (!BuildConfig.DEBUG) return
        synchronized(stages) {
            val event = stage to requestId.takeIf { stage == "geniex_request" }
            if (stage != "audio_track_released" && !stages.add(event)) return
            logEvent(buildString {
                append("trace_id=$id stage=$stage elapsed_ms=${elapsedMs - anchorElapsedMs} realtime_ms=$elapsedMs")
                if (stage == "question_accepted") {
                    val boundary = speechBoundaryElapsedMs?.takeIf { it in 0..elapsedMs } ?: -1L
                    append(" speech_boundary_ms=$boundary")
                    microphoneAt?.takeIf { it in 0..boundary }?.let { append(" mic_pause_ms=$it") }
                }
                if (stage == "cancelled") {
                    microphoneAt?.takeIf { it in anchorElapsedMs..elapsedMs }?.let { append(" mic_interrupt_start_ms=$it") }
                }
                if (requestId != null) append(" request_id=$requestId")
                if (headStartMs != null) append(" head_start_ms=$headStartMs")
                if (preparationId != null) append(" preparation_id=$preparationId")
                if (status != null) append(" status=$status")
                if (underruns != null) append(" underruns=$underruns")
            })
        }
    }

    companion object Key : CoroutineContext.Key<LiveConversationTtsTrace> {
        private const val TAG = "LamiLiveTiming"
    }
}
