package io.github.ninbyo02.lami.util

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import io.github.ninbyo02.lami.assistant.WakeWordStandby
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal object ChatLiveVoiceRecorder {
    const val MAX_DURATION_SECONDS = 10
    private const val SAMPLE_RATE = 16_000
    private const val MIN_SAMPLES = SAMPLE_RATE / 5
    private const val POLL_INTERVAL_MS = 15L
    private const val WAVE_HEADER_SIZE = 44

    /** Capture while held. The microphone closes at the limit and the gesture still controls submission. */
    suspend fun recordUntil(
        release: Deferred<Boolean>,
        onRecordingStarted: suspend () -> Unit = {},
        onLimitReached: suspend () -> Unit = {},
    ): ByteArray? = WakeWordStandby.withInteractiveMicrophone { withContext(Dispatchers.IO) {
        if (release.isCompleted) return@withContext null

        val samples = ShortArray(SAMPLE_RATE * MAX_DURATION_SECONDS)
        val recorder = openRecorder()
        var sampleCount = 0
        try {
            currentCoroutineContext().ensureActive()
            if (release.isCompleted) return@withContext null

            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IOException("マイクで録音を開始できませんでした。")
            }
            val deadline = SystemClock.elapsedRealtime() + MAX_DURATION_SECONDS * 1_000L
            onRecordingStarted()
            while (!release.isCompleted && sampleCount < samples.size && SystemClock.elapsedRealtime() < deadline) {
                currentCoroutineContext().ensureActive()
                val count = readSamples(recorder, samples, sampleCount)
                sampleCount += count
                if (count == 0) delay(POLL_INTERVAL_MS)
            }
            if (sampleCount < samples.size && release.isCompleted && release.await()) {
                sampleCount += readSamples(recorder, samples, sampleCount)
            }
        } finally {
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            } finally {
                recorder.release()
            }
        }

        if (!release.isCompleted) onLimitReached()
        if (!release.await() || sampleCount < MIN_SAMPLES) return@withContext null
        encodeWave(samples, sampleCount)
    } }

    @SuppressLint("MissingPermission") // The dialog requests microphone permission before starting a gesture.
    private fun openRecorder(): AudioRecord {
        val minimum = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minimum <= 0) throw IOException("この端末のマイクで音声を録音できません。")

        val recorder = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(minimum, 4_096))
            .build()
        if (recorder.state == AudioRecord.STATE_INITIALIZED) return recorder
        recorder.release()
        throw IOException("マイクを初期化できませんでした。")
    }

    private fun readSamples(recorder: AudioRecord, samples: ShortArray, offset: Int): Int {
        val count = recorder.read(samples, offset, samples.size - offset, AudioRecord.READ_NON_BLOCKING)
        if (count < 0) throw IOException("マイクから音声を取得できませんでした。")
        return count
    }

    internal fun encodeWave(samples: ShortArray, sampleCount: Int): ByteArray {
        require(sampleCount in 1..samples.size && sampleCount <= SAMPLE_RATE * MAX_DURATION_SECONDS)
        val dataSize = sampleCount * Short.SIZE_BYTES
        val wave = ByteBuffer.allocate(WAVE_HEADER_SIZE + dataSize).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + dataSize)
            .put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * Short.SIZE_BYTES)
            .putShort(Short.SIZE_BYTES.toShort()).putShort(16)
            .put("data".toByteArray()).putInt(dataSize)
        wave.asShortBuffer().put(samples, 0, sampleCount)
        return wave.array()
    }
}
