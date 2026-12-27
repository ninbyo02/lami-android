package io.github.ninbyo02.lami.tts

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal sealed interface ChatReadAlongPlayback {
    data object Waiting : ChatReadAlongPlayback
    data class Reading(val sentence: Int) : ChatReadAlongPlayback
    data object Ended : ChatReadAlongPlayback
}

/** One opt-in playback request, updated by the output that owns each utterance. */
internal class ChatReadAlongSpeech(val sentences: List<String>) {
    private val playback = MutableStateFlow<ChatReadAlongPlayback>(ChatReadAlongPlayback.Waiting)
    val state = playback.asStateFlow()

    fun onSentencePlayback(sentence: Int, playing: Boolean) {
        playback.update { previous ->
            when {
                previous == ChatReadAlongPlayback.Ended -> previous
                playing -> ChatReadAlongPlayback.Reading(sentence)
                previous == ChatReadAlongPlayback.Reading(sentence) -> ChatReadAlongPlayback.Waiting
                else -> previous
            }
        }
    }

    fun finish() {
        playback.value = ChatReadAlongPlayback.Ended
    }
}
