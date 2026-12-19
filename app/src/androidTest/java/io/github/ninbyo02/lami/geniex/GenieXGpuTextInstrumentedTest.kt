package io.github.ninbyo02.lami.geniex

import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.tts.QwenBenchmarkForeground
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Exercises the actual client and isolated GenieX service with the registered Bolt model. */
class GenieXGpuTextInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun reusesAndRecoversGpuText() = runBlocking<Unit> {
        assumeTrue("Pass -e genieXGpuText true", InstrumentationRegistry.getArguments().getString("genieXGpuText") == "true")
        val context = instrumentation.targetContext
        check(Log.isLoggable("LamiLiveTiming", Log.DEBUG))
        val model = context.filesDir.resolve("local_models/geniex/${GenieXModelPair.BOLT.modelSha256}.gguf")
        val usable = withContext(Dispatchers.IO) { GgufModelPolicy.requireUsableModel(model, ComputeTarget.NPU) }
        val route = GenieXRoute(GenieXModel("Bolt", model.path, usable), ComputeTarget.GPU)
        val capabilities = withContext(Dispatchers.IO) { readGenieXDeviceCapabilities(context) }
        check(route.usesGpuTextProfile && capabilities.gpu && capabilities.npu)
        val client = GenieXClient(context.applicationContext)
        val serviceProcess = "${context.packageName}:geniex"
        val rows = JSONArray()
        val began = SystemClock.elapsedRealtime()
        val report = context.filesDir.resolve("diagnostics/geniex-gpu-text/$began/report.json")
        check(report.parentFile?.mkdirs() == true)
        fun record(row: JSONObject) {
            rows.put(row)
            report.writeText(rows.toString(2))
            status("geniex_gpu_text_case", row)
        }
        status("geniex_gpu_text_report", JSONObject().put("path", report.absolutePath))

