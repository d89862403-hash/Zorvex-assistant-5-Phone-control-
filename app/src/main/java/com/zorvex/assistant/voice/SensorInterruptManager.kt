package com.zorvex.assistant.voice

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager

class SensorInterruptManager(
    context: Context,
    private val onWaveDetected: () -> Unit
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val proximitySensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_PROXIMITY)

    @Volatile
    private var enabled = false

    private var wasNear = false
    private var lastTriggerMs = 0L

    fun isAvailable(): Boolean = proximitySensor != null

    fun isEnabled(): Boolean = enabled && proximitySensor != null

    fun getSensorName(): String = proximitySensor?.name ?: "None"

    fun setEnabled(enable: Boolean): Pair<Boolean, String> {
        if (proximitySensor == null) {
            enabled = false
            return false to "No proximity sensor hardware available on this device for Wave to Interrupt."
        }
        if (enable && !enabled) {
            val registered = sensorManager?.registerListener(
                this,
                proximitySensor,
                SensorManager.SENSOR_DELAY_NORMAL
            ) ?: false
            if (!registered) {
                enabled = false
                return false to "Failed to register proximity sensor listener."
            }
            enabled = true
            wasNear = false
            return true to "Wave to Interrupt active via proximity sensor (${proximitySensor.name})."
        } else if (!enable && enabled) {
            sensorManager?.unregisterListener(this)
            enabled = false
            wasNear = false
            return true to "Wave to Interrupt disabled."
        }
        return true to if (enabled) "Wave to Interrupt active." else "Wave to Interrupt disabled."
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!enabled || event?.sensor?.type != Sensor.TYPE_PROXIMITY) return
        val maxRange = proximitySensor?.maximumRange ?: 5f
        val nearThreshold = minOf(maxRange, 5f)
        val distance = event.values.firstOrNull() ?: return
        val isNear = distance < nearThreshold
        val now = System.currentTimeMillis()
        if (isNear && !wasNear && now - lastTriggerMs > 1200L) {
            lastTriggerMs = now
            onWaveDetected()
        }
        wasNear = isNear
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    fun release() {
        if (enabled) {
            sensorManager?.unregisterListener(this)
            enabled = false
            wasNear = false
        }
    }
}
