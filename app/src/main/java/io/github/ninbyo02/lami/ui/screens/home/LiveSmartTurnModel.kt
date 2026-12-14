package io.github.ninbyo02.lami.ui.screens.home

import android.content.res.AssetManager
import android.os.SystemClock
import android.util.Log
import androidx.annotation.Keep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** One CPU-based ONNX session, used only from the comparison worker. */
@Keep
internal class LiveSmartTurnModel(assets: AssetManager) : AutoCloseable {
    private var handle = 0L

    init {
        System.loadLibrary("lami_smart_turn")
        handle = nativeOpen(assets)
        check(handle != 0L)
    }

    fun predict(pcm: ByteArray): Float = nativePredict(handle, pcm)

    override fun close() {
        val opened = handle
        handle = 0
        if (opened != 0L) nativeClose(opened)
    }

    private external fun nativeOpen(assets: AssetManager): Long
    private external fun nativePredict(handle: Long, pcm: ByteArray): Float
    private external fun nativeClose(handle: Long)
}

internal class LiveTurnComparison(
    assets: AssetManager,
    scope: CoroutineScope,
) : AutoCloseable {
    private data class Sample(val pcm: ByteArray, val accept: (LiveTurnPrediction) -> Unit)

    private val pending = Channel<Sample>(Channel.CONFLATED, onUndeliveredElement = { it.pcm.fill(0) })
    private val state = MutableStateFlow(LiveTurnComparisonSnapshot())
    val snapshot = state.asStateFlow()
    private val worker = scope.launch(Dispatchers.Default) {
        try {
            LiveSmartTurnModel(assets).use { model ->
                for (sample in pending) {
                    val score = try {
                        model.predict(sample.pcm)
                    } finally {
                        sample.pcm.fill(0)
                    }
                    if (score in 0f..1f) {
                        val prediction = LiveTurnPrediction(score, SystemClock.elapsedRealtime())
                        withContext(Dispatchers.Main.immediate) { sample.accept(prediction) }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LinkageError) {
            unavailable()
        } catch (_: Exception) {
            unavailable()
        } finally {
            pending.cancel()
        }
    }

    fun capture(): LiveTurnComparisonCapture? {
        if (state.value.unavailable) return null
        return LiveTurnComparisonCapture(
            request = { pcm, accept ->
                if (pending.trySend(Sample(pcm, accept)).isFailure) pcm.fill(0)
            },
            report = ::report,
        )
    }

    private fun unavailable() {
        state.update { it.copy(unavailable = true) }
        Log.i("LamiLiveTurnComparison", "model_unavailable=1")
    }

    private fun report(observation: LiveTurnPauseObservation) {
        state.update { it.record(observation) }
        val scoreMilli = observation.probability?.let { (it * 1000).roundToInt() }
        Log.i("LamiLiveTurnComparison",
            "resumed=${if (observation.resumed) 1 else 0} legacy_ms=${observation.legacyDelayMs ?: -1} " +
                "candidate_ms=${observation.predictionDelayMs ?: -1} probability_milli=${scoreMilli ?: -1} " +
                "extra_wait_ms=${observation.extraWaitMs} shortened_by_ms=${observation.shortenedByMs}")
    }

    override fun close() {
        pending.cancel()
        worker.cancel()
    }
}
