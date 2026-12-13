package com.alex.android_telemetry.telemetry.runtime

import com.alex.android_telemetry.telemetry.domain.model.ActivitySample
import com.alex.android_telemetry.telemetry.domain.model.LocationFix
import kotlinx.datetime.Instant
import kotlin.math.*

/** Moving non-vehicle decisions retain strict GPS; stationary uses continuous IMU + positive corroboration. */
internal class ManualFinishEvidence {
    enum class Activity(val thresholdMs: Long) {
        STATIONARY(3_600_000), WALKING(180_000), RUNNING(180_000), CYCLING(180_000);
        fun permits(speed: Double): Boolean = when (this) {
            STATIONARY -> speed <= 1.0
            WALKING -> speed in 0.3..2.5
            RUNNING -> speed in 0.7..6.0
            CYCLING -> speed in 1.0..12.0
        }
    }
    data class Decision(val activity: Activity, val since: Instant)
    private val stillness = StationaryFinishEvidence()
    val stationaryDiagnostic: String get() = stillness.diagnostic
    fun observeMotion(accelerationG: Double, rotationRad: Double, now: Instant): Decision? =
        stillness.observeMotion(accelerationG, rotationRad, now)?.let { Decision(Activity.STATIONARY, it) }
    private var activity: Activity? = null
    private var observedMs: Long? = null
    private var sinceMs: Long? = null
    private var lastMs: Long? = null
    private var anchor: LocationFix? = null
    private fun resetCandidate() { sinceMs = null; lastMs = null; anchor = null }
    fun reset() { resetCandidate(); stillness.resetAll(); activity = null; observedMs = null }
    fun observeActivity(sample: ActivitySample) {
        val now = sample.timestamp.toEpochMilliseconds()
        if (observedMs?.let { now < it } == true) return
        stillness.observeActivity(sample)
        val next = if (sample.confidence == "high") when (sample.dominant) {
            "stationary" -> Activity.STATIONARY
            "walking" -> Activity.WALKING
            "running" -> Activity.RUNNING
            "cycling" -> Activity.CYCLING
            else -> null
        } else null
        if (next == null || next != activity) resetCandidate()
        activity = next; observedMs = now
    }
    fun observeFix(fix: LocationFix, now: Instant): Decision? {
        stillness.observeFix(fix, now)
        val kind = activity
        val observed = observedMs
        val nowMs = now.toEpochMilliseconds()
        val fixMs = fix.timestamp.toEpochMilliseconds()
        val speed = fix.speedMS
        val accuracy = fix.horizontalAccuracyM
        val speedAccuracy = fix.speedAccuracyMS
        if (kind == null || kind == Activity.STATIONARY || observed == null || nowMs < observed ||
            nowMs - fixMs !in -1000L..5000L ||
            accuracy == null || !accuracy.isFinite() || accuracy !in 0.0..50.0 ||
            speedAccuracy == null || !speedAccuracy.isFinite() || speedAccuracy !in 0.0..1.5 ||
            speed == null || !speed.isFinite() || speed < 0 || !kind.permits(speed) ||
            !fix.lat.isFinite() || !fix.lon.isFinite() || fix.lat !in -90.0..90.0 || fix.lon !in -180.0..180.0) {
            resetCandidate(); return null
        }
        if (lastMs?.let { fixMs <= it } == true) return null
        if (lastMs?.let { fixMs - it > 20_000 } == true) resetCandidate()
        if (sinceMs == null) { sinceMs = fixMs; anchor = fix }
        lastMs = fixMs
        val since = sinceMs ?: return null
        if (fixMs - since < kind.thresholdMs) return null
        if (nowMs - observed > 120_000) return null
        return Decision(kind, Instant.fromEpochMilliseconds(since))
    }
}

