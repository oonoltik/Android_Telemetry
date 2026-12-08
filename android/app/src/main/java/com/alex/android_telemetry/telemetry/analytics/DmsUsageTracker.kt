package com.alex.android_telemetry.telemetry.analytics

import android.os.SystemClock
import com.alex.android_telemetry.ui.video.DriverMonitoringMode
import com.alex.android_telemetry.ui.video.DriverMonitoringState

/** Derived detector events only; never records image, audio, eye scores or landmarks. */
object DmsUsageTracker {
    data class Ref(val video: String, val trip: String?)
    private var ref: Ref? = null
    private var mode = DriverMonitoringMode.OFF
    private var lastFrame = 0L
    private var lastFace = false
    private var windowStart = 0L
    private var frames = 0L
    private var coveredMs = 0L
    private var faceMs = 0L
    private val episodes = mutableMapOf<String, Long>()
    @Synchronized fun begin(video: String, trip: String?, initialMode: DriverMonitoringMode) {
        end()
        ref = Ref(video, trip)
        windowStart = SystemClock.elapsedRealtime()
        mode = initialMode
        emit("dms_mode", kind = mode.name.lowercase())
    }
    @Synchronized fun currentRef(): Ref? = ref
    @Synchronized fun modeChanged(value: DriverMonitoringMode) {
        if (value == mode) return
        flush(); closeEpisodes(SystemClock.elapsedRealtime())
        mode = value
        lastFrame = 0L
        emit("dms_mode", kind = value.name.lowercase())
    }
    @Synchronized fun frame(s: DriverMonitoringState) {
        if (ref == null || mode != DriverMonitoringMode.FULL || !UsageAnalytics.enabled()) return
        val now = SystemClock.elapsedRealtime()
        if (lastFrame > 0) {
            val delta = (now - lastFrame).coerceIn(0, 1000)
            coveredMs += delta
            if (lastFace) faceMs += delta
        }
        lastFrame = now; lastFace = s.faceDetected; frames++
        val active = buildSet {
            if (!s.faceDetected) add("face_missing")
            if (s.faceDetected) {
                if (s.microsleepActive) add("microsleep")
                if (s.eyesClosed) add("eyes_closed")
                if (s.isYawning) add("yawning")
                if (s.lookingLeft) add("looking_left")
                if (s.lookingRight) add("looking_right")
                if (s.headDown) add("head_down")
                if (s.perclos >= 0.45) add("perclos_critical") else if (s.perclos >= 0.28) add("perclos_warning")
                add("state_" + s.fatigueState.name.lowercase())
            }
        }
        (episodes.keys - active).forEach { kind ->
            emit("dms_episode_ended", kind, duration = now - episodes.remove(kind)!!)
        }
        (active - episodes.keys).forEach { kind -> episodes[kind] = now; emit("dms_episode_started", kind) }
        if (now - windowStart >= 30_000) flush()
    }
    @Synchronized fun alert(refAtAlert: Ref?, kind: String, result: String) {
        refAtAlert ?: return
        UsageAnalytics.record("dms_alert", video = refAtAlert.video, trip = refAtAlert.trip,
            camera = "driver", kind = kind, result = result)
    }
    @Synchronized fun end() {
        if (ref == null) return
        flush(); closeEpisodes(SystemClock.elapsedRealtime()); emit("dms_ended")
        ref = null; mode = DriverMonitoringMode.OFF; lastFrame = 0L
    }
    private fun closeEpisodes(now: Long) {
        episodes.forEach { (kind, start) -> emit("dms_episode_ended", kind, duration = now - start) }
        episodes.clear()
    }
    private fun flush() {
        if (ref != null && windowStart > 0L) {
            emit("dms_window", kind = mode.name.lowercase(), duration = SystemClock.elapsedRealtime() - windowStart)
            emit("dms_analysis_coverage", duration = coveredMs, count = frames)
            emit("dms_face_coverage", duration = faceMs)
        }
        windowStart = SystemClock.elapsedRealtime(); frames = 0; coveredMs = 0; faceMs = 0
    }
    private fun emit(type: String, kind: String? = null, duration: Long? = null, count: Long? = null) {
        val r = ref ?: return
        UsageAnalytics.record(type, video = r.video, trip = r.trip, camera = "driver", kind = kind,
            durationMs = duration, count = count)
    }
}
