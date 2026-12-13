package io.github.ninbyo02.lami.tts

import androidx.annotation.MainThread
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal val LocalLight5GpuStartupPreload = staticCompositionLocalOf<LamiLight5GpuStartupPreload?> { null }

/** Owns one startup session until the first speech request takes it or the app releases it. */
@MainThread
internal class LamiLight5GpuStartupPreload(
    private val idleRetentionMillis: Long = chatVoiceIdleRetentionMillis(LamiSupertonicGpuBundle.MODEL_ID),
) {
    private class Preparation(val job: Job) {
        val ready = CompletableDeferred<Pair<VoiceAuditionModel, LamiResidentPcmSession>?>()
        val claimed = CompletableDeferred<Unit>()
    }

    private var preparation: Preparation? = null
    private var attempted = false
    val isPending: Boolean get() = preparation?.job?.isActive == true

    suspend fun prepare(resolveModel: suspend () -> VoiceAuditionModel?): Unit = coroutineScope {
        if (attempted) return@coroutineScope
        attempted = true
        val pending = Preparation(coroutineContext.job)
        preparation = pending
        var opened: LamiResidentPcmSession? = null
        try {
            val model = resolveModel()?.takeIf {
                it.id == LamiSupertonicGpuBundle.MODEL_ID && it.unavailableReason == null
            } ?: return@coroutineScope
            val session = model.open()
            opened = session
            session.prewarm()
            coroutineContext.ensureActive()
            // The CPU model is usable here. The native GPU load may still be running.
            pending.ready.complete(model to session)
            withTimeoutOrNull(idleRetentionMillis) { pending.claimed.await() }
        } finally {
            if (preparation === pending) preparation = null
            try {
                if (!pending.claimed.isCompleted) withContext(NonCancellable) { opened?.close() }
            } finally {
                pending.ready.complete(null)
            }
        }
    }

    suspend fun claim(): Pair<VoiceAuditionModel, LamiResidentPcmSession>? {
        val pending = preparation ?: return null
        val prepared = pending.ready.await() ?: return null
        currentCoroutineContext().ensureActive()
        if (preparation !== pending || !pending.job.isActive) return null
        preparation = null
        pending.claimed.complete(Unit)
        return prepared
    }

    fun release() {
        preparation?.job?.cancel()
    }
}
