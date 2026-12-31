package io.github.ninbyo02.lami.tts

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Tracks text against the PCM presented by the local player's AudioTrack. */
internal class LocalSpeechPlayback : AbstractCoroutineContextElement(Key) {
    class Part(val text: String, val fragment: Int) {
        var startFrame = 0L
        var endFrame: Long? = null
        var firstVoiceFrame: Long? = null
        var pcm = emptyList<PcmSlice>()
    }

    data class Continuation(val localTail: List<FloatArray>, val fragments: List<String>)

    // The synthesis coroutine owns the queue. Only the player updates the presented frame.
    private val pending = ArrayDeque<Part>()
    private var renderedFrames = 0L
    @Volatile private var playedFrames = 0L

    fun enqueue(text: String, fragment: Int): Part = Part(text, fragment).also(pending::addLast)

    fun rendered(part: Part, pcm: List<FloatArray>) = record(part, pcm.map { PcmSlice(it) })

    fun rendered(part: Part, pcm: PcmSlice) = record(part, listOf(pcm))

    private fun record(part: Part, pcm: List<PcmSlice>) {
        forgetPlayed()
        part.startFrame = renderedFrames
        part.pcm = pcm
        for (block in pcm) {
            if (part.firstVoiceFrame == null) {
                val offset = block.firstVoiceOffset()
                if (offset >= 0) part.firstVoiceFrame = renderedFrames + offset
            }
            renderedFrames += block.size
        }
        part.endFrame = renderedFrames
    }

    fun presented(frame: Long) {
        playedFrames = maxOf(playedFrames, frame)
    }

    fun drained() = presented(renderedFrames)

    /** The next AudioTrack starts counting frames at zero. */
    fun finishTrack() {
        drained()
        forgetPlayed()
        renderedFrames = 0L
        playedFrames = 0L
    }

    fun discard() = pending.clear()

    private fun forgetPlayed() {
        while (pending.firstOrNull()?.endFrame?.let { it <= playedFrames } == true) pending.removeFirst()
    }

    fun continuation(): Continuation {
        forgetPlayed()
        val partial = pending.firstOrNull()?.takeIf { it.firstVoiceFrame?.let { start -> start < playedFrames } == true }
        // Only a completed synthesis is sent to AudioTrack. If the track itself failed in
        // that part, its exact remaining PCM is available without guessing a text offset.
        val tail = if (partial == null) emptyList() else {
            pending.removeFirst()
            var skip = playedFrames - partial.startFrame
            partial.pcm.mapNotNull { block ->
                val offset = skip.coerceAtMost(block.size.toLong()).toInt()
                skip -= offset
                if (offset == block.size) null else block.remainingSamples(offset)
            }
        }
        val fragments = pending.groupBy(Part::fragment).values.map { group -> group.joinToString(" ") { it.text } }
        pending.clear()
        return Continuation(tail, fragments)
    }

    companion object Key : CoroutineContext.Key<LocalSpeechPlayback>
}