        QwenBenchmarkForeground.withSharedForeground(context) { foreground ->
            withTimeout(240_000) {
                suspend fun shortReply(label: String, marker: String, target: ComputeTarget = ComputeTarget.GPU): Long {
                    foreground.requireVisible()
                    val started = SystemClock.elapsedRealtime()
                    var id = 0L
                    var first = 0L
                    val reply = client.generateReplyTraced(route, echo(marker), { id = it }) {
                        if (first == 0L) first = SystemClock.elapsedRealtime()
                    }
                    check(reply.compute == target && first > 0 && marker in reply.text) {
                        "$label returned ${reply.compute}, expected $target and $marker"
                    }
                    record(JSONObject().put("case", label).put("request_id", id).put("compute", target.name)
                        .put("ttft_ms", first - started).put("elapsed_ms", SystemClock.elapsedRealtime() - started)
                        .put("output_tokens", reply.completion?.outputTokens))
                    return id
                }

                foreground.showProgress("常駐と中断直後の再送", title = "GenieX GPU 検証", estimatedDuration = "")
                val prewarmStarted = SystemClock.elapsedRealtime()
                val lease = withContext(Dispatchers.Main.immediate) { client.bindResidentText(route) }
                try {
                    awaitTrace("GPU prewarm", timeoutMs = 90_000) { log ->
                        PREPARED.findAll(log).any { it.groupValues[1].toLong() >= began }
                    }
                    record(JSONObject().put("case", "prewarm").put("elapsed_ms", SystemClock.elapsedRealtime() - prewarmStarted))
                    val first = shortReply("prepared", "A731")
                    awaitStage(first, "geniex_session_prepared_used")
                    for (index in 1..6) {
                        val id = shortReply("reused_$index", "B${864 + index}")
                        awaitStage(id, "geniex_session_reused")
                    }

                    repeat(3) { index ->
                        val started = CompletableDeferred<Long>()
                        var request = 0L
                        var chunks = 0
                        val pending = async {
                            client.generateReplyTraced(route, longTurn, { request = it }) {
                                if (++chunks == 5) started.complete(request)
                            }
                        }
                        val cancelled = withTimeout(25_000) { started.await() }
                        check(pending.isActive)
                        val stopped = SystemClock.elapsedRealtime()
                        pending.cancelAndJoin()
                        val clientStopMs = SystemClock.elapsedRealtime() - stopped
                        val next = shortReply("after_stop_${index + 1}", "C${531 + index}")
                        awaitStage(cancelled, "geniex_session_cancel_retained")
                        awaitStage(next, "geniex_session_reused")
                        record(JSONObject().put("case", "cancelled_${index + 1}").put("request_id", cancelled)
                            .put("client_stop_ms", clientStopMs).put("next_request_id", next))
                    }

                    foreground.showProgress("メモリ解放後の再読み込み", title = "GenieX GPU 検証", estimatedDuration = "")
                    val idle = shortReply("before_trim", "M412")
                    awaitStage(idle, "geniex_session_retained")
                    val trim = shell("am send-trim-memory $serviceProcess RUNNING_CRITICAL")
                    check("Error" !in trim) { trim }
                    awaitStage(idle, "geniex_session_released")
                    val loadedAgain = shortReply("after_trim", "M413")
                    awaitStage(loadedAgain, "geniex_session_open_start")
                } finally {
                    lease.close()
                }

                foreground.showProgress("応答前と応答中の推論プロセス終了", title = "GenieX GPU 検証", estimatedDuration = "")
                val requests = mutableListOf<Long>()
                val startRequest = CompletableDeferred<Long>()
                var prefallbackChunks = 0
                val beforeToken = async {
                    client.generateReplyTraced(route, echo("R817"), { id ->
                        requests += id
                        startRequest.complete(id)
                    }) { if (requests.size == 1) prefallbackChunks++ }
                }
                val failed = startRequest.await()
                awaitStage(failed, "geniex_session_open_start")
                killInferenceProcess(serviceProcess)
                val fallback = beforeToken.await()
                check(prefallbackChunks == 0 && requests.size == 2 && fallback.compute == ComputeTarget.NPU && "R817" in fallback.text)
                record(JSONObject().put("case", "recovered_before_output").put("request_ids", JSONArray(requests))
                    .put("compute", checkNotNull(fallback.compute).name).put("gpu_chunks", prefallbackChunks))

                val emitted = CompletableDeferred<Unit>()
                var submitted = 0
                val duringOutput = async {
                    try {
                        client.generateReplyTraced(route, longTurn, { submitted++ }) { emitted.complete(Unit) }
                        null
                    } catch (failure: IOException) {
                        failure
                    }
                }
                withTimeout(45_000) { emitted.await() }
                killInferenceProcess(serviceProcess)
                check(duringOutput.await() is IOException && submitted == 1) { "Partial output must not be replayed" }
                record(JSONObject().put("case", "no_replay_after_output").put("submitted_requests", submitted))
                val recovered = shortReply("gpu_after_service_restart", "D713")
                awaitStage(recovered, "geniex_session_open_start")
                foreground.requireVisible()
            }
        }
    }

    @Test fun liveAudioOnlyReconnectsBeforeOutputAndAcceptsLaterTurns() = runBlocking<Unit> {
        assumeTrue("Pass -e genieXLiveRecovery true", InstrumentationRegistry.getArguments().getString("genieXLiveRecovery") == "true")
        val context = instrumentation.targetContext
        check(Log.isLoggable("LamiLiveTiming", Log.DEBUG))
        val model = context.filesDir.resolve("local_models/geniex/${GenieXModelPair.BOLT.modelSha256}.gguf")
        val usable = withContext(Dispatchers.IO) { GgufModelPolicy.requireUsableModel(model, ComputeTarget.NPU) }
        val route = GenieXRoute(GenieXModel("Bolt", model.path, usable), ComputeTarget.NPU)
        val client = GenieXClient(context.applicationContext)
        val serviceProcess = "${context.packageName}:geniex"

        QwenBenchmarkForeground.withSharedForeground(context) {
            withTimeout(120_000) {
                val submitted = mutableListOf<Long>()
                val firstRequest = CompletableDeferred<Long>()
                var firstAttemptTokens = 0
                val pending = async {
                    client.generateLiveReplyTraced(route, echo("R821"), { request ->
                        submitted += request
                        firstRequest.complete(request)
                    }) { if (submitted.size == 1) firstAttemptTokens++ }
                }
                awaitStage(firstRequest.await(), "geniex_session_open_start")
                killInferenceProcess(serviceProcess)
                val reply = pending.await()
                check(firstAttemptTokens == 0 && submitted.size == 2 && reply.compute == ComputeTarget.NPU && "R821" in reply.text)

                val emitted = CompletableDeferred<Unit>()
                var partialAttempts = 0
                val interrupted = async {
                    try {
                        client.generateLiveReplyTraced(route, longTurn, { partialAttempts++ }) { emitted.complete(Unit) }
                        null
                    } catch (failure: IOException) {
                        failure
                    }
                }
                emitted.await()
                killInferenceProcess(serviceProcess)
                check(interrupted.await() is IOException && partialAttempts == 1)

                val next = client.generateLiveReplyTraced(route, echo("R822"), {}, onToken = {})
                check(next.compute == ComputeTarget.NPU && "R822" in next.text)
            }
        }
    }

    private suspend fun awaitStage(id: Long, stage: String) = awaitTrace("$id $stage") { "$stage request_id=$id " in it }

    private suspend fun awaitTrace(label: String, timeoutMs: Long = 25_000, predicate: (String) -> Boolean) {
        val seen = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            while (!predicate(shell("logcat -d -v brief -s LamiLiveTiming:D"))) delay(40)
            true
        }
        check(seen == true) { "Missing service trace for $label" }
    }

    private suspend fun killInferenceProcess(process: String) {
        val pid = shell("pidof $process").trim().toInt()
        check(pid > 1 && pid != Process.myPid())
        Process.killProcess(pid)
    }

    private suspend fun shell(command: String): String = withContext(Dispatchers.IO) {
        val fd = instrumentation.uiAutomation.executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText() }
    }

    private fun status(key: String, row: JSONObject) = instrumentation.sendStatus(0, Bundle().apply {
        putString(key, row.toString())
    })

    companion object {
        private val PREPARED = Regex("geniex_text_session_prepared request_id=\\d+ elapsed_ms=(\\d+)")
        private fun echo(marker: String) = listOf(GenieXTurn("user", "次の文字列だけを出力してください。説明や引用符は不要です。 $marker"))
        private val longTurn = listOf(GenieXTurn("user", "朝の散歩の楽しみを、短い日本語で二十文使って詳しく説明してください。"))
    }
}
