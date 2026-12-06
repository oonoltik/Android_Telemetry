package com.alex.android_telemetry.sensors.platform

import android.os.SystemClock
import android.content.Context
import android.util.Log
import com.alex.android_telemetry.sensors.api.GyroscopeSource
import com.alex.android_telemetry.telemetry.domain.model.ImuSample
import com.alex.android_telemetry.telemetry.math.NumericSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.datetime.Instant

/**
 * OEM-only sensor adapter: delivers GyroBridge samples through the identical
 * GyroscopeSource/ImuSample contract consumed by TelemetryOrchestrator.
 *
 * This adapter DOES NOT launch the privileged native bridge. The existing
 * bridge binary uses a lab-only shared token and lasts at most 60 seconds.
 * A production launch/security/lifecycle design remains separately required.
 */
class GyroBridgeGyroscopeSource(
    private val standard: GyroscopeSource,
    private val hasHardwareGyro: Boolean,
    private val context: Context,
) : GyroscopeSource {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bridgeSamples = MutableSharedFlow<ImuSample>(extraBufferCapacity = 512)
    override val samples: Flow<ImuSample> =
        if (hasHardwareGyro) standard.samples else bridgeSamples.asSharedFlow()
    private var worker: Job? = null

    override suspend fun start() {
        if (hasHardwareGyro) {
            standard.start()
            return
        }
        if (worker?.isActive == true) return
        worker = scope.launch {
            GyroDaemonStarter.ensureStarted(context)
            var acceptedSamples = 0L
            var failedConnections = 0
            while (isActive) {
                try {
                    GyroBridgeClient().readings().collect { raw ->
                        val stamp = bridgeTimestamp(raw.timestampMonotonicNs)
                        if (stamp != null) {
                            bridgeSamples.tryEmit(
                                ImuSample(
                                    timestamp = stamp,
                                    gyroX = NumericSanitizer.sanitizeDouble(raw.xRadPerSec),
                                    gyroY = NumericSanitizer.sanitizeDouble(raw.yRadPerSec),
                                    gyroZ = NumericSanitizer.sanitizeDouble(raw.zRadPerSec),
                                )
                            )
                            failedConnections = 0
                            acceptedSamples++
                            if (acceptedSamples == 1L || acceptedSamples % 500L == 0L) {
                                Log.i(
                                    TAG,
                                    "gyro samples forwarded=$acceptedSamples " +
                                        "X=${raw.xRadPerSec} Y=${raw.yRadPerSec} Z=${raw.zRadPerSec} rad/s"
                                )
                            }
                        }
                    }
                    Log.i(TAG, "bridge session ended; retrying if collection is active")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // Do not flood logcat when the lab bridge is not running.
                    failedConnections++
                    if (failedConnections % 20 == 0) GyroDaemonStarter.ensureStarted(context)
                    if (failedConnections == 1 || failedConnections % 15 == 0) {
                        Log.w(TAG, "bridge unavailable; retrying: ${error.javaClass.simpleName}")
                    }
                }
                delay(1500L)
            }
        }
        Log.i(TAG, "AOSP gyro adapter started with UID-verified local socket service")
    }

    override suspend fun stop() {
        if (hasHardwareGyro) {
            standard.stop()
            return
        }
        worker?.cancelAndJoin()
        worker = null
    }

    private fun bridgeTimestamp(monotonicNs: Long): Instant? {
        // Native gyrobridge uses Linux CLOCK_MONOTONIC (no deep-sleep time),
        // while Android SensorEvent typically uses BOOTTIME.
        // Android uptimeMillis is based on the matching non-suspend clock.
        val nowUptimeNs = SystemClock.uptimeMillis() * 1_000_000L
        val ageMs = (nowUptimeNs - monotonicNs) / 1_000_000L
        if (ageMs !in -250L..3000L) return null
        return Instant.fromEpochMilliseconds(System.currentTimeMillis() - ageMs)
    }

    private companion object {
        private const val TAG = "ChipseeGyroBridge"
    }
}
