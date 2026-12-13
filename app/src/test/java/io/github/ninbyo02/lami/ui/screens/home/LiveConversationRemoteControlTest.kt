package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.*
import io.github.ninbyo02.lami.laya.LayaDecision
import io.github.ninbyo02.lami.laya.LayaTrialMode
import io.github.ninbyo02.remotest.RemoErrorKind
import io.github.ninbyo02.remotest.RemoException
import io.github.ninbyo02.remotest.RemoSignal
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LiveConversationRemoteControlTest {
    @Test fun theReportedLightingUtteranceRoutesToTheRegisteredOperationBeforeVision() {
        val fixture = Fixture()
        try {
            val policy = RemoteControlConversationPolicy()
            assertTrue(policy.routeLiveRemoteControl("照明をオンにして。", fixture.catalog(), 1_000)
                is RemoteControlConversationRoute.Operation)
            for (text in listOf("この照明のメーカー候補をネットで調べて", "これは何ですか", "照明はオンですか", "照明をつけないで",
                "「照明をオンにして」と言いました", "『これをつけて』ってどういう意味？")) {
                assertTrue(text, policy.routeLiveRemoteControl(text, fixture.catalog(), 1_000) is RemoteControlConversationRoute.Chat)
            }
        } finally { fixture.close() }
    }

    @Test fun pointingAtAnImageDoesNotIdentifyTheRegisteredApplianceOrAuthorizeItsOperation() {
        val policy = RemoteControlConversationPolicy()
        for (text in listOf("これをつけて", "これをオンにしてください。", "それを消して", "つけて", "この機器の電源を切って")) {
            val route = policy.routeLiveRemoteControl(text, emptyList(), 1_000)
            assertTrue(text, route is RemoteControlConversationRoute.Reply)
            assertTrue((route as RemoteControlConversationRoute.Reply).message.contains("まだ送信していません"))
        }
    }

    @Test fun onlyAnExplicitApplianceRequestCanReachLayaFromTheFollowUpMode() = runBlocking {
        val fixture = Fixture()
        try {
            val transcript = "照明をオンにして。"
            val suppressed = fixture.policy.routeLiveRemoteControl(transcript, fixture.catalog(), 1_000, LiveSpeechAddress.FOLLOW_UP)
            assertSame(RemoteControlConversationRoute.Chat, suppressed)
            assertFalse(fixture.runRoute(suppressed, transcript, mutableListOf()))
            assertEquals(0, fixture.classifierCalls.get())
            assertTrue(fixture.sent.isEmpty())

            val explicit = fixture.policy.routeLiveRemoteControl(transcript, fixture.catalog(), 1_001, LiveSpeechAddress.EXPLICIT)
            assertTrue(explicit is RemoteControlConversationRoute.Operation)
            assertTrue(withTimeout(5_000) { fixture.runRoute(explicit, transcript, mutableListOf()) })
            assertEquals(listOf("laya_started", "laya=DEVICE_ACTION", "transmit"), fixture.events.toList())
            assertEquals(1, fixture.sent.size)
        } finally { fixture.close() }
    }

    @Test fun aLiveCommandUsesTheExistingExecutorOnceAndSpeaksOnlyThePersistedReceipt() = runBlocking {
        val fixture = Fixture()
        try {
            val replies = mutableListOf<String>()
            assertTrue(withTimeout(5_000) { fixture.run(replies) })
            assertEquals(1, fixture.sent.size)
            assertEquals(2, fixture.rows.size)
            assertEquals("照明をオンにして。", fixture.rows.first())
            assertEquals(listOf(fixture.rows.last()), replies)
            assertEquals(0, fixture.modelFactories.get())
            assertEquals(0, fixture.replyCalls.get())
            assertEquals(1, fixture.classifierCalls.get())
            assertEquals(listOf("laya_started", "laya=DEVICE_ACTION", "transmit"), fixture.events.toList())
            assertTrue(replies.single().contains("信号を送りました"))
            assertFalse(replies.single().contains("オンになっています"))
            assertFalse(fixture.bridge.active)
            assertNull(fixture.bridge.status)
        } finally { fixture.close() }
    }

    @Test fun aNormalVisionQuestionDoesNotStartAToolJobOrChangeTheChat() = runBlocking {
        val fixture = Fixture()
        try {
            val replies = mutableListOf<String>()
            val route = fixture.policy.routeLiveRemoteControl("これは何色ですか", fixture.catalog(), 1_000)
            assertFalse(fixture.runRoute(route, "これは何色ですか", replies))
            assertEquals(0, fixture.classifierCalls.get())
            assertTrue(replies.isEmpty())
            assertTrue(fixture.rows.isEmpty())
            assertTrue(fixture.sent.isEmpty())
        } finally { fixture.close() }
    }

    @Test fun closingLiveConversationDuringPlanningCancelsWithoutSendingOrSpeakingLateOutput() = runBlocking {
        val fixture = Fixture(verified = false)
        fixture.modelGate = CompletableDeferred()
        try {
            val replies = mutableListOf<String>()
            val task = async { fixture.run(replies) }
            withTimeout(5_000) { fixture.modelEntered.await() }
            fixture.bridge.cancel()
            fixture.modelGate!!.complete(Unit)
            task.join()
            assertTrue(task.isCancelled)
            assertTrue(fixture.sent.isEmpty())
            assertTrue(replies.isEmpty())
            assertFalse(fixture.controller.state.value.busy)
            assertFalse(fixture.bridge.active)
            fixture.controller.onBackground(); fixture.controller.onForeground()
            assertTrue(fixture.sent.isEmpty())
        } finally { fixture.close() }
    }

    @Test fun changingTheChatWhilePlanningRejectsTheOldTargetAndItsReply() = runBlocking {
        val fixture = Fixture(verified = false)
        fixture.modelGate = CompletableDeferred()
        try {
            val replies = mutableListOf<String>()
            val task = async { fixture.run(replies) }
            withTimeout(5_000) { fixture.modelEntered.await() }
            fixture.current.set(false)
            fixture.controller.onChatChanged(8)
            fixture.modelGate!!.complete(Unit)
            task.join()
            assertTrue(task.isCancelled)
            assertTrue(fixture.sent.isEmpty())
            assertTrue(replies.isEmpty())
            assertFalse(fixture.bridge.active)
        } finally { fixture.close() }
    }

    @Test fun ordinaryPermissionAndConfirmationStillApplyToLiveRequests() = runBlocking {
        val fixture = Fixture(RemoteChatPermissions({ _, _ -> null }, { _, _ -> false }))
        try {
            val replies = mutableListOf<String>()
            val task = async { fixture.run(replies) }
            val pending = withTimeout(5_000) { fixture.controller.state.first { it.remoteConfirmation != null }.remoteConfirmation!! }
            withTimeout(5_000) { while (fixture.bridge.status?.contains("送信内容") != true) delay(5) }
            assertTrue(fixture.bridge.active)
            assertTrue(fixture.sent.isEmpty())
            assertTrue(replies.isEmpty())
            assertFalse(fixture.controller.confirmRemoteOperation(8, pending.id))
            assertTrue(fixture.controller.confirmRemoteOperation(7, pending.id))
            assertFalse(fixture.controller.confirmRemoteOperation(7, pending.id))
            assertTrue(withTimeout(5_000) { task.await() })
            assertEquals(1, fixture.sent.size)
            assertEquals(1, replies.size)
        } finally { fixture.close() }
    }

    @Test fun aRevokedDevicePermissionIsExplainedWithoutFallingBackToImageGeneration() = runBlocking {
        val fixture = Fixture(RemoteChatPermissions({ _, _ -> RemoteChatPermissionMode.OFF }, { _, _ -> false }))
        try {
            val replies = mutableListOf<String>()
            assertTrue(withTimeout(5_000) { fixture.run(replies) })
            assertTrue(fixture.sent.isEmpty())
            assertTrue(replies.single().contains("チャット操作はオフ"))
            assertEquals(replies.single(), fixture.rows.last())
        } finally { fixture.close() }
    }

    @Test fun theReceiptWaitsForPersistenceAndASecondLiveRequestCannotDuplicateTheSend() = runBlocking {
        val fixture = Fixture()
        fixture.persistGate = CompletableDeferred()
        try {
            val replies = mutableListOf<String>()
            val task = async { fixture.run(replies) }
            withTimeout(5_000) { fixture.persistEntered.await() }
            assertEquals(1, fixture.sent.size)
            assertTrue(fixture.bridge.active)
            assertTrue(replies.isEmpty())
            assertFalse(fixture.run(replies))
            assertEquals(1, fixture.sent.size)
            fixture.persistGate!!.complete(Unit)
            assertTrue(withTimeout(5_000) { task.await() })
            assertEquals(1, replies.size)
            assertFalse(fixture.bridge.active)
        } finally { fixture.close() }
    }

    @Test fun closingAfterAClarificationCannotAuthorizeAnOldOperationFromTheNextSessionsYes() = runBlocking {
        val fixture = Fixture(verified = false)
        fixture.askQuestion = true
        try {
            val replies = mutableListOf<String>()
            assertTrue(withTimeout(5_000) { fixture.run(replies) })
            assertEquals(InlineRemoteControlPhase.QUESTION, fixture.controller.state.value.card?.phase)
            assertTrue(fixture.sent.isEmpty())
            assertFalse(fixture.bridge.active)
            fixture.bridge.cancel()
            assertTrue(fixture.policy.routeLiveRemoteControl("はい", fixture.catalog(), 1_001) is RemoteControlConversationRoute.Chat)
            assertTrue(fixture.sent.isEmpty())
        } finally { fixture.close() }
    }

    @Test fun changingRegisteredDataBeforeExecutionRejectsTheDirectAction() = runBlocking {
        val fixture = Fixture()
        try {
            val text = "照明をオンにして。"
            val route = fixture.policy.routeLiveRemoteControl(text, fixture.catalog(), 1_000)
            fixture.devices = fixture.devices.map { it.copy(name = "変更された照明") }
            val replies = mutableListOf<String>()
            assertTrue(withTimeout(5_000) { fixture.runRoute(route, text, replies) })
            assertTrue(fixture.sent.isEmpty())
            assertTrue(replies.single().contains("登録内容が変わった"))
            assertEquals(0, fixture.modelFactories.get())
        } finally { fixture.close() }
    }

    @Test fun aForgedDirectButtonCannotSubstituteForTheUsersRequestedOperation() = runBlocking {
        val fixture = Fixture()
        try {
            val route = fixture.policy.routeLiveRemoteControl("照明をオンにして。", fixture.catalog(), 1_000) as RemoteControlConversationRoute.Operation
            val forged = route.copy(originalCommand = "照明を消灯して。")
            val replies = mutableListOf<String>()
            assertTrue(withTimeout(5_000) { fixture.runRoute(forged, forged.originalCommand, replies) })
            assertTrue(fixture.sent.isEmpty())
            assertTrue(replies.single().contains("依頼と照明の操作"))
        } finally { fixture.close() }
    }

    @Test fun permissionRevocationDuringDirectConfirmationPreventsTheSend() = runBlocking {
        val mode = java.util.concurrent.atomic.AtomicReference(RemoteChatPermissionMode.CONFIRM)
        val fixture = Fixture(RemoteChatPermissions({ _, _ -> mode.get() }, { _, _ -> false }))
        try {
            val replies = mutableListOf<String>()
            val task = async { fixture.run(replies) }
            val pending = withTimeout(5_000) { fixture.controller.state.first { it.remoteConfirmation != null }.remoteConfirmation!! }
            mode.set(RemoteChatPermissionMode.OFF)
            assertTrue(fixture.controller.confirmRemoteOperation(7, pending.id))
            assertTrue(withTimeout(5_000) { task.await() })
            assertTrue(fixture.sent.isEmpty())
            assertTrue(replies.single().contains("許可が変わりました"))
            assertEquals(0, fixture.modelFactories.get())
        } finally { fixture.close() }
    }

    @Test fun anUncertainDirectSendIsReportedWithoutRetryOrModelCalls() = runBlocking {
        val fixture = Fixture()
        fixture.transmissionFails = true
        try {
            val replies = mutableListOf<String>()
            assertTrue(withTimeout(5_000) { fixture.run(replies) })
            assertEquals(1, fixture.sent.size)
            assertEquals(InlineRemoteControlPhase.UNKNOWN, fixture.controller.state.value.card?.phase)
            assertTrue(replies.single().contains("自動再送"))
            assertEquals(0, fixture.modelFactories.get())
            fixture.controller.onBackground(); fixture.controller.onForeground()
            assertEquals(1, fixture.sent.size)
        } finally { fixture.close() }
    }

    @Test fun aRemoTimeoutKeepsTheResolvedLightForManualRecoveryWithoutResending() = runBlocking {
        val fixture = Fixture()
        fixture.remoTimeout = true
        try {
            val replies = mutableListOf<String>()
            assertTrue(withTimeout(5_000) { fixture.run(replies, "照明を全灯にして。") })
            assertEquals(1, fixture.sent.size)
            assertEquals(0, fixture.modelFactories.get())
            val card = checkNotNull(fixture.bridge.result)
            assertEquals(InlineRemoteControlPhase.UNKNOWN, card.phase)
            assertEquals("Remoの応答なし", card.status)
            assertEquals(RemoteControlCardTarget("light", "照明", "全灯", InfraredTransmitSource.NATURE_REMO), card.target)
            assertEquals(card, parseInlineRemoteControlCardMetadata(inlineRemoteControlSourceSummary(card)))
            assertTrue(replies.single().contains("Nature Remoの応答を確認できません"))
            fixture.bridge.cancel()
            assertEquals(1, fixture.sent.size)
            assertNull(fixture.bridge.result)
        } finally { fixture.close() }
    }

    @Test fun everyNonActionOrUnavailableLayaDecisionStopsBeforeAnySendOrGenerativeModel() = runBlocking {
        for (decision in listOf(LayaDecision.LOCAL_LLM, LayaDecision.SERVER_LLM, LayaDecision.TOOL, LayaDecision.ASK_USER, null)) {
            val fixture = Fixture()
            fixture.classifierDecision = decision
            try {
                val replies = mutableListOf<String>()
                assertTrue(withTimeout(5_000) { fixture.run(replies) })
                assertEquals(decision.toString(), 1, fixture.classifierCalls.get())
                assertTrue(fixture.sent.isEmpty())
                assertEquals(0, fixture.modelFactories.get())
                assertTrue(replies.single().contains("Laya"))
                assertTrue(replies.single().contains("送信していません"))
                assertEquals(replies.single(), fixture.rows.last())
            } finally { fixture.close() }
        }
    }

    @Test fun aClassifierFailureCannotFallBackToAnUngatedSend() = runBlocking {
        val fixture = Fixture()
        fixture.classifierFailure = IllegalStateException("Fake unavailable runtime")
        try {
            val replies = mutableListOf<String>()
            assertTrue(withTimeout(5_000) { fixture.run(replies) })
            assertEquals(1, fixture.classifierCalls.get())
            assertTrue(fixture.sent.isEmpty())
            assertEquals(0, fixture.modelFactories.get())
            assertTrue(replies.single().contains("判定できませんでした"))
            assertTrue(replies.single().contains("送信していません"))
        } finally { fixture.close() }
    }

    @Test fun theSendWaitsForLayaAndARepeatedUtteranceCannotStartAnotherDecision() = runBlocking {
        val fixture = Fixture()
        fixture.classifierGate = CompletableDeferred()
        try {
            val replies = mutableListOf<String>()
            val task = async { fixture.run(replies) }
            withTimeout(5_000) { fixture.classifierEntered.await() }
            assertTrue(fixture.bridge.active)
            assertTrue(fixture.rows.isEmpty())
            assertTrue(fixture.sent.isEmpty())
            assertFalse(fixture.run(replies))
            assertEquals(1, fixture.classifierCalls.get())
            fixture.classifierGate!!.complete(Unit)
            assertTrue(withTimeout(5_000) { task.await() })
            assertEquals(1, fixture.sent.size)
            assertEquals(0, fixture.modelFactories.get())
        } finally { fixture.close() }
    }

    @Test fun closingLiveConversationWhileLayaIsClassifyingCannotSendOrPublishALateReply() = runBlocking {
        val fixture = Fixture()
        fixture.classifierGate = CompletableDeferred()
        try {
            val replies = mutableListOf<String>()
            val task = async { fixture.run(replies) }
            withTimeout(5_000) { fixture.classifierEntered.await() }
            fixture.bridge.cancel()
            task.join()
            fixture.classifierGate!!.complete(Unit)
            assertTrue(task.isCancelled)
            assertTrue(fixture.rows.isEmpty())
            assertTrue(fixture.sent.isEmpty())
            assertTrue(replies.isEmpty())
            assertFalse(fixture.bridge.active)
            assertEquals(0, fixture.modelFactories.get())
        } finally { fixture.close() }
    }

    @Test fun changingTheOwningChatDuringLayaClassificationRejectsItsCompletedDecision() = runBlocking {
        val fixture = Fixture()
        fixture.classifierGate = CompletableDeferred()
        try {
            val replies = mutableListOf<String>()
            val task = async { fixture.run(replies) }
            withTimeout(5_000) { fixture.classifierEntered.await() }
            fixture.current.set(false)
            fixture.controller.onChatChanged(8)
            fixture.classifierGate!!.complete(Unit)
            task.join()
            assertTrue(task.isCancelled)
            assertTrue(fixture.rows.isEmpty())
            assertTrue(fixture.sent.isEmpty())
            assertTrue(replies.isEmpty())
            assertFalse(fixture.bridge.active)
        } finally { fixture.close() }
    }

    @Test fun leavingAndReturningToTheAppWhileLayaIsPendingCannotResumeAnOldOperation() = runBlocking {
        val fixture = Fixture()
        fixture.classifierGate = CompletableDeferred()
        try {
            val replies = mutableListOf<String>()
            val task = async { fixture.run(replies) }
            withTimeout(5_000) { fixture.classifierEntered.await() }
            fixture.bridge.cancel()
            fixture.controller.onBackground()
            task.join()
            fixture.controller.onForeground()
            fixture.classifierGate!!.complete(Unit)
            assertTrue(task.isCancelled)
            assertTrue(fixture.rows.isEmpty())
            assertTrue(fixture.sent.isEmpty())
            assertTrue(replies.isEmpty())
            assertFalse(fixture.bridge.active)
        } finally { fixture.close() }
    }

    @Test fun changingRegisteredDataWhileLayaIsPendingStillFailsTheExecutorsFreshCatalogCheck() = runBlocking {
        val fixture = Fixture()
        fixture.classifierGate = CompletableDeferred()
        try {
            val replies = mutableListOf<String>()
            val task = async { fixture.run(replies) }
            withTimeout(5_000) { fixture.classifierEntered.await() }
            fixture.devices = fixture.devices.map { it.copy(name = "変更された照明") }
            fixture.classifierGate!!.complete(Unit)
            assertTrue(withTimeout(5_000) { task.await() })
            assertEquals(1, fixture.classifierCalls.get())
            assertTrue(fixture.sent.isEmpty())
            assertTrue(replies.single().contains("登録内容が変わった"))
            assertEquals(0, fixture.modelFactories.get())
        } finally { fixture.close() }
    }

    @Test fun revokingPermissionWhileLayaIsPendingStillPreventsTheSend() = runBlocking {
        val mode = java.util.concurrent.atomic.AtomicReference(RemoteChatPermissionMode.DAILY)
        val fixture = Fixture(RemoteChatPermissions({ _, _ -> mode.get() }, { _, _ -> false }))
        fixture.classifierGate = CompletableDeferred()
        try {
            val replies = mutableListOf<String>()
            val task = async { fixture.run(replies) }
            withTimeout(5_000) { fixture.classifierEntered.await() }
            mode.set(RemoteChatPermissionMode.OFF)
            fixture.classifierGate!!.complete(Unit)
            assertTrue(withTimeout(5_000) { task.await() })
            assertEquals(1, fixture.classifierCalls.get())
            assertTrue(fixture.sent.isEmpty())
            assertTrue(replies.single().contains("チャット操作はオフ"))
            assertEquals(0, fixture.modelFactories.get())
        } finally { fixture.close() }
    }

    @Test fun politeAndHomophoneCommandsStillRequireLayaBeforeEachBasicLightingButton() = runBlocking {
        val fixture = Fixture()
        try {
            val requests = listOf(
                "照明をオンにしてくれますか？" to "照明をオンにしてくれますか？",
                "照明を全頭にしてください。" to "照明を全灯にして",
                "照明を消灯して。" to "照明を消灯して",
                "照明を常夜灯にして。" to "照明を常夜灯にして",
            )
            for ((index, request) in requests.withIndex()) {
                val (text, expectedClassifierText) = request
                val replies = mutableListOf<String>()
                assertTrue(withTimeout(5_000) { fixture.run(replies, text) })
                assertEquals(index + 1, fixture.classifierCalls.get())
                assertEquals(index + 1, fixture.sent.size)
                assertEquals(0, fixture.modelFactories.get())
                assertEquals(expectedClassifierText, fixture.classifiedTexts.last())
            }
        } finally { fixture.close() }
    }

    @Test fun turningOffTheLayaTrialKeepsItsExistingDisabledBehavior() = runBlocking {
        val fixture = Fixture(layaMode = LayaTrialMode.OFF)
        fixture.classifierFailure = IllegalStateException("Disabled trial must not classify")
        try {
            assertTrue(withTimeout(5_000) { fixture.run(mutableListOf()) })
            assertEquals(0, fixture.classifierCalls.get())
            assertEquals(1, fixture.sent.size)
        } finally { fixture.close() }
    }

    @Test fun observingLayaDoesNotTurnTheExistingObserveModeIntoAnExecutionGate() = runBlocking {
        val fixture = Fixture(layaMode = LayaTrialMode.OBSERVE)
        fixture.classifierGate = CompletableDeferred()
        try {
            assertTrue(withTimeout(5_000) { fixture.run(mutableListOf()) })
            withTimeout(5_000) { fixture.classifierEntered.await() }
            assertEquals(1, fixture.classifierCalls.get())
            assertEquals(1, fixture.sent.size)
        } finally { fixture.close() }
    }

    @Test fun typedBrightnessUsesLayaWithoutAGenerativeModelCall() = runBlocking {
        val fixture = Fixture()
        try {
            assertTrue(withTimeout(5_000) { fixture.run(mutableListOf(), "照明を明るくして") })
            assertEquals(1, fixture.classifierCalls.get())
            assertEquals(0, fixture.modelFactories.get())
            assertEquals(1, fixture.sent.size)
            assertEquals(PanasonicLightingOperation.BRIGHTER, identifyPanasonicLightingPreset(fixture.sent.single())?.operation)
        } finally { fixture.close() }
    }

    @Test fun acAndTvBothWaitForLayaBeforeSendingThroughTheirTypedExecutors() = runBlocking {
        for (television in listOf(false, true)) {
            val fixture = Fixture(); fixture.configure(television)
            val gate = CompletableDeferred<Unit>(); fixture.classifierGate = gate
            try {
                val operation = async { fixture.run(mutableListOf(), if (television) "テレビの音量を上げて" else "エアコンを冷房26度にして") }
                withTimeout(5_000) { fixture.classifierEntered.await() }
                assertTrue(fixture.sent.isEmpty())
                gate.complete(Unit)
                assertTrue(withTimeout(5_000) { operation.await() })
                assertEquals(1, fixture.classifierCalls.get()); assertEquals(1, fixture.sent.size)
                assertEquals(0, fixture.modelFactories.get())
                assertTrue(fixture.events.indexOf("laya=DEVICE_ACTION") < fixture.events.indexOf("transmit"))
            } finally { fixture.close() }
        }
    }

    @Test fun fanSpeechCorrectionIsSharedByLayaAndTheExecutorInOrdinaryAndLiveChat() = runBlocking {
        for (ordinaryChat in listOf(false, true)) {
            val fixture = Fixture(acRunning = true); fixture.configure(false)
            try {
                val text = "エアコン風量台にして"
                if (ordinaryChat) {
                    assertTrue(fixture.normal(text))
                    withTimeout(5_000) { fixture.controller.state.first { !it.busy } }
                } else {
                    assertTrue(withTimeout(5_000) { fixture.run(mutableListOf(), text) })
                }
                assertEquals(listOf("エアコン風量大にして"), fixture.classifiedTexts.toList())
                assertEquals(1, fixture.sent.size)
                assertEquals(ToshibaAcFan.HIGH, identifyToshibaAcState(fixture.sent.single())?.fan)
                assertEquals(0, fixture.modelFactories.get())
                assertTrue(fixture.events.indexOf("laya=DEVICE_ACTION") < fixture.events.indexOf("transmit"))
            } finally { fixture.close() }
        }
    }

    @Test fun politeGuideRequestsHaveTheSameLayaInputAndButtonInBothConversationModes() = runBlocking {
        for (ordinaryChat in listOf(false, true)) for (text in listOf(
            "テレビの番組表を開いてください", "テレビの番組表を開いて下さい。", "テレビの番組表を開いてください！",
        )) {
            val fixture = Fixture(); fixture.configure(true)
            fixture.devices = fixture.devices.map { it.copy(actions = it.actions + IrRemoteAction(
                "guide", "番組表", sonyTvSignal(SonyTvOperation.GUIDE), IrPlaybackMode.ORIGINAL,
                signalSource = IrSignalSource.SONY_TV_COMPATIBLE)) }
            try {
                if (ordinaryChat) {
                    assertTrue(fixture.normal(text))
                    withTimeout(5_000) { fixture.controller.state.first { !it.busy } }
                } else assertTrue(withTimeout(5_000) { fixture.run(mutableListOf(), text) })
                assertEquals(listOf("テレビの番組表を開いて"), fixture.classifiedTexts.toList())
                assertEquals(SonyTvOperation.GUIDE, identifySonyTvPreset(fixture.sent.single()))
                assertEquals(0, fixture.modelFactories.get())
                assertTrue(fixture.events.indexOf("laya=DEVICE_ACTION") < fixture.events.indexOf("transmit"))
            } finally { fixture.close() }
        }
    }

    @Test fun acAndTvRejectNonActionOrUnavailableLayaDecisionsWithoutFallbackSend() = runBlocking {
        for (television in listOf(false, true)) for (decision in listOf(LayaDecision.LOCAL_LLM, LayaDecision.SERVER_LLM,
            LayaDecision.ASK_USER, LayaDecision.TOOL, null)) {
            val fixture = Fixture(); fixture.configure(television); fixture.classifierDecision = decision
            try {
                assertTrue(withTimeout(5_000) { fixture.run(mutableListOf(), if (television) "テレビの音量を上げて" else "エアコンを冷房26度にして") })
                assertEquals(1, fixture.classifierCalls.get()); assertTrue(fixture.sent.isEmpty())
                assertEquals(0, fixture.modelFactories.get())
            } finally { fixture.close() }
        }
    }

    @Test fun ordinaryChatAcAndTvUseTheSameLayaGate() = runBlocking {
        for (television in listOf(false, true)) for (allowed in listOf(false, true)) {
            val fixture = Fixture(); fixture.configure(television)
            fixture.classifierDecision = if (allowed) LayaDecision.DEVICE_ACTION else LayaDecision.ASK_USER
            try {
                assertTrue(fixture.normal(if (television) "テレビの音量を上げて" else "エアコンを冷房26度にして"))
                withTimeout(5_000) { fixture.controller.state.first { !it.busy } }
                assertEquals(1, fixture.classifierCalls.get()); assertEquals(if (allowed) 1 else 0, fixture.sent.size)
                assertEquals(0, fixture.modelFactories.get())
            } finally { fixture.close() }
        }
    }

    @Test fun cancellingAcAndTvDuringClassificationCannotSendAfterItsLateResult() = runBlocking {
        for (television in listOf(false, true)) {
            val fixture = Fixture(); fixture.configure(television)
            val gate = CompletableDeferred<Unit>(); fixture.classifierGate = gate
            try {
                val operation = async { fixture.run(mutableListOf(), if (television) "テレビの音量を上げて" else "エアコンを冷房26度にして") }
                withTimeout(5_000) { fixture.classifierEntered.await() }
                fixture.bridge.cancel(); gate.complete(Unit)
                val failure = runCatching { withTimeout(5_000) { operation.await() } }.exceptionOrNull()
                assertTrue(failure is kotlinx.coroutines.CancellationException)
                assertTrue(fixture.sent.isEmpty())
            } finally { fixture.close() }
        }
    }

    private class Fixture(permissions: RemoteChatPermissions = RemoteChatPermissions(
        { _, _ -> RemoteChatPermissionMode.DAILY }, { _, _ -> false },
    ), verified: Boolean = true, layaMode: LayaTrialMode = LayaTrialMode.LIGHTING, acRunning: Boolean = false) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val current = AtomicBoolean(true)
        val sent = CopyOnWriteArrayList<RemoSignal>()
        val rows = CopyOnWriteArrayList<String>()
        val bridge = LiveConversationRemoteControl()
        val policy = RemoteControlConversationPolicy()
        val modelFactories = AtomicInteger()
        val replyCalls = AtomicInteger()
        val classifierCalls = AtomicInteger()
        val classifierEntered = CompletableDeferred<Unit>()
        val classifiedTexts = CopyOnWriteArrayList<String>()
        val events = CopyOnWriteArrayList<String>()
        @Volatile var classifierDecision: LayaDecision? = LayaDecision.DEVICE_ACTION
        @Volatile var classifierFailure: Exception? = null
        @Volatile var classifierGate: CompletableDeferred<Unit>? = null
        val modelEntered = CompletableDeferred<Unit>()
        val persistEntered = CompletableDeferred<Unit>()
        @Volatile var modelGate: CompletableDeferred<Unit>? = null
        @Volatile var persistGate: CompletableDeferred<Unit>? = null
        @Volatile var askQuestion = false
        @Volatile var transmissionFails = false
        @Volatile var remoTimeout = false
        private val rounds = AtomicInteger()
        private val coordinator = RemoteControlCoordinator()
        private var acState = ToshibaAcSavedState(ToshibaAcState(power = acRunning))
        @Volatile var devices = listOf(IrRemoteDevice("light", "照明", "照明", (if (verified)
            listOf(PanasonicLightingOperation.PREFERRED_ON, PanasonicLightingOperation.FULL_ON,
                PanasonicLightingOperation.OFF, PanasonicLightingOperation.NIGHT_LIGHT,
                PanasonicLightingOperation.BRIGHTER, PanasonicLightingOperation.DIMMER)
            else listOf(PanasonicLightingOperation.PREFERRED_ON)).map { operation -> IrRemoteAction(
            if (operation == PanasonicLightingOperation.PREFERRED_ON) "light-on" else operation.name,
            operation.label, if (verified) panasonicLightingSignal(operation, 1, 38)
                else RemoSignal("us", 38, listOf(500, 500, 500, 500)),
            IrPlaybackMode.ORIGINAL, signalSource = if (verified) IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE else IrSignalSource.LEARNED,
        ) }, remoteModelId = RemoteModel.PANASONIC_HK9488.id))
        private val model = object : RemoteControlChatModel {
            override suspend fun generate(prompt: String): String {
                modelEntered.complete(Unit)
                modelGate?.await()
                if (askQuestion) return """{"question":"照明を操作しますか？"}"""
                return when (rounds.getAndIncrement()) {
                    0 -> """{"tool":"list_devices","arguments":{}}"""
                    1 -> """{"tool":"list_actions","arguments":{"device_id":"d1"}}"""
                    else -> """{"tool":"press","arguments":{"device_id":"d1","operation_id":"a1","device_revision":"r1"}}"""
                }
            }
            override suspend fun generateReply(prompt: String): String { replyCalls.incrementAndGet(); return """{"reply_index":0}""" }
        }
        val controller = InlineRemoteControlConversation(scope, ::api, { modelFactories.incrementAndGet(); model },
            InlineRemoteControlMessagePorts(
                insertUser = { _, text -> rows += text },
                insertAssistant = { _, text, _ -> rows += text; 1 },
                updateAssistant = { _, text, metadata ->
                    if (parseInlineRemoteControlCardMetadata(metadata)?.phase != InlineRemoteControlPhase.WORKING) {
                        persistEntered.complete(Unit)
                        persistGate?.await()
                    }
                    rows[rows.lastIndex] = text
                },
            ), policy = policy, isChatCurrent = { it == 7 && current.get() }, clock = { 1_000 }, permissions = permissions)
        private val laya = LayaHomeTrial(RuntimeEnvironment.getApplication(), scope, controller,
            LayaHomeTrialBindings(layaMode, classify = { text ->
                classifierCalls.incrementAndGet()
                classifiedTexts += text
                events += "laya_started"
                classifierEntered.complete(Unit)
                classifierGate?.await()
                classifierFailure?.let { throw it }
                events += "laya=$classifierDecision"
                classifierDecision
            }, transmitSnapshot = { InfraredTransmitSnapshot() }), { error("Live Laya must not prepare a reply model") })

        private fun api(active: () -> Boolean) = RemoteControlApi(RemoteControlPorts(
            loadDevices = { devices }, capabilities = { PhoneIrCapabilities(true, listOf(38_000..40_000)) },
            transmit = { error("The fixture uses the routed transmit port") },
            loadAcState = { acState }, saveAcState = { _, state -> acState = state },
            loadAcAuxState = { ToshibaAcAuxSavedState() }, saveAcAuxState = { _, _ -> error("No AC") },
            isRequestValid = active,
            transmitSnapshot = {
                if (remoTimeout) InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, "http://127.0.0.1/messages")
                else InfraredTransmitSnapshot()
            },
            transmitRouted = { _, signal ->
                events += "transmit"
                sent += signal
                if (remoTimeout) throw RemoException("Remo test timeout", kind = RemoErrorKind.TIMEOUT)
                if (transmissionFails) error("Uncertain fake transmission")
            },
        ), coordinator)
        fun catalog() = api { false }.catalog().devices
        fun configure(television: Boolean) {
            devices = if (television) listOf(IrRemoteDevice("tv", "テレビ", "テレビ", listOf(
                IrRemoteAction("volume", "音量上げる", sonyTvSignal(SonyTvOperation.VOLUME_UP), IrPlaybackMode.ORIGINAL,
                    signalSource = IrSignalSource.SONY_TV_COMPATIBLE)), RemoteModel.SONY_RMF_TX400J.id))
            else listOf(devices.single().copy(id = "ac", name = "エアコン", category = "エアコン",
                remoteModelId = RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id))
        }
        fun normal(text: String) = laya.routeText(text, 7, policy.routeLiveRemoteControl(text, catalog(), 1_000),
            catalog(), beforeSubmit = {}, onAccepted = {})
        suspend fun run(replies: MutableList<String>, text: String = "照明をオンにして。") =
            runRoute(policy.routeLiveRemoteControl(text, catalog(), 1_000), text, replies)
        suspend fun runRoute(route: RemoteControlConversationRoute, text: String, replies: MutableList<String>) =
            bridge.run(controller, route, text, 7, current::get,
                operationBlockReason = { laya.liveOperationBlockReason(route, catalog()) }, reply = replies::add)
        fun close() {
            persistGate?.complete(Unit); modelGate?.complete(Unit); classifierGate?.complete(Unit)
            bridge.cancel(); laya.cancelObservation(); controller.close(); scope.cancel()
        }
    }
}
