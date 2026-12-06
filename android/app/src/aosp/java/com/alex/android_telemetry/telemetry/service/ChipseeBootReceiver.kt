package com.alex.android_telemetry.telemetry.service

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.alex.android_telemetry.telemetry.recovery.PowerLossTripJournal
import com.alex.android_telemetry.telemetry.daymonitoring.ChipseeModeStore
import com.alex.android_telemetry.sensors.platform.GyroDaemonStarter

/** OEM only. Never runs in the regular smartphone (GMS) flavor. */
class ChipseeBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        // Commit the power-cycle marker before any service may overwrite runtime state.
        if (!PowerLossTripJournal(context).markColdBootObserved()) {
            Log.e("ChipseeBoot", "Failed to persist cold boot marker")
        }
        // Safe idle daemon is available after cold boot even in BENCH mode.
        // The IMU gyro stays powered down until an authorized app connects.
        if (!GyroDaemonStarter.ensureStarted(context)) {
            Log.w("ChipseeBoot", "GyroBridge bootstrap unavailable; no gyro until recovered")
        }
        if (ChipseeModeStore(context).isBenchMode()) {
            // BENCH still needs to close interrupted trips after cold boot.
            // Do not start automatic motion detection or a new trip.
            try {
                TelemetryServiceStarter(context).recoverTrip()
                Log.i("ChipseeBoot", "BENCH mode: trip recovery requested; auto monitoring disabled")
            } catch (e: RuntimeException) {
                // Durable journal remains intact for the next successful startup.
                Log.e("ChipseeBoot", "BENCH trip recovery startup blocked", e)
            }
            return
        }
        if (ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED) {
            Log.w("ChipseeBoot", "Location permission missing; start skipped")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w("ChipseeBoot", "Background location not granted; boot location FGS blocked")
            return
        }
        try {
            TelemetryServiceStarter(context).enableDayMonitoring()
            Log.i("ChipseeBoot", "Production monitoring start requested")
        } catch (e: RuntimeException) {
            Log.e("ChipseeBoot", "Monitoring start blocked", e)
        }
    }
}
