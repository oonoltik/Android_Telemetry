package com.alex.android_telemetry.sensors.platform

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import com.alex.android_telemetry.sensors.api.ActivityRecognitionSource
import com.alex.android_telemetry.telemetry.domain.model.ActivitySample
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.datetime.Clock
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Pure-AOSP vehicle-motion classifier used by the OEM flavor.
 *
 * This is deliberately not presented as a generic replacement for Google's
 * human Activity Recognition API. DriveTelemetry's OEM device is fixed in a car,
 * so we classify only the context needed by existing runtime logic:
 * automotive / stationary / unknown.
 *
 * Evidence is fused locally from:
 *  - GNSS/network speed and displacement via LocationManager
 *  - accelerometer vibration/motion energy
 *  - gyroscope rotational energy
 *  - hysteresis over several 5-second windows
 *
 * Missing sensors/providers degrade to the remaining signals instead of crashing.
 */
class AndroidActivityRecognitionSource(
    context: Context,
    private val detectionIntervalMillis: Long = 5_000L,
) : ActivityRecognitionSource, SensorEventListener {

    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val locationManager = appContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private val mutableSamples = MutableSharedFlow<ActivitySample>(extraBufferCapacity = 64)
    override val samples: Flow<ActivitySample> = mutableSamples.asSharedFlow()

    private val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gyroscope = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    @Volatile
    private var started = false
    private var workerThread: HandlerThread? = null
    private var handler: Handler? = null

    private var lastLocation: Location? = null
    private var previousLocation: Location? = null
    private var lastLocationElapsedMs: Long? = null
    private var lastGpsElapsedMs: Long? = null

    // Exponential moving averages, updated on the worker looper.
    private var accelDynamicGEma = 0.0
    private var gyroRadEma = 0.0
    private var hasAccelSamples = false
    private var hasGyroSamples = false

    private val classifier = AospVehicleMotionClassifier(
        automotiveWindowsToEnter = AUTOMOTIVE_WINDOWS_TO_ENTER,
        stationaryWindowsToEnter = STATIONARY_WINDOWS_TO_ENTER,
        automotiveHoldAfterEvidenceMs = AUTOMOTIVE_HOLD_AFTER_EVIDENCE_MS,
    )

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val nowElapsedMs = SystemClock.elapsedRealtime()

            if (location.provider == LocationManager.GPS_PROVIDER) {
                lastGpsElapsedMs = nowElapsedMs
            } else {
                val lastGps = lastGpsElapsedMs
                if (lastGps != null && nowElapsedMs - lastGps <= GPS_FRESH_WINDOW_MS) {
                    return
                }
            }

            previousLocation = lastLocation
            lastLocation = Location(location)
            lastLocationElapsedMs = nowElapsedMs
        }

        @Deprecated("Deprecated in Android API; retained for minSdk compatibility")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
    }

    @SuppressLint("MissingPermission")
    override suspend fun start() {
        if (started) return

        val thread = HandlerThread("TelemetryAospActivity").also { it.start() }
        val localHandler = Handler(thread.looper)
        workerThread = thread
        handler = localHandler

        accelerometer?.let {
            sensorManager.registerListener(
                this,
                it,
                SensorManager.SENSOR_DELAY_GAME,
                localHandler,
            )
        } ?: Log.w(TAG, "accelerometer unavailable; falling back to location/gyro")

        gyroscope?.let {
            sensorManager.registerListener(
                this,
                it,
                SensorManager.SENSOR_DELAY_GAME,
                localHandler,
            )
        } ?: Log.w(TAG, "gyroscope unavailable; falling back to location/accelerometer")

        var providerCount = 0
        providerCount += registerLocationProviderIfPresent(LocationManager.GPS_PROVIDER, thread)
        providerCount += registerLocationProviderIfPresent(LocationManager.NETWORK_PROVIDER, thread)
        if (providerCount == 0) {
            Log.w(TAG, "no location provider available; classifier will use IMU only")
        }

        started = true
        localHandler.post(classifyRunnable)
        Log.d(TAG, "started; accel=${accelerometer != null} gyro=${gyroscope != null} providers=$providerCount")
    }

    override suspend fun stop() {
        if (!started && workerThread == null) return

        started = false
        handler?.removeCallbacksAndMessages(null)
        sensorManager.unregisterListener(this)
        runCatching { locationManager.removeUpdates(locationListener) }
        workerThread?.quitSafely()

        workerThread = null
        handler = null
        resetState()
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                val x = event.values[0].toDouble()
                val y = event.values[1].toDouble()
                val z = event.values[2].toDouble()
                val magnitude = sqrt(x * x + y * y + z * z)
                val dynamicG = abs(magnitude - SensorManager.GRAVITY_EARTH) / SensorManager.GRAVITY_EARTH
                accelDynamicGEma = ema(accelDynamicGEma, dynamicG, IMU_EMA_ALPHA)
                hasAccelSamples = true
            }

            Sensor.TYPE_GYROSCOPE -> {
                val x = event.values[0].toDouble()
                val y = event.values[1].toDouble()
                val z = event.values[2].toDouble()
                val magnitude = sqrt(x * x + y * y + z * z)
                gyroRadEma = ema(gyroRadEma, magnitude, IMU_EMA_ALPHA)
                hasGyroSamples = true
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private val classifyRunnable = object : Runnable {
        override fun run() {
            if (!started) return
            classifyAndEmit()
            handler?.postDelayed(this, detectionIntervalMillis)
        }
    }

    private fun classifyAndEmit() {
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val evidence = buildEvidence(nowElapsedMs)
        val result = classifier.update(evidence, nowElapsedMs)

        mutableSamples.tryEmit(
            ActivitySample(
                timestamp = Clock.System.now(),
                dominant = result.activity,
                confidence = result.confidence,
            )
        )

        // Slowly forget old vibration so a parked device converges to stationary.
        accelDynamicGEma *= 0.85
        gyroRadEma *= 0.85
    }

    private fun buildEvidence(nowElapsedMs: Long): AospVehicleMotionClassifier.MotionEvidence {
        val locationAgeMs = lastLocationElapsedMs?.let { nowElapsedMs - it }
        val locationFresh = locationAgeMs != null && locationAgeMs in 0..LOCATION_FRESH_MS
        val current = lastLocation
        val previous = previousLocation

        val reportedSpeedMps = if (locationFresh && current?.hasSpeed() == true) {
            current.speed.toDouble().coerceAtLeast(0.0)
        } else null

        val derivedSpeedMps = if (locationFresh && current != null && previous != null) {
            val dtSec = (current.elapsedRealtimeNanos - previous.elapsedRealtimeNanos) / 1_000_000_000.0
            if (dtSec in 0.5..30.0) current.distanceTo(previous) / dtSec else null
        } else null

        val effectiveSpeedMps = listOfNotNull(reportedSpeedMps, derivedSpeedMps).maxOrNull()
        val displacementM = if (current != null && previous != null) current.distanceTo(previous).toDouble() else null
        val accuracyM = if (current?.hasAccuracy() == true) current.accuracy.toDouble() else null

        val imuMoving =
            (hasAccelSamples && accelDynamicGEma >= ACCEL_MOVING_G) ||
                (hasGyroSamples && gyroRadEma >= GYRO_MOVING_RAD_S)

        val imuQuiet =
            (!hasAccelSamples || accelDynamicGEma <= ACCEL_QUIET_G) &&
                (!hasGyroSamples || gyroRadEma <= GYRO_QUIET_RAD_S)

        val motionAccuracyAcceptable = accuracyM == null || accuracyM <= MAX_MOTION_ACCURACY_M
        val strongLocationMotion =
            motionAccuracyAcceptable &&
                effectiveSpeedMps != null &&
                effectiveSpeedMps >= STRONG_AUTOMOTIVE_SPEED_MPS
        val moderateLocationMotion =
            motionAccuracyAcceptable &&
                effectiveSpeedMps != null &&
                effectiveSpeedMps >= MODERATE_AUTOMOTIVE_SPEED_MPS &&
                (displacementM ?: 0.0) >= MODERATE_DISPLACEMENT_M

        val locationStationary = when {
            !locationFresh -> false
            effectiveSpeedMps != null && effectiveSpeedMps > STATIONARY_SPEED_MPS -> false
            displacementM != null && displacementM > STATIONARY_DISPLACEMENT_M -> false
            accuracyM != null && accuracyM > MAX_STATIONARY_ACCURACY_M -> false
            else -> true
        }

        return AospVehicleMotionClassifier.MotionEvidence(
            strongAutomotive = strongLocationMotion || (!locationFresh && imuMoving),
            moderateAutomotive = moderateLocationMotion && (imuMoving || !hasAnyImu()),
            stationary = (locationStationary && imuQuiet) || (!locationFresh && hasAnyImu() && imuQuiet),
            hasLocation = locationFresh,
            hasImu = hasAnyImu(),
        )
    }

    @SuppressLint("MissingPermission")
    private fun registerLocationProviderIfPresent(provider: String, thread: HandlerThread): Int {
        if (!locationManager.allProviders.contains(provider)) return 0
        return try {
            locationManager.requestLocationUpdates(
                provider,
                LOCATION_UPDATE_INTERVAL_MS,
                0f,
                locationListener,
                thread.looper,
            )
            1
        } catch (security: SecurityException) {
            Log.e(TAG, "location permission missing for activity classifier", security)
            0
        } catch (t: Throwable) {
            Log.e(TAG, "failed to register provider=$provider", t)
            0
        }
    }

    private fun hasAnyImu(): Boolean = hasAccelSamples || hasGyroSamples

    private fun resetState() {
        lastLocation = null
        previousLocation = null
        lastLocationElapsedMs = null
        lastGpsElapsedMs = null
        accelDynamicGEma = 0.0
        gyroRadEma = 0.0
        hasAccelSamples = false
        hasGyroSamples = false
        classifier.reset()
    }

    private fun ema(previous: Double, value: Double, alpha: Double): Double {
        return if (previous == 0.0) value else previous * (1.0 - alpha) + value * alpha
    }

    private companion object {
        const val TAG = "TelemetryAospActivity"

        const val LOCATION_UPDATE_INTERVAL_MS = 1_000L
        const val LOCATION_FRESH_MS = 15_000L
        const val GPS_FRESH_WINDOW_MS = 10_000L

        // Vehicle-motion thresholds. These are intentionally conservative and
        // protected by multi-window hysteresis; they are not single-speed rules.
        const val STRONG_AUTOMOTIVE_SPEED_MPS = 3.0          // 10.8 km/h
        const val MODERATE_AUTOMOTIVE_SPEED_MPS = 1.5        // 5.4 km/h
        const val MODERATE_DISPLACEMENT_M = 6.0
        const val STATIONARY_SPEED_MPS = 0.7                 // 2.5 km/h
        const val STATIONARY_DISPLACEMENT_M = 5.0
        const val MAX_STATIONARY_ACCURACY_M = 35.0
        const val MAX_MOTION_ACCURACY_M = 60.0

        const val ACCEL_MOVING_G = 0.035
        const val ACCEL_QUIET_G = 0.018
        const val GYRO_MOVING_RAD_S = 0.045
        const val GYRO_QUIET_RAD_S = 0.020
        const val IMU_EMA_ALPHA = 0.08

        const val AUTOMOTIVE_WINDOWS_TO_ENTER = 2
        const val STATIONARY_WINDOWS_TO_ENTER = 3
        const val AUTOMOTIVE_HOLD_AFTER_EVIDENCE_MS = 30_000L
    }
}
