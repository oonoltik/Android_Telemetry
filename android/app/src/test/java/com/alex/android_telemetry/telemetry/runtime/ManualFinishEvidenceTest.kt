package com.alex.android_telemetry.telemetry.runtime

import com.alex.android_telemetry.telemetry.domain.model.ActivitySample
import com.alex.android_telemetry.telemetry.domain.model.LocationFix
import kotlinx.datetime.Instant
import org.junit.Assert.*
import org.junit.Test

class ManualFinishEvidenceTest {
    private val start = 1_800_000_000_000L
    private fun time(s: Long) = Instant.fromEpochMilliseconds(start + s * 1000)
    private fun activity(s: Long, kind: String, confidence: String = "high") = ActivitySample(time(s), kind, confidence)
    private fun fix(s: Long, speed: Double? = 0.0, accuracy: Double? = 0.3, latitude: Double = 52.0) =
        LocationFix(time(s), latitude, 4.0, horizontalAccuracyM = 5.0, speedMS = speed, speedAccuracyMS = accuracy)
    @Test fun stationaryNeedsContinuousHourAndGpsGapResets() {
        val evidence = ManualFinishEvidence()
        evidence.observeActivity(activity(0,"stationary"))
        for (s in 0L until 3600L step 10) assertNull(evidence.observeFix(fix(s),time(s)))
        assertEquals(ManualFinishEvidence.Activity.STATIONARY, evidence.observeFix(fix(3600),time(3600))?.activity)
        evidence.reset()
        evidence.observeActivity(activity(0,"stationary"))
        assertNull(evidence.observeFix(fix(0),time(0)))
        assertNull(evidence.observeFix(fix(3600),time(3600)))
    }
    @Test fun walkingRunningCyclingNeedThreeMinutesAndFreshConfidence() {
        for ((kind,speed) in listOf("walking" to 1.2,"running" to 3.0,"cycling" to 5.0)) {
            val evidence = ManualFinishEvidence()
            evidence.observeActivity(activity(0,kind))
            for (s in 0L until 180L step 10) {
                if (s==90L) evidence.observeActivity(activity(s,kind))
                assertNull(evidence.observeFix(fix(s,speed),time(s)))
            }
            val decision = evidence.observeFix(fix(180,speed),time(180))
            assertEquals(kind,decision?.activity?.name?.lowercase())
            assertEquals(time(0),decision?.since)
        }
    }
    @Test fun unknownMissingGpsContradictionAndLowConfidenceNeverComplete() {
        val evidence = ManualFinishEvidence()
        evidence.observeActivity(activity(0,"walking"))
        for (s in 0L..170L step 10) assertNull(evidence.observeFix(fix(s,1.2),time(s)))
        assertNull(evidence.observeFix(fix(180,1.2),time(180))) // stale classifier
        evidence.observeActivity(activity(181,"automotive"))
        assertNull(evidence.observeFix(fix(181,1.2),time(181)))
        evidence.observeActivity(activity(182,"walking"))
        assertNull(evidence.observeFix(fix(182,null),time(182)))
        assertNull(evidence.observeFix(fix(183,15.0),time(183)))
        assertNull(evidence.observeFix(fix(184,1.2,null),time(184)))
        evidence.observeActivity(activity(185,"unknown"))
        assertNull(evidence.observeFix(fix(185,0.0),time(185)))
        evidence.observeActivity(activity(186,"stationary","low"))
        assertNull(evidence.observeFix(fix(186,0.0),time(186)))
    }
    @Test fun stationaryGpsDisplacementResetsEvenAtLowSpeed() {
        val evidence = ManualFinishEvidence()
        evidence.observeActivity(activity(0,"stationary"))
        for (s in 0L until 3600L step 10) assertNull(evidence.observeFix(fix(s),time(s)))
        assertNull(evidence.observeFix(fix(3600,latitude=52.001),time(3600)))
    }
}

