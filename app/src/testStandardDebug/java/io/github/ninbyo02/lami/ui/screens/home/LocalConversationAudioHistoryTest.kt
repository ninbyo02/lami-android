package io.github.ninbyo02.lami.ui.screens.home

import android.net.Uri
import com.google.ai.edge.litertlm.Content
import io.github.ninbyo02.lami.db.entity.Message
import java.io.File
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalConversationAudioHistoryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun restoresPreparedAudioAlongsideImagesAndLegacyAudio() {
        val attachments = temp.newFolder("chat_attachments")
        val image = File(attachments, "att_image.jpg")
        val legacyAudio = File(attachments, "audio-legacy/original.wav")
        val preparedAudio = File(attachments, "litert-audio-123_original.mp3.wav").apply {
            writeBytes(byteArrayOf(1))
        }
        val message = Message(
            chatId = 1,
            message = "Describe the attachments",
            isSendbyMe = true,
            attachmentUriStringsJson = JSONArray(
                listOf(image, legacyAudio, preparedAudio).map { it.toURI().toString() },
            ).toString(),
        )

        assertEquals(preparedAudio.absolutePath, message.localConversationAudioFilePath())
        assertNull(message.copy(
            attachmentUriStringsJson = null,
            attachmentUriString = Uri.fromFile(legacyAudio).toString(),
        ).localConversationAudioFilePath())

        val history = listOf(
            LocalConversationTurn(
                role = LocalConversationRole.USER,
                text = message.message,
                audioFilePath = message.localConversationAudioFilePath(),
            ),
            LocalConversationTurn(LocalConversationRole.MODEL, "I heard it."),
        )
        val preface = LocalConversationPolicy.conversationConfig(history).initialMessages.first().contents.contents
        assertEquals(message.message, (preface.single() as Content.Text).text)
        val restored = NpuImageInputPolicy.contents("What did you hear?", emptyList(), restoredTurns = history).contents
        assertEquals(preparedAudio.absolutePath, restored.filterIsInstance<Content.AudioFile>().single().absolutePath)
        val newAudio = temp.newFile("new.wav").apply { writeBytes(byteArrayOf(2)) }
        val replacement = NpuImageInputPolicy.contents("Listen again", emptyList(), newAudio.absolutePath, history).contents
        assertEquals(newAudio.absolutePath, replacement.filterIsInstance<Content.AudioFile>().single().absolutePath)
    }

    @Test
    fun keepsMissingAudioAndRestoresTheDefaultPrompt() {
        val missingAudio = File(temp.newFolder("chat_attachments"), "litert-audio-missing_original.wav.wav")
        val message = Message(
            chatId = 1,
            message = " ",
            isSendbyMe = true,
            attachmentUriString = Uri.fromFile(missingAudio).toString(),
        )
        val bounded = LocalConversationHistoryPolicy.bounded(listOf(
            LocalConversationTurn(
                role = LocalConversationRole.USER,
                text = message.message,
                audioFilePath = message.localConversationAudioFilePath(),
            ),
        ))

        assertEquals(missingAudio.absolutePath, bounded.single().audioFilePath)
        assertEquals(
            NpuImageInputPolicy.effectivePrompt("", hasImages = false, hasAudio = true),
            bounded.single().text,
        )
    }
}
