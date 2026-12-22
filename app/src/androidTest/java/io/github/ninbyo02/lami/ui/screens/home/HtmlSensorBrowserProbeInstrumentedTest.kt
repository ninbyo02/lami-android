package io.github.ninbyo02.lami.ui.screens.home

import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.core.app.ActivityScenario
import androidx.activity.ComponentActivity
import io.github.ninbyo02.lami.util.HtmlCodeDownload
import io.github.ninbyo02.lami.util.HtmlBrowserPlayer
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit browser probe; normal test runs do not open another application. */
class HtmlSensorBrowserProbeInstrumentedTest {
    @Test
    fun openTheDiagnosticInTheInstalledBrowser() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("runBrowserSensorProbe") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val html = app.assets.open("html/sensor-diagnostic.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val name = "LAMI_sensor_check_probe_${System.currentTimeMillis()}.html"
        val localPlayer = InstrumentationRegistry.getArguments().getString("browserSensorMode") == "loopback"
        val allowMotionSensors = InstrumentationRegistry.getArguments().getString("browserMotionSensors") != "0"
        ActivityScenario.launch(ComponentActivity::class.java).use {
            val uri = if (localPlayer) runBlocking { HtmlBrowserPlayer.prepare(app, html, allowMotionSensors) }
                else HtmlCodeDownload.save(app.contentResolver, html, name)
            app.filesDir.resolve("html-sensor-browser-probe.json").writeText(JSONObject().put("uri", uri.toString()).put("fileName", if(localPlayer) "" else name).toString())
            val intent = if (localPlayer) Intent(Intent.ACTION_VIEW, uri) else HtmlCodeDownload.openIntent(uri)
            app.startActivity(intent.setPackage("com.android.chrome").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
