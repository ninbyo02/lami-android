package io.github.ninbyo02.lami.tts

/** Exact prepared CPU PCM stays inside its owning model session, with a bounded footprint. */
internal class ChatReplyPhraseCache(
    private val maxFrames: Int = LamiPcmContract.SAMPLE_RATE * 30,
    private val maxEntries: Int = 24,
) {
    data class Entry(val pcm: ChatReplyPcm, val synthesisMillis: Long)
    private val entries = LinkedHashMap<String, Entry>(16, .75f, true)
    private val warmOpenings = mutableSetOf<String>()
    private var frames = 0

    init { require(maxFrames > 0 && maxEntries > 0) }

    @Synchronized fun get(text: String): Entry? = entries[text]

    @Synchronized fun put(text: String, pcm: ChatReplyPcm, synthesisMillis: Long, keepWarm: Boolean = false) {
        require(synthesisMillis >= 0L)
        if (pcm.retainedFrames > maxFrames) return
        entries.remove(text)?.let { frames -= it.pcm.retainedFrames }
        entries[text] = Entry(pcm, synthesisMillis)
        if (keepWarm) warmOpenings += text
        frames += pcm.retainedFrames
        while (frames > maxFrames || entries.size > maxEntries) {
            val oldest = entries.keys.firstOrNull { it !in warmOpenings } ?: entries.keys.first()
            frames -= entries.remove(oldest)!!.pcm.retainedFrames
            warmOpenings -= oldest
        }
    }

    @Synchronized fun clear() { entries.clear(); warmOpenings.clear(); frames = 0 }
}
