package com.alex.android_telemetry.sensors.platform

import android.content.Context
import android.util.Log
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Engineering-only bootstrap for Chipsee userdebug firmware, where 'su 0'
 * is explicitly available from the app UID. Does NOT write system/vendor/boot.
 *
 * Native process holds a single-instance lock and serves an app-UID-verified
 * filesystem Unix socket. Idle process does not power up the gyro.
 *
 * This is NOT a substitute for an OEM-signed SELinux-constrained service on
 * a production user build; do not deploy on arbitrary Android devices.
 */
object GyroDaemonStarter {
    private const val TAG = "GyroDaemonStarter"
    private const val NATIVE_PATH = "/data/local/tmp/dt_gyrobridge_prod"
    private const val LOG_PATH = "/data/local/tmp/dt_gyrobridge_prod.log"
    private val lastAttemptMs = AtomicLong(0L)

    fun ensureStarted(context: Context): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        val last = lastAttemptMs.get()
        if (last != 0L && now - last < 10_000L) return true
        lastAttemptMs.set(now)

        val uid = context.applicationInfo.uid
        if (uid < 10000 || uid > 99999) {
            Log.e(TAG, "Refusing unexpected app UID")
            return false
        }
        val script =
            "[ -x $NATIVE_PATH ] || exit 44; " +
            "setsid $NATIVE_PATH $uid </dev/null >>$LOG_PATH 2>&1 &"
        return try {
            val p = ProcessBuilder("/system/xbin/su", "0", "sh", "-c", script)
                .redirectErrorStream(true)
                .start()
            val finished = p.waitFor(4L, TimeUnit.SECONDS)
            if (!finished) {
                p.destroy()
                Log.w(TAG, "root bootstrap timed out")
                false
            } else {
                val ok = p.exitValue() == 0
                if (ok) Log.i(TAG, "native bootstrap requested for uid=$uid")
                else Log.e(TAG, "root bootstrap rejected rc=${p.exitValue()}")
                ok
            }
        } catch (e: Exception) {
            Log.e(TAG, "root bootstrap unavailable: ${e.javaClass.simpleName}")
            false
        }
    }
}
