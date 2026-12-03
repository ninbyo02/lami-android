package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.infrared.InfraredTransmitSource
import io.github.ninbyo02.lami.infrared.RemoteControlResult
import io.github.ninbyo02.lami.infrared.RemoteControlStatus
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class InlineRemoteControlCardTest {
    @Test fun lightingCancellationMetadataNeverBecomesAnIrReceiptOrReplaysAnInterruptedCancellation() {
        val metadata = InlineRemoteControlCardMetadata(InlineRemoteControlPhase.COMPLETED, "取り消しました", timer = true, lightingCancellation = true)
        assertEquals(metadata, parseInlineRemoteControlCardMetadata(inlineRemoteControlSourceSummary(metadata)))
        assertNull(parseInlineRemoteControlCardMetadata(inlineRemoteControlSourceSummary(metadata.copy(emitted = true))))
        assertNull(parseInlineRemoteControlCardMetadata(inlineRemoteControlSourceSummary(metadata.copy(chatTimerId = "bd4cc840-4370-43eb-9015-178963e709d8"))))
        val presentation = inlineRemoteControlCardPresentation(row(metadata.copy(phase = InlineRemoteControlPhase.WORKING)), InlineRemoteControlState())
        assertEquals(InlineRemoteControlPhase.INTERRUPTED, presentation.metadata.phase)
        assertTrue(presentation.message.contains("取り消し結果"))
        assertFalse(presentation.canCancel || presentation.showProgress)
    }

    @Test fun scheduledLightingUsesAnOpaqueHandleWithoutAnImmediateSendReceipt() {
        val scheduleId = "bd4cc840-4370-43eb-9015-178963e709d8"
        val metadata = InlineRemoteControlCardMetadata(
            InlineRemoteControlPhase.COMPLETED, "予約済み", scheduledLightingOffId = scheduleId,
        )
        assertEquals(metadata, parseInlineRemoteControlCardMetadata(inlineRemoteControlSourceSummary(metadata)))
        assertNull(parseInlineRemoteControlCardMetadata(inlineRemoteControlSourceSummary(metadata.copy(emitted = true))))
        assertNull(parseInlineRemoteControlCardMetadata(inlineRemoteControlSourceSummary(metadata.copy(scheduledLightingOffId = "bad"))))
    }

    @Test fun persistedMetadataIsBoundedTypedAndContainsOnlyPresentationState() {
        val metadata = InlineRemoteControlCardMetadata(InlineRemoteControlPhase.COMPLETED,
            "送信処理済み（受信未確認）", writeAttempted = true, emitted = true)
        val encoded = inlineRemoteControlSourceSummary(metadata)
        assertTrue(encoded.length <= 2_048)
        assertEquals(metadata, parseInlineRemoteControlCardMetadata(encoded))
        val json = JSONObject(encoded.removePrefix(INLINE_REMOTE_CONTROL_SOURCE_PREFIX))
        assertEquals(setOf("kind", "phase", "status", "writeAttempted", "emitted"), json.keys().asSequence().toSet())
        assertNull(parseInlineRemoteControlCardMetadata(INLINE_REMOTE_CONTROL_SOURCE_PREFIX + json.put("device_id", "private").toString()))
        json.remove("device_id")
        assertNull(parseInlineRemoteControlCardMetadata(INLINE_REMOTE_CONTROL_SOURCE_PREFIX + json.put("emitted", "true").toString()))
        assertNull(parseInlineRemoteControlCardMetadata(encoded + "{}"))
        assertNull(parseInlineRemoteControlCardMetadata("ordinary inference statistics"))
    }

    @Test fun historicalWorkingOrMalformedRowsOnlyDisplayAnInterruptionAndNeverOfferCancelOrReplay() {
        val working = row(InlineRemoteControlCardMetadata(InlineRemoteControlPhase.WORKING, "確認中"))
        assertTrue(working.isRemoteControlCard())
        assertFalse(working.copy(isSendbyMe = true).isRemoteControlCard())
        for (message in listOf(working, working.copy(localSourceSummary = INLINE_REMOTE_CONTROL_SOURCE_PREFIX + "bad"))) {
            val presentation = inlineRemoteControlCardPresentation(message, InlineRemoteControlState())
            assertEquals(InlineRemoteControlPhase.INTERRUPTED, presentation.metadata.phase)
            assertEquals("中断・送信結果未確認", presentation.metadata.status)
            assertFalse(presentation.canCancel || presentation.showProgress)
            assertTrue(presentation.message.contains("自動では再送しません"))
        }
    }

    @Test fun previouslySavedRemoCaveatsMoveToDetailsWithoutChangingTheStoredReply() {
        val legacy = InlineRemoteControlCardMetadata(InlineRemoteControlPhase.COMPLETED,
            "Nature Remoが受理（家電は未確認）", writeAttempted = true, emitted = true)
        val accepted = "Nature Remoが照明への送信要求を受け付けました。"
        val warning = "\n次回から確認を省く許可は保存できませんでした。"
        for (receipt in InlineRemoteControlRemoReceipt.entries.filter { it.status == INLINE_REMO_ACCEPTED_STATUS }) {
            val original = "$accepted ${receipt.applianceDetail}$warning"
            val message = row(legacy).copy(message = original)
            val presentation = inlineRemoteControlCardPresentation(message, InlineRemoteControlState())
            assertEquals(original, message.message)
            assertEquals(accepted + warning, presentation.message)
            assertEquals(INLINE_REMO_ACCEPTED_STATUS, presentation.metadata.status)
            assertTrue(presentation.sendDetails!!.contains(receipt.applianceDetail))
        }
    }

    @Test fun newRemoReceiptPersistsSpecificDetailsAndRequiresACompletedSend() {
        val receipt = InlineRemoteControlRemoReceipt.CHANNEL_SETUP
        val metadata = InlineRemoteControlCardMetadata(InlineRemoteControlPhase.COMPLETED,
            INLINE_REMO_ACCEPTED_STATUS, writeAttempted = true, emitted = true, remoReceipt = receipt)
        val message = row(metadata).copy(message = "Nature RemoがCH1の設定信号を受理しました。")
        assertEquals(metadata, message.remoteControlCardMetadata())
        val presentation = inlineRemoteControlCardPresentation(message, InlineRemoteControlState())
        assertEquals(message.message, presentation.message)
        assertTrue(presentation.sendDetails!!.contains(receipt.applianceDetail))
        assertNull(row(metadata.copy(emitted = false)).remoteControlCardMetadata())
    }

    @Test fun cloudReceiptDetailsUseTheSameOperationAsTheReplyWithoutClaimingPhysicalSuccess() {
        val result = RemoteControlResult(
            RemoteControlStatus.OK, "Nature APIが送信要求を受け付けました。", emitted = true,
            transmitSource = InfraredTransmitSource.NATURE_REMO, remoCloudAccepted = true,
        )
        val operations = mapOf(
            "停止" to "停止",
            "暖房・27.0℃・風量5段階目" to "「暖房・27.0℃・風量5段階目」",
            "スイング切替" to "「スイング切替」",
        )
        for ((operation, display) in operations) {
            val outcome = remoteControlSendOutcome(result, "private-request", 0, "エアコン", operation)
            assertTrue(outcome.sendCompleted)
            val summary = requireNotNull(outcome.executionSummary)
            assertTrue(summary.remoCloudAccepted)
            assertFalse(summary.remoAccepted)
            val metadata = InlineRemoteControlCardMetadata(
                InlineRemoteControlPhase.COMPLETED, outcome.statusLabel, writeAttempted = true, emitted = true,
                remoReceipt = InlineRemoteControlRemoReceipt.CLOUD_ACCEPTED, cloudOperationLabel = summary.operationLabel,
            )
            val message = row(metadata).copy(message = fallbackRemoteControlConversationReply(outcome))
            assertEquals(metadata, message.remoteControlCardMetadata())
            val card = inlineRemoteControlCardPresentation(message, InlineRemoteControlState())
            assertEquals(INLINE_REMO_CLOUD_ACCEPTED_STATUS, card.metadata.status)
            assertEquals("Nature APIがエアコンへの${display}の送信要求を受け付けました。", card.message)
            assertEquals(
                "Nature Cloud APIのHTTP応答で${display}の送信要求の受理を確認しました。" +
                    "Remoの赤外線出力、室内機の受信と状態は未確認です。",
                card.sendDetails,
            )
        }
    }

    @Test fun olderCloudReceiptsShowGeneralDetailsWithoutInferringAnOperationFromTheBody() {
        val metadata = InlineRemoteControlCardMetadata(
            InlineRemoteControlPhase.COMPLETED, INLINE_REMO_CLOUD_ACCEPTED_STATUS, writeAttempted = true, emitted = true,
            remoReceipt = InlineRemoteControlRemoReceipt.CLOUD_ACCEPTED,
        )
        val message = row(metadata).copy(message = "Nature APIがエアコンへの停止の送信要求を受け付けました。")
        assertEquals(metadata, message.remoteControlCardMetadata())
        val card = inlineRemoteControlCardPresentation(message, InlineRemoteControlState())
        assertEquals(message.message, card.message)
        assertEquals(
            "Nature Cloud APIのHTTP応答で送信要求の受理を確認しました。Remoの赤外線出力、室内機の受信と状態は未確認です。",
            card.sendDetails,
        )
        assertNull(row(metadata.copy(remoReceipt = null)).remoteControlCardMetadata())
        assertNull(row(metadata.copy(status = INLINE_REMO_ACCEPTED_STATUS)).remoteControlCardMetadata())
        assertNull(row(metadata.copy(emitted = false)).remoteControlCardMetadata())
        assertNull(row(metadata.copy(cloudOperationLabel = "停止\n風量5")).remoteControlCardMetadata())
        assertNull(row(metadata.copy(status = INLINE_REMO_ACCEPTED_STATUS,
            remoReceipt = InlineRemoteControlRemoReceipt.ACCEPTED,
            cloudOperationLabel = "停止")).remoteControlCardMetadata())
    }

    @Test fun historicalAcReceiptHidesRoutineCaveatsAndKeepsWarnings() {
        val metadata = InlineRemoteControlCardMetadata(InlineRemoteControlPhase.COMPLETED,
            "送信処理済み（受信未確認）", writeAttempted = true, emitted = true)
        val warning = "通常設定の送信後に予約が保持されるかは確認できません。"
        val original = "設定一式の送信処理が完了しました。家電の反応は未確認です。\n家電の反応を確認してください。\n$warning"
        val message = row(metadata).copy(message = original)
        val presentation = inlineRemoteControlCardPresentation(message, InlineRemoteControlState())
        assertEquals(original, message.message)
        assertEquals("設定一式の送信処理が完了しました。\n$warning", presentation.message)
        assertEquals("送信処理済み", presentation.metadata.status)
        assertTrue(presentation.sendDetails!!.contains("家電の受信と状態は未確認です。"))
    }

    @Test fun unknownResultsShowOneReactionReminderAndKeepOperationWarnings() {
        val metadata = InlineRemoteControlCardMetadata(InlineRemoteControlPhase.UNKNOWN,
            "送信結果不明（自動再送なし）", writeAttempted = true, emitted = true)
        val old = "送信処理の完了を確認できません。家電の反応を確認し、自動再送しないでください。"
        val warning = "\n予約を確認してください。"
        val historical = row(metadata).copy(message = "$old\n家電の反応を確認してください。$warning")
        val presentation = inlineRemoteControlCardPresentation(historical, InlineRemoteControlState())
        assertEquals(old + warning, presentation.message)
        assertNull(presentation.sendDetails)

        val receipt = "Nature RemoがHTTP 400を返しました。家電の反応を確認してください。自動再送は行いません。"
        val failure = RemoteControlResult(RemoteControlStatus.INDETERMINATE, receipt, emitted = true)
        val outcome = remoteControlSendOutcome(failure, "request", 0, "エアコン", "暖房")
        assertEquals(receipt, outcome.message)
    }

    @Test fun onlyTheCurrentActiveWorkingAssistantRowCanBeCancelled() {
        val working = InlineRemoteControlCardMetadata(InlineRemoteControlPhase.WORKING, "確認中")
        val message = row(working)
        val active = InlineRemoteControlState(true, message.messageID, message.chatId, true, working, "機器を確認しています…")
        assertTrue(inlineRemoteControlCardPresentation(message, active).canCancel)
        assertFalse(inlineRemoteControlCardPresentation(message.copy(messageID = 99), active).canCancel)
        val cancelled = active.copy(active = false,
            card = InlineRemoteControlCardMetadata(InlineRemoteControlPhase.UNKNOWN, "送信結果未確認", true),
            message = "中止を要求しました。")
        val presentation = inlineRemoteControlCardPresentation(message, cancelled)
        assertEquals("送信結果未確認", presentation.metadata.status)
        assertEquals("中止を要求しました。", presentation.message)
        assertNull(presentation.sendDetails)
        assertFalse(presentation.canCancel || presentation.showProgress)
    }

    private fun row(metadata: InlineRemoteControlCardMetadata) = Message(messageID = 12, chatId = 7,
        message = "家電操作の本文", isSendbyMe = false, localSourceSummary = inlineRemoteControlSourceSummary(metadata))
}
