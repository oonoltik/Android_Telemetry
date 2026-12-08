package com.alex.android_telemetry.ui.video

import com.alex.android_telemetry.telemetry.crash.CrashTelemetrySnapshot
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class CrashClipTripLinkTest {
    private val clip = CrashClipEntity(
        crashId = "crash-test", detectedAtMs = 100L, gForce = 5.0,
        rollingSessionId = "video-test", preCrashMs = 10000L, postCrashMs = 10000L,
        segmentPaths = emptyList(), mergedClipPath = null, createdAtMs = 200L,
    )
    private val snapshot = CrashTelemetrySnapshot(100L, "2026-12-08T09:00:00Z", "legacy-trip", null, null, null, null, null)

    @Test fun activeTripSurvivesPersistenceWithoutGpsSnapshot() {
        val linked = clip.copy(tripSessionId = "active-trip")
        val restored = Json.decodeFromString(CrashClipEntity.serializer(), Json.encodeToString(CrashClipEntity.serializer(), linked))
        assertEquals("active-trip", restored.linkedTripSessionId())
    }
    @Test fun explicitTripTakesPrecedenceOverSnapshot() {
        assertEquals("active-trip", clip.copy(tripSessionId = "active-trip", telemetrySnapshot = snapshot).linkedTripSessionId())
    }
    @Test fun legacyClipStillUsesSnapshot() {
        val legacy = clip.copy(telemetrySnapshot = snapshot)
        val restored = Json.decodeFromString(CrashClipEntity.serializer(), Json.encodeToString(CrashClipEntity.serializer(), legacy))
        assertEquals("legacy-trip", restored.linkedTripSessionId())
    }
    @Test fun standaloneClipHasNoInventedTrip() {
        assertNull(clip.linkedTripSessionId())
    }
}
