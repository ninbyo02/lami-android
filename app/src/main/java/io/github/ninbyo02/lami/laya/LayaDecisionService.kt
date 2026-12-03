package io.github.ninbyo02.lami.laya

import android.app.Service
import android.content.ComponentName
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import android.util.Log
import androidx.annotation.MainThread
import io.github.ninbyo02.lami.BuildConfig
import java.io.File
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class LayaDecision { LOCAL_LLM, SERVER_LLM, DEVICE_ACTION, TOOL, ASK_USER }

internal enum class LayaTrialMode { OFF, OBSERVE, LIGHTING }

internal enum class LayaWeatherTrialMode { OFF, OBSERVE, WEATHER }

internal object LayaChatTrial {
    fun mode(context: Context): LayaTrialMode =
        when (trialMode(context, "trial-mode")) {
            "observe" -> LayaTrialMode.OBSERVE
            "lighting" -> LayaTrialMode.LIGHTING
            else -> LayaTrialMode.OFF
        }

    fun weatherMode(context: Context): LayaWeatherTrialMode =
        when (trialMode(context, "weather-trial-mode")) {
            "observe" -> LayaWeatherTrialMode.OBSERVE
            "weather" -> LayaWeatherTrialMode.WEATHER
            else -> LayaWeatherTrialMode.OFF
        }

    internal fun canRetainWeatherRuntime(context: Context): Boolean =
        weatherMode(context) != LayaWeatherTrialMode.OFF && trialMode(context, "weather-session-reuse") == "on"

    /** Hold a weather-only binding while the owning chat is foregrounded. */
    @MainThread
    fun retainWeatherRuntime(context: Context): AutoCloseable? {
        if (!canRetainWeatherRuntime(context) || !hasPackagedNativeLibraries(context)) return null
        val app = context.applicationContext
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) = Unit
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        val intent = Intent(app, LayaDecisionService::class.java).setAction(RETAIN_WEATHER_RUNTIME)
        if (!runCatching { app.bindService(intent, connection, Context.BIND_AUTO_CREATE) }.getOrDefault(false)) return null
        val released = AtomicBoolean()
        return AutoCloseable {
            if (released.compareAndSet(false, true)) app.unbindService(connection)
        }
    }

    private fun trialMode(context: Context, markerName: String): String? {
        if (!BuildConfig.DEBUG || !Build.SOC_MODEL.equals("SM8750", ignoreCase = true)) {
            return null
        }
        val marker = File(context.filesDir, "laya/$markerName")
        return runCatching {
            if (marker.length() in 1L..32L) marker.readText().trim() else null
        }.getOrNull()
    }

    fun replyModel(context: Context): File? =
        File(context.filesDir, "laya/gemma-4-E2B-it_qualcomm_sm8750.litertlm").takeIf { it.isFile && it.length() > 0 }

    fun hasPackagedNativeLibraries(context: Context): Boolean {
        val directory = context.applicationInfo.nativeLibraryDir ?: return false
        return File(directory, "liblami_laya_tokenizer.so").isFile && File(directory, "liblami_laya_htp_jni.so").isFile
    }

    /** Serialize binding and callbacks on Main; tokenization and inference run in the service. */
    suspend fun classify(context: Context, request: String): LayaDecision? = withContext(Dispatchers.Main.immediate) {
        withTimeoutOrNull(12_000) { requestDecision(context, request, CLASSIFY)?.let(LayaDecision.entries::getOrNull) }
    }

    suspend fun classifyWeather(context: Context, request: String): Boolean? = withContext(Dispatchers.Main.immediate) {
        val mode = weatherMode(context)
        if (mode == LayaWeatherTrialMode.OFF || request.isBlank() || request.length > MAX_REQUEST_LENGTH ||
            !hasPackagedNativeLibraries(context)
        ) return@withContext null
        val root = File(context.filesDir, "laya")
        val bundle = File(root, ROUTER_BUNDLE)
        if (!File(root, "tokenizer.json").isFile || !File(root, WEATHER_ROUTER_BINARY).isFile ||
            !File(root, WEATHER_ROUTER_CONFIG).isFile || !File(bundle, "runtime").isDirectory
        ) {
            return@withContext null
        }
        val timeout = if (mode == LayaWeatherTrialMode.OBSERVE) WEATHER_OBSERVATION_TIMEOUT_MS else WEATHER_TIMEOUT_MS
        val result = withTimeoutOrNull(timeout) {
            requestDecision(context, request, CLASSIFY_WEATHER, SystemClock.elapsedRealtime() + timeout)
        }
        when (result) {
            1 -> true
            0 -> false
            else -> null
        }
    }

    private suspend fun requestDecision(
        context: Context,
        request: String,
        kind: Int,
        deadline: Long = Long.MAX_VALUE,
    ): Int? =
        suspendCancellableCoroutine { continuation ->
            val app = context.applicationContext
            val startedAt = SystemClock.elapsedRealtime()
            var boundAt: Long? = null
            var bound = false
            var finished = false
            lateinit var connection: ServiceConnection
            fun finish(value: Int?, outcome: String) {
                if (finished) return
                finished = true
                if (bound) app.unbindService(connection)
                if (kind == CLASSIFY_WEATHER) {
                    val bindMs = boundAt?.minus(startedAt) ?: -1
                    val totalMs = SystemClock.elapsedRealtime() - startedAt
                    Log.i("LayaWeatherTiming", "outcome=$outcome bind_ms=$bindMs round_trip_ms=$totalMs")
                }
                if (continuation.isActive) continuation.resume(value)
            }
            val main = Handler(Looper.getMainLooper())
            val receiver = Messenger(Handler(Looper.getMainLooper()) { message ->
                if (message.what == kind) finish(message.arg1, "reply")
                true
            })
            connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    if (finished) return
                    boundAt = SystemClock.elapsedRealtime()
                    try {
                        Messenger(binder).send(Message.obtain(null, kind).apply {
                            replyTo = receiver
                            data = Bundle().apply {
                                putString(REQUEST, request)
                                putLong(DEADLINE, deadline)
                            }
                        })
                    } catch (_: Exception) {
                        finish(null, "send_failed")
                    }
                }
                override fun onServiceDisconnected(name: ComponentName) = finish(null, "service_disconnected")
                override fun onNullBinding(name: ComponentName) = finish(null, "service_unavailable")
                override fun onBindingDied(name: ComponentName) = finish(null, "binding_died")
            }
            continuation.invokeOnCancellation { main.post { finish(null, "cancelled") } }
            bound = runCatching {
                app.bindService(Intent(app, LayaDecisionService::class.java), connection, Context.BIND_AUTO_CREATE)
            }.getOrDefault(false)
            if (!bound) finish(null, "bind_failed")
        }
}

