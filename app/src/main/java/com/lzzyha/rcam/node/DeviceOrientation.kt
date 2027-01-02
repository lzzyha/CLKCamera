package com.lzzyha.rcam.node

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.OrientationEventListener
import android.view.Surface

/**
 * Device orientation from the sensors, deliberately independent of the display rotation so a
 * rotation-locked screen still produces upright photos and videos (like an iPhone).
 *
 * When the device lies flat (on a desk, on a stand), the accelerometer cannot tell which way is
 * "up" and the angle jumps around; in that case [reliable] is false and callers should fall back
 * to the display rotation instead of guessing.
 */
class DeviceOrientation(context: Context) : OrientationEventListener(context), SensorEventListener {

    @Volatile
    var sensorDegrees: Int = ORIENTATION_UNKNOWN
        private set

    /** One of [OrientationMath.ROT_0], [OrientationMath.ROT_90], ... */
    @Volatile
    var rotation: Int = OrientationMath.ROT_0
        private set

    /** False while the device is nearly horizontal, where the roll angle is meaningless. */
    @Volatile
    var reliable: Boolean = true
        private set

    /**
     * Last reported state: (rotation, reliable). Fires on the sensor thread once the first
     * orientation reading arrives and on every change, so the UI can rotate its glyphs.
     */
    var onChanged: ((rotation: Int, reliable: Boolean) -> Unit)? = null

    private var hasReading = false

    private fun notifyChanged() {
        onChanged?.invoke(rotation, reliable)
    }

    private val available: Boolean = canDetectOrientation()
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private var gravityZ = 0f
    private var gravityLen = 9.8f

    override fun onOrientationChanged(orientation: Int) {
        if (orientation == ORIENTATION_UNKNOWN) return
        sensorDegrees = orientation
        val next = OrientationMath.rotationFor(orientation)
        if (next != rotation || !hasReading) {
            rotation = next
            hasReading = true
            android.util.Log.i("RCam-Camera", "orientation: sensor=$orientation -> rotation=$next")
            notifyChanged()
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        // Low-pass so a tap does not flip the flag, then check how much gravity points at the
        // screen normal: |z| close to g means the device is lying flat.
        gravityZ += (z - gravityZ) * 0.15f
        val len = kotlin.math.sqrt(x * x + y * y + z * z)
        if (len > 1f) gravityLen += (len - gravityLen) * 0.15f
        val flat = kotlin.math.abs(gravityZ) / gravityLen > 0.82f
        if (reliable == flat) {
            reliable = !flat
            android.util.Log.i("RCam-Camera", "orientation reliable=$reliable (z=$gravityZ)")
            if (hasReading) notifyChanged()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    fun startTracking() {
        if (available) runCatching { enable() }
        runCatching {
            sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { accel ->
                sensorManager.registerListener(this, accel, SensorManager.SENSOR_DELAY_NORMAL)
            }
        }
    }

    fun stopTracking() {
        runCatching { disable() }
        runCatching { sensorManager?.unregisterListener(this) }
    }

    companion object {
        /** Surface rotation constant for an [OrientationMath] value. */
        fun surfaceRotation(rotation: Int): Int = when (rotation) {
            OrientationMath.ROT_90 -> Surface.ROTATION_90
            OrientationMath.ROT_180 -> Surface.ROTATION_180
            OrientationMath.ROT_270 -> Surface.ROTATION_270
            else -> Surface.ROTATION_0
        }
    }
}
