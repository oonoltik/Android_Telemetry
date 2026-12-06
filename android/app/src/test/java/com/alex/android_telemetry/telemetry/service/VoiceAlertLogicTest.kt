package com.alex.android_telemetry.telemetry.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceAlertLogicTest {
    @Test fun starts_once_per_real_session() {
        val logic = VoiceAlertLogic()
        assertEquals(listOf(VoiceAlert.TRIP_STARTED), logic.tripStarted("trip-1", 0))
        assertTrue(logic.tripStarted("trip-1", 100).isEmpty())
        assertEquals(listOf(VoiceAlert.TRIP_STARTED), logic.tripStarted("trip-2", 200))
    }

    @Test fun restore_does_not_announce_old_trip() {
        val logic = VoiceAlertLogic()
        assertTrue(logic.tick("restored", 0, true, true, 4.0).isEmpty())
        assertTrue(logic.tick(null, 5000, false, false, null).isEmpty())
        assertTrue(logic.tick("other-restored", 10000, true, true, 3.0).isEmpty())
    }

    @Test fun lte_warning_is_debounced_and_recovers() {
        val logic = VoiceAlertLogic()
        logic.tripStarted("trip", 0)
        assertTrue(logic.tick("trip", 5000, false, true, 4.0).isEmpty())
        assertTrue(logic.tick("trip", 30000, false, true, 4.0).isEmpty())
        assertEquals(listOf(VoiceAlert.LTE_LOST), logic.tick("trip", 35000, false, true, 4.0))
        assertTrue(logic.tick("trip", 90000, false, true, 4.0).isEmpty())
        assertTrue(logic.tick("trip", 100000, true, true, 4.0).isEmpty())
        assertTrue(logic.tick("trip", 101000, false, true, 4.0).isEmpty())
        assertEquals(listOf(VoiceAlert.LTE_LOST), logic.tick("trip", 132000, false, true, 4.0))
    }

    @Test fun gps_warning_requires_persistent_missing_fix() {
        val logic = VoiceAlertLogic()
        logic.tripStarted("trip", 0)
        assertTrue(logic.tick("trip", 5000, true, false, null).isEmpty())
        assertTrue(logic.tick("trip", 40000, true, false, null).isEmpty())
        assertEquals(listOf(VoiceAlert.GPS_LOST), logic.tick("trip", 45000, true, false, null))
        assertTrue(logic.tick("trip", 60000, true, false, null).isEmpty())
        assertTrue(logic.tick("trip", 70000, true, true, 1.5).isEmpty())
        assertTrue(logic.tick("trip", 80000, true, false, null).isEmpty())
        assertEquals(listOf(VoiceAlert.GPS_LOST), logic.tick("trip", 121000, true, false, null))
    }

    @Test fun resumed_message_only_after_real_stop_not_initial_movement() {
        val logic = VoiceAlertLogic()
        logic.tripStarted("trip", 0)
        assertTrue(logic.tick("trip", 5000, true, true, 10.0).isEmpty())
        assertTrue(logic.tick("trip", 30000, true, true, 0.0).isEmpty())
        assertTrue(logic.tick("trip", 61000, true, true, 0.0).isEmpty())
        assertEquals(listOf(VoiceAlert.MOVEMENT_RESUMED),
            logic.tick("trip", 70000, true, true, 3.0))
        assertTrue(logic.tick("trip", 80000, true, true, 3.5).isEmpty())
    }

    @Test fun lte_warning_ignores_wifi_and_other_statuses() {
        val logic = VoiceAlertLogic()
        logic.tripStarted("trip", 0)
        assertTrue(logic.tick("trip", 1000, false, true, 5.0).isEmpty())
        assertEquals(listOf(VoiceAlert.LTE_LOST), logic.tick("trip", 32000, false, true, 5.0))
    }
}
