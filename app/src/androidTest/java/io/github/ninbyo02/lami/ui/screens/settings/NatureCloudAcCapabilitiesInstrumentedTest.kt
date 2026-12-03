package io.github.ninbyo02.lami.ui.screens.settings

import android.content.Context
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.NatureCloudAcFixedButton
import io.github.ninbyo02.lami.infrared.NatureCloudAcStopClient
import io.github.ninbyo02.lami.infrared.NatureCloudAcStopStore
import io.github.ninbyo02.lami.infrared.ToshibaAcFan
import io.github.ninbyo02.lami.infrared.ToshibaAcMode
import io.github.ninbyo02.lami.infrared.ToshibaAcState
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicitly opted-in, read-only report. Only the linked preset's supported options are emitted. */
@RunWith(AndroidJUnit4::class)
class NatureCloudAcCapabilitiesInstrumentedTest {
    @Test fun reportLinkedPresetCapabilities() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("readNatureAcCapabilities") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val binding = linkedPreset()
        val connection = URL("https://api.nature.global/1/appliances").openConnection() as HttpsURLConnection
        val options = try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 7_000
            connection.readTimeout = 7_000
            connection.setRequestProperty("Authorization", "Bearer ${binding.token}")
            require(connection.responseCode == 200) { "Nature API did not return the appliance list." }
            val raw = connection.inputStream.use { it.readNBytes(1_048_577) }
            require(raw.size <= 1_048_576)
            val list = JSONArray(raw.toString(Charsets.UTF_8))
            val appliance = (0 until list.length()).asSequence().map(list::getJSONObject)
                .single { it.opt("id") == binding.applianceId }
            val aircon = appliance.getJSONObject("aircon")
            val range = aircon.getJSONObject("range")
            val modes = range.getJSONObject("modes")
            JSONObject().apply {
                put("temperatureUnit", option(aircon, "tempUnit"))
                put("modes", JSONObject().apply {
                    for (mode in listOf("auto", "blow", "cool", "dry", "warm")) {
                        val entry = modes.optJSONObject(mode) ?: continue
                        put(mode, JSONObject().apply {
                            for (field in listOf("temp", "vol", "dir", "dirh")) {
                                put(field, boundedStrings(entry.optJSONArray(field)))
                            }
                        })
                    }
                })
                put("fixedButtons", boundedStrings(range.optJSONArray("fixedButtons")))
                val extras = range.optJSONArray("extras") ?: JSONArray()
                put("extras", JSONArray().apply {
                    for (index in 0 until minOf(32, extras.length())) {
                        val extra = extras.getJSONObject(index)
                        put(JSONObject().put("id", option(extra, "id")).put("type", option(extra, "type"))
                            .put("availability", option(extra, "availability")))
                    }
                })
            }
        } finally { connection.disconnect() }
        instrumentation.sendStatus(2, Bundle().apply { putString("linked_ac_capabilities", options.toString()) })
    }

    @Test fun prepareLinkedPresetOperationsWithoutSending() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("readNatureAcCapabilities") == "true")
        val binding = linkedPreset()
        val client = NatureCloudAcStopClient()
        val settings = listOf(
            ToshibaAcState(true, ToshibaAcMode.COOL, 16, ToshibaAcFan.QUIET),
            ToshibaAcState(true, ToshibaAcMode.HEAT, 30, ToshibaAcFan.POWERFUL),
            ToshibaAcState(true, ToshibaAcMode.DRY, 27),
            ToshibaAcState(true, ToshibaAcMode.AUTO, 27),
            ToshibaAcState(true, ToshibaAcMode.FAN, 26, ToshibaAcFan.MEDIUM),
        )
        // Preparing a request only reads the preset. The send closures are intentionally discarded.
        settings.forEach { client.prepareState(binding.token, binding.applianceId, it) }
        NatureCloudAcFixedButton.entries.forEach { client.prepareFixedButton(binding.token, binding.applianceId, it) }
        client.prepareStop(binding.token, binding.applianceId)
    }

    private fun linkedPreset() = with(InstrumentationRegistry.getInstrumentation().targetContext) {
        val store = InfraredRemoteStore(getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE))
        val bindings = NatureCloudAcStopStore(this)
        store.load().asSequence().filter { it.category == "エアコン" }.mapNotNull { bindings.load(it.id) }.single()
    }

    private fun option(value: JSONObject, key: String): String =
        value.optString(key).takeIf { it.matches(Regex("[A-Za-z0-9_.-]{0,48}")) }.orEmpty()

    private fun boundedStrings(values: JSONArray?): JSONArray = JSONArray().apply {
        if (values != null) for (index in 0 until minOf(64, values.length())) {
            val value = values.opt(index) as? String ?: continue
            if (value.matches(Regex("[A-Za-z0-9_.-]{0,48}"))) put(value)
        }
    }
}
