package io.github.ninbyo02.lami.tts

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** The selected GenieX NPU request for this live reply, shared with its PCM worker. */
internal class LiveConversationGenieXNpu(
    private val useCpuForSecondShortPhrase: Boolean = false,
) : AbstractCoroutineContextElement(Key) {
    private val active = AtomicBoolean()
    private val openingCpu = AtomicBoolean()
    private val secondPhraseCpu = AtomicBoolean()
    val isActive: Boolean get() = active.get()
    val cpuOpeningSelected: Boolean get() = openingCpu.get()
    val cpuSecondPhraseSelected: Boolean get() = secondPhraseCpu.get()

    fun selectCpuForShortPhrase(index: Int): Boolean {
        if (!active.get()) return false
        val selection = when (index) {
            0 -> openingCpu
            1 -> secondPhraseCpu.takeIf { useCpuForSecondShortPhrase }
            else -> null
        }
        selection?.set(true)
        return selection != null
    }

    suspend fun <T> duringRequest(generate: suspend () -> T): T {
        check(active.compareAndSet(false, true))
        return try {
            generate()
        } finally {
            active.set(false)
        }
    }

    companion object Key : CoroutineContext.Key<LiveConversationGenieXNpu>
}