internal class StationaryFinishEvidence {
    private var sinceMs: Long? = null
    private var lastMotionMs: Long? = null
    private var lastActivityMs: Long? = null
    private var stationaryClassified = false
    private var movingClassified = false
    private var anchor: LocationFix? = null
    private var lastFix: LocationFix? = null
    private var stableSinceMs: Long? = null
    private var movingFixes = 0
    private var lastMovingFixMs: Long? = null
    private var lastSuspectMovingFixMs: Long? = null
    private var lastStableFixMs: Long? = null
    private var reason = "waiting_for_evidence"
    private var lastResetReason = "none"
    private var resetCount = 0
    val diagnostic: String get() = "state=$reason stationary_sec=${sinceMs?.let { s -> lastMotionMs?.let { ((it-s)/1000).coerceAtLeast(0) } } ?: 0} last_reset=$lastResetReason resets=$resetCount"
    fun resetAll() {
        reset("waiting_for_evidence")
        lastResetReason = "none"; resetCount = 0
        lastActivityMs = null; stationaryClassified = false; movingClassified = false
        anchor = null; lastFix = null; stableSinceMs = null; movingFixes = 0; lastMovingFixMs = null; lastSuspectMovingFixMs = null; lastStableFixMs = null
    }
    private fun reset(why: String) {
        if (sinceMs != null) { lastResetReason = why; resetCount++ }
        sinceMs = null; lastMotionMs = null; reason = why
    }
    fun observeActivity(sample: ActivitySample) {
        val at = sample.timestamp.toEpochMilliseconds()
        if (lastActivityMs?.let { at < it } == true) return
        lastActivityMs = at
        if (sample.dominant in setOf("automotive","walking","running","cycling")) {
            stationaryClassified = false; movingClassified = true
            anchor = null; lastFix = null; stableSinceMs = null
            reset("activity_moving")
        } else if (sample.dominant == "stationary" && sample.confidence == "high") {
            stationaryClassified = true; movingClassified = false
        } else {
            stationaryClassified = false
        }
    }
    fun observeFix(fix: LocationFix, now: Instant) {
        val ts = fix.timestamp.toEpochMilliseconds()
        if (now.toEpochMilliseconds()-ts !in -1000L..5000L || !validPosition(fix)) return
        val prev = lastFix
        if (prev != null && ts <= prev.timestamp.toEpochMilliseconds()) return
        lastFix = fix
        if (prev != null && ts-prev.timestamp.toEpochMilliseconds()>120_000) {
            anchor = null; stableSinceMs = null
        }
        val speed = fix.speedMS
        val speedAcc = fix.speedAccuracyMS
        if (speed != null && speed.isFinite() && speed >= 0 && speedAcc != null &&
            speedAcc.isFinite() && speedAcc in 0.0..2.0 && speed-2*speedAcc>1.5) {
            movingFixes = if (lastSuspectMovingFixMs?.let { ts-it<=20_000 } == true) movingFixes+1 else 1
            lastSuspectMovingFixMs = ts
            if (movingFixes>=2) { lastMovingFixMs = ts; anchor = null; stableSinceMs = null; lastStableFixMs = null; reset("gps_moving") }
            return
        }
        movingFixes = 0
        val a = anchor
        if (a == null) { anchor = fix; stableSinceMs = ts; lastStableFixMs = null }
        else if (distanceM(a,fix)>max(35.0,min(100.0,2*(a.horizontalAccuracyM!!+fix.horizontalAccuracyM!!)))) {
            anchor = fix; stableSinceMs = ts; lastStableFixMs = null; lastMovingFixMs = ts; reset("gps_displacement")
        } else { lastStableFixMs = ts }
    }
    fun observeMotion(accelerationG: Double, rotationRad: Double, now: Instant): Instant? {
        val t = now.toEpochMilliseconds()
        if (!accelerationG.isFinite() || !rotationRad.isFinite() || accelerationG<0 || rotationRad<0) {
            reset("imu_unavailable"); return null
        }
        val previous = lastMotionMs
        if (previous != null && t<=previous) return null
        if (previous != null && t-previous>5_000) reset("imu_gap")
        if (accelerationG>0.04 || rotationRad>0.08) { reset("imu_motion"); return null }
        if (movingClassified) { reset("activity_moving"); return null }
        if (lastMovingFixMs?.let { t-it<120_000 } == true) { reset("recent_gps_movement"); return null }
        val stablePosition = stableSinceMs?.let { start -> lastStableFixMs?.let { it-start>=30_000 } } == true &&
            lastStableFixMs?.let { t-it in -1000L..120_000L } == true
        if (!stationaryClassified && !stablePosition) { reset("no_positive_stationary_evidence"); return null }
        if (sinceMs == null) sinceMs = t
        lastMotionMs = t; reason = if (stationaryClassified) "stationary_imu_activity" else "stationary_imu_position"
        val since = sinceMs ?: return null
        return if (t-since>=3_600_000) Instant.fromEpochMilliseconds(since) else null
    }
}

private fun validPosition(f: LocationFix): Boolean =
    f.lat.isFinite() && f.lon.isFinite() && f.lat in -90.0..90.0 && f.lon in -180.0..180.0 &&
    f.horizontalAccuracyM?.let { it.isFinite() && it in 0.0..50.0 } == true

private fun distanceM(a: LocationFix, b: LocationFix): Double {
    val rad = PI / 180
    val x = sin((b.lat-a.lat)*rad/2).pow(2) + cos(a.lat*rad)*cos(b.lat*rad)*sin((b.lon-a.lon)*rad/2).pow(2)
    return 2*6_371_000*asin(sqrt(x.coerceIn(0.0,1.0)))
}

internal object ConfirmedGPSDistance {
    fun segmentMeters(a: LocationFix,b: LocationFix): Double {
        val dt = (b.timestamp.toEpochMilliseconds()-a.timestamp.toEpochMilliseconds())/1000.0
        if (dt !in 0.05..15.0 || !validPosition(a) || !validPosition(b)) return 0.0
        val av = a.speedMS ?: return 0.0
        val bv = b.speedMS ?: return 0.0
        val aa = a.speedAccuracyMS ?: return 0.0
        val ba = b.speedAccuracyMS ?: return 0.0
        if (!av.isFinite() || !bv.isFinite() || av<0 || bv<0 || !aa.isFinite() || !ba.isFinite() ||
            aa !in 0.0..3.0 || ba !in 0.0..3.0 || av-aa<0.8 || bv-ba<0.8 || max(av,bv)<1.5) return 0.0
        val d = distanceM(a,b)
        val noise = max(1.0,min(6.0,min(a.horizontalAccuracyM!!,b.horizontalAccuracyM!!)*0.25))
        val expected = (av+bv)*0.5*dt
        return if (d.isFinite() && d>=noise && d<=70*dt &&
            abs(d-expected)<=max(8.0,expected*0.65+a.horizontalAccuracyM!!+b.horizontalAccuracyM!!)) d else 0.0
    }
}