/** Debug-only Android component. Its process keeps the QAIRT loader separate from the chat LLM. */
class LayaDecisionService : Service() {
    private val worker = ScheduledThreadPoolExecutor(1).apply {
        removeOnCancelPolicy = true
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
    }
    private val weatherRunning = AtomicBoolean()
    @Volatile private var retainWeatherRuntime = false
    @Volatile private var destroyed = false
    // Only the worker opens, executes, expires or closes these native handles.
    private var warmWeather: RetainedWeatherRuntime? = null
    private var weatherExpiry: ScheduledFuture<*>? = null
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        val reply = message.replyTo
        val request = message.data.getString(REQUEST)
        val kind = message.what
        if (destroyed || kind !in CLASSIFY..CLASSIFY_WEATHER || reply == null || request.isNullOrBlank() ||
            request.length > MAX_REQUEST_LENGTH
        ) {
            return@Handler false
        }
        val weather = kind == CLASSIFY_WEATHER
        if (weather && (LayaChatTrial.weatherMode(this) == LayaWeatherTrialMode.OFF || !weatherRunning.compareAndSet(false, true))) {
            sendResult(reply, kind, null)
            return@Handler true
        }
        if (!weather && LayaChatTrial.mode(this) == LayaTrialMode.OFF) {
            sendResult(reply, kind, null)
            return@Handler true
        }
        val deadline = message.data.getLong(DEADLINE, Long.MAX_VALUE)
        val receivedAt = SystemClock.elapsedRealtime()
        worker.execute {
            try {
                val queueMs = SystemClock.elapsedRealtime() - receivedAt
                val timing = if (weather) WeatherStageTimes() else null
                val decision = runCatching {
                    when {
                        destroyed || SystemClock.elapsedRealtime() >= deadline -> null
                        timing != null -> classifyWeatherRequest(request, timing)?.let { if (it) 1 else 0 }
                        else -> {
                            closeWarmWeather("legacy_route")
                            classifyRequest(request).ordinal
                        }
                    }
                }.onFailure {
                    Log.w("LayaDecision", "Classification unavailable", it)
                }.getOrNull()
                if (timing != null) {
                    val elapsed = SystemClock.elapsedRealtime() - receivedAt
                    Log.i("LayaDecision", "weather_intent=$decision service_elapsed_ms=$elapsed queue_ms=$queueMs $timing")
                }
                sendResult(reply, kind, decision)
            } finally {
                if (weather) weatherRunning.set(false)
            }
        }
        true
    })

    override fun onBind(intent: Intent): IBinder? {
        if (destroyed) return null
        if (intent.action == RETAIN_WEATHER_RUNTIME) {
            retainWeatherRuntime = LayaChatTrial.canRetainWeatherRuntime(this)
            return messenger.binder.takeIf { retainWeatherRuntime }
        }
        return messenger.binder.takeIf {
            LayaChatTrial.mode(this) != LayaTrialMode.OFF || LayaChatTrial.weatherMode(this) != LayaWeatherTrialMode.OFF
        }
    }

    override fun onUnbind(intent: Intent): Boolean {
        if (!destroyed && intent.action == RETAIN_WEATHER_RUNTIME) {
            retainWeatherRuntime = false
            worker.execute { if (!retainWeatherRuntime) closeWarmWeather("chat_stopped") }
        }
        return false
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!destroyed && level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            worker.execute { closeWarmWeather("memory_pressure") }
        }
    }

    override fun onDestroy() {
        destroyed = true
        retainWeatherRuntime = false
        worker.execute {
            closeWarmWeather("service_destroyed")
            worker.shutdown()
        }
        super.onDestroy()
    }

    private fun classifyRequest(request: String): LayaDecision {
        val logits = runModel(request, layaRouteV2Prompt, File(filesDir, "laya/$ROUTER_BUNDLE/router.bin"))
        return LayaDecision.entries[logits.indices.maxBy { logits[it] }]
    }

    private fun classifyWeatherRequest(request: String, timing: WeatherStageTimes): Boolean? {
        val root = File(filesDir, "laya")
        if (retainWeatherRuntime && LayaChatTrial.canRetainWeatherRuntime(this)) {
            return classifyWithWarmWeather(root, request, timing)
        }
        closeWarmWeather("retention_disabled")
        val model = measureStage({ timing.configMs = it }) {
            LayaWeatherModel.load(File(root, WEATHER_ROUTER_CONFIG))
        }
        val tokenizer = measureStage({ timing.tokenizerOpenMs = it }) { LayaTokenizer(File(root, "tokenizer.json")) }
        val tensors = try {
            measureStage({ timing.encodeMs = it }) { tokenizer.encode(request, model.prompt) }
        } finally {
            measureStage({ timing.tokenizerCloseMs = it }, tokenizer::close)
        }
        val runtime = File(root, "$ROUTER_BUNDLE/runtime")
        val session = measureStage({ timing.htpOpenMs = it }) {
            LayaHtpSession.open(File(root, WEATHER_ROUTER_BINARY), runtime)
        }
        return try {
            val logits = measureStage({ timing.graphMs = it }) {
                session.run(tensors)
            }
            model.classify(logits)
        } finally {
            measureStage({ timing.htpCloseMs = it }, session::close)
        }
    }

    private fun classifyWithWarmWeather(root: File, request: String, timing: WeatherStageTimes): Boolean? {
        weatherExpiry?.cancel(false)
        weatherExpiry = null
        val config = File(root, WEATHER_ROUTER_CONFIG)
        val tokenizerFile = File(root, "tokenizer.json")
        val modelFile = File(root, WEATHER_ROUTER_BINARY)
        val stamp = listOf(config, tokenizerFile, modelFile).map { it.length() to it.lastModified() }
        if (warmWeather?.stamp != stamp) closeWarmWeather("model_changed")
        timing.cache = if (warmWeather == null) "miss" else "hit"
        val current = warmWeather ?: run {
            val model = measureStage({ timing.configMs = it }) { LayaWeatherModel.load(config) }
            val tokenizer = measureStage({ timing.tokenizerOpenMs = it }) { LayaTokenizer(tokenizerFile) }
            val session = try {
                measureStage({ timing.htpOpenMs = it }) {
                    LayaHtpSession.open(modelFile, File(root, "$ROUTER_BUNDLE/runtime"))
                }
            } catch (failure: Throwable) {
                runCatching { measureStage({ timing.tokenizerCloseMs = it }, tokenizer::close) }
                throw failure
            }
            RetainedWeatherRuntime(stamp, model, tokenizer, session).also { warmWeather = it }
        }
        try {
            val tensors = measureStage({ timing.encodeMs = it }) {
                current.tokenizer.encode(request, current.model.prompt)
            }
            val logits = measureStage({ timing.graphMs = it }) {
                current.session.run(tensors)
            }
            return current.model.classify(logits)
        } catch (failure: Throwable) {
            closeWarmWeather("request_failed")
            throw failure
        } finally {
            if (warmWeather != null) {
                if (retainWeatherRuntime && !destroyed) {
                    weatherExpiry = worker.schedule({ closeWarmWeather("idle") }, WEATHER_IDLE_SECONDS, TimeUnit.SECONDS)
                } else {
                    closeWarmWeather("chat_stopped")
                }
            }
        }
    }

    private fun closeWarmWeather(reason: String) {
        weatherExpiry?.cancel(false)
        weatherExpiry = null
        val current = warmWeather ?: return
        warmWeather = null
        val timing = WeatherStageTimes()
        runCatching {
            try {
                measureStage({ timing.htpCloseMs = it }, current.session::close)
            } finally {
                measureStage({ timing.tokenizerCloseMs = it }, current.tokenizer::close)
            }
        }.onFailure { Log.w("LayaDecision", "Weather runtime close failed", it) }
        Log.i("LayaDecision", "weather_cache_release=$reason htp_close_ms=${timing.htpCloseMs} " +
            "tokenizer_close_ms=${timing.tokenizerCloseMs}")
    }

    private fun runModel(request: String, prompt: LayaRoutingPrompt, modelFile: File): FloatArray {
        val root = File(filesDir, "laya")
        val tensors = LayaTokenizer(File(root, "tokenizer.json")).use { it.encode(request, prompt) }
        val bundle = File(root, ROUTER_BUNDLE)
        val logits = LayaHtpSession.open(modelFile, File(bundle, "runtime")).use {
            it.run(tensors)
        }
        require(logits.size == LayaDecision.entries.size && logits.all(Float::isFinite))
        return logits
    }

    private fun sendResult(reply: Messenger, kind: Int, decision: Int?) {
        runCatching { reply.send(Message.obtain(null, kind, decision ?: -1, 0)) }
    }
}

