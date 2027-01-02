package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.os.Bundle
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import io.github.ninbyo02.lami.assistant.WakeWordStandby
import io.github.ninbyo02.lami.laya.LayaFinalSpeechReview
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal object ChatLiveSpeechRecognizer {
    // Lifecycle/route changes can cancel one Compose effect while its replacement
    // starts. Wait for the old microphone and recognizer to finish releasing first.
    private val sessionMutex = Mutex()
    private const val TAG = "LiveSpeechRecognizer"
    private const val RECOGNITION_TIMEOUT_MS = 25_000L
    private const val RATE_LIMIT_RETRY_MS = 3_000L
    private const val MINIMUM_LISTENING_MS = 500L
    private const val FOLLOW_UP_OVERLAP_INPUT_MS = 3_200L
    private const val FOLLOW_UP_FINAL_WAIT_MS = 1_200L
    private const val MICROPHONE_PERMISSION_MESSAGE = "ライブ会話にはマイクの許可が必要です。"
    private const val RECOGNITION_FAILURE_MESSAGE = "音声認識を開始または完了できませんでした。もう一度お試しください。"

    suspend fun recognize(
        context: Context,
        onListening: () -> Unit = {},
        onSpeechStart: () -> Unit = {},
        onSpeechEnd: () -> Unit = {},
        onPartialTranscript: (String) -> Unit = {},
        audioFeedback: ChatLiveSpeechAudioFeedback? = null,
        vocabulary: List<String> = emptyList(),
        canStartRecording: () -> Boolean = { true },
    ): ChatLiveSpeechResult = recognizeWithComparison(
        context, onListening, onSpeechStart, onSpeechEnd, onPartialTranscript, audioFeedback,
        comparison = null, vocabulary = vocabulary, canStartRecording = canStartRecording, mayCompare = { false },
    )

    suspend fun recognizeWithComparison(
        context: Context,
        onListening: () -> Unit,
        onSpeechStart: () -> Unit,
        onSpeechEnd: () -> Unit,
        onPartialTranscript: (String) -> Unit,
        audioFeedback: ChatLiveSpeechAudioFeedback?,
        comparison: LiveTurnComparison?,
        vocabulary: List<String> = emptyList(),
        useSmartTurnWaiting: Boolean = false,
        preferAddressedSpeech: Boolean = false,
        mayEndEarly: () -> Boolean = { false },
        localRecognition: ChatLiveSpeechRecognition? = null,
        canStartRecording: () -> Boolean = { true },
        mayCompare: () -> Boolean,
    ): ChatLiveSpeechResult = sessionMutex.withLock { WakeWordStandby.withInteractiveMicrophone { withContext(Dispatchers.Main.immediate) {
        val priority = io.github.ninbyo02.lami.tts.SpeechQualityRuntime.prioritize()
        try {
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                return@withContext ChatLiveSpeechResult.Failed(MICROPHONE_PERMISSION_MESSAGE)
            }
            if (!canStartRecording()) return@withContext ChatLiveSpeechResult.NoSpeech
            if (localRecognition != null) {
                return@withContext localRecognition.recognize(ChatLiveSpeechCallbacks(
                    onListening, onSpeechStart, onSpeechEnd, onPartialTranscript,
                    audioFeedback ?: ChatLiveSpeechAudioFeedback(),
                ))
            }
            val recognizer = try {
                if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                    return@withContext ChatLiveSpeechResult.Unavailable
                }
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } catch (_: UnsupportedOperationException) {
                return@withContext ChatLiveSpeechResult.Unavailable
            } catch (_: SecurityException) {
                return@withContext ChatLiveSpeechResult.Failed(MICROPHONE_PERMISSION_MESSAGE)
            } catch (_: RuntimeException) {
                return@withContext ChatLiveSpeechResult.Failed(RECOGNITION_FAILURE_MESSAGE, retryable = true)
            }

            coroutineScope {
                val result = CompletableDeferred<ChatLiveSpeechResult>()
                val inputReady = CompletableDeferred<Unit>()
                val transcript = ChatLiveSpeechTranscript(preferAddressedSpeech)
                var source: ChatLiveSpeechAudioSource? = null
                var audioJob: Job? = null
                var endInputJob: Job? = null
                var overlapEndJob: Job? = null
                var overlapFinalJob: Job? = null
                var microphoneStartedAt: Long? = null
                var ready = false
                var speechStarted = false
                var speechEnded = false
                var speakerBoundary: Pair<String, Int>? = null
                var segmentConfidence: Pair<String, Float>? = null
                val endpoint = LiveConversationEndpointTracker(preferAddressedSpeech)
                val comparisonCapture = comparison?.capture()
                fun finishInput(plannedEndAtMs: Long? = null) {
                    source?.endInput()
                    if (!speechEnded) {
                        speechEnded = true
                        comparisonCapture?.let {
                            if (mayCompare()) it.legacyEnded(SystemClock.elapsedRealtime(), plannedEndAtMs)
                            else it.discardPause()
                        }
                        onSpeechEnd()
                        if (result.isActive && audioFeedback?.canRetryFollowUp?.invoke() == true) {
                            overlapFinalJob = launch {
                                delay(FOLLOW_UP_FINAL_WAIT_MS)
                                if (audioFeedback.canRetryFollowUp()) {
                                    result.complete(ChatLiveSpeechResult.NoSpeech)
                                }
                            }
                        }
                    }
                }
                fun earlyEndAtMs(): Long? {
                    if (comparisonCapture == null || !mayEndEarly() || !mayCompare()) return null
                    val prediction = comparisonCapture.predictionForPause(endpoint.microphonePauseAt)
                    return endpoint.smartTurnEarlyEndAtMs(prediction)
                }
                fun scheduleInputEnd() {
                    endInputJob?.cancel()
                    val startedAt = microphoneStartedAt ?: return
                    if (!speechStarted || speechEnded || !result.isActive) return
                    val now = SystemClock.elapsedRealtime()
                    val remaining = endpoint.remainingInputEndMs(now) ?: return
                    val minimumEndAt = startedAt + MINIMUM_LISTENING_MS
                    val usualEndAt = maxOf(now + remaining, minimumEndAt)
                    val earlyAt = earlyEndAtMs()?.coerceAtLeast(minimumEndAt)
                    endInputJob = launch {
                        if (earlyAt != null && earlyAt < usualEndAt) {
                            delay((earlyAt - now).coerceAtLeast(0))
                            val checkedAt = SystemClock.elapsedRealtime()
                            if (!result.isActive || speechEnded) return@launch
                            if (checkedAt in earlyAt..<usualEndAt && earlyEndAtMs()?.let { it <= checkedAt } == true) {
                                finishInput(plannedEndAtMs = usualEndAt)
                                return@launch
                            }
                        }
                        delay((usualEndAt - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                        val cutoff = SystemClock.elapsedRealtime()
                        if (!result.isActive || speechEnded || endpoint.remainingInputEndMs(cutoff) != 0L) return@launch
                        if (!endpoint.speaking && useSmartTurnWaiting && comparisonCapture != null && mayCompare()) {
                            val prediction = comparisonCapture.predictionForPause(endpoint.microphonePauseAt)
                            val extraWait = endpoint.remainingSmartTurnWaitMs(cutoff, prediction)
                            if (extraWait > 0) {
                                comparisonCapture.beginExtraWait(cutoff)
                                delay(extraWait)
                            }
                        }
                        if (result.isActive && !speechEnded) finishInput()
                    }
                }
                fun startSpeech() {
                    if (!speechStarted) {
                        speechStarted = true
                        onSpeechStart()
                        if (audioFeedback?.canRetryFollowUp?.invoke() == true) {
                            // Continuous TV speech can prevent a VAD pause even after a short follow-up.
                            overlapEndJob = launch {
                                delay(FOLLOW_UP_OVERLAP_INPUT_MS)
                                if (result.isActive && !speechEnded && audioFeedback.canRetryFollowUp()) finishInput()
                            }
                        }
                    }
                }
                fun publishTranscript(text: String) {
                    if (!speechStarted) startSpeech()
                    val stableFollowUp = audioFeedback?.canEndFollowUp?.invoke(text) == true
                    endpoint.onTranscript(text, SystemClock.elapsedRealtime(), stableFollowUp = stableFollowUp)
                    audioFeedback?.speakerAudio?.let { audio ->
                        if (stableFollowUp || preferAddressedSpeech && liveSpeechHasAddressedQuestion(text)) {
                            val words = liveSpeechWords(text)
                            if (speakerBoundary?.first != words) speakerBoundary = words to audio.position()
                        } else speakerBoundary = null
                    }
                    onPartialTranscript(text)
                }
                val listener = object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        if (result.isActive && !ready) {
                            ready = true
                            inputReady.complete(Unit)
                        }
                    }

                    override fun onBeginningOfSpeech() {
                        if (result.isActive) startSpeech()
                    }

                    override fun onEndOfSpeech() {
                        if (result.isActive) scheduleInputEnd()
                    }

                    override fun onResults(results: Bundle?) {
                        if (!result.isActive) return
                        val alternatives = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val text = transcript.finish(alternatives)
                        if (text != null && transcript.requiresFinalClarification(
                                alternatives, results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES),
                            )) {
                            finishInput()
                            result.complete(ChatLiveSpeechResult.Failed(
                                LayaFinalSpeechReview.CLARIFICATION, ambiguousIntent = true,
                            ))
                        } else if (text == null) {
                            if (speechStarted && audioFeedback?.canRetryFollowUp?.invoke() == true) finishInput()
                            result.complete(ChatLiveSpeechResult.NoSpeech)
                        } else {
                            if (!speechStarted) startSpeech()
                            val confidence = recognitionConfidence(results)
                                ?: segmentConfidence?.takeIf { (words, _) -> words == liveSpeechWords(text) }?.second
                            audioFeedback?.onFinalConfidence?.invoke(confidence)
                            speakerBoundary?.let { (words, position) ->
                                if (endpoint.speaking && words == liveSpeechWords(text)) audioFeedback?.speakerAudio?.endNear(position)
                            }
                            finishInput()
                            result.complete(ChatLiveSpeechResult.Recognized(text, endpoint.microphonePauseAt))
                        }
                    }

                    override fun onSegmentResults(segmentResults: Bundle) {
                        if (!result.isActive) return
                        val alternatives = segmentResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val first = alternatives?.firstOrNull { it.isNotBlank() }
                        if (first != null) segmentConfidence = recognitionConfidence(segmentResults)?.let {
                            liveSpeechWords(first) to it
                        }
                        transcript.commit(alternatives, segmentResults.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES))
                            ?.let(::publishTranscript)
                        scheduleInputEnd()
                    }

                    override fun onEndOfSegmentedSession() {
                        onResults(null)
                    }

                    override fun onError(error: Int) {
                        if (!result.isActive) return
                        val failure = errorResult(error)
                        if (failure != ChatLiveSpeechResult.NoSpeech) Log.d(TAG, "Recognition ended with error $error")
                        if (failure == ChatLiveSpeechResult.NoSpeech && speechStarted &&
                            audioFeedback?.canRetryFollowUp?.invoke() == true
                        ) finishInput()
                        result.complete(failure)
                    }

                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onPartialResults(partialResults: Bundle?) {
                        if (!result.isActive) return
                        transcript.update(partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION))
                            ?.let { text ->
                                publishTranscript(text)
                                scheduleInputEnd()
                            }
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                }

                try {
                    val input = ChatLiveSpeechAudioSource.open().also { source = it }
                    audioJob = launch {
                        try {
                            inputReady.await()
                            val feedback = (audioFeedback ?: ChatLiveSpeechAudioFeedback()).copy(
                                onSpeechActivity = { activity ->
                                    val observedAt = SystemClock.elapsedRealtime()
                                    withContext(Dispatchers.Main.immediate) {
                                        if (result.isActive && !speechEnded) {
                                            endpoint.onSpeechActivity(activity.speaking, observedAt, activity.heldVowel)
                                            if (activity.speaking) {
                                                comparisonCapture?.let {
                                                    if (mayCompare()) it.resumed(observedAt) else it.discardPause()
                                                }
                                                startSpeech()
                                            } else {
                                                if (comparisonCapture != null && mayCompare()) {
                                                    comparisonCapture.paused(observedAt, comparisonCapture.audio.snapshot()) {
                                                        if (earlyEndAtMs() != null) scheduleInputEnd()
                                                    }
                                                }
                                            }
                                            scheduleInputEnd()
                                            audioFeedback?.onSpeechActivity?.invoke(activity)
                                        }
                                    }
                                },
                                onEchoCancellationReady = { ready ->
                                    withContext(Dispatchers.Main.immediate) {
                                        if (result.isActive && !speechEnded) audioFeedback?.onEchoCancellationReady?.invoke(ready)
                                    }
                                },
                            )
                            if (!result.isActive) return@launch
                            val recorded = input.stream(
                                feedback, comparisonCapture?.audio?.let { it::append }, canStartRecording,
                            ) {
                                withContext(Dispatchers.Main.immediate) {
                                    if (result.isActive) {
                                        microphoneStartedAt = SystemClock.elapsedRealtime()
                                        onListening()
                                    }
                                }
                            }
                            if (!recorded) result.complete(ChatLiveSpeechResult.NoSpeech)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: SecurityException) {
                            result.complete(ChatLiveSpeechResult.Failed(MICROPHONE_PERMISSION_MESSAGE))
                        } catch (failure: IOException) {
                            if (result.isActive) {
                                Log.w(TAG, "Microphone input interrupted", failure)
                                result.complete(errorResult(SpeechRecognizer.ERROR_AUDIO))
                            }
                        } catch (_: Exception) {
                            if (result.isActive) result.complete(ChatLiveSpeechResult.Failed("マイクから音声を取得できませんでした。"))
                        }
                    }
                    recognizer.setRecognitionListener(listener)
                    val intent = recognitionIntent().putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, input.descriptor)
                    if (vocabulary.isNotEmpty()) {
                        intent.putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(vocabulary))
                    }
                    recognizer.startListening(intent)
                    withTimeoutOrNull(RECOGNITION_TIMEOUT_MS) { result.await() } ?: if (microphoneStartedAt != null && !speechStarted) {
                        ChatLiveSpeechResult.NoSpeech
                    } else {
                        ChatLiveSpeechResult.Failed(RECOGNITION_FAILURE_MESSAGE, retryable = true)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: SecurityException) {
                    ChatLiveSpeechResult.Failed(MICROPHONE_PERMISSION_MESSAGE)
                } catch (_: IllegalStateException) {
                    ChatLiveSpeechResult.Failed(RECOGNITION_FAILURE_MESSAGE, retryable = true)
                } catch (_: IOException) {
                    errorResult(SpeechRecognizer.ERROR_AUDIO)
                } catch (_: Exception) {
                    ChatLiveSpeechResult.Failed(RECOGNITION_FAILURE_MESSAGE)
                } finally {
                    val incomplete = result.isActive
                    result.cancel()
                    endInputJob?.cancel()
                    overlapEndJob?.cancel()
                    overlapFinalJob?.cancel()
                    if (incomplete) runCatching { recognizer.cancel() }
                    runCatching { recognizer.destroy() }
                    source?.close()
                    withContext(NonCancellable) { audioJob?.cancelAndJoin() }
                    comparisonCapture?.discardPause()
                    comparisonCapture?.audio?.clear()
                }
            }
        } finally { priority?.close() }
    } } }

    private fun recognitionIntent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, LayaFinalSpeechReview.MAX_HYPOTHESES)
        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        .putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY)
        .putExtra(RecognizerIntent.EXTRA_HIDE_PARTIAL_TRAILING_PUNCTUATION, true)
        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, ChatLiveSpeechAudioSource.SAMPLE_RATE)
        .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)

    private fun recognitionConfidence(results: Bundle?): Float? {
        val index = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.indexOfFirst { it.isNotBlank() } ?: return null
        return results.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)?.getOrNull(index)?.takeIf { it in 0f..1f }
    }

    internal fun errorResult(error: Int): ChatLiveSpeechResult = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> ChatLiveSpeechResult.NoSpeech
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
            ChatLiveSpeechResult.Unavailable
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> ChatLiveSpeechResult.Failed(MICROPHONE_PERMISSION_MESSAGE)
        SpeechRecognizer.ERROR_AUDIO -> ChatLiveSpeechResult.Failed("マイクから音声を取得できませんでした。", retryable = true)
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT,
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED, SpeechRecognizer.ERROR_SERVER ->
            ChatLiveSpeechResult.Failed(RECOGNITION_FAILURE_MESSAGE, retryable = true)
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> ChatLiveSpeechResult.Failed(
            "音声認識が混み合っています。少し待ってからもう一度お試しください。",
            retryable = true,
            minimumRetryDelayMs = RATE_LIMIT_RETRY_MS,
        )
        else -> ChatLiveSpeechResult.Failed(RECOGNITION_FAILURE_MESSAGE)
    }
}
