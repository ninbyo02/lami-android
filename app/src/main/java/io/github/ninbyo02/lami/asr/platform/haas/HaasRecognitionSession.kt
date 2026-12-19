package io.github.ninbyo02.lami.asr.platform.haas

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Owns one bound model session; serialize calls so PCM fits within the Binder transaction budget. */
internal class HaasRecognitionSession(private val context: Context) : AutoCloseable {
    private val calls = Mutex()
    private var connection: Connection? = null
    private var closed = false

    private inner class Connection : ServiceConnection {
        val service = CompletableDeferred<IHaasRecognitionService>()

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service.complete(IHaasRecognitionService.Stub.asInterface(binder))
        }

        override fun onServiceDisconnected(name: ComponentName) = disconnect(this)
        override fun onBindingDied(name: ComponentName) = disconnect(this)
        override fun onNullBinding(name: ComponentName) = disconnect(this)
    }

    suspend fun prepare() = request { it.prepare() }

    suspend fun transcribe(samples: ShortArray): String {
        val buffer = ByteBuffer.allocate(samples.size * Short.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.asShortBuffer().put(samples)
        return try {
            request { it.transcribe(buffer.array()) }
        } finally {
            buffer.array().fill(0)
        }
    }

    private suspend fun <T> request(action: (IHaasRecognitionService) -> T): T = calls.withLock {
        val current = connect()
        val service = withTimeout(15_000) { current.service.await() }
        withContext(Dispatchers.IO) {
            try {
                action(service)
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
        check(context.bindService(Intent(context, HaasRecognitionService::class.java), next, Context.BIND_AUTO_CREATE)) {
            "Haas recognition service is unavailable"
        }
        connection = next
        next
    }

    private fun disconnect(current: Connection) = synchronized(this) {
        if (connection !== current) return@synchronized
        connection = null
        current.service.completeExceptionally(IOException("Haas recognition process disconnected"))
        context.unbindService(current)
    }

    override fun close() {
        synchronized(this) {
            closed = true
            connection?.let(::disconnect)
        }
    }
}
