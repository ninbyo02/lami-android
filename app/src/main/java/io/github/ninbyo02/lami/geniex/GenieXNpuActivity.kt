package io.github.ninbyo02.lami.geniex

import java.util.concurrent.atomic.AtomicInteger

/** Tracks active client requests so speech can avoid a busy GenieX NPU. */
internal class GenieXNpuActivityTracker {
    private val requests = AtomicInteger()
    val active: Boolean get() = requests.get() > 0

    suspend fun <T> during(target: ComputeTarget, block: suspend () -> T): T {
        val priority = io.github.ninbyo02.lami.tts.SpeechQualityRuntime.prioritize()
        try {
            if (target != ComputeTarget.NPU) return block()
            requests.incrementAndGet()
            return try { block() } finally { requests.decrementAndGet() }
        } finally { priority?.close() }
    }
}

internal val genieXNpuActivity = GenieXNpuActivityTracker()
