package com.alex.android_telemetry.telemetry.analytics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import com.alex.android_telemetry.BuildConfig
import com.alex.android_telemetry.telemetry.domain.model.DeviceStateSnapshot
import com.alex.android_telemetry.telemetry.domain.model.LocationFix
import com.alex.android_telemetry.telemetry.domain.model.NetworkStateSnapshot
import kotlinx.datetime.Instant

/** Technical counters, no coordinates, messages, package lists or stack traces. */
object OperationalUsage {
    private var context: Context? = null
    private var trip: String? = null
    private var lastTick = 0L
    private var gps: String? = null
    private var network: String? = null
    private var thermal: Int? = null
    private var battery: Double? = null
    private var batteryAt = 0L
    private var batteryCharging: Boolean? = null
    private var batteryDrain = 0.0
    private var batteryMeasuredMs = 0L
    private var gpsStateAt = 0L
    private var networkStateAt = 0L

    fun initialize(c: Context) {
        context = c.applicationContext
        if (!UsageAnalytics.enabled()) return
        runCatching {
            val p = c.getSharedPreferences("usage_operational_v1", Context.MODE_PRIVATE)
            if (p.getInt("version_seen", 0) != BuildConfig.VERSION_CODE) {
                val installer = if (Build.VERSION.SDK_INT >= 30) c.packageManager.getInstallSourceInfo(c.packageName).installingPackageName
                    else @Suppress("DEPRECATION") c.packageManager.getInstallerPackageName(c.packageName)
                val channel = when (installer) {
                    "com.android.vending" -> "google_play"
                    "ru.vk.store" -> "rustore"
                    null, "com.android.packageinstaller", "com.google.android.packageinstaller" -> "sideload_or_unknown"
                    else -> "other"
                }
                UsageAnalytics.record("app_version_observed", kind = channel, result = if (p.contains("version_seen")) "update_observed" else "first_observed")
                p.edit().putInt("version_seen", BuildConfig.VERSION_CODE).apply()
            }
            if (Build.VERSION.SDK_INT >= 30) {
                val am = c.getSystemService(ActivityManager::class.java)
                val last = p.getLong("last_exit_seen", 0)
                val exits = am.getHistoricalProcessExitReasons(c.packageName, 0, 10).filter { it.timestamp > last }.sortedBy { it.timestamp }
                exits.forEach { e ->
                    val reason = when (e.reason) {
                        ApplicationExitInfo.REASON_CRASH -> "java_crash"
                        ApplicationExitInfo.REASON_CRASH_NATIVE -> "native_crash"
                        ApplicationExitInfo.REASON_ANR -> "anr"
                        ApplicationExitInfo.REASON_LOW_MEMORY -> "low_memory"
                        else -> null
                    }
                    if (reason != null) UsageAnalytics.record("app_exit_detected", kind = reason)
                }
                exits.lastOrNull()?.let { p.edit().putLong("last_exit_seen", it.timestamp).apply() }
            }
        }
    }

    @Synchronized fun begin(id: String?) {
        end()
        trip = id; lastTick = 0; gps = null; network = null; thermal = null
        battery = null; batteryAt = 0; batteryCharging = null; batteryDrain = 0.0; batteryMeasuredMs = 0L
        gpsStateAt = 0; networkStateAt = 0
    }
    @Synchronized fun tick(id: String?, now: Instant, fix: LocationFix?, net: NetworkStateSnapshot?, power: DeviceStateSnapshot?) {
        if (id == null || !UsageAnalytics.enabled()) return
        if (trip != id) begin(id)
        val elapsed = SystemClock.elapsedRealtime()
        if (lastTick != 0L && elapsed - lastTick < 5_000) return
        lastTick = elapsed
        val age = fix?.let { now.toEpochMilliseconds() - it.timestamp.toEpochMilliseconds() }
        val nextGps = when {
            age == null || age > 15_000 || age < -5_000 -> "fix_missing"
            (fix?.horizontalAccuracyM ?: 0.0) > 100.0 -> "poor_accuracy"
            else -> "fix_available"
        }
        if (gps != nextGps) {
            gps?.let { UsageAnalytics.record("gps_state_duration", trip = id, kind = it, durationMs = elapsed - gpsStateAt) }
            gps = nextGps; gpsStateAt = elapsed
            UsageAnalytics.record("gps_state_changed", trip = id, kind = nextGps)
        }
        val nextNetwork = when(net?.status) { "validated" -> "validated"; "lost", "unavailable" -> "unavailable"; "available" -> "not_validated"; else -> readNetworkStatus() }
        if (network != nextNetwork) {
            network?.let { UsageAnalytics.record("network_state_duration", trip = id, kind = it, durationMs = elapsed - networkStateAt) }
            network = nextNetwork; networkStateAt = elapsed
            UsageAnalytics.record("network_state_changed", trip = id, kind = nextNetwork)
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val status = context?.getSystemService(PowerManager::class.java)?.currentThermalStatus
            if (status != null && status != thermal) {
                thermal = status
                UsageAnalytics.record("thermal_status", trip = id, count = status.toLong())
            }
        }
        val level = power?.batteryLevel
        val charging = power?.isCharging
        if (level != null && charging != null) {
            val prev = battery
            if (prev != null && batteryCharging == false && !charging && batteryAt > 0) {
                batteryDrain += prev - level
                batteryMeasuredMs += elapsed - batteryAt
            }
            battery = level; batteryAt = elapsed; batteryCharging = charging
        }
    }
    private fun readNetworkStatus(): String = runCatching {
        val cm = context?.getSystemService(ConnectivityManager::class.java) ?: return@runCatching "unknown"
        val active = cm.activeNetwork ?: return@runCatching "unavailable"
        val caps = cm.getNetworkCapabilities(active) ?: return@runCatching "unknown"
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) "validated" else "not_validated"
    }.getOrDefault("unknown")

    @Synchronized fun end() {
        val id = trip ?: return
        val now = SystemClock.elapsedRealtime()
        gps?.let { UsageAnalytics.record("gps_state_duration", trip = id, kind = it, durationMs = now - gpsStateAt) }
        network?.let { UsageAnalytics.record("network_state_duration", trip = id, kind = it, durationMs = now - networkStateAt) }
        if (batteryMeasuredMs > 0) UsageAnalytics.record("battery_discharge", trip = id, kind = "net_basis_points", count = (batteryDrain.coerceAtLeast(0.0) * 10_000).toLong(), durationMs = batteryMeasuredMs)
        trip = null
    }
}
