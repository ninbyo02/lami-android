package io.github.ninbyo02.lami.tts

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.annotation.MainThread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Speaks one cue at a time and reports when it has finished playing. */
@MainThread
internal class GroupPhotoSpeech(context: Context) : AutoCloseable {
    private data class Cue(val id: String, val onFinished: (Boolean) -> Unit)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mutableAvailable = MutableStateFlow<Boolean?>(null)
    val available: StateFlow<Boolean?> = mutableAvailable.asStateFlow()
    private var engine: TextToSpeech? = null
    private var closed = false
    private var current: Cue? = null
    private var nextId = 0L
    val isSpeaking: Boolean get() = current != null

    private val initializationTimeout = Runnable { finishInitialization(TextToSpeech.ERROR) }
    private val playbackTimeout = Runnable {
        val cue = current ?: return@Runnable
        stop()
        cue.onFinished(false)
    }

    private val listener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) {
            mainHandler.post { finishCue(utteranceId, played = true) }
        }

        @Deprecated("Deprecated by Android; kept for TTS engines using the original callback.")
        override fun onError(utteranceId: String?) {
            mainHandler.post { finishCue(utteranceId, played = false) }
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            mainHandler.post { finishCue(utteranceId, played = false) }
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            mainHandler.post { finishCue(utteranceId, played = false) }
        }
    }

    init {
        engine = runCatching {
            TextToSpeech(context.applicationContext) { status ->
                mainHandler.post { finishInitialization(status) }
            }
        }.getOrNull()
        if (engine == null) {
            finishInitialization(TextToSpeech.ERROR)
        } else {
            mainHandler.postDelayed(initializationTimeout, INITIALIZATION_TIMEOUT_MS)
        }
    }

    /** Returns whether playback started. A cancelled cue has no completion callback. */
    fun speak(text: String, onFinished: (Boolean) -> Unit = {}): Boolean {
        val tts = engine ?: return false
        if (mutableAvailable.value != true || isSpeaking || text.isBlank()) return false

        val cue = Cue("group-photo-${++nextId}", onFinished)
        current = cue
        val accepted = runCatching {
            tts.speak(text, TextToSpeech.QUEUE_ADD, null, cue.id) == TextToSpeech.SUCCESS
        }.getOrDefault(false)
        if (!accepted) {
            current = null
            return false
        }
        mainHandler.postDelayed(playbackTimeout, PLAYBACK_TIMEOUT_MS)
        return true
    }

    fun stop() {
        if (current == null) return
        current = null
        mainHandler.removeCallbacks(playbackTimeout)
        runCatching { engine?.stop() }
    }

    override fun close() {
        if (closed) return
        closed = true
        mainHandler.removeCallbacks(initializationTimeout)
        stop()
        releaseEngine()
    }

    private fun finishInitialization(status: Int) {
        if (closed || mutableAvailable.value != null) return
        mainHandler.removeCallbacks(initializationTimeout)
        val tts = engine
        val ready = tts != null && status == TextToSpeech.SUCCESS && runCatching {
            val voice = tts.offlineJapaneseVoice() ?: return@runCatching false
            val audio = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            tts.setVoice(voice) == TextToSpeech.SUCCESS &&
                tts.setAudioAttributes(audio) == TextToSpeech.SUCCESS &&
                tts.setOnUtteranceProgressListener(listener) == TextToSpeech.SUCCESS
        }.getOrDefault(false)
        if (!ready) releaseEngine()
        mutableAvailable.value = ready
    }

    private fun finishCue(id: String?, played: Boolean) {
        val cue = current?.takeIf { it.id == id } ?: return
        current = null
        mainHandler.removeCallbacks(playbackTimeout)
        cue.onFinished(played)
    }

    private fun releaseEngine() {
        val tts = engine
        engine = null
        runCatching { tts?.shutdown() }
    }

    companion object {
        const val SHUTTER_CUE = "はい、チーズ！"
        private const val INITIALIZATION_TIMEOUT_MS = 8_000L
        private const val PLAYBACK_TIMEOUT_MS = 8_000L
    }
}
