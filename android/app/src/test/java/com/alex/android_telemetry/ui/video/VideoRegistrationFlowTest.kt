package com.alex.android_telemetry.ui.video

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import org.junit.Assert.*
import org.junit.Test

class VideoRegistrationFlowTest {
    @Test fun missingDriverIsRegistrationGateEvenWhenCameraPermissionGranted() {
        assertEquals(VideoStartGate.DRIVER_MISSING, VideoStartGate.evaluate(false,false,true))
        assertEquals("driver_missing",VideoStartGate.evaluate(false,false,true).reason)
    }
    @Test fun permissionAndBusyAreCheckedAgainBeforeRecording() {
        assertEquals(VideoStartGate.CAMERA_PERMISSION_MISSING,VideoStartGate.evaluate(false,true,false))
        assertEquals(VideoStartGate.BUSY,VideoStartGate.evaluate(true,true,true))
        assertEquals(VideoStartGate.READY,VideoStartGate.evaluate(false,true,true))
    }
    @Test fun onlyConfirmedProfileOffersResumeWithSameAttemptAndCamera() {
        val pending=VideoRegistrationFlow().begin("attempt",true)
        assertNull(pending.resumeAttemptId)
        val ready=pending.confirm()
        assertEquals("attempt",ready.resumeAttemptId)
        assertTrue(ready.frontCamera)
        assertNull(ready.clear().resumeAttemptId)
        assertNull(pending.clear().confirm().resumeAttemptId)
    }
    @Test fun stateSurvivesRecreationAndNewAttemptDoesNotReusePreviousConsent() {
        val ready=VideoRegistrationFlow().begin("first",true).confirm()
        val bytes=ByteArrayOutputStream()
        ObjectOutputStream(bytes).use { it.writeObject(ready) }
        val restored=ObjectInputStream(ByteArrayInputStream(bytes.toByteArray())).use {
            it.readObject() as VideoRegistrationFlow
        }
        assertEquals(ready,restored)
        val next=restored.begin("second",false)
        assertNull(next.resumeAttemptId)
        assertFalse(next.frontCamera)
        assertEquals("second",next.confirm().resumeAttemptId)
    }
}
