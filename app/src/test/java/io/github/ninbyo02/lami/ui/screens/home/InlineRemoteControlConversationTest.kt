package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.infrared.*
import io.github.ninbyo02.remotest.RemoSignal
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class InlineRemoteControlConversationTest {
    @Test fun automaticPercentSetupMeasuresAndSavesWithoutAModelOrManualMessages() = runBlocking {
        for (source in listOf(InfraredTransmitSnapshot(), remoSnapshot)) {
            val fixture = Fixture()
            fixture.devices = listOf(autoLight()); fixture.transmitSnapshot = source
            val meter = FixtureLuxMeter(fixture)
            fixture.luxMeterFactory = { meter }
            try {
                fixture.sendText("照明の％設定を自動で始めて")
                assertEquals(19, fixture.percentStore.read("percent-light")!!.calibratedSteps)
                assertNull(fixture.percentStore.read("percent-light")!!.calibrationPresses)
                assertEquals(26, fixture.sent.size)
                assertEquals(panasonicLightingSignal(PanasonicLightingOperation.FULL_ON, 1, 38), fixture.sent.last())
                assertTrue(meter.closed)
                assertFalse(fixture.controller.state.value.lightingAutoCalibration)
                assertEquals(InlineRemoteControlPhase.COMPLETED, fixture.rows.last().remoteControlCardMetadata()?.phase)
                assertTrue(fixture.rows.last().message.contains("自動登録が完了"))
                fixture.sendText("照明を70%にして")
                assertEquals(33, fixture.sent.size)
                assertEquals(0, fixture.factories.get()); assertEquals(0, fixture.model.replyCalls.get())
            } finally { fixture.close() }
        }
    }

    @Test fun automaticSetupFailureCancellationAndRevocationPreserveTheSavedCalibrationAndCloseTheMeter() = runBlocking {
        for (mode in listOf("cancel", "uncertain", "sensor", "permission")) {
            val permission = AtomicReference(RemoteChatPermissionMode.DAILY)
            val fixture = Fixture(permissions = RemoteChatPermissions({ _, _ -> permission.get() }, { _, _ -> false }))
            fixture.devices = listOf(autoLight()); fixture.transmitSnapshot = remoSnapshot
            val device = fixture.catalog().single()
            fixture.percentStore.compareAndSet(device.id, null, LightingPercentProfile(device.revision, 1, 10))
            val meter = FixtureLuxMeter(fixture, failAtRead = if (mode == "sensor") 3 else null)
            fixture.luxMeterFactory = { meter }
            fixture.onTransmit = {
                if (mode == "cancel" && fixture.sent.size == 3) fixture.controller.cancel()
                if (mode == "uncertain" && fixture.sent.size == 3) error("unknown send result")
                if (mode == "permission") permission.set(RemoteChatPermissionMode.OFF)
            }
            try {
                fixture.sendText("照明の％設定を自動で始めて")
                assertEquals(when (mode) { "sensor" -> 2; "permission" -> 1; else -> 3 }, fixture.sent.size)
                assertEquals(10, fixture.percentStore.read(device.id)!!.calibratedSteps)
                assertNull(fixture.percentStore.read(device.id)!!.calibrationPresses)
                assertFalse(fixture.percentStore.read(device.id)!!.pending)
                assertTrue(meter.closed)
                assertEquals(if (mode == "uncertain") InlineRemoteControlPhase.UNKNOWN else InlineRemoteControlPhase.INTERRUPTED,
                    fixture.rows.last().remoteControlCardMetadata()?.phase)
                assertFalse(fixture.rows.last().message.contains("自動登録が完了"))
                val count = fixture.sent.size
                fixture.controller.onBackground(); fixture.controller.onForeground(); delay(100)
                assertEquals(count, fixture.sent.size)
            } finally { fixture.close() }
        }
    }

    @Test fun stoppingDuringSensorPreparationSendsNothingAndAbsentSensorsCannotOverwriteProfiles() = runBlocking {
        val fixture = Fixture()
        fixture.devices = listOf(autoLight()); fixture.transmitSnapshot = remoSnapshot
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        var closed = false
        fixture.luxMeterFactory = { object : LightingLuxMeter {
            override suspend fun readStable(): LightingLuxReading { entered.complete(Unit); release.await(); return LightingLuxReading(200.0) }
            override fun close() { closed = true }
        } }
        try {
            val command = "照明の％設定を自動で始めて"
            fixture.controller.submit(fixture.policy.route(command, fixture.catalog(), nowMs = 1_000), command, 7)
            withTimeout(5_000) { entered.await() }
            assertTrue(fixture.controller.state.value.lightingAutoCalibration)
            fixture.controller.onBackground(); fixture.idle()
            assertTrue(closed); assertTrue(fixture.sent.isEmpty()); assertNull(fixture.percentStore.read("percent-light"))
            assertFalse(fixture.controller.state.value.lightingAutoCalibration)
            fixture.controller.onForeground(); fixture.luxMeterFactory = null
            fixture.sendText(command)
            assertTrue(fixture.sent.isEmpty()); assertNull(fixture.percentStore.read("percent-light"))
            assertTrue(fixture.rows.last().message.contains("センサー"))
        } finally { release.complete(Unit); fixture.close() }
    }

    private fun autoLight() = percentLight().let { light -> light.copy(actions = light.actions + IrRemoteAction("bright", "明るい",
        panasonicLightingSignal(PanasonicLightingOperation.BRIGHTER, 1, 38), IrPlaybackMode.ORIGINAL,
        signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)) }

    private class FixtureLuxMeter(val fixture: Fixture, val failAtRead: Int? = null) : LightingLuxMeter {
        var closed = false
        private var reads = 0
        override suspend fun readStable(): LightingLuxReading {
            if (++reads == failAtRead) throw LightingAutoCalibrationException("sensor failed")
            var level = 0
            fixture.sent.forEach { signal ->
                level = when (signal) {
                    panasonicLightingSignal(PanasonicLightingOperation.FULL_ON, 1, 38) -> 0
                    panasonicLightingSignal(PanasonicLightingOperation.DIMMER, 1, 38) -> (level + 1).coerceAtMost(19)
                    panasonicLightingSignal(PanasonicLightingOperation.BRIGHTER, 1, 38) -> (level - 1).coerceAtLeast(0)
                    else -> error("Unexpected IR packet")
                }
            }
            return LightingLuxReading(200.0 - 10.0 * level)
        }
        override fun close() { closed = true }
    }
    @Test fun percentRequiresCalibrationAndEndpointsNeedOnlyOneVerifiedSignal() = runBlocking {
        val fixture = Fixture()
        fixture.devices = listOf(percentLight()); fixture.transmitSnapshot = remoSnapshot
        try {
            for (text in listOf("照明の明るさを70%にして", "照明の明るさを最小にして")) {
                fixture.sendText(text)
                assertTrue(fixture.sent.isEmpty())
                assertTrue(fixture.rows.last().message.contains("％設定を始めて"))
            }
            for ((percent, operation) in listOf(0 to PanasonicLightingOperation.OFF, 100 to PanasonicLightingOperation.FULL_ON)) {
                fixture.sendText("照明を${percent}%にして")
                assertEquals(panasonicLightingSignal(operation, 1, 38), fixture.sent.last())
            }
            assertEquals(2, fixture.sent.size)
            assertEquals(0, fixture.factories.get())
        } finally { fixture.close() }
    }

    @Test fun percentCalibrationIsSavedThenAbsoluteTargetsAlwaysBeginAtFullOn() = runBlocking {
        val fixture = Fixture()
        fixture.devices = listOf(percentLight()); fixture.transmitSnapshot = remoSnapshot
        try {
            fixture.sendText("照明の％設定を始めて")
            assertEquals(panasonicLightingSignal(PanasonicLightingOperation.FULL_ON, 1, 38), fixture.sent.single())
            assertTrue(fixture.rows.last().message.contains("最後の変化しなかった1回を除いて"))
            // Fixture light takes 19 real changes, followed by one no-change press confirmed by its user.
            repeat(2) { fixture.sendText("照明を10回暗くして") }
            assertEquals(20, fixture.percentStore.read("percent-light")!!.calibrationPresses)
            val beforeFinish = fixture.sent.size
            fixture.sendText("照明の％設定を完了して")
            assertEquals(beforeFinish, fixture.sent.size)
            assertEquals(19, fixture.percentStore.read("percent-light")!!.calibratedSteps)
            assertTrue(fixture.rows.last().message.contains("登録しました"))
            repeat(2) {
                val before = fixture.sent.size
                fixture.sendText("照明の明るさを70%にして")
                assertEquals(listOf(panasonicLightingSignal(PanasonicLightingOperation.FULL_ON, 1, 38)) +
                    List(6) { panasonicLightingSignal(PanasonicLightingOperation.DIMMER, 1, 38) }, fixture.sent.drop(before))
                assertEquals(InlineRemoteControlPhase.COMPLETED, fixture.rows.last().remoteControlCardMetadata()?.phase)
                assertTrue(fixture.rows.last().message.contains("70％目安"))
                assertTrue(fixture.rows.last().message.contains("光量の実測値ではありません"))
            }
            val beforeMinimum = fixture.sent.size
            fixture.sendText("照明の明るさを最小にして")
            assertEquals(listOf(panasonicLightingSignal(PanasonicLightingOperation.FULL_ON, 1, 38)) +
                List(19) { panasonicLightingSignal(PanasonicLightingOperation.DIMMER, 1, 38) }, fixture.sent.drop(beforeMinimum))
            assertTrue(fixture.rows.last().message.contains("5％目安"))
            assertEquals(19, fixture.percentStore.read("percent-light")!!.calibratedSteps)
            assertEquals(0, fixture.factories.get()); assertEquals(0, fixture.model.replyCalls.get())
        } finally { fixture.close() }
    }

    @Test fun percentCancellationAndUncertainSendsCannotClaimTheTargetOrResumeTheRest() = runBlocking {
        for (uncertain in listOf(false, true)) {
            val fixture = Fixture()
            fixture.devices = listOf(percentLight()); fixture.transmitSnapshot = remoSnapshot
            val device = fixture.catalog().single()
            fixture.percentStore.compareAndSet(device.id, null, LightingPercentProfile(device.revision, 1, 19))
            fixture.onTransmit = { if (fixture.sent.size == 3) {
                if (uncertain) error("unknown HTTP result") else fixture.controller.cancel()
            } }
            try {
                fixture.sendText("照明を70%にして")
                assertEquals(3, fixture.sent.size)
                val row = fixture.rows.last()
                assertEquals(if (uncertain) InlineRemoteControlPhase.UNKNOWN else InlineRemoteControlPhase.INTERRUPTED, row.remoteControlCardMetadata()?.phase)
                assertNull(row.remoteControlCardMetadata()?.remoReceipt)
                assertTrue(row.message.contains("指定した明るさになったことは確認できません"))
                assertTrue(row.message.contains(if (uncertain) "全7回のうち2回" else "全7回のうち3回"))
                fixture.controller.onBackground(); fixture.controller.onForeground(); delay(150)
                assertEquals(3, fixture.sent.size)
            } finally { fixture.close() }
        }
    }

    @Test fun percentCalibrationCannotFinishAfterUncertainDimmingAndCancelPreservesTheOldSavedProfile() = runBlocking {
        val fixture = Fixture()
        fixture.devices = listOf(percentLight()); fixture.transmitSnapshot = remoSnapshot
        val device = fixture.catalog().single()
        fixture.percentStore.compareAndSet(device.id, null, LightingPercentProfile(device.revision, 1, 19))
        try {
            fixture.sendText("照明の％設定を始めて")
            fixture.onTransmit = { error("unknown result") }
            fixture.sendText("照明を1つ暗くして")
            assertTrue(fixture.percentStore.read(device.id)!!.pending)
            val before = fixture.sent.size
            fixture.sendText("照明の％設定を完了して")
            assertEquals(before, fixture.sent.size)
            assertTrue(fixture.rows.last().message.contains("確定できません"))
            fixture.sendText("照明の％設定を中止して")
            assertNull(fixture.percentStore.read(device.id)!!.calibrationPresses)
            assertEquals(19, fixture.percentStore.read(device.id)!!.calibratedSteps)
        } finally { fixture.close() }
    }

    @Test fun percentUsesCurrentPermissionsAndRejectsForgedRoutesChangedSignalsAndStaleCalibration() = runBlocking {
        val permission = AtomicReference(RemoteChatPermissionMode.CONFIRM)
        val fixture = Fixture(permissions = RemoteChatPermissions({ _, _ -> permission.get() }, { _, _ -> false }))
        fixture.devices = listOf(percentLight()); fixture.transmitSnapshot = remoSnapshot
        val device = fixture.catalog().single()
        fixture.percentStore.compareAndSet(device.id, null, LightingPercentProfile(device.revision, 1, 19))
        try {
            val text = "照明を70%にして"
            val route = fixture.policy.route(text, fixture.catalog(), nowMs = 1_000) as RemoteControlConversationRoute.Operation
            fixture.controller.submit(route, text, 7)
            val confirmation = fixture.awaitRemoteConfirmation()
            assertTrue(confirmation.operationLabel.contains("全灯の後、6回"))
            assertTrue(fixture.sent.isEmpty())
            fixture.controller.cancel(); fixture.idle()
            fixture.controller.submit(route, text, 7)
            val changedCalibration = fixture.awaitRemoteConfirmation()
            val saved = fixture.percentStore.read(device.id)!!
            val changed = saved.copy(calibratedSteps = 18)
            assertTrue(fixture.percentStore.compareAndSet(device.id, saved, changed))
            assertTrue(fixture.controller.confirmRemoteOperation(7, changedCalibration.id))
            fixture.idle(); assertTrue(fixture.sent.isEmpty())
            assertTrue(fixture.percentStore.compareAndSet(device.id, changed, saved))
            val forged = route.copy(directLightingPercent = route.directLightingPercent!!.copy(request = LightingPercentRequest(30)))
            fixture.controller.submit(forged, text, 7); fixture.idle(); assertTrue(fixture.sent.isEmpty())
            permission.set(RemoteChatPermissionMode.DAILY)
            fixture.onTransmit = { permission.set(RemoteChatPermissionMode.OFF) }
            fixture.sendText(text)
            assertEquals(1, fixture.sent.size)
            assertEquals(InlineRemoteControlPhase.INTERRUPTED, fixture.rows.last().remoteControlCardMetadata()?.phase)
            fixture.onTransmit = {}; permission.set(RemoteChatPermissionMode.DAILY)
            fixture.devices = fixture.devices.map { it.copy(name = "変更後の照明") }
            fixture.controller.submit(route, text, 7); fixture.idle(); assertEquals(1, fixture.sent.size)
            fixture.sendText(text)
            assertEquals(1, fixture.sent.size)
            assertTrue(fixture.rows.last().message.contains("最初の設定"))
        } finally { fixture.close() }
    }

    private suspend fun Fixture.sendText(text: String) {
        assertTrue(controller.submit(policy.route(text, catalog(), nowMs = 1_000), text, 7))
        idle()
    }

    private fun percentLight() = IrRemoteDevice("percent-light", "照明", "照明",
        listOf(PanasonicLightingOperation.FULL_ON, PanasonicLightingOperation.DIMMER, PanasonicLightingOperation.OFF).map { operation ->
            IrRemoteAction(operation.name, operation.label, panasonicLightingSignal(operation, 1, 38),
                IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
        }, RemoteModel.PANASONIC_HK9488.id)

    @Test fun brightnessSendsExactlyTheRequestedNumberFromEitherSourceWithoutAModel() = runBlocking {
        for (snapshot in listOf(InfraredTransmitSnapshot(), remoSnapshot)) for (brighter in listOf(true, false)) {
            val fixture = Fixture(permissions = RemoteChatPermissions({ _, _ -> RemoteChatPermissionMode.DAILY }, { _, _ -> false }))
            fixture.transmitSnapshot = snapshot; fixture.devices = listOf(brightnessLight())
            try {
                val command = if (brighter) "照明を5つ明るくして" else "照明を3段階暗くして"
                val count = if (brighter) 5 else 3
                assertTrue(fixture.controller.submit(fixture.policy.route(command, fixture.catalog(), nowMs = 1_000), command, 7))
                fixture.idle()
                assertEquals(count, fixture.sent.size)
                val operation = if (brighter) PanasonicLightingOperation.BRIGHTER else PanasonicLightingOperation.DIMMER
                assertTrue(fixture.sent.all { it == panasonicLightingSignal(operation, 1, 38) })
                assertEquals(InlineRemoteControlPhase.COMPLETED, fixture.rows.last().remoteControlCardMetadata()?.phase)
                assertTrue(fixture.rows.last().message.contains("${count}回"))
                assertEquals(0, fixture.factories.get()); assertEquals(0, fixture.model.replyCalls.get())
            } finally { fixture.close() }
        }
    }

    @Test fun brightnessCancellationAndRevocationStopAfterTheCompletedFirstPress() = runBlocking {
        for (cancel in listOf(true, false)) {
            val mode = AtomicReference(RemoteChatPermissionMode.DAILY)
            val fixture = Fixture(permissions = RemoteChatPermissions({ _, _ -> mode.get() }, { _, _ -> false }))
            fixture.transmitSnapshot = remoSnapshot; fixture.devices = listOf(brightnessLight())
            fixture.onTransmit = { if (cancel) fixture.controller.cancel() else mode.set(RemoteChatPermissionMode.OFF) }
            try {
                val command = "照明を5つ明るくして"
                fixture.controller.submit(fixture.policy.route(command, fixture.catalog(), nowMs = 1_000), command, 7)
                fixture.idle()
                assertEquals(1, fixture.sent.size)
                assertEquals(InlineRemoteControlPhase.INTERRUPTED, fixture.rows.last().remoteControlCardMetadata()?.phase)
                assertTrue(fixture.rows.last().message.contains("指定5回のうち1回"))
                assertTrue(fixture.rows.last().message.contains("残り4回は送信していません"))
            } finally { fixture.close() }
        }
    }

    @Test fun brightnessUncertainThirdPressStopsAndDoesNotRetryOrClaimAllFive() = runBlocking {
        val fixture = Fixture(permissions = RemoteChatPermissions({ _, _ -> RemoteChatPermissionMode.DAILY }, { _, _ -> false }))
        fixture.transmitSnapshot = remoSnapshot; fixture.devices = listOf(brightnessLight())
        fixture.onTransmit = { if (fixture.sent.size == 3) error("simulated send uncertainty") }
        try {
            val command = "照明を5つ明るくして"
            fixture.controller.submit(fixture.policy.route(command, fixture.catalog(), nowMs = 1_000), command, 7); fixture.idle()
            assertEquals(3, fixture.sent.size)
            assertEquals(InlineRemoteControlPhase.UNKNOWN, fixture.rows.last().remoteControlCardMetadata()?.phase)
            assertTrue(fixture.rows.last().message.contains("5回のうち2回"))
            assertTrue(fixture.rows.last().message.contains("残り2回は送信していません"))
        } finally { fixture.close() }
    }

    @Test fun countedBrightnessRequiresConfirmationAndRejectsForgedCountsOrChangedCatalogs() = runBlocking {
        val fixture = Fixture(permissions = RemoteChatPermissions({ _, _ -> RemoteChatPermissionMode.CONFIRM }, { _, _ -> false }))
        fixture.devices = listOf(brightnessLight()); val command = "照明を5つ明るくして"
        try {
            val route = fixture.policy.route(command, fixture.catalog(), nowMs = 1_000) as RemoteControlConversationRoute.Operation
            fixture.controller.submit(route, command, 7)
            val pending = fixture.awaitRemoteConfirmation()
            assertTrue(pending.operationLabel.contains("5回")); assertTrue(fixture.sent.isEmpty())
            fixture.controller.cancel(); fixture.idle(); assertTrue(fixture.sent.isEmpty())
            val forged = route.copy(directLightingBrightness = route.directLightingBrightness!!.copy(change = LightingBrightnessChange(true, 2)))
            fixture.controller.submit(forged, command, 7); fixture.idle(); assertTrue(fixture.sent.isEmpty())
            fixture.devices = fixture.devices.map { it.copy(name = "changed") }
            fixture.controller.submit(route, command, 7); fixture.idle(); assertTrue(fixture.sent.isEmpty())
        } finally { fixture.close() }
    }

    private fun brightnessLight() = IrRemoteDevice("brightness-light", "照明", "照明",
        listOf(PanasonicLightingOperation.BRIGHTER, PanasonicLightingOperation.DIMMER).map { operation ->
            IrRemoteAction(operation.name, operation.label, panasonicLightingSignal(operation, 1, 38),
                IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
        }, RemoteModel.PANASONIC_HK9488.id)

    @Test fun oneCompletedSendGetsOneReadOnlyReplyAndUpdatesTheSameNaturalAssistantRow() = runBlocking {
        val fixture = Fixture()
        val model = fixture.model
        model.reply = { prompt ->
            assertEquals(1, fixture.sent.size)
            assertEquals(3, model.calls.get())
            assertTrue(prompt.contains("\"signal_send_completed\":true"))
            assertTrue(prompt.contains("\"appliance_reception_confirmed\":false"))
            "{\"reply_index\":1}"
        }
        try {
            assertTrue(fixture.controller.submit(fixture.operation(), "照明を消して", 7))
            fixture.idle()
            assertEquals(1, fixture.sent.size)
            assertEquals(3, model.calls.get())
            assertEquals(1, model.replyCalls.get())
            assertEquals(1, model.finishes.get())
            assertEquals(2, fixture.rows.size)
            assertEquals(1, fixture.rows.count { !it.isSendbyMe })
            assertEquals(1, fixture.updates.get())
            val assistant = fixture.rows.single { !it.isSendbyMe }
            assertEquals("照明へ消灯の信号を送りました。", assistant.message)
            assertEquals(InlineRemoteControlPhase.COMPLETED, assistant.remoteControlCardMetadata()?.phase)
            assertEquals("送信処理済み（受信未確認）", assistant.remoteControlCardMetadata()?.status)
            assertTrue(assistant.remoteControlCardMetadata()?.emitted == true)
        } finally { fixture.close() }
    }

    @Test fun toolJsonOrAnExceptionDuringReplyCannotLoseTheKnownSendOrEnterTheToolLoopAgain() = runBlocking {
        for (failure in listOf(false, true)) {
            val fixture = Fixture()
            val model = fixture.model
            model.reply = {
                if (failure) error("private raw reply /data/model credential")
                "{\"tool\":\"press\",\"arguments\":{\"device_id\":\"d1\",\"operation_id\":\"a1\",\"device_revision\":\"r1\"}}"
            }
            try {
                assertTrue(fixture.controller.submit(fixture.operation(), "照明を消して", 7))
                fixture.idle()
                assertEquals(1, fixture.sent.size)
                assertEquals(3, model.calls.get())
                assertEquals(1, model.replyCalls.get())
                assertEquals(1, model.finishes.get())
                assertEquals(2, fixture.rows.size)
                assertEquals(1, fixture.updates.get())
                val assistant = fixture.rows.single { !it.isSendbyMe }
                assertEquals("照明に消灯の信号を送りました。", assistant.message)
                assertEquals(InlineRemoteControlPhase.COMPLETED, assistant.remoteControlCardMetadata()?.phase)
                assertEquals("送信処理済み（受信未確認）", assistant.remoteControlCardMetadata()?.status)
                assertTrue(assistant.remoteControlCardMetadata()?.emitted == true)
                listOf("tool", "arguments", "credential", "/data/model", "private").forEach { assertFalse(assistant.message.contains(it)) }
            } finally { fixture.close() }
        }
    }

    @Test fun newlyRegisteredDeviceUsesTheActualTransmitSourceInChat() = runBlocking {
        for (snapshot in listOf(InfraredTransmitSnapshot(), remoSnapshot)) {
            val fixture = Fixture()
            fixture.transmitSnapshot = snapshot
            fixture.devices = fixture.devices.map { device ->
                device.copy(name = "書斎の空気清浄機", category = "その他",
                    actions = device.actions.map { it.copy(name = "静音") })
            }
            try {
                val command = "書斎の空気清浄機の静音を押して"
                val route = fixture.policy.route(command, fixture.catalog(), nowMs = 1_000)
                assertTrue(route is RemoteControlConversationRoute.Operation)
                assertTrue(fixture.controller.submit(route, command, 7))
                fixture.idle()
                val assistant = fixture.rows.single { !it.isSendbyMe }
                val presentation = inlineRemoteControlCardPresentation(assistant, InlineRemoteControlState())
                assertEquals(1, fixture.sent.size)
                assertFalse(assistant.message.contains("未確認"))
                assertTrue(assistant.message.contains("静音"))
                assertTrue(presentation.sendDetails!!.contains("家電の受信と状態は未確認です。"))
                if (snapshot.source == InfraredTransmitSource.NATURE_REMO) {
                    assertEquals(INLINE_REMO_ACCEPTED_STATUS, presentation.metadata.status)
                    assertEquals(InlineRemoteControlRemoReceipt.ACCEPTED, presentation.metadata.remoReceipt)
                    assertTrue(assistant.message.startsWith("Nature Remoが"))
                    assertTrue(presentation.sendDetails.contains("HTTP応答"))
                } else {
                    assertEquals("送信処理済み", presentation.metadata.status)
                    assertNull(presentation.metadata.remoReceipt)
                    assertTrue(assistant.message.endsWith("信号を送りました。"))
                }
            } finally { fixture.close() }
        }
    }

    @Test fun verifiedTvVolumeAndChannelCommandsSendOneCorrectSignalWithoutAModel() = runBlocking {
        val tv = verifiedTv()
        val fixture = Fixture(permissions = RemoteChatPermissions(
            { id, _ -> if (id == tv.id) RemoteChatPermissionMode.DAILY else RemoteChatPermissionMode.OFF },
            { _, _ -> false },
        ))
        fixture.transmitSnapshot = remoSnapshot
        fixture.devices = listOf(tv)
        val operations = listOf(
            "テレビの音量を下げて" to SonyTvOperation.VOLUME_DOWN,
            "テレビの音量を上げて" to SonyTvOperation.VOLUME_UP,
            "テレビのチャンネルを下げて" to SonyTvOperation.CHANNEL_DOWN,
            "テレビのチャンネルを上げて" to SonyTvOperation.CHANNEL_UP,
        )
        try {
            for ((index, request) in operations.withIndex()) {
                val (command, operation) = request
                val catalog = fixture.catalog()
                assertTrue(command, fixture.policy.canRouteWithoutChatModel(command, catalog))
                val route = fixture.policy.route(command, catalog, nowMs = 1_000)
                assertTrue(command, fixture.controller.submit(route, command, 7))
                fixture.idle()

                assertEquals(command, index + 1, fixture.sent.size)
                assertEquals(command, sonyTvSignal(operation), fixture.sent.last())
                assertEquals(command, index + 1, fixture.rows.count { !it.isSendbyMe })
                val assistant = fixture.rows.last { !it.isSendbyMe }
                assertTrue(assistant.message, assistant.message.contains(operation.displayName))
                assertTrue(assistant.message, assistant.message.contains("送信要求を受け付けました"))
                val card = inlineRemoteControlCardPresentation(assistant, InlineRemoteControlState())
                assertEquals(command, InlineRemoteControlRemoReceipt.ACCEPTED, card.metadata.remoReceipt)
                assertTrue(card.sendDetails!!.contains("家電の受信と状態は未確認です。"))
            }
            assertEquals(0, fixture.factories.get())
            assertEquals(0, fixture.model.replyCalls.get())
        } finally { fixture.close() }
    }

    @Test fun directTvCommandsHonorConfirmationCancellationAndOffPermission() = runBlocking {
        val mode = AtomicReference(RemoteChatPermissionMode.CONFIRM)
        val fixture = Fixture(permissions = RemoteChatPermissions({ _, _ -> mode.get() }, { _, _ -> false }))
        fixture.transmitSnapshot = remoSnapshot
        fixture.devices = listOf(verifiedTv())
        val command = "テレビの音量を下げて"
        fun submit() {
            val route = fixture.policy.route(command, fixture.catalog(), nowMs = 1_000)
            assertTrue(fixture.controller.submit(route, command, 7))
        }
        suspend fun awaitConfirmation() = withTimeout(5_000) {
            while (fixture.controller.state.value.remoteConfirmation == null) delay(5)
            checkNotNull(fixture.controller.state.value.remoteConfirmation)
        }
        try {
            submit()
            val cancelled = awaitConfirmation()
            assertEquals(SonyTvOperation.VOLUME_DOWN.displayName, cancelled.operationLabel)
            assertTrue(fixture.sent.isEmpty())
            fixture.controller.cancel()
            fixture.idle()
            assertFalse(fixture.controller.confirmRemoteOperation(7, cancelled.id))
            assertTrue(fixture.sent.isEmpty())

            submit()
            val confirmed = awaitConfirmation()
            assertFalse(fixture.controller.confirmRemoteOperation(8, confirmed.id))
            assertTrue(fixture.controller.confirmRemoteOperation(7, confirmed.id))
            fixture.idle()
            assertEquals(listOf(sonyTvSignal(SonyTvOperation.VOLUME_DOWN)), fixture.sent)

            mode.set(RemoteChatPermissionMode.OFF)
            submit()
            fixture.idle()
            assertEquals(1, fixture.sent.size)
            assertTrue(fixture.rows.last().message.contains("チャット操作はオフ"))
            assertNull(fixture.rows.last().remoteControlCardMetadata()?.remoReceipt)
            assertEquals(0, fixture.factories.get())
        } finally { fixture.close() }
    }

    @Test fun recoveredLightingCommandUsesTheExistingSendGateAndPreservesTheOriginalUserRow() = runBlocking {
        val permission = AtomicReference(RemoteChatPermissionMode.DAILY)
        val fixture = Fixture(permissions = RemoteChatPermissions({ _, _ -> permission.get() }, { _, _ -> false }))
        val on = PanasonicLightingOperation.PREFERRED_ON
        val light = percentLight().let { it.copy(actions = it.actions + IrRemoteAction(
            on.name, on.label, panasonicLightingSignal(on, 1, 38),
            IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE,
        )) }
        fixture.devices = listOf(light)
        fixture.transmitSnapshot = remoSnapshot
        val raw = "照明を転倒して"
        try {
            fixture.sendText(raw)
            assertEquals(listOf(panasonicLightingSignal(on, 1, 38)), fixture.sent)
            assertEquals(raw, fixture.rows.first { it.isSendbyMe }.message)
            assertEquals(0, fixture.factories.get())
            permission.set(RemoteChatPermissionMode.OFF)
            fixture.sendText(raw)
            assertEquals(1, fixture.sent.size)
            permission.set(RemoteChatPermissionMode.DAILY)
            val old = fixture.policy.route(raw, fixture.catalog(), nowMs = 1000)
            fixture.devices = listOf(light.copy(name = "変更した照明"))
            assertTrue(fixture.controller.submit(old, raw, 7))
            fixture.idle()
            assertEquals(1, fixture.sent.size)
        } finally { fixture.close() }
    }

    @Test fun sonyTvOffRequestsRequireATvOnConfirmationAndSendOneVerifiedPowerToggle() = runBlocking {
        for (command in listOf("TVをオフにして", "テレビをオフにして", "テレビのスイッチを切って")) {
            val fixture = Fixture(permissions = RemoteChatPermissions({ _, _ -> RemoteChatPermissionMode.DAILY }, { _, _ -> false }))
            fixture.transmitSnapshot = remoSnapshot
            val tv = verifiedTv()
            val mislabeled = tv.actions.first().copy(name = "電源")
            val power = IrRemoteAction(
                "tv-power", "登録したボタン", sonyTvSignal(SonyTvOperation.POWER),
                playbackMode = IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.SONY_TV_COMPATIBLE,
            )
            fixture.devices = listOf(tv.copy(actions = listOf(mislabeled, power)))
            try {
                val catalog = fixture.catalog()
                assertTrue(command, fixture.policy.canRouteWithoutChatModel(command, catalog))
                val route = fixture.policy.route(command, catalog, nowMs = 1_000)
                assertTrue(command, fixture.controller.submit(route, command, 7))

                val pending = fixture.awaitRemoteConfirmation()
                assertEquals("電源切替", pending.operationLabel)
                assertTrue(pending.notice.orEmpty().contains("テレビがついている場合だけ"))
                assertEquals("電源を切り替える", pending.confirmLabel)
                assertTrue(fixture.sent.isEmpty())
                assertEquals(0, fixture.factories.get())
                assertTrue(fixture.controller.confirmRemoteOperation(7, pending.id))
                assertFalse(fixture.controller.confirmRemoteOperation(7, pending.id))
                fixture.idle()

                assertEquals(listOf(sonyTvSignal(SonyTvOperation.POWER)), fixture.sent)
                val assistant = fixture.rows.single { !it.isSendbyMe }
                val card = inlineRemoteControlCardPresentation(assistant, InlineRemoteControlState())
                assertTrue(assistant.message, assistant.message.contains("電源") && assistant.message.contains("切替"))
                assertTrue(assistant.message, assistant.message.contains("送信要求を受け付けました"))
                assertEquals(InlineRemoteControlRemoReceipt.ACCEPTED, card.metadata.remoReceipt)
                assertTrue(card.sendDetails.orEmpty().contains("状態は未確認"))
                assertEquals(0, fixture.factories.get())
                assertEquals(0, fixture.model.replyCalls.get())
            } finally { fixture.close() }
        }
    }

    @Test fun sonyTvOffCancellationAndOffPermissionNeverSendAPowerToggle() = runBlocking {
        val mode = AtomicReference(RemoteChatPermissionMode.DAILY)
        val fixture = Fixture(permissions = RemoteChatPermissions({ _, _ -> mode.get() }, { _, _ -> false }))
        fixture.transmitSnapshot = remoSnapshot
        val tv = verifiedTv()
        val power = IrRemoteAction(
            "tv-power", "電源", sonyTvSignal(SonyTvOperation.POWER),
            playbackMode = IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.SONY_TV_COMPATIBLE,
        )
        fixture.devices = listOf(tv.copy(actions = listOf(power)))
        val command = "テレビをオフにして"
        try {
            val route = fixture.policy.route(command, fixture.catalog(), nowMs = 1_000)
            assertTrue(fixture.controller.submit(route, command, 7))
            val pending = fixture.awaitRemoteConfirmation()
            fixture.controller.cancel()
            fixture.idle()
            assertFalse(fixture.controller.confirmRemoteOperation(7, pending.id))
            assertTrue(fixture.sent.isEmpty())
            assertNull(fixture.rows.last().remoteControlCardMetadata()?.remoReceipt)

            mode.set(RemoteChatPermissionMode.OFF)
            val blocked = fixture.policy.route(command, fixture.catalog(), nowMs = 1_000)
            assertTrue(fixture.controller.submit(blocked, command, 7))
            fixture.idle()
            assertNull(fixture.controller.state.value.remoteConfirmation)
            assertTrue(fixture.rows.last().message.contains("チャット操作はオフ"))
            assertNull(fixture.rows.last().remoteControlCardMetadata()?.remoReceipt)
            assertTrue(fixture.sent.isEmpty())
            assertEquals(0, fixture.factories.get())
        } finally { fixture.close() }
    }

    @Test fun sonyTvOffDoesNotUseAButtonOnlyNamedPower() = runBlocking {
        val fixture = Fixture(permissions = RemoteChatPermissions({ _, _ -> RemoteChatPermissionMode.DAILY }, { _, _ -> false }))
        fixture.transmitSnapshot = remoSnapshot
        val tv = verifiedTv()
        fixture.devices = listOf(tv.copy(actions = listOf(tv.actions.first().copy(name = "電源"))))
        val command = "テレビをオフにして"
        try {
            val catalog = fixture.catalog()
            assertTrue(fixture.policy.canRouteWithoutChatModel(command, catalog))
            val route = fixture.policy.route(command, catalog, nowMs = 1_000)
            assertTrue(fixture.controller.submit(route, command, 7))
            fixture.idle()
            assertEquals(0, fixture.factories.get())
            assertTrue(fixture.sent.isEmpty())
            assertNull(fixture.controller.state.value.remoteConfirmation)
            val assistant = fixture.rows.last()
            assertTrue(assistant.message, assistant.message.contains("送信は行っていません"))
            assertNull(assistant.remoteControlCardMetadata()?.remoReceipt)
        } finally { fixture.close() }
    }

    @Test fun directTvCommandsDoNotSendWithAmbiguousDevicesOrButtons() = runBlocking {
        val livingRoom = verifiedTv("living", "リビングテレビ")
        val volumeDown = livingRoom.actions.single { it.signal == sonyTvSignal(SonyTvOperation.VOLUME_DOWN) }
        val ambiguousCatalogs = listOf(
            listOf(livingRoom, verifiedTv("bedroom", "寝室テレビ")),
            listOf(livingRoom.copy(actions = livingRoom.actions + volumeDown.copy(id = "second-down"))),
        )
        for (devices in ambiguousCatalogs) {
            val fixture = Fixture(permissions = RemoteChatPermissions({ _, _ -> RemoteChatPermissionMode.DAILY }, { _, _ -> false }))
            fixture.transmitSnapshot = remoSnapshot
            fixture.devices = devices
            try {
                val command = "テレビの音量を下げて"
                val route = fixture.policy.route(command, fixture.catalog(), nowMs = 1_000)
                assertTrue(fixture.controller.submit(route, command, 7))
                fixture.idle()
                assertTrue(fixture.sent.isEmpty())
                val assistant = fixture.rows.single { !it.isSendbyMe }
                assertTrue(assistant.message, assistant.message.contains("送信は行っていません"))
                assertNull(assistant.remoteControlCardMetadata()?.remoReceipt)
                assertEquals(0, fixture.factories.get())
            } finally { fixture.close() }
        }
    }

    @Test fun verifiedLearnedTvButtonKeepsConfirmationAndRejectsChangesWhileWaiting() = runBlocking {
        val fixture = Fixture(permissions = RemoteChatPermissions({ _, _ -> RemoteChatPermissionMode.DAILY }, { _, _ -> false }))
        fixture.transmitSnapshot = remoSnapshot
        val tv = verifiedTv()
        val learned = tv.actions.first().copy(signalSource = IrSignalSource.LEARNED, playbackMode = IrPlaybackMode.ORIGINAL)
        fixture.devices = listOf(tv.copy(actions = listOf(learned)))
        val command = "テレビの音量を下げて"
        try {
            val route = fixture.policy.route(command, fixture.catalog(), nowMs = 1_000)
            assertTrue(fixture.controller.submit(route, command, 7))
            val pending = withTimeout(5_000) {
                while (fixture.controller.state.value.remoteConfirmation == null) delay(5)
                checkNotNull(fixture.controller.state.value.remoteConfirmation)
            }
            assertEquals(SonyTvOperation.VOLUME_DOWN.displayName, pending.operationLabel)
            assertEquals(0, fixture.factories.get())
            assertTrue(fixture.sent.isEmpty())

            fixture.devices = listOf(tv.copy(actions = listOf(learned.copy(name = "変更後の登録ボタン"))))
            assertTrue(fixture.controller.confirmRemoteOperation(7, pending.id))
            fixture.idle()
            assertTrue(fixture.sent.isEmpty())
            assertNull(fixture.rows.last().remoteControlCardMetadata()?.remoReceipt)
            assertEquals(0, fixture.factories.get())
        } finally { fixture.close() }
    }

    @Test fun typedAcSendKeepsReservationAndHistoryWarningsWithTheRemoReceipt() = runBlocking {
        val fixture = Fixture()
        fixture.transmitSnapshot = remoSnapshot
        fixture.devices = fixture.devices.map {
            it.copy(name = "エアコン", category = "エアコン", remoteModelId = RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
        }
        val plans = listOf(
            """{"tool":"list_devices","arguments":{}}""",
            """{"tool":"list_actions","arguments":{"device_id":"d1"}}""",
            """{"tool":"set_ac_state","arguments":{"device_id":"d1","operation_id":"set_ac_state","device_revision":"r1","state":{"power":true,"mode":"COOL","fan":"AUTO","temperature_c":26}}}""",
        ).iterator()
        fixture.model = Model { plans.next() }
        fixture.failAcHistory = true
        try {
            val command = "エアコンを冷房26℃、風量自動で運転して"
            val route = fixture.policy.route(command, fixture.catalog(), nowMs = 1_000)
            assertTrue(route is RemoteControlConversationRoute.Operation)
            assertTrue(fixture.controller.submit(route, command, 7))
            fixture.idle()
            val assistant = fixture.rows.single { !it.isSendbyMe }
            val presentation = inlineRemoteControlCardPresentation(assistant, InlineRemoteControlState())
            assertEquals(1, fixture.sent.size)
            assertEquals(0, fixture.model.replyCalls.get())
            assertEquals(INLINE_REMO_ACCEPTED_STATUS, presentation.metadata.status)
            assertTrue(assistant.message.startsWith("Nature Remoが"))
            assertTrue(assistant.message.contains("予約が保持されるか"))
            assertTrue(assistant.message.contains("送信履歴を保存できませんでした。"))
            assertFalse(assistant.message.contains("家電の反応"))
            assertTrue(presentation.sendDetails!!.contains("家電の受信と状態は未確認です。"))
        } finally { fixture.close() }
    }

    @Test fun explicitOffAndStopCommandsUseTheFixedAcSignalWithoutCreatingAPlanner() = runBlocking {
        for (command in listOf("エアコンオフにして", "エアコン停止にして", "そろそろエアコンを止めて")) {
            val fixture = Fixture()
            fixture.transmitSnapshot = remoSnapshot
            fixture.devices = fixture.devices.map {
                it.copy(name = "エアコン", category = "エアコン", remoteModelId = RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
            }
            val running = ToshibaAcState(power = true, mode = ToshibaAcMode.HEAT, temperatureC = 27.0)
            fixture.acState = ToshibaAcSavedState(running, running)
            try {
                val route = fixture.policy.route(command, fixture.catalog(), nowMs = 1_000)
                assertTrue(fixture.controller.submit(route, command, 7))
                fixture.idle()
                val stopped = running.copy(power = false)
                assertEquals(listOf(toshibaAcSignal(stopped)), fixture.sent)
                assertEquals(ToshibaAcSavedState(stopped, stopped), fixture.acState)
                assertEquals(0, fixture.factories.get())
                val assistant = fixture.rows.single { !it.isSendbyMe }
                assertEquals(INLINE_REMO_ACCEPTED_STATUS, assistant.remoteControlCardMetadata()?.status)
                assertTrue(assistant.message.contains("停止の送信要求"))
            } finally { fixture.close() }
        }
    }

    @Test fun localAcHalfDegreeChatChangesKeepTheFractionWithoutAPlanner() = runBlocking {
        val fixture = Fixture()
        fixture.configureAc(linked = false)
        val initial = ToshibaAcState(true, ToshibaAcMode.HEAT, 27.0, ToshibaAcFan.QUIET)
        fixture.acState = ToshibaAcSavedState(initial, initial)
        try {
            for ((text, temperature) in listOf("エアコンを27.5℃にして" to 27.5,
                "エアコンの温度を半度下げて" to 27.0, "エアコンの温度を1段上げて" to 27.5)) {
                fixture.sendText(text)
                assertEquals(toshibaAcSignal(initial.copy(temperatureC = temperature)), fixture.sent.last())
                assertEquals(temperature, fixture.acState.desired.temperatureC, 0.0)
            }
            assertEquals(3, fixture.sent.size); assertTrue(fixture.cloudStates.isEmpty())
            assertEquals(0, fixture.factories.get())
        } finally { fixture.close() }
    }

    @Test fun combinedAcRequestsUseOneExactSendInChatAndLiveRoutes() = runBlocking {
        val fixture = Fixture()
        fixture.configureAc(compatibleIr = true)
        val stopped = ToshibaAcState(false, ToshibaAcMode.COOL, 26.0, ToshibaAcFan.MEDIUM)
        fixture.acState = ToshibaAcSavedState(stopped, stopped)
        try {
            val text = "エアコン暖房27°cにして。"
            val chat = fixture.policy.route(text, fixture.catalog(), nowMs = 1_000)
            assertTrue(fixture.controller.submit(chat, text, 7))
            fixture.idle()
            val heated = stopped.copy(power = true, mode = ToshibaAcMode.HEAT, temperatureC = 27.0)
            assertEquals(listOf(heated), fixture.cloudStates)

            val followUp = "エアコンの温度を28度にして、それから風量を微風にして。"
            val live = fixture.policy.routeLiveRemoteControl(followUp, fixture.catalog(), nowMs = 2_000)
            assertTrue(fixture.controller.submit(live, followUp, 7))
            fixture.idle()
            val adjusted = heated.copy(temperatureC = 28.0, fan = ToshibaAcFan.LOW)
            assertEquals(listOf(heated, adjusted), fixture.cloudStates)
            assertEquals(ToshibaAcSavedState(adjusted, adjusted), fixture.acState)
            assertTrue(fixture.sent.isEmpty())
            assertEquals(0, fixture.factories.get())
            val replies = fixture.rows.filterNot { it.isSendbyMe }
            assertEquals(listOf(InlineRemoteControlRemoReceipt.CLOUD_ACCEPTED, InlineRemoteControlRemoReceipt.CLOUD_ACCEPTED),
                replies.map { it.remoteControlCardMetadata()?.remoReceipt })
            assertTrue(replies.first().message.contains("暖房・27.0℃・風量3段階目"))
            assertTrue(replies.last().message.contains("暖房・28.0℃・風量2段階目"))
        } finally { fixture.close() }
    }

    @Test fun liveFanAliasesAndRelativeChangesSendOneStateAndKeepModeAndTemperature() = runBlocking {
        for (linked in listOf(false, true)) {
            val fixture = Fixture()
            fixture.configureAc(linked)
            val running = ToshibaAcState(true, ToshibaAcMode.HEAT, 28.0, ToshibaAcFan.QUIET)
            fixture.acState = ToshibaAcSavedState(running, running)
            try {
                val cases = listOf("エアコン風量台にして。" to ToshibaAcFan.HIGH,
                    "エアコン風量小にして" to ToshibaAcFan.LOW, "エアコン風量中にして" to ToshibaAcFan.MEDIUM,
                    "エアコンの風量を大きくして" to ToshibaAcFan.HIGH,
                    "エアコンの風量を2段下げて" to ToshibaAcFan.LOW,
                    "エアコンの風量を5にして" to ToshibaAcFan.POWERFUL,
                    "エアコンの風量を自動にして" to ToshibaAcFan.AUTO)
                for ((index, entry) in cases.withIndex()) {
                    val (text, fan) = entry
                    val route = fixture.policy.routeLiveRemoteControl(text, fixture.catalog(), 1_000)
                    assertNotNull((route as? RemoteControlConversationRoute.Operation)?.directAcMode)
                    assertTrue(fixture.controller.submit(route, text, 7))
                    fixture.idle()
                    val expected = running.copy(fan = fan)
                    assertEquals(ToshibaAcSavedState(expected, expected), fixture.acState)
                    assertEquals(index + 1, fixture.sent.size + fixture.cloudStates.size)
                    assertEquals(expected, if (linked) fixture.cloudStates.last() else identifyToshibaAcState(fixture.sent.last()))
                    assertTrue(fixture.rows.last().message.contains("送信要求を受け付けました"))
                    assertFalse(fixture.rows.last().message.contains("風量「台」"))
                }
                assertEquals(0, fixture.factories.get())
            } finally { fixture.close() }
        }
    }

    @Test fun unsupportedFanRequestsReturnPersistedNoSendRepliesWithoutAnImageOrPlannerFallback() = runBlocking {
        val fixture = Fixture()
        fixture.configureAc(linked = false)
        val running = ToshibaAcState(true, ToshibaAcMode.HEAT, 28.0, ToshibaAcFan.QUIET)
        fixture.acState = ToshibaAcSavedState(running, running)
        try {
            for (text in listOf("エアコン風量を不明にして", "エアコン風量を調整して", "エアコンの風量を変えて")) {
                val route = fixture.policy.routeLiveRemoteControl(text, fixture.catalog(), 1_000)
                assertTrue(fixture.controller.submit(route, text, 7))
                fixture.idle()
                assertTrue(fixture.rows.last().message.contains("送信は行っていません"))
            }
            assertEquals(ToshibaAcSavedState(running, running), fixture.acState)
            assertTrue(fixture.sent.isEmpty())
            assertTrue(fixture.cloudStates.isEmpty())
            assertEquals(0, fixture.factories.get())
        } finally { fixture.close() }
    }

    @Test fun trailingSpeechCannotBecomeAModelGeneratedAcReceiptWithoutSending() = runBlocking {
        val fixture = Fixture()
        fixture.configureAc(linked = false)
        val state = ToshibaAcState(false, ToshibaAcMode.HEAT, 27.0, ToshibaAcFan.HIGH)
        fixture.acState = ToshibaAcSavedState(state, state)
        try {
            for (text in listOf("エアコン暖房27度にしてこれ。", "エアコン風量静かにして。別の音声が混ざっていますか？")) {
                val route = fixture.policy.routeLiveRemoteControl(text, fixture.catalog(), 1_000)
                assertTrue(fixture.controller.submit(route, text, 7))
                fixture.idle()
                assertTrue(fixture.rows.last().message.contains("送信は行っていません"))
                assertFalse(fixture.rows.last().message.contains("受け付けました"))
            }
            assertEquals(ToshibaAcSavedState(state, state), fixture.acState)
            assertEquals(0, fixture.factories.get())
            assertTrue(fixture.sent.isEmpty())
            assertTrue(fixture.cloudStates.isEmpty())
        } finally { fixture.close() }
    }

    @Test fun naturalAcRequestsSendOneCombinedStateAndReportTheReceiptWithoutAPlanner() = runBlocking {
        val fixture = Fixture()
        fixture.configureAc()
        val running = ToshibaAcState(power = true, mode = ToshibaAcMode.HEAT, temperatureC = 27.0, fan = ToshibaAcFan.MEDIUM)
        fixture.acState = ToshibaAcSavedState(running, running)
        val expectedSends = listOf(
            Triple("エアコン微風にして", running.copy(fan = ToshibaAcFan.LOW), "風量2段階目"),
            Triple("エアコン風量を最強にして", running.copy(fan = ToshibaAcFan.POWERFUL), "風量5段階目"),
            Triple("エアコンの風を2段弱くして", running, "風量3段階目"),
            Triple("エアコンの温度を2度下げて", running.copy(temperatureC = 25.0), "25.0℃"),
            Triple("エアコンを暖房二十七度、風量は最弱でお願いします", running.copy(fan = ToshibaAcFan.QUIET), "風量1段階目"),
            Triple("エアコンの風量を自動にして", running.copy(fan = ToshibaAcFan.AUTO), "暖房"),
            Triple("エアコン自動にして", running.copy(mode = ToshibaAcMode.AUTO, fan = ToshibaAcFan.AUTO), "自動"),
        )
        try {
            for ((index, command) in expectedSends.withIndex()) {
                val (utterance, expected, receiptLabel) = command
                val route = fixture.policy.route(utterance, fixture.catalog(), nowMs = 1_000)
                assertTrue(utterance, fixture.controller.submit(route, utterance, 7))
                fixture.idle()

                assertEquals(utterance, index + 1, fixture.cloudStates.size)
                assertEquals(utterance, expected, fixture.cloudStates.last())
                assertEquals(utterance, ToshibaAcSavedState(expected, expected), fixture.acState)
                assertEquals(utterance, index + 1, fixture.rows.count { !it.isSendbyMe })
                val assistant = fixture.rows.last { !it.isSendbyMe }
                val presentation = inlineRemoteControlCardPresentation(assistant, InlineRemoteControlState())
                assertEquals(utterance, InlineRemoteControlRemoReceipt.CLOUD_ACCEPTED, presentation.metadata.remoReceipt)
                assertTrue(assistant.message, assistant.message.contains(receiptLabel))
                assertTrue(assistant.message, assistant.message.contains("送信要求を受け付けました"))
                assertTrue(presentation.sendDetails!!.contains(receiptLabel))
            }
            assertTrue(fixture.sent.isEmpty())
            assertEquals(0, fixture.factories.get())
        } finally { fixture.close() }
    }

    @Test fun unsafeOrAmbiguousAcRequestsAndARequestedRelativeChangeFromAutomaticFanDoNotSend() = runBlocking {
        val fixture = Fixture()
        fixture.configureAc()
        val running = ToshibaAcState(power = true, mode = ToshibaAcMode.HEAT, temperatureC = 27.0, fan = ToshibaAcFan.AUTO)
        fixture.acState = ToshibaAcSavedState(running, running)
        try {
            val nonCommands = listOf(
                "「エアコン風量を最強にして」を翻訳して",
                "エアコン風量を最強にしないで",
                "エアコン微風にして、それから消して",
            )
            for (utterance in nonCommands) {
                val route = fixture.policy.route(utterance, fixture.catalog(), nowMs = 1_000)
                assertFalse(utterance, route is RemoteControlConversationRoute.Operation)
            }

            for (utterance in listOf("エアコン弱めて", "エアコンの風を2段弱くして")) {
                val route = fixture.policy.route(utterance, fixture.catalog(), nowMs = 1_000)
                assertTrue(utterance, fixture.controller.submit(route, utterance, 7))
                fixture.idle()

                val assistant = fixture.rows.last { !it.isSendbyMe }
                assertNull(assistant.remoteControlCardMetadata()?.remoReceipt)
                assertTrue(assistant.message, assistant.message.contains("送信は行っていません"))
            }
            assertEquals(ToshibaAcSavedState(running, running), fixture.acState)
            assertTrue(fixture.cloudStates.isEmpty())
            assertTrue(fixture.sent.isEmpty())
            assertEquals(0, fixture.factories.get())
        } finally { fixture.close() }
    }

    @Test fun naturalWindCommandsPressOnlyTheirFixedButtonsWithoutChangingTheDesiredAcState() = runBlocking {
        val fixture = Fixture()
        fixture.configureAc()
        val running = ToshibaAcState(power = true, mode = ToshibaAcMode.HEAT, temperatureC = 27.0, fan = ToshibaAcFan.MEDIUM)
        fixture.acState = ToshibaAcSavedState(running, running)
        try {
            val commands = listOf("エアコン、スイングを切り替えてください", "エアコンの風向きを一段動かして")
            for (utterance in commands) {
                val route = fixture.policy.route(utterance, fixture.catalog(), nowMs = 1_000)
                assertTrue(utterance, fixture.controller.submit(route, utterance, 7))
                fixture.idle()

                val assistant = fixture.rows.last { !it.isSendbyMe }
                assertEquals(utterance, InlineRemoteControlRemoReceipt.CLOUD_ACCEPTED, assistant.remoteControlCardMetadata()?.remoReceipt)
            }
            assertEquals(listOf(NatureCloudAcFixedButton.SWING, NatureCloudAcFixedButton.TILT), fixture.cloudButtons)
            assertEquals(ToshibaAcSavedState(running, running), fixture.acState)
            assertTrue(fixture.cloudStates.isEmpty())
            assertTrue(fixture.sent.isEmpty())
            assertEquals(0, fixture.factories.get())
        } finally { fixture.close() }
    }

    @Test fun aStoppedCompatibleAcSavesItsNextFanSettingWithoutACloudLinkOrEmission() = runBlocking {
        val fixture = Fixture()
        fixture.configureAc(linked = false)
        val utterance = "エアコン風量を最強にして"
        try {
            val route = fixture.policy.route(utterance, fixture.catalog(), nowMs = 1_000)
            assertTrue(route is RemoteControlConversationRoute.Operation)
            assertTrue(fixture.controller.submit(route, utterance, 7))
            fixture.idle()

            val assistant = fixture.rows.single { !it.isSendbyMe }
            assertNull(assistant.remoteControlCardMetadata()?.remoReceipt)
            assertTrue(assistant.message, assistant.message.contains("設定を保存しました"))
            assertEquals(ToshibaAcFan.POWERFUL, fixture.acState.desired.fan)
            assertFalse(fixture.acState.desired.power)
            assertTrue(fixture.cloudStates.isEmpty())
            assertTrue(fixture.sent.isEmpty())
            assertEquals(0, fixture.factories.get())
        } finally { fixture.close() }
    }

    @Test fun cancellingOrLeavingDuringReplyKeepsTheCompletedSendAndDrainsLateOutputAndCleanupWithoutMoreIr() = runBlocking {
        for (mode in 0..2) {
            val fixture = Fixture()
            val started = CompletableDeferred<Unit>()
            val releaseReply = CompletableDeferred<Unit>()
            val cleanupStarted = CompletableDeferred<Unit>()
            val releaseCleanup = CompletableDeferred<Unit>()
            val model = fixture.model
            model.reply = {
                started.complete(Unit)
                withContext(NonCancellable) { releaseReply.await() }
                "{\"reply_index\":2}"
            }
            model.finish = { cleanupStarted.complete(Unit); releaseCleanup.await() }
            try {
                assertTrue(fixture.controller.submit(fixture.operation(), "照明を消して", 7))
                withTimeout(5_000) { started.await() }
                assertEquals(1, fixture.sent.size)
                when (mode) {
                    0 -> fixture.controller.cancel()
                    1 -> fixture.controller.onBackground()
                    else -> fixture.controller.onChatChanged(8)
                }
                assertTrue(fixture.controller.state.value.busy)
                assertFalse(fixture.controller.state.value.active)
                assertEquals("送信処理済み（受信未確認）", fixture.controller.state.value.card?.status)
                assertEquals(InlineRemoteControlPhase.COMPLETED, fixture.controller.state.value.card?.phase)
                assertFalse(fixture.controller.submit(fixture.operation(), "照明を消して", 7))
                releaseReply.complete(Unit)
                withTimeout(5_000) { cleanupStarted.await() }
                assertTrue("Native cleanup must keep the controller occupied", fixture.controller.state.value.busy)
                assertEquals(1, fixture.sent.size)
                assertEquals(1, model.replyCalls.get())
                releaseCleanup.complete(Unit)
                fixture.idle()
                assertEquals(1, fixture.sent.size)
                assertEquals(3, model.calls.get())
                assertEquals(1, model.finishes.get())
                assertEquals(2, fixture.rows.size)
                assertEquals(1, fixture.updates.get())
                val assistant = fixture.rows.single { !it.isSendbyMe }
                assertEquals("照明に消灯の信号を送りました。", assistant.message) // Late index 2 is discarded.
                assertEquals("送信処理済み（受信未確認）", assistant.remoteControlCardMetadata()?.status)
                assertEquals(InlineRemoteControlPhase.COMPLETED, assistant.remoteControlCardMetadata()?.phase)
                assertTrue(assistant.remoteControlCardMetadata()?.emitted == true)
                assertFalse(fixture.controller.state.value.busy)
                assertTrue(fixture.policy.route("はい", fixture.catalog(), nowMs = 1_000) is RemoteControlConversationRoute.Chat)
            } finally { releaseReply.complete(Unit); releaseCleanup.complete(Unit); fixture.close() }
        }
    }

    @Test fun explicitOperationOwnsOneAssistantRowAndCapturesTheTappedModelWhileOrdinaryChatIsUntouched() = runBlocking {
        val fixture = Fixture()
        try {
            assertFalse(fixture.controller.submit(RemoteControlConversationRoute.Chat, "こんにちは", 7))
            assertTrue(fixture.rows.isEmpty())
            assertEquals(0, fixture.factories.get())
            val captured = fixture.model
            assertTrue(fixture.controller.submit(fixture.operation(), "照明を消して", 7))
            assertEquals(1, fixture.factories.get()) // Capture happens synchronously at the tap.
            fixture.model = Model { error("A later setting must not replace this tap's model") }
            fixture.idle()
            assertEquals(1, fixture.sent.size)
            assertEquals(2, fixture.rows.size)
            assertEquals(1, fixture.rows.count { !it.isSendbyMe })
            val assistant = fixture.rows.single { !it.isSendbyMe }
            assertEquals("送信処理済み（受信未確認）", assistant.remoteControlCardMetadata()?.status)
            assertTrue(assistant.remoteControlCardMetadata()?.writeAttempted == true)
            assertEquals(1, fixture.updates.get())
            assertEquals(1, captured.finishes.get())
            assertFalse(fixture.controller.state.value.busy)
        } finally { fixture.close() }
    }

    @Test fun cancellationBackgroundAndChatSwitchDiscardLatePlansAndKeepBusyUntilModelCleanup() = runBlocking {
        for (mode in 0..2) {
            val fixture = Fixture()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val blocked = Model {
                started.complete(Unit)
                withContext(NonCancellable) { release.await() }
                "{\"question\":\"どちらの照明ですか？\"}"
            }
            fixture.model = blocked
            try {
                assertTrue(fixture.controller.submit(fixture.operation(), "照明を消して", 7))
                withTimeout(5_000) { started.await() }
                when (mode) {
                    0 -> fixture.controller.cancel()
                    1 -> fixture.controller.onBackground()
                    else -> fixture.controller.onChatChanged(8)
                }
                assertTrue(fixture.controller.state.value.busy)
                assertFalse(fixture.controller.state.value.active)
                assertFalse(fixture.controller.submit(fixture.operation(), "照明を消して", 7))
                release.complete(Unit)
                fixture.idle()
                assertTrue(fixture.sent.isEmpty())
                assertEquals(1, blocked.finishes.get())
                val assistant = fixture.rows.single { !it.isSendbyMe }
                assertEquals(InlineRemoteControlPhase.CANCELLED, assistant.remoteControlCardMetadata()?.phase)
                assertFalse(assistant.message.contains("どちらの照明"))
                assertTrue(fixture.policy.route("寝室", fixture.catalog(), nowMs = 1_000) is RemoteControlConversationRoute.Chat)
            } finally { release.complete(Unit); fixture.close() }
        }
    }

    @Test fun cancellingAfterTransmitStartsShowsUnknownAndPreventsAnotherRequestUntilTheCallDrains() = runBlocking {
        val fixture = Fixture()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        fixture.onTransmit = {
            started.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        try {
            assertTrue(fixture.controller.submit(fixture.operation(), "照明を消して", 7))
            assertTrue(withContext(Dispatchers.IO) { started.await(5, TimeUnit.SECONDS) })
            fixture.controller.cancel()
            assertTrue(fixture.controller.state.value.busy)
            assertEquals("送信結果未確認", fixture.controller.state.value.card?.status)
            assertFalse(fixture.controller.submit(fixture.operation(), "照明を消して", 7))
            release.countDown()
            fixture.idle()
            assertEquals(1, fixture.sent.size)
            val assistant = fixture.rows.single { !it.isSendbyMe }
            assertEquals(InlineRemoteControlPhase.UNKNOWN, assistant.remoteControlCardMetadata()?.phase)
            assertTrue(assistant.message.contains("自動では再送しません"))
        } finally { release.countDown(); fixture.close() }
    }

    @Test fun typedQuestionCanContinueButAChangedExpectedRevisionStopsBeforeInference() = runBlocking {
        val fixture = Fixture(twoLights = true)
        fixture.model = Model { "{\"question\":\"どちらの照明ですか？\"}" }
        try {
            fixture.controller.submit(fixture.operation(), "照明を消して", 7)
            fixture.idle()
            assertEquals(InlineRemoteControlPhase.QUESTION, fixture.rows.last().remoteControlCardMetadata()?.phase)
            val reply = fixture.policy.route("寝室", fixture.catalog(), nowMs = 1_000)
            assertTrue(reply is RemoteControlConversationRoute.Operation)
            reply as RemoteControlConversationRoute.Operation
            assertTrue(reply.command.contains("寝室照明"))
            assertNotNull(reply.expectedCatalog)
            fixture.devices = fixture.devices.mapIndexed { index, device ->
                if (index == 1) device.copy(name = "寝室の新しい照明") else device
            }
            val model = Model { error("Stale continuation must not start inference") }
            fixture.model = model
            fixture.controller.submit(reply, "寝室", 7)
            fixture.idle()
            assertEquals(0, model.calls.get())
            assertTrue(fixture.sent.isEmpty())
            assertTrue(fixture.rows.last().message.contains("登録内容が変わった"))
            assertTrue(fixture.policy.route("はい", fixture.catalog(), nowMs = 1_000) is RemoteControlConversationRoute.Chat)
        } finally { fixture.close() }
    }

    @Test fun candidateNamesInTheModelsQuestionNeverBecomeUserSelectionsForTheContinuation() = runBlocking {
        val fixture = Fixture(twoLights = true)
        fixture.model = Model { "{\"question\":\"居間照明と寝室照明のどちらを消しますか？\"}" }
        try {
            fixture.controller.submit(fixture.operation(), "照明を消して", 7)
            fixture.idle()
            val reply = fixture.policy.route("寝室", fixture.catalog(), nowMs = 1_000)
                as RemoteControlConversationRoute.Operation
            assertTrue(reply.command.contains("居間照明と寝室照明")) // Planning context keeps the exact question.
            val script = listOf("{\"tool\":\"list_devices\",\"arguments\":{}}",
                "{\"tool\":\"list_actions\",\"arguments\":{\"device_id\":\"d2\"}}",
                "{\"tool\":\"press\",\"arguments\":{\"device_id\":\"d2\",\"operation_id\":\"a2\",\"device_revision\":\"r2\"}}")
            val index = AtomicInteger()
            fixture.model = Model { script[index.getAndIncrement()] }
            fixture.controller.submit(reply, "寝室", 7)
            fixture.idle()
            assertEquals(1, fixture.sent.size)
            assertEquals(fixture.devices.single { it.id == "bedroom" }.actions.single().signal, fixture.sent.single())
            assertEquals("送信処理済み（受信未確認）", fixture.rows.last().remoteControlCardMetadata()?.status)
            assertEquals(4, fixture.rows.size) // One question row, then one answer/result row.
        } finally { fixture.close() }
    }

    @Test fun aCatalogChangeDuringTheQuestionDoesNotCreatePendingAuthority() = runBlocking {
        val fixture = Fixture(twoLights = true)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fixture.model = Model {
            started.complete(Unit); release.await()
            "{\"question\":\"どちらの照明ですか？\"}"
        }
        try {
            fixture.controller.submit(fixture.operation(), "照明を消して", 7)
            withTimeout(5_000) { started.await() }
            fixture.devices = fixture.devices.dropLast(1)
            release.complete(Unit)
            fixture.idle()
            assertTrue(fixture.sent.isEmpty())
            assertTrue(fixture.rows.last().message.contains("登録内容が変わりました"))
            assertTrue(fixture.policy.route("寝室", fixture.catalog(), nowMs = 1_000) is RemoteControlConversationRoute.Chat)
        } finally { release.complete(Unit); fixture.close() }
    }

    @Test fun anUnpersistedAssistantNeverExecutesAndAReplyDoesNotCreateAModel() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.controller.submit(RemoteControlConversationRoute.Reply("確認を取り消しました。送信は行っていません。"), "やめて", 7)
            fixture.idle()
            assertEquals(0, fixture.factories.get())
            assertEquals(2, fixture.rows.size)
            fixture.failAssistantInsert = true
            val prepared = fixture.model
            fixture.controller.submit(fixture.operation(), "照明を消して", 7)
            fixture.idle()
            assertEquals(0, prepared.calls.get())
            assertTrue(fixture.sent.isEmpty())
        } finally { fixture.close() }
    }

    private class Model(private val generate: suspend (String) -> String) : RemoteControlChatModel {
        val calls = AtomicInteger()
        val finishes = AtomicInteger()
        val replyCalls = AtomicInteger()
        @Volatile var reply: suspend (String) -> String? = { null }
        @Volatile var finish: suspend () -> Unit = {}
        override suspend fun generate(prompt: String): String { calls.incrementAndGet(); return generate.invoke(prompt) }
        override suspend fun generateReply(prompt: String): String? { replyCalls.incrementAndGet(); return reply.invoke(prompt) }
        override suspend fun finishSession() { finishes.incrementAndGet(); finish.invoke() }
    }

    @Test fun sharedPermissionRequiresConfirmationAndDailyGrantAllowsOtherAcSettings() = runBlocking {
        val mode = AtomicReference<RemoteChatPermissionMode?>(null)
        val fixture = Fixture(permissions = RemoteChatPermissions({ _, _ -> mode.get() }, { _, _ -> false }))
        fixture.configureAc()
        val command = "エアコンを暖房27度にして"
        suspend fun submit(text: String) {
            val route = fixture.policy.route(text, fixture.catalog(), nowMs = 1_000)
            assertTrue(fixture.controller.submit(route, text, 7))
        }
        try {
            submit(command)
            val pending = withTimeout(5_000) {
                while (fixture.controller.state.value.remoteConfirmation == null) delay(5)
                checkNotNull(fixture.controller.state.value.remoteConfirmation)
            }
            assertTrue(fixture.cloudStates.isEmpty())
            assertFalse(fixture.controller.confirmRemoteOperation(8, pending.id))
            assertTrue(fixture.controller.confirmRemoteOperation(7, pending.id))
            fixture.idle()
            assertEquals(1, fixture.cloudStates.size)

            mode.set(RemoteChatPermissionMode.DAILY)
            submit("エアコンの風量を最強にして")
            fixture.idle()
            assertEquals(ToshibaAcFan.POWERFUL, fixture.cloudStates.last().fan)
            assertEquals(2, fixture.cloudStates.size)
            mode.set(RemoteChatPermissionMode.OFF)
            submit(command)
            fixture.idle()
            assertEquals(2, fixture.cloudStates.size)
            assertTrue(fixture.rows.last().message.contains("チャット操作はオフ"))
            assertNull(fixture.rows.last().remoteControlCardMetadata()?.remoReceipt)
            assertEquals(0, fixture.factories.get())
        } finally { fixture.close() }
    }

    @Test fun groupedDailyApprovalCannotBypassConfirmationOfAnUnknownRegisteredSignal() = runBlocking {
        val fixture = Fixture(permissions = RemoteChatPermissions({ _, _ -> RemoteChatPermissionMode.DAILY }, { _, _ -> false }))
        try {
            assertTrue(fixture.controller.submit(fixture.operation(), "照明を消して", 7))
            withTimeout(5_000) { while (fixture.controller.state.value.remoteConfirmation == null) delay(5) }
            assertTrue(fixture.sent.isEmpty())
            fixture.controller.cancel()
            fixture.idle()
            assertTrue(fixture.sent.isEmpty())
        } finally { fixture.close() }
    }

    @Test fun localIntentReviewOnlyAsksForAnExplicitNewCommandAndNeverSends() = runBlocking {
        val fixture = Fixture()
        fixture.devices = listOf(reviewLight())
        val model = Model { prompt ->
            assertTrue(prompt.contains("照明を起動状態にして"))
            assertTrue(prompt.contains("C1: 照明を点灯して"))
            "C1"
        }
        fixture.intentReviewModel = model
        try {
            fixture.sendText("照明を起動状態にして")
            assertTrue(fixture.rows.last().message, fixture.rows.last().message.contains("「照明を点灯して」という意味"))
            assertEquals(InlineRemoteControlPhase.QUESTION, fixture.rows.last().remoteControlCardMetadata()?.phase)
            assertTrue(fixture.sent.isEmpty())
            assertEquals(1, model.calls.get())
            assertEquals(1, model.finishes.get())
            assertEquals(0, fixture.factories.get())
            assertFalse(fixture.policy.route("はい", fixture.catalog(), nowMs = 1001) is RemoteControlConversationRoute.Operation)
            fixture.sendText("照明を消灯して")
            assertEquals(1, fixture.sent.size)
            assertEquals(1, model.calls.get())
        } finally { fixture.close() }
    }

    @Test fun localIntentReviewRejectsInventedOutputUnavailableModelAndChangedCatalog() = runBlocking {
        for (mode in listOf("disabled", "invalid", "failure", "changed", "cancel")) {
            val fixture = Fixture()
            fixture.devices = listOf(reviewLight())
            val model = Model {
                when (mode) {
                    "invalid" -> "{\"tool\":\"press\"}"
                    "failure" -> error("local inference failed")
                    "changed" -> { fixture.devices = listOf(reviewLight().copy(name = "別の照明")); "C1" }
                    "cancel" -> { fixture.controller.cancel(); "C1" }
                    else -> "C1"
                }
            }
            if (mode != "disabled") fixture.intentReviewModel = model
            try {
                fixture.sendText("照明を起動状態にして")
                assertFalse(mode, fixture.rows.last().message.contains("という意味でしたか"))
                assertTrue(mode, fixture.sent.isEmpty())
                assertEquals(0, fixture.factories.get())
                assertEquals(if (mode == "disabled") 0 else 1, model.calls.get())
                assertEquals(model.calls.get(), model.finishes.get())
            } finally { fixture.close() }
        }
    }

    private fun reviewLight() = percentLight().let { light ->
        light.copy(actions = light.actions + IrRemoteAction("preferred", "点灯",
            panasonicLightingSignal(PanasonicLightingOperation.PREFERRED_ON, 1, 38),
            IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE))
    }

    private class Fixture(twoLights: Boolean = false, permissions: RemoteChatPermissions? = null) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val policy = RemoteControlConversationPolicy()
        val rows = CopyOnWriteArrayList<Message>()
        val sent = CopyOnWriteArrayList<RemoSignal>()
        val cloudStates = CopyOnWriteArrayList<ToshibaAcState>()
        val cloudButtons = CopyOnWriteArrayList<NatureCloudAcFixedButton>()
        val factories = AtomicInteger()
        val updates = AtomicInteger()
        private val ids = AtomicInteger()
        @Volatile var failAssistantInsert = false
        @Volatile var onTransmit: (RemoSignal) -> Unit = {}
        @Volatile var transmitSnapshot = InfraredTransmitSnapshot()
        @Volatile var failAcHistory = false
        @Volatile var cloudAcDeviceId: String? = null
        @Volatile var compatibleAcIr = false
        var acState = ToshibaAcSavedState(ToshibaAcState())
        @Volatile var devices = if (twoLights) listOf(light("living", "居間照明"), light("bedroom", "寝室照明")) else listOf(light("light", "照明"))
        private val responses = listOf("{\"tool\":\"list_devices\",\"arguments\":{}}",
            "{\"tool\":\"list_actions\",\"arguments\":{\"device_id\":\"d1\"}}",
            "{\"tool\":\"press\",\"arguments\":{\"device_id\":\"d1\",\"operation_id\":\"a1\",\"device_revision\":\"r1\"}}")
        private val modelIndex = AtomicInteger()
        @Volatile var model = Model { responses[(modelIndex.getAndIncrement()).coerceAtMost(responses.lastIndex)] }
        private val coordinator = RemoteControlCoordinator()
        val percentStore = MemoryLightingPercentStore()
        @Volatile var luxMeterFactory: (() -> LightingLuxMeter)? = null
        @Volatile var intentReviewModel: RemoteControlChatModel? = null
        val controller = InlineRemoteControlConversation(scope, ::api, { factories.incrementAndGet(); model },
            InlineRemoteControlMessagePorts(
                insertUser = { chatId, text -> rows += Message(messageID = ids.incrementAndGet(), chatId = chatId, message = text, isSendbyMe = true) },
                insertAssistant = { chatId, text, source ->
                    check(!failAssistantInsert)
                    ids.incrementAndGet().also { rows += Message(messageID = it, chatId = chatId, message = text, isSendbyMe = false, localSourceSummary = source) }
                },
                updateAssistant = { id, text, source ->
                    updates.incrementAndGet()
                    val index = rows.indexOfFirst { it.messageID == id }
                    check(index >= 0)
                    rows[index] = rows[index].copy(message = text, localSourceSummary = source)
                }), policy = policy, clock = { 1_000 }, permissions = permissions, lightingPercentStore = percentStore,
            lightingLuxMeterFactory = { luxMeterFactory?.invoke() ?: throw LightingAutoCalibrationException("照度センサーを利用できません。") },
            newIntentReviewModel = { intentReviewModel })

        fun catalog() = api { true }.catalog().devices
        fun operation() = policy.route("照明を消して", catalog(), nowMs = 1_000) as RemoteControlConversationRoute.Operation
        suspend fun awaitRemoteConfirmation() = withTimeout(5_000) {
            while (controller.state.value.remoteConfirmation == null) delay(5)
            checkNotNull(controller.state.value.remoteConfirmation)
        }
        suspend fun idle() = withTimeout(5_000) { while (controller.state.value.busy) delay(5) }
        fun close() { controller.close(); scope.cancel() }
        private fun api(active: () -> Boolean) = RemoteControlApi(RemoteControlPorts(
            loadDevices = { devices }, capabilities = { PhoneIrCapabilities(true, listOf(38_000..38_000)) },
            transmit = ::recordSend,
            loadAcState = { acState }, saveAcState = { _, state ->
                check(!failAcHistory || state.lastSent == null)
                acState = state
            },
            loadAcAuxState = { ToshibaAcAuxSavedState() }, saveAcAuxState = { _, _ -> error("No auxiliary writes") },
            isRequestValid = active, transmitSnapshot = { transmitSnapshot },
            transmitRouted = { _, signal -> recordSend(signal) },
            cloudAc = { id ->
                if (id == cloudAcDeviceId) RemoteControlCloudAc(
                    revision = "linked",
                    prepareState = { state -> { cloudStates += state } },
                    prepareFixedButton = { button -> { cloudButtons += button } },
                    compatibleStateIr = compatibleAcIr,
                ) else null
            }), coordinator)
        private fun recordSend(signal: RemoSignal) {
            sent += signal.copy(data = signal.data.toList())
            onTransmit(signal)
        }
        private fun light(id: String, name: String) = IrRemoteDevice(id, name, "照明", listOf(
            IrRemoteAction("$id-off", "消灯", RemoSignal("us", 38, listOf(if (id == "bedroom") 600 else 500, 500, 500, 500)), IrPlaybackMode.ORIGINAL)))
    }

    private fun Fixture.configureAc(linked: Boolean = true, compatibleIr: Boolean = false) {
        transmitSnapshot = remoSnapshot
        val ac = devices.single().copy(
            name = "エアコン（東芝 RAS-G251M）", category = "エアコン",
            remoteModelId = RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id,
        )
        devices = listOf(ac)
        cloudAcDeviceId = ac.id.takeIf { linked }
        compatibleAcIr = compatibleIr
    }

    private fun verifiedTv(id: String = "tv", name: String = "テレビ") = IrRemoteDevice(
        id, name, "テレビ",
        listOf(SonyTvOperation.VOLUME_DOWN, SonyTvOperation.VOLUME_UP, SonyTvOperation.CHANNEL_DOWN, SonyTvOperation.CHANNEL_UP)
            .mapIndexed { index, operation ->
                IrRemoteAction(
                    "$id-$index", "登録ボタン$index", sonyTvSignal(operation),
                    playbackMode = IrPlaybackMode.ORIGINAL,
                    signalSource = IrSignalSource.SONY_TV_COMPATIBLE,
                )
            },
        RemoteModel.SONY_RMF_TX400J.id,
    )

    private val remoSnapshot = InfraredTransmitSnapshot(
        InfraredTransmitSource.NATURE_REMO, normalizeRemoEndpoint("192.0.2.1"),
    )
}
