package io.github.ninbyo02.lami.tts

import java.util.ArrayDeque

internal data class TtsQueueEntry(val text: String, val onPlayback: ((Boolean) -> Unit)? = null)

/**
 * Keeps one utterance ahead in the platform synthesis queue while speech plays.
 * All calls must be serialized by the owner. IDs, rather than playback state,
 * distinguish pending speech from late callbacks after a stop or replacement.
 */
internal class TtsPlaybackQueue(
    private val submit: (text: String, flush: Boolean, utteranceId: String) -> Boolean,
    private val onBusyChanged: (Boolean) -> Unit,
    private val maxInFlight: Int = 2,
    private val prepare: (text: String, flush: Boolean) -> List<String> = { text, _ -> listOf(text) },
) {
    private val pending = ArrayDeque<TtsQueueEntry>()
    private var prepared = emptyList<TtsQueueEntry>().iterator()
    private val inFlight = mutableSetOf<String>()
    private val observed = mutableMapOf<String, (Boolean) -> Unit>()
    private var ready = false
    private var generation = 0L
    private var sequence = 0L
    private var flushNext = true
    private var draining = false
    private var lastBusy = false

    init {
        require(maxInFlight > 0)
    }

    val isBusy: Boolean get() = pending.isNotEmpty() || prepared.hasNext() || inFlight.isNotEmpty()

    fun enqueue(text: String, replace: Boolean = false) = enqueue(listOf(TtsQueueEntry(text)), replace)

    fun enqueue(entries: List<TtsQueueEntry>, replace: Boolean) {
        if (replace) clear()
        pending.addAll(entries)
        drain()
        publishBusy()
    }

    fun setReady(ready: Boolean) {
        this.ready = ready
        drain()
        publishBusy()
    }

    fun onStart(utteranceId: String): Boolean = utteranceId in inFlight

    fun onPresented(utteranceId: String) {
        observed[utteranceId]?.invoke(true)
    }

    fun onFinished(utteranceId: String): Boolean {
        if (!inFlight.remove(utteranceId)) return false
        observed.remove(utteranceId)?.invoke(false)
        drain()
        publishBusy()
        return true
    }

    fun stop() {
        clear()
        publishBusy()
    }

    private fun clear() {
        generation += 1
        pending.clear()
        prepared = emptyList<TtsQueueEntry>().iterator()
        inFlight.clear()
        observed.clear()
        flushNext = true
    }

    private fun drain() {
        if (draining) return
        draining = true
        try {
            while (ready && inFlight.size < maxInFlight) {
                if (!prepared.hasNext()) {
                    val source = pending.pollFirst() ?: break
                    prepared = prepare(source.text, flushNext).map { source.copy(text = it) }.iterator()
                    continue
                }
                val entry = prepared.next()
                val id = "lami-tts-$generation-${++sequence}"
                val flush = flushNext
                inFlight.add(id)
                entry.onPlayback?.let { observed[id] = it }
                // Set before submitting in case a synchronous callback reenters.
                flushNext = false
                if (!submit(entry.text, flush, id)) {
                    inFlight.remove(id)
                    observed.remove(id)
                    // A rejected flush must still replace old platform speech on retry.
                    if (flush) flushNext = true
                }
            }
        } finally {
            draining = false
        }
        if (!isBusy) flushNext = true
    }

    private fun publishBusy() {
        val busy = isBusy
        if (lastBusy == busy) return
        lastBusy = busy
        onBusyChanged(busy)
    }
}
