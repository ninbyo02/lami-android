package io.github.ninbyo02.lami.geniex

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import io.github.ninbyo02.lami.viewmodels.ToolProbeResult
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

internal data class GenieXTurn(
    val role: String,
    val text: String,
    val imagePath: String? = null,
    val audioPath: String? = null,
    val imagePaths: List<String> = emptyList(),
) {
    val orderedImagePaths: List<String>
        get() = imagePaths.ifEmpty { listOfNotNull(imagePath) }
}

internal fun decodeGenieXTurns(history: String): List<GenieXTurn> {
    val turns = JSONArray(history)
    return List(turns.length()) { index ->
        val turn = turns.getJSONObject(index)
        GenieXTurn(
            role = turn.getString("role"),
            text = turn.getString("text"),
            imagePath = if (turn.isNull("image")) null else turn.getString("image"),
            audioPath = if (turn.isNull("audio")) null else turn.getString("audio"),
            imagePaths = turn.optJSONArray("images")?.let { images ->
                List(images.length()) { images.getString(it) }
            }.orEmpty(),
        )
    }
}

internal fun List<GenieXTurn>.toRequestJson(): String = JSONArray().apply {
    forEach { turn ->
        val message = JSONObject()
            .put("role", turn.role)
            .put("text", turn.text)
            .put("image", turn.imagePath)
            .put("audio", turn.audioPath)
        if (turn.imagePaths.isNotEmpty()) message.put("images", JSONArray(turn.imagePaths))
        put(message)
    }
}.toString()

internal fun logGenieXTiming(requestId: Long, stage: String) {
    val tag = "LamiLiveTiming"
    if (Log.isLoggable(tag, Log.DEBUG)) {
        Log.d(tag, "$stage request_id=$requestId elapsed_ms=${SystemClock.elapsedRealtime()}")
    }
}

internal class GenieXClient(private val context: Context) {
    private data class Event(val text: String, val terminal: Boolean, val completion: GenieXCompletion? = null)
    private class ServiceDisconnected : IOException("GenieX の推論プロセスが終了しました。もう一度送信してください")
    private class GpuTextBackendFailed(message: String) : IOException(message)
    private data class TextResident(val route: GenieXRoute, val lease: ResidentVision)
    private var textResident: TextResident? = null

    fun bindResidentVision(prewarmRoute: GenieXRoute? = null): ResidentVision = ResidentVision(prewarmRoute)

    /** The foreground chat owns one prepared text model, without changing the selected route. */
    fun bindResidentText(route: GenieXRoute): Closeable {
        require(route.supportsTextResidency)
        val held = synchronized(this) {
            check(textResident == null)
            TextResident(route, ResidentVision(route, textOnly = true)).also { textResident = it }
        }
        return Closeable {
            synchronized(this) { if (textResident === held) textResident = null }
            held.lease.close()
        }
    }

    /** Keeps the inference service bound while the live dialog owns a vision model. */
    inner class ResidentVision internal constructor(
        private val prewarmRoute: GenieXRoute?,
        internal val textOnly: Boolean = false,
    ) : Closeable {
        private val appContext = context.applicationContext
        private val ownerId = SystemClock.elapsedRealtimeNanos()
        private val lock = Any()
        private val lifetime = Job()
        private var service: IGenieXService? = null
        private var canUseBinding = true
        private var closed = false
        private var gpuPreparationSubmitted = false
        private val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                synchronized(lock) {
                    if (closed) return
                    val connected = IGenieXService.Stub.asInterface(binder)
                    service = connected
                    canUseBinding = true
                    val route = prewarmRoute ?: return
                    if (textOnly) {
                        if (!route.supportsTextResidency) return
                    } else if (route.compute != ComputeTarget.NPU) return
                    val projector = if (textOnly) "" else {
                        if (!route.model.imageInputSupported) return
                        route.model.projectorFile()?.path ?: return
                    }
                    try {
                        // A driver termination can reconnect this binding. Only an explicit
                        // request may reopen a GPU model after its first preparation attempt.
                        if (route.usesGpuTextProfile) {
                            if (gpuPreparationSubmitted) return
                            gpuPreparationSubmitted = true
                        }
                        logGenieXTiming(ownerId, "geniex_prepare_submitted")
                        connected.prepareResident(ownerId, route.model.path, projector, route.compute.value)
                    } catch (_: RemoteException) {
                        bindingFailed()
                    }
                }
            }

