package io.github.ninbyo02.lami.tts

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import io.github.ninbyo02.lami.util.DebugTraceFile
import io.github.ninbyo02.lami.assistant.WakeWordStandby
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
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

    private data class SubmittedUtterance(
        val submittedAtMs: Long,
        val endsSentence: Boolean,
        val mouthAnalysis: AndroidTtsMouthAnalysis?,
    )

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
    private var routedSpeech: RoutedAndroidSpeech? = null
    private val initialized = CompletableDeferred<Boolean>()
    @Volatile private var cueSynthesis: AndroidPcmSynthesis? = null
    private var isReady = false
    private var initializationFailed = false
    private var isShutdown = false
    private var waitingForPlaceReadings = false
    private var currentSpeechRate: Float = DEFAULT_TTS_SPEECH_RATE
    private var currentPitch: Float = DEFAULT_TTS_PITCH
    @Volatile
    private var lastPlaybackEndedAtMs: Long = 0L
    private var playbackStateRevision = 0L
    private var wakePlayback: Closeable? = null
    private var readAlong: ChatReadAlongSpeech? = null
    private val submittedUtterances = ConcurrentHashMap<String, SubmittedUtterance>()
    private val awaitingFirstAudio = ConcurrentHashMap.newKeySet<String>()
    private var mouthTrack: LiveVoicePlayback.Track? = null
    private var mouthUtteranceId: String? = null
    private var mouthPoll: Runnable? = null
    private var readyUntilMs = 0L
    private val _isSpeaking = MutableStateFlow(false)
    override val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()
    private val playbackQueue = TtsPlaybackQueue(
        submit = ::submitToEngine,
        onBusyChanged = { busy ->
            if (!busy) {
                finishReadAlong()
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
            initialized.complete(false)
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
                initialized.complete(false)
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
                    playbackQueue.onPresented(utteranceId)
                    openMouth(utteranceId, startedAt)
                    val latency = startedAt - (submittedUtterances[utteranceId]?.submittedAtMs ?: return@post)
                    val message = "playback_started utterance_id=$utteranceId submit_to_start_ms=$latency"
                    Log.i(LOG_TAG, message)
                    trace(message)
                }
            }

            override fun onBeginSynthesis(utteranceId: String?, sampleRateInHz: Int, audioFormat: Int, channelCount: Int) {
                cueSynthesis?.onBeginSynthesis(utteranceId, sampleRateInHz, audioFormat, channelCount)
                if (utteranceId != null) submittedUtterances[utteranceId]?.mouthAnalysis?.begin(sampleRateInHz, audioFormat, channelCount)
            }

            override fun onAudioAvailable(utteranceId: String?, audio: ByteArray?) {
                if (audio == null || audio.isEmpty() || utteranceId == null) return
                cueSynthesis?.onAudioAvailable(utteranceId, audio)
                val readyAt = SystemClock.elapsedRealtime()
                if (awaitingFirstAudio.remove(utteranceId)) {
                    mainHandler.post {
                        val submittedAt = submittedUtterances[utteranceId]?.submittedAtMs ?: return@post
                        trace("first_audio_ready utterance_id=$utteranceId submit_to_audio_ms=${readyAt - submittedAt}")
                    }
                }
                // Analyze on the engine callback thread. The UI receives only the presented pose.
                submittedUtterances[utteranceId]?.mouthAnalysis?.audioAvailable(audio)
            }

            override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
                if (utteranceId != null) submittedUtterances[utteranceId]?.mouthAnalysis?.anchor(frame, SystemClock.elapsedRealtime())
            }

            override fun onDone(utteranceId: String?) {
                cueSynthesis?.onDone(utteranceId)
                if (utteranceId != null) submittedUtterances[utteranceId]?.mouthAnalysis?.end()
                mainHandler.post { finishUtterance(utteranceId, "playback_done", completed = true) }
            }

            @Deprecated("Deprecated by Android; kept for compatibility with older TTS callbacks.")
            override fun onError(utteranceId: String?) {
                cueSynthesis?.onError(utteranceId, TextToSpeech.ERROR)
                mainHandler.post { finishUtterance(utteranceId, "playback_error error_code=legacy") }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                cueSynthesis?.onError(utteranceId, errorCode)
                mainHandler.post { finishUtterance(utteranceId, "playback_error error_code=$errorCode") }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                cueSynthesis?.onStop(utteranceId, interrupted)
                mainHandler.post {
                    if (utteranceId == null || !playbackQueue.onStart(utteranceId)) return@post
                    if (interrupted) stopInternal()
                    else finishUtterance(utteranceId, "playback_stopped")
                }
            }
        })
        isReady = true
        playbackQueue.setReady(!waitingForPlaceReadings)
        initialized.complete(true)
    }

    /** Generate a wake cue with the same configured offline speaker, rate and pitch as chat. */
    internal suspend fun prepareWakeReply(text: String, maxDurationMs: Int): FloatArray? = withContext(Dispatchers.Main.immediate) {
        if (!initialized.await() || isShutdown || playbackQueue.isBusy || _isSpeaking.value || cueSynthesis != null) return@withContext null
        val engine = tts ?: return@withContext null
        val selected = engine.voice ?: return@withContext null
        if (selected.locale.language != Locale.JAPANESE.language || selected.isNetworkConnectionRequired ||
            TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED in selected.features.orEmpty()) return@withContext null
        val spoken = prepareSpeech(text, flush = false).joinToString("")
        if (spoken.isBlank()) return@withContext null
        val file = File.createTempFile("wake-reply-", ".wav", appContext.cacheDir)
        val request = AndroidPcmSynthesis(file.name)
        cueSynthesis = request
        var completed = false
        try {
            check(engine.setSpeechRate(currentSpeechRate) == TextToSpeech.SUCCESS &&
                engine.setPitch(currentPitch) == TextToSpeech.SUCCESS &&
                engine.synthesizeToFile(spoken, Bundle(), file, file.name) == TextToSpeech.SUCCESS)
            val pcm = request.result.await()
            completed = true
            withContext(Dispatchers.Default) { liveBackchannelPcm(pcm.toAuditionSamples(), maxDurationMs) }
        } finally {
            if (cueSynthesis === request) {
                cueSynthesis = null
                if (!completed) runCatching { engine.stop() }
            }
            request.result.cancel()
            file.delete()
        }
    }

    override fun setOnPlaybackStateChanged(listener: (Boolean) -> Unit) {
        onMain { onPlaybackStateChanged = listener }
    }

    override fun speak(text: String) {
        speakWithQueueMode(text, TextToSpeech.QUEUE_FLUSH)
    }

    internal fun speakOnOutput(text: String, authorization: SpeechOutputAuthorization, trace: LiveConversationTtsTrace? = null) = onMain {
        if (isShutdown) { authorization.revoke(); trace?.finish("closed"); return@onMain }
        stopInternal()
        val speech = routedSpeech ?: RoutedAndroidSpeech(appContext, playback, ::notifyPlaybackState, requireOfflineJapanese)
            .also { routedSpeech = it }
        speech.speak(text, authorization, trace, currentSpeechRate, currentPitch)
    }

    override fun speakQueued(text: String) {
        speakWithQueueMode(text, TextToSpeech.QUEUE_ADD)
    }

    internal fun speakReadAlong(request: ChatReadAlongSpeech) = onMain {
        if (request.state.value == ChatReadAlongPlayback.Ended) return@onMain
        val entries = request.sentences.mapIndexed { index, sentence ->
            TtsQueueEntry(sentence) { playing -> request.onSentencePlayback(index, playing) }
        }
        speakEntries(entries, replace = true, request = request)
    }

    internal suspend fun speakReadAlongSentence(text: String, onPlayback: (Boolean) -> Unit) =
        withContext(Dispatchers.Main.immediate) {
            try {
                speakEntries(listOf(TtsQueueEntry(text, onPlayback)), replace = true)
                isSpeaking.first { !it }
                Unit
            } finally {
                if (!currentCoroutineContext().isActive) stopInternal()
            }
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
        speakEntries(listOf(TtsQueueEntry(text)), replace = queueMode == TextToSpeech.QUEUE_FLUSH)
    }

    private fun speakEntries(entries: List<TtsQueueEntry>, replace: Boolean, request: ChatReadAlongSpeech? = null) {
        if (isShutdown || initializationFailed) {
            request?.finish()
            if (!isShutdown) Log.w(LOG_TAG, "request_rejected reason=initialization_failed")
            return
        }
        routedSpeech?.stop()
        if (!waitingForPlaceReadings && !LamiPostalPronunciation.isPrepared &&
            entries.any { LamiPostalPronunciation.mayContainPlace(it.text) }
        ) {
            waitingForPlaceReadings = true
            playbackQueue.setReady(false)
            LamiPostalPronunciation.prepareInBackground(appContext.cacheDir) {
                mainHandler.post {
                    waitingForPlaceReadings = false
                    playbackQueue.setReady(isReady && !isShutdown && !initializationFailed)
                }
            }
        }
        val queueMode = if (replace) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val requestTrace =
            "request code_points=${entries.sumOf { it.text.codePointCount(0, it.text.length) }} ready=$isReady queue_mode=$queueMode"
        Log.i(LOG_TAG, requestTrace)
        trace(requestTrace)
        if (replace) {
            finishReadAlong()
            readAlong = request
            closeMouth()
            submittedUtterances.clear()
            awaitingFirstAudio.clear()
            if (waitingForPlaceReadings) runCatching { tts?.stop() }
        }
        playbackQueue.enqueue(entries, replace = replace)
        if (!playbackQueue.isBusy) finishReadAlong()
    }

    private fun finishUtterance(utteranceId: String?, event: String, completed: Boolean = false) {
        if (utteranceId == null || !playbackQueue.onStart(utteranceId)) return
        val submitted = submittedUtterances.remove(utteranceId)
        awaitingFirstAudio.remove(utteranceId)
        // Refill before logging/callback delivery so synthesis can overlap playback.
        playbackQueue.onFinished(utteranceId)
        if (mouthUtteranceId == utteranceId) {
            stopMouthPoll()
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
        val sentences = if (playback != null) splitAndroidTtsSentences(speech) else listOf(speech)
        return sentences.flatMap { splitAndroidTtsText(it, TextToSpeech.getMaxSpeechInputLength()) }
    }

    private fun submitToEngine(text: String, flush: Boolean, utteranceId: String): Boolean =
        runCatching {
            val engine = checkNotNull(tts) { "TTS engine unavailable" }
            engine.setSpeechRate(currentSpeechRate)
            engine.setPitch(currentPitch)
            val endsSentence = ChatReplyPacing.endsSentence(text.trimEnd { it.isWhitespace() || it in "\"'”’" })
            submittedUtterances[utteranceId] = SubmittedUtterance(SystemClock.elapsedRealtime(), endsSentence,
                playback?.vowelModel()?.let(::AndroidTtsMouthAnalysis))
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

    private fun openMouth(utteranceId: String, startedAt: Long) {
        val track = mouthTrack ?: playback?.begin(LiveVoiceOutput.ANDROID_REPLY) ?: return
        stopMouthPoll()
        mouthTrack = track
        mouthUtteranceId = utteranceId
        val analysis = submittedUtterances[utteranceId]?.mouthAnalysis
        if (analysis != null) {
            analysis.start(startedAt)
            val poll = object : Runnable {
                override fun run() {
                    if (mouthUtteranceId != utteranceId) return
                    if (SystemClock.uptimeMillis() < readyUntilMs) {
                        mainHandler.postAtTime(this, readyUntilMs)
                        return
                    }
                    val pose = analysis.atPlaybackTime(SystemClock.elapsedRealtime())
                    track.present(pose?.mouth ?: LiveVoiceMouth.SMALL, vowel = pose?.vowel)
                    mainHandler.postDelayed(this, 20L)
                }
            }
            mouthPoll = poll
            mainHandler.post(poll)
            return
        }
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
        stopMouthPoll()
        mouthTrack?.close()
        mouthTrack = null
        mouthUtteranceId = null
        readyUntilMs = 0L
    }

    private fun stopMouthPoll() {
        mouthPoll?.let(mainHandler::removeCallbacks)
        mouthPoll = null
    }

    private fun stopInternal() {
        finishReadAlong()
        routedSpeech?.stop()
        cueSynthesis?.result?.cancel()
        closeMouth()
        playbackQueue.stop()
        submittedUtterances.clear()
        awaitingFirstAudio.clear()
        runCatching { tts?.stop() }
        markPlaybackEnded()
    }

    private fun finishReadAlong() {
        readAlong?.finish()
        readAlong = null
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
        initialized.complete(false)
        stopInternal()
        routedSpeech?.shutdown()
        routedSpeech = null
        playbackQueue.setReady(false)
        runCatching { tts?.shutdown() }
        tts = null
        isReady = false
        wakePlayback?.close()
        wakePlayback = null
    }

    private fun notifyPlaybackState(isPlaying: Boolean) {
        if (isPlaying) {
            if (wakePlayback == null) wakePlayback = WakeWordStandby.pauseForPlayback()
        } else {
            wakePlayback?.close()
            wakePlayback = null
        }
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
