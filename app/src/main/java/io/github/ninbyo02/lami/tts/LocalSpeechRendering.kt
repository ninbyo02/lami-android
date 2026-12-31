package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// At 24 kHz this reserves up to 720,000 Float samples (2,880,000 bytes) across completed and incomplete phrases.
// Preparation and recovery can each hold one additional batch copy. Playback uses fixed-size blocks.
private const val MAX_CHAT_REPLY_BATCH_FRAMES = 30 * LamiPcmContract.SAMPLE_RATE

/** Start playback at the buffer limit or the end of the reply, using only complete phrases. */
internal suspend fun playBufferedChatReply(
    session: LamiResidentPcmSession,
    progress: LocalSpeechPlayback,
    audioStarted: CompletableDeferred<Long>,
    onAudioPresented: () -> Unit,
    trimPauses: Boolean,
    playPcm: suspend (ReceiveChannel<FloatArray>, CompletableDeferred<Long>) -> Unit,
    maxBatchFrames: Int = MAX_CHAT_REPLY_BATCH_FRAMES,
    produce: suspend (suspend (LocalSpeechPlayback.Part) -> Unit) -> Unit,
) = withContext(Dispatchers.Default) {
    require(maxBatchFrames in 1..MAX_CHAT_REPLY_BATCH_FRAMES)
    val completed = mutableListOf<Pair<LocalSpeechPlayback.Part, List<FloatArray>>>()
    var completedFrames = 0
    var phraseFrames = 0

    suspend fun playCompleted() {
        if (completedFrames == 0) return
        currentCoroutineContext().ensureActive()
        val pcm = prepareChatReplyBatch(completed, progress, trimPauses)
        completed.clear()
        completedFrames = 0
        val started = if (audioStarted.isCompleted) CompletableDeferred<Long>() else audioStarted
        playChatReplyBatch(pcm, started, onAudioPresented, playPcm)
        check(started.isCompleted && !started.isCancelled) { "Buffered speech playback did not start" }
        progress.finishTrack()
    }

    try {
        renderLocalSpeech(session, readAhead = true, produce, beforeCopy = { frames ->
            // A phrase that cannot fit goes to the text fallback without copying the excess samples.
            check(frames <= maxBatchFrames - phraseFrames) { "Voice model exceeded the PCM limit for one phrase" }
            if (frames > maxBatchFrames - phraseFrames - completedFrames) playCompleted()
            phraseFrames += frames
        }) { part, samples ->
            completed += part to samples
            completedFrames += phraseFrames
            phraseFrames = 0
            if (completedFrames == maxBatchFrames) playCompleted()
        }
        playCompleted()
        check(audioStarted.isCompleted && !audioStarted.isCancelled) { "Voice model returned no audio" }
    } catch (failure: Throwable) {
        session.cancel()
        if (failure is CancellationException) progress.discard()
        throw failure
    } finally {
        completed.clear()
    }
}

private fun prepareChatReplyBatch(
    parts: List<Pair<LocalSpeechPlayback.Part, List<FloatArray>>>,
    progress: LocalSpeechPlayback,
    trimPauses: Boolean,
): ChatReplyPcm {
    val blocks = parts.flatMap { it.second }
    val cuts = mutableListOf<IntRange>()
    val pcm = if (trimPauses) ChatReplyPcm.prepare(blocks, onCut = { cuts += it }) else ChatReplyPcm.recorded(blocks)
    var sourceFrame = 0
    var frame = 0
    for ((part, samples) in parts) {
        sourceFrame += samples.sumOf(FloatArray::size)
        val end = sourceFrame - cuts.sumOf { (minOf(sourceFrame, it.last + 1) - it.first).coerceAtLeast(0) }
        progress.rendered(part, listOf(pcm.copyFrames(frame, end)))
        frame = end
    }
    return pcm
}

private suspend fun playChatReplyBatch(
    pcm: ChatReplyPcm,
    audioStarted: CompletableDeferred<Long>,
    onAudioPresented: () -> Unit,
    playPcm: suspend (ReceiveChannel<FloatArray>, CompletableDeferred<Long>) -> Unit,
) = coroutineScope {
    val chunks = Channel<FloatArray>(capacity = 1)
    val feeder = launch {
        try {
            for (samples in pcm.blocks()) chunks.send(samples)
        } finally {
            chunks.close()
        }
    }
    try {
        val presentation = ChatReplyAudioPresentation(pcm.presentationFrame(), onAudioPresented)
        withContext(Dispatchers.IO + presentation) { playPcm(chunks, audioStarted) }
    } finally {
        feeder.cancel()
        chunks.cancel()
    }
}

/** Withhold partial synthesis so a failed phrase can be spoken from its first word. */
internal suspend fun renderLocalSpeech(
    session: LamiResidentPcmSession,
    readAhead: Boolean,
    produce: suspend (suspend (LocalSpeechPlayback.Part) -> Unit) -> Unit,
    beforeCopy: suspend (Int) -> Unit = {},
    deliver: suspend (LocalSpeechPlayback.Part, List<FloatArray>) -> Unit,
) {
    val blocks = mutableListOf<FloatArray>()
    val receive: suspend (FloatArray) -> Unit = { samples ->
        currentCoroutineContext().ensureActive()
        if (samples.isNotEmpty()) {
            beforeCopy(samples.size)
            currentCoroutineContext().ensureActive()
            require(samples.all { it.isFinite() && it in -1f..1f })
            blocks += samples.copyOf()
        }
    }
    suspend fun render(part: LocalSpeechPlayback.Part, synthesize: suspend (String) -> Unit) {
        synthesize(part.text)
        check(blocks.isNotEmpty() || part.text.none(Char::isLetterOrDigit)) { "Voice model returned no phrase audio" }
        val samples = blocks.toList()
        blocks.clear()
        deliver(part, samples)
    }
    if (readAhead) {
        session.streamReply(flow { produce { part -> render(part) { emit(it) } } }, receive)
    } else {
        produce { part -> render(part) { session.stream(it, receive) } }
    }
}
