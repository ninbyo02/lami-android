package io.github.ninbyo02.lami.ui.screens.home

import android.content.Intent
import android.os.SystemClock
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
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("runBrowserSensorProbe") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext
        val localPlayer = arguments.getString("browserSensorMode") == "loopback"
        val capturePort = arguments.getString("browserIsolationCapturePort")?.toInt()?.also {
            require(it in 1..65_535 && localPlayer)
        }
        val html = if (capturePort == null) {
            app.assets.open("html/sensor-diagnostic.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        } else {
            instrumentation.context.assets.open("html/browser-isolation-probe.html")
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
                .replace("__CAPTURE_PORT__", capturePort.toString())
        }
        val name = "LAMI_sensor_check_probe_${System.currentTimeMillis()}.html"
        val allowMotionSensors = arguments.getString("browserMotionSensors")?.let { it == "1" } ?: (capturePort == null)
        val holdMs = arguments.getString("browserProbeHoldMs")?.toLong() ?: if (capturePort == null) 0L else 30_000L
        require(holdMs in 0L..60_000L)
        ActivityScenario.launch(ComponentActivity::class.java).use {
            val uri = if (localPlayer) runBlocking { HtmlBrowserPlayer.prepare(app, html, allowMotionSensors) }
                else HtmlCodeDownload.save(app.contentResolver, html, name)
            app.filesDir.resolve("html-sensor-browser-probe.json").writeText(JSONObject().put("uri", uri.toString()).put("fileName", if(localPlayer) "" else name).toString())
            val intent = if (localPlayer) Intent(Intent.ACTION_VIEW, uri) else HtmlCodeDownload.openIntent(uri)
            app.startActivity(intent.setPackage("com.android.chrome").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            // Keep the test's foreground service alive for external browser inspection.
            if (holdMs > 0) SystemClock.sleep(holdMs)
        }
    }
}
