package io.github.ninbyo02.lami.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.Channel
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
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.EmptyCoroutineContext

internal const val LIVE_ANNOUNCEMENT_CLIP_MS = 2_400

@MainThread
internal class LiveReadingResume(
    val answer: String,
    val voice: LiveConversationModelTts,
    play: () -> Unit,
) {
    private var pendingPlayback: (() -> Unit)? = play

    fun resume(): Boolean {
        val play = pendingPlayback ?: return false
        pendingPlayback = null
        play()
        return true
    }
}

internal fun supportsLiveEarlyPlayback(modelId: String?): Boolean =
    modelId == QWEN_LAMI_GPU_VOICE_MODEL_ID || modelId == QWEN_LAMI_REALTIME_VOICE_MODEL_ID ||
        modelId == LamiSupertonicNpuBundle.MODEL_ID || modelId == LamiSupertonicGpuBundle.MODEL_ID

@MainThread
internal interface LiveConversationSpeech {
    val isSpeaking: StateFlow<Boolean>
    val offlineVoiceAvailable: StateFlow<Boolean?>
    val playbackState: StateFlow<LiveVoicePlaybackState>? get() = null
    fun prewarm() = Unit
    fun releaseResidentModel() = Unit
    fun speak(text: String)
    fun speak(text: String, trace: LiveConversationTtsTrace?) = speak(text)
    fun speakOnOutput(text: String, authorization: SpeechOutputAuthorization, trace: LiveConversationTtsTrace? = null) {
        authorization.revoke()
        trace?.finish("speech_output_unavailable")
    }
    fun speakCompletedReply(answer: String, text: String, trace: LiveConversationTtsTrace?) = speak(text, trace)
    fun interruptReading() = stop()
    fun resumeReading(): String? = null
    fun discardReading() = Unit
    suspend fun prepareBackchannel(text: String): FloatArray? = null
    suspend fun prepareAnnouncement(text: String): FloatArray? = prepareBackchannel(text)
    suspend fun playBackchannel(samples: FloatArray) = Unit
    fun stop()
    fun shutdown()
}

