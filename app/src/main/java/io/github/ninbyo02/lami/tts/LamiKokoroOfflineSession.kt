package io.github.ninbyo02.lami.tts

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Reads 24 kHz mono PCM from the local Kokoro service with pipe backpressure. */
internal class LamiKokoroOfflineSession(private val context: Context) : LamiResidentPcmSession {
    private val token = Binder()
    private val stopped = AtomicBoolean()
    private val binding = CompletableDeferred<IKokoroOfflineService>()
    private val remote = AtomicReference<IKokoroOfflineService?>()
    private var bound = false
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val service = IKokoroOfflineService.Stub.asInterface(binder)
            remote.set(service)
            binding.complete(service)
        }

        override fun onServiceDisconnected(name: ComponentName) = disconnected()
        override fun onBindingDied(name: ComponentName) = disconnected()
        override fun onNullBinding(name: ComponentName) = disconnected()

        private fun disconnected() {
            remote.set(null)
            binding.completeExceptionally(IOException("Kokoroの専用プロセスに接続できませんでした。"))
        }
    }

    override suspend fun synthesize(text: String): FloatArray {
        val chunks = mutableListOf<FloatArray>()
        stream(text) { chunks += it }
        val output = FloatArray(chunks.sumOf { it.size })
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(output, offset)
            offset += chunk.size
        }
        return output
    }

    override suspend fun stream(text: String, emit: suspend (FloatArray) -> Unit) {
        val service = connect()
        withContext(Dispatchers.IO) {
            ensureRunning()
            val descriptor = try {
                service.synthesize(token, text)
            } catch (failure: RemoteException) {
                throw IOException("Kokoroの専用プロセスで音声合成を開始できませんでした。", failure)
            }
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                val poll = arrayOf(StructPollfd().apply {
                    fd = descriptor.fileDescriptor
                    events = OsConstants.POLLIN.toShort()
                })
                val length = ByteArray(Int.SIZE_BYTES)
                var total = 0
                while (true) {
                    readFully(input, poll, length)
                    val count = ByteBuffer.wrap(length).int
                    if (count == 0) break
                    require(count in 1..LamiPcmContract.SAMPLE_RATE * 30 - total) { "Kokoroの音声データの長さが不正です。" }
                    val bytes = ByteArray(count * Float.SIZE_BYTES)
                    readFully(input, poll, bytes)
                    total += count
                    val samples = FloatArray(count)
                    ByteBuffer.wrap(bytes).asFloatBuffer().get(samples)
                    emit(samples)
                }
                check(total > 0) { "Kokoroが音声を生成しませんでした。" }
            }
        }
    }

    private suspend fun connect(): IKokoroOfflineService = withContext(Dispatchers.Main.immediate) {
        ensureRunning()
        if (!bound) {
            val intent = Intent(context, LamiKokoroOfflineService::class.java)
            bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            check(bound) { "Kokoroの専用プロセスを起動できませんでした。" }
        }
        val service = withTimeoutOrNull(15_000L) { binding.await() }
        checkNotNull(service) { "Kokoroの専用プロセスに接続できませんでした。" }
    }

    private suspend fun readFully(input: ParcelFileDescriptor.AutoCloseInputStream, poll: Array<StructPollfd>, bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            ensureRunning()
            if (Os.poll(poll, 200) == 0) continue
            val size = input.read(bytes, offset, bytes.size - offset)
            check(size > 0) { "Kokoroの専用プロセスが音声合成の途中で終了しました。" }
            offset += size
        }
    }

    private suspend fun ensureRunning() {
        currentCoroutineContext().ensureActive()
        if (stopped.get()) throw CancellationException("Kokoro audition stopped")
    }

    override fun cancel() {
        stopped.set(true)
        releaseRemote()
    }

    private fun releaseRemote() {
        try {
            remote.get()?.release(token)
        } catch (_: RemoteException) {
            // The worker already died and released its model.
        }
    }

    override suspend fun close() = withContext(NonCancellable + Dispatchers.Main.immediate) {
        cancel()
        if (bound) {
            context.unbindService(connection)
            bound = false
        }
    }
}
