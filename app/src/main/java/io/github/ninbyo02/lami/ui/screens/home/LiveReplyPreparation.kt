package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.geniex.GenieXClient
import io.github.ninbyo02.lami.conversation.ConversationStyleSelection
import io.github.ninbyo02.lami.geniex.GenieXReply
import io.github.ninbyo02.lami.geniex.GenieXRoute
import io.github.ninbyo02.lami.geniex.GenieXTurn
import io.github.ninbyo02.lami.tts.CommittedLiveOpeningPcm
import io.github.ninbyo02.lami.tts.LiveConversationModelTts
import io.github.ninbyo02.lami.tts.LiveOpeningPcmPreparation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val STABLE_PAUSE_MS = 250L
private const val UNCLAIMED_REPLY_MS = 2_000L
private val SHORT_QUESTION_END = Regex("(?:ですか|ますか|でしょうか|とは何|とはなに|って何|ってなに|意味を教えて(?:ください)?|違いを教えて(?:ください)?)$")
private val LOOKUP_OR_ACTION = Regex("検索|調べ|ネット|ウェブ|照明|エアコン|テレビ|リモコン|カメラ|カレンダー|予定|予約|送信|読み上げ|さっき|先ほど|この画像|これまで")

private fun withoutFinalPunctuation(text: String): String =
    text.trimEnd { it.isWhitespace() || it in "。．.！？!?" }

internal fun liveReplyPreparationQuestion(text: String): String? {
    val question = withoutFinalPunctuation(text.trimStart())
    return question.takeIf {
        it.length in 5..80 && it.none { char -> char in "\r\n。！？!?" } &&
            SHORT_QUESTION_END.containsMatchIn(it) && !LOOKUP_OR_ACTION.containsMatchIn(it) &&
            liveConversationTopicReview(it) == null &&
            !LIVE_SPEECH_STOP.containsMatchIn(it) && !LIVE_SPEECH_CORRECTION.containsMatchIn(it)
    }
}

internal fun prepareLiveGenieXReply(
    scope: CoroutineScope,
    client: GenieXClient,
    resident: GenieXClient.ResidentVision?,
    route: GenieXRoute,
    question: String,
    memory: String,
    nowMs: () -> Long,
    voice: LiveConversationModelTts? = null,
    style: ConversationStyleSelection = ConversationStyleSelection.Neutral,
): PreparedLiveReply? {
    if (liveTextSearchSubject(question, cameraEnabled = false) != null || localPromptWithDeviceTime(question) != question) return null
    val prompt = withLiveConversationMemory(memory, liveAudioOnlyPrompt(question))
    val userTurn = listOf(GenieXTurn("user", prompt))
    val turns = if (liveConversationPromptGuidanceEnabled()) liveConversationGenieXTurns(userTurn, liveConversationInstructions(style, local = true)) else userTurn
    val requestIds = PreparedLiveRequestIds()
    return PreparedLiveReply(scope, route, turns, nowMs,
        prepareOpening = voice?.let { selected -> { text -> selected.prepareLiveOpening(text) } },
        allowOpeningClause = voice?.allowsPreparedOpeningClause == true,
        requestIds = requestIds) { onToken ->
        var reply: GenieXReply? = null
        RemoteControlChatModelLease.tryRunMaintenance {
            reply = if (resident != null) resident.generateReplyTraced(route, turns, requestIds::record, onToken = onToken)
            else client.generateReplyTraced(route, turns, requestIds::record, onToken)
        }
        reply
    }
}

/** Owns at most one preparation per recognition, even if the speaker pauses several times. Runs on Main. */
internal class LiveReplyPreparation(
    private val scope: CoroutineScope,
    private val start: (String) -> PreparedLiveReply?,
) : AutoCloseable {
    private var quiet = false
    private var attempted = false
    private var question: String? = null
    private var timer: Job? = null
    private var reply: PreparedLiveReply? = null

    fun onActivity(activity: LiveSpeechActivity) {
        quiet = !activity.speaking && !activity.heldVowel
        if (quiet) schedule()
        else onTranscript(null)
    }

    fun onTranscript(text: String?) {
        val next = text?.let(::liveReplyPreparationQuestion)
        if (next == question) return
        close()
        question = next
        schedule()
    }

    fun take(finalText: String): PreparedLiveReply? {
        val prepared = reply?.takeIf { question == liveReplyPreparationQuestion(finalText) } ?: return null
        reply = null
        return prepared
    }

    private fun schedule() {
        val candidate = question ?: return
        if (!quiet || attempted || timer?.isActive == true) return
        timer = scope.launch {
            delay(STABLE_PAUSE_MS)
            attempted = true
            reply = start(candidate)
        }
    }

    override fun close() {
        timer?.cancel()
        timer = null
        reply?.close()
        reply = null
    }
}

