package com.alex.android_telemetry.sensors.platform

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.alex.android_telemetry.sensors.api.LocationSource
import com.alex.android_telemetry.telemetry.domain.model.LocationFix
import com.alex.android_telemetry.telemetry.math.NumericSanitizer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.datetime.Instant

/**
 * Pure-AOSP location source. It depends only on android.location.LocationManager.
 *
 * GPS_PROVIDER is authoritative. NETWORK_PROVIDER is registered only as a fallback
 * when the firmware exposes it; network fixes are ignored while a recent GPS fix exists.
 * The implementation is intentionally tolerant of OEM firmwares that omit providers.
 */
class AndroidLocationSource(
    context: Context,
    private val minTimeMs: Long = 1_000L,
    private val minDistanceM: Float = 0f,
) : LocationSource {

    private val locationManager =
        context.applicationContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private val mutableFixes = MutableSharedFlow<LocationFix>(extraBufferCapacity = 64)
    override val fixes: Flow<LocationFix> = mutableFixes.asSharedFlow()

    @Volatile
    private var started = false
    private var callbackThread: HandlerThread? = null
    private var callbackHandler: Handler? = null
    private var lastGpsElapsedRealtimeMs: Long? = null

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val nowElapsedMs = android.os.SystemClock.elapsedRealtime()

            if (location.provider == LocationManager.GPS_PROVIDER) {
                lastGpsElapsedRealtimeMs = nowElapsedMs
                mutableFixes.tryEmit(location.toFix())
                return
            }

            // Do not let a coarse NETWORK_PROVIDER fix overwrite a fresh GNSS fix.
            val lastGps = lastGpsElapsedRealtimeMs
            val gpsIsFresh = lastGps != null && nowElapsedMs - lastGps <= GPS_FRESH_WINDOW_MS
            if (!gpsIsFresh) {
                mutableFixes.tryEmit(location.toFix())
            }
        }

        @Deprecated("Deprecated in Android API; retained for minSdk compatibility")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

        override fun onProviderEnabled(provider: String) {
            Log.d(TAG, "provider enabled: $provider")
        }

        override fun onProviderDisabled(provider: String) {
            Log.w(TAG, "provider disabled: $provider")
        }
    }

    @SuppressLint("MissingPermission")
    override suspend fun start() {
        if (started) return

        val thread = HandlerThread("TelemetryAospLocation").also { it.start() }
        callbackThread = thread
        callbackHandler = Handler(thread.looper)

        var registeredProviders = 0
        registeredProviders += registerProviderIfPresent(LocationManager.GPS_PROVIDER, thread)
        registeredProviders += registerProviderIfPresent(LocationManager.NETWORK_PROVIDER, thread)

        if (registeredProviders == 0) {
            Log.e(TAG, "No GPS or NETWORK location provider is exposed by this AOSP firmware")
            thread.quitSafely()
            callbackThread = null
            callbackHandler = null
            return
        }

        started = true
        Log.d(TAG, "started with $registeredProviders provider(s)")
    }

    override suspend fun stop() {
        if (!started && callbackThread == null) return
        runCatching { locationManager.removeUpdates(listener) }
        callbackHandler?.removeCallbacksAndMessages(null)
        callbackThread?.quitSafely()
        callbackHandler = null
        callbackThread = null
        lastGpsElapsedRealtimeMs = null
        started = false
    }

    @SuppressLint("MissingPermission")
    private fun registerProviderIfPresent(provider: String, thread: HandlerThread): Int {
        if (!locationManager.allProviders.contains(provider)) {
            Log.w(TAG, "provider not present: $provider")
            return 0
        }

        return try {
            locationManager.requestLocationUpdates(
                provider,
                minTimeMs,
                minDistanceM,
                listener,
                thread.looper,
            )
            1
        } catch (security: SecurityException) {
            Log.e(TAG, "location permission missing for provider=$provider", security)
            0
        } catch (t: Throwable) {
            Log.e(TAG, "requestLocationUpdates failed for provider=$provider", t)
            0
        }
    }

    private companion object {
        const val TAG = "TelemetryAospLocation"
        const val GPS_FRESH_WINDOW_MS = 10_000L
    }
}

private fun Location.toFix(): LocationFix = LocationFix(
    timestamp = Instant.fromEpochMilliseconds(time),
    lat = latitude,
    lon = longitude,
    horizontalAccuracyM = if (hasAccuracy()) NumericSanitizer.sanitizeDouble(accuracy.toDouble()) else null,
    verticalAccuracyM = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O && hasVerticalAccuracy()) {
        NumericSanitizer.sanitizeDouble(verticalAccuracyMeters.toDouble())
    } else null,
    speedMS = if (hasSpeed()) NumericSanitizer.sanitizeDouble(speed.toDouble()) else null,
    speedAccuracyMS = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O && hasSpeedAccuracy()) {
        NumericSanitizer.sanitizeDouble(speedAccuracyMetersPerSecond.toDouble())
    } else null,
    bearingDeg = if (hasBearing()) NumericSanitizer.sanitizeDouble(bearing.toDouble()) else null,
    bearingAccuracyDeg = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O && hasBearingAccuracy()) {
        NumericSanitizer.sanitizeDouble(bearingAccuracyDegrees.toDouble())
    } else null,
    provider = provider,
)
