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
import java.io.Closeable
import java.io.File
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class LayaDecision { LOCAL_LLM, SERVER_LLM, DEVICE_ACTION, TOOL, ASK_USER }

internal enum class LayaTrialMode { OFF, OBSERVE, LIGHTING }

internal enum class LayaWeatherTrialMode { OFF, OBSERVE, WEATHER }

internal object LayaChatTrial {
    private val requestIds = AtomicLong(SystemClock.elapsedRealtimeNanos())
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
    fun retainWeatherRuntime(context: Context): Closeable? {
        if (!canRetainWeatherRuntime(context) || !hasPackagedNativeLibraries(context)) return null
        return retainRuntime(context, RETAIN_WEATHER_RUNTIME)
    }

    /** Keep one binding for the foreground live conversation; never opens a graph by itself. */
    @MainThread
    fun retainRouterRuntime(context: Context): Closeable? {
        if (mode(context) == LayaTrialMode.OFF || !hasPackagedNativeLibraries(context)) return null
        return retainRuntime(context, RETAIN_ROUTER_RUNTIME)
    }

    @MainThread
    fun retainWakeReplyRuntime(context: Context): Closeable? =
        if (canUseWakeReply(context)) retainRuntime(context, RETAIN_WAKE_REPLY_RUNTIME) else null

    suspend fun prewarmWakeReplyRouter(context: Context) {
        withContext(Dispatchers.Main.immediate) {
            if (!canUseWakeReply(context)) return@withContext
            val deadline = SystemClock.elapsedRealtime() + ROUTER_TIMEOUT_MS
            withTimeoutOrNull(ROUTER_TIMEOUT_MS) { requestDecision(context, WAKE_WORD_ONLY, PREPARE_WAKE_REPLY, deadline) }
        }
    }

    suspend fun chooseWakeReply(context: Context, command: String?): LayaWakeReply? = withContext(Dispatchers.Main.immediate) {
        val request = layaWakeReplyInput(command) ?: return@withContext null
        if (!canUseWakeReply(context)) return@withContext null
        val deadline = SystemClock.elapsedRealtime() + WAKE_REPLY_TIMEOUT_MS
        withTimeoutOrNull(WAKE_REPLY_TIMEOUT_MS) {
            requestDecision(context, request, CLASSIFY_WAKE_REPLY, deadline)?.let(LayaWakeReply.entries::getOrNull)
        }
    }

    private fun canUseWakeReply(context: Context): Boolean {
        if (mode(context) == LayaTrialMode.OFF || !hasPackagedNativeLibraries(context)) return false
        val root = File(context.filesDir, "laya")
        val bundle = File(root, ROUTER_BUNDLE)
        return File(root, "tokenizer.json").isFile && File(bundle, "router.bin").isFile &&
            File(bundle, "runtime").isDirectory
    }

    private fun retainRuntime(context: Context, action: String): Closeable? {
        val app = context.applicationContext
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) = Unit
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        val intent = Intent(app, LayaDecisionService::class.java).setAction(action)
        if (!runCatching { app.bindService(intent, connection, Context.BIND_AUTO_CREATE) }.getOrDefault(false)) return null
        val released = AtomicBoolean()
        return Closeable {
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
        if (request.isBlank() || request.length > MAX_REQUEST_LENGTH || mode(context) == LayaTrialMode.OFF ||
            !hasPackagedNativeLibraries(context)) return@withContext null
        val deadline = SystemClock.elapsedRealtime() + ROUTER_TIMEOUT_MS
        withTimeoutOrNull(ROUTER_TIMEOUT_MS) { requestDecision(context, request, CLASSIFY, deadline)?.let(LayaDecision.entries::getOrNull) }
    }

