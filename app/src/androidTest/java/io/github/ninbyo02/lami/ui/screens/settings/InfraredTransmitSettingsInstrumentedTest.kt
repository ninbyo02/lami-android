package io.github.ninbyo02.lami.ui.screens.settings

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.Choreographer
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.infrared.InfraredTransmitSettings
import io.github.ninbyo02.lami.infrared.InfraredTransmitSource
import io.github.ninbyo02.lami.infrared.normalizeRemoEndpoint
import io.github.ninbyo02.remotest.RemoLocalDiagnostic
import io.github.ninbyo02.remotest.RemoLocalDiagnosticStatus
import java.io.IOException
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** UI-only ports: no production preferences, network, transmitter, TV or microphone is reached. */
@RunWith(AndroidJUnit4::class)
class InfraredTransmitSettingsInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun phoneDefaultAndHostEditingNeverWriteUntilExplicitSave() {
        val f = Fixture()
        show(f)
        compose.onNodeWithTag(PHONE).assertIsSelected()
        assertFalse(exists(HOST))
        assertTrue(f.writes.isEmpty())
        assertTrue(f.probes.isEmpty())
        compose.onNodeWithTag(REMO).performScrollTo().performClick()
        compose.onNodeWithTag(HOST).performScrollTo().performTextInput("192.168.1.20:80")
        assertEquals(InfraredTransmitSettings(), f.saved)
        assertTrue(f.writes.isEmpty())
        assertTrue(f.probes.isEmpty())
        compose.onNodeWithTag(SAVE).performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil(3_000) { f.writes.size == 1 && statusContains("送信元を保存しました") }
        compose.onNodeWithTag(STATUS).assertTextContains("送信元を保存しました", substring = true)
        assertEquals(InfraredTransmitSource.NATURE_REMO, f.saved.source)
        assertEquals(normalizeRemoEndpoint("192.168.1.20:80").removeSuffix("/messages"), f.saved.remoHost)
        assertTrue(f.probes.isEmpty())
        compose.onNodeWithTag(SAVE).assertIsNotEnabled()
        screenshotSavedRemote()
    }

    @Test fun diagnosisReadsOnlyTheDraftAndPhoneSwitchPreservesTheSavedRemoteHost() {
        val original = InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO, "http://192.168.1.20")
        val f = Fixture(original)
        show(f)
        compose.onNodeWithTag(HOST).performScrollTo().performTextClearance()
        compose.onNodeWithTag(HOST).performTextInput("192.168.1.21")
        compose.onNodeWithTag(PROBE).performScrollTo().performClick()
        compose.waitUntil(3_000) { f.probes.size == 1 && exists(PROBE) && statusContains("Remoに接続できました") }
        compose.onNodeWithTag(STATUS).assertTextContains("Remoに接続できました", substring = true)
        assertEquals(listOf("192.168.1.21"), f.probes.toList())
        assertEquals(original, f.saved)
        assertTrue(f.writes.isEmpty())
        compose.onNodeWithTag(PHONE).performScrollTo().performClick()
        assertFalse(exists(HOST))
        compose.onNodeWithTag(SAVE).performScrollTo().performClick()
        compose.waitUntil(3_000) { f.writes.size == 1 && statusContains("送信元を保存しました") }
        assertEquals(original.copy(source = InfraredTransmitSource.PHONE), f.saved)
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        assertEquals(1, f.probes.size)
        assertEquals(1, f.writes.size)
    }

    @Test fun anUnsavedSourceAndAddressSurviveUiRestorationWithoutConnectionOrSave() {
        val f = Fixture()
        val restoration = StateRestorationTester(compose)
        restoration.setContent { Content(f) }
        awaitLoaded()
        compose.onNodeWithTag(REMO).performScrollTo().performClick()
        compose.onNodeWithTag(HOST).performScrollTo().performTextInput("192.168.1.22:8080")
        restoration.emulateSavedInstanceStateRestore()
        awaitLoaded()
        compose.onNodeWithTag(REMO).assertIsSelected()
        compose.onNodeWithTag(HOST).assertTextContains("192.168.1.22:8080", substring = true)
        assertEquals(InfraredTransmitSettings(), f.saved)
        assertTrue(f.writes.isEmpty())
        assertTrue(f.probes.isEmpty())
        compose.onNodeWithTag(SAVE).performScrollTo().assertIsEnabled()
    }

    @Test fun corruptSettingsCannotBeOverwrittenAndCancelledDiagnosisNeverPublishesLateSuccess() {
        val f = Fixture(InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO, "http://192.168.1.20"))
        f.corrupt = true
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        f.beforeProbe = { entered.countDown(); check(release.await(6, TimeUnit.SECONDS)) }
        try {
            show(f, expectFailure = true)
            compose.onNodeWithTag(SAVE).performScrollTo().assertIsNotEnabled()
            compose.onNodeWithTag(STATUS).assertTextContains("元の設定は保持", substring = true)
            assertTrue(f.writes.isEmpty())
            f.corrupt = false
            compose.onNodeWithTag(RELOAD).performScrollTo().performClick()
            awaitLoaded()
            compose.onNodeWithTag(PROBE).performScrollTo().performClick()
            compose.waitUntil(3_000) { entered.count == 0L }
            compose.onNodeWithTag(CANCEL).performScrollTo().performClick()
            compose.onNodeWithTag(STATUS).assertTextContains("中止しました", substring = true)
            compose.onNodeWithTag(CANCEL).assertIsNotEnabled()
            release.countDown()
            compose.waitUntil(3_000) { exists(PROBE) }
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitForIdle()
            compose.onNodeWithTag(STATUS).assertTextContains("接続確認を中止", substring = true)
            assertEquals(1, f.probes.size)
            assertTrue(f.writes.isEmpty())
        } finally { release.countDown() }
    }

    private fun show(f: Fixture, expectFailure: Boolean = false) {
        compose.setContent { Content(f) }
        if (expectFailure) compose.waitUntil(3_000) { exists(RELOAD) } else awaitLoaded()
    }

    @androidx.compose.runtime.Composable
    private fun Content(f: Fixture) {
        MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                InfraredTransmitSettingsSection(ports = f.ports)
            }
        }
    }

    private fun awaitLoaded() {
        compose.waitUntil(3_000) {
            runCatching { compose.onNodeWithTag(PHONE).assertIsEnabled(); true }.getOrDefault(false)
        }
    }
    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun statusContains(value: String): Boolean = runCatching {
        compose.onNodeWithTag(STATUS).assertTextContains(value, substring = true); true
    }.getOrDefault(false)

    /** Fake fixture only, full native window after selection, saved host and drawing have settled. */
    private fun screenshotSavedRemote() {
        compose.runOnUiThread {
            val focused = compose.activity.currentFocus
            (compose.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(focused?.windowToken ?: compose.activity.window.decorView.windowToken, 0)
            focused?.clearFocus()
        }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.onNodeWithTag(REMO).performScrollTo().assertIsSelected().assertIsDisplayed()
        compose.onNodeWithTag(HOST).assertIsDisplayed()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val drawn = CountDownLatch(1)
        instrumentation.runOnMainSync {
            Choreographer.getInstance().postFrameCallback {
                Choreographer.getInstance().postFrameCallback { drawn.countDown() }
            }
        }
        assertTrue("送信元設定の描画が完了しません。", drawn.await(2, TimeUnit.SECONDS))
        SystemClock.sleep(120)
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(instrumentation.targetContext.getExternalFilesDir(null), "infrared-transmit-settings-remo.png")
                .outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }

    private class Fixture(initial: InfraredTransmitSettings = InfraredTransmitSettings()) {
        @Volatile var saved = initial
        @Volatile var corrupt = false
        val loads = AtomicInteger()
        val writes = CopyOnWriteArrayList<InfraredTransmitSettings>()
        val probes = CopyOnWriteArrayList<String>()
        @Volatile var beforeProbe: () -> Unit = {}
        val ports = InfraredTransmitSettingsUiPorts(load = {
            loads.incrementAndGet()
            if (corrupt) throw IOException("fixture corrupt settings")
            saved
        }, save = { candidate ->
            writes.add(candidate)
            saved = candidate.copy(remoHost = if (candidate.remoHost.isEmpty()) "" else
                normalizeRemoEndpoint(candidate.remoHost).removeSuffix("/messages"))
        }, diagnose = { address ->
            probes.add(address)
            beforeProbe()
            RemoLocalDiagnostic(RemoLocalDiagnosticStatus.EMPTY_BUFFER,
                normalizeRemoEndpoint(address), 200, "Remoの受信バッファは空です。")
        })
    }

    companion object {
        private const val PHONE = "infrared-source-phone"
        private const val REMO = "infrared-source-remo"
        private const val HOST = "infrared-remo-host"
        private const val SAVE = "infrared-source-save"
        private const val PROBE = "infrared-remo-probe"
        private const val CANCEL = "infrared-remo-probe-cancel"
        private const val STATUS = "infrared-source-status"
        private const val RELOAD = "infrared-source-reload"
    }
}
