package io.github.ninbyo02.lami.asr.platform.haas

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Owns one bound model session; serialize calls so PCM fits within the Binder transaction budget. */
internal class HaasRecognitionSession(private val context: Context, initialCpuEncoder: Boolean = false) : AutoCloseable {
    private val calls = Mutex()
    private var connection: Connection? = null
    private var closed = false
    private var cpuEncoder = initialCpuEncoder

    private class ProcessDisconnected(message: String, cause: Throwable? = null) : IOException(message, cause)

    private inner class Connection : ServiceConnection {
        val service = CompletableDeferred<IHaasRecognitionService>()

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service.complete(IHaasRecognitionService.Stub.asInterface(binder))
        }

        override fun onServiceDisconnected(name: ComponentName) = disconnect(this)
        override fun onBindingDied(name: ComponentName) = disconnect(this)
        override fun onNullBinding(name: ComponentName) = disconnect(this)
    }

    suspend fun prepare() = request { service, cpu -> service.prepare(cpu) }

    suspend fun transcribe(samples: ShortArray): String {
        val buffer = ByteBuffer.allocate(samples.size * Short.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.asShortBuffer().put(samples)
        return try {
            request { service, cpu -> service.transcribe(buffer.array(), cpu) }
        } finally {
            buffer.array().fill(0)
        }
    }

    private suspend fun <T> request(action: (IHaasRecognitionService, Boolean) -> T): T = calls.withLock {
        try {
            requestOnce(action)
        } catch (_: ProcessDisconnected) {
            // Rebind after a killed recognition process without dropping the captured utterance.
            // The retry remains part of the same serialized, cancellable request.
            currentCoroutineContext().ensureActive()
            Log.w("LamiHaas", "Recognition service disconnected; reconnecting once")
            delay(250)
            try {
                requestOnce(action)
            } catch (failure: ProcessDisconnected) {
                if (cpuEncoder) throw failure
                // Some devices kill the encoder process during GPU initialization.
                // Preserve the utterance and use the same HAAS model on the CPU.
                currentCoroutineContext().ensureActive()
                cpuEncoder = true
                Log.w("LamiHaas", "GPU recognition service repeatedly disconnected; using CPU encoder")
                delay(250)
                requestOnce(action)
            }
        }
    }

    private suspend fun <T> requestOnce(action: (IHaasRecognitionService, Boolean) -> T): T {
        val current = connect()
        val service = try {
            withTimeoutOrNull(15_000) { current.service.await() }
                ?: throw ProcessDisconnected("Haas recognition service connection timed out")
        } catch (failure: Exception) {
            disconnect(current)
            throw failure
        }
        return withContext(Dispatchers.IO) {
            try {
                action(service, cpuEncoder)
            } catch (failure: DeadObjectException) {
                disconnect(current)
                throw ProcessDisconnected("Haas recognition process disconnected", failure)
            } catch (failure: RemoteException) {
                disconnect(current)
                throw IOException("Haas recognition process disconnected", failure)
            }
        }
    }

    private fun connect(): Connection = synchronized(this) {
        check(!closed) { "Haas recognition session is closed" }
        connection?.let { return@synchronized it }
        val next = Connection()
        connection = next
        try {
            if (!context.bindService(Intent(context, HaasRecognitionService::class.java), next,
                    Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)) {
                throw ProcessDisconnected("Haas recognition service is unavailable")
            }
        } catch (failure: Exception) {
            disconnect(next)
            throw failure
        }
        next
    }

    private fun disconnect(current: Connection) = synchronized(this) {
        if (connection !== current) return@synchronized
        connection = null
        current.service.completeExceptionally(ProcessDisconnected("Haas recognition process disconnected"))
        try {
            context.unbindService(current)
        } catch (_: IllegalArgumentException) {
            // The framework may already have removed a rejected binding.
        }
    }

    override fun close() {
        synchronized(this) {
            closed = true
            connection?.let(::disconnect)
        }
    }
}
