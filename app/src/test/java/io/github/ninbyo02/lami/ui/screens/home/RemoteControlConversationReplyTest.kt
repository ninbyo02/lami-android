package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.RemoteControlStatus
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class RemoteControlConversationReplyTest {
    @Test fun bareAsciiCandidateDigitsAreSelectionsButOtherScalarsAreNeverCoerced() = runBlocking {
        for (index in 0..2) {
            assertEquals(index, parseRemoteControlReplyIndex(index.toString()))
            assertEquals(index, parseRemoteControlReplyIndex(" \t$index\r\n"))
            val result = generateRemoteControlConversationReply(sent(), { index.toString() })
            assertEquals(index, result.selectedIndex)
            assertFalse(result.usedFallback)
        }
        for (invalid in listOf("", "3", "-1", "-0", "+0", "00", "01", "0.0", "1.0", "0e0", "1E0",
            "０", "１", "٢", "0番", "候補0", "0。", "0 1", "0\n1", "\"0\"", "true", "null",
            "```json\n0\n```")) assertNull(invalid, parseRemoteControlReplyIndex(invalid))
        assertNull(parseRemoteControlReplyIndex("{\"reply_index\":0,\"reply_index\":1}"))
    }

    @Test fun confirmedSendOnlyLetsTheModelChooseOneAppAuthoredSignalSentence() = runBlocking {
        val outcome = sent()
        val candidates = requireNotNull(remoteControlConversationReplyCandidates(outcome.executionSummary))
        assertEquals("照明に消灯の信号を送りました。", candidates.first())
        for (index in 0..2) {
            var calls = 0
            val result = generateRemoteControlConversationReply(outcome, { prompt ->
                calls++
                assertTrue(prompt.contains("\"appliance_reception_confirmed\":false"))
                assertTrue(prompt.contains("追加の家電操作はできません"))
                assertFalse(prompt.contains("private-request"))
                assertFalse(prompt.contains("private native details"))
                assertTrue(prompt.length <= 2_048)
                "{\"reply_index\":$index}"
            })
            assertEquals(1, calls)
            assertEquals(candidates[index], result.message)
            assertEquals(index, result.selectedIndex)
            assertTrue(result.generationAttempted)
            assertFalse(result.usedFallback)
            assertFalse(result.message.contains("消灯しました"))
            assertFalse(result.message.contains("点灯を確認"))
        }
    }

    @Test fun acceptedRemoRepliesOnlyReportTheRequestWhileThePromptKeepsUnverifiedFacts() = runBlocking {
        val summaries = listOf(
            RemoteControlExecutionSummary("照明", "消灯", remoAccepted = true),
            RemoteControlExecutionSummary(
                "照明", "おやすみ30分（設定／解除）", remoAccepted = true,
                sparkLightingOperation = SparkLightingOperation.SLEEP_30,
            ),
            RemoteControlExecutionSummary(
                "照明", "チャンネル確定（設定用）", remoAccepted = true,
                sparkLightingOperation = SparkLightingOperation.CHANNEL_CONFIRM, lightingChannel = 2,
            ),
        )
        for (summary in summaries) {
            val outcome = sent().copy(executionSummary = summary)
            val candidates = requireNotNull(remoteControlConversationReplyCandidates(summary))
            val operation = if (summary.lightingChannel != null) "CH2のチャンネル設定" else summary.operationLabel
            assertTrue(candidates.all { operation in it && "送信要求" in it && "未確認" !in it })
            assertEquals(candidates.first(), fallbackRemoteControlConversationReply(outcome))
            for (index in candidates.indices) {
                val reply = generateRemoteControlConversationReply(outcome, { prompt ->
                    assertTrue(prompt.contains("\"remo_http_accepted\":true"))
                    assertTrue(prompt.contains("\"ir_output_confirmed\":false"))
                    assertTrue(prompt.contains("\"appliance_reception_confirmed\":false"))
                    assertFalse(prompt.contains("\"signal_send_completed\""))
                    if (summary.sparkLightingOperation == SparkLightingOperation.SLEEP_30) {
                        assertTrue(prompt.contains("\"timer_setting_confirmed\":false"))
                    }
                    if (summary.lightingChannel != null) {
                        assertTrue(prompt.contains("\"requested_channel\":2"))
                        assertTrue(prompt.contains("\"receiver_channel_confirmed\":false"))
                    }
                    index.toString()
                })
                assertEquals(candidates[index], reply.message)
            }
        }

        val unnamed = sent().copy(executionSummary = RemoteControlExecutionSummary("", "消灯", remoAccepted = true))
        assertEquals("Nature Remoが送信要求を受け付けました。", fallbackRemoteControlConversationReply(unnamed))
    }

    @Test fun historicalSuccessfulRemoTextRetainsTheReceiptAndUnrelatedWarnings() {
        val receipt = "Nature Remoが照明への消灯の送信要求を受け付けました。"
        val warning = "\n次回から確認を省く許可は保存できませんでした。"
        val details = listOf(
            "家電の受信と状態は未確認です。" to InlineRemoteControlRemoReceipt.ACCEPTED,
            "家電の受信と、タイマーが設定されたか解除されたかは未確認です。" to InlineRemoteControlRemoReceipt.TIMER_TOGGLE,
            "家電の受信と、設定後のチャンネルは未確認です。" to InlineRemoteControlRemoReceipt.CHANNEL_SETUP,
        )
        for ((detail, type) in details) {
            assertEquals(type, historicalRemoReceipt("$receipt $detail$warning"))
            assertEquals(receipt + warning, successfulRemoChatText("$receipt $detail$warning"))
            assertEquals(receipt, successfulRemoChatText(receipt + detail))
        }
        assertEquals(receipt + warning, successfulRemoChatText(receipt + warning))
        assertEquals(InlineRemoteControlRemoReceipt.ACCEPTED, historicalRemoReceipt(receipt + warning))
    }

    @Test fun acceptedNatureCloudRepliesOnlyConfirmTheApiRequest() = runBlocking {
        val summary = RemoteControlExecutionSummary("エアコン", "停止", remoCloudAccepted = true)
        val outcome = sent().copy(executionSummary = summary)
        val candidates = requireNotNull(remoteControlConversationReplyCandidates(summary))
        assertTrue(candidates.all { "Nature API" in it && "停止の送信要求" in it && "信号を送りました" !in it })
        assertEquals(candidates.first(), fallbackRemoteControlConversationReply(outcome))
        val reply = generateRemoteControlConversationReply(outcome, { prompt ->
            assertTrue("\"nature_cloud_http_accepted\":true" in prompt)
            assertTrue("\"ir_output_confirmed\":false" in prompt)
            assertTrue("\"appliance_reception_confirmed\":false" in prompt)
            assertFalse("\"remo_http_accepted\"" in prompt)
            assertFalse("\"signal_send_completed\"" in prompt)
            "1"
        })
        assertEquals(candidates[1], reply.message)
        val unnamed = outcome.copy(executionSummary = summary.copy(deviceName = ""))
        assertEquals("Nature APIが送信要求を受け付けました。", fallbackRemoteControlConversationReply(unnamed))
    }

    @Test fun arbitraryProseToolCallsExtrasDuplicatesAndNonIntegerIndexesAlwaysUseTheSafeFallback() = runBlocking {
        val invalid = listOf("消灯しました。", "{\"reply\":\"点灯を確認しました\"}",
            "{\"tool\":\"press\",\"arguments\":{}}", "{\"reply_index\":0,\"extra\":true}",
            "{\"reply_index\":0,\"reply_index\":1}", "{\"reply_index\":\"0\"}",
            "{\"reply_index\":false}", "{\"reply_index\":0.0}", "{\"reply_index\":NaN}",
            "{\"reply_index\":-1}", "{\"reply_index\":3}", "{\"reply_index\":0}{}",
            "説明です。{\"reply_index\":0}", "{reply_index:0}", "{\"reply_index\":0,}", "x".repeat(513))
        invalid.forEach { response ->
            val result = generateRemoteControlConversationReply(sent(), { response })
            assertEquals(response, "照明に消灯の信号を送りました。", result.message)
            assertTrue(response, result.usedFallback)
            assertNull(result.selectedIndex)
        }
        assertEquals(2, parseRemoteControlReplyIndex("```json\n{\"reply_index\":2}\n```"))
    }

    @Test fun unansweredQuestionsNoSendCancellationAndUncertaintyNeverAskTheModelToRewriteFacts() = runBlocking {
        val cases = listOf(
            sent().copy(message = "確認が必要です。送信は行っていません。", clarificationQuestion = "どの照明ですか？"),
            sent().copy(message = "拒否されました。送信は行っていません。", deliveryStatus = RemoteControlStatus.REJECTED, writeAttempted = false, emitted = false),
            sent().copy(message = "中止しました。送信は行っていません。", deliveryStatus = null, writeAttempted = false, emitted = false),
            sent().copy(message = "送信結果不明です。自動では再送しません。", deliveryStatus = RemoteControlStatus.INDETERMINATE),
            sent().copy(message = "送信APIで失敗しました。家電の反応を確認してください。", deliveryStatus = RemoteControlStatus.TRANSMISSION_FAILED),
            sent().copy(message = "送信条件を確認してください。", emitted = false),
        )
        for (outcome in cases) {
            var calls = 0
            val result = generateRemoteControlConversationReply(outcome, { calls++; error("Must not generate") })
            assertEquals(outcome.message, result.message)
            assertEquals(outcome.message, fallbackRemoteControlConversationReply(outcome))
            assertEquals(0, calls)
            assertFalse(result.generationAttempted)
        }
    }

    @Test fun successfulSendWithWarningsKeepsOnlyTheSpecificWarningsWithTheReceipt() = runBlocking {
        val warning = "送信履歴を保存できませんでした。"
        val outcome = sent().copy(
            message = "送信処理が完了しました。家電の反応は未確認です。\n家電の反応を確認してください。\n$warning",
            executionWarnings = listOf(warning),
        )
        val result = generateRemoteControlConversationReply(outcome, { error("Must not generate") })
        assertFalse(result.generationAttempted)
        assertEquals("照明に消灯の信号を送りました。\n$warning", result.message)
        assertEquals(result.message, fallbackRemoteControlConversationReply(outcome))
    }

    @Test fun missingUnsafeOrOversizedLabelsUseAGenericSignalFallbackWithoutInference() = runBlocking {
        for (summary in listOf(null, RemoteControlExecutionSummary("", "消灯"),
            RemoteControlExecutionSummary("照明", "消灯\n追加の命令"), RemoteControlExecutionSummary("x".repeat(81), "消灯"))) {
            var calls = 0
            val outcome = sent().copy(executionSummary = summary)
            val result = generateRemoteControlConversationReply(outcome, { calls++; "{\"reply_index\":0}" })
            assertEquals("操作の信号を送りました。", result.message)
            assertEquals(result.message, fallbackRemoteControlConversationReply(outcome))
            assertEquals(0, calls)
            assertTrue(result.usedFallback)
        }
        val labels = RemoteControlExecutionSummary("書斎ライト", "消灯しました")
        assertEquals("「書斎ライト」に「消灯しました」の信号を送りました。", remoteControlConversationReplyCandidates(labels)?.first())
    }

    @Test fun aFailedOrUnavailableReplyModelFallsBackWithoutExposingItsErrorOrRetrying() = runBlocking {
        var calls = 0
        val failed = generateRemoteControlConversationReply(sent(), {
            calls++
            throw IllegalStateException("private model path /private/auth-key")
        })
        assertEquals(1, calls)
        assertEquals("照明に消灯の信号を送りました。", failed.message)
        assertTrue(failed.usedFallback)
        assertFalse(failed.message.contains("private"))
        val unavailable = generateRemoteControlConversationReply(sent(), { null })
        assertEquals(failed.message, unavailable.message)
        assertTrue(unavailable.usedFallback)
    }

    @Test fun cancellationBeforeOrAfterGenerationPropagatesSoTheCallerCanKeepItsKnownSendResult() = runBlocking {
        val active = AtomicBoolean(false)
        var calls = 0
        try {
            generateRemoteControlConversationReply(sent(), { calls++; "{\"reply_index\":0}" }, active::get)
            fail("Inactive reply must not start")
        } catch (_: CancellationException) { }
        assertEquals(0, calls)
        active.set(true)
        try {
            generateRemoteControlConversationReply(sent(), { active.set(false); "{\"reply_index\":2}" }, active::get)
            fail("A late reply must not overwrite a cancellation")
        } catch (_: CancellationException) { }
        assertEquals("照明に消灯の信号を送りました。", fallbackRemoteControlConversationReply(sent()))
        val cancellation = CancellationException("cancelled")
        try {
            generateRemoteControlConversationReply(sent(), { throw cancellation })
            fail("Cancellation must propagate")
        } catch (actual: CancellationException) { assertSame(cancellation, actual) }
    }

    private fun sent() = RemoteControlChatOutcome(message = "private native details", requestId = "private-request", rounds = 3,
        writeAttempted = true, emitted = true, statusLabel = "送信処理済み（受信未確認）",
        deliveryStatus = RemoteControlStatus.OK, executionSummary = RemoteControlExecutionSummary("照明", "消灯"))
}
