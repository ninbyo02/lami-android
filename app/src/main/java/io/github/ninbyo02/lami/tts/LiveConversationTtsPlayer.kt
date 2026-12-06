package io.github.ninbyo02.lami.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.annotation.MainThread
import io.github.ninbyo02.lami.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.util.Locale

internal fun supportsLiveEarlyPlayback(modelId: String?): Boolean =
    modelId == QWEN_LAMI_GPU_VOICE_MODEL_ID || modelId == QWEN_LAMI_REALTIME_VOICE_MODEL_ID ||
        modelId == LamiSupertonicNpuBundle.MODEL_ID

@MainThread
internal interface LiveConversationSpeech {
    val isSpeaking: StateFlow<Boolean>
    val offlineVoiceAvailable: StateFlow<Boolean?>
    fun prewarm() = Unit
    fun releaseResidentModel() = Unit
    fun speak(text: String)
    fun stop()
    fun shutdown()
}

@MainThread
internal class LiveConversationModelTts(
    context: Context,
    private val modelId: String,
    allowDefaultOutput: Boolean,
    preferredOutput: () -> AudioDeviceInfo?,
    private val earlyPlaybackEnabled: Boolean = false,
    playPcm: (suspend (ReceiveChannel<FloatArray>, CompletableDeferred<Long>, AudioDeviceInfo?) -> Unit)? = null,
) : LiveConversationSpeech {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val androidTts = LiveConversationTtsPlayer(app, allowDefaultOutput, preferredOutput)
    private val localReady = MutableStateFlow<Boolean?>(null)
    private val engine = LamiChatModelVoiceEngine(
        context = app,
        modelId = modelId,
        fallback = { androidTts },
        resolveModel = {
            withContext(Dispatchers.IO) {
                val prepareNpu = if (modelId == LamiSupertonicNpuBundle.MODEL_ID) liveSupertonicNpuPreparation()
                    else LamiSupertonicNpuPreparation.NONE
                when {
                    (earlyPlaybackEnabled && modelId == QWEN_LAMI_GPU_VOICE_MODEL_ID) ||
                        modelId == QWEN_LAMI_REALTIME_VOICE_MODEL_ID ->
                        qwenAuditionModels(app, liveLaneDelivery = true).firstOrNull { it.id == modelId }
                    prepareNpu != LamiSupertonicNpuPreparation.NONE -> {
                        val models = supertonicAuditionModels(app, npuPreparation = prepareNpu)
                        models.firstOrNull { it.id == modelId && it.unavailableReason == null }
                            ?: models.firstOrNull { it.id == LamiSupertonicNpuBundle.CPU_MODEL_ID }
                    }
                    else -> resolveVoiceAuditionModel(app, modelId)
                }
            }
        },
        keepResident = true,
        playPcm = { chunks, started ->
            val output = withContext(Dispatchers.Main.immediate) { preferredOutput() }
            check(allowDefaultOutput || output != null) { "選択した音声出力を使用できませんでした" }
            if (playPcm == null) {
                playVoicePcm(chunks, started, output, prepareTrackBeforePcm = earlyPlaybackEnabled || usesQwenRealtimePhrases)
            } else {
                playPcm(chunks, started, output)
            }
        },
        onLocalVoiceAvailable = { localReady.value = it },
    )
    override val isSpeaking = engine.isSpeaking
    override val offlineVoiceAvailable = combine(localReady, androidTts.offlineVoiceAvailable) { local, android ->
        when (local) {
            true -> true
            false -> android
            null -> android?.takeIf { it }
        }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    override fun prewarm() = engine.prewarm()
    override fun releaseResidentModel() = engine.releaseResidentModel()
    val preparesGenieXVision: Boolean get() = earlyPlaybackEnabled && modelId == LamiSupertonicNpuBundle.MODEL_ID
    override fun speak(text: String) = engine.speakQueued(text)
    fun speak(text: String, trace: LiveConversationTtsTrace?) {
        if (trace == null) speak(text) else engine.speakLive(text, trace)
    }
    fun newGenieXNpuActivity(): LiveConversationGenieXNpu? =
        if (modelId == LamiSupertonicNpuBundle.MODEL_ID && (earlyPlaybackEnabled || liveSupertonicCpuOpeningEnabled())) {
            LiveConversationGenieXNpu(useCpuForSecondShortPhrase = earlyPlaybackEnabled)
        } else null

    val usesQwenRealtimePhrases: Boolean get() = modelId == QWEN_LAMI_REALTIME_VOICE_MODEL_ID

    fun maxEarlySpeechSentences(genieXNpu: LiveConversationGenieXNpu?): Int = when {
        usesQwenRealtimePhrases -> QWEN_STREAMING_EARLY_SENTENCE_LIMIT
        modelId == QWEN_LAMI_GPU_VOICE_MODEL_ID && qwenEarlyPcmEnabled() -> QWEN_STREAMING_EARLY_SENTENCE_LIMIT
        genieXNpu != null && (earlyPlaybackEnabled ||
            (BuildConfig.DEBUG && Log.isLoggable("LamiSupertonicSecond", Log.DEBUG))) -> 2
        else -> 1
    }

    fun allowsOpeningClause(genieXNpu: LiveConversationGenieXNpu?): Boolean =
        earlyPlaybackEnabled && modelId == LamiSupertonicNpuBundle.MODEL_ID && genieXNpu != null

    fun speakStream(
        phrases: ReceiveChannel<String>,
        trace: LiveConversationTtsTrace? = null,
        genieXNpu: LiveConversationGenieXNpu? = null,
    ) = engine.speakStream(phrases, trace, genieXNpu)
    override fun stop() = engine.stop()
    override fun shutdown() {
        engine.shutdown()
        androidTts.shutdown()
        scope.cancel()
    }
}

/** Plays an offline TTS reply under LAMI's UID so the player can select its audio output. */
@MainThread
internal class LiveConversationTtsPlayer(
    context: Context,
    private val allowDefaultOutput: Boolean = true,
    private val preferredOutput: () -> AudioDeviceInfo?,
) : LiveConversationSpeech, LamiVoiceEngine {
    // Android initializes the offline engine in the constructor.
    override fun prewarm() = Unit

    private data class Utterance(val id: String, val file: File)

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mutableSpeaking = MutableStateFlow(false)
    override val isSpeaking: StateFlow<Boolean> = mutableSpeaking.asStateFlow()
    private val mutableOfflineVoiceAvailable = MutableStateFlow<Boolean?>(null)
    override val offlineVoiceAvailable: StateFlow<Boolean?> = mutableOfflineVoiceAvailable.asStateFlow()

    private var engine: TextToSpeech? = TextToSpeech(appContext) { status ->
        // Even an immediate initialization callback must run after the engine is assigned.
        mainHandler.post { onInitialized(status) }
    }
    private var pendingText: String? = null
    private var utterance: Utterance? = null
    private var player: MediaPlayer? = null
    private var utteranceSequence = 0L
    private var onPlaybackStateChanged: (Boolean) -> Unit = {}

    private fun onInitialized(status: Int) {
        val tts = engine ?: return
        val ready = status == TextToSpeech.SUCCESS && runCatching {
            val voice = tts.voices.orEmpty()
                .filter {
                    it.locale.language == Locale.JAPANESE.language && !it.isNetworkConnectionRequired &&
                        TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty()
                }
                .maxWithOrNull(compareBy({ it.quality }, { -it.latency }))
            voice != null && tts.setVoice(voice) == TextToSpeech.SUCCESS &&
                tts.setSpeechRate(AndroidTtsController.DEFAULT_SPEECH_RATE) == TextToSpeech.SUCCESS &&
                tts.setPitch(AndroidTtsController.DEFAULT_PITCH) == TextToSpeech.SUCCESS &&
                tts.setOnUtteranceProgressListener(synthesisListener) == TextToSpeech.SUCCESS
        }.getOrDefault(false)
        mutableOfflineVoiceAvailable.value = ready
        if (ready) {
            synthesizePendingText()
        } else {
            Log.w(TAG, "Offline TTS initialization failed, status=$status")
            stop()
        }
    }

    private val synthesisListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) {
            mainHandler.post {
                val current = utterance?.takeIf { it.id == utteranceId } ?: return@post
                if (player == null) play(current)
            }
        }

        @Deprecated("Deprecated by Android; kept for compatibility with older TTS callbacks.")
        override fun onError(utteranceId: String?) = onError(utteranceId, TextToSpeech.ERROR)

        override fun onError(utteranceId: String?, errorCode: Int) {
            mainHandler.post { onSynthesisEndedEarly(utteranceId, "error=$errorCode") }
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            mainHandler.post { onSynthesisEndedEarly(utteranceId, "stopped") }
        }
    }

    override fun speak(text: String) {
        if (engine == null || mutableOfflineVoiceAvailable.value == false) return
        val speech = TtsSummaryBuilder.build(text, SpeechTextBuilder.build(text)).trim()
        if (speech.isEmpty()) return
        cancelSpeech()
        pendingText = speech
        publishSpeaking(true)
        if (mutableOfflineVoiceAvailable.value == true) synthesizePendingText()
    }

    override fun speakQueued(text: String) = speak(text)

    override fun setOnPlaybackStateChanged(listener: (Boolean) -> Unit) {
        onPlaybackStateChanged = listener
    }

    private fun synthesizePendingText() {
        val text = pendingText ?: return
        pendingText = null
        runCatching {
            val file = File.createTempFile("live-tts-", ".wav", appContext.cacheDir)
            val current = Utterance("live-tts-${++utteranceSequence}", file)
            utterance = current
            check(engine?.synthesizeToFile(text, Bundle(), file, current.id) == TextToSpeech.SUCCESS)
        }.onFailure { failure ->
            Log.w(TAG, "TTS synthesis could not start, error=${failure.javaClass.simpleName}")
            finishSpeech()
        }
    }

    private fun onSynthesisEndedEarly(utteranceId: String?, reason: String) {
        if (utterance?.id != utteranceId || utteranceId == null || player != null) return
        Log.w(TAG, "TTS synthesis ended, $reason")
        finishSpeech()
    }

    private fun play(current: Utterance) {
        runCatching {
            val output = preferredOutput()
            if (output == null && !allowDefaultOutput) {
                Log.w(TAG, "Selected TTS output is unavailable")
                finishSpeech()
                return
            }
            val usage = if (output == null || output.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                AudioAttributes.USAGE_MEDIA
            } else {
                AudioAttributes.USAGE_VOICE_COMMUNICATION
            }
            val media = MediaPlayer()
            player = media
            media.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            FileInputStream(current.file).use { media.setDataSource(it.fd) }
            if (output != null && !media.setPreferredDevice(output)) {
                Log.w(TAG, "Preferred TTS output rejected, type=${output.type}")
                finishSpeech()
                return
            }
            media.addOnRoutingChangedListener({ routing ->
                if (player === media) {
                    val actual = routing.routedDevice
                    Log.i(TAG, "TTS output route, preferred=${output?.type} actual=${actual?.type}")
                }
            }, mainHandler)
            media.setOnPreparedListener { prepared ->
                if (player === prepared) {
                    runCatching { prepared.start() }.onFailure { failure ->
                        Log.w(TAG, "TTS playback could not start, error=${failure.javaClass.simpleName}")
                        finishSpeech()
                    }
                }
            }
            media.setOnCompletionListener { completed ->
                if (player === completed) finishSpeech()
            }
            media.setOnErrorListener { failed, what, extra ->
                if (player === failed) {
                    Log.w(TAG, "TTS playback failed, what=$what extra=$extra")
                    finishSpeech()
                }
                true
            }
            media.prepareAsync()
        }.onFailure { failure ->
            Log.w(TAG, "TTS playback could not prepare, error=${failure.javaClass.simpleName}")
            finishSpeech()
        }
    }

    override fun stop() {
        cancelSpeech()
        publishSpeaking(false)
    }

    override fun shutdown() {
        stop()
        val tts = engine
        engine = null
        runCatching { tts?.shutdown() }
    }

    private fun cancelSpeech() {
        pendingText = null
        if (utterance != null && player == null) runCatching { engine?.stop() }
        releaseUtterance()
    }

    private fun finishSpeech() {
        releaseUtterance()
        publishSpeaking(false)
    }

    private fun publishSpeaking(speaking: Boolean) {
        if (mutableSpeaking.value == speaking) return
        mutableSpeaking.value = speaking
        onPlaybackStateChanged(speaking)
    }

    private fun releaseUtterance() {
        val media = player
        val file = utterance?.file
        player = null
        utterance = null
        runCatching { media?.release() }
        runCatching { file?.delete() }
    }

    private companion object {
        const val TAG = "LiveConversationTts"
    }
}
