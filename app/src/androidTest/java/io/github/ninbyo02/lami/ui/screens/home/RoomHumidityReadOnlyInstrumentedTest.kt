package io.github.ninbyo02.lami.ui.screens.home

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit GET-only humidity check against the existing encrypted Nature Home link. */
@RunWith(AndroidJUnit4::class)
class RoomHumidityReadOnlyInstrumentedTest {
    @Test fun readsTheLinkedNatureRemoHumidityWithoutChangingAppliances() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("realRoomHumidity") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val reply = readNatureRemoRoomHumidity(context)
        File(context.cacheDir, "room-humidity-read-only-result.json").writeText(JSONObject().apply {
            put("success", reply.success); put("reply", reply.message); put("method", "GET")
            put("infrared_transmitted", false); put("settings_changed", false)
        }.toString())
        assertTrue(reply.message, reply.success)
    }
}
