package io.github.ninbyo02.lami.asr.platform.haas

import android.app.Service
import android.content.Intent
import android.os.IBinder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking

/** A dedicated process keeps the arm64 encoder separate from the TTS GPU runtime. */
class HaasRecognitionService : Service() {
    private var engine: LamiHaasAsr? = null

    override fun onBind(intent: Intent): IBinder {
        val recognizer = LamiHaasAsr(applicationContext, runInCurrentProcess = true)
        engine = recognizer
        return object : IHaasRecognitionService.Stub() {
            override fun prepare() = runBlocking { recognizer.prepare() }

            override fun transcribe(pcm: ByteArray): String = runBlocking {
                require(pcm.size % Short.SIZE_BYTES == 0 &&
                    pcm.size <= MAX_PCM_BYTES) { "Haas PCM length is invalid" }
                val samples = ShortArray(pcm.size / Short.SIZE_BYTES)
                try {
                    ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
                    recognizer.transcribe(samples)
                } finally {
                    samples.fill(0)
                    pcm.fill(0)
                }
            }
        }
    }

    override fun onUnbind(intent: Intent): Boolean {
        release()
        return false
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
