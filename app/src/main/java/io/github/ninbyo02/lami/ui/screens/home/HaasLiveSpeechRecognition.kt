package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.os.SystemClock
import android.util.Log
import io.github.ninbyo02.lami.asr.platform.haas.LamiHaasAsr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Final-result ASR on the same microphone and echo-cancellation path as live chat. */
internal class HaasLiveSpeechRecognition(
    context: Context,
    private val openAudioSource: () -> ChatLivePcmSource = { ChatLiveSpeechAudioSource.openLocal() },
) : ChatLiveSpeechRecognition, AutoCloseable {
    private val engine = LamiHaasAsr(context)

    suspend fun prepare() = engine.prepare()

    override suspend fun recognize(callbacks: ChatLiveSpeechCallbacks): ChatLiveSpeechResult = try {
        prepare()
        capture(callbacks)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Log.w(TAG, "Haas recognition failed: ${failure.javaClass.simpleName}: ${failure.message}")
        ChatLiveSpeechResult.Failed("Haas-ja-v1.0で音声認識を完了できませんでした。")
    } catch (failure: LinkageError) {
        Log.w(TAG, "Haas runtime unavailable: ${failure.javaClass.simpleName}")
        ChatLiveSpeechResult.Failed("Haas-ja-v1.0のランタイムを読み込めませんでした。")
    }

    private suspend fun capture(callbacks: ChatLiveSpeechCallbacks): ChatLiveSpeechResult = coroutineScope {
        // AudioSource waits for each callback, so capture timers must run in the outer scope.
        val captureScope = this
        val samples = ShortArray(LamiHaasAsr.SAMPLE_RATE * 20)
        val source = openAudioSource()
        var size = 0
        var firstSpeechSample: Int? = null
        var lastSpeechSample: Int? = null
        var microphonePauseAt: Long? = null
        var noSpeechTimeout: Job? = null
        var endInput: Job? = null
        val feedback = callbacks.audioFeedback.copy(
            onSpeechActivity = { activity -> withContext(Dispatchers.Main.immediate) {
                if (activity.speaking) {
                    endInput?.cancel()
                    microphonePauseAt = null
                    lastSpeechSample = null
                    if (firstSpeechSample == null) {
                        noSpeechTimeout?.cancel()
                        firstSpeechSample = (size - PRE_ROLL_SAMPLES).coerceAtLeast(0)
                        callbacks.onSpeechStart()
                    }
                } else if (firstSpeechSample != null && microphonePauseAt == null) {
                    val pausedAt = SystemClock.elapsedRealtime()
                    val first = checkNotNull(firstSpeechSample)
                    val last = size
                    microphonePauseAt = pausedAt
                    lastSpeechSample = last
                    endInput = captureScope.launch {
                        // The microphone stays active during the probe. A slow probe leaves the usual timeout in effect.
                        if (!activity.heldVowel && last - first >= MINIMUM_PROBE_SAMPLES) {
                            launch {
                                delay(ENDPOINT_PROBE_DELAY_MS)
                                val startedAt = SystemClock.elapsedRealtime()
                                val transcript = probeEndpoint(samples.copyOfRange(first, last))
                                val shortWait = transcript?.let(LiveConversationEndpointPolicy::haasShortSilenceMs)
                                val remaining = shortWait?.let { pausedAt + it - SystemClock.elapsedRealtime() }
                                Log.d(TAG, "endpoint_probe_ms=${SystemClock.elapsedRealtime() - startedAt} " +
                                    "short_wait=${remaining != null && remaining >= 0}")
                                if (remaining != null && remaining >= 0) {
                                    delay(remaining)
                                    source.endInput()
                                }
                            }
                        }
                        delay(LiveConversationEndpointPolicy.silenceMs("", activity.heldVowel))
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
                    callbacks.onListening()
                    noSpeechTimeout = captureScope.launch {
                        delay(NO_SPEECH_TIMEOUT_MS)
                        source.endInput()
                    }
                }
            }
            val start = firstSpeechSample ?: return@coroutineScope ChatLiveSpeechResult.NoSpeech
            endInput?.cancel()
            callbacks.onSpeechEnd()
            val end = minOf((lastSpeechSample ?: size) + POST_ROLL_SAMPLES, size)
            val utterance = samples.copyOfRange(start, end)
            val text = try { engine.transcribe(utterance) } finally { utterance.fill(0) }
            if (text.isBlank()) ChatLiveSpeechResult.NoSpeech else ChatLiveSpeechResult.Recognized(text, microphonePauseAt)
        } finally {
            endInput?.cancel()
            noSpeechTimeout?.cancel()
            source.close()
            samples.fill(0)
        }
    }

    private suspend fun probeEndpoint(utterance: ShortArray): String? = try {
        engine.transcribe(utterance)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Log.d(TAG, "Endpoint probe failed: ${failure.javaClass.simpleName}")
        null
    } finally {
        utterance.fill(0)
    }

    override fun close() = engine.close()

    private companion object {
        const val TAG = "LamiHaas"
        const val NO_SPEECH_TIMEOUT_MS = 10_000L
        const val ENDPOINT_PROBE_DELAY_MS = 300L
        const val MINIMUM_PROBE_SAMPLES = 11_200
        const val PRE_ROLL_SAMPLES = 4_800
        const val POST_ROLL_SAMPLES = 3_200
    }
}
