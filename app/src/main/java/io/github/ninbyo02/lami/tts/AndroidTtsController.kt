package io.github.ninbyo02.lami.tts

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import io.github.ninbyo02.lami.util.DebugTraceFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

private const val DEFAULT_TTS_SPEECH_RATE = 0.92f
private const val DEFAULT_TTS_PITCH = 1.18f
internal const val ANDROID_SENTENCE_POSE_MS = 80L
private const val TTS_REFERENCE_PHRASE = "こんにちは。ラミィです。今日はどんなお手伝いをしましょうか。"
private const val TTS_REFERENCE_PHRASE_2 = "はい、了解しました。少しお待ちくださいね。内容を確認します。"
private const val TTS_REFERENCE_PHRASE_3 = "それでは設定内容を順番に説明しますね。まず最初に、必要な項目を確認しましょう。"
private const val TTS_REFERENCE_PHRASE_4 = "大丈夫ですよ。落ち着いて進めれば、きっとうまくいきます。"

class AndroidTtsController internal constructor(
    context: Context,
    private val requireOfflineJapanese: Boolean,
    private val playback: LiveVoicePlayback?,
) : LamiVoiceEngine {
    constructor(context: Context, requireOfflineJapanese: Boolean = false) : this(context, requireOfflineJapanese, null)

    private data class SubmittedUtterance(val submittedAtMs: Long, val endsSentence: Boolean)

    companion object {
        const val DEFAULT_SPEECH_RATE: Float = DEFAULT_TTS_SPEECH_RATE
        const val DEFAULT_PITCH: Float = DEFAULT_TTS_PITCH
        const val MIN_SPEECH_RATE: Float = 0.70f
        const val MAX_SPEECH_RATE: Float = 1.20f
        const val MIN_PITCH: Float = 0.80f
        const val MAX_PITCH: Float = 1.40f
        const val AUTO_SPEAK_COOLDOWN_MS: Long = 0L
        private const val LOG_TAG = "LamiTts"
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var onPlaybackStateChanged: ((Boolean) -> Unit)? = null
    private var tts: TextToSpeech? = null
    private var isReady = false
    private var initializationFailed = false
    private var isShutdown = false
    private var waitingForPlaceReadings = false
    private var currentSpeechRate: Float = DEFAULT_TTS_SPEECH_RATE
    private var currentPitch: Float = DEFAULT_TTS_PITCH
    @Volatile
    private var lastPlaybackEndedAtMs: Long = 0L
    private var playbackStateRevision = 0L
    private val submittedUtterances = mutableMapOf<String, SubmittedUtterance>()
    private val awaitingFirstAudio = ConcurrentHashMap.newKeySet<String>()
    private var mouthTrack: LiveVoicePlayback.Track? = null
    private var mouthUtteranceId: String? = null
    private var readyUntilMs = 0L
    private val _isSpeaking = MutableStateFlow(false)
    override val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()
    private val playbackQueue = TtsPlaybackQueue(
        submit = ::submitToEngine,
        onBusyChanged = { busy ->
            if (!busy) {
                closeMouth()
                markPlaybackEnded()
            }
            notifyPlaybackState(busy)
        },
        prepare = ::prepareSpeech,
    )

    init {
        onMain {
            tts = TextToSpeech(appContext) { status ->
                // Posting also handles an engine that initializes before the constructor returns.
                mainHandler.post { onInitialized(status) }
            }
        }
    }

    private fun onInitialized(status: Int) {
        if (isShutdown) return
        if (status != TextToSpeech.SUCCESS) {
            Log.e(LOG_TAG, "initialized status=failure error_code=$status")
            isReady = false
            initializationFailed = true
            playbackQueue.setReady(false)
            stopInternal()
            return
        }
        initializationFailed = false
        val languageResult = if (requireOfflineJapanese) {
            val engine = tts
            val voice = engine?.offlineJapaneseVoice()
            if (engine == null || voice == null || engine.setVoice(voice) != TextToSpeech.SUCCESS) {
                Log.w(LOG_TAG, "initialized status=failure reason=offline_japanese_voice_unavailable")
                initializationFailed = true
                playbackQueue.setReady(false)
                stopInternal()
                return
            }
            TextToSpeech.SUCCESS
        } else {
            tts?.setLanguage(Locale.JAPANESE)
        }
        Log.i(LOG_TAG, "initialized status=success language_result=$languageResult")
        trace("initialized status=success language_result=$languageResult")
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                val startedAt = SystemClock.elapsedRealtime()
                mainHandler.post {
                    if (utteranceId == null || !playbackQueue.onStart(utteranceId)) return@post
                    openMouth(utteranceId)
                    val latency = startedAt - (submittedUtterances[utteranceId]?.submittedAtMs ?: return@post)
                    val message = "playback_started utterance_id=$utteranceId submit_to_start_ms=$latency"
                    Log.i(LOG_TAG, message)
                    trace(message)
                }
            }

            override fun onAudioAvailable(utteranceId: String?, audio: ByteArray?) {
                // Only the first PCM callback is needed for latency measurement. Do not
                // post every audio buffer or retain/copy PCM on the application thread.
                if (audio == null || audio.isEmpty() || utteranceId == null || !awaitingFirstAudio.remove(utteranceId)) return
                val readyAt = SystemClock.elapsedRealtime()
                mainHandler.post {
                    val submittedAt = submittedUtterances[utteranceId]?.submittedAtMs ?: return@post
                    trace("first_audio_ready utterance_id=$utteranceId submit_to_audio_ms=${readyAt - submittedAt}")
                }
            }

            override fun onDone(utteranceId: String?) {
                mainHandler.post { finishUtterance(utteranceId, "playback_done", completed = true) }
            }

            @Deprecated("Deprecated by Android; kept for compatibility with older TTS callbacks.")
            override fun onError(utteranceId: String?) {
                mainHandler.post { finishUtterance(utteranceId, "playback_error error_code=legacy") }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                mainHandler.post { finishUtterance(utteranceId, "playback_error error_code=$errorCode") }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                mainHandler.post {
                    if (utteranceId == null || !playbackQueue.onStart(utteranceId)) return@post
                    if (interrupted) stopInternal()
                    else finishUtterance(utteranceId, "playback_stopped")
                }
            }
        })
        isReady = true
        playbackQueue.setReady(!waitingForPlaceReadings)
    }

    override fun setOnPlaybackStateChanged(listener: (Boolean) -> Unit) {
        onMain { onPlaybackStateChanged = listener }
    }

    override fun speak(text: String) {
        speakWithQueueMode(text, TextToSpeech.QUEUE_FLUSH)
    }

    override fun speakQueued(text: String) {
        speakWithQueueMode(text, TextToSpeech.QUEUE_ADD)
    }

    fun speakReferencePhrase() {
        speak(TTS_REFERENCE_PHRASE)
    }

    fun speakReferencePhrase2() {
        speak(TTS_REFERENCE_PHRASE_2)
    }

    fun speakReferencePhrase3() {
        speak(TTS_REFERENCE_PHRASE_3)
    }

    fun speakReferencePhrase4() {
        speak(TTS_REFERENCE_PHRASE_4)
    }

    fun setSpeechRate(rate: Float) {
        onMain { currentSpeechRate = rate.coerceIn(MIN_SPEECH_RATE, MAX_SPEECH_RATE) }
    }

    fun setPitch(pitch: Float) {
        onMain { currentPitch = pitch.coerceIn(MIN_PITCH, MAX_PITCH) }
    }

    fun setSpeechConfig(rate: Float, pitch: Float) {
        onMain {
            currentSpeechRate = rate.coerceIn(MIN_SPEECH_RATE, MAX_SPEECH_RATE)
            currentPitch = pitch.coerceIn(MIN_PITCH, MAX_PITCH)
        }
    }

    private fun speakWithQueueMode(text: String, queueMode: Int) = onMain {
        if (isShutdown) return@onMain
        if (initializationFailed) {
            Log.w(LOG_TAG, "request_rejected reason=initialization_failed")
            return@onMain
        }
        if (!waitingForPlaceReadings && !LamiPostalPronunciation.isPrepared && LamiPostalPronunciation.mayContainPlace(text)) {
            waitingForPlaceReadings = true
            playbackQueue.setReady(false)
            LamiPostalPronunciation.prepareInBackground(appContext.cacheDir) {
                mainHandler.post {
                    waitingForPlaceReadings = false
                    playbackQueue.setReady(isReady && !isShutdown && !initializationFailed)
                }
            }
        }
        val requestTrace =
            "request code_points=${text.codePointCount(0, text.length)} ready=$isReady queue_mode=$queueMode"
        Log.i(LOG_TAG, requestTrace)
        trace(requestTrace)
        val replace = queueMode == TextToSpeech.QUEUE_FLUSH
        if (replace) {
            closeMouth()
            submittedUtterances.clear()
            awaitingFirstAudio.clear()
            if (waitingForPlaceReadings) runCatching { tts?.stop() }
        }
        playbackQueue.enqueue(text, replace = replace)
    }

    private fun finishUtterance(utteranceId: String?, event: String, completed: Boolean = false) {
        if (utteranceId == null || !playbackQueue.onStart(utteranceId)) return
        val submitted = submittedUtterances.remove(utteranceId)
        awaitingFirstAudio.remove(utteranceId)
        // Refill before logging/callback delivery so synthesis can overlap playback.
        playbackQueue.onFinished(utteranceId)
        if (mouthUtteranceId == utteranceId) {
            if (completed && submitted?.endsSentence == true && playbackQueue.isBusy) {
                mouthUtteranceId = null
                readyUntilMs = SystemClock.uptimeMillis() + ANDROID_SENTENCE_POSE_MS
                mouthTrack?.present(LiveVoiceMouth.CLOSED, isSentencePause = true)
            } else {
                closeMouth()
            }
        }
        Log.i(LOG_TAG, "$event utterance_id=$utteranceId")
        trace("$event utterance_id=$utteranceId")
    }

    private fun prepareSpeech(text: String, flush: Boolean): List<String> {
        val speech = runCatching {
            TtsSummaryBuilder.build(text, SpeechTextBuilder.build(text, replacePlaceNames = true))
        }.onFailure { Log.e(LOG_TAG, "speech_preparation_failed", it) }.getOrDefault("")
        if (speech.isEmpty()) {
            if (flush) runCatching { tts?.stop() }
            return emptyList()
        }
        return if (playback != null) splitAndroidTtsSentences(speech) else listOf(speech)
    }

    private fun submitToEngine(text: String, flush: Boolean, utteranceId: String): Boolean =
        runCatching {
            val engine = checkNotNull(tts) { "TTS engine unavailable" }
            engine.setSpeechRate(currentSpeechRate)
            engine.setPitch(currentPitch)
            val endsSentence = ChatReplyPacing.endsSentence(text.trimEnd { it.isWhitespace() || it in "\"'”’" })
            submittedUtterances[utteranceId] = SubmittedUtterance(SystemClock.elapsedRealtime(), endsSentence)
            awaitingFirstAudio.add(utteranceId)
            val queueMode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val result = engine.speak(text, queueMode, null, utteranceId)
            check(result == TextToSpeech.SUCCESS) { "TTS speak rejected with status=$result" }
            Log.i(LOG_TAG, "speak_accepted utterance_id=$utteranceId queue_mode=$queueMode")
            trace("speak_accepted utterance_id=$utteranceId queue_mode=$queueMode")
            true
        }.onFailure { exception ->
            submittedUtterances.remove(utteranceId)
            awaitingFirstAudio.remove(utteranceId)
            // A rejected replacement may not have flushed the engine's old audio.
            if (flush) runCatching { tts?.stop() }
            Log.e(LOG_TAG, "speak_failed", exception)
        }.getOrDefault(false)

    override fun stop() = onMain { stopInternal() }

    private fun openMouth(utteranceId: String) {
        val track = mouthTrack ?: playback?.begin(LiveVoiceOutput.ANDROID_REPLY) ?: return
        mouthTrack = track
        mouthUtteranceId = utteranceId
        if (SystemClock.uptimeMillis() >= readyUntilMs) {
            track.present(LiveVoiceMouth.SMALL)
        } else {
            // Consecutive Android callbacks can arrive before Compose draws a frame.
            mainHandler.postAtTime({
                if (mouthUtteranceId == utteranceId) track.present(LiveVoiceMouth.SMALL)
            }, readyUntilMs)
        }
    }

    private fun closeMouth() {
        mouthTrack?.close()
        mouthTrack = null
        mouthUtteranceId = null
        readyUntilMs = 0L
    }

    private fun stopInternal() {
        closeMouth()
        playbackQueue.stop()
        submittedUtterances.clear()
        awaitingFirstAudio.clear()
        runCatching { tts?.stop() }
        markPlaybackEnded()
    }

    override fun isInCooldown(): Boolean = isInCooldownAt(SystemClock.elapsedRealtime())

    private fun isInCooldownAt(nowMs: Long): Boolean {
        return nowMs - lastPlaybackEndedAtMs < AUTO_SPEAK_COOLDOWN_MS
    }

    fun clearCooldown() {
        lastPlaybackEndedAtMs = 0L
    }

    override fun shutdown() = onMain {
        isShutdown = true
        stopInternal()
        playbackQueue.setReady(false)
        runCatching { tts?.shutdown() }
        tts = null
        isReady = false
    }

    private fun notifyPlaybackState(isPlaying: Boolean) {
        _isSpeaking.value = isPlaying
        val revision = ++playbackStateRevision
        mainHandler.post {
            if (revision == playbackStateRevision) onPlaybackStateChanged?.invoke(isPlaying)
        }
    }

    private fun markPlaybackEnded(nowMs: Long = SystemClock.elapsedRealtime()) {
        lastPlaybackEndedAtMs = nowMs
    }

    private fun trace(message: String) {
        DebugTraceFile.append(appContext, "${System.currentTimeMillis()} [LAMI_TTS] $message")
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action()
        else mainHandler.post { action() }
    }
}
