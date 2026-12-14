package com.alex.android_telemetry.telemetry.runtime

import com.alex.android_telemetry.telemetry.domain.model.ActivitySample
import com.alex.android_telemetry.telemetry.domain.model.LocationFix
import com.alex.android_telemetry.telemetry.domain.model.MotionVector
import kotlinx.datetime.Instant

internal object AndroidDrivingEligibility {
    fun permits(now: Instant, activity: ActivitySample?, fix: LocationFix?,
                referenceValid: Boolean, motion: MotionVector): Boolean {
        if(!referenceValid || activity?.dominant!="automotive" ||
            (activity.confidence!="high" && activity.confidence!="medium") || fix==null) return false
        val t=now.toEpochMilliseconds()
        if(t-activity.timestamp.toEpochMilliseconds() !in -1000L..120000L ||
            t-fix.timestamp.toEpochMilliseconds() !in -1000L..5000L) return false
        val h=fix.horizontalAccuracyM ?: return false
        val a=fix.speedAccuracyMS ?: return false
        val speed=fix.speedMS ?: return false
        return h in 0.0..50.0 && a in 0.0..3.0 && speed in .8..70.0 &&
            fix.lat in -90.0..90.0 && fix.lon in -180.0..180.0 &&
            motion.aLongG?.isFinite()==true && motion.aLatG?.isFinite()==true && motion.aVertG?.isFinite()==true
    }
}
