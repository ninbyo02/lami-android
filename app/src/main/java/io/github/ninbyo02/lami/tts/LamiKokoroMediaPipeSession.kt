package io.github.ninbyo02.lami.tts

import android.content.Context
import com.google.mediapipe.tasks.audio.texttospeech.SynthesisOptions
import com.google.mediapipe.tasks.audio.texttospeech.TextToSpeech
import com.google.mediapipe.tasks.audio.texttospeech.TextToSpeechOptions
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Local Kokoro synthesis through the MediaPipe tasks-audio 1.2.2 API. */
internal class LamiKokoroMediaPipeSession(
    private val context: Context,
    private val bundle: TrainedKokoroBundle,
) : LamiResidentPcmSession {
    private val dispatcher = Executors.newSingleThreadExecutor { task ->
        Thread(task, "LamiKokoroMediaPipe").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val mutex = Mutex()
    private val engineLock = Any()
    private val closing = AtomicBoolean()
    private var engine: TextToSpeech? = null

    override suspend fun prewarm() {
        withContext(dispatcher) { mutex.withLock { ensureLoaded() } }
    }

    override suspend fun synthesize(text: String): FloatArray {
        val chunks = mutableListOf<FloatArray>()
        stream(text) { chunks += it }
        if (chunks.size == 1) return chunks.single()
        return FloatArray(chunks.sumOf { it.size }).also { output ->
            var offset = 0
            for (chunk in chunks) {
                chunk.copyInto(output, offset)
                offset += chunk.size
            }
        }
    }

    override suspend fun stream(text: String, emit: suspend (FloatArray) -> Unit) {
        withContext(dispatcher) {
            mutex.withLock {
                val active = ensureLoaded()
                val options = SynthesisOptions(voiceId = TrainedKokoroBundle.VOICE_ID, locale = TrainedKokoroBundle.LOCALE)
                var sampleCount = 0
                var voiced = false
                try {
                    active.synthesizeStream(text, options).collect { chunk ->
                        currentCoroutineContext().ensureActive()
                        val samples = chunk.samples
                        if (samples.isEmpty()) return@collect
                        require(chunk.sampleRateHz == LamiPcmContract.SAMPLE_RATE) {
                            "Kokoroの音声サンプルレートに対応していません。"
                        }
                        require(samples.size <= LamiPcmContract.SAMPLE_RATE * 30 - sampleCount) {
                            "Kokoroで一度に読み上げられる音声の長さを超えています。"
                        }
                        require(samples.all { it.isFinite() && it in -1f..1f }) { "Kokoroの音声データが不正です。" }
                        sampleCount += samples.size
                        voiced = voiced || samples.any { kotlin.math.abs(it) > 0.00001f }
                        emit(samples.copyOf())
                    }
                    require(voiced) { "Kokoroが音声を生成しませんでした。" }
                } catch (cancelled: CancellationException) {
                    cancel()
                    throw cancelled
                }
            }
        }
    }

    private suspend fun ensureLoaded(): TextToSpeech {
        check(!closing.get()) { "Kokoroの音声エンジンは終了しています。" }
        val request = currentCoroutineContext()
        request.ensureActive()
        engine?.let { return it }
        bundle.verify { request.ensureActive() }
        val cache = context.cacheDir.resolve("kokoro_litert/${bundle.sha256}")
        check(cache.isDirectory || cache.mkdirs()) { "Kokoroのキャッシュを作成できませんでした。" }
        val options = TextToSpeechOptions(
            baseOptions = BaseOptions.builder().setModelAssetPath(bundle.file.absolutePath)
                .setDelegate(Delegate.CPU).build(),
            defaultVoiceId = TrainedKokoroBundle.VOICE_ID,
            defaultLocale = TrainedKokoroBundle.LOCALE,
            speakingRate = 1f,
            targetBucket = 0,
            cacheDirectory = cache.absolutePath,
        )
        val loaded = TextToSpeech.create(options)
        try {
            request.ensureActive()
            require(loaded.listVoices().any {
                it.voiceId == TrainedKokoroBundle.VOICE_ID && it.sampleRateHz == LamiPcmContract.SAMPLE_RATE
            }) { "Kokoroのラミィ調整版の音声を読み込めませんでした。" }
            synchronized(engineLock) {
                if (closing.get()) throw CancellationException("Kokoro session closed")
                engine = loaded
            }
            return loaded
        } finally {
            if (engine !== loaded) loaded.close()
        }
    }

    override fun cancel() {
        // This can run while the synthesis thread is waiting on a native chunk.
        synchronized(engineLock) { engine?.let { runCatching { it.cancel() } } }
    }

    override suspend fun close() {
        if (!closing.compareAndSet(false, true)) return
        cancel()
        try {
            withContext(NonCancellable + dispatcher) {
                mutex.withLock {
                    val active = synchronized(engineLock) { engine.also { engine = null } }
                    active?.close()
                }
            }
        } finally {
            dispatcher.close()
        }
    }
}
