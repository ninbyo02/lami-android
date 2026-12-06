package io.github.ninbyo02.lami.ui.screens.home

import android.os.SystemClock
import android.content.Intent
import androidx.lifecycle.Lifecycle
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.util.HtmlBrowserPlayer
import io.github.ninbyo02.lami.util.HtmlBrowserPlayerService
import kotlinx.coroutines.runBlocking
import java.net.URL
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class HtmlSensorDiagnosticsInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun realDeviceReceivesFiniteTiltReadingsAndStopsAfterClose() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val probe = AndroidTiltSensorProbe(instrumentation.targetContext.applicationContext)
        val latest = AtomicReference<TiltSensorReading>()
        try {
            instrumentation.runOnMainSync { probe.start(latest::set) }
            assumeTrue(latest.get().available)
            val deadline = SystemClock.elapsedRealtime() + 5_000
            while (latest.get().count == 0 && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(25)
            val reading = latest.get()
            assertEquals(null, reading.error)
            assertTrue("No physical sensor data was received", reading.count > 0)
            assertNotNull(reading.roll)
            assertTrue(reading.roll!!.isFinite() && reading.pitch!!.isFinite())
            instrumentation.runOnMainSync { probe.close() }
            val afterClose = latest.get()
            SystemClock.sleep(200)
            assertEquals(afterClose, latest.get())
        } finally { instrumentation.runOnMainSync { probe.close() } }
    }

    @Test
    fun htmlCodeOffersSeparateDeviceAndBrowserSensorDiagnostics() {
        compose.setContent { MaterialTheme { PlainAssistantMessage("```html\n<html>センサー診断</html>\n```") } }
        compose.onNodeWithTag("htmlSensorDiagnostics").assertIsDisplayed().performClick()
        compose.onNodeWithTag("nativeTiltStatus").assertIsDisplayed()
        compose.waitUntil(5_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasTestTag("nativeTiltValues")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("nativeTiltValues").assertIsDisplayed()
        compose.onNodeWithTag("browserSensorDiagnostic").assertIsDisplayed()
        compose.onNodeWithText("閉じる").performClick()
        compose.onNodeWithTag("nativeTiltStatus").assertDoesNotExist()
    }

    @Test
    fun sensorPlayerKeepsTheHtmlAvailableAfterLamiGoesIntoTheBackground() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val source = "<html><body>センサー対応のブラウザ実行</body></html>"
        try {
            val url = HtmlBrowserPlayer.prepare(app, source)
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            assertEquals(source, URL(url.toString()).openStream().bufferedReader(Charsets.UTF_8).use { it.readText() })
        } finally {
            app.stopService(Intent(app, HtmlBrowserPlayerService::class.java))
            HtmlBrowserPlayer.close()
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        }
    }
}
