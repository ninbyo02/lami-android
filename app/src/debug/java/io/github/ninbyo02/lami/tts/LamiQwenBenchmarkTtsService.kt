package io.github.ninbyo02.lami.tts

import android.media.AudioFormat
import android.os.SystemClock
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.util.Log
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

/** Opt-in Android TTS protocol probe with one selectable waveform backend per request. */
class LamiQwenBenchmarkTtsService : TextToSpeechService() {
    private val generation = AtomicLong()
    private val sessionLock = Any()
    private var residentSession: Session? = null
    private var destroyed = false

    override fun onGetLanguage(): Array<String> = arrayOf("jpn", "JPN", "")

    override fun onIsLanguageAvailable(lang: String, country: String, variant: String): Int = when {
        lang != "jpn" && lang != "ja" -> TextToSpeech.LANG_NOT_SUPPORTED
        country == "JPN" || country == "JP" -> TextToSpeech.LANG_COUNTRY_AVAILABLE
        else -> TextToSpeech.LANG_AVAILABLE
    }

    override fun onLoadLanguage(lang: String, country: String, variant: String): Int =
        onIsLanguageAvailable(lang, country, variant)

    override fun onStop() {
        val idleSession = synchronized(sessionLock) {
            generation.incrementAndGet()
            residentSession.also { residentSession = null }
        }
        idleSession?.close()
    }

    override fun onDestroy() {
        val idleSession = synchronized(sessionLock) {
            destroyed = true
            generation.incrementAndGet()
            residentSession.also { residentSession = null }
        }
        try {
            idleSession?.close()
        } finally {
            super.onDestroy()
        }
    }

