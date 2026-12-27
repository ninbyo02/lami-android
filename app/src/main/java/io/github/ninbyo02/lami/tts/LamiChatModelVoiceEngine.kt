package io.github.ninbyo02.lami.tts

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.github.ninbyo02.lami.util.DebugTraceFile
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Plays a configured local voice through the same PCM path as the audition screen. */
internal class LamiChatModelVoiceEngine(
    context: Context,
    private val modelId: String,
    private val fallback: () -> LamiVoiceEngine,
    private val resolveModel: suspend () -> VoiceAuditionModel?,
    private val keepResident: Boolean = false,
    private val playPcm: suspend (ReceiveChannel<FloatArray>, CompletableDeferred<Long>) -> Unit = ::playVoicePcm,
    private val onLocalVoiceAvailable: (Boolean) -> Unit = {},
    private val idleRetentionMillis: Long = 0L,
    private val readAheadCompleteReply: Boolean = idleRetentionMillis > 0L,
    private val captureFactory: (Context, String) -> SpeechQualityCapture? = SpeechQualityRuntime::begin,
    private val startupPreload: LamiLight5GpuStartupPreload? = null,
    private val animateSentencePauses: Boolean = false,
    private val preparationDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : LamiReplyStreamVoiceEngine, LamiPreparedVoiceEngine {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(context.mainLooper)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val cleanupComplete = CompletableDeferred<Unit>()
    private val playbackLock = Mutex()
    private val playbackJobs = mutableSetOf<Job>()
    private val speaking = MutableStateFlow(false)
    override val isSpeaking = speaking.asStateFlow()
    private var listener: ((Boolean) -> Unit)? = null
    private var playbackStateRevision = 0L
    private var closed = false

    // These are confined to Main. The lock also serializes native and audio cleanup across requests.
    private var residentModel: VoiceAuditionModel? = null
    private var session: LamiResidentPcmSession? = null
    private var fallbackEngine: LamiVoiceEngine? = null
    private var routedAuthorization: SpeechOutputAuthorization? = null
    private var prewarmJob: Job? = null
    private var shortClipPreparation: Job? = null
    private var openingPreparation: LiveOpeningPcmPreparation? = null
    private var openingPreparationJob: Job? = null
    private val retainsIdleSession = !keepResident && idleRetentionMillis > 0L
    private var idleReleaseJob: Job? = null
    private var releaseOnIdle = false
    private val queue = TtsPlaybackQueue(
        submit = { text, _, id -> startPlayback(text, id) },
        onBusyChanged = { publishBusy() },
        maxInFlight = 1,
    ).apply { setReady(true) }

    override fun setOnPlaybackStateChanged(listener: (Boolean) -> Unit) = onMain {
        this.listener = listener
    }

    override fun speak(text: String) = enqueue(text, replace = true)

    fun speakOnOutput(text: String, authorization: SpeechOutputAuthorization, trace: LiveConversationTtsTrace? = null) = onMain {
        if (closed || !authorization.isCurrent()) {
            authorization.fail()
            trace?.finish("speech_output_unavailable")
            return@onMain
        }
        interruptPlayback()
        routedAuthorization = authorization
        startPlayback(trace = trace, authorization = authorization, onCompletion = {
            authorization.revoke()
            onMain { if (routedAuthorization === authorization) routedAuthorization = null }
        }) {
            val speech = speechText(text)
            if (speech.isNotBlank()) playRequest(text, speech)
        }
    }

    override fun speakQueued(text: String) = enqueue(text, replace = false)

    override fun speakReplyStream(phrases: ReceiveChannel<String>) = speakStream(phrases)

    /** One local PCM stream for the confirmed parts of a reply. Takes ownership of the input. */
    fun speakStream(
        phrases: ReceiveChannel<String>,
        trace: LiveConversationTtsTrace? = null,
        genieXNpu: LiveConversationGenieXNpu? = null,
        replyMessageId: Int? = null,
        sentenceProgress: LivePcmSentencePauses? = null,
        preparedOpening: CommittedLiveOpeningPcm? = null,
        onPresentationReady: () -> Unit = {},
    ) = onMain {
        val reported = AtomicBoolean()
        fun report(audible: Boolean) {
            if (replyMessageId == null || !reported.compareAndSet(false, true)) return
            val elapsed = SystemClock.elapsedRealtime()
            scope.launch(Dispatchers.IO) {
                DebugTraceFile.append(appContext, "${System.currentTimeMillis()} [LAMI_TTS] " +
                    "reply_audio message_id=$replyMessageId audible=$audible elapsed_ms=$elapsed")
            }
            onPresentationReady()
        }
        if (closed) {
            preparedOpening?.close()
            phrases.cancel()
            trace?.finish("closed")
            report(false)
            return@onMain
        }
        val committed = preparedOpening?.takeIf { it.belongsTo(this) }
        if (committed == null) preparedOpening?.close()
        startPlayback(trace = trace ?: LiveConversationTtsTrace(), genieXNpu = genieXNpu, sentenceProgress = sentenceProgress,
            preparedOpening = committed, onCompletion = {
            committed?.close()
            phrases.cancel()
            report(false)
        }) {
            for (text in phrases) {
                val speech = speechText(text)
                if (speech.isNotBlank()) {
                    playRequest(
                        text, speech, phrases,
                        bufferCompleteReply = modelId == QWEN_LAMI_VOICE_MODEL_ID ||
                            (replyMessageId != null && modelId == QWEN_LAMI_REALTIME_VOICE_MODEL_ID),
                        trackStreamingPresentation = replyMessageId != null &&
                            modelId.usesShortChatPhrases(),
                        onAudioStarted = { report(true) },
                    )
                    break
                }
            }
        }
    }

    fun speakForReply(messageId: Int, text: String, onPresentationReady: () -> Unit) = onMain {
        interruptPlayback()
        val phrases = Channel<String>(capacity = 1)
        phrases.trySend(text).getOrThrow()
        phrases.close()
        speakStream(phrases, replyMessageId = messageId, onPresentationReady = onPresentationReady)
    }

    fun speakReadAlong(request: ChatReadAlongSpeech) = onMain {
        if (closed || request.state.value == ChatReadAlongPlayback.Ended) {
            request.finish()
            return@onMain
        }
        interruptPlayback()
        startPlayback(onCompletion = request::finish) {
            for ((index, text) in request.sentences.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (request.state.value == ChatReadAlongPlayback.Ended) break
                val speech = speechText(text)
                if (speech.isBlank()) continue
                playRequest(
                    text, speech,
                    trackStreamingPresentation = true,
                    onFallbackPlayback = { playing -> request.onSentencePlayback(index, playing) },
                    onAudioStarted = { request.onSentencePlayback(index, true) },
                )
                request.onSentencePlayback(index, false)
            }
        }
    }

    fun speakLive(text: String, trace: LiveConversationTtsTrace?, sentenceProgress: LivePcmSentencePauses? = null) =
        speakLive(text, trace, sentenceProgress, onLocalPlaybackComplete = {})

    fun speakLive(
        text: String,
        trace: LiveConversationTtsTrace?,
        sentenceProgress: LivePcmSentencePauses?,
        onLocalPlaybackComplete: suspend () -> Unit,
    ) = onMain {
        if (closed) {
            trace?.finish("closed")
            return@onMain
        }
        startPlayback(trace = trace, sentenceProgress = sentenceProgress) {
            val speech = speechText(text)
            if (speech.isNotBlank() && playRequest(text, speech)) {
                currentCoroutineContext().ensureActive()
                onLocalPlaybackComplete()
            }
        }
    }

    override fun prewarm() = onMain {
        if (closed || prewarmJob?.isActive == true || queue.isBusy || playbackJobs.isNotEmpty()) return@onMain
        // Leave the launch session available to either chat or live conversation until actual use.
        if (session == null && startupPreload?.isPending == true) return@onMain
        cancelIdleRelease()
        releaseOnIdle = false
        prewarmJob = scope.launch {
            playbackLock.withLock {
                if (session?.hasPendingPrewarm == false) return@withLock
                try {
                    val active = openSession()?.second
                    // A reply may arrive while resolving/opening the model.
                    if (playbackJobs.isEmpty()) active?.prewarm()
                    currentCoroutineContext().ensureActive()
                    onLocalVoiceAvailable(active != null)
                } catch (cancelled: CancellationException) {
                    withContext(NonCancellable) { closeSession() }
                    throw cancelled
                } catch (failed: Exception) {
                    prewarmFailed(failed)
                } catch (failed: LinkageError) {
                    prewarmFailed(failed)
                }
            }
            scheduleIdleRelease()
        }
    }

    /** Prepare optional listening cues on the existing session, without marking answer playback busy. */
    override suspend fun prepareBackchannel(text: String, maxDurationMs: Int): FloatArray? = withContext(Dispatchers.Main.immediate) {
        if (closed || queue.isBusy || playbackJobs.isNotEmpty()) return@withContext null
        val owner = currentCoroutineContext()[Job]
        shortClipPreparation = owner
        try {
            playbackLock.withLock {
                if (closed || queue.isBusy || playbackJobs.isNotEmpty()) return@withLock null
                val active = openSession()?.second ?: return@withLock null
                try {
                    liveBackchannelPcm(withContext(Dispatchers.Default) { active.synthesize(text) }, maxDurationMs)
                } catch (failure: Throwable) {
                    if (failure !is CancellationException || !active.canReuseAfterCancellation) {
                        withContext(NonCancellable) { closeSession() }
                    }
                    throw failure
                }
            }
        } finally {
            if (shortClipPreparation === owner) shortClipPreparation = null
        }
    }


    /**
     * No cold load and no queue wait. The deadline rejects the candidate; a
     * synchronous JNI call is drained before the resident lock can be reused.
     */
    fun prepareLiveOpening(text: String): LiveOpeningPcmPreparation? {
        if (Looper.myLooper() != mainHandler.looper || closed || !modelId.isSupertonicLight5Voice() ||
            queue.isBusy || playbackJobs.isNotEmpty() || prewarmJob?.isActive == true ||
            shortClipPreparation?.isActive == true || openingPreparationJob?.isActive == true ||
            text.codePointCount(0, text.length) !in 1..128) return null
        val active = session ?: return null
        val source = active as? LiveOpeningPcmSource ?: return null
        val model = residentModel ?: return null
        if (!source.canPrepareLiveOpening) return null
        openingPreparation?.close()
        val trace = LiveConversationTtsTrace()
        val candidate = LiveOpeningPcmPreparation(this, trace.id, SystemClock::elapsedRealtime,
            onStage = { trace.pcmPreparation(it, trace.id) })
        openingPreparation = candidate
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var ready = false
            if (!playbackLock.tryLock()) {
                candidate.close()
                return@launch
            }
            try {
                if (closed || session !== active || queue.isBusy || playbackJobs.isNotEmpty() ||
                    !source.canPrepareLiveOpening) return@launch
                // A read-only snapshot gives preparation the ordinary pronunciation rules.
                // It cannot record samples or train on an unaccepted reply.
                val pronunciation = SpeechQualityCapture(SpeechQualityRuntime.currentSnapshot, collect = false)
                withTimeout(LIVE_OPENING_PCM_ACCEPTANCE_BUDGET_MS) {
                    withContext(preparationDispatcher + trace + pronunciation) {
                        val spoken = speechText(text)
                        val phrase = model.splitText(spoken).firstOrNull {
                            it.isNotBlank() && !ChatReplyPacing.isComma(it)
                        } ?: return@withContext
                        if (phrase.codePointCount(0, phrase.length) !in 1..SUPERTONIC_LIVE_CPU_MAX_CODE_POINTS)
                            return@withContext
                        val signature = source.prepareLiveOpening(phrase) { samples ->
                            currentCoroutineContext().ensureActive()
                            candidate.append(samples)
                        } ?: return@withContext
                        currentCoroutineContext().ensureActive()
                        ready = candidate.complete(active, phrase, signature)
                    }
                }
            } catch (timeout: TimeoutCancellationException) {
                ready = false
                // Do not repeat work whose observed cost exceeds the admission budget.
                source.disableLiveOpeningPreparation()
            } catch (cancelled: CancellationException) {
                // LiveOpeningPcmSource guarantees native callback cleanup before return.
                throw cancelled
            } catch (failed: Exception) {
                withContext(NonCancellable) { closeSession() }
            } catch (failed: LinkageError) {
                withContext(NonCancellable) { closeSession() }
            } finally {
                if (!ready) candidate.close()
                playbackLock.unlock()
            }
        }
        openingPreparationJob = job
        candidate.attachCancellation { job.cancel() }
        job.invokeOnCompletion {
            onMain { if (openingPreparationJob === job) openingPreparationJob = null }
        }
        job.start()
        return candidate
    }

    fun commitLiveOpening(candidate: LiveOpeningPcmPreparation, trace: LiveConversationTtsTrace?): CommittedLiveOpeningPcm? =
        candidate.commit(this)?.also { trace?.pcmPreparation("tts_pcm_preparation_committed", it.id) }

    private fun enqueue(text: String, replace: Boolean) = onMain {
        if (!closed) {
            if (replace || routedAuthorization != null) {
                interruptPlayback()
                if (keepResident) prewarmJob?.cancel()
            }
            queue.enqueue(text)
        }
    }

    private fun startPlayback(text: String, id: String): Boolean = startPlayback(
        onFinished = { queue.onFinished(id) },
    ) {
        val speech = speechText(text)
        if (speech.isNotBlank()) playRequest(text, speech)
    }

    private fun startPlayback(
        trace: LiveConversationTtsTrace? = null,
        genieXNpu: LiveConversationGenieXNpu? = null,
        sentenceProgress: LivePcmSentencePauses? = null,
        preparedOpening: CommittedLiveOpeningPcm? = null,
        authorization: SpeechOutputAuthorization? = null,
        onFinished: () -> Unit = {},
        onCompletion: () -> Unit = {},
        play: suspend () -> Unit,
    ): Boolean {
        openingPreparation?.close()
        openingPreparation = null
        shortClipPreparation?.cancel()
        session?.requestSpeechPriority()
        trace?.mark("tts_queued")
        val sentencePauses = if (animateSentencePauses && modelId.usesShortChatPhrases())
            sentenceProgress ?: LivePcmSentencePauses() else null
        val context = (trace ?: EmptyCoroutineContext) + (genieXNpu ?: EmptyCoroutineContext) +
            (sentencePauses ?: EmptyCoroutineContext) + (preparedOpening ?: EmptyCoroutineContext) +
            (authorization ?: EmptyCoroutineContext)
        val request = scope.launch(context, start = CoroutineStart.LAZY) {
            try {
                playbackLock.withLock {
                    try {
                        play()
                    } finally {
                        // A stopped IPC session cannot be reused by the replacement request.
                        if (!isActive && session?.canReuseAfterCancellation != true) {
                            withContext(NonCancellable) { closeSession() }
                        }
                    }
                }
            } finally {
                onFinished()
                if (!keepResident && !retainsIdleSession && !queue.isBusy) withContext(NonCancellable) {
                    playbackLock.withLock {
                        if (!queue.isBusy) closeSession()
                    }
                }
            }
        }
        playbackJobs += request
        request.invokeOnCompletion { cause ->
            sentencePauses?.finishPlayback()
            trace?.finish(when (cause) {
                null -> "no_speech"
                is CancellationException -> "cancelled"
                else -> "failed"
            })
            onCompletion()
            onMain {
                playbackJobs -= request
                publishBusy()
                scheduleIdleRelease()
                if (!releaseOnIdle && session?.hasPendingPrewarm == true) prewarm()
            }
        }
        publishBusy()
        return request.start()
    }

    private fun speechText(text: String): String {
        val layout = modelId.usesShortChatPhrases()
        if (layout && text.isBlank()) return ChatReplyPacing.retainLayout(text, "")
        val speech = TtsSummaryBuilder.build(text, SpeechTextBuilder.build(text, keepInlineCode = true)).trim()
        return if (layout) ChatReplyPacing.retainLayout(text, speech) else speech
    }

    private suspend fun playRequest(
        text: String,
        speech: String,
        following: ReceiveChannel<String>? = null,
        bufferCompleteReply: Boolean = modelId == QWEN_LAMI_VOICE_MODEL_ID,
        trackStreamingPresentation: Boolean = false,
        onFallbackPlayback: ((Boolean) -> Unit)? = null,
        onAudioStarted: () -> Unit = {},
    ): Boolean {
        val priority = SpeechQualityRuntime.prioritize()
        val capture = if (currentCoroutineContext()[SpeechOutputAuthorization] == null) captureFactory(appContext, modelId) else null
        val fragments = following?.let { ReplyFragments(it, CoroutineScope(currentCoroutineContext())) }
        return try {
            withContext(capture ?: EmptyCoroutineContext) {
                playRequestCore(text, speech, fragments, bufferCompleteReply, trackStreamingPresentation,
                    onFallbackPlayback, onAudioStarted)
            }
        } finally {
            fragments?.cancel()
            capture?.finish()
            priority?.close()
        }
    }

    private suspend fun playRequestCore(
        text: String,
        speech: String,
        following: ReplyFragments? = null,
        bufferCompleteReply: Boolean = false,
        trackStreamingPresentation: Boolean = false,
        onFallbackPlayback: ((Boolean) -> Unit)? = null,
        onAudioStarted: () -> Unit = {},
    ): Boolean {
        cancelIdleRelease()
        val playbackContext = currentCoroutineContext()
        val trace = playbackContext[LiveConversationTtsTrace]
        val sentencePauses = playbackContext[LivePcmSentencePauses]
        val resumeAfterSentence = sentencePauses?.resumeAfterSentence
        val progress = LocalSpeechPlayback()
        val audioStarted = CompletableDeferred<Long>()
        if (!bufferCompleteReply && !trackStreamingPresentation) {
            audioStarted.invokeOnCompletion { failure -> if (failure == null) onAudioStarted() }
        }
        val words = following?.let { JapaneseSpeechStream(protectMorphology = modelId.usesShortChatPhrases()) }
        var unplanned: String? = text
        var unsplit: String? = null
        var fragment = 0
        var sentencesToSkip = resumeAfterSentence ?: 0
        var resuming = resumeAfterSentence != null
        fun needsPlayback(phrase: String, endsSentence: Boolean): Boolean {
            if (sentencesToSkip > 0) {
                if (endsSentence) sentencesToSkip--
                return false
            }
            if (resuming && (phrase.isBlank() || ChatReplyPacing.isComma(phrase))) return false
            resuming = false
            return true
        }
        val failure = try {
            trace?.mark("tts_prepare_start")
            val local = openSession()
            trace?.mark("tts_prepare_end")
            onLocalVoiceAvailable(local != null)
            if (local == null) {
                "model_unavailable"
            } else {
                val (model, active) = local
                Log.i(TAG, "selected_model=$modelId route=local")
                if (model.id == LamiSupertonicGpuBundle.MODEL_ID) {
                    (active as? LamiGpuExperimentSession)?.refreshGpuPreparation()
                }
                trace?.mark("tts_synthesis_start")
                withContext(progress) {
                    streamSpeech(active, progress, audioStarted, renderAhead = following != null || readAheadCompleteReply,
                        bufferCompleteReply = bufferCompleteReply, trackStreamingPresentation = trackStreamingPresentation,
                        onAudioPresented = onAudioStarted) { synthesize ->
                        val supertonic = model.id.startsWith("supertonic3-")
                        LamiPostalPronunciation.prepare(appContext.cacheDir)
                        suspend fun offerReady(text: String) {
                            unsplit = text
                            val sentenceEnds = if (sentencePauses != null) mutableSetOf<Int>() else null
                            val modelText = if (supertonic) text else SpeechInlineCode.render(
                                LamiContextualPronunciation.render(
                                    LamiPostalPronunciation.renderIfPrepared(JisX0213SpeechText.normalize(text, forSynthesis = true)),
                                ),
                                final = true,
                            )
                            val phrases = if (sentenceEnds == null) model.splitText(modelText)
                                else LamiSupertonicJapaneseText.split(text) { sentenceEnds += it }
                            SpeechQualityCapture.current()?.rememberSource(text, phrases)
                            val remaining = phrases.mapIndexedNotNull { index, phrase ->
                                val endsSentence = sentenceEnds?.contains(index) == true
                                if (needsPlayback(phrase, endsSentence)) index to progress.enqueue(phrase, fragment) else null
                            }
                            fragment++
                            unsplit = null
                            for ((index, part) in remaining) {
                                val phrase = part.text
                                if (sentencePauses?.needsSentenceOpening == true && phrase.isNotBlank() &&
                                    !ChatReplyPacing.isComma(phrase)
                                ) {
                                    // A comma can split the opening into several synthesis phrases.
                                    val end = sentenceEnds?.firstOrNull { it >= index } ?: phrases.lastIndex
                                    val opening = phrases.subList(index, minOf(end + 1, index + 4)).joinToString("")
                                    sentencePauses.prepareSentenceOpening(opening)
                                }
                                synthesize(part)
                                if (sentenceEnds?.contains(index) == true) sentencePauses?.endSentence()
                            }
                        }
                        suspend fun offer(text: String, final: Boolean) {
                            val ready = words?.append(text, final) ?: listOf(text)
                            unplanned = null
                            for (part in ready) offerReady(part)
                        }
                        offer(speech, following == null || following.atEnd)
                        if (following != null) {
                            while (true) {
                                val next = following.receive()
                                next.result.exceptionOrNull()?.let { throw it }
                                val part = next.result.getOrNull() ?: break
                                unplanned = part
                                offer(speechText(part), next.last)
                            }
                        }
                        for (ready in words?.finish().orEmpty()) offerReady(ready)
                    }
                }
                null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: Exception) {
            failed.javaClass.simpleName
        } catch (failed: LinkageError) {
            failed.javaClass.simpleName
        }
        if (failure == null) {
            SpeechQualityCapture.current()?.markComplete()
            traceLocalSpeech("complete", speech)
            trace?.finish("local_complete")
            return audioStarted.isCompleted && !audioStarted.isCancelled
        }
        closeSession()
        currentCoroutineContext().ensureActive()
        val authorization = currentCoroutineContext()[SpeechOutputAuthorization]
        if (authorization != null && !authorization.isCurrent()) {
            authorization.fail()
            trace?.finish("speech_output_unavailable")
            return false
        }
        onLocalVoiceAvailable(false)
        val continuation = progress.continuation()
        if (continuation.localTail.isNotEmpty()) {
            // The sink failed mid-phrase. Finish the already-rendered phrase at the last
            // presented frame before giving any entirely unplayed text to Android TTS.
            val tail = Channel<FloatArray>(continuation.localTail.size)
            continuation.localTail.forEach { tail.trySend(it).getOrThrow() }
            tail.close()
            try {
                withContext(Dispatchers.IO) { playPcm(tail, CompletableDeferred()) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Exception) {
                Log.w(TAG, "selected_model=$modelId result=pcm_recovery_failed reason=${failed.javaClass.simpleName}")
            } finally {
                tail.cancel()
            }
        }

        fun afterResume(part: String): String {
            if (!resuming || part.isBlank()) return part
            val ends = mutableSetOf<Int>()
            return LamiSupertonicJapaneseText.split(speechText(part)) { ends += it }
                .filterIndexed { index, phrase -> needsPlayback(phrase, index in ends) }.joinToString(" ")
        }

        var usedFallback = false
        suspend fun playFallback(part: String) {
            val remaining = afterResume(part)
            if (remaining.isBlank()) return
            if (authorization != null && !authorization.isCurrent()) {
                authorization.fail()
                trace?.finish("speech_output_unavailable")
                return
            }
            if (!usedFallback) {
                usedFallback = true
                Log.w(TAG, "selected_model=$modelId route=android-fallback reason=$failure")
                trace?.mark("tts_android_fallback")
            }
            val engine = fallbackEngine ?: fallback().also { fallbackEngine = it }
            if (authorization == null && onFallbackPlayback != null && engine is AndroidTtsController) {
                engine.speakReadAlongSentence(remaining, onFallbackPlayback)
                return
            }
            if (authorization != null) {
                when (engine) {
                    is AndroidTtsController -> engine.speakOnOutput(remaining, authorization, trace)
                    is LiveConversationTtsPlayer -> engine.speakOnOutput(remaining, authorization, trace)
                    else -> { authorization.fail(); return }
                }
            } else if (engine is LiveConversationTtsPlayer) engine.speakSharedTrace(remaining, trace) else engine.speak(remaining)
            engine.isSpeaking.first { !it }
        }

        try {
            for (part in continuation.fragments) playFallback(part)
            unsplit?.let { playFallback(it) }
            suspend fun forward(part: String, final: Boolean) {
                val ready = words?.append(part, final) ?: listOf(part)
                for (piece in ready) playFallback(piece)
            }
            unplanned?.let { forward(it, following == null) }
            if (following != null) {
                while (true) {
                    val next = following.receive()
                    val part = next.result.getOrNull()
                    if (part == null) {
                        val cause = next.result.exceptionOrNull()
                        if (cause is CancellationException) throw cause
                        break
                    }
                    forward(speechText(part), next.last)
                }
            }
            for (part in words?.finish().orEmpty()) playFallback(part)
            trace?.finish(if (usedFallback) "fallback_complete" else "local_interrupted")
        } finally {
            if (!currentCoroutineContext().isActive) fallbackEngine?.stop()
        }
        return false
    }

    private fun traceLocalSpeech(result: String, speech: String) {
        DebugTraceFile.append(appContext, "${System.currentTimeMillis()} [LAMI_TTS] local_speech model=$modelId " +
            "result=$result initial_code_points=${speech.codePointCount(0, speech.length)}")
    }

    private suspend fun streamSpeech(
        session: LamiResidentPcmSession,
        progress: LocalSpeechPlayback,
        audioStarted: CompletableDeferred<Long>,
        renderAhead: Boolean,
        bufferCompleteReply: Boolean,
        trackStreamingPresentation: Boolean,
        onAudioPresented: () -> Unit,
        produce: suspend (suspend (LocalSpeechPlayback.Part) -> Unit) -> Unit,
    ) {
        if (bufferCompleteReply) {
            playBufferedChatReply(session, progress, audioStarted, onAudioPresented, produce)
            return
        }
        if (trackStreamingPresentation) {
            withContext(ChatReplyAudioPresentation(-1L, onAudioPresented)) {
                streamSpeechAsRendered(session, progress, audioStarted, renderAhead, produce)
            }
        } else streamSpeechAsRendered(session, progress, audioStarted, renderAhead, produce)
    }

    /** The model can run slower than playback. Admit audio only when the supply is complete. */
    private suspend fun playBufferedChatReply(
        session: LamiResidentPcmSession,
        progress: LocalSpeechPlayback,
        audioStarted: CompletableDeferred<Long>,
        onAudioPresented: () -> Unit,
        produce: suspend (suspend (LocalSpeechPlayback.Part) -> Unit) -> Unit,
    ) = coroutineScope {
        val prepared = withContext(Dispatchers.Default) {
            val parts = mutableListOf<Pair<LocalSpeechPlayback.Part, List<FloatArray>>>()
            renderLocalSpeech(session, readAhead = true, produce) { part, samples ->
                parts += part to samples
            }
            val blocks = parts.flatMap { it.second }
            check(blocks.isNotEmpty()) { "Voice model returned no audio" }
            val cuts = mutableListOf<IntRange>()
            val pcm = if (modelId == QWEN_LAMI_VOICE_MODEL_ID) ChatReplyPcm.recorded(blocks)
                else ChatReplyPcm.prepare(blocks, onCut = { cuts += it })
            var sourceFrame = 0
            var frame = 0
            for ((part, samples) in parts) {
                sourceFrame += samples.sumOf(FloatArray::size)
                val end = sourceFrame - cuts.sumOf { (minOf(sourceFrame, it.last + 1) - it.first).coerceAtLeast(0) }
                progress.rendered(part, listOf(pcm.copyFrames(frame, end)))
                frame = end
            }
            pcm
        }
        val chunks = Channel<FloatArray>(capacity = LIVE_PCM_BUFFER_BLOCKS)
        val feeder = launch(Dispatchers.Default) {
            try {
                for (samples in prepared.blocks()) chunks.send(samples)
            } finally {
                chunks.close()
            }
        }
        try {
            val presentation = ChatReplyAudioPresentation(prepared.presentationFrame(), onAudioPresented)
            withContext(Dispatchers.IO + presentation) { playPcm(chunks, audioStarted) }
            if (audioStarted.isCompleted && !audioStarted.isCancelled) progress.drained()
        } finally {
            feeder.cancel()
            chunks.cancel()
        }
    }

    private suspend fun streamSpeechAsRendered(
        session: LamiResidentPcmSession,
        progress: LocalSpeechPlayback,
        audioStarted: CompletableDeferred<Long>,
        renderAhead: Boolean,
        produce: suspend (suspend (LocalSpeechPlayback.Part) -> Unit) -> Unit,
    ) = supervisorScope {
        val playbackContext = currentCoroutineContext()
        val trace = playbackContext[LiveConversationTtsTrace]
        val sentencePauses = playbackContext[LivePcmSentencePauses]
        val chunks = Channel<FloatArray>(capacity = if (renderAhead) LIVE_PCM_BUFFER_BLOCKS else 2)
        val synthesis = async(Dispatchers.Default) {
            try {
                var hasSamples = false
                suspend fun send(samples: FloatArray) {
                    if (!hasSamples) trace?.mark("tts_first_pcm")
                    sentencePauses?.queue(samples)
                    if (!renderAhead || samples.size <= LIVE_PCM_BLOCK_SAMPLES) {
                        chunks.send(samples)
                    } else {
                        for (offset in samples.indices step LIVE_PCM_BLOCK_SAMPLES) {
                            chunks.send(samples.copyOfRange(offset, minOf(offset + LIVE_PCM_BLOCK_SAMPLES, samples.size)))
                        }
                    }
                    hasSamples = true
                }
                val trimmed = mutableListOf<FloatArray>()
                val tail = if (modelId.usesShortChatPhrases()) ChatReplyPcmTail { trimmed += it } else null
                renderLocalSpeech(session, renderAhead, produce) { part, samples ->
                    val pcm = if (tail == null) samples else {
                        if (part.text.isNotBlank() && !ChatReplyPacing.isComma(part.text)) tail.beginPhrase()
                        for (block in samples) tail.append(block)
                        trimmed.toList().also { trimmed.clear() }
                    }
                    progress.rendered(part, pcm)
                    for (block in pcm) send(block)
                }
                tail?.finish()
                sentencePauses?.finishSpeech()
                check(hasSamples || sentencePauses?.resumeAfterSentence != null) { "Voice model returned no audio" }
            } finally {
                chunks.close()
            }
        }
        try {
            val startup = session.streamingStartupBufferMs.takeIf { it > 0 }?.let { LamiPcmStartupBuffer(it) }
            withContext(Dispatchers.IO + (startup ?: EmptyCoroutineContext)) { playPcm(chunks, audioStarted) }
            // Drain PCM already handed to playback even if synthesis of a later segment fails.
            if (audioStarted.isCompleted && !audioStarted.isCancelled) progress.drained()
            chunks.cancel()
            synthesis.await()
        } catch (failed: Throwable) {
            session.cancel()
            throw failed
        } finally {
            chunks.cancel()
            synthesis.cancel()
        }
    }

    /** Withhold partial synthesis so a failed phrase can be spoken from its first word. */
    private suspend fun renderLocalSpeech(
        session: LamiResidentPcmSession,
        readAhead: Boolean,
        produce: suspend (suspend (LocalSpeechPlayback.Part) -> Unit) -> Unit,
        deliver: suspend (LocalSpeechPlayback.Part, List<FloatArray>) -> Unit,
    ) {
        val blocks = mutableListOf<FloatArray>()
        val receive: suspend (FloatArray) -> Unit = { samples ->
            currentCoroutineContext().ensureActive()
            if (samples.isNotEmpty()) {
                require(samples.all { it.isFinite() && it in -1f..1f })
                blocks += samples.copyOf()
            }
        }
        suspend fun render(part: LocalSpeechPlayback.Part, synthesize: suspend (String) -> Unit) {
            synthesize(part.text)
            check(blocks.isNotEmpty() || part.text.none(Char::isLetterOrDigit)) { "Voice model returned no phrase audio" }
            deliver(part, blocks.toList())
            blocks.clear()
        }
        if (readAhead) {
            session.streamReply(flow { produce { part -> render(part) { emit(it) } } }, receive)
        } else {
            produce { part -> render(part) { session.stream(it, receive) } }
        }
    }

    override fun stop() = onMain {
        stopPlayback()
        if (!closed && retainsIdleSession) releaseSession()
    }

    /** A new reply can reuse an idle prepared model after clearing previous speech. */
    fun stopForNewReply() = onMain {
        if (!retainsIdleSession || queue.isBusy || playbackJobs.isNotEmpty()) stop()
    }

    /** An idle Light5 GPU session owns model resources, but no audio output. */
    suspend fun retainPreparedGpuForVoiceInput(): Boolean = withContext(Dispatchers.Main.immediate) {
        if (modelId != LamiSupertonicGpuBundle.MODEL_ID || !retainsIdleSession || closed || releaseOnIdle ||
            queue.isBusy || playbackJobs.isNotEmpty() || shortClipPreparation != null || fallbackEngine != null ||
            openingPreparation != null || openingPreparationJob?.isActive == true
        ) return@withContext false
        val gpu = session as? LamiGpuExperimentSession
        val reusable = gpu?.gpuPreparationState?.let { it >= 0 }
            ?: (session == null && prewarmJob?.isActive == true)
        if (!reusable) return@withContext false

        // The microphone can be used while the model stays prepared for the next reply.
        cancelIdleRelease()
        scheduleIdleRelease()
        Log.i(TAG, "selected_model=$modelId microphone_preparation=retained gpu_state=${gpu?.gpuPreparationState ?: 0}")
        true
    }

    fun releaseResidentModel() = onMain {
        if (closed || (!keepResident && !retainsIdleSession)) return@onMain
        stopPlayback()
        releaseSession()
    }

    /** Releases a prepared ordinary-chat model without interrupting current playback. */
    override fun releaseWhenIdle() = onMain {
        if (closed || !retainsIdleSession) return@onMain
        prewarmJob?.cancel()
        cancelIdleRelease()
        releaseOnIdle = true
        scheduleIdleRelease()
    }

    private fun scheduleIdleRelease() {
        if (!retainsIdleSession || closed || idleReleaseJob != null || queue.isBusy || playbackJobs.isNotEmpty()) return
        val expected = session
        if (expected == null) {
            releaseOnIdle = false
            return
        }
        val retention = if (releaseOnIdle) 0L else idleRetentionMillis
        val job = scope.launch(start = CoroutineStart.LAZY) {
            delay(retention)
            playbackLock.withLock {
                if (idleReleaseJob !== coroutineContext[Job]) return@withLock
                idleReleaseJob = null
                if (!closed && !queue.isBusy && playbackJobs.isEmpty() && session === expected) {
                    releaseOnIdle = false
                    withContext(NonCancellable) { closeSession() }
                }
            }
        }
        idleReleaseJob = job
        job.start()
    }

    private fun cancelIdleRelease() {
        idleReleaseJob?.cancel()
        idleReleaseJob = null
    }

    private fun stopPlayback() {
        openingPreparation?.close()
        openingPreparation = null
        openingPreparationJob?.cancel()
        shortClipPreparation?.cancel()
        interruptPlayback()
        if (keepResident || retainsIdleSession) prewarmJob?.cancel()
        cancelIdleRelease()
        releaseOnIdle = false
    }

    private fun releaseSession() {
        scope.launch {
            playbackLock.withLock {
                cancelIdleRelease()
                withContext(NonCancellable) { closeSession() }
            }
        }
    }

    private fun interruptPlayback() {
        routedAuthorization?.revoke()
        routedAuthorization = null
        queue.stop()
        val pending = playbackJobs.toList()
        pending.forEach { it.cancel() }
        if (pending.isNotEmpty()) session?.cancel()
        fallbackEngine?.stop()
    }

    private suspend fun openSession(): Pair<VoiceAuditionModel, LamiResidentPcmSession>? {
        if (session == null) startupPreload?.claim()?.let { (model, prepared) ->
            residentModel = model
            session = prepared
            Log.i(TAG, "selected_model=$modelId startup_preload=reused")
            return model to prepared
        }
        val model = residentModel ?: resolveModel()?.takeIf { it.unavailableReason == null } ?: return null
        val active = session ?: model.open().also {
            residentModel = model
            session = it
        }
        return model to active
    }

    private suspend fun prewarmFailed(failure: Throwable) {
        closeSession()
        onLocalVoiceAvailable(false)
        Log.w(TAG, "selected_model=$modelId result=prewarm_failed reason=${failure.javaClass.simpleName}")
    }

    private suspend fun closeSession() {
        val previous = session
        session = null
        residentModel = null
        runCatching { previous?.close() }.onFailure { failure ->
            Log.w(TAG, "selected_model=$modelId result=cleanup_failed reason=${failure.javaClass.simpleName}")
        }
    }

    override fun shutdown() = onMain {
        if (closed) return@onMain
        closed = true
        val preparingClip = shortClipPreparation
        val preparingOpening = openingPreparationJob
        stop()
        val warming = prewarmJob
        warming?.cancel()
        val pending = playbackJobs.toList()
        scope.launch {
            try {
                warming?.join()
                preparingClip?.join()
                preparingOpening?.join()
                pending.joinAll()
                playbackLock.withLock { closeSession() }
                fallbackEngine?.shutdownAndAwait()
            } finally {
                cleanupComplete.complete(Unit)
                scope.cancel()
            }
        }
    }

    override suspend fun shutdownAndAwait() {
        shutdown()
        cleanupComplete.await()
    }

    private fun publishBusy() {
        val busy = queue.isBusy || playbackJobs.isNotEmpty()
        if (speaking.value == busy) return
        speaking.value = busy
        val revision = ++playbackStateRevision
        mainHandler.post {
            if (revision == playbackStateRevision) listener?.invoke(busy)
        }
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == mainHandler.looper) action()
        else mainHandler.post { action() }
    }

    private companion object {
        const val TAG = "LamiChatTts"
        // Bound the live read-ahead queue to at most 12 seconds of mono PCM.
        const val LIVE_PCM_BUFFER_BLOCKS = 24
        const val LIVE_PCM_BLOCK_SAMPLES = LamiPcmContract.SAMPLE_RATE / 2
    }
}

/** Receiving a fragment survives cancellation of local synthesis during a handoff. */
@OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
private class ReplyFragments(source: ReceiveChannel<String>, scope: CoroutineScope) {
    data class Entry(val result: ChannelResult<String>, val last: Boolean)

    private val slot = MutableStateFlow<Entry?>(null)
    private val alreadyClosed = source.isClosedForReceive
    val atEnd get() = alreadyClosed || slot.value?.result?.isClosed == true
    private val reader = scope.launch {
        while (true) {
            slot.first { it == null }
            val result = source.receiveCatching()
            slot.value = Entry(result, source.isClosedForReceive)
            if (result.isClosed) break
        }
    }

    suspend fun receive(): Entry {
        val available = checkNotNull(slot.first { it != null })
        if (available.result.isSuccess) slot.value = null
        return available
    }

    fun cancel() = reader.cancel()
}
