package io.github.ninbyo02.lami.tts

import android.os.SystemClock
import android.util.Log
import io.github.ninbyo02.lami.BuildConfig
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Timing for one live reply. Events contain stage names and numeric timing only. */
internal class LiveConversationTtsTrace(
    private val anchorElapsedMs: Long = SystemClock.elapsedRealtime(),
) : AbstractCoroutineContextElement(Key) {
    private val traceId = SystemClock.elapsedRealtimeNanos()
    private val stages = mutableSetOf<Pair<String, Long?>>()

    fun mark(stage: String, requestId: Long? = null) = record(stage, requestId = requestId)

    fun finish(status: String) = record("tts_finished", status = status)

    fun audioTrackStarted(elapsedMs: Long) = record("audio_track_play", elapsedMs = elapsedMs)

    fun audioTrackDrained(underruns: Int) = record("audio_track_drained", underruns = underruns)

    fun audioTrackInterrupted(underruns: Int) = record("audio_track_interrupted", underruns = underruns)

    private fun record(
        stage: String,
        elapsedMs: Long = SystemClock.elapsedRealtime(),
        requestId: Long? = null,
        status: String? = null,
        underruns: Int? = null,
    ) {
        if (!BuildConfig.DEBUG) return
        synchronized(stages) {
            val event = stage to requestId.takeIf { stage == "geniex_request" }
            if (!stages.add(event)) return
            Log.i(TAG, buildString {
                append("trace_id=$traceId stage=$stage elapsed_ms=${elapsedMs - anchorElapsedMs} realtime_ms=$elapsedMs")
                if (requestId != null) append(" request_id=$requestId")
                if (status != null) append(" status=$status")
                if (underruns != null) append(" underruns=$underruns")
            })
        }
    }

    companion object Key : CoroutineContext.Key<LiveConversationTtsTrace> {
        private const val TAG = "LamiLiveTiming"
    }
}
