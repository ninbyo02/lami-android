package io.github.ninbyo02.lami.infrared.atv

import android.Manifest
import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.IOException

/**
 * PCM16, mono, 8 kHz for Android TV Remote v2. Created without opening the microphone. The Activity
 * obtains [Manifest.permission.RECORD_AUDIO] through Android's runtime permission UI before use.
 * Only start() opens and starts capture, after the held session has a TV-side voice session.
 */
class AndroidMicrophoneSource : AtvVoiceSource {
    private val lock = Any()
    private var recorder: AudioRecord? = null
    private var starting = false
    private var stopped = false
    private var closed = false

    @SuppressLint("MissingPermission") // Explicit runtime permission belongs to the calling Activity.
    override fun start() {
        synchronized(lock) {
            if (stopped || closed) return
            check(!starting && recorder == null) { "この音声入力は既に開始されています。" }
            starting = true
        }
        var created: AudioRecord? = null
        try {
            val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT)
            if (minimum <= 0) throw IOException("このスマホではTV用の音声形式を利用できません。")
            val audio = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                .setBufferSizeInBytes(maxOf(minimum, 4_096))
                .build()
            created = audio
            if (audio.state != AudioRecord.STATE_INITIALIZED) throw IOException("スマホのマイクを初期化できませんでした。")
            val accepted = synchronized(lock) {
                if (stopped || closed) false
                else {
                    // Serialize native start with stop. read() never holds this lock, so stop can
                    // interrupt its blocking read immediately instead of waiting for a full chunk.
                    recorder = audio
                    audio.startRecording()
                    if (audio.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        throw IOException("スマホのマイクで録音を開始できませんでした。")
                    }
                    true
                }
            }
            if (!accepted) audio.release()
        } catch (error: Throwable) {
            synchronized(lock) { if (recorder === created) recorder = null; stopped = true }
            runCatching { created?.release() }
            when (error) {
                is SecurityException -> throw IOException("マイクの利用が許可されていません。端末のアプリ権限を確認してください。")
                is IOException -> throw error
                else -> throw IOException("スマホのマイクを利用できません。ほかの録音アプリとマイク設定を確認してください。")
            }
        } finally {
            synchronized(lock) { starting = false }
        }
    }

    override fun read(buffer: ByteArray): Int {
        require(buffer.isNotEmpty() && buffer.size % 2 == 0)
        val current = synchronized(lock) {
            if (stopped || closed) null else recorder
        } ?: return 0
        val count = current.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
        if (count >= 0) return count
        if (synchronized(lock) { stopped || closed }) return 0
        throw IOException("スマホのマイクから音声を取得できませんでした。")
    }

    override fun stop() {
        val current = synchronized(lock) {
            stopped = true
            recorder
        }
        // AudioRecord.stop() causes a blocking read on another thread to return.
        if (current != null) runCatching { current.stop() }
    }

    override fun close() {
        val current = synchronized(lock) {
            if (closed) return
            closed = true
            stopped = true
            recorder.also { recorder = null }
        }
        if (current != null) {
            try { runCatching { current.stop() } } finally { current.release() }
        }
    }

    private companion object { const val SAMPLE_RATE = 8_000 }
}
