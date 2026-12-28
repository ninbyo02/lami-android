package io.github.ninbyo02.lami.ui.screens.home

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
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
    private val openVad: ((ChatLiveSpeechAudioFeedback) -> VadEngine)? = null,
    private val openRecorder: (Boolean) -> AudioRecord = ::openLiveConversationRecorder,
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
        val recorder = openRecorder(feedback?.requestEchoCancellation == true)
        var activity: ChatLiveSpeechActivityDetector? = null
        var echoCanceler: AcousticEchoCanceler? = null
        var noiseSuppressor: NoiseSuppressor? = null
        val preferredMic = feedback?.preferredCaptureDevice
        val silenced = AtomicBoolean(false)
        val recordingCallback = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
                silenced.set(configs.any { it.clientAudioSessionId == recorder.audioSessionId && it.isClientSilenced })
            }
        }
        var callbackRegistered = false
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
            var microphoneRequested = preferredMic != null && preferredMic.type != AudioDeviceInfo.TYPE_BUILTIN_MIC
            if (microphoneRequested && !recorder.setPreferredDevice(preferredMic)) {
                throw IOException("Preferred microphone unavailable")
            }
            recorder.registerAudioRecordingCallback({ command -> command.run() }, recordingCallback)
            callbackRegistered = true
            currentCoroutineContext().ensureActive()
            if (!canStartRecording()) return@withContext false
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("Microphone not recording")
            if (recorder.activeRecordingConfiguration?.isClientSilenced == true) {
                throw IOException("Microphone capture is silenced")
            }
            val start = SystemClock.elapsedRealtime()
            val routeDeadline = start + ROUTE_TIMEOUT_MS
            val deadline = start + MAX_CAPTURE_MS
            var started = false
            val samples = ShortArray(320)
            val buffer = ByteArray(640) // 20 ms, PCM16 mono. No audio is written to storage.
            try {
                while (!ending.get() && !closed.get() && SystemClock.elapsedRealtime() < deadline) {
                    currentCoroutineContext().ensureActive()
                    val before = preferredMic?.let { recorder.routedDevice }
                    if (silenced.get()) throw IOException("Microphone capture is silenced")
                    if (started && preferredMic != null && !preferredMic.matchesLiveConversationInput(before)) {
                        throw IOException("Microphone route changed")
                    }
                    // Leave Android's choice of built-in microphone in place when it matches the phone preference.
                    if (!microphoneRequested && preferredMic != null && before != null &&
                        !preferredMic.matchesLiveConversationInput(before)) {
                        if (!recorder.setPreferredDevice(preferredMic)) throw IOException("Preferred microphone unavailable")
                        microphoneRequested = true
                    }
                    val read = recorder.read(samples, 0, samples.size, AudioRecord.READ_NON_BLOCKING)
                    if (read < 0) throw IOException("Microphone read failed: $read")
                    if (silenced.get()) throw IOException("Microphone capture is silenced")
                    if (preferredMic != null && (!preferredMic.matchesLiveConversationInput(before) ||
                            !preferredMic.matchesLiveConversationInput(recorder.routedDevice))) {
                        if (started || SystemClock.elapsedRealtime() >= routeDeadline) {
                            throw IOException("Preferred microphone is not the active input")
                        }
                        // Drain frames while Android switches routes, without forwarding them to recognition.
                        if (read == 0) delay(10)
                        continue
                    }
                    if (read == 0) { delay(10); continue }
                    if (!started) {
                        started = true
                        onStarted()
                        feedback?.onEchoCancellationReady?.invoke(runCatching { echoCanceler?.enabled == true }.getOrDefault(false))
                    }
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
                if (callbackRegistered) runCatching { recorder.unregisterAudioRecordingCallback(recordingCallback) }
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
        private const val ROUTE_TIMEOUT_MS = 1_500L
        private const val MAX_CAPTURE_MS = 20_000L

        fun openLocal(
            openRecorder: (Boolean) -> AudioRecord = ::openLiveConversationRecorder,
            openVad: ((ChatLiveSpeechAudioFeedback) -> VadEngine)? = null,
        ) = ChatLiveSpeechAudioSource(null, null, openVad, openRecorder)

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

@SuppressLint("MissingPermission") // The recognizer checks permission before creating this session.
private fun openLiveConversationRecorder(echoCancellation: Boolean): AudioRecord {
    val rate = ChatLiveSpeechAudioSource.SAMPLE_RATE
    val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
    if (minimum <= 0) throw IOException("Microphone format unavailable")
    return AudioRecord.Builder()
        .setAudioSource(if (echoCancellation) MediaRecorder.AudioSource.VOICE_COMMUNICATION
            else MediaRecorder.AudioSource.VOICE_RECOGNITION)
        .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
        // Extra capacity protects speech while VAD or a UI callback is briefly scheduled out.
        .setBufferSizeInBytes(maxOf(minimum, rate * Short.SIZE_BYTES)).build()
}

internal fun AudioDeviceInfo.matchesLiveConversationInput(actual: AudioDeviceInfo?): Boolean =
    actual != null && actual.type == type && (type == AudioDeviceInfo.TYPE_BUILTIN_MIC || actual.id == id)
