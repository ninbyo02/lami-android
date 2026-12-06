package io.github.ninbyo02.lami.ui.screens.home

import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.skills.BundledAgentSkills
import io.github.ninbyo02.lami.skills.motion.AccelerationSample
import io.github.ninbyo02.lami.skills.motion.AndroidDeviceAccelerationSource
import io.github.ninbyo02.lami.skills.motion.analyzeDeviceMotion
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule

class DeviceMotionSensorInstrumentedTest {
    @get:Rule val activity = ActivityScenarioRule(ComponentActivity::class.java)
    @Test fun packagedSkillReceivesPhysicalAccelerationAndUnregisters() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals("device-motion", BundledAgentSkills(context).load("device-motion").name)
        val source = AndroidDeviceAccelerationSource(context)
        val samples = CopyOnWriteArrayList<AccelerationSample>()
        try {
            instrumentation.runOnMainSync { assertTrue("Physical accelerometer unavailable", source.start(samples::add)) }
            val deadline = SystemClock.elapsedRealtime() + 4_000
            while (samples.size < 60 && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(25)
            assertTrue("Insufficient physical events: ${samples.size}", samples.size >= 20)
            val reading = analyzeDeviceMotion(samples.toList(), SystemClock.elapsedRealtime())
            assertNotNull(reading)
            assertTrue(reading!!.rightEdgeDegrees.isFinite() && reading.topEdgeDegrees.isFinite())
            instrumentation.runOnMainSync { source.close() }
            val count = samples.size
            SystemClock.sleep(250)
            assertEquals("Events continued after unregister", count, samples.size)
        } finally { instrumentation.runOnMainSync { source.close() } }
    }
}
