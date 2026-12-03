package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.ninbyo02.lami.tts.LamiSelectedVoiceEngine

/** One capture for speech state that shares the same chat-scoped remember lifetime. */
@Stable
internal class ChatStreamingSpeechState {
    val replyPresentation = ChatReplyPresentation()
    var stopButtonOwnerAssistantMessageId by mutableStateOf<Int?>(null)
    var stopButtonOwnerSetAtMs by mutableStateOf<Long?>(null)
    var streamingSpeechLastConsumedLength by mutableStateOf(0)
    var streamingQwenSpeechPrefix by mutableStateOf<String?>(null)
    var streamingQwenSpeechCancelled by mutableStateOf(false)
    var streamingSpeechStartedForMessageId by mutableStateOf<Int?>(null)
    var isStreamingSentencePlaybackActive by mutableStateOf(false)

    fun appendReplySpeech(controller: LamiSelectedVoiceEngine, messageId: Int, text: String) {
        controller.appendReplySpeech(messageId, text)
    }

    fun speakReply(controller: LamiSelectedVoiceEngine, messageId: Int?, text: String) {
        if (messageId != null) {
            controller.speakForReply(messageId, text)
        } else {
            controller.speak(text)
        }
    }
}
