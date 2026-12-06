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

internal sealed interface ChatLiveSpeechResult {
    data class Recognized(val text: String) : ChatLiveSpeechResult
    data object NoSpeech : ChatLiveSpeechResult
    data object Unavailable : ChatLiveSpeechResult
    data class Failed(val message: String) : ChatLiveSpeechResult
}

internal object ChatLiveSpeechRecognizer {
    private const val RECOGNITION_TIMEOUT_MS = 25_000L
    private const val MINIMUM_LISTENING_MS = 5_000L
    private const val END_OF_SPEECH_GRACE_MS = 1_200L
    private const val MICROPHONE_PERMISSION_MESSAGE = "ライブ会話にはマイクの許可が必要です。"
    private const val RECOGNITION_FAILURE_MESSAGE = "音声認識を開始または完了できませんでした。もう一度お試しください。"

    suspend fun recognize(
        context: Context,
        onListening: () -> Unit = {},
        onSpeechStart: () -> Unit = {},
        onSpeechEnd: () -> Unit = {},
        onPartialTranscript: (String) -> Unit = {},
    ): ChatLiveSpeechResult = withContext(Dispatchers.Main.immediate) {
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
                fun finishInput() {
                    source?.endInput()
                    if (!speechEnded) {
                        speechEnded = true
                        onSpeechEnd()
                    }
                }
                fun scheduleInputEnd() {
                    val startedAt = microphoneStartedAt ?: return
                    endInputJob?.cancel()
                    endInputJob = launch {
                        delay(maxOf(END_OF_SPEECH_GRACE_MS,
                            MINIMUM_LISTENING_MS - (SystemClock.elapsedRealtime() - startedAt)))
                        if (result.isActive) finishInput()
                    }
                }
                val listener = object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        if (result.isActive && !ready) {
                            ready = true
                            inputReady.complete(Unit)
                        }
                    }

                    override fun onBeginningOfSpeech() {
                        if (result.isActive) {
                            endInputJob?.cancel()
                            if (!speechStarted) {
                                speechStarted = true
                                onSpeechStart()
                            }
                        }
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
                            finishInput()
                            result.complete(ChatLiveSpeechResult.Recognized(text))
                        }
                    }

                    override fun onSegmentResults(segmentResults: Bundle) {
                        if (!result.isActive) return
                        transcript.commit(segmentResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION))
                            ?.let(onPartialTranscript)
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
                                endInputJob?.cancel()
                                onPartialTranscript(text)
                            }
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                }

                try {
                    val input = ChatLiveSpeechAudioSource.open().also { source = it }
                    audioJob = launch {
                        try {
                            inputReady.await()
                            if (result.isActive) input.stream {
                                withContext(Dispatchers.Main.immediate) {
                                    if (result.isActive) {
                                        microphoneStartedAt = SystemClock.elapsedRealtime()
                                        onListening()
                                    }
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: SecurityException) {
                            result.complete(ChatLiveSpeechResult.Failed(MICROPHONE_PERMISSION_MESSAGE))
                        } catch (_: Exception) {
                            if (result.isActive) result.complete(ChatLiveSpeechResult.Failed("マイクから音声を取得できませんでした。"))
                        }
                    }
                    recognizer.setRecognitionListener(listener)
                    recognizer.startListening(recognitionIntent().putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, input.descriptor))
                    withTimeoutOrNull(RECOGNITION_TIMEOUT_MS) { result.await() } ?: if (ready && !speechStarted) {
                        ChatLiveSpeechResult.NoSpeech
                    } else {
                        ChatLiveSpeechResult.Failed(RECOGNITION_FAILURE_MESSAGE)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: SecurityException) {
                    ChatLiveSpeechResult.Failed(MICROPHONE_PERMISSION_MESSAGE)
                } catch (_: IllegalStateException) {
                    ChatLiveSpeechResult.Failed(RECOGNITION_FAILURE_MESSAGE)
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
                }
            }
        } finally { priority?.close() }
    }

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

    private fun errorResult(error: Int): ChatLiveSpeechResult = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> ChatLiveSpeechResult.NoSpeech
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
            ChatLiveSpeechResult.Unavailable
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> ChatLiveSpeechResult.Failed(MICROPHONE_PERMISSION_MESSAGE)
        SpeechRecognizer.ERROR_AUDIO -> ChatLiveSpeechResult.Failed("マイクから音声を取得できませんでした。")
        else -> ChatLiveSpeechResult.Failed(RECOGNITION_FAILURE_MESSAGE)
    }
}
