package io.github.ninbyo02.lami.ui.screens.home

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.util.HtmlBrowserPlayer
import io.github.ninbyo02.lami.util.HtmlBrowserPlayerService
import kotlinx.coroutines.runBlocking
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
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
    fun browserPlayerKeepsDistinctSessionsAvailableAfterLamiGoesIntoTheBackground() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val motionSource = "<html><body>センサー対応のブラウザ実行</body></html>"
        val normalSource = "<html><body>通常のブラウザ実行</body></html>"
        try {
            val motion = HtmlBrowserPlayer.prepare(app, motionSource, allowMotionSensors = true)
            val normal = HtmlBrowserPlayer.prepare(app, normalSource)
            assertNotEquals(motion.host, normal.host)
            assertNotEquals(motion.port, normal.port)
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            val motionReply = readPage(motion)
            val normalReply = readPage(normal)
            assertEquals(motionSource, motionReply.substringAfter("\r\n\r\n"))
            assertEquals(normalSource, normalReply.substringAfter("\r\n\r\n"))
            assertTrue(motionReply.contains("Permissions-Policy: accelerometer=*"))
            assertTrue(normalReply.contains("Permissions-Policy: accelerometer=()"))
            assertTrue(app.stopService(Intent(app, HtmlBrowserPlayerService::class.java)))
            val deadline = SystemClock.elapsedRealtime() + 5_000
            while (runCatching { readPage(motion) }.isSuccess && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(25)
            }
            assertTrue(runCatching { readPage(motion) }.isFailure)
            assertTrue(runCatching { readPage(normal) }.isFailure)
        } finally {
            app.stopService(Intent(app, HtmlBrowserPlayerService::class.java))
            HtmlBrowserPlayer.close()
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        }
    }

    @Test
    fun motionSensorConsentIsExplicitAndResetForEveryHtmlLaunch() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext
        val launched = AtomicReference<Uri>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_CHOOSER) return null
                val uri = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)?.data
                if (uri?.scheme != "http" || uri.host?.endsWith(".localhost") != true) return null
                launched.set(uri)
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            compose.setContent { MaterialTheme { PlainAssistantMessage("```html\n<html>テスト</html>\n```") } }
            for (allowMotionSensors in listOf(true, false)) {
                compose.onNodeWithTag("openHtmlBrowserPlayer").performClick()
                val permission = compose.onNodeWithTag("htmlMotionSensorPermission").assertIsOff()
                if (allowMotionSensors) permission.performClick().assertIsOn()
                compose.onNodeWithTag("confirmHtmlBrowserRun").performClick()
                compose.waitUntil(10_000) { launched.get() != null }
                val reply = readPage(checkNotNull(launched.getAndSet(null)))
                val expected = if (allowMotionSensors) "*" else "()"
                assertTrue(reply.contains("Permissions-Policy: accelerometer=$expected"))
                assertTrue(reply.contains("sandbox allow-scripts"))
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            app.stopService(Intent(app, HtmlBrowserPlayerService::class.java))
            HtmlBrowserPlayer.close()
        }
    }

    private fun readPage(uri: Uri): String = Socket("127.0.0.1", uri.port).use { socket ->
        socket.soTimeout = 3_000
        val request = "GET ${uri.encodedPath} HTTP/1.1\r\nHost: ${uri.encodedAuthority}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
        socket.getInputStream().readBytes().toString(Charsets.UTF_8)
    }
}
