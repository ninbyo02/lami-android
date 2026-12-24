package io.github.ninbyo02.lami.ui.screens.home

/** Keep small, timestamped text changes; a static screen retains its last observation. */
internal class ScreenConversationTexts {
    private data class Observation(val time: Long, val text: String?)
    private val observations = ArrayDeque<Observation>()

    fun offer(time: Long, text: String?) {
        val previous = observations.lastOrNull()
        if (time < 0 || previous != null && (time < previous.time || text == previous.text)) return
        observations.addLast(Observation(time, text))
        while (observations.size > 32 || observations.size > 2 && time - observations[1].time > 10_000L
        ) observations.removeFirst()
    }

    fun at(time: Long): String? = observations.lastOrNull { it.time <= time }?.text

    fun clear() = observations.clear()
}
