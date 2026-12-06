package io.github.ninbyo02.lami.ui.screens.home

import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.infrared.createAndroidRemoteControlApi
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit read-only validation of the phone's current registrations; never arms an alarm. */
class ScheduledLightingCatalogInstrumentedTest {
    @Test fun savedLightingOnAndFullOnHaveVerifiedSignalsAndResolveWithoutInference() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("realSavedLightingReadOnly") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val catalog = createAndroidRemoteControlApi(context) { false }.catalog()
        assertTrue(catalog.ok)
        val policy = RemoteControlConversationPolicy()
        for ((command, operation) in listOf("10分後に照明を点灯にして" to ScheduledLightingOperation.ON,
            "10分後に照明を全灯にして" to ScheduledLightingOperation.FULL_ON)) {
            assertTrue(policy.canRouteWithoutChatModel(command, catalog.devices))
            val route = policy.route(command, catalog.devices, nowMs = System.currentTimeMillis())
            assertTrue(command, route is RemoteControlConversationRoute.ScheduleLightingOff)
            route as RemoteControlConversationRoute.ScheduleLightingOff
            assertEquals(10, route.delayMinutes); assertEquals(operation, route.operation)
            val device = catalog.devices.single { it.id == route.deviceId }
            assertTrue(isScheduledLightingAction(device, device.actions.single { it.id == route.actionId }, operation))
        }
        context.getExternalFilesDir(null)!!.resolve("scheduled-lighting-on-catalog-report.json").writeText(
            JSONObject().put("saved_on_signal_verified", true).put("saved_full_on_signal_verified", true)
                .put("model_required", false).put("alarm_registered", false).put("physical_ir_transmitted", false).put("passed", true).toString(2))
    }
}