    override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        if (request.callerUid != applicationInfo.uid) {
            failSynthesis(callback, TextToSpeech.ERROR_INVALID_REQUEST)
            return
        }
        val text = request.charSequenceText.toString().trim()
        if (text.isBlank() || text.length > 512) {
            failSynthesis(callback, TextToSpeech.ERROR_INVALID_REQUEST)
            return
        }
        val startedGeneration = generation.get()
        val checkActive: suspend () -> Unit = {
            if (startedGeneration != generation.get()) throw CancellationException("Qwen benchmark stopped")
        }
        val benchmark = activeBenchmark.get()
        try {
            runBlocking {
                val started = SystemClock.elapsedRealtimeNanos()
                val cached = takeResidentSession(benchmark)
                val session = cached ?: openSession(benchmark, checkActive)
                val reused = cached != null
                val round = session.completedRequests + 1
                var completed = false
                try {
                    checkActive()
                    val loadNanos = if (reused) 0L else SystemClock.elapsedRealtimeNanos() - started
                    val buffer = ByteBuffer.allocate(callback.maxBufferSize).order(ByteOrder.LITTLE_ENDIAN)
                    check(buffer.capacity() >= Short.SIZE_BYTES)
                    if (callback.start(LamiPcmContract.SAMPLE_RATE, AudioFormat.ENCODING_PCM_16BIT, 1) != TextToSpeech.SUCCESS) {
                        return@runBlocking
                    }
                    var prefillNanos = 0L
                    var talkerNanos = 0L
                    var predictorNanos = 0L
                    var codeNanos = 0L
                    var decodeNanos = 0L
                    var firstPcm = 0L
                    var totalSamples = 0
                    for (piece in session.runtime.split(text).filterNot(String::isBlank)) {
                        val codeStarted = SystemClock.elapsedRealtimeNanos()
                        val codes = session.runtime.generateAudioCodes(piece, onPrefillFinished = {
                            prefillNanos += SystemClock.elapsedRealtimeNanos() - codeStarted
                        }, onCodeTiming = { talker, predictor ->
                            talkerNanos += talker
                            predictorNanos += predictor
                        }, checkActive = checkActive)
                        codeNanos += SystemClock.elapsedRealtimeNanos() - codeStarted
                        checkActive()
                        val decodeStarted = SystemClock.elapsedRealtimeNanos()
                        val samples = session.decoder.decode(codes)
                        decodeNanos += SystemClock.elapsedRealtimeNanos() - decodeStarted
                        checkActive()
                        if (!writePcm(samples, buffer, callback, checkActive) {
                            if (firstPcm == 0L) firstPcm = SystemClock.elapsedRealtimeNanos() - started
                        }) return@runBlocking
                        totalSamples += samples.size
                    }
                    check(totalSamples > 0)
                    val profile = if (round == benchmark.rounds) session.decoder.finishProfile() else null
                    lastCompletion.set(Completion(benchmark.backend.id, session.decoder.hardwareEvidence,
                        session.talkerHardware, session.predictorHardware,
                        round, reused, loadNanos, prefillNanos, talkerNanos, predictorNanos, codeNanos, decodeNanos,
                        firstPcm, totalSamples, SystemClock.elapsedRealtimeNanos(), profile))
                    completed = callback.done() == TextToSpeech.SUCCESS
                    if (completed) session.completedRequests = round
                } finally {
                    if (!completed || round == benchmark.rounds || !retainSession(session, startedGeneration)) {
                        session.close()
                    }
                }
            }
        } catch (_: CancellationException) {
            // Android has already cancelled this callback.
        } catch (failure: Exception) {
            Log.w("LamiQwenBenchmarkTts", "Synthesis failed", failure)
            failSynthesis(callback, TextToSpeech.ERROR_SYNTHESIS)
        } catch (failure: LinkageError) {
            Log.w("LamiQwenBenchmarkTts", "Runtime unavailable", failure)
            failSynthesis(callback, TextToSpeech.ERROR_SERVICE)
        }
    }

    private fun failSynthesis(callback: SynthesisCallback, error: Int) {
        if (callback.hasFinished()) return
        callback.error(error)
        callback.done()
    }

    private fun takeResidentSession(benchmark: Benchmark): Session? {
        val cached = synchronized(sessionLock) { residentSession.also { residentSession = null } }
        if (cached?.benchmark === benchmark) return cached
        cached?.close()
        return null
    }

    private fun retainSession(session: Session, expectedGeneration: Long): Boolean = synchronized(sessionLock) {
        if (destroyed || generation.get() != expectedGeneration ||
            activeBenchmark.get() !== session.benchmark || residentSession != null) return false
        residentSession = session
        true
    }

    private suspend fun openSession(benchmark: Benchmark, checkActive: suspend () -> Unit): Session {
        val bundle = filesDir.resolve("local_models/tts_audition/qwen3/lami-cute").canonicalFile
        benchmark.backend.verify()
        val talker = benchmark.talker
        talker?.verify()
        val predictor = benchmark.predictor
        predictor?.verify()
        var talkerHardware = "ExecuTorch CPU"
        var predictorHardware = "ExecuTorch CPU"
        val runtime = LamiQwenAuditionRuntime.open(
            directory = bundle,
            openTalker = talker?.let { config ->
                { config.open().also { talkerHardware = it.hardwareEvidence } }
            },
            openPredictor = predictor?.let { config ->
                { manifest -> config.open(manifest).also { predictorHardware = it.hardwareEvidence } }
            },
            loadWaveformDecoder = benchmark.backend.id == "executorch-cpu",
            checkActive = checkActive,
        )
        try {
            checkActive()
            return Session(benchmark, runtime, benchmark.backend.open(runtime), talkerHardware, predictorHardware)
        } catch (failure: Throwable) {
            runtime.close()
            throw failure
        }
    }

    private suspend fun writePcm(
        samples: FloatArray,
        buffer: ByteBuffer,
        callback: SynthesisCallback,
        checkActive: suspend () -> Unit,
        onWritten: () -> Unit,
    ): Boolean {
        val maxSamples = buffer.capacity() / Short.SIZE_BYTES
        for (start in samples.indices step maxSamples) {
            checkActive()
            buffer.clear()
            for (index in start until minOf(start + maxSamples, samples.size)) {
                buffer.putShort((samples[index] * Short.MAX_VALUE).toInt().toShort())
            }
            if (callback.audioAvailable(buffer.array(), 0, buffer.position()) != TextToSpeech.SUCCESS) return false
            onWritten()
        }
        return true
    }

    internal data class Completion(
        val backend: String,
        val hardware: String,
        val talkerHardware: String,
        val predictorHardware: String,
        val round: Int,
        val reused: Boolean,
        val loadNanos: Long,
        val prefillNanos: Long,
        val talkerNanos: Long,
        val predictorNanos: Long,
        val codeNanos: Long,
        val decodeNanos: Long,
        val firstPcmNanos: Long,
        val samples: Int,
        val completedAtNanos: Long,
        val profile: String?,
    )

    internal class Benchmark(
        val backend: LamiQwenBenchmarkBackend,
        val rounds: Int = 1,
        val predictor: LamiQwenBenchmarkPredictor? = null,
        val talker: LamiQwenBenchmarkTalker? = null,
    ) {
        init { require(rounds in 1..7) }
    }

    private class Session(
        val benchmark: Benchmark,
        val runtime: LamiQwenAuditionRuntime,
        val decoder: QwenBenchmarkPcmDecoder,
        val talkerHardware: String,
        val predictorHardware: String,
    ) : Closeable {
        var completedRequests = 0

        override fun close() {
            try {
                decoder.close()
            } finally {
                runtime.close()
            }
        }
    }

    internal companion object {
        val activeBenchmark = AtomicReference(Benchmark(LamiQwenBenchmarkBackend("executorch-cpu")))
        val lastCompletion = AtomicReference<Completion?>()
    }
}
