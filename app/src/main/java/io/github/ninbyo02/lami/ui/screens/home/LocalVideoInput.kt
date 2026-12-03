package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.util.LocalChatVideoFrame
import io.github.ninbyo02.lami.util.LocalChatVideoPreparer
import java.util.Locale

internal const val LOCAL_VIDEO_FAILURE_MESSAGE = "動画を含むローカル推論に失敗しました。モデルと動画を確認して、再送してください。"

internal fun localVideoFrameLimit(existingImages: Int, maxImages: Int): Int =
    (maxImages - existingImages).coerceIn(0, LocalChatVideoPreparer.MAX_FRAMES)

internal fun localVideoInferencePrompt(
    prompt: String,
    frames: List<LocalChatVideoFrame>,
    hasVideoAudio: Boolean = false,
): String {
    if (frames.isEmpty()) return prompt
    val timestamps = frames.joinToString("、") {
        String.format(Locale.ROOT, "%.2f秒", it.timestampMs / 1000.0)
    }
    val audioDescription = if (hasVideoAudio) {
        "音声入力はこの動画の音声トラックです。"
    } else {
        "動画内の音声は入力されていません。"
    }
    return "$prompt\n\n添付画像の最後の${frames.size}枚は、動画から時刻順に抽出した静止画です。" +
        "抽出時刻の目安は $timestamps です。$audioDescription"
}
