package io.github.ninbyo02.lami.ui.screens.settings

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.InfraredTransmitSettingsStore
import io.github.ninbyo02.lami.infrared.InfraredTransmitSource
import io.github.ninbyo02.lami.infrared.NatureCloudAcStopStore
import io.github.ninbyo02.lami.infrared.RemoteControlCoordinator
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.ToshibaAcStateStore
import io.github.ninbyo02.lami.infrared.createAndroidRemoteControlApi
import java.io.File
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit configuration maintenance: retains the encrypted link and never transmits. */
@RunWith(AndroidJUnit4::class)
class AcHalfDegreeConfigurationInstrumentedTest {
    @Test fun enableCompatibleHalfDegreesOnlyForTheRequestedRegisteredAc() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("enableAcHalfDegreeIr") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val id = requireNotNull(arguments.getString("deviceId"))
        val devices = context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val cloudPrefs = context.getSharedPreferences(NatureCloudAcStopStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        val outputPrefs = context.getSharedPreferences("lami_infrared_transmit", Context.MODE_PRIVATE)
        val bindingKey = "ac_" + hash(id)
        val bindings = NatureCloudAcStopStore(context)
        synchronized(RemoteControlCoordinator.shared.transmissionLock) {
            assertEquals(arguments.getString("expectedCatalogSha256"), hash(requireNotNull(devices.getString("infrared_devices", null))))
            assertEquals(arguments.getString("expectedOutputSha256"), hash(requireNotNull(outputPrefs.getString("settings", null))))
            val encrypted = requireNotNull(cloudPrefs.getString(bindingKey, null))
            assertEquals(arguments.getString("expectedBindingSha256"), hash(encrypted))
            val device = InfraredRemoteStore(devices).load().single { it.id == id }
            assertEquals("エアコン", device.category)
            assertEquals(RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id, device.remoteModelId)
            assertEquals(InfraredTransmitSource.NATURE_REMO, InfraredTransmitSettingsStore(context).load().source)
            val source = InfraredTransmitSettingsStore(context).load()
            val state = ToshibaAcStateStore(context).get(id)
            val revision = requireNotNull(bindings.load(id)).revision
            val previous = bindings.prefersCompatibleIr(id)
            try {
                bindings.preferCompatibleIr(id, true)
                val catalog = createAndroidRemoteControlApi(context) { true }.catalog().devices.single { it.id == id }
                val capabilities = requireNotNull(catalog.typedAcCapabilities)
                assertTrue(capabilities.reason, capabilities.canSend)
                assertFalse(capabilities.cloudLinked)
                assertEquals(1, capabilities.temperatureStepHalfDegrees)
                assertEquals(34, capabilities.minTemperatureHalfDegrees)
                assertEquals(source, InfraredTransmitSettingsStore(context).load())
                assertEquals(state, ToshibaAcStateStore(context).get(id))
                assertEquals(revision, bindings.load(id)!!.revision)
                assertEquals(encrypted, cloudPrefs.getString(bindingKey, null))
                File(context.cacheDir, "ac-half-degree-configuration-result.json").writeText(JSONObject().apply {
                    put("configured", true); put("deviceId", id); put("temperatureStepC", 0.5)
                    put("minimumC", 17.0); put("maximumC", 30.0)
                    put("infraredTransmitted", false); put("networkContacted", false)
                    put("encryptedBindingRetained", true); put("operatingStateUnchanged", true)
                }.toString())
            } catch (error: Throwable) {
                bindings.preferCompatibleIr(id, previous)
                throw error
            }
        }
    }

    private fun hash(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
