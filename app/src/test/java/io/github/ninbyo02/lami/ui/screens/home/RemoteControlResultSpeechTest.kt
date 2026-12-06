package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteControlResultSpeechTest {
    @Test fun automaticAndReplaySpeechRetainTheReportedShortDateUntilTheCommonJapaneseReader() {
        val metadata = InlineRemoteControlCardMetadata(InlineRemoteControlPhase.COMPLETED, "予約済み",
            scheduledLightingOffId = "00000000-0000-0000-0000-000000000000")
        val message = "「照明」の消灯を11/29 22:00に予約しました。"
        val automatic = remoteControlResultSpeech(InlineRemoteControlPhase.WORKING, metadata, message)!!
        val replay = sanitizeAssistantTextForTts(message, preserveLayout = true)
        for (source in listOf(automatic, replay)) {
            val speech = io.github.ninbyo02.lami.tts.SpeechTextBuilder.build(source)
            assertEquals("「照明」の消灯をじゅういちがつにじゅうくにち にじゅうにじぜろふんに予約しました。", speech)
        }
    }

    @Test fun lightingReservationCancellationSpeaksTheSavedOutcomeWithoutClaimingAPhysicalOperation() {
        val metadata = InlineRemoteControlCardMetadata(InlineRemoteControlPhase.COMPLETED, "取り消しました", timer = true, lightingCancellation = true)
        val message = "「照明」の点灯予約1件を取り消しました。"
        assertEquals(message, remoteControlResultSpeech(InlineRemoteControlPhase.WORKING, metadata, message))
        assertNull(remoteControlResultSpeech(InlineRemoteControlPhase.COMPLETED, metadata, message))
    }

    private val working = InlineRemoteControlPhase.WORKING
    private val accepted = InlineRemoteControlCardMetadata(
        InlineRemoteControlPhase.COMPLETED, INLINE_REMO_ACCEPTED_STATUS,
        writeAttempted = true, emitted = true, remoReceipt = InlineRemoteControlRemoReceipt.ACCEPTED,
    )

    @Test fun readsTheRecordedAcceptanceOnceWithoutClaimingTheApplianceChanged() {
        val message = "Nature Remoがテレビへの音量ダウンの送信要求を受け付けました。"
        assertEquals(message, remoteControlResultSpeech(working, accepted, "$message\n家電の受信は未確認です。"))
        assertNull(remoteControlResultSpeech(accepted.phase, accepted, message))
        assertNull(remoteControlResultSpeech(null, accepted, message))
    }

    @Test fun waitsForVerifiedAlarmRegistrationAndSpeaksTheScheduledTime() {
        val registering = InlineRemoteControlCardMetadata(
            working, "予約を登録中", scheduledLightingOffId = "12000000-0000-0000-0000-000000000000",
        )
        assertNull(remoteControlResultSpeech(working, registering, "消灯予約を登録しています…"))
        val scheduled = registering.copy(phase = InlineRemoteControlPhase.COMPLETED, status = "予約済み")
        val message = "「照明」の消灯を11月16日 0:00に予約しました。"
        assertEquals(message, remoteControlResultSpeech(working, scheduled, message))
        assertNull(remoteControlResultSpeech(scheduled.phase, scheduled, message))
    }

    @Test fun statesUncertaintyAndNeverReadsAFalseReservationClaim() {
        val unknown = accepted.copy(phase = InlineRemoteControlPhase.UNKNOWN)
        assertEquals("送信結果を確認できませんでした。", remoteControlResultSpeech(working, unknown, "テレビの音量を下げました。"))
        val failure = InlineRemoteControlCardMetadata(InlineRemoteControlPhase.FAILED, "予約なし")
        assertEquals("照明操作は予約していません。", remoteControlResultSpeech(working, failure, "照明の予約を登録できませんでした。"))
        val unsupported = InlineRemoteControlCardMetadata(InlineRemoteControlPhase.COMPLETED, "送信なし")
        assertEquals("照明操作は予約していません。", remoteControlResultSpeech(working, unsupported, "予約は設定していません。"))
        val cancelled = failure.copy(phase = InlineRemoteControlPhase.CANCELLED)
        assertNull(remoteControlResultSpeech(working, cancelled, "操作を中止しました。"))
    }
}
