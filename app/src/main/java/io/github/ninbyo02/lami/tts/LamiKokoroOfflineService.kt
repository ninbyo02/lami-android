package io.github.ninbyo02.lami.tts

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Runs the MediaPipe native runtime in the process denied INTERNET in the manifest. */
class LamiKokoroOfflineService : Service() {
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val engines = Mutex()
    private val sessions = mutableMapOf<IBinder, Job>()
    private val networkDenied by lazy { requireDeniedInternetSockets() }
    @Volatile private var resident: Resident? = null

    private data class Resident(val owner: Job, val engine: LamiKokoroMediaPipeSession)

    private val binder = object : IKokoroOfflineService.Stub() {
        override fun synthesize(session: IBinder, text: String): ParcelFileDescriptor {
            require(text.isNotBlank() && text.codePointCount(0, text.length) <= VoiceAuditionTextChunks.MAX_PIECE_CODE_POINTS)
            return synchronized(sessions) {
                val owner = sessions.getOrPut(session) { SupervisorJob(work.coroutineContext[Job]) }
                val (reader, writer) = ParcelFileDescriptor.createReliablePipe()
                val request = CoroutineScope(work.coroutineContext + owner).launch { writeSpeech(owner, text, writer) }
                request.invokeOnCompletion { runCatching { writer.close() } }
                reader
            }
        }

        override fun release(session: IBinder) {
            synchronized(sessions) { sessions.remove(session) }?.let(::releaseEngine)
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onUnbind(intent: Intent): Boolean {
        releaseAll()
        return false
    }

    override fun onDestroy() {
        releaseAll()
        super.onDestroy()
    }

    private fun releaseAll() {
        val owners = synchronized(sessions) { sessions.values.toList().also { sessions.clear() } }
        owners.forEach(::releaseEngine)
    }

    private fun releaseEngine(owner: Job) {
        owner.cancel()
        resident?.takeIf { it.owner === owner }?.engine?.cancel()
        work.launch {
            engines.withLock {
                if (resident?.owner === owner) clearEngine()
            }
        }
    }

    private suspend fun clearEngine() {
        val previous = resident
        resident = null
        previous?.engine?.close()
    }

    private suspend fun writeSpeech(owner: Job, text: String, writer: ParcelFileDescriptor) {
        try {
            engines.withLock {
                networkDenied
                if (resident?.owner !== owner) {
                    clearEngine()
                    currentCoroutineContext().ensureActive()
                    val model = TrainedKokoroBundle.read(filesDir)
                    resident = Resident(owner, LamiKokoroMediaPipeSession(applicationContext, model))
                }
                val output = DataOutputStream(BufferedOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(writer)))
                checkNotNull(resident).engine.stream(text) { samples ->
                    val bytes = ByteBuffer.allocate(samples.size * Float.SIZE_BYTES)
                    bytes.asFloatBuffer().put(samples)
                    output.writeInt(samples.size)
                    output.write(bytes.array())
                    output.flush()
                }
                output.writeInt(0)
                output.flush()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            sendError(writer, failure.message?.take(160) ?: "Kokoroの音声合成に失敗しました。")
        } catch (_: LinkageError) {
            sendError(writer, "この端末でKokoroの実行ライブラリを読み込めませんでした。")
        }
    }

    private fun sendError(writer: ParcelFileDescriptor, message: String) {
        runCatching { writer.closeWithError(message) }
    }
}

private fun requireDeniedInternetSockets() {
    val error = "Kokoroの専用プロセスで通信の遮断を確認できませんでした。"
    for (family in intArrayOf(OsConstants.AF_INET, OsConstants.AF_INET6)) {
        for (type in intArrayOf(OsConstants.SOCK_STREAM, OsConstants.SOCK_DGRAM)) {
            val socket = try {
                Os.socket(family, type, 0)
            } catch (failure: ErrnoException) {
                if (failure.errno == OsConstants.EACCES || failure.errno == OsConstants.EPERM) continue
                throw IllegalStateException(error, failure)
            }
            Os.close(socket)
            error(error)
        }
    }
    Log.i("LamiKokoroOffline", "Android denied IPv4 and IPv6 TCP/UDP sockets")
}
