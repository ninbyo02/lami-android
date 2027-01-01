package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.geniex.GenieXRequestLimits
import io.github.ninbyo02.lami.geniex.GenieXTurn
import io.github.ninbyo02.lami.geniex.decodeGenieXTurns
import io.github.ninbyo02.lami.geniex.toRequestJson
import java.io.File
import java.io.RandomAccessFile
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GenieXChatInputTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun followUpRetainsTheMostRecentImageAndAudio() {
        val image = attachment("image.jpg")
        val audio = attachment("audio.wav")
        val current = GenieXTurn("user", "What did it say?")
        val previous = mediaMessage(image, audio)
        val result = buildGenieXConversation(listOf(previous, reply), current, imageSupported = true, audioSupported = true)
        assertEquals(image.absolutePath, result.first().imagePath)
        assertEquals(audio.absolutePath, result.first().audioPath)
        assertEquals(current, result.last())
    }

    @Test
    fun recordedVideoIsNeverReplayedAsAnImage() {
        val video = temp.newFile("recording.mp4")
        val image = attachment("image.jpg")
        val current = GenieXTurn("user", "Continue")
        val result = buildGenieXConversation(
            listOf(mediaMessage(video, image), reply),
            current,
            imageSupported = true,
            audioSupported = false,
        )
        assertEquals(image.absolutePath, result.first().imagePath)
    }

    @Test
    fun newAttachmentAndTextOnlyModelsDoNotResendOlderMedia() {
        val image = attachment("image.jpg")
        val audio = attachment("audio.mp3")
        val history = listOf(mediaMessage(image, audio), reply)
        val newImage = GenieXTurn("user", "Describe this", imagePath = image.absolutePath)
        val followUp = GenieXTurn("user", "Continue")
        for (turn in listOf(
            buildGenieXConversation(history, newImage, imageSupported = true, audioSupported = true).first(),
            buildGenieXConversation(history, followUp, imageSupported = false, audioSupported = false).first(),
        )) {
            assertNull(turn.imagePath)
            assertNull(turn.audioPath)
        }
    }

    @Test
    fun videoFramesStayInOrderInOneUserTurnAndSuppressOlderMedia() {
        val oldImage = temp.newFile("old.jpg")
        val oldAudio = temp.newFile("old.wav")
        val framePaths = listOf("/frames/02.jpg", "/frames/01.jpg", "/frames/03.jpg")
        val current = GenieXTurn("user", "Describe this video", imagePaths = framePaths)

        val turns = buildGenieXConversation(
            listOf(mediaMessage(oldImage, oldAudio)), current,
            imageSupported = true, audioSupported = true,
        )

        val restored = decodeGenieXTurns(turns.toRequestJson()).single()
        assertEquals("Describe the attachments\n\nDescribe this video", restored.text)
        assertEquals(framePaths, restored.orderedImagePaths)
        assertNull(restored.imagePath)
        assertNull(restored.audioPath)
    }

    @Test
    fun legacySingleImageAndAudioPayloadKeepsTheSameFields() {
        val legacy = """[{"role":"user","text":"Describe this","image":"/image.jpg","audio":"/audio.wav"}]"""
        val turn = decodeGenieXTurns(legacy).single()

        assertEquals(listOf("/image.jpg"), turn.orderedImagePaths)
        assertEquals("/audio.wav", turn.audioPath)
        val encoded = JSONArray(listOf(turn).toRequestJson()).getJSONObject(0)
        assertEquals("/image.jpg", encoded.getString("image"))
        assertEquals("/audio.wav", encoded.getString("audio"))
        assertNull(encoded.optJSONArray("images"))
    }

    @Test
    fun aStoppedReplyStillProducesAlternatingRoles() {
        val previous = Message(chatId = 1, message = "First prompt", isSendbyMe = true)
        val current = GenieXTurn("user", "Second prompt")
        val turns = buildGenieXConversation(listOf(previous), current, imageSupported = false, audioSupported = false)
        assertEquals(listOf(GenieXTurn("user", "First prompt\n\nSecond prompt")), turns)
    }

    @Test
    fun longCurrentInputIsRejectedWithoutTruncatingIt() {
        val current = GenieXTurn("user", "あ".repeat(GenieXRequestLimits.MAX_TURN_CHARS + 1))
        val failure = assertThrows(IllegalArgumentException::class.java) {
            buildGenieXProductConversation(emptyList(), current, false, false, current.text, false)
        }
        assertEquals(GenieXRequestLimits.TURN_SIZE_ERROR, failure.message)
    }

    @Test
    fun mergedTurnsKeepTheSeparatorInsideTheHistoryBudget() {
        val previous = Message(chatId = 1, message = "a".repeat(2_999), isSendbyMe = true)
        val current = GenieXTurn("user", "b")
        assertEquals(listOf(current), buildGenieXConversation(listOf(previous), current, false, false))
    }

    @Test
    fun anOversizedOldAttachmentDoesNotPreventATextFollowUp() {
        val image = temp.newFile("large.jpg")
        RandomAccessFile(image, "rw").use { it.setLength(GenieXRequestLimits.MAX_IMAGE_BYTES + 1) }
        val current = GenieXTurn("user", "Follow up")
        val turns = buildGenieXConversation(listOf(mediaMessage(image), reply), current, true, false)
        assertNull(turns.first().imagePath)
        assertEquals(current, turns.last())
    }

    @Test
    fun ordinaryProductChatUsesSystemGuidanceAndPreservesHistoryAndUserMessage() {
        val first = Message(chatId = 1, message = "こんにちは", isSendbyMe = true)
        val current = GenieXTurn("user", "おはよう")
        val turns = buildGenieXProductConversation(listOf(first, reply), current, false, false, current.text, false)
        assertEquals(listOf("system", "user", "assistant", "user"), turns.map { it.role })
        assertEquals(NaturalConversationPolicy.forLocalChat(current.text), turns.first().text)
        assertEquals(current, turns.last())
        assertEquals(first.message, turns[1].text)
        assertEquals(reply.message, turns[2].text)
        assertEquals(turns, decodeGenieXTurns(turns.toRequestJson()))
    }

    @Test
    fun ordinaryProductTaskDoesNotBecomeAStandaloneGreeting() {
        val current = GenieXTurn("user", "こんにちは、二次方程式を解いて")
        val turns = buildGenieXProductConversation(emptyList(), current, false, false, current.text, false)
        assertEquals(NaturalConversationPolicy.LOCAL_INSTRUCTIONS, turns.first().text)
        assertEquals(current, turns.last())
    }

    @Test
    fun ordinaryProductGuidanceIsReservedInsideExistingHistoryBudget() {
        val old = Message(chatId = 1, message = "a".repeat(2800), isSendbyMe = true)
        val current = GenieXTurn("user", "今日は仕事で疲れた")
        val turns = buildGenieXProductConversation(listOf(old, reply), current, false, false, current.text, false)
        org.junit.Assert.assertTrue(turns.sumOf { it.text.length } <= 3000)
        assertEquals(current, turns.last())
        assertEquals(NaturalConversationPolicy.LOCAL_INSTRUCTIONS, turns.first().text)
        val longTurn = GenieXTurn("user", "a".repeat(3000))
        assertEquals(listOf(longTurn), buildGenieXProductConversation(emptyList(), longTurn, false, false, longTurn.text, false))
    }

    @Test
    fun contextualAndLiveAndMediaProductRoutesAreNotReplaced() {
        val current = GenieXTurn("user", "こんにちは")
        val normal = buildGenieXConversation(emptyList(), current, false, false)
        assertEquals(normal, buildGenieXProductConversation(emptyList(), current, false, false, null, false))
        assertEquals(liveConversationGenieXTurns(normal),
            buildGenieXProductConversation(emptyList(), current, false, false, null, true))
        val image = attachment("recent.jpg")
        val history = listOf(mediaMessage(image), reply)
        val priorMedia = buildGenieXConversation(history, current, true, false)
        assertEquals(priorMedia, buildGenieXProductConversation(history, current, true, false, current.text, false))
        val newMedia = current.copy(imagePath = image.absolutePath)
        assertEquals(listOf(newMedia),
            buildGenieXProductConversation(emptyList(), newMedia, true, false, current.text, false))
    }

    private val reply = Message(chatId = 1, message = "My answer", isSendbyMe = false)

    private fun attachment(name: String): File = temp.newFile(name).apply { writeText("test attachment") }

    private fun mediaMessage(vararg files: File) = Message(
        chatId = 1, message = "Describe the attachments", isSendbyMe = true,
        attachmentUriStringsJson = JSONArray(files.map { it.toURI().toString() }).toString(),
    )
}
