package com.alex.android_telemetry.telemetry.runtime

import com.alex.android_telemetry.telemetry.domain.model.ActivitySample
import com.alex.android_telemetry.telemetry.domain.model.LocationFix
import kotlinx.datetime.Instant

/** One-second IMU windows; absence of GPS or stale sensors never earns time. */
internal class AutoFinishEvidence {
    private var activity = "unknown"
    private var observed = Double.NEGATIVE_INFINITY
    private var stationaryAt = Double.NEGATIVE_INFINITY
    private var quietSince: Double? = null
    private var lastWindow: Double? = null
    private var positiveStationary = false
    private var pedestrianKind: String? = null
    private var pedestrianSince: Double? = null
    private var pedestrianAccrued = 0.0
    private var pedestrianGap: Double? = null
    private var pedestrianHigh = false
    fun reset() {
        activity = "unknown"; observed = Double.NEGATIVE_INFINITY
        stationaryAt = Double.NEGATIVE_INFINITY
        lastWindow = null; clearQuiet(); clearPedestrian()
    }
    private fun clearQuiet() { quietSince = null; positiveStationary = false }
    private fun clearPedestrian() {
        pedestrianKind = null; pedestrianSince = null; pedestrianAccrued = 0.0
        pedestrianGap = null; pedestrianHigh = false
    }
    fun observeActivity(sample: ActivitySample) = observeActivity(
        sample.timestamp.toEpochMilliseconds()/1000.0, sample.dominant, sample.confidence)
    fun observeActivity(at: Double, kind: String?, confidence: String?) {
        if (!at.isFinite() || at < observed) return
        observed = at
        activity = if (kind == "automotive" || confidence in setOf("high","medium"))
            kind ?: "unknown" else "unknown"
        if (activity == "automotive") {
            stationaryAt = Double.NEGATIVE_INFINITY
            clearQuiet(); clearPedestrian(); return
        }
        if (activity == "stationary") {
            stationaryAt = at
            clearPedestrian(); return
        }
        if (activity in setOf("walking","running","cycling")) {
            stationaryAt = Double.NEGATIVE_INFINITY
            clearQuiet()
            if (pedestrianGap?.let { at-it>10 } == true) clearPedestrian()
            if (pedestrianSince == null) pedestrianSince = at
            pedestrianKind = activity
            pedestrianHigh = pedestrianHigh || confidence == "high"
            pedestrianGap = null
        } else {
            pedestrianSince?.let { pedestrianAccrued += (at-it).coerceAtLeast(0.0); pedestrianSince = null; pedestrianGap = at }
            if (pedestrianGap?.let { at-it>10 } == true) clearPedestrian()
        }
    }

    fun evaluate(now: Instant, a: Double, r: Double, fix: LocationFix?): String? {
        val t = now.toEpochMilliseconds()/1000.0
        val speed = fix?.speedMS
        val acc = fix?.speedAccuracyMS
        val h = fix?.horizontalAccuracyM
        val fresh = fix != null && t-fix.timestamp.toEpochMilliseconds()/1000.0 in -1.0..5.0 &&
            speed != null && speed.isFinite() && speed>=0 && acc != null && acc.isFinite() && acc in 0.0..1.5 &&
            h != null && h.isFinite() && h in 0.0..50.0
        return evaluate(t,a,r, if (fresh) speed else null, if (fresh) acc else null)
    }

    fun evaluate(t: Double, a: Double, r: Double, speed: Double?, speedAcc: Double?): String? {
        if (!t.isFinite() || lastWindow?.let { t<=it } == true) return null
        if (lastWindow?.let { t-it>5 } == true) { clearQuiet(); clearPedestrian() }
        lastWindow = t
        val freshActivity = t-observed in -1.0..120.0
        val pedestrianLimit = when(pedestrianKind) { "cycling" -> 15.0; "running" -> 7.0; else -> 3.5 }
        val moving = speed != null && speedAcc != null && speed-2*speedAcc>1.5
        val contradiction = speed != null && speedAcc != null && speed-2*speedAcc>pedestrianLimit
        if (contradiction) clearPedestrian()
        if (pedestrianHigh && !contradiction && t-observed in -1.0..60.0 &&
            pedestrianSince?.let { pedestrianAccrued+t-it>=30 } == true) return pedestrianKind
        if (!a.isFinite() || !r.isFinite() || a<0 || r<0 || a>0.04 || r>0.08 ||
            moving || (freshActivity && activity in setOf("automotive","walking","running","cycling"))) {
            if (moving) stationaryAt = Double.NEGATIVE_INFINITY
            clearQuiet(); return null
        }
        if (quietSince == null) quietSince = t
        positiveStationary = positiveStationary || t-stationaryAt in -1.0..120.0 ||
            (speed != null && speedAcc != null && speed<=1.0)
        val elapsed = t-(quietSince ?: t)
        return when {
            positiveStationary && elapsed>=80 -> "stationary"
            elapsed>=180 -> "unknown_quiet"
            else -> null
        }
    }
}
