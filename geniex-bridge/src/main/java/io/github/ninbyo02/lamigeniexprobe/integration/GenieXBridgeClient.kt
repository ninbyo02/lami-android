package io.github.ninbyo02.lamigeniexprobe.integration

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import io.github.ninbyo02.lamigeniexprobe.ipc.IGenieXCallback
import io.github.ninbyo02.lamigeniexprobe.ipc.IGenieXEngine
import java.io.Closeable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/**
 * Native-free, persistent Binder client for the separate GenieX service.
 *
 * Keep ONE instance alive for a LAMI conversation (e.g. in the inference ViewModel).
 * A stream ending does NOT unbind the service, so its resident model remains loaded.
 * Call close() when the owner is disposed or switching away from GenieX.
 */
class GenieXBridgeClient(context: Context) : LamiTextEngine, Closeable {
    private val app = context.applicationContext
    private val connectionMutex = Mutex()
    private val stateLock = Any()
    // Connection identity, request registration, and permission to send are guarded by stateLock.
    private var connection: Connection? = null
    private var closed = false

    private val companion = ComponentName(
        "io.github.ninbyo02.lamigeniexprobe",
        "io.github.ninbyo02.lamigeniexprobe.ipc.GenieXEngineService",
    )
    private val intent = Intent().setComponent(companion)

    // Every bind has its own callbacks and request registry. Late callbacks from a retired
    // connection cannot end requests belonging to a subsequent bind.
    private inner class Connection : ServiceConnection {
        val pending = CompletableDeferred<IBinder>()
        var engine: IGenieXEngine? = null
        var needsUnbind = false
        val activeFlows = mutableMapOf<Int, ActiveFlow>()

        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (!synchronized(stateLock) { connection === this && !closed }) return
            if (name != companion || binder == null) {
                pending.completeExceptionally(IllegalStateException("Unexpected GenieX engine connection"))
                return
            }
            pending.complete(binder)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            retireConnection(this, DISCONNECTED)
        }

        override fun onBindingDied(name: ComponentName?) = onServiceDisconnected(name)

