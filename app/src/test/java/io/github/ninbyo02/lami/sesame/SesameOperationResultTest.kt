package io.github.ninbyo02.lami.sesame

import java.time.Instant
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SesameOperationResultTest {
    private val observedAt = Instant.parse("2026-12-15T00:02:03Z").toEpochMilli()
    private val tokyo = TimeZone.getTimeZone("Asia/Tokyo")
    private val utc = TimeZone.getTimeZone("UTC")
    private val snapshot = SesameSnapshot(
        SesameLockState.LOCKED, 85, 5.9, observedAt, observedAt + 1_000L, true,
    )
    private val result = SesameOperationResult(
        operationId = "local-operation-id",
        registration = SesameRegistration("玄関", "11111111-2222-3333-4444-555555555555", "local-revision", true),
        action = SesameAction.LOCK,
        outcome = SesameOperationOutcome.CONFIRMED,
        snapshot = snapshot,
        completedAtMs = observedAt + 1_500L,
        commandAttempted = true,
        safeMessage = "取得した最新の情報で施錠状態を確認しました。",
    )

    @Test
    fun anUnpreparedRequestHasOnlyItsOwnIdTargetAndCancellation() {
        for (action in listOf(SesameAction.LOCK, SesameAction.UNLOCK, null)) {
            val cancelled = unpreparedSesameCancellation("new-request", result.registration, action, observedAt)
            assertEquals("new-request", cancelled.operationId)
            assertEquals(result.registration, cancelled.registration)
            assertEquals(action, cancelled.action)
            assertEquals(SesameOperationOutcome.CANCELLED, cancelled.outcome)
            assertEquals(SesameOperationOutcome.CANCELLED, cancelled.displayOutcome)
            assertEquals(observedAt, cancelled.completedAtMs)
            assertFalse(cancelled.commandAttempted)
            assertNull(cancelled.snapshot)
        }
        assertNull(unpreparedSesameCancellation("no-target", null, null, observedAt).registration)
    }

    @Test
    fun confirmedChatUsesTheDeviceObservationInTheRequestedTimezone() {
        val chat = result.formatChatMessage(tokyo)
        assertEquals(SesameOperationOutcome.CONFIRMED, result.displayOutcome)
        assertTrue(chat.contains("「玄関」の施錠状態を確認しました。"))
        assertTrue(chat.contains("2026年12月15日 09:02:03"))
        assertFalse(chat.contains("09:02:04")) // Neither receipt time nor completion time substitutes for observation time.
        assertTrue(result.formatChatMessage(utc).contains("2026年12月15日 00:02:03"))
        assertEquals("玄関の施錠状態を確認しました。", result.spokenMessage())
    }

    @Test
    fun alreadySatisfiedHasDistinctChatDetailsAndShortSpeech() {
        val already = result.copy(outcome = SesameOperationOutcome.ALREADY_SATISFIED, commandAttempted = false)
        assertEquals(SesameOperationOutcome.ALREADY_SATISFIED, already.displayOutcome)
        assertTrue(already.formatChatMessage(tokyo).contains("すでに施錠状態でした。操作は送信していません。"))
        assertEquals("玄関はすでに施錠されています。", already.spokenMessage())
    }

    @Test
    fun statusRepliesIncludeTheObservedStateAndBatteryWithoutReadingTheTimestampAloud() {
        val status = result.copy(action = null, commandAttempted = false)
        assertTrue(status.formatChatMessage(tokyo).contains("電池残量は85%です。"))
        assertTrue(status.formatChatMessage(tokyo).contains("2026年12月15日 09:02:03"))
        assertEquals("玄関の施錠状態を確認しました。電池残量は85パーセントです。", status.spokenMessage())
        assertFalse(status.spokenMessage().contains("月"))
        assertFalse(status.spokenMessage().contains("秒"))
    }

    @Test
    fun staleStatusIsPreviousInformationAndNeverPresentedAsCurrentConfirmation() {
        val stale = result.copy(
            action = null,
            commandAttempted = false,
            snapshot = snapshot.copy(observedAtMs = observedAt - 120_000L),
        )
        assertEquals(SesameOperationOutcome.UNKNOWN, stale.displayOutcome)
        assertTrue(stale.formatChatMessage(tokyo).contains("現在の鍵の状態は確認できていません"))
        assertTrue(stale.formatChatMessage(tokyo).contains("最後に取得した観測"))
        assertTrue(stale.spokenMessage().contains("前回の情報"))
        assertTrue(stale.spokenMessage().contains("現在の状態は未確認"))
        assertTrue(stale.spokenMessage().contains("前回取得した電池残量は85パーセント"))
        assertFalse(stale.spokenMessage().contains("状態を確認しました"))
    }

    @Test
    fun missingAndFutureObservationTimesNeverFallBackToReceiptOrCompletionTime() {
        for (time in listOf(null, observedAt + 10_000L)) {
            val unknown = result.copy(snapshot = snapshot.copy(observedAtMs = time))
            assertEquals(SesameOperationOutcome.UNKNOWN, unknown.displayOutcome)
            assertTrue(unknown.formatChatMessage(tokyo).contains("観測時刻は確認できていません"))
            assertFalse(unknown.formatChatMessage(tokyo).contains("2026年12月15日"))
            assertFalse(unknown.spokenMessage().contains("状態を確認しました"))
        }
    }

    @Test
    fun cardChatAndSpeechShareOneConservativeOutcomeForInvalidConfirmationEvidence() {
        val invalid = listOf(
            null,
            snapshot.copy(lockState = SesameLockState.UNLOCKED),
            snapshot.copy(lockState = SesameLockState.MOVED),
            snapshot.copy(lockState = SesameLockState.UNKNOWN),
            snapshot.copy(wifiConnected = false),
            snapshot.copy(receivedAtMs = observedAt + 2_000L),
        )
        for (observation in invalid) {
            val value = result.copy(snapshot = observation)
            assertEquals(SesameOperationOutcome.UNKNOWN, value.displayOutcome)
            assertTrue(value.formatChatMessage(tokyo).contains("操作後の状態は確認できていません"))
            assertTrue(value.spokenMessage().contains("結果は未確認"))
        }
    }

    @Test
    fun aDispatchedCommandCannotBeAnnouncedAsCancelledOrUnsent() {
        for (outcome in listOf(SesameOperationOutcome.CANCELLED, SesameOperationOutcome.FAILED)) {
            val value = result.copy(outcome = outcome)
            assertEquals(SesameOperationOutcome.UNKNOWN, value.displayOutcome)
            for (text in listOf(value.formatChatMessage(tokyo), value.spokenMessage())) {
                assertFalse(text.contains("取り消しました"))
                assertFalse(text.contains("送信していません"))
                assertTrue(text.contains("未確認") || text.contains("確認できていません"))
            }
        }
    }

    @Test
    fun clearCancellationAndPreflightFailureKeepTheirSeparateMeanings() {
        val cancelled = result.copy(
            outcome = SesameOperationOutcome.CANCELLED, commandAttempted = false, snapshot = null,
        )
        val failed = cancelled.copy(outcome = SesameOperationOutcome.FAILED)
        assertEquals(SesameOperationOutcome.CANCELLED, cancelled.displayOutcome)
        assertEquals("玄関の施錠を取り消しました。", cancelled.spokenMessage())
        assertTrue(cancelled.formatChatMessage(tokyo).contains("操作は送信していません"))
        assertEquals(SesameOperationOutcome.FAILED, failed.displayOutcome)
        assertTrue(failed.spokenMessage().contains("失敗しました"))
        assertFalse(failed.spokenMessage().contains("取り消しました"))
    }

    @Test
    fun arbitraryDiagnosticsAndInternalIdentifiersAreNotCopiedIntoChatOrSpeech() {
        val value = result.copy(safeMessage = "Authorization: test-secret\nraw-response-body stacktrace")
        for (text in listOf(value.formatChatMessage(tokyo), value.spokenMessage())) {
            assertFalse(text.contains("test-secret"))
            assertFalse(text.contains("raw-response-body"))
            assertFalse(text.contains("stacktrace"))
            assertFalse(text.contains(value.operationId))
            assertFalse(text.contains(requireNotNull(value.registration).deviceId))
            assertFalse(text.contains(value.registration.revision))
        }
    }

    @Test
    fun registrationNamesCannotInjectExtraLinesFormattingOrDirectionalControls() {
        val value = result.copy(
            registration = requireNotNull(result.registration).copy(name = "\n\t<**[玄関]**>「」\u202e\u2028"),
        )
        assertTrue(value.formatChatMessage(tokyo).startsWith("「玄関」の"))
        assertEquals(2, value.formatChatMessage(tokyo).lines().size)
        assertTrue(value.spokenMessage().startsWith("玄関の"))
        assertFalse(value.spokenMessage().any { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() })

        val longName = result.copy(registration = result.registration!!.copy(name = "鍵".repeat(300)))
        assertFalse(longName.formatChatMessage(tokyo).contains("鍵".repeat(81)))
    }

    @Test
    fun unknownRegistrationAndUnavailableBatteryHaveExplicitFallbacks() {
        val unregistered = result.copy(
            registration = null, action = null, outcome = SesameOperationOutcome.FAILED,
            snapshot = null, commandAttempted = false,
        )
        assertEquals("セサミの状態確認に失敗しました。", unregistered.spokenMessage())
        assertFalse(unregistered.formatChatMessage(tokyo).contains("null"))

        val noBattery = result.copy(action = null, commandAttempted = false, snapshot = snapshot.copy(batteryPercent = null, batteryVoltage = null))
        assertTrue(noBattery.spokenMessage().contains("電池残量は確認できませんでした"))
        assertFalse(noBattery.spokenMessage().contains("0パーセント"))
    }

    @Test
    fun invalidBatteryValuesAreNotInventedOrClampedAndVoltageRemainsDistinctFromPercentage() {
        for (percentage in listOf(-1, 101)) {
            val value = result.copy(action = null, commandAttempted = false, snapshot = snapshot.copy(batteryPercent = percentage))
            assertTrue(value.spokenMessage().contains("電池残量は確認できませんでした"))
            assertTrue(value.spokenMessage().contains("電池電圧は5.9ボルト"))
            assertFalse(value.spokenMessage().contains("パーセント"))
        }
    }

    @Test
    fun alreadySatisfiedCannotHideAnAttemptedCommandOrDescribeAStatusOnlyRead() {
        assertEquals(
            SesameOperationOutcome.UNKNOWN,
            result.copy(outcome = SesameOperationOutcome.ALREADY_SATISFIED).displayOutcome,
        )
        assertEquals(
            SesameOperationOutcome.UNKNOWN,
            result.copy(action = null, outcome = SesameOperationOutcome.ALREADY_SATISFIED, commandAttempted = false).displayOutcome,
        )
    }
}
