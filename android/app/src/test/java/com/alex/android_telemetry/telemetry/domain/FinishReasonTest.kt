package com.alex.android_telemetry.telemetry.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class FinishReasonTest {
    @Test fun explicitManualAndAutomaticReasonsAreDistinct() {
        assertEquals("manual_stop", FinishReason.fromIntent("MANUAL_STOP").wireValue)
        assertEquals("auto_stop", FinishReason.fromIntent("AUTO_STOP").wireValue)
        assertEquals("monitoring_disabled", FinishReason.fromIntent("MONITORING_DISABLED").wireValue)
        assertEquals("account_changed", FinishReason.ACCOUNT_CHANGED.wireValue)
    }
    @Test fun missingOrUnrecognizedReasonIsNotInferred() {
        assertEquals(FinishReason.UNKNOWN, FinishReason.fromIntent(null))
        assertEquals(FinishReason.UNKNOWN, FinishReason.fromIntent("app_stop"))
        assertEquals(FinishReason.UNKNOWN, FinishReason.fromIntent("bad"))
    }
    @Test fun everyIntentReasonRoundTrips() {
        FinishReason.entries.forEach { assertEquals(it, FinishReason.fromIntent(it.name)) }
        assertEquals(FinishReason.entries.size, FinishReason.entries.map { it.wireValue }.toSet().size)
    }
}
