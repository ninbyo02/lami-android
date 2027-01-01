package io.github.ninbyo02.lami.tts

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** Session-local storage for explicitly collected synthesis diagnostics. */
internal class LamiQwenAttemptDiagnostics {
    private class Attempt(val timing: LamiQwenRealtimeTiming) {
        var status = "generating"
        var tokenIds = IntArray(0)
        var prefillSha = ""
        var firstHidden = FloatArray(0)
        var firstLogits = FloatArray(0)
        val codes = ArrayList<LongArray>()
    }

    private var enabled = false
    private var closed = false
    private var nextSequence = 0L
    private val timingHistory = ArrayDeque<LamiQwenRealtimeTiming>()
    @Volatile private var lastAttempt: Attempt? = null

    val latestTiming: LamiQwenRealtimeTiming? get() = lastAttempt?.timing

    @Synchronized
    fun setEnabled(enabled: Boolean) {
        if (closed) return
        this.enabled = enabled
        if (!enabled) clear()
    }

    @Synchronized
    fun close() {
        closed = true
        enabled = false
        clear()
    }

    private fun clear() {
        lastAttempt = null
        timingHistory.forEach { it.details = null }
        timingHistory.clear()
    }

    @Synchronized
    fun begin(readScheduler: () -> JSONObject): LamiQwenRealtimeTiming {
        val timing = LamiQwenRealtimeTiming()
        if (enabled) {
            timing.details = LamiQwenRealtimeTiming.Details(nextSequence++, readScheduler())
            if (timingHistory.size == 8) timingHistory.removeFirst().details = null
            timingHistory.addLast(timing)
            lastAttempt = Attempt(timing)
        }
        return timing
    }

    // Use timing identity so in-flight synthesis cannot restore an attempt after it was cleared.
    private fun attemptFor(timing: LamiQwenRealtimeTiming): Attempt? =
        lastAttempt?.takeIf { it.timing === timing }

    @Synchronized
    fun recordInput(timing: LamiQwenRealtimeTiming, tokenIds: IntArray, prefill: List<FloatArray>) {
        val attempt = attemptFor(timing) ?: return
        attempt.tokenIds = tokenIds.copyOf()
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = ByteBuffer.allocate(prefill.first().size * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (input in prefill) {
            bytes.clear()
            input.forEach { bytes.putInt(it.toRawBits()) }
            digest.update(bytes.array(), 0, bytes.position())
        }
        attempt.prefillSha = digest.digest().joinToString("") { "%02x".format(it) }
    }

    @Synchronized
    fun recordFirstScores(timing: LamiQwenRealtimeTiming, hidden: FloatArray, logits: FloatArray) {
        val attempt = attemptFor(timing) ?: return
        attempt.firstHidden = hidden.copyOf()
        attempt.firstLogits = logits.copyOf()
    }

    @Synchronized
    fun recordFrame(timing: LamiQwenRealtimeTiming, row: LongArray) {
        attemptFor(timing)?.codes?.add(row.copyOf())
    }

    @Synchronized
    fun finish(timing: LamiQwenRealtimeTiming, status: String) {
        attemptFor(timing)?.status = status
    }

    @Synchronized
    fun appendTo(json: JSONObject, readScheduler: () -> JSONObject) {
        if (!enabled) return
        val attempt = lastAttempt
        json.apply {
            put("last_attempt_status", attempt?.status ?: "not_started")
            put("last_attempt_frames", attempt?.codes?.size ?: 0)
            put("last_attempt_codes", JSONArray().apply {
                attempt?.codes?.forEach { put(JSONArray(it.toList())) }
            })
            put("last_attempt_token_ids", JSONArray(attempt?.tokenIds?.toList().orEmpty()))
            put("last_attempt_prefill_sha256_f32le", attempt?.prefillSha.orEmpty())
            put("last_attempt_first_hidden", JSONArray(attempt?.firstHidden?.toList().orEmpty()))
            put("last_attempt_first_main_logits", JSONArray(attempt?.firstLogits?.toList().orEmpty()))
            put("sampler_seed", 42)
            put("process_scheduler", readScheduler())
            put("recent_attempt_timings", JSONArray().apply {
                timingHistory.forEach { timing ->
                    timing.details?.let { put(it.snapshot(timing.startedNs, timing.eosNs)) }
                }
            })
        }
    }
}

/** The PCM pipeline uses the start and EOS clocks for the current segment. */
internal class LamiQwenRealtimeTiming {
    val startedNs = System.nanoTime()
    @Volatile var eosNs = 0L
    @Volatile var details: Details? = null