            override fun onServiceDisconnected(name: ComponentName) = bindingFailed()
            override fun onBindingDied(name: ComponentName) = bindingFailed()
            override fun onNullBinding(name: ComponentName) = bindingFailed()
        }
        private val bound = appContext.bindService(
            Intent(appContext, GenieXService::class.java), connection, Context.BIND_AUTO_CREATE,
        )

        suspend fun generateTraced(
            route: GenieXRoute,
            turns: List<GenieXTurn>,
            onRequestSubmitted: (Long) -> Unit,
            onToken: (String) -> Unit,
        ): String = generateReplyTraced(route, turns, onRequestSubmitted, onToken = onToken).text

        suspend fun generateReplyTraced(
            route: GenieXRoute,
            turns: List<GenieXTurn>,
            onRequestSubmitted: (Long) -> Unit,
            claimRetry: (Exception) -> Boolean = { true },
            onToken: (String) -> Unit,
        ): GenieXReply = coroutineScope {
            val stop = lifetime.invokeOnCompletion { cancel() }
            try {
                generateWithRequestTracking(route, turns, onRequestSubmitted, this@ResidentVision,
                    claimRetry = claimRetry, onToken = onToken)
            } finally {
                stop.dispose()
            }
        }

        internal fun submit(connected: IGenieXService, retainVision: Boolean, start: (Long) -> Unit) = synchronized(lock) {
            if (closed) {
                if (textOnly) return@synchronized start(0L)
                throw IOException("ライブ会話を終了しました")
            }
            val heldBinder = service?.asBinder()
            if (retainVision && bound && canUseBinding &&
                (heldBinder == null || (heldBinder.isBinderAlive && heldBinder == connected.asBinder()))
            ) {
                // The request connection can become ready just before the lease connection.
                service = connected
                start(ownerId)
            } else {
                start(0L)
            }
        }

        private fun bindingFailed() {
            synchronized(lock) {
                service = null
                canUseBinding = false
            }
        }

        override fun close() {
            val connected = synchronized(lock) {
                if (closed) return
                closed = true
                service.also { service = null }
            }
            // Closing ordinary chat residency releases idle weights, while an already
            // submitted request keeps its own binding and is allowed to finish.
            if (!textOnly) lifetime.cancel()
            try {
                connected?.releaseResident(ownerId)
            } catch (_: RemoteException) {
                // A dead service already released its native allocations.
            } finally {
                if (bound) appContext.unbindService(connection)
            }
        }
    }

    suspend fun generate(
        route: GenieXRoute,
        turns: List<GenieXTurn>,
        onToken: (String) -> Unit,
    ): String = generateWithRequestTracking(route, turns, null, onToken = onToken).text

    suspend fun generateTraced(
        route: GenieXRoute,
        turns: List<GenieXTurn>,
        onRequestSubmitted: (Long) -> Unit,
        onToken: (String) -> Unit,
    ): String = generateWithRequestTracking(route, turns, onRequestSubmitted, onToken = onToken).text

    suspend fun generateReplyTraced(
        route: GenieXRoute,
        turns: List<GenieXTurn>,
        onRequestSubmitted: (Long) -> Unit,
        onToken: (String) -> Unit,
    ): GenieXReply = generateWithRequestTracking(route, turns, onRequestSubmitted, onToken = onToken)

    suspend fun generateChatReplyTraced(
        route: GenieXRoute,
        turns: List<GenieXTurn>,
        onRequestSubmitted: (Long) -> Unit,
        onToken: (String) -> Unit,
    ): GenieXReply = generateWithRequestTracking(route, turns, onRequestSubmitted, longTextReply = true, onToken = onToken)

    suspend fun generateLiveReplyTraced(
        route: GenieXRoute,
        turns: List<GenieXTurn>,
        onRequestSubmitted: (Long) -> Unit,
        claimRetry: (Exception) -> Boolean = { true },
        onToken: (String) -> Unit,
    ): GenieXReply = generateWithRequestTracking(route, turns, onRequestSubmitted, live = true,
        claimRetry = claimRetry, onToken = onToken)

    private suspend fun generateWithRequestTracking(
        route: GenieXRoute,
        turns: List<GenieXTurn>,
        onRequestSubmitted: ((Long) -> Unit)?,
        residentVision: ResidentVision? = null,
        live: Boolean = false,
        longTextReply: Boolean = false,
        claimRetry: (Exception) -> Boolean = { true },
        onToken: (String) -> Unit,
    ): GenieXReply {
        val history = turns.toRequestJson()
        val hasImages = turns.any { it.orderedImagePaths.isNotEmpty() }
        val hasAudio = turns.any { it.audioPath != null }
        val hasMedia = hasImages || hasAudio
        val maxOutputTokens = if (longTextReply && !hasMedia) GENIEX_CHAT_MAX_OUTPUT_TOKENS else GENIEX_DEFAULT_MAX_OUTPUT_TOKENS
        val resident = residentVision ?: if (hasMedia) null else synchronized(this) {
            textResident?.takeIf { it.route == route }?.lease
        }
        val retainResident = if (resident?.textOnly == true) route.supportsTextResidency && !hasMedia
            else route.compute == ComputeTarget.NPU && hasImages && !hasAudio
        var receivedToken = false
        val deliver: (String) -> Unit = {
            receivedToken = true
            onToken(it)
        }
        if (route.usesGpuTextProfile && !hasMedia) {
            return try {
                generateOnce(
                    route, history, onRequestSubmitted, resident, retainResident, maxOutputTokens,
                    textOnly = true, onToken = deliver,
                )
            } catch (failure: IOException) {
                if (receivedToken || failure !is ServiceDisconnected && failure !is GpuTextBackendFailed) throw failure
                val capabilities = withContext(Dispatchers.IO) { readGenieXDeviceCapabilities(context) }
                val fallback = when {
                    capabilities.npu && route.model.canRequestNpu -> ComputeTarget.NPU
                    capabilities.cpu -> ComputeTarget.CPU
                    else -> throw failure
                }
                if (!claimRetry(failure)) throw failure
                Log.w("LamiGenieX", "Retrying GPU text on ${fallback.name} before any response was delivered")
                generateOnce(
                    route.copy(compute = fallback), history, onRequestSubmitted,
                    maxOutputTokens = maxOutputTokens, textOnly = true, onToken = onToken,
                )
            }
        }
        return try {
            try {
                generateOnce(route, history, onRequestSubmitted, resident, retainResident, maxOutputTokens, onToken = deliver)
            } catch (disconnected: ServiceDisconnected) {
                if (receivedToken || resident == null && !live || !claimRetry(disconnected)) throw disconnected
                Log.i("LamiGenieX", "Reconnecting inference before the first response token")
                generateOnce(
                    route, history, onRequestSubmitted, resident, retainVision = false,
                    maxOutputTokens = maxOutputTokens, onToken = deliver,
                )
            }
        } catch (disconnected: ServiceDisconnected) {
            if (route.compute == ComputeTarget.NPU || !hasMedia || receivedToken) throw disconnected
            val fallback = withContext(Dispatchers.IO) {
                val capabilities = readGenieXDeviceCapabilities(context)
                when {
                    route.model.canRequestNpu && capabilities.npu -> ComputeTarget.NPU
                    route.compute == ComputeTarget.GPU && capabilities.cpu -> ComputeTarget.CPU
                    else -> null
                }
            } ?: throw disconnected
            if (!claimRetry(disconnected)) throw disconnected
            Log.i("LamiGenieX", "Retrying media generation on ${fallback.name} after ${route.compute.name} service disconnected")
            generateOnce(route.copy(compute = fallback), history, onRequestSubmitted, residentVision,
                retainVision = false, onToken = onToken)
        }
    }

    suspend fun generateOnSelectedCompute(
        route: GenieXRoute,
        turns: List<GenieXTurn>,
        maxOutputTokens: Int = GENIEX_STRUCTURED_MAX_OUTPUT_TOKENS,
    ): String = generateOnce(route, turns.toRequestJson(), maxOutputTokens = maxOutputTokens) {}.text

    suspend fun probeToolCalling(route: GenieXRoute): ToolProbeResult = try {
        withTimeoutOrNull(180_000L) {
            var result: ToolProbeResult? = null
            events { service, id, callback ->
                service.probeToolCalling(id, route.model.path, route.compute.value, callback)
            }.collect { event ->
                if (event.terminal) result = ToolProbeResult.entries.firstOrNull { it.name == event.text }
            }
            result ?: ToolProbeResult.ERROR
        } ?: ToolProbeResult.TIMEOUT
    } catch (failure: IOException) {
        Log.w("LamiGenieX", "Tool check failed", failure)
        ToolProbeResult.ERROR
    }

    private suspend fun generateOnce(
        route: GenieXRoute,
        history: String,
        onRequestSubmitted: ((Long) -> Unit)? = null,
        residentVision: ResidentVision? = null,
        retainVision: Boolean = true,
        maxOutputTokens: Int = GENIEX_DEFAULT_MAX_OUTPUT_TOKENS,
        textOnly: Boolean = false,
        onToken: (String) -> Unit,
    ): GenieXReply = genieXNpuActivity.during(route.compute) {
        var answer: GenieXReply? = null
        try {
            val timeoutMs = if (maxOutputTokens == GENIEX_CHAT_MAX_OUTPUT_TOKENS) 360_000L else 180_000L
            withTimeout(timeoutMs) {
                events(onRequestSubmitted) { service, id, callback ->
                    val projector = if (textOnly || residentVision?.textOnly == true) "" else route.model.projectorFile()?.path.orEmpty()
                    fun submit(ownerId: Long) {
                        service.generate(id, route.model.path, projector, route.compute.value, history, ownerId, maxOutputTokens, callback)
                    }
                    if (residentVision == null) submit(0L) else residentVision.submit(service, retainVision, ::submit)
                }.collect { event ->
                    if (event.terminal) answer = GenieXReply(event.text, event.completion, route.compute) else onToken(event.text)
                }
            }
        } catch (timeout: TimeoutCancellationException) {
            throw IOException("GenieX の応答がタイムアウトしました", timeout)
        }
        checkNotNull(answer) { "GenieX の応答を受け取れませんでした" }
    }

    private fun events(
        onRequestSubmitted: ((Long) -> Unit)? = null,
        start: (IGenieXService, Long, IGenieXCallback) -> Unit,
    ) = callbackFlow {
        val requestId = SystemClock.elapsedRealtimeNanos()
        if (onRequestSubmitted != null) logGenieXTiming(requestId, "geniex_request_created")
        val producer = this
        val terminal = AtomicBoolean()
        val lock = Any()
        var stopping = false
        var service: IGenieXService? = null
        val callback = object : IGenieXCallback.Stub() {
            override fun onToken(text: String) { trySend(Event(text, terminal = false)) }
            override fun onFinished(
                text: String, finishReason: String, inputTokens: Long, outputTokens: Long, decodeDurationNs: Long,
            ) {
                terminal.set(true)
                trySend(Event(text, terminal = true, completion = GenieXCompletion(
                    finishReason.takeIf(String::isNotBlank), inputTokens.takeIf { it >= 0 }, outputTokens.takeIf { it >= 0 },
                    decodeDurationNs.takeIf { it > 0 },
                )))
                close()
            }
            override fun onError(message: String, gpuTextBackendFailed: Boolean) {
                terminal.set(true)
                close(if (gpuTextBackendFailed) GpuTextBackendFailed(message) else IOException(message))
            }
        }
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                synchronized(lock) {
                    if (stopping || terminal.get() || !producer.isActive) return
                    val connected = IGenieXService.Stub.asInterface(binder)
                    try {
                        if (onRequestSubmitted != null) logGenieXTiming(requestId, "geniex_client_bound")
                        start(connected, requestId, callback)
                        service = connected
                    } catch (_: DeadObjectException) {
                        disconnect(ServiceDisconnected())
                    } catch (failure: RemoteException) {
                        disconnect(IOException("GenieX に接続できませんでした", failure))
                    } catch (failure: IOException) {
                        disconnect(failure)
                    }
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                Log.w("LamiGenieX", "Inference process disconnected")
                disconnect(ServiceDisconnected())
            }

            override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
            override fun onNullBinding(name: ComponentName) {
                disconnect(IOException("GenieX のサービスを起動できませんでした"))
            }

            private fun disconnect(failure: IOException) {
                synchronized(lock) { stopping = true }
                close(failure)
            }
        }
        onRequestSubmitted?.invoke(requestId)
        val bound = context.bindService(Intent(context, GenieXService::class.java), connection, Context.BIND_AUTO_CREATE)
        if (!bound) {
            close(IOException("GenieX のサービスを起動できませんでした"))
        }
        awaitClose {
            synchronized(lock) {
                stopping = true
                if (!terminal.get()) {
                    try {
                        service?.cancel(requestId)
                    } catch (disconnected: RemoteException) {
                        Log.d("LamiGenieX", "Inference process already disconnected", disconnected)
                    }
                }
            }
            if (bound) context.unbindService(connection)
        }
    }.buffer(Channel.UNLIMITED)
}
