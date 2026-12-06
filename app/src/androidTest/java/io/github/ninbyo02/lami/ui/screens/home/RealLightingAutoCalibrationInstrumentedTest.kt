package io.github.ninbyo02.lami.ui.screens.home

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.infrared.InfraredTransmitSettingsStore
import io.github.ninbyo02.lami.infrared.InfraredTransmitSource
import io.github.ninbyo02.lami.infrared.RemoteChatPermissionStore
import io.github.ninbyo02.lami.infrared.createAndroidRemoteControlApi
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Never part of mock verification: real transmission requires an explicit user-ready opt-in. */
@RunWith(AndroidJUnit4::class)
class RealLightingAutoCalibrationInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun calibrateTheRegisteredLightOnlyAfterExplicitUserReadyOptIn() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Requires an explicit request to operate the real light.", InstrumentationRegistry.getArguments().getString("realLightingCalibration") == "true")
        val context = instrumentation.targetContext
        assertEquals(InfraredTransmitSource.NATURE_REMO, InfraredTransmitSettingsStore(context).load().source)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val foreground = AtomicBoolean(true)
        val permissionStore = RemoteChatPermissionStore(context)
        val store = AndroidLightingPercentStore(context)
        val controller = InlineRemoteControlConversation(scope, { active -> createAndroidRemoteControlApi(context, active) },
            newModel = { error("Calibration must not load or call a chat model") },
            messages = InlineRemoteControlMessagePorts(insertUser = { _, _ -> }, insertAssistant = { _, _, _ -> 1 }, updateAssistant = { _, _, _ -> }),
            isForeground = foreground::get,
            permissions = RemoteChatPermissions(permissionStore::mode) { _, _ -> false },
            lightingPercentStore = store, lightingLuxMeterFactory = { AndroidLightingLuxMeter(context) })
        compose.setContent {
            val state by controller.state.collectAsState()
            MaterialTheme {
                DisposableEffect(controller) {
                    val observer = LifecycleEventObserver { _, event ->
                        when (event) {
                            Lifecycle.Event.ON_RESUME -> { foreground.set(true); controller.onForeground() }
                            Lifecycle.Event.ON_PAUSE -> { foreground.set(false); controller.onBackground() }
                            else -> Unit
                        }
                    }
                    compose.activity.lifecycle.addObserver(observer)
                    onDispose { compose.activity.lifecycle.removeObserver(observer); controller.onBackground() }
                }
                if (state.lightingAutoCalibration && state.active) LightingCalibrationDisplay()
                Column(Modifier.padding(20.dp)) {
                    Text("照明の自動登録を実機で確認しています")
                    Text(state.message.orEmpty())
                    if (state.active) Button(onClick = controller::cancel) { Text("中止") }
                }
                state.remoteConfirmation?.let { confirmation ->
                    RemoteChatConfirmationDialog(confirmation,
                        onConfirm = { controller.confirmRemoteOperation(1, confirmation.id) }, onCancel = controller::cancel)
                }
            }
        }
        compose.waitForIdle()
        val command = "照明の％設定を自動で始めて"
        try {
            val route = controller.route(command) as? RemoteControlConversationRoute.Operation
                ?: error("The registered lighting target cannot be identified")
            val direct = checkNotNull(route.directLightingPercent)
            assertEquals(LightingPercentSetup.AUTO_START, direct.request.setup)
            assertTrue(controller.submit(route, command, 1))
            // Pump Compose frames so its screen lease, progress and stop button remain responsive.
            compose.waitUntil(timeoutMillis = AUTO_LIGHTING_CALIBRATION_TIMEOUT_MS + 30_000) {
                // The explicit opt-in authorizes this one run; retain the ordinary permission checks.
                controller.state.value.remoteConfirmation?.let { controller.confirmRemoteOperation(1, it.id) }
                !controller.state.value.busy
            }
            val state = controller.state.value
            val profile = store.read(direct.deviceId)
            File(context.cacheDir, "real-lighting-calibration-result.json").writeText(JSONObject().apply {
                put("phase", state.card?.phase?.name); put("message", state.message)
                put("calibratedSteps", profile?.calibratedSteps ?: JSONObject.NULL)
            }.toString())
            assertEquals(state.message, InlineRemoteControlPhase.COMPLETED, state.card?.phase)
            assertEquals(state.message, "％設定を自動登録", state.card?.status)
            assertNotNull(profile?.calibratedSteps)
        } finally { controller.close(); scope.cancel() }
    }
}
