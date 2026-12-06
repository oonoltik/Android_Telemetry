package com.alex.android_telemetry.telemetry.daymonitoring

import com.alex.android_telemetry.telemetry.domain.model.ActivitySample
import kotlinx.datetime.Instant
import org.junit.Assert.assertEquals
import org.junit.Test

class ActivityRecognitionTripGateTest {
    private val base = Instant.parse("2026-11-22T00:00:00Z")

    private fun sample(sec: Long, kind: String, confidence: String = "high") =
        ActivitySample(
            timestamp = Instant.fromEpochMilliseconds(base.toEpochMilliseconds() + sec * 1000L),
            dominant = kind,
            confidence = confidence,
        )

    @Test
    fun auto_start_requires_ten_full_seconds_of_confirmed_automotive_motion() {
        val gate = ActivityRecognitionTripGate()
        fun evaluate(sec: Long) = gate.evaluate(sample(sec, "automotive"),
            tripIsActive = false, tripWasAutoStarted = false, manualTripActive = false)
        assertEquals(DayMonitoringDecision.None, evaluate(0))
        assertEquals(DayMonitoringDecision.None, evaluate(9))
        assertEquals(DayMonitoringDecision.AutoStart, evaluate(10))
    }

    @Test
    fun auto_stop_requires_eighty_full_seconds_without_automotive_activity() {
        val gate = ActivityRecognitionTripGate()
        fun evaluate(sec: Long) = gate.evaluate(sample(sec, "stationary"),
            tripIsActive = true, tripWasAutoStarted = true, manualTripActive = false)
        assertEquals(DayMonitoringDecision.None, evaluate(100))
        assertEquals(DayMonitoringDecision.None, evaluate(179))
        assertEquals(DayMonitoringDecision.AutoStop, evaluate(180))
    }

    @Test
    fun manually_started_bench_trip_is_not_stopped_by_stationary_samples() {
        val gate = ActivityRecognitionTripGate()
        for (sec in listOf(0L, 100L, 200L, 600L)) {
            assertEquals(DayMonitoringDecision.None, gate.evaluate(
                sample(sec, "stationary"), tripIsActive = true,
                tripWasAutoStarted = false, manualTripActive = true))
        }
    }

    @Test
    fun low_confidence_motion_does_not_start_a_trip() {
        val gate = ActivityRecognitionTripGate()
        for (sec in listOf(0L, 10L, 30L)) {
            assertEquals(DayMonitoringDecision.None, gate.evaluate(
                sample(sec, "automotive", "low"), tripIsActive = false,
                tripWasAutoStarted = false, manualTripActive = false))
        }
    }
}
