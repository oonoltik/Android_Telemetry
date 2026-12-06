package com.alex.android_telemetry.telemetry.recovery

import android.content.Context
import android.util.Log
import kotlinx.datetime.Instant
import java.io.File

/**
 * Durable snapshot independent of telemetry_runtime_state. The latter may be
 * overwritten by idle day-monitoring state during Android startup.
 *
 * This journal is committed when a trip starts and cleared only after its
 * finish has been sent or durably queued.
 */
data class PowerLossTripSnapshot(
    val sessionId: String,
    val startedAt: String,
    val lastSampleAt: String?,
    val trackingMode: String,
    val driverId: String?,
    val deviceId: String,
)

class PowerLossTripJournal(context: Context) {
    private val prefs = context.getSharedPreferences("chipsee_power_loss_trip", Context.MODE_PRIVATE)
    private val bootId: String by lazy {
        runCatching { File("/proc/sys/kernel/random/boot_id").readText().trim() }.getOrDefault("")
    }
    private var lastCheckpointMillis = 0L

    /** Synchronous commit: an in-memory active trip must never precede its journal. */
    fun begin(
        sessionId: String,
        startedAt: Instant,
        trackingMode: String,
        driverId: String?,
        deviceId: String,
    ): Boolean {
        val previous = prefs.getString("session_id", null)
        if (previous != null && previous != sessionId) {
            Log.e(TAG, "Refusing to overwrite unresolved trip journal sessionId=$previous")
            return false
        }
        val saved = prefs.edit()
            .putString("session_id", sessionId)
            .putString("started_at", startedAt.toString())
            .putString("last_sample_at", startedAt.toString())
            .putString("tracking_mode", trackingMode)
            .putString("driver_id", driverId)
            .putString("device_id", deviceId)
            .putString("boot_id", bootId)
            .putBoolean("cold_boot_observed", false)
            .commit()
        if (saved) lastCheckpointMillis = startedAt.toEpochMilliseconds()
        return saved
    }

    /** Activity updates are infrequent; do not fsync on every 50 Hz frame. */
    fun checkpoint(sessionId: String, time: Instant) {
        if (prefs.getString("session_id", null) != sessionId) return
        val millis = time.toEpochMilliseconds()
        if (millis - lastCheckpointMillis < 5_000L) return
        // Infrequent checkpoints must be committed to disk on hard power loss.
        if (prefs.edit().putString("last_sample_at", time.toString()).commit()) {
            lastCheckpointMillis = millis
        } else {
            Log.e(TAG, "Failed to persist last trip sample for sessionId=$sessionId")
        }
    }

    /** Called by BOOT_COMPLETED before starting day monitoring. */
    fun markColdBootObserved(): Boolean =
        prefs.edit().putBoolean("cold_boot_observed", true).commit()

    fun interruptedTrip(): PowerLossTripSnapshot? {
        val sessionId = prefs.getString("session_id", null)?.takeIf { it.isNotBlank() }
            ?: return null
        val observedBoot = prefs.getBoolean("cold_boot_observed", false)
        val savedBootId = prefs.getString("boot_id", null)
        val bootIdChanged = bootId.isNotEmpty() &&
            !savedBootId.isNullOrEmpty() &&
            savedBootId != bootId
        if (!observedBoot && !bootIdChanged) return null
        val startedAt = prefs.getString("started_at", null)?.takeIf { it.isNotBlank() }
            ?: return null
        val deviceId = prefs.getString("device_id", null)?.takeIf { it.isNotBlank() }
            ?: return null
        return PowerLossTripSnapshot(
            sessionId = sessionId,
            startedAt = startedAt,
            lastSampleAt = prefs.getString("last_sample_at", null),
            trackingMode = prefs.getString("tracking_mode", "SINGLE_TRIP") ?: "SINGLE_TRIP",
            driverId = prefs.getString("driver_id", null),
            deviceId = deviceId,
        )
    }

    fun acknowledge(sessionId: String): Boolean {
        if (prefs.getString("session_id", null) != sessionId) return false
        return prefs.edit().clear().commit()
    }

    fun clearBootFlagIfNoTrip() {
        if (prefs.getString("session_id", null) == null) {
            prefs.edit().remove("cold_boot_observed").apply()
        }
    }

    private companion object { const val TAG = "PowerLossTripJournal" }
}
