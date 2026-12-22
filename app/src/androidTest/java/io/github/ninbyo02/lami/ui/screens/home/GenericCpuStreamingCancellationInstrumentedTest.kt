package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import io.github.ninbyo02.lami.ui.text.MarkdownStreamingMode
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GenericCpuStreamingCancellationInstrumentedTest {
    @Test
    fun cpuConversationFlowStopsPromptlyAfterCancellation() = verifyCancellation { context, model, onPartial ->
        tryRunOfficialLiteRtFlowStreaming(
            prompt = prompt,
            modelPath = model.absolutePath,
            cacheDirPath = context.cacheDir.absolutePath,
            mediaPipeProbeContext = context,
            preferredBackendDryRunSetting = PreferredBackendDryRunSetting.CPU,
            markdownStreamingMode = MarkdownStreamingMode.EDGE_GALLERY_COMPAT,
            onPartial = onPartial,
        )
    }

    @Test
    fun cpuTextOnlyDirectConversationFlowStopsPromptlyAfterCancellation() = verifyCancellation { context, model, onPartial ->
        runOfficialLiteRtLmDirect(
            prompt = prompt,
            modelPath = model.absolutePath,
            cacheDirPath = context.cacheDir.absolutePath,
            mediaPipeProbeContext = context,
            preferredBackendDryRunSetting = PreferredBackendDryRunSetting.CPU,
            markdownStreamingMode = MarkdownStreamingMode.EDGE_GALLERY_COMPAT,
            startElapsedMs = SystemClock.elapsedRealtime(),
            onPartial = onPartial,
            appendTrace = { trace -> Log.d("CpuStreamingCancellation", trace) },
            createEngine = { config ->
                // The emulator can exercise the real CPU conversation without initializing a vision GPU.
                LiteRtOfficialStreamingEngine(
                    config.copy(visionBackend = null, audioBackend = null, maxNumTokens = 1024),
                )
            },
        )
    }

    private val prompt = "Pythonで短いピンボールゲームの例を作ってください。コードを含めてください。"

    private fun verifyCancellation(
        runInference: suspend (Context, File, (String) -> Unit) -> LocalOfficialFlowStreamingResult?,
    ) = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val model = File("/data/local/tmp/lami_gpu_model.litertlm")
        assumeTrue("generic LiteRT model is required for this manual device test", model.isFile)

        val firstPartial = CompletableDeferred<Unit>()
        val partialCount = AtomicInteger(0)
        val job = launch(Dispatchers.Default) {
            runInference(context, model) {
                partialCount.incrementAndGet()
                if (!firstPartial.isCompleted) firstPartial.complete(Unit)
            }
        }
        job.invokeOnCompletion { failure ->
            if (!firstPartial.isCompleted) {
                firstPartial.completeExceptionally(failure ?: AssertionError("Generation ended before the first partial"))
            }
        }

        withTimeout(120_000L) { firstPartial.await() }
        val cancelStartedAt = SystemClock.elapsedRealtime()
        job.cancelAndJoin()
        val cancelDurationMs = SystemClock.elapsedRealtime() - cancelStartedAt
        val countAfterJoin = partialCount.get()
        delay(1_500L)

        Log.i("CpuStreamingCancellation", "cancelDurationMs=$cancelDurationMs partialsAtJoin=$countAfterJoin partialsAfterDelay=${partialCount.get()}")
        assertTrue("cancel should close Conversation/Engine promptly, took ${cancelDurationMs}ms", cancelDurationMs < 5_000L)
        assertEquals("no native chunks may arrive after cancelAndJoin", countAfterJoin, partialCount.get())
    }
}
