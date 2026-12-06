package com.alex.android_telemetry.telemetry.daymonitoring

import android.content.Context

/** OEM operating mode. BENCH is opt-in; PRODUCTION is the safe default. */
class ChipseeModeStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(
        "chipsee_operation_mode", Context.MODE_PRIVATE
    )

    fun isBenchMode(): Boolean = prefs.getBoolean("bench_mode", false)

    fun setBenchMode(enabled: Boolean) {
        prefs.edit().putBoolean("bench_mode", enabled).apply()
    }
}