/** Buffers one local request until the ordinary, accepted turn asks for exactly the same model input. */
internal class PreparedLiveReply(
    scope: CoroutineScope,
    private val route: GenieXRoute,
    private val turns: List<GenieXTurn>,
    private val nowMs: () -> Long,
    private val prepareOpening: ((String) -> LiveOpeningPcmPreparation?)? = null,
    allowOpeningClause: Boolean = false,
    private val requestIds: PreparedLiveRequestIds = PreparedLiveRequestIds(),
    generate: suspend (onToken: (String) -> Unit) -> GenieXReply?,
) : AutoCloseable {
    private val startedAt = nowMs()
    private val tokens = Channel<String>(Channel.UNLIMITED) // The local request has the normal GenieX output-token limit.
    private val result = CompletableDeferred<GenieXReply?>()
    private var claimed = false
    private var closed = false
    private val openingChunks = LiveConversationSpeechChunks(allowOpeningClause = allowOpeningClause)
    private val openingText = StringBuilder()
    private var openingAttempted = false
    private var openingPcm: LiveOpeningPcmPreparation? = null
    private val generation = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            result.complete(generate {
                tokens.trySend(it)
                observeOpening(it)
            })
        } catch (cancelled: CancellationException) {
            result.complete(null)
            throw cancelled
        } catch (failure: Exception) {
            result.completeExceptionally(failure)
        } finally {
            tokens.close()
        }
    }
    private val expiry = scope.launch {
        delay(UNCLAIMED_REPLY_MS)
        close()
    }

    suspend fun consume(
        route: GenieXRoute,
        turns: List<GenieXTurn>,
        onReuse: (Long) -> Unit,
        onToken: (String) -> Unit,
        onRequestSubmitted: (Long) -> Unit = {},
    ): GenieXReply? {
        if (closed || claimed) return null
        if (route != this.route || !matchingTurns(turns)) {
            close()
            return null
        }
        claimed = true
        expiry.cancel()
        val headStartMs = (nowMs() - startedAt).coerceAtLeast(0)
        var emitted = false
        try {
            // A draft that already failed can fall back without ever publishing its partial text.
            if (result.isCompleted && result.await() == null) return null
            requestIds.publishTo(onRequestSubmitted)
            for (token in tokens) {
                if (!emitted) onReuse(headStartMs)
                emitted = true
                onToken(token)
            }
            val reply = result.await()
            check(!emitted || reply != null) { "準備した応答の完了を確認できませんでした。" }
            return reply?.also { if (!emitted) onReuse(headStartMs) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (emitted) throw failure
            return null
        } finally {
            close()
        }
    }


    private fun observeOpening(token: String) {
        if (closed || claimed || openingAttempted || prepareOpening == null) return
        val remaining = 256 - openingText.length
        openingText.append(token.take(remaining))
        openingChunks.onPartial(openingText.toString()) { text ->
            openingAttempted = true
            openingText.clear()
            openingPcm = prepareOpening.invoke(text)
        }
        if (token.length >= remaining && !openingAttempted) {
            openingAttempted = true
            openingText.clear()
        }
    }

    /** Only the already accepted consume callback can detach a ready audio candidate. */
    fun takePreparedOpening(commit: (LiveOpeningPcmPreparation) -> CommittedLiveOpeningPcm?): CommittedLiveOpeningPcm? {
        if (!claimed || closed) return null
        val candidate = openingPcm ?: return null
        openingPcm = null
        return try { commit(candidate) } finally { candidate.close() }
    }

    private fun matchingTurns(finalTurns: List<GenieXTurn>): Boolean {
        if (finalTurns.size != turns.size || finalTurns.isEmpty()) return false
        val last = turns.last()
        val final = finalTurns.last()
        return finalTurns.dropLast(1) == turns.dropLast(1) &&
            final.copy(text = withoutFinalPunctuation(final.text)) == last.copy(text = withoutFinalPunctuation(last.text))
    }

    override fun close() {
        if (closed) return
        closed = true
        expiry.cancel()
        generation.cancel()
        openingPcm?.close()
        openingPcm = null
        openingText.clear()
        requestIds.close()
        tokens.cancel()
        result.complete(null)
    }
}

/** Retains only bounded numeric IDs; publication begins after the model input is accepted. */
internal class PreparedLiveRequestIds : AutoCloseable {
    private val ids = mutableListOf<Long>()
    private var publish: ((Long) -> Unit)? = null
    private var closed = false

    @Synchronized fun record(id: Long) {
        if (closed || id < 0 || id in ids || ids.size == 8) return
        ids += id
        publish?.invoke(id)
    }

    @Synchronized fun publishTo(consumer: (Long) -> Unit) {
        if (closed || publish != null) return
        publish = consumer
        ids.forEach(consumer)
    }

    @Synchronized override fun close() {
        closed = true
        publish = null
        ids.clear()
    }
}
