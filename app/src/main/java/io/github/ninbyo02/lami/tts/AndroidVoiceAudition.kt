package io.github.ninbyo02.lami.tts

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.annotation.MainThread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.ceil

internal fun androidAuditionModels(context: Context): List<VoiceAuditionModel> {
    val services = context.packageManager.queryIntentServices(
        Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE),
        0,
    )
    return listOf(
        VoiceAuditionModel(
            id = ANDROID_VOICE_MODEL_ID,
            label = "Android 標準TTS",
            detail = "端末内の日本語音声 · 区切りごとに合成後再生",
            unavailableReason = "Android の音声合成エンジンが見つかりません".takeIf { services.isEmpty() },
            open = { AndroidVoiceAuditionSession(context.applicationContext) },
            splitText = VoiceAuditionTextChunks::split,
        ),
    )
}

internal fun TextToSpeech.offlineJapaneseVoice(): Voice? {
    val current = voice
    return voices.orEmpty()
        .filter { it.locale.language == Locale.JAPANESE.language && !it.isNetworkConnectionRequired &&
            TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty() }
        .maxWithOrNull(compareBy({ it == current }, { it.quality }, { -it.latency }, { it.name }))
}

internal fun openRoutedAndroidSpeechSession(context: Context, requireOfflineJapanese: Boolean, rate: Float, pitch: Float): LamiResidentPcmSession =
    AndroidVoiceAuditionSession(context.applicationContext, requireOfflineJapanese, rate, pitch)

private class AndroidVoiceAuditionSession @MainThread constructor(
    private val context: Context,
    private val requireOfflineJapanese: Boolean = true,
    private val rate: Float = AndroidTtsController.DEFAULT_SPEECH_RATE,
    private val pitch: Float = AndroidTtsController.DEFAULT_PITCH,
) : LamiResidentPcmSession {
    private val initialization = CompletableDeferred<Int>()
    private val engine = TextToSpeech(context) { initialization.complete(it) }
    private var voicePrepared = false
    private var active: AndroidPcmSynthesis? = null
    private var closed = false

    override suspend fun prewarm() = withContext(Dispatchers.Main.immediate) {
        check(!closed)
        prepareVoice()
    }

    override suspend fun synthesize(text: String): FloatArray = withContext(Dispatchers.IO) {
        LamiPostalPronunciation.prepare(context.cacheDir)
        val spoken = LamiContextualPronunciation.render(
            LamiPostalPronunciation.renderIfPrepared(JisX0213SpeechText.normalize(text, forSynthesis = true)),
        )
        val output = File.createTempFile("voice-audition-", ".wav", context.cacheDir)
        val request = AndroidPcmSynthesis(output.name)
        var synthesized = false
        try {
            withContext(Dispatchers.Main.immediate) {
                check(!closed && active == null)
                active = request
                prepareVoice()
                // File synthesis supplies PCM callbacks without playing through the system TTS service.
                check(engine.setOnUtteranceProgressListener(request) == TextToSpeech.SUCCESS &&
                    engine.synthesizeToFile(spoken, Bundle(), output, output.name) == TextToSpeech.SUCCESS) {
                    "Android TTS の音声合成を開始できませんでした"
                }
            }
            val pcm = checkNotNull(withTimeoutOrNull(30_000) { request.result.await() }) {
                "Android TTS の音声合成がタイムアウトしました"
            }
            synthesized = true
            pcm.toAuditionSamples().also(LamiPcmContract::validate)
        } finally {
            withContext(NonCancellable) {
                withContext(Dispatchers.Main.immediate) {
                    if (active === request) {
                        if (!synthesized) cancel()
                        active = null
                    }
                }
                output.delete()
            }
        }
    }

    private suspend fun prepareVoice() {
        if (voicePrepared) return
        check(withTimeoutOrNull(10_000) { initialization.await() } == TextToSpeech.SUCCESS) {
            "Android TTS を初期化できませんでした"
        }
        if (requireOfflineJapanese) {
            val voice = engine.offlineJapaneseVoice()
            check(voice != null && engine.setVoice(voice) == TextToSpeech.SUCCESS) {
                "Android TTS のオフライン日本語音声が見つかりません。端末の読み上げ設定で日本語音声を追加してください"
            }
        } else {
            check(engine.setLanguage(Locale.JAPANESE) >= TextToSpeech.LANG_AVAILABLE) { "Android TTS の日本語音声が見つかりません" }
        }
        check(engine.setSpeechRate(rate) == TextToSpeech.SUCCESS && engine.setPitch(pitch) == TextToSpeech.SUCCESS) {
            "Android TTS の読み上げ設定を適用できませんでした"
        }
        voicePrepared = true
    }

    @MainThread
    override fun cancel() {
        active?.result?.cancel()
        if (!closed) engine.stop()
    }

    override suspend fun close() = withContext(Dispatchers.Main.immediate) {
        if (!closed) {
            cancel()
            engine.shutdown()
            closed = true
        }
    }
}

