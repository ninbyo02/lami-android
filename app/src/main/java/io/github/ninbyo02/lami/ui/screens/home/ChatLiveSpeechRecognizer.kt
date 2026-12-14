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
    private const val RECOGNITION_TIMEOUT_MS = 25_000L
    private const val MINIMUM_LISTENING_MS = 500L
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
        canStartRecording: () -> Boolean = { true },
        mayCompare: () -> Boolean,
    ): ChatLiveSpeechResult = sessionMutex.withLock { withContext(Dispatchers.Main.immediate) {
        val priority = io.github.ninbyo02.lami.tts.SpeechQualityRuntime.prioritize()
        try {
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                return@withContext ChatLiveSpeechResult.Failed(MICROPHONE_PERMISSION_MESSAGE)
            }
            val recognizer = try {
                if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                    return@withContext ChatLiveSpeechResult.Unavailable
                }
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } catch (_: UnsupportedOperationException) {
                return@withContext ChatLiveSpeechResult.Unavailable
            } catch (_: RuntimeException) {
                return@withContext ChatLiveSpeechResult.Failed(RECOGNITION_FAILURE_MESSAGE)
            }

            coroutineScope {
                val result = CompletableDeferred<ChatLiveSpeechResult>()
                val inputReady = CompletableDeferred<Unit>()
                val transcript = ChatLiveSpeechTranscript()
                var source: ChatLiveSpeechAudioSource? = null
                var audioJob: Job? = null
                var endInputJob: Job? = null
                var microphoneStartedAt: Long? = null
                var ready = false
                var speechStarted = false
                var speechEnded = false
                val endpoint = LiveConversationEndpointTracker()
                val comparisonCapture = comparison?.capture()
                fun finishInput() {
                    source?.endInput()
                    if (!speechEnded) {
                        speechEnded = true
                        comparisonCapture?.let {
                            if (mayCompare()) it.legacyEnded(SystemClock.elapsedRealtime()) else it.discardPause()
                        }
                        onSpeechEnd()
                    }
                }
                fun scheduleInputEnd() {
                    val startedAt = microphoneStartedAt ?: return
                    if (!speechStarted || speechEnded) return
                    val now = SystemClock.elapsedRealtime()
                    val remainingSilence = endpoint.remainingSilenceMs(now) ?: return
                    endInputJob?.cancel()
                    endInputJob = launch {
                        delay(maxOf(remainingSilence,
                            MINIMUM_LISTENING_MS - (now - startedAt)))
                        if (result.isActive && !endpoint.speaking) finishInput()
                    }
                }
                fun startSpeech() {
                    endInputJob?.cancel()
                    if (!speechStarted) {
                        speechStarted = true
                        onSpeechStart()
                    }
                }
                fun publishTranscript(text: String) {
                    if (!speechStarted) startSpeech()
                    endpoint.onTranscript(text, SystemClock.elapsedRealtime())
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
                        val text = transcript.finish(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION))
                        if (text == null) {
                            result.complete(ChatLiveSpeechResult.NoSpeech)
                        } else {
                            if (!speechStarted) startSpeech()
                            finishInput()
                            result.complete(ChatLiveSpeechResult.Recognized(text, endpoint.microphonePauseAt))
                        }
                    }

                    override fun onSegmentResults(segmentResults: Bundle) {
                        if (!result.isActive) return
                        transcript.commit(segmentResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION))
                            ?.let(::publishTranscript)
                        scheduleInputEnd()
                    }

                    override fun onEndOfSegmentedSession() {
                        onResults(null)
                    }

                    override fun onError(error: Int) {
                        result.complete(errorResult(error))
                    }

                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onPartialResults(partialResults: Bundle?) {
                        if (!result.isActive) return
                        transcript.update(partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION))
                            ?.let { text ->
                                publishTranscript(text)
                                if (endpoint.speaking) endInputJob?.cancel() else scheduleInputEnd()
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
                                                    comparisonCapture.paused(observedAt, comparisonCapture.audio.snapshot())
                                                }
                                                scheduleInputEnd()
                                            }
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
                    withTimeoutOrNull(RECOGNITION_TIMEOUT_MS) { result.await() } ?: if (ready && !speechStarted) {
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
                    ChatLiveSpeechResult.Failed("マイクから音声を取得できませんでした。")
                } catch (_: Exception) {
                    ChatLiveSpeechResult.Failed(RECOGNITION_FAILURE_MESSAGE)
                } finally {
                    val incomplete = result.isActive
                    result.cancel()
                    endInputJob?.cancel()
                    if (incomplete) runCatching { recognizer.cancel() }
                    runCatching { recognizer.destroy() }
                    source?.close()
                    withContext(NonCancellable) { audioJob?.cancelAndJoin() }
                    comparisonCapture?.discardPause()
                    comparisonCapture?.audio?.clear()
                }
            }
        } finally { priority?.close() }
    } }

    private fun recognitionIntent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        .putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY)
        .putExtra(RecognizerIntent.EXTRA_HIDE_PARTIAL_TRAILING_PUNCTUATION, true)
        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, ChatLiveSpeechAudioSource.SAMPLE_RATE)
        .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)

    internal fun errorResult(error: Int): ChatLiveSpeechResult = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> ChatLiveSpeechResult.NoSpeech
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
            ChatLiveSpeechResult.Unavailable
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> ChatLiveSpeechResult.Failed(MICROPHONE_PERMISSION_MESSAGE)
        SpeechRecognizer.ERROR_AUDIO -> ChatLiveSpeechResult.Failed("マイクから音声を取得できませんでした。", retryable = true)
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT,
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED, SpeechRecognizer.ERROR_SERVER ->
            ChatLiveSpeechResult.Failed(RECOGNITION_FAILURE_MESSAGE, retryable = true)
        else -> ChatLiveSpeechResult.Failed(RECOGNITION_FAILURE_MESSAGE)
    }
}
