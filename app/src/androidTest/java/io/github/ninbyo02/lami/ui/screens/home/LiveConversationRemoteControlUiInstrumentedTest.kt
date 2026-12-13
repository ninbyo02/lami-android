package io.github.ninbyo02.lami.ui.screens.home

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.window.Dialog
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.core.app.ApplicationProvider
import io.github.ninbyo02.lami.infrared.*
import io.github.ninbyo02.lami.laya.LayaDecision
import io.github.ninbyo02.lami.laya.LayaTrialMode
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import io.github.ninbyo02.remotest.RemoSignal
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real live controls/confirmation windows, in-memory rows and fake IR; no microphone or camera. */
@RunWith(AndroidJUnit4::class)
class LiveConversationRemoteControlUiInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun confirmationIsClickableAboveTheLiveDialogAndTheReceiptAppearsInLiveControls() {
        val sent = CopyOnWriteArrayList<RemoSignal>()
        val device = IrRemoteDevice("light", "照明", "照明", listOf(IrRemoteAction(
            "light-on", "点灯・普段", panasonicLightingSignal(PanasonicLightingOperation.PREFERRED_ON, 1, 38),
            IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE,
        )), remoteModelId = RemoteModel.PANASONIC_HK9488.id)
        val coordinator = RemoteControlCoordinator()
        val api: (() -> Boolean) -> RemoteControlApi = { active -> RemoteControlApi(RemoteControlPorts(
            loadDevices = { listOf(device) }, capabilities = { PhoneIrCapabilities(true, listOf(38_000..38_000)) },
            transmit = { sent += it }, loadAcState = { ToshibaAcSavedState(ToshibaAcState()) },
            saveAcState = { _, _ -> error("No AC") }, loadAcAuxState = { ToshibaAcAuxSavedState() },
            saveAcAuxState = { _, _ -> error("No AC") }, isRequestValid = active,
        ), coordinator) }
        val policy = RemoteControlConversationPolicy()
        val bridge = LiveConversationRemoteControl()
        val layaCalls = AtomicInteger()
        var answer by mutableStateOf<String?>(null)
        lateinit var controller: InlineRemoteControlConversation
        compose.setContent {
            MaterialTheme {
                val scope = rememberCoroutineScope()
                controller = remember {
                    val round = AtomicInteger()
                    InlineRemoteControlConversation(scope, api, { RemoteControlChatModel {
                        when (round.getAndIncrement()) {
                            0 -> """{"tool":"list_devices","arguments":{}}"""
                            1 -> """{"tool":"list_actions","arguments":{"device_id":"d1"}}"""
                            else -> """{"tool":"press","arguments":{"device_id":"d1","operation_id":"a1","device_revision":"r1"}}"""
                        }
                    } }, InlineRemoteControlMessagePorts({ _, _ -> }, { _, _, _ -> 1 }, { _, _, _ -> }),
                        policy = policy, permissions = RemoteChatPermissions({ _, _ -> RemoteChatPermissionMode.CONFIRM }, { _, _ -> false }))
                }
                DisposableEffect(Unit) { onDispose { bridge.cancel(); controller.close() } }
                val state by controller.state.collectAsState()
                val laya = remember {
                    LayaHomeTrial(ApplicationProvider.getApplicationContext(), scope, controller,
                        LayaHomeTrialBindings(LayaTrialMode.LIGHTING, classify = {
                            layaCalls.incrementAndGet()
                            LayaDecision.DEVICE_ACTION
                        }, transmitSnapshot = { InfraredTransmitSnapshot() }), { error("No generative reply model") })
                }
                // Same ordering as Home: the confirmation is before the already open live dialog.
                state.remoteConfirmation?.let { confirmation ->
                    RemoteChatConfirmationDialog(confirmation,
                        onConfirm = { controller.confirmRemoteOperation(7, confirmation.id) }, onCancel = controller::cancel)
                }
                Dialog(onDismissRequest = bridge::cancel) {
                    Surface {
                        ChatLiveConversationControls(ChatLiveConversationConfig(
                            enabled = false, busy = true, microphone = LiveConversationMicPreference.AUTO,
                            onQuestion = { _, _, _ -> error("No microphone") }, answer = answer,
                            operationStatus = bridge.status,
                        ), cameraReady = false, framesAt = { _, _ -> emptyList() })
                    }
                }
                LaunchedEffect(Unit) {
                    val text = "照明をオンにして。"
                    val catalog = api { false }.catalog().devices
                    val route = policy.routeLiveRemoteControl(text, catalog, System.currentTimeMillis())
                    bridge.run(controller, route, text, 7, { true },
                        operationBlockReason = { laya.liveOperationBlockReason(route, catalog) }, reply = { answer = it })
                }
            }
        }
        compose.waitUntil(15_000) { controller.state.value.remoteConfirmation != null }
        assertTrue(sent.isEmpty())
        compose.onNodeWithTag("remote-chat-permission-confirm").assertIsDisplayed().performClick()
        compose.waitUntil(15_000) { answer != null }
        compose.onNodeWithTag("chat-live-conversation-answer").assertIsDisplayed().assertTextContains("信号を送りました", substring = true)
        assertEquals(1, sent.size)
        assertEquals(1, layaCalls.get())
        assertFalse(answer!!.contains("オンになっています"))
    }
}
