package io.github.ninbyo02.lami.ui.screens.home

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.skills.motion.AccelerationSample
import io.github.ninbyo02.lami.skills.motion.DeviceAccelerationSource
import io.github.ninbyo02.lami.skills.motion.DeviceMotionRequest
import io.github.ninbyo02.lami.skills.motion.LEVEL_CENTER_ARRIVAL
import io.github.ninbyo02.lami.skills.motion.LEVEL_CENTER_HOLD
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Deterministic sensor input drives the real dialog/controller and voice dispatch on a device. */
class DeviceLevelCenterInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val source = QuietLevelSource()
    private var conversation: DeviceMotionConversation? = null

    @After fun close() {
        compose.runOnUiThread { conversation?.close(); source.close(); scope.cancel() }
    }

    @Test fun centerStaysQuietAndReadoutBoundsRemainFixedAcrossWaitingMotionAndReentry() {
        val spoken = CopyOnWriteArrayList<String>()
        val saved = CopyOnWriteArrayList<String>()
        lateinit var controller: DeviceMotionConversation
        compose.runOnUiThread {
            controller = DeviceMotionConversation(scope, { source }, DeviceMotionMessagePorts(
                user = { _, _ -> }, start = { _, _ -> 42 },
                finish = { _, text -> saved += text }, speak = { _, text, current ->
                    if (current()) { spoken += text; true } else false
                },
            ), { 0 }, { compose.activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) })
            conversation = controller
            controller.setLevelTolerance(0.5)
        }
        compose.setContent { MaterialTheme { DeviceMotionDialog(controller) } }
        compose.runOnUiThread { controller.submit(7, "水平を3秒ごとに教えて", DeviceMotionRequest.METER) }
        compose.onNodeWithTag("device-motion-guidance").assertTextEquals("測定中。端末を静止してください")
        captureLayout("home-level-layout-debug.png")
        assertPanelFitsWithoutScrolling()
        val tags = listOf("device-motion-level", "device-motion-angles", "device-motion-shake", "device-motion-guidance", "device-motion-intervals", "device-motion-stop")
        fun bounds() = tags.associateWith { compose.onNodeWithTag(it).fetchSemanticsNode().boundsInRoot }
        val initialBounds = bounds()
        compose.runOnUiThread { source.emitting = true }
        compose.waitUntil(6_000) { spoken.contains(LEVEL_CENTER_ARRIVAL) }
        assertEquals(LEVEL_CENTER_ARRIVAL, spoken.first())
        compose.onNodeWithTag("device-motion-level").assertIsDisplayed().assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "中心に安定しています"))
        compose.onNodeWithTag("device-motion-guidance").assertTextEquals(LEVEL_CENTER_HOLD)
        assertEquals("Waiting and centered layouts must have identical bounds", initialBounds, bounds())
        assertPanelFitsWithoutScrolling()
        compose.waitUntil(9_000) { (controller.pending?.elapsedSeconds ?: 0) >= 8 }
        assertEquals(1, spoken.count { it == LEVEL_CENTER_ARRIVAL })
        assertEquals("Maintaining the center must not produce repeated speech", 1, spoken.size)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(instrumentation.targetContext.getExternalFilesDir(null), "home-level-center.png")
                .outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { image.recycle() }

        compose.runOnUiThread { source.x = 0.06 }
        compose.waitUntil(3_000) { !controller.pending!!.centered }
        compose.onNodeWithTag("device-motion-level").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "傾きを調整中"))
        assertEquals("Longer direction text must not move the dial or controls", initialBounds, bounds())
        compose.runOnUiThread { source.shaking = true }
        compose.waitUntil(3_000) { controller.pending?.reading?.stability == io.github.ninbyo02.lami.skills.motion.DeviceStability.STRONG }
        compose.onNodeWithTag("device-motion-level").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "傾きを確認できません"))
        assertEquals("Unreliable readings must keep every reserved slot", initialBounds, bounds())
        assertPanelFitsWithoutScrolling()
        compose.runOnUiThread { source.shaking = false; source.x = 0.0 }
        compose.waitUntil(5_000) { spoken.count { it == LEVEL_CENTER_ARRIVAL } == 2 }
        compose.onNodeWithTag("device-motion-guidance").assertTextEquals(LEVEL_CENTER_HOLD)
        assertEquals(initialBounds, bounds())
        assertFalse(spoken.contains(LEVEL_CENTER_HOLD))
        compose.onNodeWithTag("device-motion-stop").performClick()
        compose.waitUntil(3_000) { saved.isNotEmpty() }
        val count = spoken.size
        val samples = source.samples
        SystemClock.sleep(250)
        assertEquals(count, spoken.size)
        assertEquals(samples, source.samples)
        compose.onNodeWithTag("device-motion-level").assertDoesNotExist()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun allContentFitsSmallPortraitAndLandscapeWindowsWithLargerText() {
        lateinit var controller: DeviceMotionConversation
        compose.runOnUiThread {
            source.emitting = true
            controller = DeviceMotionConversation(scope, { source }, DeviceMotionMessagePorts(
                user = { _, _ -> }, start = { _, _ -> 42 }, finish = { _, _ -> },
                speak = { _, _, current -> current() },
            ), { 0 }, { true })
            conversation = controller
            controller.submit(7, "水平器モード", DeviceMotionRequest.METER)
        }
        data class Window(val size: DpSize, val fontScale: Float)
        val windows = listOf(
            Window(DpSize(320.dp, 480.dp), 1.0f),
            Window(DpSize(320.dp, 560.dp), 1.6f),
            Window(DpSize(640.dp, 360.dp), 1.0f),
            Window(DpSize(640.dp, 360.dp), 1.6f),
        )
        var window by mutableStateOf(windows.first())
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(window.size)) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(window.fontScale)) {
                    MaterialTheme { DeviceMotionPanel(controller, Modifier.fillMaxSize()) }
                }
            }
        }
        windows.forEach { next ->
            compose.runOnUiThread { window = next }
            compose.waitForIdle()
            assertPanelFitsWithoutScrolling()
            compose.onNodeWithTag("device-motion-interval-10").performClick()
            compose.onNodeWithTag("device-motion-tolerance-0.5").performClick()
            assertEquals(10, controller.meterOptions.speechIntervalSeconds)
            assertEquals(0.5, controller.meterOptions.toleranceDegrees, 0.0)
            assertPanelFitsWithoutScrolling()
        }
        compose.onNodeWithTag("device-motion-stop").performClick()
    }

    private fun assertPanelFitsWithoutScrolling() {
        val tags = listOf("device-motion-level", "device-motion-roll", "device-motion-pitch", "device-motion-shake",
            "device-motion-guidance", "device-motion-hint", "device-motion-stop") +
            listOf(3, 5, 10).map { "device-motion-interval-$it" } +
            listOf(0.5, 1.0, 2.0).map { "device-motion-tolerance-$it" }
        val card = compose.onNodeWithTag("device-motion-card").getUnclippedBoundsInRoot()
        tags.forEach { tag ->
            val item = compose.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed()
            val full = item.getUnclippedBoundsInRoot()
            val visible = item.getBoundsInRoot()
            assertTrue("$tag extends outside the card: $full in $card",
                full.left.value >= card.left.value - 0.5f && full.top.value >= card.top.value - 0.5f &&
                    full.right.value <= card.right.value + 0.5f && full.bottom.value <= card.bottom.value + 0.5f)
            assertEquals("$tag is horizontally clipped", full.right.value - full.left.value, visible.right.value - visible.left.value, 0.5f)
            assertEquals("$tag is vertically clipped", full.bottom.value - full.top.value, visible.bottom.value - visible.top.value, 0.5f)
        }
        val inCard = hasAnyAncestor(hasTestTag("device-motion-card"))
        compose.onAllNodes(inCard.and(hasScrollAction()), useUnmergedTree = true).assertCountEquals(0)
        val texts = compose.onAllNodes(inCard.and(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult)), useUnmergedTree = true)
        repeat(texts.fetchSemanticsNodes().size) { index ->
            texts[index].performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action ->
                val layouts = mutableListOf<TextLayoutResult>()
                assertTrue(action(layouts))
                layouts.forEach { layout ->
                    // Compose may retain a wider paragraph box than the actual glyphs.
                    // Check rendered lines and visible character coverage, rather than that empty box.
                    repeat(layout.lineCount) { line ->
                        assertTrue("Text extends left: ${layout.layoutInput.text}", layout.getLineLeft(line) >= -1f)
                        assertTrue("Text extends right: ${layout.layoutInput.text}", layout.getLineRight(line) <= layout.size.width + 1f)
                        assertTrue("Text extends below: ${layout.layoutInput.text}; bottom=${layout.getLineBottom(line)}, size=${layout.size}", layout.getLineBottom(line) <= layout.size.height + 1f)
                        assertFalse("Text is ellipsized: ${layout.layoutInput.text}", layout.isLineEllipsized(line))
                    }
                    assertEquals("Characters are hidden: ${layout.layoutInput.text}", layout.layoutInput.text.text.trimEnd().length,
                        layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
                }
            }
        }
    }

    private fun captureLayout(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(instrumentation.targetContext.getExternalFilesDir(null), name).outputStream()
                .use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }

    private class QuietLevelSource : DeviceAccelerationSource {
        private val handler = Handler(Looper.getMainLooper())
        private var callback: ((AccelerationSample) -> Unit)? = null
        var x = 0.0
        var emitting = false
        var shaking = false
        @Volatile var samples = 0
            private set
        private val tick = object : Runnable {
            override fun run() {
                val receiver = callback ?: return
                if (emitting) {
                    val currentX = if (shaking) { if (samples % 2 == 0) 2.0 else -2.0 } else x
                    receiver(AccelerationSample(SystemClock.elapsedRealtime(), currentX, 0.0, 9.81))
                    samples++
                }
                handler.postDelayed(this, 20)
            }
        }
        override fun start(onSample: (AccelerationSample) -> Unit): Boolean {
            close(); callback = onSample; handler.post(tick); return true
        }
        override fun close() { callback = null; handler.removeCallbacks(tick) }
    }
}
