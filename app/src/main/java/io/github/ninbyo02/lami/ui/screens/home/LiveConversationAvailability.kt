package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.ui.components.InferenceTarget

internal fun liveConversationAvailable(
    selected: InferenceTarget, saved: InferenceTarget, hasChat: Boolean,
    localAvailable: Boolean, serverModelSelected: Boolean,
): Boolean = selected == saved && hasChat &&
    (if (selected == InferenceTarget.LOCAL) localAvailable else serverModelSelected)

internal fun liveAudioOnlyPrompt(text: String): String =
    "現在は音声の文字起こしだけで会話しています。画像は添付されていません。" +
        "今見えているものを説明したり、映像から確認したと述べたりしないでください。\n\n" + text
