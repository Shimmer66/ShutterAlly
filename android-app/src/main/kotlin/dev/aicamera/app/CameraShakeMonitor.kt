package dev.aicamera.app

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager

/** Independent evidence of camera motion. Image-only movement can still be detected without a gyro. */
internal class CameraShakeMonitor(context: Context) : SensorEventListener {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val gyro = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private var running = false
    private var lastMotionMs = Long.MIN_VALUE

    fun enable(enabled: Boolean) {
        if (enabled == running) return
        if (enabled && gyro != null) {
            running = manager.registerListener(this, gyro, SensorManager.SENSOR_DELAY_UI)
        } else {
            manager.unregisterListener(this)
            lastMotionMs = Long.MIN_VALUE
            running = false
        }
    }

    fun moving(nowMs: Long) = running && lastMotionMs >= nowMs - 350 && lastMotionMs <= nowMs

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    override fun onSensorChanged(event: SensorEvent) {
        if (!running) return
        val (x, y, z) = event.values
        if (x*x + y*y + z*z >= .27f * .27f) lastMotionMs = event.timestamp / 1_000_000
    }
}
