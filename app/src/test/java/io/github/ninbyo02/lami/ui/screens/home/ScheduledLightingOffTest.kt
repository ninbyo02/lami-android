package io.github.ninbyo02.lami.ui.screens.home

import android.app.AlarmManager
import android.content.Context
import android.content.ContextWrapper
import io.github.ninbyo02.lami.infrared.InfraredTransmitSettings
import io.github.ninbyo02.lami.infrared.InfraredTransmitSettingsStore
import io.github.ninbyo02.lami.infrared.InfraredTransmitSource
import io.github.ninbyo02.lami.infrared.IrRemoteAction
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.IrSignalSource
import io.github.ninbyo02.lami.infrared.PanasonicLightingOperation
import io.github.ninbyo02.lami.infrared.PhoneIrCapabilities
import io.github.ninbyo02.lami.infrared.RemoteChatPermissionMode
import io.github.ninbyo02.lami.infrared.RemoteChatPermissionStore
import io.github.ninbyo02.lami.infrared.RemoteControlApi
import io.github.ninbyo02.lami.infrared.RemoteControlCoordinator
import io.github.ninbyo02.lami.infrared.RemoteControlPorts
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.infraredTransmitSnapshot
import io.github.ninbyo02.lami.infrared.panasonicLightingSignal
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ScheduledLightingOffTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test fun exactWakeupAlarmSendsOnceAndPersistsOnlyRemoAcceptance() {
        val fixture = Fixture()
        val plan = fixture.prepare()
        assertEquals(fixture.epoch + 30 * 60_000, plan.triggerAtEpochMs)
        val record = fixture.scheduler.schedule(plan).getOrThrow()
        assertEquals(plan.id, record.id)
        val alarm = checkNotNull(fixture.alarms.peekNextScheduledAlarm())
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, alarm.type)
        assertEquals(plan.triggerElapsedMs, alarm.triggerAtTime)
        assertTrue(alarm.allowWhileIdle)
        fixture.scheduler.dispatch(plan.id)
        assertEquals(0, fixture.sent)
        fixture.elapsed = plan.triggerElapsedMs
        fixture.scheduler.dispatch(plan.id)
        fixture.newScheduler().dispatch(plan.id)
        assertEquals(1, fixture.sent)
        val persisted = fixture.newScheduler().records().single()
        assertEquals(ScheduledLightingOffStatus.ACCEPTED, persisted.status)
        assertTrue(persisted.detail.contains("照明の状態は未確認"))
    }

    @Test fun cancellationAndPermissionChangesPreventSending() {
        val fixture = Fixture()
        val cancelled = fixture.prepare()
        fixture.scheduler.schedule(cancelled).getOrThrow()
        assertTrue(fixture.scheduler.cancel(cancelled.id))
        assertNull(fixture.alarms.peekNextScheduledAlarm())
        assertTrue(fixture.scheduler.schedule(cancelled).isFailure)
        val revoked = fixture.prepare()
        fixture.scheduler.schedule(revoked).getOrThrow()
        fixture.changePermission(RemoteChatPermissionMode.OFF)
        fixture.elapsed = revoked.triggerElapsedMs
        fixture.scheduler.dispatch(cancelled.id)
        fixture.scheduler.dispatch(revoked.id)
        assertEquals(0, fixture.sent)
        val statuses = fixture.scheduler.records().associate { it.id to it.status }
        assertEquals(ScheduledLightingOffStatus.CANCELLED, statuses[cancelled.id])
        assertEquals(ScheduledLightingOffStatus.FAILED, statuses[revoked.id])
    }

    @Test fun missingAlarmAccessStaleBookingAndNewBootNeverStartASend() {
        val fixture = Fixture()
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        assertTrue(fixture.tryPrepare().exceptionOrNull() is ScheduledLightingOffPermissionRequired)
        assertNull(fixture.alarms.peekNextScheduledAlarm())
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val plan = fixture.prepare()
        assertTrue(fixture.scheduler.schedule(plan) { false }.isFailure)
        assertNull(fixture.alarms.peekNextScheduledAlarm())
        fixture.scheduler.schedule(plan).getOrThrow()
        fixture.boot++
        fixture.scheduler.dispatch(plan.id)
        assertEquals(0, fixture.sent)
        assertTrue(fixture.scheduler.records().single().detail.contains("再起動"))
    }

    @Test fun routingChangeAndLateDeliveryNeverStartASend() {
        val fixture = Fixture()
        val oldRoute = fixture.prepare()
        fixture.scheduler.schedule(oldRoute).getOrThrow()
        fixture.changeHost("192.0.2.2")
        val late = fixture.prepare()
        fixture.scheduler.schedule(late).getOrThrow()
        fixture.elapsed = oldRoute.triggerElapsedMs
        fixture.scheduler.dispatch(oldRoute.id)
        fixture.elapsed = late.triggerElapsedMs + 120_001
        fixture.scheduler.dispatch(late.id)
        assertEquals(0, fixture.sent)
        assertTrue(fixture.scheduler.records().all { it.status == ScheduledLightingOffStatus.FAILED })
    }

    @Test fun claimedAlarmRejectsAnotherDeliveryAndCancellationWhileSending() {
        val fixture = Fixture()
        val plan = fixture.prepare()
        fixture.scheduler.schedule(plan).getOrThrow()
        fixture.elapsed = plan.triggerElapsedMs
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        fixture.onSend = {
            started.countDown()
            check(finish.await(5, TimeUnit.SECONDS))
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val sending = executor.submit { fixture.scheduler.dispatch(plan.id) }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertEquals(ScheduledLightingOffStatus.SENDING, fixture.scheduler.records().single().status)
            val cancellation = fixture.scheduler.cancelReservations(ChatTimerRequest.CancelLighting())
            assertFalse(cancellation.outcome.success)
            assertTrue(cancellation.outcome.message.contains("取り消せません"))
            assertFalse(fixture.scheduler.cancel(plan.id))
            fixture.newScheduler().dispatch(plan.id)
            finish.countDown()
            sending.get(5, TimeUnit.SECONDS)
            assertEquals(1, fixture.sent)
            assertEquals(ScheduledLightingOffStatus.ACCEPTED, fixture.scheduler.records().single().status)
        } finally {
            finish.countDown()
            executor.shutdown()
        }
    }

    @Test fun remainingQueryUsesTheSavedDeadlineAfterTwentyMinutesWithoutReschedulingOrSending() {
        val fixture = Fixture()
        val plan = fixture.prepare()
        val record = fixture.scheduler.schedule(plan).getOrThrow()
        fixture.elapsed += 20 * 60_000
        fixture.epoch += 20 * 60_000
        val alarm = fixture.alarms.peekNextScheduledAlarm()
        val result = countdownStatus(CountdownTarget.ALL, null, fixture.newScheduler())
        assertTrue(result.outcome.success)
        assertTrue(result.outcome.message, result.outcome.message.contains("消灯まで、残り10分です"))
        assertFalse(result.outcome.message.contains("30分"))
        assertEquals(record.id, result.lightingId)
        assertSame(alarm, fixture.alarms.peekNextScheduledAlarm())
        assertEquals(0, fixture.sent)
        fixture.epoch += 5 * 3_600_000
        assertEquals(600_000L, fixture.newScheduler().remaining(record))
        assertEquals(fixture.epoch + 600_000, fixture.scheduler.displayDeadline(record))
        fixture.elapsed += 1234
        assertEquals("09:59", chatTimerCountdown(fixture.scheduler.remaining(record)))
    }

    @Test fun genericRemainingIncludesBothKindsAndExplicitQueriesKeepTheirOwnScope() {
        val fixture = Fixture()
        fixture.scheduler.schedule(fixture.prepare()).getOrThrow()
        fixture.elapsed += 20 * 60_000; fixture.epoch += 20 * 60_000
        val timers = fixture.timers()
        val normal = timers.start(5 * 60_000L).timerId!!
        val all = countdownStatus(CountdownTarget.ALL, timers, fixture.scheduler)
        assertTrue(all.outcome.message.contains("残り5分"))
        assertTrue(all.outcome.message.contains("残り10分"))
        assertNull(all.lightingId); assertNull(all.outcome.timerId)
        val normalOnly = countdownStatus(CountdownTarget.TIMERS, timers, fixture.scheduler)
        assertEquals(normal, normalOnly.outcome.timerId)
        assertFalse(normalOnly.outcome.message.contains("消灯"))
        val lightOnly = countdownStatus(CountdownTarget.LIGHTING, timers, fixture.scheduler)
        assertTrue(lightOnly.outcome.message.contains("残り10分"))
        assertFalse(lightOnly.outcome.message.contains("残り5分"))
        assertNotNull(lightOnly.lightingId)
        assertEquals(0, fixture.sent)
    }

    @Test fun queryingZeroCancelledAndExpiredReservationsNeverSendsOrRestartsThem() {
        val fixture = Fixture()
        val plan = fixture.prepare()
        fixture.scheduler.schedule(plan).getOrThrow()
        fixture.elapsed = plan.triggerElapsedMs
        val due = countdownStatus(CountdownTarget.LIGHTING, null, fixture.scheduler)
        assertTrue(due.outcome.message.contains("予定時刻"))
        assertFalse(due.outcome.message.contains("残り1秒"))
        assertEquals(0, fixture.sent)
        fixture.elapsed += 120_001
        val expired = countdownStatus(CountdownTarget.ALL, null, fixture.scheduler)
        assertTrue(expired.outcome.message.contains("ありません"))
        assertEquals(ScheduledLightingOffStatus.FAILED, fixture.scheduler.records().single().status)
        val another = fixture.prepare()
        fixture.scheduler.schedule(another).getOrThrow()
        fixture.scheduler.cancel(another.id)
        val cancelled = countdownStatus(CountdownTarget.LIGHTING, null, fixture.scheduler)
        assertTrue(cancelled.outcome.message.contains("取り消しました"))
        assertEquals(0, fixture.sent)
    }

    @Test fun onAndFullOnArePersistedAndSendExactlyTheirOwnSignalOnceAtTheDeadline() {
        for (operation in listOf(ScheduledLightingOperation.ON, ScheduledLightingOperation.FULL_ON)) {
            val fixture = Fixture(operation)
            val plan = fixture.prepare()
            val record = fixture.scheduler.schedule(plan).getOrThrow()
            assertEquals(operation, fixture.newScheduler().records().single().operation)
            assertEquals(operation, record.operation)
            fixture.scheduler.dispatch(plan.id)
            assertEquals(0, fixture.sent)
            fixture.elapsed = plan.triggerElapsedMs
            fixture.newScheduler().dispatch(plan.id)
            fixture.scheduler.dispatch(plan.id)
            assertEquals(1, fixture.sent)
            assertTrue(fixture.scheduler.records().single().detail.contains(operation.label))
        }
    }

    @Test fun oldOffRecordsWithoutAnOperationRemainOffAndUnknownOperationsNeverSend() {
        val fixture = Fixture()
        val plan = fixture.prepare()
        fixture.scheduler.schedule(plan).getOrThrow()
        val file = fixture.storage.resolve("scheduled-lighting-off.json")
        val data = org.json.JSONObject(file.readText())
        data.getJSONArray("records").getJSONObject(0).remove("operation")
        file.writeText(data.toString())
        val oldBytes = file.readBytes()
        assertEquals(ScheduledLightingOperation.OFF, fixture.newScheduler().records().single().operation)
        assertArrayEquals(oldBytes, file.readBytes())
        fixture.elapsed = plan.triggerElapsedMs
        fixture.scheduler.dispatch(plan.id)
        assertEquals(1, fixture.sent)
        val other = Fixture(ScheduledLightingOperation.ON)
        val next = other.prepare()
        other.scheduler.schedule(next).getOrThrow()
        val unknownFile = other.storage.resolve("scheduled-lighting-off.json")
        val unknown = org.json.JSONObject(unknownFile.readText())
        unknown.getJSONArray("records").getJSONObject(0).put("operation", "SLEEP_30")
        unknownFile.writeText(unknown.toString())
        other.elapsed = next.triggerElapsedMs
        assertTrue(runCatching { other.scheduler.dispatch(next.id) }.isFailure)
        assertEquals(0, other.sent)
    }

    @Test fun mixedReservationsHaveScopedRemainingTimesAndCannotSwapAnOffButtonForOn() {
        val fixture = Fixture()
        val off = fixture.prepare()
        fixture.scheduler.schedule(off).getOrThrow()
        val on = fixture.prepare(ScheduledLightingOperation.ON)
        assertTrue(fixture.scheduler.schedule(on.copy(actionId = off.actionId)).isFailure)
        fixture.scheduler.schedule(on).getOrThrow()
        val status = countdownStatus(CountdownTarget.LIGHTING, null, fixture.scheduler, lightingOperation = ScheduledLightingOperation.ON)
        assertTrue(status.outcome.message.contains("点灯まで、残り30分"))
        assertFalse(status.outcome.message.contains("消灯"))
        assertEquals(on.id, status.lightingId)
        assertTrue(fixture.scheduler.cancel(on.id))
        fixture.elapsed = on.triggerElapsedMs
        fixture.scheduler.dispatch(on.id)
        assertEquals(0, fixture.sent)
        assertEquals(ScheduledLightingOffStatus.SCHEDULED, fixture.scheduler.records().single { it.id == off.id }.status)
    }

    @Test fun chatCancellationStopsOnlyMatchingReservationsAndLateDeliveryCannotSendOrStopTheNormalTimer() {
        val fixture = Fixture()
        val off = fixture.prepare()
        val on = fixture.prepare(ScheduledLightingOperation.ON)
        fixture.scheduler.schedule(off).getOrThrow(); fixture.scheduler.schedule(on).getOrThrow()
        val timers = fixture.timers(); val normal = timers.start(60_000).timerId!!
        val result = fixture.scheduler.cancelReservations(ChatTimerRequest.CancelLighting(ScheduledLightingOperation.ON))
        assertTrue(result.outcome.success); assertEquals(on.id, result.lightingId)
        assertTrue(result.outcome.message.contains("点灯予約1件を取り消しました"))
        assertEquals(ScheduledLightingOffStatus.CANCELLED, fixture.newScheduler().records().single { it.id == on.id }.status)
        assertEquals(ScheduledLightingOffStatus.SCHEDULED, fixture.scheduler.records().single { it.id == off.id }.status)
        assertEquals(ChatTimerStatus.RUNNING, timers.records().single { it.id == normal }.status)
        fixture.elapsed = on.triggerElapsedMs
        fixture.scheduler.dispatch(on.id)
        assertEquals(0, fixture.sent)
        assertTrue(fixture.scheduler.cancelReservations(ChatTimerRequest.CancelLighting()).outcome.success)
        assertNull(fixture.alarms.peekNextScheduledAlarm())
        assertTrue(fixture.newScheduler().records().all { it.status == ScheduledLightingOffStatus.CANCELLED })
        assertEquals("対象の予約なし", fixture.scheduler.cancelReservations(ChatTimerRequest.CancelLighting()).outcome.status)
    }

    @Test fun multipleDevicesRequireAScopeUnlessTheUserExplicitlyCancelsAllReservations() {
        val fixture = Fixture(withSecondLight = true)
        val first = fixture.prepare()
        val second = fixture.prepareOther()
        fixture.scheduler.schedule(first).getOrThrow(); fixture.scheduler.schedule(second).getOrThrow()
        val ambiguous = fixture.scheduler.cancelReservations(ChatTimerRequest.CancelLighting())
        assertFalse(ambiguous.outcome.success)
        assertTrue(fixture.scheduler.records().all { it.status == ScheduledLightingOffStatus.SCHEDULED })
        val scoped = fixture.scheduler.cancelReservations(ChatTimerRequest.CancelLighting(deviceName = "寝室ライト"))
        assertTrue(scoped.outcome.success); assertEquals(second.id, scoped.lightingId)
        assertEquals(ScheduledLightingOffStatus.SCHEDULED, fixture.scheduler.records().single { it.id == first.id }.status)
        assertTrue(fixture.scheduler.cancelReservations(ChatTimerRequest.CancelLighting(all = true)).outcome.success)
        assertTrue(fixture.scheduler.records().all { it.status == ScheduledLightingOffStatus.CANCELLED })
        assertNull(fixture.alarms.peekNextScheduledAlarm()); assertEquals(0, fixture.sent)
    }

    @Test fun aClockReservationUsesRtcAndOnlyFiresAtTheRequestedWallClockInstant() {
        val fixture = Fixture()
        val target = fixture.epoch + 70_000
        val plan = fixture.prepareAt(target)
        val record = fixture.scheduler.schedule(plan).getOrThrow()
        assertTrue(record.absolute)
        val alarm = checkNotNull(fixture.alarms.peekNextScheduledAlarm())
        assertEquals(AlarmManager.RTC_WAKEUP, alarm.type); assertEquals(target, alarm.triggerAtTime)
        fixture.elapsed += 120_000
        assertEquals(70_000L, fixture.scheduler.remaining(record))
        fixture.scheduler.dispatch(plan.id); assertEquals(0, fixture.sent)
        fixture.epoch = target - 1
        fixture.scheduler.dispatch(plan.id); assertEquals(0, fixture.sent)
        fixture.epoch = target
        fixture.newScheduler().dispatch(plan.id); fixture.scheduler.dispatch(plan.id)
        assertEquals(1, fixture.sent)
        assertTrue(fixture.newScheduler().records().single().absolute)
    }

    @Test fun ClockCorrectionsChangeOnlyAbsoluteCountdownsAndBothKindsRemainCancellable() {
        val fixture = Fixture()
        val relative = fixture.scheduler.schedule(fixture.prepare()).getOrThrow()
        val absolute = fixture.scheduler.schedule(fixture.prepareAt(fixture.epoch + 30 * 60_000)).getOrThrow()
        fixture.epoch += 20 * 60_000
        assertEquals(30 * 60_000L, fixture.scheduler.remaining(relative))
        assertEquals(10 * 60_000L, fixture.scheduler.remaining(absolute))
        assertEquals(absolute.triggerAtEpochMs, fixture.scheduler.displayDeadline(absolute))
        assertTrue(fixture.scheduler.cancelReservations(ChatTimerRequest.CancelLighting()).outcome.success)
        assertNull(fixture.alarms.peekNextScheduledAlarm())
        fixture.epoch = absolute.triggerAtEpochMs
        fixture.scheduler.dispatch(absolute.id); fixture.scheduler.dispatch(relative.id)
        assertEquals(0, fixture.sent)
    }

    @Test fun PastTimesLateConfirmationAndAnInvalidClockBasisNeverSend() {
        val fixture = Fixture()
        assertTrue(fixture.tryPrepareAt(fixture.epoch).isFailure)
        assertTrue(fixture.tryPrepareAt(fixture.epoch + MAX_ABSOLUTE_LIGHTING_AHEAD_MS + 1).isFailure)
        val plan = fixture.prepareAt(fixture.epoch + 1000)
        fixture.epoch += 1001
        assertTrue(fixture.scheduler.schedule(plan).isFailure)
        assertNull(fixture.alarms.peekNextScheduledAlarm())
        val next = fixture.prepareAt(fixture.epoch + 1000)
        fixture.scheduler.schedule(next).getOrThrow()
        val file = fixture.storage.resolve("scheduled-lighting-off.json")
        val data = org.json.JSONObject(file.readText()); data.getJSONArray("records").getJSONObject(0).put("absolute", "true")
        file.writeText(data.toString()); fixture.epoch += 1000
        assertTrue(runCatching { fixture.scheduler.dispatch(next.id) }.isFailure)
        assertEquals(0, fixture.sent)
    }

    private inner class Fixture(val operation: ScheduledLightingOperation = ScheduledLightingOperation.OFF, val withSecondLight: Boolean = false) {
        val storage = temporaryFolder.newFolder()
        private val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = storage
        }
        private val settings = InfraredTransmitSettingsStore(context)
        private val permissions = RemoteChatPermissionStore(context)
        private val deviceId = "test-light"
        private val signal = panasonicLightingSignal(operation.signalOperation, 1, 38)
        private val device = IrRemoteDevice(deviceId, "照明", "照明",
            ScheduledLightingOperation.entries.map { op -> IrRemoteAction("verified-${op.name}", op.label,
                panasonicLightingSignal(op.signalOperation, 1, 38), signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE) },
            RemoteModel.PANASONIC_HK9488.id)
        private val coordinator = RemoteControlCoordinator()
        var elapsed = 10_000L
        var epoch = 1_700_000_000_000L
        var boot = 1
        var sent = 0
        var onSend: () -> Unit = {}
        val alarms = shadowOf(checkNotNull(context.getSystemService(AlarmManager::class.java)))
        val scheduler = newScheduler()

        init {
            ShadowAlarmManager.setCanScheduleExactAlarms(true)
            changeHost("192.0.2.1")
            changePermission(RemoteChatPermissionMode.DAILY)
        }

        fun newScheduler() = ScheduledLightingOff(context, ::api, { elapsed }, { epoch }, { boot })
        fun timers() = ChatTimers(context, object : ChatTimerAlarms {
            override fun allowed() = true
            override fun register(record: ChatTimerRecord) = Unit
            override fun cancel(id: String) = Unit
        }, object : ChatTimerNotifications {
            override fun allowed() = true
            override fun show(record: ChatTimerRecord, audible: Boolean) = error("Timer is not due")
            override fun dismiss(id: String) = Unit
            override fun active(id: String) = false
        }, { elapsed }, { epoch }, { boot }, storage)
        fun tryPrepare(requested: ScheduledLightingOperation = operation) = scheduler.prepare(30, deviceId, "verified-${requested.name}", api { false }.catalog().devices.single { it.id == deviceId }.revision, requested)
        fun prepare(requested: ScheduledLightingOperation = operation) = tryPrepare(requested).getOrThrow()
        fun tryPrepareAt(at: Long) = scheduler.prepareAt(at, deviceId, "verified-${operation.name}", api { false }.catalog().devices.single { it.id == deviceId }.revision, operation)
        fun prepareAt(at: Long) = tryPrepareAt(at).getOrThrow()
        fun prepareOther() = scheduler.prepare(30, "other-light", "other-verified-OFF", api { false }.catalog().devices.single { it.id == "other-light" }.revision).getOrThrow()
        fun changeHost(host: String) = settings.save(InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO, host))
        fun changePermission(mode: RemoteChatPermissionMode) {
            api { false }.catalog().devices.forEach { assertTrue(permissions.set(it.id, it.revision, mode)) }
        }

        private fun api(active: () -> Boolean) = RemoteControlApi(
            RemoteControlPorts(
                loadDevices = { if (withSecondLight) listOf(device, device.copy(id = "other-light", name = "寝室ライト",
                    actions = device.actions.map { it.copy(id = "other-${it.id}") })) else listOf(device) },
                capabilities = { PhoneIrCapabilities(true, listOf(38_000..38_000)) },
                transmit = { error("Phone IR is not allowed") },
                loadAcState = { error("Unexpected AC read") },
                saveAcState = { _, _ -> error("Unexpected AC write") },
                loadAcAuxState = { error("Unexpected AC read") },
                saveAcAuxState = { _, _ -> error("Unexpected AC write") },
                isRequestValid = active,
                transmitSnapshot = { infraredTransmitSnapshot(settings.load()) },
                transmitRouted = { _, emitted ->
                    check(emitted == signal)
                    sent++
                    onSend()
                },
            ), coordinator,
        )
    }
}
