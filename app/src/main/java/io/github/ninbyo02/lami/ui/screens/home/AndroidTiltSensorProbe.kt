package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.atan2
import kotlin.math.sqrt

internal data class TiltSensorReading(
    val available: Boolean,
    val count: Int = 0,
    val roll: Double? = null,
    val pitch: Double? = null,
    val error: String? = null,
    val receivedAtMs: Long = 0,
)

/** The dialog owns this subscription. It stops when LAMI leaves the foreground. */
internal class AndroidTiltSensorProbe(context: Context) : AutoCloseable {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val sensor = listOf(Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR,
        Sensor.TYPE_GRAVITY, Sensor.TYPE_ACCELEROMETER).firstNotNullOfOrNull { manager?.getDefaultSensor(it) }
    private var callback: ((TiltSensorReading) -> Unit)? = null
    private var count = 0
    private var publishedAt = 0L
    private val listener = object : SensorEventListener {
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        override fun onSensorChanged(event: SensorEvent) {
            if (callback == null || event.values.size < 3 || event.values.take(3).any { !it.isFinite() }) return
            val angles = if (event.sensor.type == Sensor.TYPE_GAME_ROTATION_VECTOR || event.sensor.type == Sensor.TYPE_ROTATION_VECTOR) {
                if (event.values.size > 3 && !event.values[3].isFinite()) return
                val matrix = FloatArray(9)
                SensorManager.getRotationMatrixFromVector(matrix, event.values)
                val orientation = SensorManager.getOrientation(matrix, FloatArray(3))
                Math.toDegrees(orientation[2].toDouble()) to Math.toDegrees(orientation[1].toDouble())
            } else {
                val (x, y, z) = event.values.take(3).map(Float::toDouble)
                if (sqrt(x * x + y * y + z * z) < 0.1) return
                Math.toDegrees(atan2(-x, sqrt(y * y + z * z))) to Math.toDegrees(atan2(y, sqrt(x * x + z * z)))
            }
            if (!angles.first.isFinite() || !angles.second.isFinite()) return
            count++
            val now = SystemClock.elapsedRealtime()
            if (count == 1 || now - publishedAt >= 100) {
                publishedAt = now
                callback?.invoke(TiltSensorReading(true, count, angles.first, angles.second, receivedAtMs = now))
            }
        }
    }

    fun start(onReading: (TiltSensorReading) -> Unit) {
        close()
        callback = onReading
        count = 0
        publishedAt = 0
        if (sensor == null || manager == null) {
            onReading(TiltSensorReading(false, error = "この端末では傾きセンサーを利用できません。"))
            return
        }
        onReading(TiltSensorReading(true))
        val started = runCatching { manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME) }.getOrDefault(false)
        if (!started) onReading(TiltSensorReading(true, error = "センサーの測定を開始できませんでした。"))
    }

    override fun close() {
        callback = null
        manager?.unregisterListener(listener)
    }
}
