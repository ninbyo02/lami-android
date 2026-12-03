package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt
import kotlinx.coroutines.delay

/** Foreground-only, on-change ALS readings. No camera, microphone, network, or new permissions. */
internal class AndroidLightingLuxMeter(context: Context) : LightingLuxMeter, LightingCalibrationTrace {
    private val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        ?: throw LightingAutoCalibrationException("照度センサーを利用できません。")
    private val light = manager.getDefaultSensor(Sensor.TYPE_LIGHT)
        ?: throw LightingAutoCalibrationException("このスマホには照度センサーがありません。手動の％設定をご利用ください。")
    private val acceleration = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        ?: throw LightingAutoCalibrationException("スマホの静止状態を確認するセンサーを利用できません。")
    private val thread = HandlerThread("lami-lighting-lux").apply { start() }
    private val closed = AtomicBoolean()
    private val lock = Any()
    private val luxEvents = ArrayDeque<Pair<Long, Double>>()
    private val motionEvents = ArrayDeque<Pair<Long, DoubleArray>>()
    private var reference: DoubleArray? = null
    private var fault = false
    private var lastReading: LightingLuxReading? = null
    private var lastReadingEventMs = -1L
    private val trace = AndroidLightingCalibrationTrace(context.noBackupFilesDir)
    private val listener = object : SensorEventListener {
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        override fun onSensorChanged(event: SensorEvent) = synchronized(lock) {
            val now = SystemClock.elapsedRealtime()
            when (event.sensor.type) {
                Sensor.TYPE_LIGHT -> {
                    val lux = event.values.firstOrNull()?.toDouble()
                    if (lux == null || !lux.isFinite() || lux !in 0.0..200_000.0) fault = true
                    else luxEvents.addLast(now to lux)
                }
                Sensor.TYPE_ACCELEROMETER -> if (event.values.size >= 3 && event.values.take(3).all { it.isFinite() }) {
                    motionEvents.addLast(now to DoubleArray(3) { event.values[it].toDouble() })
                }
            }
            // Keep one earlier lux event: an unchanged on-change sensor legitimately sends no new event.
            while (luxEvents.size > 1 && luxEvents.elementAt(1).first < now - 4_000) luxEvents.removeFirst()
            while (motionEvents.isNotEmpty() && motionEvents.first.first < now - 2_000) motionEvents.removeFirst()
        }
    }

    init {
        val handler = Handler(thread.looper)
        try {
            if (!manager.registerListener(listener, light, SensorManager.SENSOR_DELAY_NORMAL, handler) ||
                !manager.registerListener(listener, acceleration, SensorManager.SENSOR_DELAY_NORMAL, handler))
                throw LightingAutoCalibrationException("明るさの測定を開始できませんでした。")
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    override suspend fun prepare() { delay(5_000) }

    override suspend fun readStable(): LightingLuxReading {
        val started = SystemClock.elapsedRealtime()
        var lastWindow: LightingLuxWindow? = null
        var reportedSlowSettling = false
        delay(700)
        // The real ALS can still drift after six seconds following a dimming step.
        // Wait for the same strict plateau instead of sending again or accepting that drift as noise.
        while (SystemClock.elapsedRealtime() - started <= 12_000) {
            check(!closed.get()) { "Lux meter is closed" }
            val reading = synchronized(lock) {
                if (fault) throw LightingAutoCalibrationException("照度センサーの値を確認できません。")
                val now = SystemClock.elapsedRealtime()
                val latestLux = luxEvents.lastOrNull() ?: return@synchronized null
                if (now - started < lightingLuxSettlingDelayMs(lastReading, lastReadingEventMs, latestLux.second, latestLux.first)) return@synchronized null
                val motion = motionEvents.filter { it.first >= now - 800 }
                if (luxEvents.isEmpty() || motion.size < 2) return@synchronized null
                val vector = DoubleArray(3) { axis -> motion.map { it.second[axis] }.average() }
                val moving = motion.any { distance(it.second, vector) > 0.6 }
                if (moving) return@synchronized null
                reference?.let { baseline ->
                    val displacement = distance(vector, baseline)
                    if (displacement > 0.6) {
                        traceLightingCalibration(this, "sensor.motion", sampleMs = now - started,
                            detail = "baseline=${baseline.joinToString()}; current=${vector.joinToString()}; distance=$displacement")
                        throw LightingAutoCalibrationException("スマホが動きました。固定したまま自動登録をやり直してください。")
                    }
                }
                val window = lightingLuxWindow(luxEvents.toList(), now, light.resolution.toDouble().coerceAtLeast(0.01))
                    ?: return@synchronized null
                lastWindow = window
                if (!window.stable) return@synchronized null
                if (reference == null) reference = vector
                window.reading.also {
                    lastReading = it
                    lastReadingEventMs = latestLux.first
                }
            }
            if (reading != null) {
                traceLightingCalibration(this, "sensor.stable", reading = reading, sampleMs = SystemClock.elapsedRealtime() - started,
                    detail = lastWindow?.let { "spread=${it.spread}; drift=${it.drift}" })
                return reading
            }
            if (!reportedSlowSettling && SystemClock.elapsedRealtime() - started >= 6_000) {
                reportedSlowSettling = true
                traceLightingCalibration(this, "sensor.settling", reading = lastWindow?.reading,
                    sampleMs = SystemClock.elapsedRealtime() - started,
                    detail = lastWindow?.let { "spread=${it.spread}; drift=${it.drift}" })
            }
            delay(200)
        }
        traceLightingCalibration(this, "sensor.unsettled", reading = lastWindow?.reading, sampleMs = SystemClock.elapsedRealtime() - started,
            detail = lastWindow?.let { "spread=${it.spread}; drift=${it.drift}" })
        throw LightingAutoCalibrationException("照度の変動が収束せず、安定した測定値を取得できませんでした。測定した変動幅と経過時間を記録しました。")
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            try { manager.unregisterListener(listener) } finally { thread.quitSafely() }
        }
    }

    override fun record(event: LightingCalibrationEvent) = trace.record(event)

    private fun distance(a: DoubleArray, b: DoubleArray): Double = sqrt((0..2).sumOf { (a[it] - b[it]) * (a[it] - b[it]) })
}
