package com.alex.android_telemetry.telemetry.daymonitoring

import com.alex.android_telemetry.telemetry.domain.model.ActivitySample
import kotlinx.datetime.Instant
import org.junit.Assert.assertEquals
import org.junit.Test

class ActivityRecognitionTripGateTest {
    private val gate = ActivityRecognitionTripGate()
    private fun evaluate(sec: Long, activity: String, active: Boolean = false, auto: Boolean = false, manual: Boolean = false, confidence: String = "high") =
        gate.evaluate(ActivitySample(Instant.fromEpochSeconds(sec), activity, confidence), active, auto, manual)

    @Test fun consecutiveTripsCanStartAndStop() {
        assertEquals(DayMonitoringDecision.None, evaluate(0, "automotive"))
        assertEquals(DayMonitoringDecision.AutoStart, evaluate(10, "automotive"))
        assertEquals(DayMonitoringDecision.None, evaluate(20, "walking", true, true))
        assertEquals(DayMonitoringDecision.None, evaluate(99, "walking", true, true))
        assertEquals(DayMonitoringDecision.AutoStop, evaluate(100, "walking", true, true))
        gate.reset()
        assertEquals(DayMonitoringDecision.None, evaluate(120, "automotive"))
        assertEquals(DayMonitoringDecision.AutoStart, evaluate(130, "automotive"))
    }
    @Test fun manualTripAndLowConfidenceDoNotTriggerAutoStart() {
        assertEquals(DayMonitoringDecision.None, evaluate(0, "automotive", confidence = "low"))
        assertEquals(DayMonitoringDecision.None, evaluate(20, "automotive", confidence = "low"))
        assertEquals(DayMonitoringDecision.None, evaluate(30, "walking", true, false, true))
        assertEquals(DayMonitoringDecision.None, evaluate(130, "walking", true, false, true))
    }
    @Test fun resumedDrivingResetsStopTimer() {
        assertEquals(DayMonitoringDecision.None, evaluate(0, "stationary", true, true))
        assertEquals(DayMonitoringDecision.None, evaluate(70, "automotive", true, true))
        assertEquals(DayMonitoringDecision.None, evaluate(80, "walking", true, true))
        assertEquals(DayMonitoringDecision.None, evaluate(100, "walking", true, true))
        assertEquals(DayMonitoringDecision.AutoStop, evaluate(160, "walking", true, true))
    }
}
