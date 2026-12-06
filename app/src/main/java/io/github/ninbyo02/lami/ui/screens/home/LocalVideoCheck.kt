package io.github.ninbyo02.lami.ui.screens.home

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import io.github.ninbyo02.lami.util.ChatAttachmentAudioPreparer
import io.github.ninbyo02.lami.util.ChatAttachmentVideoPreparer
import io.github.ninbyo02.lami.util.LocalChatVideoFrame
import io.github.ninbyo02.lami.util.LocalChatVideoPreparer
import io.github.ninbyo02.lami.viewmodels.VIDEO_PROBE_PROMPT
import io.github.ninbyo02.lami.viewmodels.VideoAudioProbeSample
import io.github.ninbyo02.lami.viewmodels.VideoProbeSample
import io.github.ninbyo02.lami.viewmodels.matchesVideoProbeAnswer
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal sealed interface LocalVideoCheckResult {
    data object Passed : LocalVideoCheckResult
    data class Failed(val detail: String) : LocalVideoCheckResult
}

internal class LocalVideoCheck(context: Context) {
    private val appContext = context.applicationContext
    private val preferences by lazy {
        appContext.getSharedPreferences("lami_local_video_check_v1", Context.MODE_PRIVATE)
    }

    fun hasPassed(configurationKey: String?): Boolean =
        !configurationKey.isNullOrBlank() && preferences.getBoolean(configurationKey, false)

    suspend fun run(
        configurationKey: String?,
        generate: suspend (prompt: String, imageFiles: List<File>) -> String,
    ): LocalVideoCheckResult {
        for (sample in VideoProbeSample.entries) {
            currentCoroutineContext().ensureActive()
            val result = checkSample(sample, generate)
            if (result is LocalVideoCheckResult.Failed) return result
        }

        return recordPass(configurationKey)
    }

    suspend fun runAudio(
        configurationKey: String?,
        generate: suspend (prompt: String, imageFiles: List<File>, audioFile: File) -> String,
    ): LocalVideoCheckResult {
        var video: File? = null
        var audio: File? = null
        var frames = emptyList<LocalChatVideoFrame>()
        try {
            val prepared = ChatAttachmentVideoPreparer.prepare(appContext, sampleUri(VideoAudioProbeSample.resourceId))
            video = prepared
            val soundtrack = ChatAttachmentAudioPreparer.prepareVideoAudio(appContext, prepared)
                ?: return LocalVideoCheckResult.Failed("サンプル動画から音声トラックを取り出せませんでした")
            audio = soundtrack
            frames = LocalChatVideoPreparer.prepare(appContext, prepared)
            if (frames.isEmpty()) {
                return LocalVideoCheckResult.Failed("サンプル動画の映像を読み込めませんでした")
            }
            val prompt = localVideoInferencePrompt(VideoAudioProbeSample.prompt, frames, hasVideoAudio = true)
            val reply = generate(prompt, frames.map { it.file }, soundtrack)
            currentCoroutineContext().ensureActive()
            return when {
                reply.isBlank() -> LocalVideoCheckResult.Failed("モデルの応答を取得できませんでした")
                VideoAudioProbeSample.matchesAnswer(reply) -> recordPass(configurationKey)
                else -> LocalVideoCheckResult.Failed("サンプル動画の音声から確認用の言葉を聞き取れませんでした")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return if (audio == null) LocalVideoCheckResult.Failed("サンプル動画の音声を読み込めませんでした")
            else LocalVideoCheckResult.Failed("ローカル推論で動画の音声を確認できませんでした")
        } catch (_: LinkageError) {
            return LocalVideoCheckResult.Failed("ローカル推論エンジンを起動できませんでした")
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                LocalChatVideoPreparer.deleteFrames(frames)
                audio?.delete()
                video?.delete()
            }
        }
    }

    private suspend fun recordPass(configurationKey: String?): LocalVideoCheckResult.Passed {
        currentCoroutineContext().ensureActive()
        if (!configurationKey.isNullOrBlank()) {
            withContext(Dispatchers.IO) {
                preferences.edit().putBoolean(configurationKey, true).commit()
            }
        }
        return LocalVideoCheckResult.Passed
    }

    private fun sampleUri(resourceId: Int): Uri = Uri.Builder()
        .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
        .authority(appContext.packageName)
        .appendPath(resourceId.toString())
        .build()

    private suspend fun checkSample(
        sample: VideoProbeSample,
        generate: suspend (prompt: String, imageFiles: List<File>) -> String,
    ): LocalVideoCheckResult {
        val source = sampleUri(sample.resourceId)
        var preparedVideo: File? = null
        var frames = emptyList<LocalChatVideoFrame>()
        try {
            val prepared = ChatAttachmentVideoPreparer.prepare(appContext, source)
            preparedVideo = prepared
            frames = LocalChatVideoPreparer.prepare(appContext, prepared)
            if (frames.size < 2) {
                return LocalVideoCheckResult.Failed("サンプル動画から複数の画像を取得できませんでした")
            }
            val reply = generate(localVideoInferencePrompt(VIDEO_PROBE_PROMPT, frames), frames.map { it.file })
            currentCoroutineContext().ensureActive()
            return when {
                reply.isBlank() -> LocalVideoCheckResult.Failed("モデルの応答を取得できませんでした")
                matchesVideoProbeAnswer(reply, sample) -> LocalVideoCheckResult.Passed
                else -> LocalVideoCheckResult.Failed("サンプル動画から映像の順序を確認できませんでした")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return if (frames.isEmpty()) LocalVideoCheckResult.Failed("サンプル動画を読み込めませんでした")
            else LocalVideoCheckResult.Failed("ローカル推論で動画を確認できませんでした")
        } catch (_: LinkageError) {
            return LocalVideoCheckResult.Failed("ローカル推論エンジンを起動できませんでした")
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                try {
                    LocalChatVideoPreparer.deleteFrames(frames)
                } finally {
                    preparedVideo?.delete()
                }
            }
        }
    }
}
