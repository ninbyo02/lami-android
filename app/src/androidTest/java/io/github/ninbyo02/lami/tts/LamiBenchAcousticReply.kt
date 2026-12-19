package io.github.ninbyo02.lami.tts

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONArray

/** Time and identify the built-in speaker's output against the exact PCM sent for playback. */
internal class LamiBenchAcousticReply {
    val ready = CompletableDeferred<Unit>()
    private val recorded = ByteArrayOutputStream()
    private val reference = ByteArrayOutputStream()
    private val timestamps = JSONArray()

    @SuppressLint("MissingPermission")
    suspend fun record() {
        val minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0)
        val mic = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minimum, 6_400))
            .build()
        try {
            check(mic.state == AudioRecord.STATE_INITIALIZED)
            mic.startRecording()
            check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            val stamp = AudioTimestamp()
            val buffer = ByteArray(640)
            var nextStamp = 0
            while (kotlin.coroutines.coroutineContext.isActive) {
                val length = mic.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
                check(length >= 0) { "Speaker microphone capture read failed: $length" }
                if (length == 0) {
                    delay(4)
                    continue
                }
                recorded.write(buffer, 0, length)
                if (recorded.size() >= nextStamp && mic.getTimestamp(stamp, AudioTimestamp.TIMEBASE_BOOTTIME) == 0) {
                    timestamps.put(JSONArray().put(stamp.framePosition).put(stamp.nanoTime))
                    nextStamp = recorded.size() + RATE / 5
                }
                ready.complete(Unit)
            }
        } finally {
            if (mic.recordingState == AudioRecord.RECORDSTATE_RECORDING) mic.stop()
            mic.release()
        }
    }

    fun appendReference(samples: FloatArray) {
        val pcm = ByteArray(samples.size * 2)
        for (index in samples.indices) {
            val sample = (samples[index].coerceIn(-1f, 1f) * Short.MAX_VALUE).roundToInt()
            pcm[index * 2] = sample.toByte()
            pcm[index * 2 + 1] = (sample shr 8).toByte()
        }
        reference.write(pcm)
    }

    suspend fun save(output: File, case: String) = withContext(Dispatchers.IO) {
        check(timestamps.length() >= 3) { "No speaker capture clock for $case" }
        output.resolve("$case-speaker.pcm").writeBytes(recorded.toByteArray())
        output.resolve("$case-speaker-frames.json").writeText(timestamps.toString() + "\n")
        output.resolve("$case-reference.pcm").writeBytes(reference.toByteArray())
    }

    private companion object {
        const val RATE = 16_000
    }
}