@MainThread
internal class LiveConversationModelTts(
    context: Context,
    private val modelId: String,
    private val allowDefaultOutput: Boolean,
    private val preferredOutput: () -> AudioDeviceInfo?,
    private val earlyPlaybackEnabled: Boolean = false,
    playPcm: (suspend (ReceiveChannel<FloatArray>, CompletableDeferred<Long>, AudioDeviceInfo?) -> Unit)? = null,
    captureFactory: (Context, String) -> SpeechQualityCapture? = SpeechQualityRuntime::begin,
    startupPreload: LamiLight5GpuStartupPreload? = null,
) : LiveConversationSpeech {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val playback = createAvatarVoicePlayback(app)
    override val playbackState = playback.state
    private data class Reading(val answer: String, val parts: List<String>, val streamed: Boolean)
    private class ReadingAttempt(val progress: LivePcmSentencePauses, var reading: Reading? = null)
    private data class InterruptedReading(val reading: Reading, val completedSentences: Int)

    private var readingAttempt: ReadingAttempt? = null
    private var interruptedReading: InterruptedReading? = null
    private val androidTts = LiveConversationTtsPlayer(app, allowDefaultOutput, preferredOutput, playback)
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
                    modelId == LamiSupertonicGpuBundle.MODEL_ID -> resolveSupertonicChatModel(app, modelId)
                    else -> resolveVoiceAuditionModel(app, modelId)
                }
            }
        },
        keepResident = true,
        captureFactory = captureFactory,
        startupPreload = startupPreload.takeIf { modelId == LamiSupertonicGpuBundle.MODEL_ID },
        animateSentencePauses = true,
        playPcm = { chunks, started ->
            val output = withContext(Dispatchers.Main.immediate) { preferredOutput() }
            check(allowDefaultOutput || output != null) { "選択した音声出力を使用できませんでした" }
            currentCoroutineContext().ensureActive()
            playback.begin(LiveVoiceOutput.PCM_REPLY).use { mouth ->
                withContext(mouth ?: EmptyCoroutineContext) {
                    if (playPcm == null || currentCoroutineContext()[SpeechOutputAuthorization] != null) {
                        playVoicePcm(chunks, started, output, onTrackReady = {}, onTrackDrained = {},
                            prepareTrackBeforePcm = true, communicationUsage = true, beforePlay = { track ->
                                // The output can change while the first PCM is being synthesized.
                                val current = withContext(Dispatchers.Main.immediate) { preferredOutput() }
                                check(allowDefaultOutput || current != null) { "選択した音声出力を使用できませんでした" }
                                check(current == null || track.setPreferredDevice(current)) { "選択した音声出力を使用できませんでした" }
                            })
                    } else {
                        playPcm(chunks, started, output)
                    }
                }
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
    override fun releaseResidentModel() {
        discardReading()
        playback.clear()
        engine.releaseResidentModel()
    }
    val preparesGenieXVision: Boolean get() = earlyPlaybackEnabled &&
        modelId in setOf(LamiSupertonicNpuBundle.MODEL_ID, LamiSupertonicGpuBundle.MODEL_ID)
    override fun speak(text: String) {
        discardReading()
        engine.speakQueued(text)
    }
    override suspend fun prepareBackchannel(text: String): FloatArray? = engine.prepareBackchannel(text)
    override suspend fun prepareAnnouncement(text: String): FloatArray? = engine.prepareBackchannel(text, LIVE_ANNOUNCEMENT_CLIP_MS)
    override suspend fun playBackchannel(samples: FloatArray) =
        playLiveBackchannel(samples, allowDefaultOutput, preferredOutput, playback)
    override fun speak(text: String, trace: LiveConversationTtsTrace?) {
        if (trace == null) return speak(text)
        discardReading()
        engine.speakLive(text, trace)
    }

    override fun speakOnOutput(text: String, authorization: SpeechOutputAuthorization, trace: LiveConversationTtsTrace?) {
        discardReading()
        engine.speakOnOutput(text, authorization, trace)
    }

    override fun speakCompletedReply(answer: String, text: String, trace: LiveConversationTtsTrace?) {
        if (!modelId.usesShortChatPhrases()) return speak(text, trace)
        discardReading()
        playReading(Reading(answer, listOf(text), streamed = false), LivePcmSentencePauses(), trace)
    }

    private fun playReading(reading: Reading, progress: LivePcmSentencePauses, trace: LiveConversationTtsTrace?) {
        readingAttempt = ReadingAttempt(progress, reading)
        if (reading.streamed) {
            val input = Channel<String>(reading.parts.size)
            for (part in reading.parts) input.trySend(part).getOrThrow()
            input.close()
            engine.speakStream(input, trace, sentenceProgress = progress)
        } else {
            engine.speakLive(reading.parts.single(), trace, progress)
        }
    }

    override fun interruptReading() {
        readingAttempt?.let { attempt ->
            interruptedReading = attempt.reading?.let { reading ->
                attempt.progress.interruptionPoint()?.let { InterruptedReading(reading, it) }
            }
        }
        readingAttempt = null
        playback.clear()
        engine.stop()
    }

    override fun resumeReading(): String? {
        val saved = interruptedReading ?: return null
        interruptedReading = null
        playInterruptedReading(saved)
        return saved.reading.answer
    }

    private fun playInterruptedReading(saved: InterruptedReading) {
        playReading(saved.reading, LivePcmSentencePauses(saved.completedSentences), trace = null)
    }

    fun takeReadingContinuation(matches: (String) -> Boolean): LiveReadingResume? {
        val saved = interruptedReading?.takeIf { matches(it.reading.answer) } ?: return null
        interruptedReading = null
        return LiveReadingResume(saved.reading.answer, this) { playInterruptedReading(saved) }
    }

    fun speakClarificationThenResume(
        answer: String,
        speech: String,
        trace: LiveConversationTtsTrace?,
        continuation: LiveReadingResume,
        mayResume: suspend () -> Boolean,
        onResumed: (String) -> Unit,
    ): Boolean {
        if (continuation.voice !== this) return false
        discardReading()
        val progress = LivePcmSentencePauses()
        readingAttempt = ReadingAttempt(progress, Reading(answer, listOf(speech), streamed = false))
        engine.speakLive(speech, trace, progress) {
            if (!mayResume()) return@speakLive
            currentCoroutineContext().ensureActive()
            if (readingAttempt?.progress === progress && continuation.resume()) {
                onResumed(continuation.answer)
            }
        }
        return true
    }

    override fun discardReading() {
        readingAttempt = null
        interruptedReading = null
    }

    fun newGenieXNpuActivity(): LiveConversationGenieXNpu? =
        if (modelId == LamiSupertonicNpuBundle.MODEL_ID && (earlyPlaybackEnabled || liveSupertonicCpuOpeningEnabled())) {
            LiveConversationGenieXNpu(useCpuForSecondShortPhrase = earlyPlaybackEnabled)
        } else null

    val usesQwenRealtimePhrases: Boolean get() = modelId == QWEN_LAMI_REALTIME_VOICE_MODEL_ID

    val streamsConfirmedSentences: Boolean get() = earlyPlaybackEnabled && modelId == LamiSupertonicGpuBundle.MODEL_ID

    val allowsPreparedOpeningClause: Boolean get() = earlyPlaybackEnabled &&
        modelId in setOf(LamiSupertonicNpuBundle.MODEL_ID, LamiSupertonicGpuBundle.MODEL_ID)

    fun prepareLiveOpening(text: String): LiveOpeningPcmPreparation? = engine.prepareLiveOpening(text)

    fun commitLiveOpening(candidate: LiveOpeningPcmPreparation, trace: LiveConversationTtsTrace?): CommittedLiveOpeningPcm? =
        engine.commitLiveOpening(candidate, trace)

    fun maxEarlySpeechSentences(genieXNpu: LiveConversationGenieXNpu?): Int = when {
        usesQwenRealtimePhrases -> QWEN_STREAMING_EARLY_SENTENCE_LIMIT
        modelId == QWEN_LAMI_GPU_VOICE_MODEL_ID && qwenEarlyPcmEnabled() -> QWEN_STREAMING_EARLY_SENTENCE_LIMIT
        genieXNpu != null && (earlyPlaybackEnabled ||
            (BuildConfig.DEBUG && Log.isLoggable("LamiSupertonicSecond", Log.DEBUG))) -> 2
        else -> 1
    }

    fun allowsOpeningClause(genieXNpu: LiveConversationGenieXNpu?): Boolean =
        earlyPlaybackEnabled && (modelId == LamiSupertonicGpuBundle.MODEL_ID ||
            modelId == LamiSupertonicNpuBundle.MODEL_ID && genieXNpu != null)

    fun speakStream(
        phrases: ReceiveChannel<String>,
        trace: LiveConversationTtsTrace? = null,
        genieXNpu: LiveConversationGenieXNpu? = null,
        sentenceProgress: LivePcmSentencePauses? = null,
        preparedOpening: CommittedLiveOpeningPcm? = null,
    ) {
        discardReading()
        val progress = sentenceProgress?.takeIf { modelId.usesShortChatPhrases() }
        readingAttempt = progress?.let { ReadingAttempt(it) }
        engine.speakStream(phrases, trace, genieXNpu, sentenceProgress = progress, preparedOpening = preparedOpening)
    }

    fun commitStreamReading(progress: LivePcmSentencePauses, answer: String, parts: List<String>) {
        // Keep the exact fragments queued for this stream, including its early opening.
        readingAttempt?.takeIf { it.progress === progress && parts.isNotEmpty() }?.reading =
            Reading(answer, parts.toList(), streamed = true)
    }

    override fun stop() {
        discardReading()
        playback.clear()
        engine.stop()
    }
    override fun shutdown() {
        discardReading()
        playback.clear()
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
    private val playback: LiveVoicePlayback = createAvatarVoicePlayback(context),
) : LiveConversationSpeech, LamiVoiceEngine {
    // Android initializes the offline engine in the constructor.
    override fun prewarm() = Unit

    override suspend fun prepareBackchannel(text: String): FloatArray? = prepareCue(text, 1_200)
    override suspend fun prepareAnnouncement(text: String): FloatArray? = prepareCue(text, LIVE_ANNOUNCEMENT_CLIP_MS)

    private suspend fun prepareCue(text: String, maxDurationMs: Int): FloatArray? = withContext(Dispatchers.Main.immediate) {
        val model = androidAuditionModels(appContext).firstOrNull { it.unavailableReason == null }
            ?: return@withContext null
        val session = model.open()
        try {
            liveBackchannelPcm(session.synthesize(text), maxDurationMs)
        } finally {
            withContext(kotlinx.coroutines.NonCancellable) { session.close() }
        }
    }

    override suspend fun playBackchannel(samples: FloatArray) =
        playLiveBackchannel(samples, allowDefaultOutput, preferredOutput, playback)

    private class Utterance(
        val id: String,
        val file: File,
        val trace: LiveConversationTtsTrace?,
        val ownsTrace: Boolean,
        val mouthAnalysis: AndroidTtsMouthAnalysis?,
    ) {
        var synthesized = false
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mutableSpeaking = MutableStateFlow(false)
    override val isSpeaking: StateFlow<Boolean> = mutableSpeaking.asStateFlow()
    override val playbackState = playback.state
    private val mutableOfflineVoiceAvailable = MutableStateFlow<Boolean?>(null)
    override val offlineVoiceAvailable: StateFlow<Boolean?> = mutableOfflineVoiceAvailable.asStateFlow()

    private var engine: TextToSpeech? = TextToSpeech(appContext) { status ->
        // Even an immediate initialization callback must run after the engine is assigned.
        mainHandler.post { onInitialized(status) }
    }
    private var pendingText: String? = null
    private var routedSpeech: RoutedAndroidSpeech? = null
    private var waitingForPlaceReadings = false
    private var pendingTrace: LiveConversationTtsTrace? = null
    private var pendingOwnsTrace = true
    private val pendingSentences = ArrayDeque<String>()
    private var utterance: Utterance? = null
    private var nextUtterance: Utterance? = null
    private var nextSynthesisFailed = false
    private val mouthAnalyses = ConcurrentHashMap<String, AndroidTtsMouthAnalysis>()
    private var player: MediaPlayer? = null
    private var mediaRoute: MediaPlayerSpeechRoute? = null
    private var speechOutput: AudioDeviceInfo? = null
    private var progressPoll: Runnable? = null
    private var mouthTrack: LiveVoicePlayback.Track? = null
    private var readyUntilMs = 0L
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
            (utterance?.trace ?: pendingTrace)?.finish("voice_unavailable")
            stop()
        }
    }

    private val synthesisListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onBeginSynthesis(utteranceId: String?, sampleRateInHz: Int, audioFormat: Int, channelCount: Int) {
            if (utteranceId != null) mouthAnalyses[utteranceId]?.begin(sampleRateInHz, audioFormat, channelCount)
        }

        override fun onAudioAvailable(utteranceId: String?, audio: ByteArray?) {
            if (utteranceId != null && audio != null && audio.isNotEmpty()) {
                mouthAnalyses[utteranceId]?.audioAvailable(audio)
            }
        }

        override fun onDone(utteranceId: String?) {
            if (utteranceId != null) mouthAnalyses[utteranceId]?.end()
            mainHandler.post {
                val synthesized = utterance?.takeIf { it.id == utteranceId }
                    ?: nextUtterance?.takeIf { it.id == utteranceId }
                    ?: return@post
                if (synthesized.synthesized) return@post
                synthesized.synthesized = true
                if (synthesized === utterance && player == null) playAndPrefetch(synthesized)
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

    override fun speak(text: String) = speak(text, null)

    override fun speak(text: String, trace: LiveConversationTtsTrace?) = speakInternal(text, trace, ownsTrace = true)

    internal fun speakSharedTrace(text: String, trace: LiveConversationTtsTrace?) = speakInternal(text, trace, ownsTrace = false)

    override fun speakOnOutput(text: String, authorization: SpeechOutputAuthorization, trace: LiveConversationTtsTrace?) {
        if (engine == null) { authorization.revoke(); trace?.finish("closed"); return }
        cancelSpeech()
        val speech = routedSpeech ?: RoutedAndroidSpeech(appContext, playback, ::publishSpeaking).also { routedSpeech = it }
        speech.speak(text, authorization, trace)
    }

    private fun speakInternal(text: String, trace: LiveConversationTtsTrace?, ownsTrace: Boolean) {
        if (engine == null || mutableOfflineVoiceAvailable.value == false) { trace?.finish("voice_unavailable"); return }
        cancelSpeech()
        speechOutput = runCatching(preferredOutput).getOrElse {
            trace?.finish("voice_unavailable")
            publishSpeaking(false)
            return
        }
        if (speechOutput == null && !allowDefaultOutput) {
            trace?.finish("voice_unavailable")
            publishSpeaking(false)
            return
        }
        pendingText = text
        pendingTrace = trace
        pendingOwnsTrace = ownsTrace
        trace?.mark("tts_queued")
        trace?.mark("tts_prepare_start")
        publishSpeaking(true)
        if (mutableOfflineVoiceAvailable.value == true) synthesizePendingText()
    }

    override fun speakQueued(text: String) = speak(text)

    override fun setOnPlaybackStateChanged(listener: (Boolean) -> Unit) {
        onPlaybackStateChanged = listener
    }

    private fun synthesizePendingText() {
        val source = pendingText ?: return
        if (!LamiPostalPronunciation.isPrepared && LamiPostalPronunciation.mayContainPlace(source)) {
            if (!waitingForPlaceReadings) {
                waitingForPlaceReadings = true
                LamiPostalPronunciation.prepareInBackground(appContext.cacheDir) {
                    mainHandler.post {
                        waitingForPlaceReadings = false
                        if (mutableOfflineVoiceAvailable.value == true) synthesizePendingText()
                    }
                }
            }
            return
        }
        val text = TtsSummaryBuilder.build(source, SpeechTextBuilder.build(source, replacePlaceNames = true))
        pendingSentences.addAll(splitAndroidTtsSentences(text))
        if (pendingSentences.isEmpty()) { finishSpeech("no_speech"); return }
        val trace = pendingTrace
        val ownsTrace = pendingOwnsTrace
        pendingText = null
        pendingTrace = null
        trace?.mark("tts_prepare_end")
        trace?.mark("tts_synthesis_start")
        synthesizeNext(trace, ownsTrace, prefetch = false)
    }

    private fun synthesizeNext(trace: LiveConversationTtsTrace?, ownsTrace: Boolean, prefetch: Boolean) {
        val text = pendingSentences.removeFirstOrNull() ?: return
        runCatching {
            val file = File.createTempFile("live-tts-", ".wav", appContext.cacheDir)
            val current = Utterance("live-tts-${++utteranceSequence}", file, trace, ownsTrace,
                playback.vowelModel()?.let(::AndroidTtsMouthAnalysis))
            current.mouthAnalysis?.let { mouthAnalyses[current.id] = it }
            if (prefetch) nextUtterance = current else utterance = current
            check(engine?.synthesizeToFile(text, Bundle(), file, current.id) == TextToSpeech.SUCCESS)
        }.onFailure { failure ->
            Log.w(TAG, "TTS synthesis could not start, error=${failure.javaClass.simpleName}")
            if (prefetch) failPrefetch() else {
                trace?.finish("failed")
                finishSpeech("failed")
            }
        }
    }

    private fun onSynthesisEndedEarly(utteranceId: String?, reason: String) {
        if (utteranceId == null) return
        val duringPrefetch = nextUtterance?.let { it.id == utteranceId && !it.synthesized } == true
        val duringCurrent = utterance?.let { it.id == utteranceId && !it.synthesized } == true
        if (!duringPrefetch && !duringCurrent) return
        Log.w(TAG, "TTS synthesis ended, $reason")
        if (duringPrefetch) failPrefetch() else finishSpeech("failed")
    }

    private fun failPrefetch() {
        nextUtterance?.let { mouthAnalyses.remove(it.id) }
        nextUtterance?.file?.delete()
        nextUtterance = null
        nextSynthesisFailed = true
        pendingSentences.clear()
    }

    private fun playAndPrefetch(current: Utterance) {
        current.trace?.mark("tts_first_pcm")
        play(current)
        if (player != null) synthesizeNext(current.trace, current.ownsTrace, prefetch = true)
    }

    private fun finishSentence() {
        val next = nextUtterance
        if (next == null) {
            if (nextSynthesisFailed) finishSpeech("failed") else finishSpeech()
            return
        }
        readyUntilMs = SystemClock.uptimeMillis() + ANDROID_SENTENCE_POSE_MS
        mouthTrack?.present(LiveVoiceMouth.CLOSED, isSentencePause = true)
        releasePlayer()
        nextUtterance = null
        utterance = next
        if (next.synthesized) playAndPrefetch(next)
    }

    private fun play(current: Utterance) {
        runCatching {
            val currentOutput = preferredOutput()
            val output = speechOutput ?: currentOutput?.also { speechOutput = it }
            if (output != null && currentOutput?.let(output::matchesSpeechDevice) != true) {
                finishSpeech("speech_output_unavailable")
                return
            }
            val media = MediaPlayer()
            player = media
            media.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            FileInputStream(current.file).use { media.setDataSource(it.fd) }
            if (output != null && !media.setPreferredDevice(output)) {
                Log.w(TAG, "Preferred TTS output rejected, type=${output.type}")
                finishSpeech("voice_unavailable")
                return
            }
            media.setOnPreparedListener { prepared ->
                if (player === prepared) {
                    runCatching {
                        val onSpeechStarted = {
                            current.trace?.audioTrackStarted(SystemClock.elapsedRealtime())
                            observeOutput(prepared, current)
                        }
                        if (output == null) {
                            prepared.start()
                            onSpeechStarted()
                        } else {
                            val route = MediaPlayerSpeechRoute(
                                appContext, prepared, output, mainHandler,
                                ensureAllowed = {
                                    if (preferredOutput()?.let(output::matchesSpeechDevice) != true) {
                                        throw MediaPlayerSpeechRoute.Blocked("Selected speech output changed")
                                    }
                                },
                                onSpeechStarted = onSpeechStarted,
                                onBlocked = { reason ->
                                    Log.w(TAG, "TTS output blocked: $reason")
                                    finishSpeech("speech_output_unavailable")
                                },
                            )
                            mediaRoute = route
                            route.start()
                        }
                    }.onFailure { failure ->
                        Log.w(TAG, "TTS playback could not start, error=${failure.javaClass.simpleName}")
                        finishSpeech("failed")
                    }
                }
            }
            media.setOnCompletionListener { completed ->
                if (player !== completed) return@setOnCompletionListener
                if (mediaRoute?.speechStarted == false) finishSpeech("speech_output_unavailable") else finishSentence()
            }
            media.setOnErrorListener { failed, what, extra ->
                if (player === failed) {
                    Log.w(TAG, "TTS playback failed, what=$what extra=$extra")
                    finishSpeech("failed")
                }
                true
            }
            media.prepareAsync()
        }.onFailure { failure ->
            Log.w(TAG, "TTS playback could not prepare, error=${failure.javaClass.simpleName}")
            finishSpeech("failed")
        }
    }

    override fun stop() {
        cancelSpeech()
        publishSpeaking(false)
    }

    override fun shutdown() {
        stop()
        routedSpeech?.shutdown()
        routedSpeech = null
        val tts = engine
        engine = null
        runCatching { tts?.shutdown() }
    }

    private fun cancelSpeech() {
        routedSpeech?.stop()
        (utterance?.trace ?: pendingTrace)?.finish("cancelled")
        pendingText = null
        pendingTrace = null
        releaseUtterance()
    }

    private fun finishSpeech(status: String = "fallback_complete") {
        val current = utterance
        if (current?.ownsTrace == true || status != "fallback_complete") (current?.trace ?: pendingTrace)?.finish(status)
        pendingText = null
        pendingTrace = null
        releaseUtterance()
        publishSpeaking(false)
    }

    private fun publishSpeaking(speaking: Boolean) {
        if (mutableSpeaking.value == speaking) return
        mutableSpeaking.value = speaking
        onPlaybackStateChanged(speaking)
    }

    private fun releaseUtterance() {
        if (utterance?.synthesized == false || nextUtterance?.synthesized == false) runCatching { engine?.stop() }
        releasePlayer()
        mouthAnalyses.clear()
        nextUtterance?.file?.delete()
        nextUtterance = null
        nextSynthesisFailed = false
        speechOutput = null
        pendingSentences.clear()
        mouthTrack?.close()
        mouthTrack = null
        readyUntilMs = 0L
    }

    private fun releasePlayer() {
        progressPoll?.let(mainHandler::removeCallbacks)
        progressPoll = null
        val media = player
        val file = utterance?.file
        utterance?.let { mouthAnalyses.remove(it.id) }
        player = null
        utterance = null
        mediaRoute?.close()
        mediaRoute = null
        runCatching { media?.release() }
        runCatching { file?.delete() }
    }

    private fun observeOutput(media: MediaPlayer, current: Utterance) {
        val trace = current.trace?.takeIf { it.observesPlayback }
        val mouth = mouthTrack ?: playback.begin(LiveVoiceOutput.ANDROID_REPLY)
        mouthTrack = mouth
        val deadline = SystemClock.elapsedRealtime() + 5_000
        var announced = false
        val poll = object : Runnable {
            override fun run() {
                if (player !== media || utterance !== current) return
                val now = SystemClock.elapsedRealtime()
                val position = runCatching { media.currentPosition.takeIf { media.isPlaying && it > 0 } }.getOrNull()
                if (position != null) {
                    if (!announced) {
                        trace?.audioPresented(now)
                        announced = true
                    }
                    if (SystemClock.uptimeMillis() < readyUntilMs) {
                        mainHandler.postAtTime(this, readyUntilMs)
                        return
                    }
                    val analysis = current.mouthAnalysis
                    val pose = analysis?.atPositionMs(position.toLong(), now)
                    mouth?.present(pose?.mouth ?: LiveVoiceMouth.SMALL, vowel = pose?.vowel)
                    if (analysis != null) mainHandler.postDelayed(this, 20L)
                } else if (announced && current.mouthAnalysis != null) {
                    mouth?.present(LiveVoiceMouth.CLOSED)
                    mainHandler.postDelayed(this, 20L)
                } else if (now < deadline) mainHandler.postDelayed(this, 10L)
            }
        }
        progressPoll = poll
        mainHandler.post(poll)
    }

    private companion object {
        const val TAG = "LiveConversationTts"
    }
}

/** Cached cues use their own cancellable track, never the answer queue or its busy state. */
private suspend fun playLiveBackchannel(
    samples: FloatArray,
    allowDefaultOutput: Boolean,
    preferredOutput: () -> AudioDeviceInfo?,
    playback: LiveVoicePlayback,
) {
    val output = withContext(Dispatchers.Main.immediate) { preferredOutput() }
    check(allowDefaultOutput || output != null) { "選択した音声出力を使用できませんでした" }
    val chunks = Channel<FloatArray>(1)
    chunks.trySend(samples).getOrThrow()
    chunks.close()
    try {
        withContext(Dispatchers.IO) {
            playback.begin(LiveVoiceOutput.CUE).use { mouth ->
                withContext(mouth ?: EmptyCoroutineContext) {
                    playVoicePcm(chunks, CompletableDeferred(), output, onTrackReady = {}, onTrackDrained = {}, communicationUsage = true)
                }
            }
        }
    } finally {
        chunks.cancel()
    }
}
