package io.github.ninbyo02.lami.ui.screens.home

import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import io.github.ninbyo02.lami.npu.Qairt244ModelPathResolver
import java.io.File

internal object NpuImageInputPolicy {
    const val MAX_IMAGES = 10
    const val DEFAULT_PROMPT = "この画像について説明して。"
    const val FAILURE_MESSAGE = "画像を含むローカル推論に失敗しました。選択中のモデルと画像を確認して、再送してください。"
    const val AUDIO_FAILURE_MESSAGE = "音声を含むローカル推論に失敗しました。選択中のモデルと添付ファイルを確認して、再送してください。"

    fun isSm8750Package(modelPath: String?): Boolean =
        !modelPath.isNullOrBlank() && Qairt244ModelPathResolver.isRequiredSm8750ModelPath(modelPath)

    fun effectivePrompt(prompt: String, hasImages: Boolean, hasAudio: Boolean = false): String =
        prompt.trim().ifBlank {
            when {
                hasImages && hasAudio -> "添付した画像と音声の内容を説明してください。"
                hasImages -> DEFAULT_PROMPT
                hasAudio -> "この音声の内容を教えてください。"
                else -> ""
            }
        }

    fun contents(
        prompt: String,
        imageFilePaths: List<String>,
        audioFilePath: String? = null,
        restoredTurns: List<LocalConversationTurn> = emptyList(),
    ): Contents {
        val text = effectivePrompt(prompt, imageFilePaths.isNotEmpty(), hasAudio = audioFilePath != null)
        require(text.isNotBlank()) { "Empty message" }
        // LiteRT-LM 0.11 prefill consumes attachment files only from the current message.
        val userTurns = restoredTurns.filter { it.role == LocalConversationRole.USER }
        val restoredImages = if (imageFilePaths.isEmpty()) {
            userTurns.lastOrNull { it.imageFilePaths.isNotEmpty() }?.imageFilePaths.orEmpty()
        } else {
            emptyList()
        }
        val restoredAudio = if (audioFilePath == null) {
            userTurns.lastOrNull { it.audioFilePath != null }?.audioFilePath
        } else {
            null
        }
        require(imageFilePaths.size + restoredImages.size <= MAX_IMAGES) { "Too many images" }
        return Contents.of(buildList {
            if (restoredImages.isNotEmpty()) {
                add(Content.Text("直近の会話に添付された画像です。\n"))
                restoredImages.forEach { add(Content.ImageFile(checkedFilePath(it, "image"))) }
            }
            if (restoredAudio != null) {
                add(Content.Text("直近の会話に添付された音声です。\n"))
                add(Content.AudioFile(checkedFilePath(restoredAudio, "audio")))
            }
            add(Content.Text(text))
            imageFilePaths.forEach { add(Content.ImageFile(checkedFilePath(it, "image"))) }
            if (audioFilePath != null) add(Content.AudioFile(checkedFilePath(audioFilePath, "audio")))
        })
    }

    private fun checkedFilePath(path: String, type: String): String {
        val file = File(path)
        require(file.isAbsolute && file.isFile && file.canRead() && file.length() > 0) { "Attachment $type unavailable" }
        return file.absolutePath
    }
}
