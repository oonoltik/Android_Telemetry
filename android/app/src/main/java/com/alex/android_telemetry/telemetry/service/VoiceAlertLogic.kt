package com.alex.android_telemetry.telemetry.service

/**
 * Side-effect free event state machine. Clock inputs are elapsedRealtime milliseconds
 * (monotonic), never wall clock or a network time source.
 */
internal enum class VoiceAlert {
    TRIP_STARTED,
    LTE_LOST,
    GPS_LOST,
    MOVEMENT_RESUMED,
}

internal class VoiceAlertLogic {
    private var sessionId: String? = null
    private var sessionSeenAtMs = 0L
    private var cellularAbsentSinceMs: Long? = null
    private var gpsAbsentSinceMs: Long? = null
    private var cellularAlerted = false
    private var gpsAlerted = false
    private var stoppedSinceMs: Long? = null
    private var stoppedLongEnough = false
    private var lastResumeAnnouncementMs: Long? = null

    fun tripStarted(newSessionId: String?, nowMs: Long): List<VoiceAlert> {
        if (newSessionId.isNullOrBlank() || sessionId == newSessionId) return emptyList()
        resetForSession(newSessionId, nowMs)
        return listOf(VoiceAlert.TRIP_STARTED)
    }

    fun tick(
        currentSessionId: String?,
        nowMs: Long,
        cellularValidated: Boolean,
        gpsFixRecent: Boolean,
        freshSpeedMs: Double?,
    ): List<VoiceAlert> {
        if (currentSessionId.isNullOrBlank()) {
            if (sessionId != null) resetForSession(null, nowMs)
            return emptyList()
        }
        if (sessionId != currentSessionId) {
            // On service/process recovery: do not announce a trip a second time.
            resetForSession(currentSessionId, nowMs)
            return emptyList()
        }
        val result = mutableListOf<VoiceAlert>()
        if (cellularValidated) {
            cellularAbsentSinceMs = null
            cellularAlerted = false
        } else {
            if (cellularAbsentSinceMs == null) cellularAbsentSinceMs = nowMs
            if (!cellularAlerted && nowMs - (cellularAbsentSinceMs ?: nowMs) >= 30_000L) {
                result += VoiceAlert.LTE_LOST
                cellularAlerted = true
            }
        }

        if (gpsFixRecent) {
            gpsAbsentSinceMs = null
            gpsAlerted = false
        } else {
            if (gpsAbsentSinceMs == null) gpsAbsentSinceMs = nowMs
            if (!gpsAlerted && nowMs - (gpsAbsentSinceMs ?: nowMs) >= 40_000L) {
                result += VoiceAlert.GPS_LOST
                gpsAlerted = true
            }
        }

        // Moving again means after a real prolonged stop in the SAME trip,
        // not the first detected movement at a trip's beginning.
        if (freshSpeedMs != null && freshSpeedMs.isFinite()) {
            when {
                freshSpeedMs < 1.0 -> {
                    if (stoppedSinceMs == null) stoppedSinceMs = nowMs
                    if (nowMs - (stoppedSinceMs ?: nowMs) >= 30_000L) {
                        stoppedLongEnough = true
                    }
                }
                freshSpeedMs >= 2.5 -> {
                    if (stoppedLongEnough && nowMs - sessionSeenAtMs >= 45_000L &&
                        (lastResumeAnnouncementMs == null ||
                            nowMs - (lastResumeAnnouncementMs ?: nowMs) >= 120_000L)
                    ) {
                        result += VoiceAlert.MOVEMENT_RESUMED
                        lastResumeAnnouncementMs = nowMs
                    }
                    stoppedSinceMs = null
                    stoppedLongEnough = false
                }
            }
        }
        return result
    }

    private fun resetForSession(newSessionId: String?, nowMs: Long) {
        sessionId = newSessionId
        sessionSeenAtMs = nowMs
        cellularAbsentSinceMs = null
        gpsAbsentSinceMs = null
        cellularAlerted = false
        gpsAlerted = false
        stoppedSinceMs = null
        stoppedLongEnough = false
        lastResumeAnnouncementMs = null
    }
}
