package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.infrared.InfraredTransmitSnapshot
import io.github.ninbyo02.lami.infrared.InfraredTransmitSource
import io.github.ninbyo02.lami.infrared.IrPlaybackMode
import io.github.ninbyo02.lami.infrared.IrRemoteAction
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.IrSignalSource
import io.github.ninbyo02.lami.infrared.RemoteChatPermissionMode
import io.github.ninbyo02.lami.infrared.PanasonicLightingOperation
import io.github.ninbyo02.lami.infrared.RemoteControlApi
import io.github.ninbyo02.lami.infrared.RemoteControlCoordinator
import io.github.ninbyo02.lami.infrared.RemoteControlPorts
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.panasonicLightingSignal
import io.github.ninbyo02.lami.skills.web.WebSearchBodyStatus
import io.github.ninbyo02.lami.skills.web.WebSearchContext
import io.github.ninbyo02.lami.skills.web.WebSearchHit
import io.github.ninbyo02.lami.skills.web.WebSearchSnapshot
import io.github.ninbyo02.lami.skills.web.WebSearchSource
import io.github.ninbyo02.remotest.RemoSignal
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class SparkLightingConfirmationTest {
    @Test fun aWebAnswerDoesNotReachTheApprovalCheckOrSendAnOperation() = runBlocking {
        Fixture().use { fixture ->
            val hit = WebSearchHit("図書館の案内", "https://example.org/library", "利用案内")
            val evidence = WebSearchContext(WebSearchSnapshot("図書館", listOf(hit)),
                listOf(WebSearchSource(hit, "貸出の前に利用者カードを確認してください。", WebSearchBodyStatus.READ)),
                testWebSearchSkill())
            val approvalChecks = AtomicInteger()
            val savedApprovals = CopyOnWriteArrayList<SparkLightingApprovalTarget>()
            val submit = {
                assertTrue(fixture.submit(isDirectExecutionAllowed = {
                    approvalChecks.incrementAndGet()
                    savedApprovals.contains(it)
                }, allowDirectExecution = savedApprovals::add))
            }

            LocalReplyContext.create(webSearch = evidence).routeUserActions(submit)
            assertTrue(fixture.rows.isEmpty())
            assertEquals(0, approvalChecks.get())
            assertTrue(savedApprovals.isEmpty())
            fixture.assertNoApplianceWork()

            val directRequest: LocalReplyContext? = null
            directRequest.routeUserActions(submit)
            val pending = fixture.confirmation()
            assertEquals(1, approvalChecks.get())
            assertTrue(fixture.sent.isEmpty())
            assertTrue(savedApprovals.isEmpty())
            assertTrue(fixture.controller.confirmSparkLighting(CHAT, pending.id, rememberApproval = true))
            fixture.idle()
            assertEquals(1, fixture.sent.size)
            assertEquals(1, savedApprovals.size)
        }
    }

    @Test fun userAndWorkingAssistantRowsAreSavedBeforeClassificationAndRejectionNeverOpensConfirmation() = runBlocking {
        Fixture().use { fixture ->
            val classifying = CompletableDeferred<Unit>()
            val decision = CompletableDeferred<String?>()
            val approvalChecks = AtomicInteger()
            assertTrue(fixture.submit(confirmationBlockReason = {
                classifying.complete(Unit)
                decision.await()
            }, isDirectExecutionAllowed = { approvalChecks.incrementAndGet(); true }))
            withTimeout(5_000) { classifying.await() }
            val assistant = fixture.assertPendingClassification()

            decision.complete("このAPKにはLayaの実行ライブラリがありません。")
            fixture.idle()

            val terminal = fixture.rows.single { !it.isSendbyMe }
            assertEquals(assistant.messageID, terminal.messageID)
            assertEquals(2, fixture.rows.size)
            assertEquals("送信なし", terminal.remoteControlCardMetadata()?.status)
            assertTrue(terminal.message.contains("Layaの実行ライブラリがありません"))
            assertTrue(terminal.message.contains("送信は行っていません。"))
            assertEquals(0, approvalChecks.get())
            fixture.assertNoApplianceWork()
        }
    }

    @Test fun cancellingAnAcceptedTurnDiscardsALateDeviceActionDecisionAndPersistsCancellation() = runBlocking {
        Fixture().use { fixture ->
            val classifying = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            try {
                assertTrue(fixture.submit(confirmationBlockReason = {
                    classifying.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    null
                }))
                withTimeout(5_000) { classifying.await() }
                val assistant = fixture.assertPendingClassification()

                fixture.controller.cancel()
                assertTrue(fixture.controller.state.value.busy)
                assertFalse(fixture.controller.state.value.active)
                release.complete(Unit)
                fixture.idle()

                val terminal = fixture.rows.single { !it.isSendbyMe }
                assertEquals(assistant.messageID, terminal.messageID)
                assertEquals(2, fixture.rows.size)
                assertEquals(InlineRemoteControlPhase.CANCELLED, terminal.remoteControlCardMetadata()?.phase)
                assertTrue(terminal.message.contains("送信は行っていません。"))
                fixture.assertNoApplianceWork()
            } finally {
                release.complete(Unit)
            }
        }
    }

    @Test fun requiresOneMatchingExplicitConfirmationAndThenReportsTheRemoReceipt() = runBlocking {
        Fixture().use { fixture ->
            fixture.reply = { prompt ->
                if (prompt.contains("候補:") && !prompt.contains("remo_http_accepted")) {
                    assertTrue(fixture.sent.isEmpty())
                    "1"
                } else {
                    assertEquals(1, fixture.sent.size)
                    assertTrue(prompt.contains("\"remo_http_accepted\":true"))
                    assertTrue(prompt.contains("\"ir_output_confirmed\":false"))
                    assertTrue(prompt.contains("\"appliance_reception_confirmed\":false"))
                    assertFalse(prompt.contains("192.0.2"))
                    "{\"reply_index\":1}"
                }
            }
            assertTrue(fixture.submit())
            val pending = fixture.confirmation()
            assertEquals("居間の照明", pending.deviceName)
            assertEquals("全灯 / CH1", pending.operationLabel)
            assertEquals("全灯信号を送る", pending.buttonLabel)
            assertEquals("Nature Remo", pending.sourceLabel)
            assertEquals("照明の全灯ですね。", pending.acknowledgment)
            assertFalse(fixture.controller.confirmSparkLighting(CHAT + 1, pending.id))
            assertFalse(fixture.controller.confirmSparkLighting(CHAT, "different"))
            assertFalse(fixture.submit())
            assertTrue(fixture.sent.isEmpty())
            assertTrue(fixture.controller.confirmSparkLighting(CHAT, pending.id))
            assertFalse(fixture.controller.confirmSparkLighting(CHAT, pending.id))
            fixture.idle()

            assertEquals(listOf(fixture.snapshot to fixture.fullOn), fixture.sent.toList())
            assertEquals(1, fixture.modelFinishes.get())
            assertEquals(1, fixture.rows.count { !it.isSendbyMe })
            val assistant = fixture.rows.single { !it.isSendbyMe }
            assertEquals("Nature Remoが受理", assistant.remoteControlCardMetadata()?.status)
            assertEquals(InlineRemoteControlRemoReceipt.ACCEPTED, assistant.remoteControlCardMetadata()?.remoReceipt)
            assertTrue(assistant.message.contains("Nature Remo"))
            assertFalse(assistant.message.contains("未確認"))
        }
    }

    @Test fun rememberedApprovalSkipsOnlyTheMatchingDialogsAndAcknowledgments() = runBlocking {
        Fixture().use { fixture ->
            val approvals = CopyOnWriteArrayList<SparkLightingApprovalTarget>()
            val prompts = CopyOnWriteArrayList<String>()
            fixture.reply = { prompts += it; "0" }
            fun send(operation: SparkLightingOperation = SparkLightingOperation.FULL_ON) =
                fixture.submit(operation = operation, isDirectExecutionAllowed = approvals::contains, allowDirectExecution = approvals::add)

            assertTrue(send())
            val original = fixture.confirmation()
            assertTrue(approvals.isEmpty())
            assertFalse(fixture.controller.confirmSparkLighting(CHAT, "wrong", rememberApproval = true))
            assertTrue(fixture.controller.confirmSparkLighting(CHAT, original.id, rememberApproval = true))
            assertFalse(fixture.controller.confirmSparkLighting(CHAT, original.id, rememberApproval = true))
            fixture.idle()
            val approved = approvals.single()
            assertEquals("light", approved.deviceId)
            assertEquals("full", approved.actionId)
            assertEquals("居間の照明", approved.deviceName)
            assertEquals("全灯 / CH1", approved.operationLabel)
            assertEquals(2, prompts.size)

            assertTrue(send())
            fixture.idle()
            assertEquals(1, approvals.size)
            assertEquals(3, prompts.size)
            assertTrue(prompts.last().contains("\"remo_http_accepted\":true"))
            assertEquals(listOf(fixture.fullOn, fixture.fullOn), fixture.sent.map { it.second })
            assertEquals(null, fixture.controller.state.value.sparkConfirmation)

            assertTrue(send(SparkLightingOperation.OFF))
            assertEquals("消灯 / CH1", fixture.confirmation().operationLabel)
            fixture.controller.cancel()
            fixture.idle()
            assertEquals(2, fixture.sent.size)

            fixture.snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, "http://192.0.2.2/messages")
            assertTrue(send())
            assertEquals("全灯 / CH1", fixture.confirmation().operationLabel)
            fixture.controller.cancel()
            fixture.idle()
            assertEquals(2, fixture.sent.size)
        }
    }

    @Test fun oneRemotePermissionCoversBothDailyActionsAndOffOverridesLegacyPermission() = runBlocking {
        val mode = java.util.concurrent.atomic.AtomicReference(RemoteChatPermissionMode.DAILY)
        val permissions = RemoteChatPermissions({ _, _ -> mode.get() }, { _, _ -> false })
        Fixture(permissions = permissions).use { fixture ->
            fixture.device = fixture.device.copy(actions = fixture.device.actions.map {
                it.copy(signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
            })
            assertTrue(fixture.submit())
            fixture.idle()
            assertTrue(fixture.submit(operation = SparkLightingOperation.OFF))
            fixture.idle()
            assertEquals(listOf(fixture.fullOn, fixture.off), fixture.sent.map { it.second })

            mode.set(RemoteChatPermissionMode.OFF)
            assertTrue(fixture.submit(isDirectExecutionAllowed = { true }))
            fixture.idle()
            assertEquals(2, fixture.sent.size)
            assertTrue(fixture.rows.last().message.contains("チャット操作はオフ"))
        }
    }

    @Test fun revokedApprovalAfterTheExecutorStartsIsCheckedAgainBeforeSending() = runBlocking {
        Fixture().use { fixture ->
            val approved = AtomicBoolean(true)
            val preparing = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            // Catalog is read first. The executor then reads the registered device after its
            // initial permission check, but before validating again under the transmission lock.
            fixture.onLoadDevices = { readCount ->
                if (readCount == 2) {
                    preparing.complete(Unit)
                    check(release.await(10, TimeUnit.SECONDS))
                }
            }
            try {
                assertTrue(fixture.submit(isDirectExecutionAllowed = { approved.get() }))
                withTimeout(5_000) { preparing.await() }
                approved.set(false)
                release.countDown()
                fixture.idle()
                assertTrue(fixture.sent.isEmpty())
                assertEquals(0, fixture.replyCount())
                assertEquals("送信なし", fixture.rows.last().remoteControlCardMetadata()?.status)
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun explicitApprovalCanBeRememberedAfterAnUncertainTransportWhileTheTargetIsCurrent() = runBlocking {
        Fixture().use { fixture ->
            val approvals = CopyOnWriteArrayList<SparkLightingApprovalTarget>()
            fixture.onSend = { throw IOException("HTTP response unavailable") }
            assertTrue(fixture.submit(allowDirectExecution = approvals::add))
            val pending = fixture.confirmation()
            assertTrue(fixture.controller.confirmSparkLighting(CHAT, pending.id, rememberApproval = true))
            fixture.idle()
            assertEquals("full", approvals.single().actionId)
            assertEquals(InlineRemoteControlPhase.UNKNOWN, fixture.rows.last().remoteControlCardMetadata()?.phase)
            assertEquals(1, fixture.replyCount())
        }
    }

    @Test fun permissionStorageFailureDoesNotLoseTheConfirmedOperation() = runBlocking {
        Fixture().use { fixture ->
            val calls = AtomicInteger()
            assertTrue(fixture.submit(allowDirectExecution = {
                calls.incrementAndGet()
                false
            }))
            val pending = fixture.confirmation()
            assertTrue(fixture.controller.confirmSparkLighting(CHAT, pending.id, rememberApproval = true))
            fixture.idle()
            assertEquals(1, calls.get())
            assertEquals(listOf(fixture.snapshot to fixture.fullOn), fixture.sent.toList())
            assertEquals("Nature Remoが受理", fixture.rows.last().remoteControlCardMetadata()?.status)
        }
    }

    @Test fun confirmsAndSendsOnlyTheRegisteredOffOperationThenReportsItsReceipt() = runBlocking {
        Fixture().use { fixture ->
            fixture.reply = { prompt ->
                if (fixture.sent.isEmpty()) {
                    assertTrue(prompt.contains("照明を消灯する依頼"))
                    assertFalse(prompt.contains("全灯"))
                } else {
                    assertTrue(prompt.contains("\"operation_label\":\"消灯\""))
                    assertTrue(prompt.contains("\"remo_http_accepted\":true"))
                    assertFalse(prompt.contains("消灯しました"))
                }
                "1"
            }
            assertTrue(fixture.submit(operation = SparkLightingOperation.OFF))
            val pending = fixture.confirmation()
            assertEquals("消灯 / CH1", pending.operationLabel)
            assertEquals("消灯信号を送る", pending.buttonLabel)
            assertEquals("照明の消灯ですね。", pending.acknowledgment)
            assertEquals("Nature Remo", pending.sourceLabel)
            assertTrue(fixture.sent.isEmpty())
            assertTrue(fixture.controller.confirmSparkLighting(CHAT, pending.id))
            fixture.idle()

            assertEquals(listOf(fixture.snapshot to fixture.off), fixture.sent.toList())
            val assistant = fixture.rows.single { !it.isSendbyMe }
            assertTrue(assistant.message.contains("消灯の送信要求"))
            assertFalse(assistant.message.contains("未確認"))
        }
    }

    @Test fun offWithoutARegisteredOffSignalDoesNotConfirmOrSubstituteFullOn() = runBlocking {
        Fixture().use { fixture ->
            fixture.device = fixture.device.copy(actions = fixture.device.actions.filter { it.id != "off" })
            assertTrue(fixture.submit(operation = SparkLightingOperation.OFF))
            fixture.idle()
            assertEquals(null, fixture.controller.state.value.sparkConfirmation)
            assertTrue(fixture.sent.isEmpty())
            assertTrue(fixture.rows.last().message.contains("消灯操作を1件に特定できません"))
        }
    }

    @Test fun dailyLightingCommandsUseOnlyOneRegisteredPressIncludingRelativeBrightness() = runBlocking {
        val commands = listOf(
            SparkLightingOperation.PREFERRED_ON to PanasonicLightingOperation.PREFERRED_ON,
            SparkLightingOperation.NIGHT_LIGHT to PanasonicLightingOperation.NIGHT_LIGHT,
            SparkLightingOperation.BRIGHTER to PanasonicLightingOperation.BRIGHTER,
            SparkLightingOperation.DIMMER to PanasonicLightingOperation.DIMMER,
        )
        for ((requested, preset) in commands) {
            Fixture().use { fixture ->
                val onSend = fixture.addPanasonicOperation(preset, channel = 2)
                val approvals = CopyOnWriteArrayList<SparkLightingApprovalTarget>()
                assertTrue(fixture.submit(
                    operation = requested,
                    isDirectExecutionAllowed = { target -> target in approvals },
                    allowDirectExecution = approvals::add,
                ))
                val pending = fixture.confirmation()
                assertTrue(pending.canRememberApproval)
                assertEquals("${preset.label} / CH2", pending.operationLabel)
                assertTrue(fixture.sent.isEmpty())
                assertTrue(fixture.controller.confirmSparkLighting(CHAT, pending.id, rememberApproval = true))
                fixture.idle()
                assertEquals(listOf(fixture.snapshot to onSend), fixture.sent.toList())
                assertEquals("${preset.label} / CH2", approvals.single().operationLabel)

                assertTrue(fixture.submit(operation = requested, isDirectExecutionAllowed = { it in approvals }))
                fixture.idle()
                assertEquals(listOf(onSend, onSend), fixture.sent.map { it.second })
                assertEquals(null, fixture.controller.state.value.sparkConfirmation)
            }
        }
    }

    @Test fun sleepToggleAlwaysConfirmsAndReportsThatTimerStateIsUnverified() = runBlocking {
        Fixture().use { fixture ->
            val sleepSignal = fixture.addPanasonicOperation(PanasonicLightingOperation.SLEEP_30, channel = 1)
            val permissionLookups = AtomicInteger()
            val permissionWrites = AtomicInteger()
            fixture.reply = { prompt ->
                if (fixture.sent.isNotEmpty()) assertTrue(prompt.contains("\"timer_setting_confirmed\":false"))
                "0"
            }
            assertTrue(fixture.submit(
                operation = SparkLightingOperation.SLEEP_30,
                isDirectExecutionAllowed = { permissionLookups.incrementAndGet(); true },
                allowDirectExecution = { permissionWrites.incrementAndGet(); true },
            ))
            val pending = fixture.confirmation()
            assertEquals("おやすみ30分（設定／解除） / CH1", pending.operationLabel)
            assertTrue(pending.notice.orEmpty().contains("設定と解除を切り替え"))
            assertFalse(pending.canRememberApproval)
            assertTrue(fixture.sent.isEmpty())
            assertTrue(fixture.controller.confirmSparkLighting(CHAT, pending.id, rememberApproval = true))
            fixture.idle()
            assertEquals(listOf(fixture.snapshot to sleepSignal), fixture.sent.toList())
            assertEquals(0, permissionLookups.get())
            assertEquals(0, permissionWrites.get())
            assertTrue(fixture.rows.last().message.contains("おやすみ30分（設定／解除）"))
            assertFalse(fixture.rows.last().message.contains("未確認"))
            assertEquals(InlineRemoteControlRemoReceipt.TIMER_TOGGLE, fixture.rows.last().remoteControlCardMetadata()?.remoReceipt)
        }
    }

    @Test fun channelConfigurationRequiresItsOwnExactConfirmationAndNeverUsesPriorApproval() = runBlocking {
        Fixture().use { fixture ->
            fixture.addPanasonicOperation(PanasonicLightingOperation.CHANNEL_CONFIRM, channel = 1)
            val channelTwo = fixture.addPanasonicOperation(PanasonicLightingOperation.CHANNEL_CONFIRM, channel = 2)
            val permissionLookups = AtomicInteger()
            val permissionWrites = AtomicInteger()
            fixture.reply = { prompt ->
                if (fixture.sent.isNotEmpty()) {
                    assertTrue(prompt.contains("\"requested_channel\":2"))
                    assertTrue(prompt.contains("\"receiver_channel_confirmed\":false"))
                }
                "0"
            }

            assertTrue(fixture.submit(operation = SparkLightingOperation.CHANNEL_CONFIRM))
            fixture.idle()
            assertEquals(null, fixture.controller.state.value.sparkConfirmation)
            assertTrue(fixture.rows.last().message.contains("CH1・CH2・CH3のいずれか"))
            assertTrue(fixture.sent.isEmpty())

            assertTrue(fixture.submit(operation = SparkLightingOperation.CHANNEL_CONFIRM, channel = 3))
            fixture.idle()
            assertEquals(null, fixture.controller.state.value.sparkConfirmation)
            assertTrue(fixture.rows.last().message.contains("登録済みのCH3設定信号"))
            assertTrue(fixture.sent.isEmpty())

            assertTrue(fixture.submit(
                operation = SparkLightingOperation.CHANNEL_CONFIRM,
                channel = 2,
                isDirectExecutionAllowed = { permissionLookups.incrementAndGet(); true },
                allowDirectExecution = { permissionWrites.incrementAndGet(); true },
            ))
            val pending = fixture.confirmation()
            assertEquals("チャンネル確定（設定用） / CH2", pending.operationLabel)
            assertEquals("CH2の設定信号を送る", pending.buttonLabel)
            assertTrue(pending.notice.orEmpty().contains("照明本体の受信設定を変更"))
            assertFalse(pending.canRememberApproval)
            assertTrue(fixture.sent.isEmpty())
            assertTrue(fixture.controller.confirmSparkLighting(CHAT, pending.id, rememberApproval = true))
            fixture.idle()
            assertEquals(listOf(fixture.snapshot to channelTwo), fixture.sent.toList())
            assertEquals(0, permissionLookups.get())
            assertEquals(0, permissionWrites.get())
            assertTrue(fixture.rows.last().message.contains("CH2のチャンネル設定"))
            assertFalse(fixture.rows.last().message.contains("未確認"))
            assertEquals(InlineRemoteControlRemoReceipt.CHANNEL_SETUP, fixture.rows.last().remoteControlCardMetadata()?.remoReceipt)
        }
    }

    @Test fun ambiguousLightsRequireAnExactDeviceNameBeforeLookingUpAnApproval() = runBlocking {
        Fixture().use { fixture ->
            val approvals = CopyOnWriteArrayList<SparkLightingApprovalTarget>()
            val bedroomOff = panasonicLightingSignal(PanasonicLightingOperation.OFF, 2, 38)
            fixture.otherDevices = listOf(IrRemoteDevice(
                "bedroom", "寝室の照明", "照明",
                listOf(IrRemoteAction("bedroom-off", "消灯", bedroomOff, IrPlaybackMode.ORIGINAL)),
            ))
            val approveOnlyBedroom: (SparkLightingApprovalTarget) -> Boolean = {
                approvals += it
                it.deviceId == "bedroom" && it.actionId == "bedroom-off"
            }
            assertTrue(fixture.submit(operation = SparkLightingOperation.OFF, isDirectExecutionAllowed = approveOnlyBedroom))
            fixture.idle()
            assertTrue(approvals.isEmpty())
            assertTrue(fixture.sent.isEmpty())
            assertTrue(fixture.rows.last().message.contains("どの照明ですか？"))

            assertTrue(fixture.submit(
                operation = SparkLightingOperation.OFF,
                isDirectExecutionAllowed = approveOnlyBedroom,
                deviceName = "寝室の照明",
            ))
            fixture.idle()
            assertTrue(approvals.isNotEmpty())
            assertTrue(approvals.all { it.deviceName == "寝室の照明" && it.operationLabel == "消灯 / CH2" })
            assertEquals(listOf(fixture.snapshot to bedroomOff), fixture.sent.toList())
        }
    }

    @Test fun replacingTheRemoDestinationOrRegisteredOperationWhileWaitingCannotSend() = runBlocking {
        for (changeDestination in listOf(true, false)) {
            Fixture().use { fixture ->
                val approvals = CopyOnWriteArrayList<SparkLightingApprovalTarget>()
                assertTrue(fixture.submit(allowDirectExecution = approvals::add))
                val pending = fixture.confirmation()
                if (changeDestination) fixture.snapshot = InfraredTransmitSnapshot(
                    InfraredTransmitSource.NATURE_REMO, "http://192.0.2.2/messages",
                ) else fixture.device = fixture.device.copy(name = "別の照明")
                assertTrue(fixture.controller.confirmSparkLighting(CHAT, pending.id, rememberApproval = true))
                fixture.idle()
                assertTrue(approvals.isEmpty())
                assertTrue(fixture.sent.isEmpty())
                assertEquals("送信なし", fixture.rows.last().remoteControlCardMetadata()?.status)
                assertTrue(fixture.rows.last().message.contains("送信は行っていません。"))
            }
        }
    }

    @Test fun expiryOrCancellationInvalidateTheVisibleProposalWithoutSending() = runBlocking {
        for (cancel in listOf(true, false)) {
            Fixture(timeoutMs = 1_000).use { fixture ->
                val approvals = CopyOnWriteArrayList<SparkLightingApprovalTarget>()
                assertTrue(fixture.submit(allowDirectExecution = approvals::add))
                val pending = fixture.confirmation()
                if (cancel) fixture.controller.cancel() else fixture.clock.set(1_000)
                assertFalse(fixture.controller.confirmSparkLighting(CHAT, pending.id, rememberApproval = true))
                fixture.idle()
                assertTrue(approvals.isEmpty())
                assertTrue(fixture.sent.isEmpty())
                val message = fixture.rows.last()
                assertTrue(message.message.contains("送信は行っていません。"))
                assertTrue(message.message.contains(if (cancel) "中止" else "期限切れ"))
            }
        }
    }

    @Test fun phoneSourceOrUnmatchedCatalogSnapshotCannotPresentConfirmation() = runBlocking {
        for (phoneSource in listOf(true, false)) {
            Fixture().use { fixture ->
                if (phoneSource) fixture.snapshot = InfraredTransmitSnapshot()
                assertTrue(fixture.submit(
                    snapshot = { if (phoneSource) fixture.snapshot else InfraredTransmitSnapshot(
                        InfraredTransmitSource.NATURE_REMO, "http://192.0.2.10/messages",
                    ) },
                ))
                fixture.idle()
                assertTrue(fixture.sent.isEmpty())
                assertEquals(null, fixture.controller.state.value.sparkConfirmation)
                assertEquals(0, fixture.modelFinishes.get())
                assertTrue(fixture.rows.last().message.contains("送信は行っていません。"))
            }
        }
    }

    @Test fun cancellingAfterTransmissionStartsRetainsTheAcceptedReceiptWithoutRepeatingTheSend() = runBlocking {
        Fixture().use { fixture ->
            val entered = CountDownLatch(1)
            val complete = CountDownLatch(1)
            fixture.onSend = {
                entered.countDown()
                check(complete.await(10, TimeUnit.SECONDS))
            }
            try {
                assertTrue(fixture.submit())
                val pending = fixture.confirmation()
                assertTrue(fixture.controller.confirmSparkLighting(CHAT, pending.id))
                assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
                fixture.controller.cancel()
                assertTrue(fixture.controller.state.value.busy)
                assertFalse(fixture.submit())
                complete.countDown()
                fixture.idle()
                assertEquals(1, fixture.sent.size)
                assertEquals("Nature Remoが受理", fixture.rows.last().remoteControlCardMetadata()?.status)
            } finally {
                complete.countDown()
            }
        }
    }

    private class Fixture(timeoutMs: Long = 60_000, permissions: RemoteChatPermissions? = null) : AutoCloseable {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val coordinator = RemoteControlCoordinator()
        val fullOn = panasonicLightingSignal(PanasonicLightingOperation.FULL_ON, 1, 38)
        val off = panasonicLightingSignal(PanasonicLightingOperation.OFF, 1, 38)
        @Volatile var device = IrRemoteDevice(
            "light", "居間の照明", "照明",
            listOf(
                IrRemoteAction("full", "元のボタン名", fullOn, IrPlaybackMode.ORIGINAL),
                IrRemoteAction("off", "消灯ボタン", off, IrPlaybackMode.ORIGINAL),
            ),
            remoteModelId = RemoteModel.PANASONIC_HK9488.id,
        )
        @Volatile var otherDevices: List<IrRemoteDevice> = emptyList()
        @Volatile var snapshot = InfraredTransmitSnapshot(
            InfraredTransmitSource.NATURE_REMO, "http://192.0.2.1/messages",
        )
        @Volatile var reply: suspend (String) -> String? = { "invalid reply, use authored fallback" }
        @Volatile var onSend: () -> Unit = {}
        @Volatile var onLoadDevices: (Int) -> Unit = {}
        val sent = CopyOnWriteArrayList<Pair<InfraredTransmitSnapshot, RemoSignal>>()
        val rows = CopyOnWriteArrayList<Message>()
        private val rowIds = AtomicInteger()
        private val catalogReads = AtomicInteger()
        private val modelReplies = AtomicInteger()
        val modelFinishes = AtomicInteger()
        val clock = AtomicLong()
        val controller = InlineRemoteControlConversation(
            scope,
            apiFactory = { active ->
                RemoteControlApi(
                    RemoteControlPorts(
                        loadDevices = { onLoadDevices(catalogReads.incrementAndGet()); listOf(device) + otherDevices },
                        capabilities = { error("Phone capabilities must not be queried for Remo") },
                        transmit = { error("Phone transmission must not be attempted") },
                        loadAcState = { error("Lighting does not load AC state") },
                        saveAcState = { _, _ -> error("Lighting does not save AC state") },
                        loadAcAuxState = { error("Lighting does not load AC auxiliary state") },
                        saveAcAuxState = { _, _ -> error("Lighting does not save AC auxiliary state") },
                        isRequestValid = active,
                        transmitSnapshot = { snapshot },
                        transmitRouted = { route, signal -> onSend(); sent += route to signal },
                    ),
                    coordinator,
                )
            },
            newModel = { error("Use the request's captured override") },
            messages = InlineRemoteControlMessagePorts(
                insertUser = { id, text -> rows += Message(messageID = rowIds.incrementAndGet(), chatId = id, message = text, isSendbyMe = true) },
                insertAssistant = { id, text, source ->
                    val messageId = rowIds.incrementAndGet()
                    rows += Message(messageID = messageId, chatId = id, message = text, isSendbyMe = false, localSourceSummary = source)
                    messageId
                },
                updateAssistant = { id, text, source ->
                    val index = rows.indexOfFirst { it.messageID == id }
                    rows[index] = rows[index].copy(message = text, localSourceSummary = source)
                },
            ),
            elapsedMs = clock::get,
            sparkConfirmationTimeoutMs = timeoutMs,
            permissions = permissions,
        )

        fun submit(
            snapshot: () -> InfraredTransmitSnapshot = { this.snapshot },
            operation: SparkLightingOperation = SparkLightingOperation.FULL_ON,
            confirmationBlockReason: suspend () -> String? = { null },
            isDirectExecutionAllowed: (SparkLightingApprovalTarget) -> Boolean = { false },
            allowDirectExecution: (SparkLightingApprovalTarget) -> Boolean = { false },
            deviceName: String? = null,
            channel: Int? = null,
        ): Boolean {
            val request = when (operation) {
                SparkLightingOperation.FULL_ON -> "照明を全灯にして"
                SparkLightingOperation.OFF -> "照明を消灯して"
                else -> operation.requestDescription
            }
            return controller.submitSparkLighting(
                text = request,
                chatId = CHAT,
                operation = operation,
                transmitSnapshot = snapshot,
                confirmationBlockReason = confirmationBlockReason,
                isDirectExecutionAllowed = isDirectExecutionAllowed,
                allowDirectExecution = allowDirectExecution,
                deviceName = deviceName,
                channel = channel,
                newConfirmationModel = {
                    object : RemoteControlChatModel {
                        override suspend fun generate(prompt: String): String = error("No planner writes")
                        override suspend fun generateReply(prompt: String): String? {
                            modelReplies.incrementAndGet()
                            return reply(prompt)
                        }
                        override suspend fun finishSession() { modelFinishes.incrementAndGet() }
                    }
                },
            )
        }

        fun assertPendingClassification(): Message {
            assertEquals(2, rows.size)
            assertEquals("照明を全灯にして", rows.single { it.isSendbyMe }.message)
            val assistant = rows.single { !it.isSendbyMe }
            assertEquals(InlineRemoteControlPhase.WORKING, assistant.remoteControlCardMetadata()?.phase)
            assertTrue(controller.state.value.busy)
            assertNoApplianceWork()
            return assistant
        }

        fun assertNoApplianceWork() {
            assertEquals(null, controller.state.value.sparkConfirmation)
            assertEquals(0, catalogReads.get())
            assertEquals(0, modelReplies.get())
            assertEquals(0, modelFinishes.get())
            assertTrue(sent.isEmpty())
        }

        suspend fun confirmation() = withTimeout(5_000) {
            requireNotNull(controller.state.first { it.sparkConfirmation != null }.sparkConfirmation)
        }

        suspend fun idle() = withTimeout(5_000) { controller.state.first { !it.busy } }

        fun replyCount(): Int = modelReplies.get()

        fun addPanasonicOperation(operation: PanasonicLightingOperation, channel: Int): RemoSignal {
            val signal = panasonicLightingSignal(operation, channel, 38)
            device = device.copy(actions = device.actions + IrRemoteAction(
                "${operation.name}-$channel", "${operation.label} CH$channel", signal, IrPlaybackMode.ORIGINAL,
                signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE,
            ))
            return signal
        }

        override fun close() {
            controller.close()
            scope.cancel()
        }
    }

    private companion object { const val CHAT = 7 }
}