internal class AndroidPcmSynthesis(private val id: String) : UtteranceProgressListener() {
    val result = CompletableDeferred<AndroidSynthesizedPcm>()
    private val bytes = ByteArrayOutputStream()
    private var format: AndroidPcmFormat? = null

    override fun onStart(utteranceId: String?) = Unit

    @Synchronized
    override fun onBeginSynthesis(utteranceId: String?, sampleRateInHz: Int, audioFormat: Int, channelCount: Int) {
        if (utteranceId != id || result.isCompleted) return
        val sampleBytes = when (audioFormat) {
            AudioFormat.ENCODING_PCM_8BIT -> 1
            AudioFormat.ENCODING_PCM_16BIT -> 2
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            else -> 0
        }
        if (sampleRateInHz !in 8_000..96_000 || sampleBytes == 0 || channelCount !in 1..2) {
            result.completeExceptionally(IllegalStateException("Android TTS の音声形式に対応していません"))
            return
        }
        format = AndroidPcmFormat(sampleRateInHz, audioFormat, channelCount, sampleBytes)
    }

    @Synchronized
    override fun onAudioAvailable(utteranceId: String?, audio: ByteArray) {
        if (utteranceId != id || result.isCompleted) return
        val pcm = format ?: return
        if (audio.size > pcm.maxBytes - bytes.size()) {
            result.completeExceptionally(IllegalStateException("Android TTS の生成音声が長すぎます"))
            return
        }
        bytes.write(audio)
    }

    @Synchronized
    override fun onDone(utteranceId: String?) {
        if (utteranceId != id || result.isCompleted) return
        val pcm = format
        if (pcm == null || bytes.size() == 0 || bytes.size() % pcm.frameBytes != 0) {
            result.completeExceptionally(IllegalStateException("Android TTS の生成音声を取得できませんでした"))
            return
        }
        result.complete(AndroidSynthesizedPcm(pcm, bytes.toByteArray()))
    }

    @Deprecated("Deprecated by Android; kept for compatibility with older TTS callbacks.")
    override fun onError(utteranceId: String?) = onError(utteranceId, TextToSpeech.ERROR)

    override fun onError(utteranceId: String?, errorCode: Int) {
        if (utteranceId == id) {
            result.completeExceptionally(IllegalStateException("Android TTS の音声合成に失敗しました ($errorCode)"))
        }
    }

    override fun onStop(utteranceId: String?, interrupted: Boolean) {
        if (utteranceId == id) {
            result.completeExceptionally(IllegalStateException("Android TTS の音声合成が中断されました"))
        }
    }
}

internal data class AndroidPcmFormat(val rate: Int, val encoding: Int, val channels: Int, val sampleBytes: Int) {
    val frameBytes = channels * sampleBytes
    val maxBytes = rate * frameBytes * 30
}

internal data class AndroidSynthesizedPcm(val format: AndroidPcmFormat, val bytes: ByteArray) {
    fun toAuditionSamples(): FloatArray {
        val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val mono = FloatArray(bytes.size / format.frameBytes) {
            var sum = 0f
            repeat(format.channels) {
                sum += when (format.encoding) {
                    AudioFormat.ENCODING_PCM_8BIT -> ((input.get().toInt() and 0xff) - 128) / 128f
                    AudioFormat.ENCODING_PCM_16BIT -> input.short / 32768f
                    else -> input.float.coerceIn(-1f, 1f)
                }
            }
            sum / format.channels
        }
        val targetRate = LamiPcmContract.SAMPLE_RATE
        if (format.rate == targetRate) return mono
        val ratio = format.rate.toDouble() / targetRate
        val frames = (mono.size.toLong() * targetRate / format.rate).toInt().coerceAtLeast(1)
        return FloatArray(frames) { frame ->
            val start = frame * ratio
            val first = start.toInt().coerceAtMost(mono.lastIndex)
            if (ratio < 1) {
                val fraction = (start - first).toFloat()
                val next = mono[(first + 1).coerceAtMost(mono.lastIndex)]
                mono[first] * (1 - fraction) + next * fraction
            } else {
                val end = (start + ratio).coerceAtMost(mono.size.toDouble())
                var weighted = 0.0
                for (index in first until ceil(end).toInt()) {
                    val overlap = minOf(index + 1.0, end) - maxOf(index.toDouble(), start)
                    weighted += mono[index] * overlap
                }
                (weighted / (end - start)).toFloat().coerceIn(-1f, 1f)
            }
        }
    }
}
