package com.alex.android_telemetry.sensors.platform

/**
 * Pure state machine for the OEM/AOSP vehicle-motion context.
 * Android sensor collection lives in AndroidActivityRecognitionSource; this class
 * contains only deterministic hysteresis and can be unit-tested without Android.
 */
internal class AospVehicleMotionClassifier(
    private val automotiveWindowsToEnter: Int = 2,
    private val stationaryWindowsToEnter: Int = 3,
    private val automotiveHoldAfterEvidenceMs: Long = 30_000L,
) {
    private var currentState = MotionState.UNKNOWN
    private var automotiveEvidenceWindows = 0
    private var stationaryEvidenceWindows = 0
    private var lastAutomotiveEvidenceElapsedMs: Long? = null

    fun reset() {
        currentState = MotionState.UNKNOWN
        automotiveEvidenceWindows = 0
        stationaryEvidenceWindows = 0
        lastAutomotiveEvidenceElapsedMs = null
    }

    fun update(evidence: MotionEvidence, nowElapsedMs: Long): Classification {
        val automotiveEvidence = evidence.strongAutomotive || evidence.moderateAutomotive

        if (automotiveEvidence) {
            automotiveEvidenceWindows += 1
            stationaryEvidenceWindows = 0
            lastAutomotiveEvidenceElapsedMs = nowElapsedMs
        } else if (evidence.stationary) {
            stationaryEvidenceWindows += 1
            automotiveEvidenceWindows = 0
        } else {
            automotiveEvidenceWindows = 0
            stationaryEvidenceWindows = 0
        }

        if (automotiveEvidenceWindows >= automotiveWindowsToEnter) {
            currentState = MotionState.AUTOMOTIVE
        } else if (currentState == MotionState.AUTOMOTIVE) {
            val lastAutomotive = lastAutomotiveEvidenceElapsedMs
            val withinHold = lastAutomotive != null &&
                nowElapsedMs - lastAutomotive <= automotiveHoldAfterEvidenceMs

            if (!withinHold && stationaryEvidenceWindows >= stationaryWindowsToEnter) {
                currentState = MotionState.STATIONARY
            }
        } else if (stationaryEvidenceWindows >= stationaryWindowsToEnter) {
            currentState = MotionState.STATIONARY
        } else if (!automotiveEvidence && !evidence.stationary) {
            currentState = MotionState.UNKNOWN
        }

        return when (currentState) {
            MotionState.AUTOMOTIVE -> Classification(
                activity = "automotive",
                confidence = if (evidence.strongAutomotive) "high" else "medium",
            )

            MotionState.STATIONARY -> Classification(
                activity = "stationary",
                confidence = if (evidence.hasLocation && evidence.hasImu) "high" else "medium",
            )

            MotionState.UNKNOWN -> Classification(
                activity = "unknown",
                confidence = "low",
            )
        }
    }

    data class MotionEvidence(
        val strongAutomotive: Boolean,
        val moderateAutomotive: Boolean,
        val stationary: Boolean,
        val hasLocation: Boolean,
        val hasImu: Boolean,
    )

    data class Classification(
        val activity: String,
        val confidence: String,
    )

    private enum class MotionState {
        UNKNOWN,
        AUTOMOTIVE,
        STATIONARY,
    }
}
