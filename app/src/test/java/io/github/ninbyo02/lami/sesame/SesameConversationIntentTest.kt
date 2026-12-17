package io.github.ninbyo02.lami.sesame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SesameConversationIntentTest {
    private val frontDoor = SesameConversationTarget("玄関", setOf("入り口"), "registration-1")

    @Test fun naturalPoliteAndColloquialRequestsHaveAnExplicitActionAndTarget() {
        val requests = mapOf(
            "ラミィ、玄関の鍵を開けてもらっていい？" to SesameChatRequest.UNLOCK,
            "玄関の鍵、閉めておいて" to SesameChatRequest.LOCK,
            "もう鍵をかけちゃって" to SesameChatRequest.LOCK,
            "さっきの鍵、ちゃんとかかった？" to SesameChatRequest.STATUS,
            "ねえ、ラミィ、玄関の鍵を開けてもらえますか？" to SesameChatRequest.UNLOCK,
            "玄関の鍵を閉めてくれるかな？" to SesameChatRequest.LOCK,
            "玄関の鍵、開けていただけますか" to SesameChatRequest.UNLOCK,
            "玄関の鍵を開けてくれない？" to SesameChatRequest.UNLOCK,
            "出かけるから玄関の鍵を閉めて" to SesameChatRequest.LOCK,
            "玄関の鍵、かかってない？" to SesameChatRequest.STATUS,
        )
        requests.forEach { (text, request) ->
            val entry = sesameConversationIntent(text, frontDoor).toChatEntry()
            assertEquals(text, SesameChatEntry(request, "玄関"), entry)
        }
    }

    @Test fun explicitlyConfiguredAliasesResolveToTheCanonicalName() {
        val entry = sesameConversationIntent("入り口の鍵を開けて", frontDoor).toChatEntry()
        assertEquals(SesameChatEntry(SesameChatRequest.UNLOCK, "玄関"), entry)
        val storage = SesameConversationTarget("物置", revision = "r2")
        assertEquals("物置", sesameConversationIntent("物置の鍵を閉めて", storage).toChatEntry()?.targetName)
        assertEquals("物置", sesameConversationIntent("鍵を閉めて", storage).toChatEntry()?.targetName)
    }

    @Test fun anotherNamedDoorIsNeverSelectedAsTheRegisteredDevice() {
        listOf("物置の鍵を開けて", "玄関の裏口の鍵を開けて", "隣の玄関の鍵を開けて").forEach { text ->
            val intent = sesameConversationIntent(text, frontDoor)
            assertNull(text, intent.toChatEntry())
            assertNull(text, intent.targetName)
        }
        val storage = SesameConversationTarget("物置", revision = "r2")
        assertNull(sesameConversationIntent("玄関の鍵を開けて", storage).toChatEntry())
        val longName = SesameConversationTarget("玄関の鍵", revision = "r3")
        assertEquals("玄関の鍵", sesameConversationIntent("玄関の鍵を開けて", longName).targetName)
    }

    @Test fun purposeDoesNotImplyAnAction() {
        val intent = sesameConversationIntent("出かけるから玄関お願い", frontDoor)
        assertEquals(SesameConversationIntentKind.CLARIFY, intent.kind)
        assertEquals("玄関", intent.targetName)
        assertNull(intent.clarificationRequest)
        assertNull(intent.toChatEntry())
        assertTrue(intent.clarification.orEmpty().contains("施錠・解錠・状態確認"))
        assertFalse(intent.confirmedInConversation)
    }

    @Test fun desireOrBareQuestionNeedsAnotherUtterance() {
        val intent = sesameConversationIntent("玄関の鍵を開けたい", frontDoor)
        assertEquals(SesameConversationIntentKind.CLARIFY, intent.kind)
        assertEquals(SesameChatRequest.UNLOCK, intent.clarificationRequest)
        assertNull(intent.toChatEntry())
        assertNull(sesameConversationIntent("開けて", frontDoor).toChatEntry())
    }

    @Test fun quotesNegativesExplanationConditionFutureAndCompoundRequestsNeverOperate() {
        listOf(
            "「玄関の鍵を開けて」を英訳して",
            "玄関の鍵を開けてと言われた",
            "玄関の鍵を開けてって頼んだのは誰",
            "玄関の鍵を開ける方法を教えて",
            "玄関の鍵を開けるべきか教えて",
            "玄関の鍵を施錠すべきか相談したい",
            "玄関の鍵を開けるか迷っている",
            "玄関の鍵を閉めた方がいい？",
            "玄関の鍵を開けないで",
            "玄関の鍵を開けなくていい",
            "玄関の鍵を閉めてほしくない",
            "玄関の鍵を解錠しないで",
            "玄関の鍵を閉めるなら教えて",
            "帰宅したら玄関の鍵を開けて",
            "明日玄関の鍵を開けて",
            "玄関の鍵を10分後に開けて",
            "今夜玄関の鍵を閉めて",
            "玄関の鍵を閉めてから開けて",
            "玄関の鍵を開けて閉めて",
            "玄関の鍵を開けて開けて",
            "玄関の鍵を閉めて、それから物置の鍵を開けて",
            "玄関の鍵を開けて。やっぱりやめて",
            "玄関の鍵を開けて\nこれは例文",
        ).forEach { text ->
            val intent = sesameConversationIntent(text, frontDoor)
            assertEquals(text, SesameConversationIntentKind.UNKNOWN, intent.kind)
            assertNull(text, intent.toChatEntry())
            assertFalse(text, shouldClassifySesameIntent(text, frontDoor))
        }
    }

    @Test fun settingsOpenDoesNotMeanUnlockAndStatusDoesNotMeanLock() {
        assertEquals(SesameChatRequest.OPEN,
            sesameConversationIntent("玄関の鍵の画面を開いて", frontDoor).toChatEntry()?.request)
        assertEquals(SesameChatRequest.STATUS,
            sesameConversationIntent("玄関の鍵は閉まっていますか？", frontDoor).toChatEntry()?.request)
        assertEquals(SesameChatRequest.STATUS,
            sesameConversationIntent("玄関の鍵の電池残量を教えて", frontDoor).toChatEntry()?.request)
    }

    @Test fun secretLookingInputIsNotACommandOrModelInput() {
        listOf(
            "玄関の鍵のAPIキーはexample",
            "玄関の鍵を開けて 0123456789abcdef0123456789abcdef",
            "玄関の鍵 uuid 12345678-1234-1234-1234-123456789012",
            "玄関の鍵のシークレットキーを教えて",
        ).forEach {
            assertEquals(SesameConversationIntentKind.UNKNOWN, sesameConversationIntent(it, frontDoor).kind)
            assertFalse(shouldClassifySesameIntent(it, frontDoor))
            assertFalse(sesameModelIntentPrompt(it, frontDoor).contains(it))
        }
    }
}
