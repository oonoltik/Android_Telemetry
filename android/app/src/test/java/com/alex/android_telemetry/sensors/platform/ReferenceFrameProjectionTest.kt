package com.alex.android_telemetry.sensors.platform

import org.junit.Test
import org.junit.Assert.*

class ReferenceFrameProjectionTest {
    private val identity=floatArrayOf(1f,0f,0f,0f,1f,0f,0f,0f,1f)
    @Test fun rejectsDegenerateAndMirroredMatrices() {
        assertTrue(ReferenceFrameProjection.valid(identity))
        assertFalse(ReferenceFrameProjection.valid(FloatArray(9)))
        assertFalse(ReferenceFrameProjection.valid(floatArrayOf(1f,0f,0f,1f,0f,0f,0f,0f,1f)))
        assertFalse(ReferenceFrameProjection.valid(floatArrayOf(-1f,0f,0f,0f,1f,0f,0f,0f,1f)))
        assertFalse(ReferenceFrameProjection.valid(identity.copyOf().apply {this[0]=Float.NaN}))
    }
    @Test fun removesGravityWithoutErasingHorizontalAcceleration() {
        val a=ReferenceFrameProjection.project(identity,floatArrayOf(1.0f,2.0f,9.80665f),true)!!
        assertEquals(2/9.80665,a.northG,1e-6)
        assertEquals(1/9.80665,a.eastG,1e-6)
        assertEquals(0.0,a.upG,1e-6)
        val r=floatArrayOf(0f,-1f,0f,1f,0f,0f,0f,0f,1f)
        assertTrue(ReferenceFrameProjection.valid(r))
        val b=ReferenceFrameProjection.project(r,floatArrayOf(1f,0f,9.80665f),true)!!
        assertEquals(1/9.80665,b.northG,1e-6)
        assertEquals(0.0,b.eastG,1e-6)
        assertNull(ReferenceFrameProjection.project(identity,floatArrayOf(Float.NaN,0f,0f),false))
    }
}
