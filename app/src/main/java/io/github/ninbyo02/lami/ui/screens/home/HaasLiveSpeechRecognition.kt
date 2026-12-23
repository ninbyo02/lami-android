package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.os.SystemClock
import android.speech.SpeechRecognizer
import android.util.Log
import io.github.ninbyo02.lami.asr.platform.haas.LamiHaasAsr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Increase quiet microphone utterances before decoding, without saturating speech peaks. */
internal fun normalizeHaasSpeechLevel(samples: ShortArray): Double {
    if (samples.isEmpty()) return 1.0
    var energy = 0.0
    var peak = 0
    for (sample in samples) {
        val value = sample.toInt()
        energy += value.toDouble() * value
        peak = maxOf(peak, abs(value))
    }
    val rms = sqrt(energy / samples.size)
    if (rms < 40.0) return 1.0
    val gain = minOf(12.0, 4_000.0 / rms, 30_000.0 / peak).coerceAtLeast(1.0)
    if (gain > 1.0) {
        for (index in samples.indices) samples[index] = (samples[index] * gain).roundToInt().toShort()
    }
    return gain
}

/** Pause-based hypotheses and final ASR share the live microphone and echo-cancellation path. */
internal class HaasLiveSpeechRecognition(
    private val prepareEngine: suspend () -> Unit,
    private val transcribe: suspend (ShortArray) -> String,
    private val closeEngine: () -> Unit,
    private val openAudioSource: () -> ChatLivePcmSource,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) : ChatLiveSpeechRecognition, AutoCloseable {
    private constructor(engine: LamiHaasAsr, openAudioSource: () -> ChatLivePcmSource) : this(
        engine::prepare, engine::transcribe, engine::close, openAudioSource,
    )

    constructor(context: Context, openAudioSource: () -> ChatLivePcmSource = {
        ChatLiveSpeechAudioSource.openLocal { feedback ->
            HaasLiveVad.open(context.applicationContext,
                phoneScreenCapture = feedback.preferredCaptureDevice != null && !feedback.requestEchoCancellation)
        }
    }) :
        this(LamiHaasAsr(context), openAudioSource)

    suspend fun prepare() = prepareEngine()

    private class BackendFailure(cause: Throwable) : Exception(cause)

    private suspend fun <T> engineCall(operation: suspend () -> T): T = try {
        operation()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: LinkageError) {
        throw BackendFailure(failure)
    } catch (failure: Exception) {
        throw BackendFailure(failure)
    }

    override suspend fun recognize(callbacks: ChatLiveSpeechCallbacks): ChatLiveSpeechResult = try {
        coroutineScope {
            // A cold HAAS model can take several seconds to initialize. Start recording
            // while it loads so the first question is preserved even during preparation.
            val preparation = async<Unit>(start = CoroutineStart.UNDISPATCHED) {
                val startedAt = clock()
                engineCall { prepare() }
                Log.d(TAG, "recognition_engine_ready duration_ms=${clock() - startedAt}")
            }
            if (preparation.isCompleted) preparation.await()
            capture(callbacks, preparation)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: BackendFailure) {
        Log.w(TAG, "Haas backend unavailable: ${failure.cause?.javaClass?.simpleName}")
        ChatLiveSpeechResult.Failed("Haas-ja-v1.0で音声認識を完了できませんでした。", backendUnavailable = true)
    } catch (failure: LinkageError) {
        Log.w(TAG, "Haas speech detection unavailable: ${failure.javaClass.simpleName}")
        ChatLiveSpeechResult.Failed("HAASの音声区間検出を開始できませんでした。", backendUnavailable = true)
    } catch (_: SecurityException) {
        ChatLiveSpeechRecognizer.errorResult(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
    } catch (failure: Exception) {
        Log.w(TAG, "Haas microphone capture failed: ${failure.javaClass.simpleName}")
        ChatLiveSpeechRecognizer.errorResult(SpeechRecognizer.ERROR_AUDIO)
    }

    private suspend fun capture(
        callbacks: ChatLiveSpeechCallbacks,
        preparation: Deferred<Unit>,
    ): ChatLiveSpeechResult = coroutineScope {
        // AudioSource waits for each callback, so capture timers must run in the outer scope.
        val captureScope = this
        val samples = ShortArray(LamiHaasAsr.SAMPLE_RATE * 20)
        val source = openAudioSource()
        var size = 0
        var firstSpeechSample: Int? = null
        var lastSpeechSample: Int? = null
        var speechRunStart: Int? = null
        var detectedSpeechSamples = 0
        var microphonePauseAt: Long? = null
        var noSpeechTimeout: Job? = null
        var endInput: Job? = null
        val feedback = callbacks.audioFeedback.copy(
            onSpeechActivity = { activity -> withContext(Dispatchers.Main.immediate) {
                if (activity.speaking) {
                    if (speechRunStart == null) speechRunStart = size
                    endInput?.cancel()
                    microphonePauseAt = null
                    lastSpeechSample = null
                    if (firstSpeechSample == null) {
                        noSpeechTimeout?.cancel()
                        firstSpeechSample = (size - PRE_ROLL_SAMPLES).coerceAtLeast(0)
                        callbacks.onSpeechStart()
                    }
                } else if (firstSpeechSample != null && microphonePauseAt == null) {
                    val pausedAt = clock()
                    val first = checkNotNull(firstSpeechSample)
                    val last = size
                    speechRunStart?.let { detectedSpeechSamples += last - it }
                    speechRunStart = null
                    microphonePauseAt = pausedAt
                    lastSpeechSample = last
                    endInput = captureScope.launch {
                        // The microphone stays active during the probe. A slow probe leaves the usual timeout in effect.
                        val probe = if (!activity.heldVowel && detectedSpeechSamples >= MINIMUM_DETECTED_SPEECH_SAMPLES &&
                            last - first >= MINIMUM_PROBE_SAMPLES
                        ) {
                            launch probe@{
                                delay(ENDPOINT_PROBE_DELAY_MS)
                                preparation.await()
                                val startedAt = clock()
                                val transcript = probeEndpoint(samples.copyOfRange(first, last))
                                currentCoroutineContext().ensureActive()
                                if (microphonePauseAt != pausedAt) return@probe
                                // A hypothesis can yield playback or prepare a reply, but the final
                                // result below remains the only transcript delivered as a new request.
                                transcript?.takeIf(String::isNotBlank)?.let(callbacks.onPartialTranscript)
                                val shortWait = transcript?.let(LiveConversationEndpointPolicy::haasShortSilenceMs)
                                val remaining = shortWait?.let { pausedAt + it - clock() }
                                Log.d(TAG, "endpoint_probe_ms=${clock() - startedAt} " +
                                    "short_wait=${remaining != null && remaining >= 0}")
                                if (remaining != null && remaining >= 0) {
                                    delay(remaining)
                                    source.endInput()
                                }
                            }
                        } else null
                        delay(LiveConversationEndpointPolicy.silenceMs("", activity.heldVowel))
                        probe?.cancel()
                        source.endInput()
                    }
                }
                callbacks.audioFeedback.onSpeechActivity(activity)
            } },
            onEchoCancellationReady = { ready ->
                withContext(Dispatchers.Main.immediate) { callbacks.audioFeedback.onEchoCancellationReady(ready) }
            },
        )
        try {
            source.stream(feedback, onPcm = { bytes, count ->
                val copied = minOf(count / 2, samples.size - size)
                for (i in 0 until copied) {
                    val lo = bytes[2 * i].toInt() and 0xff
                    val hi = bytes[2 * i + 1].toInt() shl 8
                    samples[size + i] = (lo or hi).toShort()
                }
                size += copied
                if (size == samples.size) source.endInput()
            }) {
                withContext(Dispatchers.Main.immediate) {
                    Log.d(TAG, "capture_started realtime_ms=${clock()}")
                    callbacks.onListening()
                    noSpeechTimeout = captureScope.launch {
                        preparation.await()
                        delay(NO_SPEECH_TIMEOUT_MS)
                        source.endInput()
                    }
                }
            }
            val start = firstSpeechSample ?: return@coroutineScope ChatLiveSpeechResult.NoSpeech
            endInput?.cancel()
            callbacks.onSpeechEnd()
            speechRunStart?.let { detectedSpeechSamples += size - it }
            if (detectedSpeechSamples < MINIMUM_DETECTED_SPEECH_SAMPLES) {
                return@coroutineScope ChatLiveSpeechResult.NoSpeech
            }
            val end = minOf((lastSpeechSample ?: size) + POST_ROLL_SAMPLES, size)
            val utterance = samples.copyOfRange(start, end)
            val gain = normalizeHaasSpeechLevel(utterance)
            val text = try {
                preparation.await()
                engineCall { transcribe(utterance) }
            } finally { utterance.fill(0) }
            if (text.isNotBlank()) {
                Log.d(TAG, "recognition_completed realtime_ms=${clock()} speech_ms=${detectedSpeechSamples / 16} " +
                    "characters=${text.length} pcm_gain=$gain")
            }
            if (text.isBlank()) ChatLiveSpeechResult.NoSpeech else ChatLiveSpeechResult.Recognized(text, microphonePauseAt)
        } finally {
            endInput?.cancel()
            noSpeechTimeout?.cancel()
            source.close()
            samples.fill(0)
        }
    }

    private suspend fun probeEndpoint(utterance: ShortArray): String? = try {
        normalizeHaasSpeechLevel(utterance)
        engineCall { transcribe(utterance) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: BackendFailure) {
        Log.d(TAG, "Endpoint probe failed: ${failure.javaClass.simpleName}")
        null
    } finally {
        utterance.fill(0)
    }

    override fun close() = closeEngine()

    private companion object {
        const val TAG = "LamiHaas"
        const val NO_SPEECH_TIMEOUT_MS = 10_000L
        const val ENDPOINT_PROBE_DELAY_MS = 300L
        const val MINIMUM_DETECTED_SPEECH_SAMPLES = 1_920 // 120 ms of VAD-confirmed speech.
        const val MINIMUM_PROBE_SAMPLES = 11_200
        // Neural VAD and the phone's speech-peak confirmation can recognize
        // the first vowel after a quiet initial syllable. Preserve both edges.
        const val PRE_ROLL_SAMPLES = 12_800
        const val POST_ROLL_SAMPLES = 6_400
    }
}
