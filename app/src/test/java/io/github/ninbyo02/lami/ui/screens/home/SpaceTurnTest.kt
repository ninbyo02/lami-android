package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.spaces.SpaceRepairSource
import io.github.ninbyo02.lami.spaces.SpaceRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpaceTurnTest {
    private val request = SpaceRequest("12345678-1234-4321-8765-1234567890ab", 2, "表示を更新して")
    private val question = Message(messageID = 10, chatId = 1, message = request.historyText(), isSendbyMe = true)
    private val answer = Message(messageID = 11, chatId = 1, message = "改版したコード", isSendbyMe = false)

    @Test
    fun retainsTheRequestWhenGenerationEndsBeforeAnAnswerIsStored() {
        assertEquals(SpaceTurn(question.messageID, request, null), latestSpaceTurn(listOf(question)))
    }

    @Test
    fun associatesOnlyAnAdjacentAnswerInTheSameChat() {
        assertEquals(SpaceTurn(question.messageID, request, answer), latestSpaceTurn(listOf(question, answer)))
        assertNull(latestSpaceTurn(listOf(question, answer.copy(chatId = 2))))

        val ordinaryQuestion = question.copy(messageID = 12, message = "通常の依頼")
        assertNull(latestSpaceTurn(listOf(question, ordinaryQuestion, answer.copy(messageID = 13))))
    }

    @Test
    fun keepsTheVersionToRepairSeparateFromTheVersionUsedToGuardSaving() {
        val repair = SpaceRepairSource(1, "12345678-1234-4321-8765-1234567890cd")
        val repairRequest = request.copy(repairSource = repair)
        val repairQuestion = question.copy(message = repairRequest.historyText())
        assertEquals(SpaceTurn(question.messageID, repairRequest, answer), latestSpaceTurn(listOf(repairQuestion, answer)))
        assertNull(SpaceRequest.decode(repairRequest.copy(baseVersion = 0).historyText()))
    }
}
