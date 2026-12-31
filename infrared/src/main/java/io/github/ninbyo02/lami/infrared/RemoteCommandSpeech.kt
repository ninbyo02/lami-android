package io.github.ninbyo02.lami.infrared

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

internal const val LOCAL_REMOTE_SPEECH_UNAVAILABLE = "端末内の日本語音声認識を利用できません。"

internal fun isRemoteCommandSpeechAvailable(context: Context): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)

/** Runs a single command with Android's on-device service. All calls run on the main thread. */
internal fun listenForRemoteCommand(
    context: Context,
    onStatus: (String) -> Unit,
    onResult: (RemoteSpeechResult) -> Unit,
): AutoCloseable {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) throw UnsupportedOperationException()
    val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
    val handler = Handler(Looper.getMainLooper())
    val timeout = Runnable {
        onResult(RemoteSpeechResult.Failed("端末内の音声認識がタイムアウトしました。"))
    }
    try {
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = onStatus("話してください。端末内で認識します。")
            override fun onBeginningOfSpeech() = onStatus("聞き取っています…")
            override fun onEndOfSpeech() = onStatus("音声を認識しています…")
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit

            override fun onResults(results: Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim()
                onResult(if (text.isNullOrEmpty()) RemoteSpeechResult.Failed("声を聞き取れませんでした。")
                    else RemoteSpeechResult.Transcript(text))
            }

            override fun onError(error: Int) {
                val message = when (error) {
                    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> LOCAL_REMOTE_SPEECH_UNAVAILABLE
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "声を聞き取れませんでした。"
                    else -> "端末内の音声認識を完了できませんでした。"
                }
                onResult(RemoteSpeechResult.Failed(message))
            }
        })
        recognizer.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        })
        handler.postDelayed(timeout, 25_000L)
    } catch (error: RuntimeException) {
        runCatching { recognizer.destroy() }
        throw error
    }
    return AutoCloseable {
        handler.removeCallbacks(timeout)
        runCatching { recognizer.cancel() }
        runCatching { recognizer.destroy() }
    }
}