    /** A separate question defines appliance remote controls, without changing general routing or weather. */
    suspend fun classifyAppliance(context: Context, request: String): LayaDecision? = withContext(Dispatchers.Main.immediate) {
        if (request.isBlank() || request.length > MAX_REQUEST_LENGTH || mode(context) == LayaTrialMode.OFF ||
            !hasPackagedNativeLibraries(context)) return@withContext null
        val deadline = SystemClock.elapsedRealtime() + ROUTER_TIMEOUT_MS
        withTimeoutOrNull(ROUTER_TIMEOUT_MS) { requestDecision(context, request, CLASSIFY_APPLIANCE, deadline)?.let(LayaDecision.entries::getOrNull) }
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
            val requestId = requestIds.incrementAndGet()
            var target: Messenger? = null
            lateinit var connection: ServiceConnection
            fun finish(value: Int?, outcome: String) {
                if (finished) return
                finished = true
                if (outcome == "cancelled") runCatching {
                    target?.send(Message.obtain(null, CANCEL_REQUEST).apply {
                        data = Bundle().apply { putLong(REQUEST_ID, requestId) }
                    })
                }
                if (bound) app.unbindService(connection)
                if (kind == CLASSIFY_WEATHER || kind == CLASSIFY_APPLIANCE) {
                    val bindMs = boundAt?.minus(startedAt) ?: -1
                    val totalMs = SystemClock.elapsedRealtime() - startedAt
                    Log.i(if (kind == CLASSIFY_WEATHER) "LayaWeatherTiming" else "LayaRouterTiming",
                        "outcome=$outcome request_id=$requestId kind=$kind bind_ms=$bindMs round_trip_ms=$totalMs")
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
                        val service = Messenger(binder)
                        target = service
                        service.send(Message.obtain(null, kind).apply {
                            replyTo = receiver
                            data = Bundle().apply {
                                putString(REQUEST, request)
                                putLong(DEADLINE, deadline)
                                putLong(REQUEST_ID, requestId)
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
    private val pendingRequests = LayaPendingRequests()
    @Volatile private var retainRouterRuntime = false
    @Volatile private var retainWakeReplyRuntime = false
    @Volatile private var retainWeatherRuntime = false
    @Volatile private var destroyed = false
    // Only the worker opens, executes, expires or closes these native handles.
    private var warmWeather: RetainedWeatherRuntime? = null
    private var weatherExpiry: ScheduledFuture<*>? = null
    private val routerCache = LayaRuntimeCache<List<Triple<String, Long, Long>>, RouterResources>(
        SystemClock::elapsedRealtime, ROUTER_IDLE_MS)
    private var routerExpiry: ScheduledFuture<*>? = null
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        if (message.what == CANCEL_REQUEST) {
            pendingRequests.cancel(message.data.getLong(REQUEST_ID))
            return@Handler true
        }
        val reply = message.replyTo
        val request = message.data.getString(REQUEST)
        val kind = message.what
        val supported = kind in CLASSIFY..CLASSIFY_APPLIANCE || kind == CLASSIFY_WAKE_REPLY || kind == PREPARE_WAKE_REPLY
        if (destroyed || !supported || reply == null || request.isNullOrBlank() ||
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
        val requestId = message.data.getLong(REQUEST_ID)
        val ticket = pendingRequests.admit(requestId, deadline)
        if (ticket == null) {
            if (weather) weatherRunning.set(false)
            sendResult(reply, kind, null)
            return@Handler true
        }
        val receivedAt = SystemClock.elapsedRealtime()
        worker.execute {
            try {
                val queueMs = SystemClock.elapsedRealtime() - receivedAt
                val timing = if (weather) WeatherStageTimes() else null
                val routerTiming = if (weather) null else RouterStageTimes()
                fun isCurrent() = !destroyed && ticket.isCurrent(SystemClock.elapsedRealtime())
                val decision = runCatching {
                    when {
                        !isCurrent() -> null
                        kind == PREPARE_WAKE_REPLY -> {
                            if (retainWakeReplyRuntime && warmWeather == null) {
                                useRouter(checkNotNull(routerTiming), ::isCurrent, allowColdStart = true) { 0 }
                            } else null
                        }
                        kind == CLASSIFY_WAKE_REPLY -> {
                            val logits = runModel(request, layaWakeReplyPrompt, checkNotNull(routerTiming),
                                ::isCurrent, allowColdStart = false)
                            selectLayaWakeReply(request, logits)?.ordinal
                        }
                        timing != null -> {
                            closeWarmRouter("weather_route")
                            classifyWeatherRequest(request, timing)?.let { if (it) 1 else 0 }
                        }
                        else -> {
                            closeWarmWeather("legacy_route")
                            classifyRequest(request, if (kind == CLASSIFY_APPLIANCE) layaAppliancePrompt else layaRouteV2Prompt,
                                checkNotNull(routerTiming), ::isCurrent).ordinal
                        }
                    }
                }.onFailure {
                    if (it !is CancellationException) Log.w("LayaDecision", "Classification unavailable", it)
                }.getOrNull()
                if (timing != null) {
                    val elapsed = SystemClock.elapsedRealtime() - receivedAt
                    Log.i("LayaDecision", "weather_intent=$decision service_elapsed_ms=$elapsed queue_ms=$queueMs $timing")
                }
                routerTiming?.let {
                    Log.i("LayaRouterTiming", "request_id=$requestId kind=$kind queue_ms=$queueMs " +
                        "service_ms=${SystemClock.elapsedRealtime() - receivedAt} current=${isCurrent()} $it")
                }
                if (isCurrent()) sendResult(reply, kind, decision)
            } finally {
                pendingRequests.finish(requestId, ticket)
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
        if (intent.action == RETAIN_ROUTER_RUNTIME) {
            retainRouterRuntime = LayaChatTrial.mode(this) != LayaTrialMode.OFF
            return messenger.binder.takeIf { retainRouterRuntime }
        }
        if (intent.action == RETAIN_WAKE_REPLY_RUNTIME) {
            retainWakeReplyRuntime = LayaChatTrial.mode(this) != LayaTrialMode.OFF
            return messenger.binder.takeIf { retainWakeReplyRuntime }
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
        if (!destroyed && intent.action == RETAIN_ROUTER_RUNTIME) {
            retainRouterRuntime = false
            worker.execute { if (!retainRouterRuntime && !retainWakeReplyRuntime) closeWarmRouter("conversation_stopped") }
        }
        if (!destroyed && intent.action == RETAIN_WAKE_REPLY_RUNTIME) {
            retainWakeReplyRuntime = false
            worker.execute { if (!retainWakeReplyRuntime) closeWarmRouter("wake_reply_stopped") }
        }
        return false
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!destroyed && level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            worker.execute { closeWarmWeather("memory_pressure"); closeWarmRouter("memory_pressure") }
        }
    }

    override fun onDestroy() {
        destroyed = true
        retainWeatherRuntime = false
        retainRouterRuntime = false
        retainWakeReplyRuntime = false
        pendingRequests.close()
        worker.execute {
            closeWarmWeather("service_destroyed")
            closeWarmRouter("service_destroyed")
            worker.shutdown()
        }
        super.onDestroy()
    }

    private fun classifyRequest(request: String, prompt: LayaRoutingPrompt, timing: RouterStageTimes, isCurrent: () -> Boolean): LayaDecision {
        val logits = runModel(request, prompt, timing, isCurrent)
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

    private fun runModel(
        request: String,
        prompt: LayaRoutingPrompt,
        timing: RouterStageTimes,
        isCurrent: () -> Boolean,
        allowColdStart: Boolean = true,
    ): FloatArray = useRouter(timing, isCurrent, allowColdStart) { active ->
        val tensors = measureStage({ timing.encodeMs = it }) { active.tokenizer.encode(request, prompt) }
        if (!isCurrent()) throw CancellationException("Laya request ended")
        timing.graphStartedAt = SystemClock.elapsedRealtime()
        val logits = measureStage({ timing.graphMs = it }) { active.session.run(tensors) }
        require(logits.size == prompt.markerPositions.size && logits.all(Float::isFinite))
        logits
    }

    private fun <R> useRouter(
        timing: RouterStageTimes,
        isCurrent: () -> Boolean,
        allowColdStart: Boolean,
        block: (RouterResources) -> R,
    ): R {
        val root = File(filesDir, "laya")
        val tokenizerFile = File(root, "tokenizer.json")
        val bundle = File(root, ROUTER_BUNDLE)
        val modelFile = File(bundle, "router.bin")
        val retain = (retainRouterRuntime || retainWakeReplyRuntime) && !destroyed &&
            LayaChatTrial.mode(this) != LayaTrialMode.OFF
        val hold = retain && retainWakeReplyRuntime
        routerExpiry?.cancel(false)
        routerExpiry = null
        fun checkCurrent() { if (!isCurrent()) throw CancellationException("Laya request ended") }
        return try {
            val runtimeFiles = File(bundle, "runtime").listFiles().orEmpty()
                .filter { it.isFile && (it.name.endsWith(".so") || it.name.contains(".so.")) }.sortedBy(File::getName)
            val stamp = (listOf(tokenizerFile, modelFile) + runtimeFiles).map {
                require(it.isFile && it.length() > 0) { "Missing Laya routing asset" }
                Triple(it.canonicalPath, it.length(), it.lastModified())
            }
            routerCache.use(stamp, retain, isCurrent, open = {
                if (!allowColdStart) throw CancellationException("Wake reply runtime is not warmed")
                val tokenizer = measureStage({ timing.tokenizerOpenMs = it }) { LayaTokenizer(tokenizerFile) }
                try {
                    checkCurrent()
                    val session = measureStage({ timing.htpOpenMs = it }) {
                        LayaHtpSession.open(modelFile, File(bundle, "runtime"))
                    }
                    RouterResources(tokenizer, session)
                } catch (failure: Throwable) {
                    tokenizer.close()
                    throw failure
                }
            }, hold = hold) { active, hit ->
                timing.cache = if (!retain) "off" else if (hit) "hit" else "miss"
                block(active)
            }
        } catch (failure: Throwable) {
            closeWarmRouter("request_failed")
            throw failure
        } finally {
            if ((!retainRouterRuntime && !retainWakeReplyRuntime) || destroyed) closeWarmRouter("conversation_stopped")
            else routerCache.expire()?.let { remaining ->
                routerExpiry = worker.schedule({ closeWarmRouter("idle") }, remaining, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun closeWarmRouter(reason: String) {
        routerExpiry?.cancel(false)
        routerExpiry = null
        runCatching { routerCache.invalidate() }
            .onFailure { Log.w("LayaRouterTiming", "Runtime close failed reason=$reason", it) }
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

private class RouterResources(val tokenizer: LayaTokenizer, val session: LayaHtpSession) : AutoCloseable {
    override fun close() {
        val started = SystemClock.elapsedRealtime()
        try { session.close() } finally {
            val closedHtp = SystemClock.elapsedRealtime()
            tokenizer.close()
            Log.i("LayaRouterTiming", "runtime_released htp_close_ms=${closedHtp - started} " +
                "tokenizer_close_ms=${SystemClock.elapsedRealtime() - closedHtp}")
        }
    }
}

private class RouterStageTimes {
    var cache = "off"
    var tokenizerOpenMs = -1L
    var htpOpenMs = -1L
    var encodeMs = -1L
    var graphMs = -1L
    var graphStartedAt = -1L
    override fun toString(): String = "cache=$cache tokenizer_open_ms=$tokenizerOpenMs htp_open_ms=$htpOpenMs " +
        "encode_ms=$encodeMs graph_start_ms=$graphStartedAt graph_ms=$graphMs"
}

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
private const val CLASSIFY_APPLIANCE = 3
private const val CANCEL_REQUEST = 4
private const val CLASSIFY_WAKE_REPLY = 5
private const val PREPARE_WAKE_REPLY = 6
private const val RETAIN_WEATHER_RUNTIME = "io.github.ninbyo02.lami.RETAIN_WEATHER_RUNTIME"
private const val RETAIN_ROUTER_RUNTIME = "io.github.ninbyo02.lami.RETAIN_ROUTER_RUNTIME"
private const val RETAIN_WAKE_REPLY_RUNTIME = "io.github.ninbyo02.lami.RETAIN_WAKE_REPLY_RUNTIME"
private const val REQUEST = "request"
private const val REQUEST_ID = "request_id"
private const val DEADLINE = "deadline"
private const val MAX_REQUEST_LENGTH = 300
private const val ROUTER_BUNDLE = "qairt-2.50.40.260831"
private const val WEATHER_ROUTER_BINARY = "weather-router.bin"
private const val WEATHER_ROUTER_CONFIG = "weather-router.json"
private const val WEATHER_OBSERVATION_TIMEOUT_MS = 5_000L
private const val WEATHER_TIMEOUT_MS = 2_000L
private const val WEATHER_IDLE_SECONDS = 30L
private const val ROUTER_TIMEOUT_MS = 12_000L
private const val WAKE_REPLY_TIMEOUT_MS = 350L
private const val ROUTER_IDLE_MS = 30_000L
