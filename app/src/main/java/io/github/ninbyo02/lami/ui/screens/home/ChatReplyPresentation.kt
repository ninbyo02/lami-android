package io.github.ninbyo02.lami.ui.screens.home

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Observes the first rendered reply independently of speech readiness. */
@Stable
internal class ChatReplyPresentation {
    var trackedMessageId by mutableStateOf<Int?>(null)
        private set
    private var lastPresentedMessageId: Int? = null

    fun track(messageId: Int) { trackedMessageId = messageId }

    fun markFirstPresentation(messageId: Int): Boolean {
        if (messageId != trackedMessageId || messageId == lastPresentedMessageId) return false
        lastPresentedMessageId = messageId
        return true
    }
}