private fun LayaHtpSession.run(tensors: LayaInputTensors): FloatArray = run(
    tensors.inputIds, tensors.attentionMask, tensors.markerPositions,
    BooleanArray(tensors.markerMask.size) { tensors.markerMask[it].toInt() != 0 },
)

private class RetainedWeatherRuntime(
    val stamp: List<Pair<Long, Long>>,
    val model: LayaWeatherModel,
    val tokenizer: LayaTokenizer,
    val session: LayaHtpSession,
)

private class WeatherStageTimes {
    var cache = "off"
    var configMs = -1L
    var tokenizerOpenMs = -1L
    var encodeMs = -1L
    var tokenizerCloseMs = -1L
    var htpOpenMs = -1L
    var graphMs = -1L
    var htpCloseMs = -1L

    override fun toString(): String =
        "cache=$cache config_ms=$configMs tokenizer_open_ms=$tokenizerOpenMs encode_ms=$encodeMs tokenizer_close_ms=$tokenizerCloseMs " +
            "htp_open_ms=$htpOpenMs graph_ms=$graphMs htp_close_ms=$htpCloseMs"
}

private inline fun <T> measureStage(record: (Long) -> Unit, run: () -> T): T {
    val start = SystemClock.elapsedRealtime()
    return try {
        run()
    } finally {
        record(SystemClock.elapsedRealtime() - start)
    }
}

private const val CLASSIFY = 1
private const val CLASSIFY_WEATHER = 2
private const val RETAIN_WEATHER_RUNTIME = "io.github.ninbyo02.lami.RETAIN_WEATHER_RUNTIME"
private const val REQUEST = "request"
private const val DEADLINE = "deadline"
private const val MAX_REQUEST_LENGTH = 300
private const val ROUTER_BUNDLE = "qairt-2.50.40.260831"
private const val WEATHER_ROUTER_BINARY = "weather-router.bin"
private const val WEATHER_ROUTER_CONFIG = "weather-router.json"
private const val WEATHER_OBSERVATION_TIMEOUT_MS = 5_000L
private const val WEATHER_TIMEOUT_MS = 2_000L
private const val WEATHER_IDLE_SECONDS = 30L