        override fun onNullBinding(name: ComponentName?) = onServiceDisconnected(name)
    }

    private class ActiveFlow(private val channel: SendChannel<LamiEngineEvent>) {
        private var finished = false
        private var needsStop = true
        private var chunks = 0

        fun onToken(text: String) {
            val limitReached = synchronized(this) {
                if (finished) return
                if (text.length > 2048 || ++chunks > 1024) {
                    finished = true
                    channel.trySend(LamiEngineEvent.Failure(
                        "STREAM_LIMIT", "GenieX exceeded the stream limit"
                    ))
                    true
                } else {
                    channel.trySend(LamiEngineEvent.Token(text))
                    false
                }
            }
            if (limitReached) channel.close()
        }

        fun finish(event: LamiEngineEvent, needsStop: Boolean = false) {
            synchronized(this) {
                if (finished) return
                finished = true
                this.needsStop = needsStop
                channel.trySend(event)
            }
            channel.close()
        }

        fun finishAndNeedsStop(): Boolean = synchronized(this) {
            finished = true
            needsStop
        }
    }

    private fun connectionFailureLocked(binding: Connection): LamiEngineEvent.Failure? = when {
        closed -> CLIENT_CLOSED
        connection !== binding -> DISCONNECTED
        else -> null
    }

    private fun checkConnectionLocked(binding: Connection) {
        check(!closed) { "GenieX client has been closed" }
        check(connection === binding) { "GenieX engine connection was lost" }
    }

    private fun retireConnection(binding: Connection, failure: LamiEngineEvent.Failure) {
        val (flows, reason) = synchronized(stateLock) {
            if (connection !== binding) return
            connection = null
            val reason = if (closed) CLIENT_CLOSED else failure
            binding.activeFlows.values.toList() to reason
        }
        binding.pending.completeExceptionally(IllegalStateException(reason.message))
        flows.forEach { it.finish(reason, needsStop = true) }
        unbindRetiredConnection(binding)
    }

    private fun unbindRetiredConnection(binding: Connection) {
        val unbind = synchronized(stateLock) {
            if (connection === binding || !binding.needsUnbind || binding.activeFlows.isNotEmpty()) {
                false
            } else {
                binding.needsUnbind = false
                true
            }
        }
        if (unbind) runCatching { app.unbindService(binding) }
    }

    private fun checkCompanionSignature() {
        val manager = app.packageManager
        val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
        val client = manager.getPackageInfo(app.packageName, flags).signingInfo
        val peer = try {
            manager.getPackageInfo(companion.packageName, flags).signingInfo
        } catch (_: PackageManager.NameNotFoundException) {
            error("GenieX Engine is not installed or is unavailable")
        }
        val trusted = client?.apkContentsSigners.orEmpty().toSet()
        val current = peer?.apkContentsSigners.orEmpty().toSet()
        // Allow the companion to rotate from LAMI's current signer. A shared older
        // signer alone is insufficient. APKs with multiple signers must match exactly.
        val rotated = trusted.size == 1 && current.size == 1 &&
            peer?.signingCertificateHistory.orEmpty().contains(trusted.single())
        if (trusted.isEmpty() || (current != trusted && !rotated)) {
            throw SecurityException("GenieX Engine must be signed by a signer trusted by LAMI")
        }
    }

    private suspend fun connect(): Connection = connectionMutex.withLock {
        var binding = synchronized(stateLock) {
            check(!closed) { "GenieX client has been closed" }
            connection
        }
        try {
            checkCompanionSignature()
            binding?.let { existing ->
                val proxy = synchronized(stateLock) { existing.engine }
                if (proxy?.asBinder()?.isBinderAlive == true) {
                    synchronized(stateLock) {
                        if (!closed && connection === existing) return@withLock existing
                    }
                }
                retireConnection(existing, DISCONNECTED)
            }

            val fresh = Connection()
            synchronized(stateLock) {
                check(!closed) { "GenieX client has been closed" }
                connection = fresh
            }
            binding = fresh
            val okay = try {
                app.bindService(intent, fresh, Context.BIND_AUTO_CREATE)
            } finally {
                // Android can register a dispatcher even when bindService fails. If close
                // retired this connection during binding, release it as soon as binding returns.
                synchronized(stateLock) { fresh.needsUnbind = true }
                unbindRetiredConnection(fresh)
            }
            check(okay) { "GenieX service is not installed or permission is denied" }
            val binder = withTimeout(10_000L) { fresh.pending.await() }
            synchronized(stateLock) { checkConnectionLocked(fresh) }

            // The package may change while Android is establishing the binding.
            checkCompanionSignature()
            val proxy = IGenieXEngine.Stub.asInterface(binder)
            check(proxy.protocolVersion == LamiInferenceRequest.PROTOCOL_VERSION) {
                "Update the LAMI GenieX Engine companion"
            }
            check(binder.isBinderAlive) { "GenieX engine connection was lost" }
            synchronized(stateLock) {
                checkConnectionLocked(fresh)
                fresh.engine = proxy
            }
            fresh
        } catch (error: Throwable) {
            binding?.let { retireConnection(it, DISCONNECTED) }
            throw error
        }
    }

    override fun stream(request: LamiInferenceRequest): Flow<LamiEngineEvent> = callbackFlow {
        val binding = try {
            connect()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val failure = synchronized(stateLock) {
                if (closed) CLIENT_CLOSED else LamiEngineEvent.Failure(
                    "BIND_FAILED", error.message ?: "GenieX is unavailable"
                )
            }
            trySend(failure)
            close()
            return@callbackFlow
        }
        val proxy = synchronized(stateLock) { checkNotNull(binding.engine) }
        val active = ActiveFlow(channel)
        val registrationFailure = synchronized(stateLock) {
            val unavailable = connectionFailureLocked(binding)
            when {
                unavailable != null -> unavailable
                binding.activeFlows.putIfAbsent(request.id, active) != null ->
                    LamiEngineEvent.Failure("DUPLICATE_ID", "Request id already in use")
                else -> null
            }
        }
        if (registrationFailure != null) {
            active.finish(registrationFailure)
            return@callbackFlow
        }

        var sendAdmitted = false
        try {
            val history = JSONArray().apply {
                request.turns.forEach { turn ->
                    put(JSONObject().apply {
                        put("role", turn.role)
                        put("content", turn.content)
                    })
                }
            }.toString()

            val listener = object : IGenieXCallback.Stub() {
                override fun onToken(requestId: Int, text: String) {
                    if (requestId == request.id) active.onToken(text)
                }

                override fun onComplete(requestId: Int, metricsJson: String) {
                    if (requestId == request.id) active.finish(LamiEngineEvent.Complete(metricsJson))
                }

                override fun onError(requestId: Int, code: String, message: String) {
                    if (requestId == request.id) {
                        active.finish(LamiEngineEvent.Failure(code, message.take(200)))
                    }
                }
            }

            currentCoroutineContext().ensureActive()
            val sendFailure = synchronized(stateLock) {
                val unavailable = connectionFailureLocked(binding)
                if (unavailable == null) sendAdmitted = true
                unavailable
            }
            if (sendFailure != null) {
                active.finish(sendFailure, needsStop = true)
                return@callbackFlow
            }

            // Once admitted, only this coroutine owns stopping the request. A competing
            // close or disconnect closes the channel, so stop runs after the start RPC returns.
            try {
                proxy.startGeneration(
                    request.id, request.compute.wireName, history, request.maxTokens, listener
                )
            } catch (error: Exception) {
                active.finish(
                    LamiEngineEvent.Failure("IPC_START_FAILED", error.javaClass.simpleName),
                    needsStop = true,
                )
            }

            awaitClose()
        } finally {
            if (sendAdmitted && active.finishAndNeedsStop()) runCatching { proxy.stop(request.id) }
            // Hold the connection and request ID until any admitted send and stop have finished.
            synchronized(stateLock) { binding.activeFlows.remove(request.id, active) }
            unbindRetiredConnection(binding)
        }
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO) // The callback checks the maximum chunk count.

    private fun engineForCall(binding: Connection): IGenieXEngine = synchronized(stateLock) {
        checkConnectionLocked(binding)
        checkNotNull(binding.engine)
    }

    /** Checks that the companion has the model without loading weights. */
    suspend fun checkModelReady(): Boolean = withContext(Dispatchers.IO) {
        engineForCall(connect()).isModelReady
    }

    /** Closes native weights only when the service has no active request. */
    suspend fun releaseModel() = withContext(Dispatchers.IO) {
        engineForCall(connect()).releaseEngine()
    }

    override fun close() {
        val binding = synchronized(stateLock) {
            if (closed) return
            closed = true
            connection
        }
        binding?.let { retireConnection(it, CLIENT_CLOSED) }
    }

    private companion object {
        val CLIENT_CLOSED = LamiEngineEvent.Failure("CLIENT_CLOSED", "Client disposed")
        val DISCONNECTED = LamiEngineEvent.Failure("DISCONNECTED", "GenieX service disconnected during generation")
    }
}
