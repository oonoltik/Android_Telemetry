package com.alex.android_telemetry.sensors.platform

import org.junit.Assert.assertEquals
import org.junit.Test

class AospVehicleMotionClassifierTest {

    @Test
    fun automotive_requires_sustained_evidence() {
        val classifier = AospVehicleMotionClassifier()
        val moving = evidence(strongAutomotive = true)

        assertEquals("unknown", classifier.update(moving, 0).activity)
        assertEquals("automotive", classifier.update(moving, 5_000).activity)
    }

    @Test
    fun short_stop_does_not_drop_automotive_state() {
        val classifier = AospVehicleMotionClassifier()
        val moving = evidence(strongAutomotive = true)
        val stopped = evidence(stationary = true)

        classifier.update(moving, 0)
        classifier.update(moving, 5_000)

        assertEquals("automotive", classifier.update(stopped, 10_000).activity)
        assertEquals("automotive", classifier.update(stopped, 20_000).activity)
        assertEquals("automotive", classifier.update(stopped, 30_000).activity)
    }

    @Test
    fun sustained_stop_eventually_becomes_stationary() {
        val classifier = AospVehicleMotionClassifier()
        val moving = evidence(strongAutomotive = true)
        val stopped = evidence(stationary = true)

        classifier.update(moving, 0)
        classifier.update(moving, 5_000)

        classifier.update(stopped, 40_001)
        classifier.update(stopped, 45_001)
        val result = classifier.update(stopped, 50_001)

        assertEquals("stationary", result.activity)
    }

    @Test
    fun no_location_can_still_report_stationary_from_quiet_imu() {
        val classifier = AospVehicleMotionClassifier()
        val stopped = AospVehicleMotionClassifier.MotionEvidence(
            strongAutomotive = false,
            moderateAutomotive = false,
            stationary = true,
            hasLocation = false,
            hasImu = true,
        )

        classifier.update(stopped, 0)
        classifier.update(stopped, 5_000)
        val result = classifier.update(stopped, 10_000)

        assertEquals("stationary", result.activity)
        assertEquals("medium", result.confidence)
    }

    private fun evidence(
        strongAutomotive: Boolean = false,
        stationary: Boolean = false,
    ) = AospVehicleMotionClassifier.MotionEvidence(
        strongAutomotive = strongAutomotive,
        moderateAutomotive = false,
        stationary = stationary,
        hasLocation = true,
        hasImu = true,
    )
}
