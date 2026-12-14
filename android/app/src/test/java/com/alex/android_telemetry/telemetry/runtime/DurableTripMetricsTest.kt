package com.alex.android_telemetry.telemetry.runtime

import com.alex.android_telemetry.telemetry.ingest.api.TelemetryEventDto
import com.alex.android_telemetry.telemetry.ingest.api.TelemetryBatchDto
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Test
import org.junit.Assert.*

class DurableTripMetricsTest {
    private val codec=Json { encodeDefaults=true }
    private fun event(type:String,intensity:Double)=TelemetryEventDto(type,"2026-12-14T07:00:00Z",intensity,
        origin="client",algoVersion="v2",speedMS=12.0)
    private fun payload(seq:Int, vararg events:TelemetryEventDto, session:String="s",driver:String="d") =
        codec.encodeToString(TelemetryBatchDto(deviceId="dev",driverId=driver,sessionId=session,
            timestamp="2026-12-14T07:00:00Z",batchId="b$seq",batchSeq=seq,samples=emptyList(),events=events.toList()))
    @Test fun replayPersistedEventsReconstructsAllGroupsAfterRestart() {
        // Only immutable persisted payloads, no previous RAM state.
        val a=DurableTripMetrics("s","dev","d",2)
        assertTrue(a.add(payload(1,event("accel",.25),event("turn",.31)),"b1",1))
        assertTrue(a.add(payload(2,event("brake_in_turn",.4),event("accel_in_turn",.3),event("road_anomaly",.7)),"b2",2))
        val r=a.finish(2000.0)!!
        assertEquals(2,r.accel.count)
        assertEquals(.55,r.accel.sumIntensity,1e-8)
        assertEquals(.3,r.accel.maxIntensity,1e-8)
        assertEquals(1,r.brake.count);assertEquals(.4,r.brake.sumIntensity,1e-8)
        assertEquals(1,r.road.count);assertEquals(1,r.turn.count)
        assertEquals(2.0,r.tripDistanceKmFromGps,1e-8)
    }
    @Test fun gapsDuplicatesAndIdentityMismatchDoNotProduceZeroMetrics() {
        val missing=DurableTripMetrics("s","dev","d",2)
        assertTrue(missing.add(payload(1),"b1",1));assertNull(missing.finish(2000.0))
        val duplicate=DurableTripMetrics("s","dev","d",2)
        assertTrue(duplicate.add(payload(1),"b1",1))
        assertFalse(duplicate.add(payload(1),"b1",1));assertNull(duplicate.finish(2000.0))
        val wrong=DurableTripMetrics("s","dev","d",1)
        assertFalse(wrong.add(payload(1,session="other"),"b1",1));assertNull(wrong.finish(2000.0))
        val wrongDriver=DurableTripMetrics("s","dev","d",1)
        assertFalse(wrongDriver.add(payload(1,driver="other"),"b1",1))
        val corrupt=DurableTripMetrics("s","dev","d",1)
        assertFalse(corrupt.add("not-json","b1",1))
    }
    @Test fun completeZeroEventsRemainDistinguishableFromMissingBatches() {
        val a=DurableTripMetrics("s","dev","d",1)
        assertTrue(a.add(payload(1),"b1",1))
        val r=a.finish(5000.0)!!
        assertEquals(0,r.accel.count);assertEquals(0,r.turn.count)
        assertNull(DurableTripMetrics("s","dev","d",0).finish(5000.0))
    }
}
