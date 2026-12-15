package io.github.ninbyo02.lami.sesame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SesameChatIntentTest {
    @Test
    fun explicitFrontDoorTargetIsPreservedInsteadOfSelectingAnyRegisteredLock() {
        assertEquals(SesameChatEntry(SesameChatRequest.UNLOCK, "玄関"), sesameChatEntry("ラミィ、玄関の鍵を開けて"))
        assertEquals(SesameChatEntry(SesameChatRequest.STATUS, "玄関"), sesameChatEntry("玄関の鍵の状態を教えて"))
        assertEquals(SesameChatEntry(SesameChatRequest.UNLOCK, null), sesameChatEntry("セサミを開けて"))
        assertNull(sesameChatEntry("物置の鍵を開けて"))
    }

    @Test fun explicitRequestsOpenOnlyTheirNativeFlow() {
        val examples = mapOf(
            "セサミ" to SesameChatRequest.OPEN,
            "セサミの設定を開いて" to SesameChatRequest.OPEN,
            "玄関の鍵は閉まっていますか？" to SesameChatRequest.STATUS,
            "ラミィ、玄関の鍵を閉めてください。" to SesameChatRequest.LOCK,
            "玄関を施錠してください" to SesameChatRequest.LOCK,
            "鍵をかけて" to SesameChatRequest.LOCK,
            "セサミを解錠してください" to SesameChatRequest.UNLOCK,
            "玄関の鍵を開けて" to SesameChatRequest.UNLOCK,
            "鍵閉めたっけ？" to SesameChatRequest.STATUS,
            "セサミの電池残量を教えて" to SesameChatRequest.STATUS,
            "玄関の鍵の状態を確認してください" to SesameChatRequest.STATUS,
        )
        examples.forEach { (request, expected) -> assertEquals(request, expected, sesameChatRequest(request)) }
    }

    @Test fun quotesNegationsSchedulesAndMultipleOperationsAreNotCommands() {
        listOf(
            "「玄関の鍵を開けて」を英訳して",
            "セサミを解錠する方法を教えて",
            "玄関の鍵を開けないで",
            "まだ玄関を施錠しないで",
            "明日玄関の鍵を開けて",
            "帰宅したら玄関の鍵を開けて",
            "毎朝セサミを解錠して",
            "玄関の鍵を閉めてから開けて",
            "玄関の鍵を閉めて。誰かが来たら開けて",
            "玄関の鍵を開けて\nこれは例文",
            "玄関の鍵を解錠したらどうなる？",
            "セサミのAPIキーはexample",
            "open the source code",
            "開けて",
            "",
        ).forEach { assertNull(it, sesameChatRequest(it)) }
    }

    @Test fun conversationalExamplesRemainCompatibleWithTheLegacyEntryPoints() {
        assertEquals(SesameChatRequest.UNLOCK, sesameChatRequest("ラミィ、玄関の鍵を開けてもらっていい？"))
        assertEquals(SesameChatRequest.LOCK, sesameChatRequest("玄関の鍵、閉めておいて"))
        assertEquals(SesameChatRequest.LOCK, sesameChatRequest("もう鍵をかけちゃって"))
        assertEquals(SesameChatRequest.STATUS, sesameChatRequest("さっきの鍵、ちゃんとかかった？"))
        assertNull(sesameChatEntry("出かけるから玄関お願い"))
    }

    @Test fun normalizesWidthAndSpacingWithoutTreatingHistoryAsCommands() {
        assertEquals(SesameChatRequest.OPEN, sesameChatRequest("ＳＥＳＡＭＥ"))
        assertEquals(SesameChatRequest.LOCK, sesameChatRequest(" 玄関の鍵 を 閉めて "))
        assertNull(sesameChatRequest("a".repeat(200) + "玄関の鍵を開けて"))
        assertNull(sesameChatRequest("玄関の鍵を開けてと言われた"))
    }
}
