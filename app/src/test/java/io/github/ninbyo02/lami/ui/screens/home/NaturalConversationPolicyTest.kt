package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.conversation.ConversationStyleSelection
import org.junit.Assert.*
import org.junit.Test

class NaturalConversationPolicyTest {
    @Test fun ordinaryRemoteChatUsesPolicy() {
        assertEquals(NaturalConversationPolicy.REMOTE_INSTRUCTIONS, NaturalConversationPolicy.forRemote(null, false))
    }
    @Test fun preservesSpecializedRolesAndCodex() {
        assertEquals("special", NaturalConversationPolicy.forRemote("special", false))
        assertNull(NaturalConversationPolicy.forRemote(null, true))
        assertEquals("special", NaturalConversationPolicy.forRemote("special", true))
    }
    @Test fun livePolicyKeepsVerifiedExecutionResultsRule() {
        assertTrue(LIVE_CONVERSATION_INSTRUCTIONS.contains(NaturalConversationPolicy.GUIDANCE))
        assertTrue(LIVE_CONVERSATION_INSTRUCTIONS.contains("アプリが渡した実行結果だけ"))
    }
    @Test fun standaloneGreetingsSelectOnlyGuidance() {
        val cases = mapOf("おはよう" to "朝の挨拶", "おはよー！" to "朝の挨拶",
            "こんにちは" to "昼の挨拶", "こんばんは" to "夜の挨拶",
            "ただいま" to "帰宅の挨拶", "ありがとう。" to "感謝の言葉",
            "おやすみなさい" to "就寝の挨拶", "行ってきます" to "出発の挨拶",
            "またね" to "別れの挨拶")
        cases.forEach { (prompt, kind) ->
            assertEquals(kind, NaturalConversationPolicy.socialKind(prompt))
            val instruction = NaturalConversationPolicy.forRemote(null, false, prompt)!!
            assertTrue(instruction.contains(kind))
            assertTrue(instruction.contains("質問を付けず"))
        }
    }

    @Test fun reciprocalGreetingUsesSpecificExampleWithoutReplacingModelReply() {
        val cases = mapOf(
            "ただいま" to "おかえりなさい",
            "おやすみなさい" to "おやすみなさい",
            "行ってきます" to "行ってらっしゃい",
        )
        cases.forEach { (prompt, example) ->
            val guide = NaturalConversationPolicy.forLocalChat(prompt)
            assertEquals(guide, NaturalConversationPolicy.forRemote(null, false, prompt))
            assertTrue(guide.contains(example))
            assertTrue(guide.contains("相手が話していない天気や予定は付け足さない"))
            assertTrue(guide.contains("質問を付けず"))
            assertNotEquals(example, guide)
        }
        assertTrue(NaturalConversationPolicy.forLocalChat("こんにちは").contains("天気や予定は付け足さない"))
        assertEquals(NaturalConversationPolicy.LOCAL_INSTRUCTIONS, NaturalConversationPolicy.forLocalChat("今日は寒いね"))
        assertEquals(NaturalConversationPolicy.LOCAL_INSTRUCTIONS, NaturalConversationPolicy.forLocalChat("おやすみ、明日の予定を教えて"))
    }

    @Test fun ordinaryQuestionsKeepGreetingExamplesOutOfTheSharedGuidance() {
        for (prompt in listOf("調子はどう", "それの調子はどう？", "ただいま。調子はどう？")) {
            assertNull(NaturalConversationPolicy.socialKind(prompt))
            assertEquals(NaturalConversationPolicy.LOCAL_INSTRUCTIONS, NaturalConversationPolicy.forLocalChat(prompt))
            assertEquals(NaturalConversationPolicy.REMOTE_INSTRUCTIONS, NaturalConversationPolicy.forRemote(null, false, prompt))
        }
        val persistent = NaturalConversationPolicy.forLocalPersistent(ConversationStyleSelection.Neutral)
        for (instruction in listOf(persistent, NaturalConversationPolicy.REMOTE_INSTRUCTIONS, LIVE_CONVERSATION_INSTRUCTIONS)) {
            assertTrue(instruction.contains("最新の発言に直接答える"))
            assertTrue(instruction.contains("会話"))
            assertTrue(instruction.contains(NaturalConversationPolicy.COMMON_GROUNDING))
            assertFalse(instruction.contains("おかえり"))
            assertFalse(instruction.contains("寒いんですね"))
        }
    }

    @Test fun greetingWithTaskOrMediaIsNotReduced() {
        listOf("こんにちは、明日の予定を教えて", "ありがとう。次の問題を出して", "今日は寒いね",
            "ただいま。部屋の温度は？", "ちょっと相談していい？").forEach {
            assertNull(NaturalConversationPolicy.socialKind(it))
            assertEquals(NaturalConversationPolicy.REMOTE_INSTRUCTIONS, NaturalConversationPolicy.forRemote(null, false, it))
        }
        assertNull(NaturalConversationPolicy.forRemote(null, false, "こんにちは", hasMediaOrContext = true))
        assertEquals("specific", NaturalConversationPolicy.forRemote("specific", false, "こんにちは", hasMediaOrContext = true))
        assertNull(NaturalConversationPolicy.forRemote(null, true, "こんにちは"))
        assertEquals("specific", NaturalConversationPolicy.forRemote("specific", false, "こんにちは"))
    }
}
