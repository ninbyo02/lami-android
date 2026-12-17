package io.github.ninbyo02.lami.sesame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SesameModelIntentTest {
    private val target = SesameConversationTarget("玄関", setOf("入り口"), "must-not-enter-prompt")

    @Test fun exactSchemaDecodesButAddsNoAuthorization() {
        val candidate = decodeSesameModelIntent(
            """{"intent":"UNLOCK","target_name":"玄関","evidence":"玄関の鍵を開けて"}"""
        )
        assertEquals(SesameModelIntentCandidate(
            SesameConversationIntentKind.UNLOCK, "玄関", "玄関の鍵を開けて"
        ), candidate)
        val intent = validateSesameModelIntent("玄関の鍵を開けて", target, candidate!!)
        assertEquals(SesameConversationIntentKind.CLARIFY, intent.kind)
        assertEquals(SesameChatRequest.UNLOCK, intent.clarificationRequest)
        assertTrue(intent.forceConfirmation)
        assertFalse(intent.confirmedInConversation)
        assertNull(intent.toChatEntry())
    }

    @Test fun aPostposedTargetCanBeInterpretedOnlyAsAQuestionToTheUser() {
        val text = "開けて、玄関の鍵を"
        assertTrue(shouldClassifySesameIntent(text, target))
        val result = validateSesameModelIntent(text, target,
            SesameModelIntentCandidate(SesameConversationIntentKind.UNLOCK, "玄関", "開けて"))
        assertEquals(SesameConversationIntentKind.CLARIFY, result.kind)
        assertEquals("玄関", result.targetName)
        assertEquals(SesameChatRequest.UNLOCK, result.clarificationRequest)
        assertFalse(result.confirmedInConversation)
    }

    @Test fun postposedTargetMustStillMatchTheRegisteredNameOrExplicitAlias() {
        val aliasText = "閉めて、入り口の鍵を"
        assertTrue(shouldClassifySesameIntent(aliasText, target))
        val aliasResult = validateSesameModelIntent(aliasText, target,
            SesameModelIntentCandidate(SesameConversationIntentKind.LOCK, "入り口", "閉めて"))
        assertEquals(SesameConversationIntentKind.CLARIFY, aliasResult.kind)
        assertEquals("玄関", aliasResult.targetName)
        assertEquals(SesameChatRequest.LOCK, aliasResult.clarificationRequest)
        val otherText = "開けて、物置の鍵を"
        assertFalse(shouldClassifySesameIntent(otherText, target))
        val otherResult = validateSesameModelIntent(otherText, target,
            SesameModelIntentCandidate(SesameConversationIntentKind.UNLOCK, "玄関", "開けて"))
        assertEquals(SesameConversationIntentKind.UNKNOWN, otherResult.kind)
    }

    @Test fun oppositeActionMissingEvidenceAndInventedTargetAreRejected() {
        val text = "玄関の鍵を開けて"
        listOf(
            SesameModelIntentCandidate(SesameConversationIntentKind.LOCK, "玄関", text),
            SesameModelIntentCandidate(SesameConversationIntentKind.UNLOCK, "物置", text),
            SesameModelIntentCandidate(SesameConversationIntentKind.UNLOCK, null, text),
            SesameModelIntentCandidate(SesameConversationIntentKind.UNLOCK, "玄関", null),
            SesameModelIntentCandidate(SesameConversationIntentKind.UNLOCK, "玄関", "解錠して"),
        ).forEach {
            assertEquals(SesameConversationIntentKind.UNKNOWN, validateSesameModelIntent(text, target, it).kind)
        }
        assertEquals(SesameConversationIntentKind.UNKNOWN, validateSesameModelIntent(text, null,
            SesameModelIntentCandidate(SesameConversationIntentKind.UNLOCK, "玄関", text)).kind)
    }

    @Test fun modelCannotChangeARequestedUnregisteredDoorIntoTheRegisteredDoor() {
        val text = "物置の鍵を開けて"
        val candidate = SesameModelIntentCandidate(SesameConversationIntentKind.UNLOCK, "玄関", "開けて")
        assertEquals(SesameConversationIntentKind.UNKNOWN, validateSesameModelIntent(text, target, candidate).kind)
        val other = SesameConversationTarget("物置")
        assertEquals(SesameConversationIntentKind.UNKNOWN, validateSesameModelIntent("玄関の鍵を開けて", other,
            candidate.copy(targetName = "物置")).kind)
    }

    @Test fun modelEvidenceMustLeaveOnlyARecognizedTargetAndDiscourseOutsideIt() {
        listOf(
            "誰かが玄関の鍵を開けてくれると嬉しい",
            "玄関の鍵を開けてほしい気もする",
            "玄関の鍵を開けてと頼んだ",
            "玄関の鍵を開けて。やっぱりやめて",
            "玄関の鍵を開けて閉めて",
            "玄関の鍵を開けてほしくない",
            "明日玄関の鍵を開けて",
            "「玄関の鍵を開けて」",
            "出かけるから玄関お願い",
        ).forEach { text ->
            val candidate = SesameModelIntentCandidate(SesameConversationIntentKind.UNLOCK, "玄関", "開けて")
            assertEquals(text, SesameConversationIntentKind.UNKNOWN, validateSesameModelIntent(text, target, candidate).kind)
        }
    }

    @Test fun aliasCandidatesStillNormalizeToTheRegisteredName() {
        val text = "入り口の鍵を閉めて"
        val result = validateSesameModelIntent(text, target,
            SesameModelIntentCandidate(SesameConversationIntentKind.LOCK, "入り口", text))
        assertEquals("玄関", result.targetName)
        assertEquals(SesameConversationIntentKind.CLARIFY, result.kind)
        assertFalse(result.confirmedInConversation)
    }

    @Test fun readOnlyRequestsStillNeedLiteralEvidenceAndTheSameMeaning() {
        val text = "玄関の鍵の状態を教えて"
        val result = validateSesameModelIntent(text, target,
            SesameModelIntentCandidate(SesameConversationIntentKind.STATUS, "玄関", text))
        assertEquals(SesameConversationIntentKind.STATUS, result.kind)
        assertEquals(SesameChatRequest.STATUS, result.toChatEntry()?.request)
        assertFalse(result.confirmedInConversation)
        assertEquals(SesameConversationIntentKind.UNKNOWN,
            validateSesameModelIntent(text, target,
                SesameModelIntentCandidate(SesameConversationIntentKind.UNLOCK, "玄関", text)).kind)
    }

    @Test fun ordinaryCommandsAndUnrelatedOrUnsafeTextDoNotUseTheClassifier() {
        listOf(
            "玄関の鍵を開けて",
            "出かけるから玄関お願い",
            "玄関の電気をつけて",
            "今日はいい天気",
            "開けて",
            "セサミのAPIキーを教えて",
            "玄関の鍵を開けないで",
        ).forEach { assertFalse(it, shouldClassifySesameIntent(it, target)) }
    }

    @Test fun promptContainsOnlyCurrentTextPublicNamesAndAStrictSchema() {
        val text = "開けて、玄関の鍵を"
        val prompt = sesameModelIntentPrompt(text, target)
        assertTrue(prompt.contains(text))
        assertTrue(prompt.contains("玄関"))
        assertTrue(prompt.contains("入り口"))
        assertFalse(prompt.contains(target.revision))
        assertTrue(prompt.contains("\"additionalProperties\":false"))
        val unsafe = "玄関のAPIキーは 0123456789abcdef0123456789abcdef"
        val safePrompt = sesameModelIntentPrompt(unsafe, target)
        assertFalse(safePrompt.contains(unsafe))
        assertFalse(safePrompt.contains("0123456789abcdef0123456789abcdef"))
    }

    @Test fun duplicateExtraNestedOrNonJsonValuesAreRejected() {
        listOf(
            """{"intent":"LOCK","target_name":"玄関","evidence":"閉めて","confidence":1}""",
            """{"intent":"LOCK","intent":"UNLOCK","target_name":"玄関","evidence":"閉めて"}""",
            """{"intent":"LOCK","target_name":"玄関"}""",
            """{"intent":"LOCK","target_name":"玄関","evidence":["閉めて"]}""",
            """{"intent":"LOCK","target_name":"玄関","evidence":true}""",
            """{"intent":"lock","target_name":"玄関","evidence":"閉めて"}""",
            """{"intent":"LOCK","target_name":"","evidence":"閉めて"}""",
            """{"intent":"LOCK","target_name":"玄関","evidence":""}""",
            """{"intent":"LOCK","target_name":"玄関","evidence":"閉めて",}""",
            """{"intent":"LOCK","target_name":"玄関","evidence":"閉めて"} trailing""",
            """{"intent":"LOCK","target_name":"玄関","evidence":"\uD800"}""",
            """{"intent":"LOCK","target_name":"玄関","evidence":"\x41"}""",
            """{"intent":"LOCK","target_name":"玄関","evidence":"\u+123"}""",
            """{"intent":"LOCK","target_name":"玄関","evidence":"\u-001"}""",
            "\u0060\u0060\u0060json\n{}\n\u0060\u0060\u0060",
            "{}",
            "[]",
        ).forEach { assertNull(it, decodeSesameModelIntent(it)) }
    }

    @Test fun escapedUnicodeAndWhitespaceAreAcceptedWithoutRelaxingTheSchema() {
        val result = decodeSesameModelIntent(
            " \n" + """{"intent":"UNKNOWN","target_name":null,"evidence":"\u7384\u95a2"}""" + "\n"
        )
        assertEquals(SesameModelIntentCandidate(SesameConversationIntentKind.UNKNOWN, null, "玄関"), result)
    }
}
