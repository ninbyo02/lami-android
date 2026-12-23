package io.github.ninbyo02.lami.ui.screens.home

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.github.ninbyo02.lami.asr.foundation.vad.VadEngine
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** PCM capture contract shared by the real microphone and deterministic recorded-input tests. */
internal interface ChatLivePcmSource : AutoCloseable {
    suspend fun stream(
        feedback: ChatLiveSpeechAudioFeedback? = null,
        onPcm: ((ByteArray, Int) -> Unit)? = null,
        onStarted: suspend () -> Unit,
    )
    fun endInput()
}

/** An explicit PCM format avoids recognizer services misreading the device's native microphone format. */
internal class ChatLiveSpeechAudioSource private constructor(
    private val reader: ParcelFileDescriptor?,
    private val writer: ParcelFileDescriptor?,
    private val openVad: (() -> VadEngine)? = null,
) : ChatLivePcmSource {
    val descriptor: ParcelFileDescriptor get() = checkNotNull(reader)
    private val ending = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    @SuppressLint("MissingPermission") // The recognizer checks permission before creating this session.
    override suspend fun stream(
        feedback: ChatLiveSpeechAudioFeedback?,
        onPcm: ((ByteArray, Int) -> Unit)?,
        onStarted: suspend () -> Unit,
    ) {
        stream(feedback, onPcm, { true }, onStarted)
    }

    @SuppressLint("MissingPermission")
    suspend fun stream(
        feedback: ChatLiveSpeechAudioFeedback?,
        onPcm: ((ByteArray, Int) -> Unit)?,
        canStartRecording: () -> Boolean,
        onStarted: suspend () -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minimum <= 0) throw IOException("Microphone format unavailable")
        val recorder = AudioRecord.Builder()
            .setAudioSource(if (feedback?.requestEchoCancellation == true) MediaRecorder.AudioSource.VOICE_COMMUNICATION
                else MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minimum, 4_096)).build()
        var activity: ChatLiveSpeechActivityDetector? = null
        var echoCanceler: AcousticEchoCanceler? = null
        var noiseSuppressor: NoiseSuppressor? = null
        try {
            currentCoroutineContext().ensureActive()
            if (closed.get() || ending.get()) return@withContext false
            if (recorder.state != AudioRecord.STATE_INITIALIZED) throw IOException("Microphone not initialized")
            feedback?.preferredCaptureDevice?.let { device ->
                if (!recorder.setPreferredDevice(device)) throw IOException("Preferred microphone unavailable")
            }
            activity = feedback?.let {
                openVad?.invoke()?.let { vad -> ChatLiveSpeechActivityDetector(it.speakerAudio, vad) }
                    ?: ChatLiveSpeechActivityDetector(it.speakerAudio)
            }
            if (feedback?.requestEchoCancellation == true) {
                runCatching {
                    if (AcousticEchoCanceler.isAvailable()) {
                        echoCanceler = AcousticEchoCanceler.create(recorder.audioSessionId)
                        echoCanceler?.enabled = true
                    }
                }
            }
            runCatching {
                if (NoiseSuppressor.isAvailable()) {
                    noiseSuppressor = NoiseSuppressor.create(recorder.audioSessionId)
                    noiseSuppressor?.enabled = true
                }
            }
            currentCoroutineContext().ensureActive()
            if (!canStartRecording()) return@withContext false
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("Microphone not recording")
            onStarted()
            feedback?.onEchoCancellationReady?.invoke(runCatching { echoCanceler?.enabled == true }.getOrDefault(false))
            val deadline = SystemClock.elapsedRealtime() + MAX_CAPTURE_MS
            val buffer = ByteArray(640) // 20 ms, PCM16 mono. No audio is written to storage.
            while (!ending.get() && !closed.get() && SystemClock.elapsedRealtime() < deadline) {
                currentCoroutineContext().ensureActive()
                val count = recorder.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
                if (count < 0) throw IOException("Microphone read failed: $count")
                if (count == 0) { delay(10); continue }
                onPcm?.invoke(buffer, count)
                activity?.accept(buffer, count)?.let { feedback?.onSpeechActivity?.invoke(it) }
                var offset = 0
                while (writer != null && offset < count && !closed.get() && !ending.get() && SystemClock.elapsedRealtime() < deadline) {
                    currentCoroutineContext().ensureActive()
                    try {
                        offset += Os.write(writer.fileDescriptor, buffer, offset, count - offset)
                    } catch (error: ErrnoException) {
                        // The recognizer can stop reading before it posts its final result or error.
                        if (error.errno == OsConstants.EPIPE) return@withContext true
                        if (error.errno != OsConstants.EAGAIN && error.errno != OsConstants.EINTR) throw error
                        delay(10)
                    }
                }
            }
            true
        } finally {
            try {
                activity?.close()
                runCatching { echoCanceler?.release() }
                runCatching { noiseSuppressor?.release() }
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            } finally {
                recorder.release()
                runCatching { writer?.close() } // EOF completes the recognizer's segmented input session.
            }
        }
    }

    override fun endInput() { ending.set(true) }

    override fun close() {
        ending.set(true)
        if (closed.compareAndSet(false, true)) {
            runCatching { writer?.close() }
            runCatching { reader?.close() }
        }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val MAX_CAPTURE_MS = 20_000L

        fun openLocal(openVad: (() -> VadEngine)? = null) = ChatLiveSpeechAudioSource(null, null, openVad)

        fun open(): ChatLiveSpeechAudioSource {
            val pipe = ParcelFileDescriptor.createPipe()
            try {
                // A provider that stops consuming audio must not trap cancellation in a blocking pipe write.
                val flags = Os.fcntlInt(pipe[1].fileDescriptor, OsConstants.F_GETFL, 0)
                Os.fcntlInt(pipe[1].fileDescriptor, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
                return ChatLiveSpeechAudioSource(pipe[0], pipe[1])
            } catch (error: Throwable) {
                pipe.forEach { runCatching { it.close() } }
                throw error
            }
        }
    }
}
