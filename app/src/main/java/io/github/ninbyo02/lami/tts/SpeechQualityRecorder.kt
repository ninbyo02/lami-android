package io.github.ninbyo02.lami.tts

import android.os.Process
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/** Spools every phrase off the playback path. Only a bounded amount of PCM stays in memory. */
internal class SpeechQualityRecorder(
    private val store: SpeechQualityStore,
    private val onSaved: () -> Unit = {},
    private val onFailure: () -> Unit = {},
    private val maxBufferedFrames: Int = 2_000_000,
    private val isCurrent: (Long) -> Boolean = { true },
) : AutoCloseable {
    private sealed interface Entry {
        data class Part(val task: SpeechQualityTask, val pcm: ChatReplyPcm?, val generation: Long) : Entry
        data class Seal(val captureId: String, val valid: Boolean, val generation: Long) : Entry
        data class Flush(val result: CompletableDeferred<Unit>) : Entry
    }
    private val pending = ConcurrentLinkedQueue<Entry>()
    private val frames = AtomicInteger()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val worker = Executors.newSingleThreadExecutor { work ->
        Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); work.run() }, "SpeechQualityRecord")
            .apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + worker)

    init {
        scope.launch {
            recover()
            for (ignored in wake) drain()
        }
    }

    private fun recover() {
        runCatching { store.discardUnfinishedCaptures() }.onFailure { onFailure() }
    }

    // Keep synchronous persistence outside the coroutine state machine.
    private fun drain() {
        while (true) {
            val entry = pending.poll() ?: break
            try {
                when (entry) {
                    is Entry.Part -> if (isCurrent(entry.generation)) store.recordPart(entry.task, entry.pcm, entry.generation)
                    is Entry.Seal -> store.finishCapture(entry.captureId, entry.valid, entry.generation)
                    is Entry.Flush -> entry.result.complete(Unit)
                }
            } catch (failure: Exception) {
                android.util.Log.w("LamiSpeechQuality", "record_failed", failure)
                runCatching { store.update { it.notRecorded++; it.lastError = "記録できなかった発話区間があります。" } }
                onFailure()
                if (entry is Entry.Flush) entry.result.completeExceptionally(failure)
            } finally {
                if (entry is Entry.Part) entry.pcm?.let { frames.addAndGet(-it.size) }
            }
        }
        runCatching(onSaved).onFailure { onFailure() }
    }

    private fun reserve(pcm: ChatReplyPcm): Boolean {
        if (pcm.size > SpeechQualityPolicy.MAX_CLIP_FRAMES) return false
        while (true) {
            val current = frames.get()
            if (pcm.size > maxBufferedFrames - current) return false
            if (frames.compareAndSet(current, current + pcm.size)) return true
        }
    }

    private fun submit(entry: Entry) { pending.add(entry); wake.trySend(Unit) }

    fun capture(snapshot: SpeechQualitySnapshot, generation: Long?, onFinished: (Boolean) -> Unit = {}): SpeechQualityCapture {
        if (generation == null) return SpeechQualityCapture(snapshot, collect = false, onFinished = onFinished)
        val sampleKind = if (SpeechQualityRuntime.testRuntime()) "test_playback" else "live_playback"
        lateinit var capture: SpeechQualityCapture
        capture = SpeechQualityCapture(snapshot, collect = true,
            onPart = { part ->
                val retained = part.pcm?.let(::reserve) == true
                val manual = snapshot.rules.any { it.id in part.ruleIds.orEmpty().ifEmpty { listOfNotNull(part.ruleId) } && it.origin == "user" }
                val key = speechQualityHash(snapshot.fingerprint + part.context)
                val task = SpeechQualityTask(key, snapshot.fingerprint, part.source, part.nativeText, part.steps, part.cpu,
                    if (manual) "manual" else null, if (retained) "$key.pcm" else null,
                    part.context, System.currentTimeMillis(), part.ruleId, captureId = capture.id, confirmed = false,
                    evidenceFingerprint = snapshot.fingerprint, speechSpeed = part.speechSpeed, voiceSeed = part.voiceSeed,
                    appliedRuleIds = part.ruleIds, sampleKind = sampleKind, comparisonProfile = part.comparisonProfile,
                    generalizedRuleIds = part.generalizedRuleIds, originalContext = part.originalContext,
                    audioUnavailable = if (retained) null else if (part.pcm == null || part.pcm.size > SpeechQualityPolicy.MAX_CLIP_FRAMES) "length" else "memory")
                submit(Entry.Part(task, part.pcm.takeIf { retained }, generation))
            },
            collectionAllowed = { isCurrent(generation) },
            onFinished = { valid -> submit(Entry.Seal(capture.id, valid, generation)); onFinished(valid) })
        return capture
    }

    suspend fun flush() { CompletableDeferred<Unit>().also { submit(Entry.Flush(it)) }.await() }
    internal fun bufferedFrames(): Int = frames.get()
    override fun close() { scope.cancel(); worker.close() }
}
