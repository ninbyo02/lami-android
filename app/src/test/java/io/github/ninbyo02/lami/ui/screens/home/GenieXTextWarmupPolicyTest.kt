package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.db.entity.Message
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GenieXTextWarmupPolicyTest {
    private fun row(attachment: String? = null, attachments: String? = null) =
        Message(chatId = 1, message = "本文", isSendbyMe = true,
            attachmentUriString = attachment, attachmentUriStringsJson = attachments)

    @Test fun textChatAndEmptyAttachmentArraysCanPrepareWeights() {
        assertTrue(shouldPrewarmGenieXText(false, emptyList()))
        assertTrue(shouldPrewarmGenieXText(false, listOf(row(), row(attachments = " [] "))))
    }

    @Test fun newMediaDraftDoesNotStartAnUnneededTextModelLoad() {
        assertFalse(shouldPrewarmGenieXText(true, emptyList()))
    }

    @Test fun recentMediaHistoryKeepsTheExistingProjectorRoute() {
        assertFalse(shouldPrewarmGenieXText(false, listOf(row(attachment = "file:///image.jpg"))))
        assertFalse(shouldPrewarmGenieXText(false, listOf(row(attachments = "[\"file:///audio.wav\"]"))))
    }

    @Test fun mediaOutsideTheHistoryWindowDoesNotBlockTextPreparation() {
        val history = listOf(row(attachment = "file:///old.jpg")) +
            List(LocalConversationHistoryPolicy.MAX_HISTORY_MESSAGES) { row() }
        assertTrue(shouldPrewarmGenieXText(false, history))
    }
}
