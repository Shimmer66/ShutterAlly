package dev.aicamera.app

import android.content.Context
import android.hardware.*
import android.os.SystemClock
import dev.aicamera.core.PhotoLevel

internal class CameraLevelMonitor(context: Context,private val rotation: () -> Int,private val changed: (Float?) -> Unit): SensorEventListener {
    private val manager=context.getSystemService(SensorManager::class.java)
    private val sensor=manager.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    val available get()=sensor!=null
    private val gravity=FloatArray(3)
    private var active=false;private var initialized=false;private var lastMs=0L
    fun start() {
        if(active || sensor==null) return
        initialized=false;lastMs=0
        active=manager.registerListener(this,sensor,SensorManager.SENSOR_DELAY_UI)
    }
    fun stop() { manager.unregisterListener(this);active=false;initialized=false;changed(null) }
    override fun onAccuracyChanged(sensor: Sensor?,accuracy: Int) {}
    override fun onSensorChanged(event: SensorEvent) {
        if(!active) return
        for(i in 0..2) gravity[i]=if(!initialized || sensor?.type==Sensor.TYPE_GRAVITY) event.values[i] else gravity[i]*.85f+event.values[i]*.15f
        initialized=true
        val now=SystemClock.elapsedRealtime()
        if(now-lastMs<50) return
        lastMs=now
        changed(PhotoLevel.degrees(gravity[0],gravity[1],gravity[2],rotation()))
    }
}
