package io.github.ninbyo02.lami.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LamiQwenStreamingPacingInstrumentedTest {
    @Test
    @Suppress("DEPRECATION")
    fun compareCodecAndPcmDelivery() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        val requestedMode = arguments.getString("qwenStreamingPacing")
        assumeTrue("Pass -e qwenStreamingPacing with a diagnostic mode", requestedMode != null)
        val mode = requireNotNull(requestedMode?.let(Mode::fromArgument)) { "Unknown Qwen pacing mode: $requestedMode" }
        val replay = arguments.getString("qwenStreamingReplay") == "true"
        val saveWav = arguments.getString("qwenStreamingSaveWav") == "true"
        val threads = arguments.getString("qwenPredictorThreads")?.toInt()
        require(threads == null || threads in 1..4) { "Code Predictor thread count must be 1–4" }
        require(mode != Mode.SUPERTONIC || threads == null) { "Thread override applies to Qwen Code Predictor" }
        val rounds = arguments.getString("qwenStreamingRounds")?.toInt() ?: if (replay) 1 else 2
        require(rounds in 1..8)
        val playbackStartMs = arguments.getString("qwenStreamingPlaybackStartMs")?.toLong()
        require(playbackStartMs == null || (mode != Mode.SUPERTONIC && playbackStartMs in 0..30_000L)) {
            "Live muted playback requires a Qwen mode and a start time between 0 and 30000 ms"
        }
        val requireContinuous = arguments.getString("qwenStreamingRequireContinuous") == "true"
        require(!requireContinuous || playbackStartMs != null)
        assumeTrue(Build.SOC_MODEL.equals("SM8750", ignoreCase = true))
        val context = instrumentation.targetContext
        val power = context.getSystemService(PowerManager::class.java)
        val lock = power.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "LAMI:QwenStreamingPacing")
        lock.acquire(6 * 60_000L)
        try {
            withTimeout(5 * 60_000L) {
                compare(context, mode, replay, saveWav, threads, rounds, playbackStartMs, requireContinuous)
            }
        } finally {
            if (lock.isHeld) lock.release()
        }
    }

    private suspend fun compare(
        context: Context,
        mode: Mode,
        replay: Boolean,
        saveWav: Boolean,
        threads: Int?,
        rounds: Int,
        playbackStartMs: Long?,
        requireContinuous: Boolean,
    ) {
        if (mode == Mode.SUPERTONIC) {
            compareSupertonic(context, rounds)
            return
        }
        val root = context.filesDir.canonicalFile
        val models = root.resolve("local_models/tts_audition/qwen3")
        val wavDirectory = root.resolve("diagnostics/qwen-pacing").takeIf { saveWav }
        val openStarted = SystemClock.elapsedRealtime()
        val checkActive: suspend () -> Unit = { currentCoroutineContext().ensureActive() }
        val diagnostic = root.resolve(LamiQwenBf16DiagnosticStage.DIRECTORY).takeIf { mode.bf16Core }
        if (diagnostic != null) {
            val binaries = mapOf(
                diagnostic.resolve(LamiQwenBf16DiagnosticStage.MODEL) to LamiQwenBf16DiagnosticStage.MODEL_SHA256,
                diagnostic.resolve("liblami_qwen_bf16_diagnostic.so") to
                    argumentsLibraryHash(),
            )
            require(binaries.keys.all { it.isFile && it == it.canonicalFile })
            verifyQwenAssets(diagnostic, binaries, checkActive)
        }
        val coreThreads = if (mode.bf16Core) threads ?: 4 else null
        val runtime = LamiQwenAuditionRuntime.open(
            directory = models.resolve("lami-cute"),
            openTalker = null,
            openPredictor = null,
            loadWaveformDecoder = false,
            gpuBundle = LamiQwenGpuBundle.read(models.resolve(LamiQwenGpuBundle.DIRECTORY_NAME)),
            optimizePredictor = mode != Mode.BASELINE,
            useDeltaPredictor = mode.delta,
            useBatchedPredictor = mode == Mode.BATCHED,
            useInt8DiagnosticPredictor = mode.int8,
            useBf16DiagnosticHeads = mode.bf16Heads,
            diagnosticPredictorThreads = threads,
            openDiagnosticPredictor = diagnostic?.let { directory ->
                { manifest -> LamiQwenBf16DiagnosticStage(directory, manifest, checkNotNull(coreThreads)) }
            },
            checkActive = checkActive,
        )
        try {
            val openMs = SystemClock.elapsedRealtime() - openStarted
            assertEquals("Code Predictor uses KV deltas for $mode", mode.delta, runtime.usesDeltaPredictor)
            assertEquals("Code Predictor batches its first two steps for $mode",
                mode == Mode.BATCHED || mode.int8, runtime.usesBatchedPredictor)
            assertEquals("Code Predictor uses INT8 for $mode", mode.int8, runtime.usesInt8Predictor)
            assertEquals("Code Predictor uses BF16 head storage for $mode", mode.bf16Heads, runtime.usesBf16DiagnosticHeads)
            val stateful = if (mode.stateful) {
                LamiQwenStatefulWaveform.open(root.resolve(LamiQwenStatefulWaveform.DIAGNOSTIC_RELATIVE_PATH), checkActive)
            } else null
            try {
                for (fixture in FIXTURES) {
                    repeat(rounds) { index ->
                        val round = index + 1
                        val variant = if (threads == null) mode.argument else "${mode.argument}-threads$threads"
                        val wavFile = wavDirectory?.resolve("$variant-${fixture.id}-$round.wav")
                        val report = JSONObject().put("mode", mode.argument).put("text", fixture.text).put("round", round)
                            .put("open_ms", openMs).put("predictor_threads", coreThreads ?: threads ?: JSONObject.NULL)
                            .put("bf16_heads", runtime.usesBf16DiagnosticHeads).put("bf16_core", mode.bf16Core)
                        if (stateful == null) {
                            measureWhole(runtime, fixture, report, wavFile, checkActive, playbackStartMs, requireContinuous)
                        } else {
                            measureStateful(runtime, stateful, fixture, report, wavFile, checkActive,
                                replay, playbackStartMs, requireContinuous)
                        }
                    }
                }
            } finally {
                stateful?.close()
            }
        } finally {
            runtime.close()
        }
    }

    private suspend fun compareSupertonic(context: Context, rounds: Int) {
        val model = supertonicAuditionModels(context).single { it.id == "supertonic3-light5" }
        check(model.unavailableReason == null) { checkNotNull(model.unavailableReason) }
        val session = model.open()
        try {
            session.prewarm()
            for (fixture in FIXTURES) {
                val text = fixture.text
                repeat(rounds) { index ->
                    val started = SystemClock.elapsedRealtime()
                    val arrivalTimes = mutableListOf<Long>()
                    val chunkSizes = mutableListOf<Int>()
                    for (phrase in model.splitText(text)) {
                        session.stream(phrase) { pcm ->
                            arrivalTimes += SystemClock.elapsedRealtime() - started
                            chunkSizes += pcm.size
                        }
                    }
                    val elapsed = SystemClock.elapsedRealtime() - started
                    val delivery = measureDelivery(arrivalTimes, chunkSizes)
                    sendReport(JSONObject().put("mode", "supertonic").put("text", text).put("round", index + 1)
                        .put("first_pcm_ms", arrivalTimes.first()).put("full_pcm_ms", elapsed)
                        .put("minimum_continuous_start_ms", delivery.first)
                        .put("immediate_playback_gap_ms", delivery.second)
                        .put("chunk_ready_ms", JSONArray(arrivalTimes)).put("samples", chunkSizes.sum()))
                }
            }
        } finally {
            session.close()
        }
    }

    private suspend fun measureWhole(
        runtime: LamiQwenAuditionRuntime,
        fixture: Fixture,
        report: JSONObject,
        wavFile: File?,
        checkActive: suspend () -> Unit,
        playbackStartMs: Long?,
        requireContinuous: Boolean,
    ) {
        var talkerNanos = 0L
        var predictorNanos = 0L
        var predictorTiming: LamiQwenPredictorTiming? = null
        val started = SystemClock.elapsedRealtime()
        val codes = runtime.generateAudioCodes(fixture.text, onCodeTiming = { talker, predictor ->
            talkerNanos = talker
            predictorNanos = predictor
        }, onPredictorTiming = { predictorTiming = it }, checkActive = checkActive)
        val codesMs = SystemClock.elapsedRealtime() - started
        val pcm = runtime.decodeAudioCodes(codes)
        val fullMs = SystemClock.elapsedRealtime() - started
        val audioMs = pcm.size * 1_000.0 / LamiPcmContract.SAMPLE_RATE
        val codecSha256 = codecHash(codes)
        val stages = checkNotNull(predictorTiming)
        val playback = playbackStartMs?.let { earliestStart ->
            val chunks = Channel<FloatArray>(capacity = 1)
            check(chunks.trySend(pcm).isSuccess)
            chunks.close()
            playMuted(chunks, started, earliestStart).also { it.addTo(report, earliestStart) }
        }
        sendReport(pcmReport(report, pcm, fixture, wavFile)
            .put("codec_sha256", codecSha256).put("matches_voice_lab_codec", codecSha256 == fixture.expectedCodecHash)
            .put("codes_ms", codesMs).put("first_pcm_ms", fullMs).put("audio_ms", audioMs)
            .put("generation_rtf", codesMs / audioMs).put("full_rtf", fullMs / audioMs)
            .put("talker_ms", talkerNanos / 1e6).put("predictor_ms", predictorNanos / 1e6)
            .put("predictor_forward_ms", stages.forwardNanos / 1e6)
            .put("predictor_head_ms", stages.headNanos / 1e6)
            .put("predictor_sample_ms", stages.sampleNanos / 1e6)
            .put("predictor_embedding_ms", stages.embeddingNanos / 1e6)
            .put("waveform_ms", fullMs - codesMs))
        assertReference(fixture, runtime.usesInt8Predictor, report, codecSha256)
        if (requireContinuous) assertEquals("Muted AudioTrack underruns", 0, checkNotNull(playback).underruns)
    }

    private suspend fun measureStateful(
        runtime: LamiQwenAuditionRuntime,
        stateful: LamiQwenStatefulWaveform,
        fixture: Fixture,
        report: JSONObject,
        wavFile: File?,
        checkActive: suspend () -> Unit,
        replay: Boolean,
        playbackStartMs: Long?,
        requireContinuous: Boolean,
    ) {
        stateful.reset()
        val pcmChunks = mutableListOf<FloatArray>()
        val arrivalTimes = mutableListOf<Long>()
        val started = SystemClock.elapsedRealtime()
        var mutedPlayback: PlaybackTiming? = null
        val codes = coroutineScope {
            val batches = Channel<LongArray>(capacity = 2)
            // At most 128 frames can be retained in this diagnostic. Buffering must not block synthesis.
            val playback = playbackStartMs?.let { Channel<FloatArray>(Channel.UNLIMITED) }
            launch(Dispatchers.Default) {
                try {
                    for (batch in batches) {
                        checkActive()
                        val pcm = stateful.append(batch)
                        pcmChunks += pcm
                        arrivalTimes += SystemClock.elapsedRealtime() - started
                        playback?.send(pcm)
                    }
                } finally {
                    playback?.close()
                }
            }
            if (playback != null) {
                launch(Dispatchers.IO) {
                    mutedPlayback = playMuted(playback, started, checkNotNull(playbackStartMs))
                }
            }
            try {
                runtime.generateAudioCodesInBatches(fixture.text, firstBatchFrames = 2, batchFrames = 8, checkActive = checkActive) {
                    batches.send(it)
                }
            } finally {
                batches.close()
            }
        }
        val fullMs = arrivalTimes.last()
        val reference = runtime.decodeAudioCodes(codes)
        assertEquals(reference.size, pcmChunks.sumOf { it.size })
        var offset = 0
        var peak = 0.0
        var squared = 0.0
        val delivery = measureDelivery(arrivalTimes, pcmChunks.map { it.size })
        for (pcm in pcmChunks) {
            for (sample in pcm) {
                val error = abs(sample.toDouble() - reference[offset++])
                peak = maxOf(peak, error)
                squared += error * error
            }
        }
        val rms = sqrt(squared / reference.size)
        val matchesWholeWaveform = peak <= 1e-5 && rms <= 1e-6
        val codecSha256 = codecHash(codes)
        if (playbackStartMs != null) {
            checkNotNull(mutedPlayback).addTo(report, playbackStartMs)
        }
        sendReport(pcmReport(report, reference, fixture, wavFile)
            .put("codec_sha256", codecSha256).put("matches_voice_lab_codec", codecSha256 == fixture.expectedCodecHash)
            .put("first_pcm_ms", arrivalTimes.first()).put("full_pcm_ms", fullMs)
            .put("minimum_continuous_start_ms", delivery.first)
            .put("immediate_playback_gap_ms", delivery.second)
            .put("chunk_ready_ms", JSONArray(arrivalTimes)).put("samples", offset)
            .put("peak_pcm_delta", peak).put("rms_pcm_delta", rms)
            .put("matches_whole_waveform", matchesWholeWaveform))
        assertReference(fixture, runtime.usesInt8Predictor, report, codecSha256)
        if (!runtime.usesInt8Predictor) {
            assertTrue("Streaming PCM differs from the whole waveform for the same codes", matchesWholeWaveform)
        }
        if (requireContinuous) assertEquals("Muted AudioTrack underruns", 0, checkNotNull(mutedPlayback).underruns)
        if (replay) {
            val immediate = replayOnAudioTrack(pcmChunks, arrivalTimes, arrivalTimes.first())
            val bufferedStart = kotlin.math.ceil(delivery.first).toLong() + 250L
            val buffered = replayOnAudioTrack(pcmChunks, arrivalTimes, bufferedStart)
            sendReport(JSONObject().put("mode", "audiotrack_replay").put("predictor_mode", report.getString("mode"))
                .put("predictor_threads", report.get("predictor_threads")).put("text", fixture.text)
                .put("immediate_start_ms", arrivalTimes.first()).put("immediate_underruns", immediate)
                .put("buffered_start_ms", bufferedStart).put("buffered_underruns", buffered))
        }
    }

    private suspend fun playMuted(chunks: ReceiveChannel<FloatArray>, started: Long, earliestStartMs: Long): PlaybackTiming =
        withContext(Dispatchers.IO) {
            val wait = earliestStartMs - (SystemClock.elapsedRealtime() - started)
            if (wait > 0) delay(wait)
            val audioStarted = CompletableDeferred<Long>()
            var underruns = -1
            playVoicePcm(
                chunks, audioStarted, output = null,
                onTrackReady = { track -> check(track.setVolume(0f) == AudioTrack.SUCCESS) },
                onTrackDrained = { track -> underruns = track.underrunCount },
            )
            check(underruns >= 0 && audioStarted.isCompleted) { "Muted playback did not finish" }
            PlaybackTiming(audioStarted.await() - started, underruns)
        }

    /** Replays measured PCM arrival times on a muted Android stream. */
    private suspend fun replayOnAudioTrack(pcm: List<FloatArray>, arrivals: List<Long>, startMs: Long): Int =
        withContext(Dispatchers.IO) {
            val rate = LamiPcmContract.SAMPLE_RATE
            val minimum = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
            check(minimum > 0)
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build())
                .setBufferSizeInBytes(minimum)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            try {
                check(track.state == AudioTrack.STATE_INITIALIZED)
                check(track.setVolume(0f) == AudioTrack.SUCCESS)
                val started = SystemClock.elapsedRealtime()
                delay(startMs)
                val first = pcm.first()
                val primed = track.write(first, 0, minOf(first.size, track.bufferSizeInFrames), AudioTrack.WRITE_BLOCKING)
                check(primed > 0)
                track.setStartThresholdInFrames(primed)
                track.play()
                var submitted = primed
                for ((index, chunk) in pcm.withIndex()) {
                    val wait = arrivals[index] - (SystemClock.elapsedRealtime() - started)
                    if (wait > 0) delay(wait)
                    var offset = if (index == 0) primed else 0
                    while (offset < chunk.size) {
                        val written = track.write(chunk, offset, chunk.size - offset, AudioTrack.WRITE_BLOCKING)
                        check(written > 0)
                        offset += written
                        submitted += written
                    }
                }
                val deadline = SystemClock.elapsedRealtime() + 3_000
                while (track.playbackHeadPosition.toUInt().toLong() < submitted) {
                    check(SystemClock.elapsedRealtime() < deadline) { "PCM replay failed to drain" }
                    delay(5)
                }
                track.underrunCount
            } finally {
                track.release()
            }
        }

    private fun measureDelivery(arrivals: List<Long>, chunkSizes: List<Int>): Pair<Double, Double> {
        require(arrivals.isNotEmpty() && arrivals.size == chunkSizes.size)
        var readyAudioMs = 0.0
        var earliestContinuousStartMs = 0.0
        var stallFreeUntilMs = arrivals.first().toDouble()
        var immediateStallMs = 0.0
        for ((index, start) in arrivals.withIndex()) {
            val arrival = start.toDouble()
            val audioMs = chunkSizes[index] * 1_000.0 / LamiPcmContract.SAMPLE_RATE
            earliestContinuousStartMs = maxOf(earliestContinuousStartMs, arrival - readyAudioMs)
            immediateStallMs += maxOf(0.0, arrival - stallFreeUntilMs)
            stallFreeUntilMs = maxOf(arrival, stallFreeUntilMs) + audioMs
            readyAudioMs += audioMs
        }
        return earliestContinuousStartMs to immediateStallMs
    }

    private fun pcmReport(report: JSONObject, samples: FloatArray, fixture: Fixture, wavFile: File?): JSONObject {
        val bytes = ByteBuffer.allocate(samples.size * Short.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in samples) bytes.putShort((sample * Short.MAX_VALUE).toInt().toShort())
        val pcm = bytes.array()
        val hash = sha256(pcm)
        if (wavFile != null) writeWav(wavFile, pcm)
        return report.put("samples", samples.size).put("pcm16_sha256", hash)
            .put("matches_voice_lab_pcm", samples.size == fixture.expectedSamples && hash == fixture.expectedHash)
            .put("wav", wavFile?.name ?: JSONObject.NULL)
    }

    private fun assertReference(fixture: Fixture, int8: Boolean, report: JSONObject, codecSha256: String) {
        if (int8) return
        assertEquals("Voice Lab audio length for ${fixture.id}", fixture.expectedSamples, report.getInt("samples"))
        assertEquals("Voice Lab PCM for ${fixture.id}", fixture.expectedHash, report.getString("pcm16_sha256"))
        assertEquals("Voice Lab codec for ${fixture.id}", fixture.expectedCodecHash, codecSha256)
    }

    private fun codecHash(codes: LongArray): String {
        val bytes = ByteBuffer.allocate(codes.size * Long.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (code in codes) bytes.putLong(code)
        return sha256(bytes.array())
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun writeWav(file: File, pcm: ByteArray) {
        val directory = requireNotNull(file.parentFile)
        check(directory.isDirectory || directory.mkdirs())
        val rate = LamiPcmContract.SAMPLE_RATE
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".encodeToByteArray()).putInt(pcm.size + 36).put("WAVEfmt ".encodeToByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * Short.SIZE_BYTES)
            .putShort(2).putShort(16).put("data".encodeToByteArray()).putInt(pcm.size)
        file.outputStream().use { output ->
            output.write(header.array())
            output.write(pcm)
        }
    }

    private fun sendReport(report: JSONObject) {
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("qwen_streaming_pacing", report.toString()) })
    }

    private fun argumentsLibraryHash(): String =
        requireNotNull(InstrumentationRegistry.getArguments().getString("qwenBf16LibrarySha256")) {
            "Pass -e qwenBf16LibrarySha256 with the SHA-256 of the separately built debug library"
        }.also { require(it.matches(Regex("[0-9a-f]{64}"))) }

    private enum class Mode(
        val argument: String,
        val delta: Boolean = false,
        val int8: Boolean = false,
        val stateful: Boolean = false,
        val bf16Heads: Boolean = false,
        val bf16Core: Boolean = false,
    ) {
        BASELINE("baseline"),
        OPTIMIZED("optimized"),
        DELTA("delta", delta = true),
        BATCHED("batched", delta = true),
        INT8("int8", int8 = true),
        STATEFUL("stateful", delta = true, stateful = true),
        INT8_STATEFUL("int8-stateful", int8 = true, stateful = true),
        BF16_HEADS("bf16-heads", delta = true, bf16Heads = true),
        BF16_HEADS_STATEFUL("bf16-heads-stateful", delta = true, stateful = true, bf16Heads = true),
        BF16_CORE("bf16-core", bf16Core = true),
        BF16_COMBINED("bf16-combined", bf16Heads = true, bf16Core = true),
        BF16_COMBINED_STATEFUL("bf16-combined-stateful", stateful = true, bf16Heads = true, bf16Core = true),
        SUPERTONIC("supertonic");

        companion object {
            fun fromArgument(value: String): Mode? = entries.firstOrNull { it.argument == value }
        }
    }

    private data class PlaybackTiming(val startMs: Long, val underruns: Int) {
        fun addTo(report: JSONObject, earliestStartMs: Long) {
            report.put("requested_playback_start_ms", earliestStartMs)
                .put("audio_track_start_ms", startMs)
                .put("live_underruns", underruns)
        }
    }

    private data class Fixture(
        val id: String,
        val text: String,
        val expectedSamples: Int,
        val expectedHash: String,
        val expectedCodecHash: String,
    )

    private companion object {
        val FIXTURES = listOf(
            Fixture("greeting", "こんにちは。", 28_800,
                "6194d46ecc6e81cf44f467e086c1cb1e670cd86212d832154b44b433212a6ea0",
                "cd31a3a5de3a49bcc2ae90ced17fc3e35e62e71ba05d36ed19afb79e222841fb"),
            Fixture("two-sentence", "こんにちは。ラミィがお手伝いします。", 67_200,
                "d3874b675b677dd156adc88f2e24b319f64284bd0ecdc7a42852e098f6656690",
                "79789ea6711d76bdfc21a1ec6cdc4370c3c3a39c61d4229a1e5c4c54f576cb35"),
        )
    }
}
