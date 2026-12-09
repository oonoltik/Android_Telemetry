package com.alex.android_telemetry.telemetry.crash

import org.junit.Assert.*
import org.junit.Test

class CrashAccelerationFilterTest {
    @Test fun stationaryRawSensorInitializesWithoutImpact() {
        val f = CrashAccelerationFilter()
        assertNull(f.sample(0f, 0f, 9.80665f, false))
        assertEquals(0.0, f.sample(0f, 0f, 9.80665f, false)!!, 0.0001)
    }
    @Test fun validLinearImpactRemainsDetectable() {
        val f = CrashAccelerationFilter()
        assertTrue(f.sample(50f, 0f, 0f, true)!! > 4.0)
    }
    @Test fun rawImpactAfterBaselineRemainsDetectable() {
        val f = CrashAccelerationFilter()
        f.sample(0f, 0f, 9.80665f, false)
        assertTrue(f.sample(60f, 0f, 9.80665f, false)!! > 4.0)
    }
    @Test fun nonFiniteSamplesAreIgnored() {
        val f = CrashAccelerationFilter()
        assertNull(f.sample(Float.NaN, 0f, 0f, false))
        assertNull(f.sample(0f, Float.POSITIVE_INFINITY, 0f, true))
    }
    @Test fun resetSeedsGravityAgain() {
        val f = CrashAccelerationFilter()
        f.sample(0f, 0f, 9.80665f, false)
        f.reset()
        assertNull(f.sample(9.80665f, 0f, 0f, false))
        assertEquals(0.0, f.sample(9.80665f, 0f, 0f, false)!!, 0.0001)
    }
}
