package io.github.ninbyo02.lami.ui.screens.home

import android.os.Bundle
import android.os.SystemClock
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Sensor access only: no catalog, HTTP, or infrared transmitter is constructed. */
@RunWith(AndroidJUnit4::class)
class LightingLuxMeterInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** Raw, bounded sensor observation; deliberately constructs no infrared or network clients. */
    @Test fun recordThirtySecondsOfLightAndMotionWithoutInfrared() {
        val durationMs = InstrumentationRegistry.getArguments().getString("lightingObservationMs")?.toLong()?.also {
            require(it in 30_000L..120_000L)
        } ?: 30_000L
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val thread = HandlerThread("lami-lux-observation").apply { start() }
        val lock = Any()
        val samples = JSONArray()
        val started = SystemClock.elapsedRealtime()
        var lightCount = 0
        val listener = object : SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            override fun onSensorChanged(event: SensorEvent) = synchronized(lock) {
                if (event.sensor.type == Sensor.TYPE_LIGHT) lightCount++
                samples.put(JSONObject().apply {
                    put("ms", SystemClock.elapsedRealtime() - started)
                    put("type", event.sensor.type)
                    put("values", JSONArray(event.values.take(if (event.sensor.type == Sensor.TYPE_LIGHT) 1 else 3)))
                })
                Unit
            }
        }
        val measuring = mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                if (measuring.value) LightingCalibrationDisplay()
                Text("照度を${durationMs / 1_000}秒間記録しています。照明操作は行いません。スマホを置いたままお待ちください。")
            }
        }
        compose.waitForIdle()
        try {
            for (type in listOf(Sensor.TYPE_LIGHT, Sensor.TYPE_ACCELEROMETER))
                assertTrue(manager.registerListener(listener, checkNotNull(manager.getDefaultSensor(type)),
                    SensorManager.SENSOR_DELAY_NORMAL, Handler(thread.looper)))
            compose.waitUntil(timeoutMillis = durationMs + 10_000) { SystemClock.elapsedRealtime() - started >= durationMs }
        } finally {
            manager.unregisterListener(listener); thread.quitSafely()
            synchronized(lock) {
                File(context.cacheDir, "lighting-raw-observation.json").writeText(JSONObject().apply {
                    put("infraredTransmitted", false); put("durationMs", SystemClock.elapsedRealtime() - started)
                    put("resolution", manager.getDefaultSensor(Sensor.TYPE_LIGHT)?.resolution)
                    put("samples", samples)
                }.toString())
            }
            compose.runOnUiThread { measuring.value = false }; compose.waitForIdle()
        }
        assertTrue("No light events received", lightCount > 0)
    }

    @Test fun phoneLuxMeterCanReadAndReleaseSensorsAndRestoreTheDisplayWithoutInfrared() = runBlocking {
        val previousBrightness = compose.activity.window.attributes.screenBrightness
        val measuring = mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                if (measuring.value) LightingCalibrationDisplay()
                Text("照度センサーの読み取りを確認しています。照明操作は行いません。")
            }
        }
        compose.waitForIdle()
        val meter = AndroidLightingLuxMeter(InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            meter.prepare()
            val reading = meter.readStable()
            assertTrue(reading.lux.isFinite() && reading.lux >= 0)
            assertTrue(reading.noise.isFinite() && reading.noise >= 0)
            assertTrue(reading.resolution > 0)
            val started = SystemClock.elapsedRealtime()
            val second = meter.readStable()
            InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
                putString("lightingLuxMetadata", "lux=${second.lux}; noise=${second.noise}; resolution=${second.resolution}; secondReadMs=${SystemClock.elapsedRealtime() - started}")
            })
        } finally {
            meter.close(); meter.close()
            compose.runOnUiThread { measuring.value = false }
            compose.waitForIdle()
        }
        assertEquals(previousBrightness, compose.activity.window.attributes.screenBrightness)
    }
}
