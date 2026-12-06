package io.github.ninbyo02.lami.skills.motion

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper

/** On-demand, approximately 50 Hz. No background service or extra sensor permission. */
class AndroidDeviceAccelerationSource(context: Context) : DeviceAccelerationSource {
    private val manager = context.applicationContext.getSystemService(SensorManager::class.java)
    private val sensor = manager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private var callback: ((AccelerationSample) -> Unit)? = null
    private val listener = object : SensorEventListener {
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        override fun onSensorChanged(event: SensorEvent) {
            if (event.values.size < 3 || event.values.take(3).any { !it.isFinite() }) return
            callback?.invoke(AccelerationSample(event.timestamp / 1_000_000,
                event.values[0].toDouble(), event.values[1].toDouble(), event.values[2].toDouble()))
        }
    }

    override fun start(onSample: (AccelerationSample) -> Unit): Boolean {
        close()
        val accelerometer = sensor ?: return false
        callback = onSample
        val registered = try { manager?.registerListener(listener, accelerometer, 20_000, Handler(Looper.getMainLooper())) == true }
        catch (_: RuntimeException) { false }
        if (!registered) close()
        return registered
    }

    override fun close() {
        callback = null
        manager?.unregisterListener(listener)
    }
}
