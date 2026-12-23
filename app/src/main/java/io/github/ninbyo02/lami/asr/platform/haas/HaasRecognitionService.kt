package io.github.ninbyo02.lami.asr.platform.haas

import android.app.Service
import android.content.Intent
import android.os.IBinder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A dedicated process keeps the arm64 encoder separate from the TTS GPU runtime. */
class HaasRecognitionService : Service() {
    private val calls = Mutex()
    @Volatile
    private var engine: LamiHaasAsr? = null

    override fun onBind(intent: Intent): IBinder {
        return object : IHaasRecognitionService.Stub() {
            override fun prepare(cpuEncoder: Boolean) = runBlocking {
                withEngine(cpuEncoder) { it.prepare() }
            }

            override fun transcribe(pcm: ByteArray, cpuEncoder: Boolean): String = runBlocking {
                require(pcm.size % Short.SIZE_BYTES == 0 &&
                    pcm.size <= MAX_PCM_BYTES) { "Haas PCM length is invalid" }
                val samples = ShortArray(pcm.size / Short.SIZE_BYTES)
                try {
                    ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
                    withEngine(cpuEncoder) { it.transcribe(samples) }
                } finally {
                    samples.fill(0)
                    pcm.fill(0)
                }
            }
        }
    }

    private suspend fun <T> withEngine(cpuEncoder: Boolean, action: suspend (LamiHaasAsr) -> T): T = calls.withLock {
        val recognizer = engine ?: LamiHaasAsr(applicationContext, runInCurrentProcess = true,
            useCpuEncoder = cpuEncoder).also { engine = it }
        action(recognizer)
    }

    override fun onDestroy() {
        release()
        super.onDestroy()
    }

    private fun release() {
        engine?.close()
        engine = null
    }

    private companion object {
        const val MAX_PCM_BYTES = LamiHaasAsr.SAMPLE_RATE * 20 * Short.SIZE_BYTES
    }
}
