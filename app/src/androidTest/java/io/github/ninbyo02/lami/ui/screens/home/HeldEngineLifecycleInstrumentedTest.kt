package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.ai.edge.litertlm.Engine
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HeldEngineLifecycleInstrumentedTest {
    @Test
    fun recreationKeepsGpuEngineAndFinishingActivityReleasesIt() = runBlocking {
        val modelPath = InstrumentationRegistry.getArguments().getString("heldGpuModel")
        assumeTrue("Native GPU verification requires -e heldGpuModel <path>", modelPath != null)
        val model = File(requireNotNull(modelPath))
        assertTrue("GPU model is unreadable: $model", model.canRead())
        val context = ApplicationProvider.getApplicationContext<Context>()
        val holder = LocalInferenceEngineHolder.getInstance(context)

        try {
            val engine = ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                var original: MainActivity? = null
                scenario.onActivity { original = it }
                val held = withContext(Dispatchers.IO) {
                    holder.acquire(
                        engineKey = HeldEngineKey(model.absolutePath, "gpu", context.cacheDir.absolutePath),
                        preferredBackendDryRunSetting = PreferredBackendDryRunSetting.GPU,
                    )
                }
                val gpu = held.engineInstance as Engine
                assertTrue(gpu.isInitialized())
                assertEquals("GPU", holder.getDevDiagnosticSnapshot().lastHeldEngineCreateAppliedPreferredBackend)

                scenario.recreate()
                scenario.onActivity { replacement -> assertNotSame(original, replacement) }
                delay(3_500L)
                val foreground = holder.getDevDiagnosticSnapshot()
                assertTrue(foreground.appInForeground)
                assertEquals(held.hashCode(), foreground.heldEngineHash)
                assertTrue(gpu.isInitialized())
                gpu
            }

            withTimeout(12_000L) {
                while (holder.getDevDiagnosticSnapshot().appInForeground) delay(100L)
            }
            val background = holder.getDevDiagnosticSnapshot()
            assertNull(background.heldEngineHash)
            assertFalse(engine.isInitialized())
            assertEquals("app-backgrounded", background.heldEngineDestroyReason)
            assertEquals(1, background.heldEngineLifecycleHistory.split('|').count {
                it.startsWith("holder_closed@") && ":reason=app-backgrounded:" in it
            })
        } finally {
            holder.clear(reason = "held-engine-lifecycle-test-finished")
        }
    }
}
