package io.github.ninbyo02.lami.tts

import android.content.Context
import android.util.Log
import androidx.annotation.MainThread
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** System TTS synthesis stays silent until LAMI's own PCM player has verified the permitted route. */
@MainThread
internal class RoutedAndroidSpeech(
    private val context: Context,
    private val playback: LiveVoicePlayback?,
    private val onSpeaking: (Boolean) -> Unit,
    private val requireOfflineJapanese: Boolean = true,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var authorization: SpeechOutputAuthorization? = null
    private var job: Job? = null

    fun speak(
        text: String,
        output: SpeechOutputAuthorization,
        trace: LiveConversationTtsTrace? = null,
        rate: Float = AndroidTtsController.DEFAULT_SPEECH_RATE,
        pitch: Float = AndroidTtsController.DEFAULT_PITCH,
    ) {
        val previous = job
        stop()
        if (!output.isCurrent()) {
            output.fail()
            trace?.finish("speech_output_unavailable")
            return
        }
        authorization = output
        val request = scope.launch(start = CoroutineStart.LAZY) {
            try {
                previous?.join()
                val session = openRoutedAndroidSpeechSession(context, requireOfflineJapanese, rate, pitch)
                try {
                    val speech = TtsSummaryBuilder.build(text, SpeechTextBuilder.build(text, replacePlaceNames = true))
                    val parts = VoiceAuditionTextChunks.split(speech)
                    if (parts.isNotEmpty()) coroutineScope {
                        val chunks = Channel<FloatArray>(1)
                        launch {
                            try {
                                for (part in parts) {
                                    output.ensureCurrent()
                                    chunks.send(session.synthesize(part))
                                }
                            } finally { chunks.close() }
                        }
                        val mouth = playback?.begin(LiveVoiceOutput.ANDROID_REPLY)
                        try {
                            withContext(Dispatchers.IO + output + (trace ?: EmptyCoroutineContext) + (mouth ?: EmptyCoroutineContext)) {
                                playVoicePcm(chunks, CompletableDeferred<Long>())
                            }
                        } finally {
                            chunks.cancel()
                            mouth?.close()
                        }
                    }
                } finally {
                    withContext(NonCancellable) { session.close() }
                }
                trace?.finish("local_complete")
            } catch (cancelled: CancellationException) {
                trace?.finish("cancelled")
                throw cancelled
            } catch (failure: Exception) {
                output.fail()
                Log.w("RoutedAndroidSpeech", "Speech ended: ${failure.javaClass.simpleName}")
                trace?.finish("speech_output_unavailable")
            } finally {
                output.revoke()
                if (authorization === output) {
                    authorization = null
                    job = null
                    onSpeaking(false)
                }
            }
        }
        job = request
        onSpeaking(true)
        request.start()
    }

    fun stop() {
        val active = authorization ?: return
        authorization = null
        active.revoke()
        job?.cancel()
        job = null
        onSpeaking(false)
    }

    fun shutdown() {
        stop()
        scope.cancel()
    }
}
