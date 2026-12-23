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
import kotlinx.coroutines.withTimeoutOrNull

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
    private val openVad: ((ChatLiveSpeechAudioFeedback) -> VadEngine)? = null,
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
            // The reader delivers 20 ms frames immediately. Extra capacity protects
            // the recorded speech while VAD or a UI callback is briefly scheduled out.
            .setBufferSizeInBytes(maxOf(minimum, SAMPLE_RATE * Short.SIZE_BYTES)).build()
        var activity: ChatLiveSpeechActivityDetector? = null
        var echoCanceler: AcousticEchoCanceler? = null
        var noiseSuppressor: NoiseSuppressor? = null
        try {
            currentCoroutineContext().ensureActive()
            if (closed.get() || ending.get()) return@withContext false
            if (recorder.state != AudioRecord.STATE_INITIALIZED) throw IOException("Microphone not initialized")
            activity = feedback?.let {
                openVad?.invoke(it)?.let { vad -> ChatLiveSpeechActivityDetector(it.speakerAudio, vad) }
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
            feedback?.preferredCaptureDevice?.let { device ->
                // Keep Android's selected built-in microphone when it already meets
                // the phone preference. Request a port when another input is selected.
                val routed = withTimeoutOrNull(250) {
                    while (recorder.routedDevice == null) delay(10)
                    recorder.routedDevice
                }
                if (routed?.type != device.type && !recorder.setPreferredDevice(device)) {
                    throw IOException("Preferred microphone unavailable")
                }
            }
            onStarted()
            feedback?.onEchoCancellationReady?.invoke(runCatching { echoCanceler?.enabled == true }.getOrDefault(false))
            val deadline = SystemClock.elapsedRealtime() + MAX_CAPTURE_MS
            val samples = ShortArray(320)
            val buffer = ByteArray(640) // 20 ms, PCM16 mono. No audio is written to storage.
            try {
                while (!ending.get() && !closed.get() && SystemClock.elapsedRealtime() < deadline) {
                    currentCoroutineContext().ensureActive()
                    val read = recorder.read(samples, 0, samples.size, AudioRecord.READ_NON_BLOCKING)
                    if (read < 0) throw IOException("Microphone read failed: $read")
                    if (read == 0) { delay(10); continue }
                    // AudioRecord's PCM16 short API delivers complete samples. Encode
                    // little-endian PCM for both HAAS and the segmented input pipe.
                    for (index in 0 until read) {
                        val sample = samples[index].toInt()
                        buffer[index * 2] = sample.toByte()
                        buffer[index * 2 + 1] = (sample shr 8).toByte()
                    }
                    val count = read * Short.SIZE_BYTES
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
            } finally {
                samples.fill(0)
                buffer.fill(0)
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

        fun openLocal(openVad: ((ChatLiveSpeechAudioFeedback) -> VadEngine)? = null) = ChatLiveSpeechAudioSource(null, null, openVad)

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
