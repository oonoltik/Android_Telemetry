package com.alex.android_telemetry.telemetry.runtime

import com.alex.android_telemetry.telemetry.domain.model.ActivitySample
import com.alex.android_telemetry.telemetry.domain.model.LocationFix
import kotlinx.datetime.Instant
import kotlin.math.*

/** Only continuous, valid GPS evidence can advance a high-confidence activity candidate. */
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
    private var activity: Activity? = null
    private var observedMs: Long? = null
    private var sinceMs: Long? = null
    private var lastMs: Long? = null
    private var anchor: LocationFix? = null
    private fun resetCandidate() { sinceMs = null; lastMs = null; anchor = null }
    fun reset() { resetCandidate(); activity = null; observedMs = null }
    fun observeActivity(sample: ActivitySample) {
        val now = sample.timestamp.toEpochMilliseconds()
        if (observedMs?.let { now < it } == true) return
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
        val kind = activity
        val observed = observedMs
        val nowMs = now.toEpochMilliseconds()
        val fixMs = fix.timestamp.toEpochMilliseconds()
        val speed = fix.speedMS
        val accuracy = fix.horizontalAccuracyM
        val speedAccuracy = fix.speedAccuracyMS
        if (kind == null || observed == null || nowMs < observed ||
            nowMs - fixMs !in -1000L..5000L ||
            accuracy == null || !accuracy.isFinite() || accuracy !in 0.0..50.0 ||
            speedAccuracy == null || !speedAccuracy.isFinite() || speedAccuracy !in 0.0..1.5 ||
            speed == null || !speed.isFinite() || speed < 0 || !kind.permits(speed) ||
            !fix.lat.isFinite() || !fix.lon.isFinite() || fix.lat !in -90.0..90.0 || fix.lon !in -180.0..180.0) {
            resetCandidate(); return null
        }
        if (lastMs?.let { fixMs <= it } == true) return null
        if (lastMs?.let { fixMs - it > 20_000 } == true) resetCandidate()
        if (kind == Activity.STATIONARY && anchor?.let { distanceM(it, fix) > 50 } == true) resetCandidate()
        if (sinceMs == null) { sinceMs = fixMs; anchor = fix }
        lastMs = fixMs
        val since = sinceMs ?: return null
        if (fixMs - since < kind.thresholdMs) return null
        if (kind != Activity.STATIONARY && nowMs - observed > 120_000) return null
        return Decision(kind, Instant.fromEpochMilliseconds(since))
    }
    private fun distanceM(a: LocationFix, b: LocationFix): Double {
        val rad = PI / 180
        val x = sin((b.lat-a.lat)*rad/2).pow(2) + cos(a.lat*rad)*cos(b.lat*rad)*sin((b.lon-a.lon)*rad/2).pow(2)
        return 2*6_371_000*asin(sqrt(x.coerceIn(0.0,1.0)))
    }
}

