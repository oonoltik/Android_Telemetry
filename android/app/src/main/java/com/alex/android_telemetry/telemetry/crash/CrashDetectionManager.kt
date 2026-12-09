package com.alex.android_telemetry.telemetry.crash

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.util.Log
import kotlin.math.sqrt

class CrashDetectionManager(
    context: Context,
) : SensorEventListener {
    private val appContext = context.applicationContext

    private val sensorManager =
        appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    private val linearAccelerationSensor =
        sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)

    private val accelerometerSensor =
        sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private val sensor =
        linearAccelerationSensor ?: accelerometerSensor

    private val crashThresholdG: Double = 4.0

    private val localCooldownMs: Long =
        20_000L

    private var lastCrashAtElapsedMs: Long? = null
    private var registeredAtElapsedMs: Long = 0L

    private var listener: ((CrashEvent) -> Unit)? = null

    private val accelerationFilter = CrashAccelerationFilter()

    fun start(
        onCrashDetected: (CrashEvent) -> Unit,
    ) {
        val alreadyRegistered = listener != null
        listener = onCrashDetected
        if (alreadyRegistered) return
        accelerationFilter.reset()
        registeredAtElapsedMs = SystemClock.elapsedRealtime()
        sensor?.let {
            sensorManager.registerListener(
                this,
                it,
                SensorManager.SENSOR_DELAY_GAME,
            )
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        listener = null
        accelerationFilter.reset()
    }

    override fun onSensorChanged(
        event: SensorEvent,
    ) {
        if (listener == null || event.values.size < 3) return
        val elapsed = SystemClock.elapsedRealtime()
        val linear = event.sensor.type == Sensor.TYPE_LINEAR_ACCELERATION
        val gForce = accelerationFilter.sample(event.values[0], event.values[1], event.values[2], linear) ?: return
        // Keep the gravity filter current even during cooldown. Monotonic time avoids wall-clock jumps.
        if (lastCrashAtElapsedMs?.let { elapsed - it < localCooldownMs } == true) return
        if (gForce > crashThresholdG) {
            lastCrashAtElapsedMs = elapsed
            val source = if (linear) "linear_acceleration" else "accelerometer"
            Log.d("CrashDetection", "Impact candidate sensor=$source g=$gForce msSinceRegistration=${elapsed - registeredAtElapsedMs}")
            listener?.invoke(CrashEvent(detectedAtMs = System.currentTimeMillis(), gForce = gForce, source = source))
        }
    }

    override fun onAccuracyChanged(
        sensor: Sensor?,
        accuracy: Int,
    ) = Unit

}

/** A pure filter: initialize gravity from the first raw sample, not from zero. */
internal class CrashAccelerationFilter {
    private val gravity = FloatArray(3)
    private var initialized = false
    fun reset() { initialized = false; gravity.fill(0f) }
    fun sample(x: Float, y: Float, z: Float, linear: Boolean): Double? {
        if (!x.isFinite() || !y.isFinite() || !z.isFinite()) return null
        if (linear) return magnitude(x, y, z)
        if (!initialized) {
            gravity[0] = x; gravity[1] = y; gravity[2] = z
            initialized = true
            return null
        }
        val alpha = 0.8f
        gravity[0] = alpha * gravity[0] + (1f - alpha) * x
        gravity[1] = alpha * gravity[1] + (1f - alpha) * y
        gravity[2] = alpha * gravity[2] + (1f - alpha) * z
        return magnitude(x - gravity[0], y - gravity[1], z - gravity[2])
    }
    private fun magnitude(x: Float, y: Float, z: Float): Double =
        sqrt(x.toDouble() * x + y.toDouble() * y + z.toDouble() * z) / 9.80665
}
