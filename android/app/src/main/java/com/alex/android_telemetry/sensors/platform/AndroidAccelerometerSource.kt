package com.alex.android_telemetry.sensors.platform

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.alex.android_telemetry.sensors.api.AccelerometerSource
import com.alex.android_telemetry.telemetry.domain.model.ImuSample
import com.alex.android_telemetry.telemetry.math.NumericSanitizer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import android.util.Log
class AndroidAccelerometerSource(
    private val sensorManager: SensorManager,
    private val timestampConverter: AndroidSensorTimestampConverter,
    private val samplingPeriodUs: Int = SensorManager.SENSOR_DELAY_GAME,
) : AccelerometerSource {

    companion object {
        private const val GRAVITY_MS2 = 9.80665
    }

    private val mutableSamples = MutableSharedFlow<ImuSample>(
        extraBufferCapacity = 128,
    )

    override val samples: Flow<ImuSample> = mutableSamples
        .asSharedFlow()
        .distinctUntilChanged()

    private var listener: SensorEventListener? = null

    private val rotationMatrix = FloatArray(9)
    private var validRotationAtNs: Long? = null

    override suspend fun start() {
        if (listener != null) return
        val linear = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        val rotation = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        val raw = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        validRotationAtNs = null
        var usingRaw = linear == null || rotation == null
        var flatSince: Long? = null
        var verticalFrames = 0
        var lastFallbackAttemptNs: Long? = null
        var lastValid: Boolean? = null

        val sensorListener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (event.sensor.type == Sensor.TYPE_ROTATION_VECTOR) {
                    val ok = runCatching {
                        SensorManager.getRotationMatrixFromVector(rotationMatrix,event.values)
                        ReferenceFrameProjection.valid(rotationMatrix)
                    }.getOrDefault(false)
                    validRotationAtNs = if(ok) event.timestamp else null
                    return
                }
                val isRaw = event.sensor.type == Sensor.TYPE_ACCELEROMETER
                if ((!isRaw && event.sensor.type!=Sensor.TYPE_LINEAR_ACCELERATION) || isRaw!=usingRaw) return
                val rotationAge=validRotationAtNs?.let {event.timestamp-it}
                val referenceValid=rotationAge!=null && rotationAge in -100_000_000L..2_000_000_000L
                val projected=if(referenceValid) ReferenceFrameProjection.project(rotationMatrix,event.values,isRaw) else null
                val valid=projected!=null
                if(lastValid!=valid) {
                    Log.i("TelemetryTrip","[IMU_QUALITY] reference_valid=$valid source=${if(isRaw) "raw_gravity_corrected" else "linear"}")
                    lastValid=valid
                }
                if (!isRaw && projected!=null) {
                    // A sustained, nearly exact horizontal flatline with vertical
                    // excitation indicates a suspect vendor linear sensor. Switch
                    // to the independent raw accelerometer with gravity removal.
                    val flat=kotlin.math.abs(projected.northG)<.0001 && kotlin.math.abs(projected.eastG)<.0001
                    if(flat) {
                        val since=flatSince ?: event.timestamp.also { flatSince=it }
                        if(kotlin.math.abs(projected.upG)>.02) verticalFrames++
                        if(event.timestamp-since>=30_000_000_000L && verticalFrames>=100 && raw!=null &&
                            (lastFallbackAttemptNs?.let {event.timestamp-it>=30_000_000_000L} ?: true)) {
                            lastFallbackAttemptNs=event.timestamp
                            if(sensorManager.registerListener(this,raw,samplingPeriodUs)) {
                                usingRaw=true
                                linear?.let { sensorManager.unregisterListener(this,it) }
                                Log.w("TelemetryTrip","[IMU_QUALITY] horizontal_flatline switched_to_raw_gravity_corrected")
                            } else Log.w("TelemetryTrip","[IMU_QUALITY] horizontal_flatline raw_registration_failed")
                        }
                    } else {flatSince=null;verticalFrames=0}
                }
                // Preserve genuine device axes even if orientation is unavailable.
                // They cannot enter vehicle projection/penalties in that state.
                fun rawG(i:Int)=event.values.getOrNull(i)?.toDouble()?.takeIf{it.isFinite()}?.div(GRAVITY_MS2)
                val sample=ImuSample(
                    timestamp=timestampConverter.toInstant(event.timestamp),
                    accelX=NumericSanitizer.metricOptional(projected?.northG ?: rawG(0)),
                    accelY=NumericSanitizer.metricOptional(projected?.eastG ?: rawG(1)),
                    accelZ=NumericSanitizer.metricOptional(projected?.upG ?: rawG(2)),
                    referenceFrameValid=valid,
                )
                mutableSamples.tryEmit(sample)
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        val rotationRegistered=rotation!=null && sensorManager.registerListener(sensorListener,rotation,samplingPeriodUs)
        usingRaw=usingRaw || !rotationRegistered
        var registered= !usingRaw && linear!=null && sensorManager.registerListener(sensorListener,linear,samplingPeriodUs)
        if(!registered) {
            usingRaw=true
            registered=raw!=null && sensorManager.registerListener(sensorListener,raw,samplingPeriodUs)
        }
        if(!registered) {
            sensorManager.unregisterListener(sensorListener)
            Log.e("TelemetryTrip","[IMU_QUALITY] no_usable_accelerometer")
            return
        }
        listener=sensorListener
        Log.i("TelemetryTrip","[IMU_QUALITY] started source=${if(usingRaw) "raw" else "linear"} rotation=$rotationRegistered")
    }

    override suspend fun stop() {
        listener?.let(sensorManager::unregisterListener)
        listener=null
        validRotationAtNs=null
    }
}