    /** Busy stages may overlap and must not be added as elapsed time. */
    class Details(private val sequence: Long, private val generationScheduler: JSONObject) {
        @Volatile var frontendEndNs = 0L
        @Volatile var prefillEndNs = 0L
        @Volatile var firstCodeNs = 0L
        @Volatile var codesReturnedNs = 0L
        @Volatile var firstEmitNs = 0L
        @Volatile var lastEmitReturnedNs = 0L
        @Volatile var talkerBusyNs = 0L
        @Volatile var predictorBusyNs = 0L
        @Volatile var predictorForwardNs = 0L
        @Volatile var predictorHeadNs = 0L
        @Volatile var predictorSampleNs = 0L
        @Volatile var predictorEmbeddingNs = 0L
        @Volatile var codesFirstReport: QwenCodesFirstPcmReport? = null
        private var decoderBusyNs = 0L
        private val decodeBatches = ArrayList<LongArray>(16)

        @Synchronized
        fun decoded(started: Long, ended: Long, frames: Int) {
            decoderBusyNs += ended - started
            // The model accepts at most 128 frames.
            if (decodeBatches.size < 128) decodeBatches += longArrayOf(started, ended, frames.toLong())
        }

        @Synchronized
        fun snapshot(startedNs: Long, eosNs: Long): JSONObject = JSONObject().apply {
            fun millis(absoluteNs: Long): Any =
                if (absoluteNs == 0L) JSONObject.NULL else (absoluteNs - startedNs) / 1e6
            put("sequence", sequence)
            put("generation_scheduler", generationScheduler)
            put("time_origin", "segment_generation_start")
            put("generation_start_monotonic_ns", startedNs)
            put("frontend_end_ms", millis(frontendEndNs))
            put("prefill_end_ms", millis(prefillEndNs))
            put("first_codec_frame_ms", millis(firstCodeNs))
            put("codec_eos_ms", millis(eosNs))
            put("codes_returned_ms", millis(codesReturnedNs))
            put("first_decode_start_ms", millis(decodeBatches.firstOrNull()?.get(0) ?: 0L))
            put("first_decode_end_ms", millis(decodeBatches.firstOrNull()?.get(1) ?: 0L))
            put("last_decode_end_ms", millis(decodeBatches.lastOrNull()?.get(1) ?: 0L))
            put("first_emit_ms", millis(firstEmitNs))
            put("last_emit_returned_ms", millis(lastEmitReturnedNs))
            put("code_busy_times_complete", eosNs != 0L)
            put("talker_busy_ms", talkerBusyNs / 1e6)
            put("predictor_busy_ms", predictorBusyNs / 1e6)
            put("predictor_forward_ms", predictorForwardNs / 1e6)
            put("predictor_heads_ms", predictorHeadNs / 1e6)
            put("predictor_sampling_ms", predictorSampleNs / 1e6)
            put("predictor_embedding_ms", predictorEmbeddingNs / 1e6)
            put("decoder_busy_ms", decoderBusyNs / 1e6)
            codesFirstReport?.let { report ->
                put("codes_first_total_frames", report.totalFrames)
                put("codes_first_release_after_decoded_frames", report.firstEmitAfterDecodedFrames)
                put("codes_first_observed_full_batches_at_release", report.observedFullBatchesAtRelease)
                put("codes_first_worst_decode_ms_per_frame_at_release", report.worstNanosPerFrameAtRelease / 1e6)
            }
            put("decoder_batches", JSONArray().apply {
                decodeBatches.forEach { batch -> put(JSONObject()
                    .put("start_ms", millis(batch[0])).put("end_ms", millis(batch[1]))
                    .put("busy_ms", (batch[1] - batch[0]) / 1e6).put("codec_frames", batch[2])) }
            })
        }
    }
}
