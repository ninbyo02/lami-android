package io.github.ninbyo02.lami.asr.platform.sva

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

internal class SvaUnavailable(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

internal enum class SvaShellBackend { LOCAL_ADB, LEGACY_SHIZUKU, UNAVAILABLE }

internal fun selectSvaShellBackend(
    localRunning: Boolean,
    localPaired: Boolean,
    shizukuAuthorized: Boolean,
): SvaShellBackend = when {
    localRunning -> SvaShellBackend.LOCAL_ADB
    !localPaired && shizukuAuthorized -> SvaShellBackend.LEGACY_SHIZUKU
    else -> SvaShellBackend.UNAVAILABLE
}

internal object SvaShizuku {
    private const val REQUEST_CODE = 7319

    init {
        Shizuku.addBinderReceivedListenerSticky { SvaWakeWordStore.changed() }
        Shizuku.addBinderDeadListener { SvaWakeWordStore.changed() }
        Shizuku.addRequestPermissionResultListener { code, _ ->
            if (code == REQUEST_CODE) SvaWakeWordStore.changed()
        }
    }

    fun running(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun authorized(): Boolean = runCatching {
        running() && Shizuku.getVersion() >= 13 && Shizuku.getUid() == 2000 &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun requestPermission() {
        if (running() && !authorized()) Shizuku.requestPermission(REQUEST_CODE)
    }
}

internal data class SvaCapture(
    val pcm: ParcelFileDescriptor,
    val triggerElapsedMillis: Long,
    val captureDelayMillis: Int,
    val capturePreambleMillis: Int,
    val keywordEndSamples: Int,
    val confidence: Int,
) : AutoCloseable {
    override fun close() { runCatching { pcm.close() } }
}

internal data class SvaArmResult(val reused: Boolean, val reuseFallback: Boolean, val millis: Long)

/** The private binder is used only while the microphone arbiter permits enrollment or standby. */
internal class SvaShellConnection private constructor(
    private val service: ISvaShellService,
) {
    private class CaptureQueue {
        val channel = Channel<SvaCapture>(capacity = 1, onUndeliveredElement = SvaCapture::close)
        val failure = AtomicReference<SvaUnavailable?>()
    }

    private val captures = AtomicReference<CaptureQueue?>()
    private val connectionFailure = AtomicReference<SvaUnavailable?>()
    private var releaseFailure: SvaUnavailable? = null
    private var reuseAvailable = true
    private val ownerToken = Binder()
    private val serviceDeath = IBinder.DeathRecipient {
        disconnected()
    }

    @JvmOverloads
    fun train(
        context: Context,
        recordings: List<ShortArray>,
        source: SvaLanguageSource = SvaWakeWordStore.languageSource(context),
    ): SvaWakeModel {
        require(recordings.size == 5 && recordings.all { it.size in 3200..64_000 })
        val encoded = ByteBuffer.allocate(recordings.sumOf { it.size } * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (recording in recordings) {
            for (sample in recording) encoded.putShort(sample)
        }
        return try {
            ParcelFileDescriptor.open(SvaWakeWordStore.languageModel(context, source), ParcelFileDescriptor.MODE_READ_ONLY).use { lm ->
                val result = service.train(lm, encoded.array(), recordings.map { it.size }.toIntArray())
                DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(result)).use { input ->
                    val score = input.readInt()
                    val size = input.readInt()
                    require(score in 0..100 && size in 1..SvaSoundTrigger.MAX_MODEL_BYTES)
                    val bytes = ByteArray(size)
                    try {
                        input.readFully(bytes)
                        SvaWakeModel(bytes, score, source)
                    } catch (failure: Throwable) {
                        bytes.fill(0)
                        throw failure
                    }
                }
            }
        } finally { encoded.array().fill(0) }
    }

    suspend fun awaitCapture(model: SvaWakeModel, threshold: Int, onListening: (SvaArmResult) -> Unit): SvaCapture {
        val startedAt = SystemClock.elapsedRealtime()
        checkHealthy()
        var reuseFallback = false
        captures.get()?.let { existing ->
            check(reuseAvailable)
            if (service.rearmRecognition()) {
                onListening(SvaArmResult(true, false, SystemClock.elapsedRealtime() - startedAt))
                return existing.channel.receive()
            }
            // Shell has released the incompatible session; return to the same
            // one-shot recognition path for the rest of this listening session.
            reuseAvailable = false
            reuseFallback = true
            captures.compareAndSet(existing, null)
            existing.channel.cancel()
            checkHealthy()
        }
        val queue = CaptureQueue()
        check(captures.compareAndSet(null, queue))
        val callback = object : ISvaRecognitionCallback.Stub() {
            override fun onCapture(pcm: ParcelFileDescriptor, triggerElapsedMillis: Long, captureDelayMillis: Int, capturePreambleMillis: Int,
                keywordEndSamples: Int, confidence: Int) {
                val capture = SvaCapture(pcm, triggerElapsedMillis, captureDelayMillis, capturePreambleMillis, keywordEndSamples, confidence)
                if (queue.channel.trySend(capture).isFailure) capture.close()
            }

            override fun onFailure(reason: Int) {
                val failure = SvaUnavailable("SVA recognition or capture failed ($reason)")
                queue.failure.compareAndSet(null, failure)
                queue.channel.close(failure)
            }
        }
        // The adjustable first-stage confidence is calibrated with the user's voice;
        // the existing Japanese KWS and ASR still confirm the captured candidate.
        service.startRecognition(model.bytes, threshold, callback)
        onListening(SvaArmResult(false, reuseFallback, SystemClock.elapsedRealtime() - startedAt))
        return queue.channel.receive()
    }

    fun checkHealthy() {
        connectionFailure.get()?.let { throw it }
        releaseFailure?.let { throw it }
        captures.get()?.failure?.get()?.let { throw it }
    }

    private fun disconnected() {
        val failure = SvaUnavailable("SVA shell service disconnected")
        connectionFailure.compareAndSet(null, failure)
        captures.get()?.channel?.close(failure)
    }

    fun finishCandidate(keepLoaded: Boolean) {
        if (!keepLoaded || !reuseAvailable) stopRecognition()
    }

    fun stopRecognition() {
        val queue = captures.getAndSet(null) ?: return
        queue.channel.cancel()
        runCatching { service.stopRecognition() }.onFailure {
            releaseFailure = SvaUnavailable("SVA recognition could not be released", it)
        }
        // A delayed callback from an unloaded model belongs only to its own
        // queue. Do not let it invalidate a later, newly loaded model.
        if (releaseFailure == null) releaseFailure = queue.failure.get()
    }

    private fun open() {
        service.asBinder().linkToDeath(serviceDeath, 0)
        service.connect(ownerToken)
        if (!service.isSupported()) throw SvaUnavailable("Qualcomm SVA is unavailable")
    }

    private fun close(): Boolean {
        captures.getAndSet(null)?.channel?.cancel()
        runCatching { service.asBinder().unlinkToDeath(serviceDeath, 0) }
        return runCatching { service.disconnect() }.isSuccess
    }

    companion object {
        private val owner = Mutex()

        private fun backend(context: Context, localRunning: Boolean): SvaShellBackend {
            val paired = SvaLocalShell.paired(context)
            return selectSvaShellBackend(localRunning, paired, !localRunning && !paired && SvaShizuku.authorized())
        }

        fun authorized(context: Context): Boolean =
            backend(context, SvaLocalShell.binder() != null) != SvaShellBackend.UNAVAILABLE

        suspend fun <T> use(context: Context, block: suspend (SvaShellConnection) -> T): T = owner.withLock {
            val local = SvaLocalShell.binder()
            if (local != null) {
                val client = SvaShellConnection(ISvaShellService.Stub.asInterface(local))
                try {
                    client.open()
                    return@withLock block(client)
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) {
                        if (!client.close()) SvaLocalShell.discard(local)
                    }
                }
            }
            if (backend(context, localRunning = false) != SvaShellBackend.LEGACY_SHIZUKU) {
                throw SvaUnavailable("DSP shell service is unavailable")
            }
            val app = context.applicationContext
            val args = Shizuku.UserServiceArgs(ComponentName(app, SvaShellService::class.java))
                .processNameSuffix("sva_shell").tag("lami-sva").daemon(false).version(5)
            val connected = CompletableDeferred<IBinder>()
            val clientRef = AtomicReference<SvaShellConnection?>()
            val binding = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) { connected.complete(binder) }
                override fun onServiceDisconnected(name: ComponentName) {
                    connected.completeExceptionally(SvaUnavailable("Shizuku user service disconnected"))
                    clientRef.get()?.disconnected()
                }
                override fun onNullBinding(name: ComponentName) {
                    connected.completeExceptionally(SvaUnavailable("Shizuku user service unavailable"))
                }
                override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
            }
            var connection: SvaShellConnection? = null
            var bound = false
            try {
                bound = true
                withContext(Dispatchers.Main.immediate) { Shizuku.bindUserService(args, binding) }
                val binder = withTimeoutOrNull(8_000L) { connected.await() }
                    ?: throw SvaUnavailable("Shizuku user service did not start")
                val service = ISvaShellService.Stub.asInterface(binder)
                val client = SvaShellConnection(service)
                connection = client
                clientRef.set(client)
                client.open()
                block(client)
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    connection?.close()
                    if (bound) runCatching { Shizuku.unbindUserService(args, binding, true) }
                }
            }
        }
    }
}
