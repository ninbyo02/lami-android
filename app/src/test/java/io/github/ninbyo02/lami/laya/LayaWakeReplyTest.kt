package io.github.ninbyo02.lami.laya

import com.google.gson.JsonParser
import io.github.ninbyo02.lami.tts.WAKE_REPLY_PHRASES
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LayaWakeReplyTest {
    @Test
    fun wakeWordAloneCanOnlyChooseAReplyThatInvitesSpeech() {
        val input = requireNotNull(layaWakeReplyInput(null))
        assertEquals(WAKE_WORD_ONLY, input)
        assertEquals(input, layaWakeReplyInput("  "))
        assertEquals(LayaWakeReply.INVITE, selectLayaWakeReply(input, floatArrayOf(9f, 8f, 5f, 2f, 1f)))
        assertEquals(LayaWakeReply.POLITE, selectLayaWakeReply(input, floatArrayOf(9f, 8f, 2f, 5f, 1f)))
    }

    @Test
    fun completeRequestsUseTheBestAcknowledgementEvenWhenAnInvitationScoresHigher() {
        val input = requireNotNull(layaWakeReplyInput(" 明日の天気を教えて "))
        assertEquals("Recognized utterance: 明日の天気を教えて", input)
        assertEquals(LayaWakeReply.ACKNOWLEDGE, selectLayaWakeReply(input, floatArrayOf(3f, 1f, 7f, 8f, 9f)))
        assertEquals(LayaWakeReply.WARM, selectLayaWakeReply(input, floatArrayOf(1f, 3f, 7f, 8f, 9f)))
    }

    @Test
    fun overlongUtterancesAndInvalidScoresHaveNoModelChoice() {
        assertNull(layaWakeReplyInput("あ".repeat(121)))
        assertNull(selectLayaWakeReply(WAKE_WORD_ONLY, FloatArray(4)))
        assertNull(selectLayaWakeReply(WAKE_WORD_ONLY, floatArrayOf(0f, 0f, Float.NaN, 0f, 0f)))
    }

    @Test
    fun modelChoicesMatchTheProtocolAndUseBundledPhrases() {
        val protocolPath = File("../tools/laya-tokenizer/wake-reply-protocol.json")
        val protocol = JsonParser.parseString(protocolPath.readText()).asJsonObject
        val actions = protocol.getAsJsonArray("actions").map { it.asString }
        assertEquals(LayaWakeReply.entries.map { it.name.lowercase() }, actions)
        val criteria = protocol.getAsJsonObject("question").getAsJsonObject("criteria")
        for ((index, choice) in LayaWakeReply.entries.withIndex()) {
            assertTrue(choice.phrase in WAKE_REPLY_PHRASES)
            assertTrue(criteria.get(actions[index]).asString.startsWith(choice.phrase))
        }
        assertEquals(LayaWakeReply.entries.size, layaWakeReplyPrompt.markerPositions.size)
    }
}
