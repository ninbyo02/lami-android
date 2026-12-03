package io.github.ninbyo02.lami.ui.screens.home

import java.io.Closeable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A brief app switch keeps one binding; expiry and disposal release it without Compose frames. */
internal class GenieXTextResidency(
    private val scope: CoroutineScope,
    private val backgroundGraceMillis: Long = 30_000L,
    private val open: () -> Closeable,
) : Closeable {
    private var held: Closeable? = null
    private var releaseJob: Job? = null
    private var disposed = false

    fun started() {
        if (disposed) return
        releaseJob?.cancel()
        releaseJob = null
        if (held == null) held = open()
    }

    fun stopped() {
        if (disposed || held == null) return
        releaseJob?.cancel()
        releaseJob = scope.launch {
            delay(backgroundGraceMillis)
            release()
        }
    }

    private fun release() {
        val previous = held
        held = null
        previous?.close()
    }

    override fun close() {
        if (disposed) return
        disposed = true
        releaseJob?.cancel()
        releaseJob = null
        release()
    }
}
