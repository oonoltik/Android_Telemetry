package com.alex.android_telemetry.telemetry.runtime

import org.junit.Assert.*
import org.junit.Test

class AutoFinishEvidenceTest {
    @Test fun stationaryUnknownAlternationStopsAt80() {
        val g=AutoFinishEvidence(); g.observeActivity(0.0,"stationary","high")
        for (t in 0..79) {
            if(t%10==0) g.observeActivity(t.toDouble(),if(t%20==0)"stationary" else "unknown","high")
            assertNull(g.evaluate(t.toDouble(),.02,.04,null,null))
        }
        assertEquals("stationary",g.evaluate(80.0,.02,.04,null,null))
    }
    @Test fun unknownRequires180SecondsOfQuietEvidence() {
        val g=AutoFinishEvidence(); g.observeActivity(0.0,"unknown","high")
        for(t in 0..179) assertNull(g.evaluate(t.toDouble(),.02,.04,null,null))
        assertEquals("unknown_quiet",g.evaluate(180.0,.02,.04,null,null))
    }
    @Test fun gpsLostWhileMovingNeverStops() {
        val g=AutoFinishEvidence(); g.observeActivity(0.0,"unknown","high")
        for(t in 0..300) assertNull(g.evaluate(t.toDouble(),.12,.2,null,null))
    }
    @Test fun freshAutomotiveOrGpsMovingVetoesQuiet() {
        val g=AutoFinishEvidence()
        for(t in 0..300) {
            if(t%30==0)g.observeActivity(t.toDouble(),"automotive","high")
            assertNull(g.evaluate(t.toDouble(),.01,.01,null,null))
        }
        g.observeActivity(301.0,"unknown","high")
        for(t in 301..600) assertNull(g.evaluate(t.toDouble(),.01,.01,8.0,.5))
    }
    @Test fun missingSensorsAndGapResetQuietClock() {
        val g=AutoFinishEvidence();g.observeActivity(0.0,"stationary","high")
        for(t in 0..70) assertNull(g.evaluate(t.toDouble(),.01,.01,null,null))
        assertNull(g.evaluate(71.0,Double.POSITIVE_INFINITY,.01,null,null))
        assertNull(g.evaluate(100.0,.01,.01,null,null))
        for(t in 101..179)assertNull(g.evaluate(t.toDouble(),.01,.01,null,null))
        assertEquals("stationary",g.evaluate(180.0,.01,.01,null,null))
    }
    @Test fun pedestrianThirtySecondsAndGpsVeto() {
        val g=AutoFinishEvidence();g.observeActivity(0.0,"walking","high")
        for(t in 0..29) assertNull(g.evaluate(t.toDouble(),.2,.3,null,null))
        assertEquals("walking",g.evaluate(30.0,.2,.3,null,null))
        g.reset();g.observeActivity(0.0,"walking","high")
        for(t in 0..60) assertNull(g.evaluate(t.toDouble(),.2,.3,15.0,.5))
    }
    @Test fun resumedMovementResetsAccumulatedTime() {
        val g=AutoFinishEvidence();g.observeActivity(0.0,"stationary","high")
        for(t in 0..70)assertNull(g.evaluate(t.toDouble(),.01,.01,null,null))
        assertNull(g.evaluate(71.0,.01,.01,10.0,.5))
        g.observeActivity(72.0,"stationary","high")
        for(t in 72..151)assertNull(g.evaluate(t.toDouble(),.01,.01,null,null))
        assertEquals("stationary",g.evaluate(152.0,.01,.01,null,null))
    }
}
