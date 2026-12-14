package com.alex.android_telemetry.telemetry.runtime

import com.alex.android_telemetry.telemetry.domain.model.ActivitySample
import com.alex.android_telemetry.telemetry.domain.model.LocationFix
import com.alex.android_telemetry.telemetry.domain.model.MotionVector
import kotlinx.datetime.Instant
import org.junit.Test
import org.junit.Assert.*

class AndroidDrivingEligibilityTest {
    private val now=Instant.fromEpochSeconds(1800000000)
    private val car=ActivitySample(now,"automotive","high")
    private val fix=LocationFix(now,52.0,4.0,horizontalAccuracyM=4.0,speedMS=12.0,speedAccuracyMS=.3)
    private val vector=MotionVector(aLongG=.03,aLatG=.02,aVertG=.01,speedMS=12.0)
    @Test fun requiresVehicleFreshGpsAndValidReference() {
        assertTrue(AndroidDrivingEligibility.permits(now,car,fix,true,vector))
        for(kind in listOf("walking","running","cycling","stationary","unknown"))
            assertFalse(AndroidDrivingEligibility.permits(now,car.copy(dominant=kind),fix,true,vector))
        assertFalse(AndroidDrivingEligibility.permits(now,car.copy(confidence="low"),fix,true,vector))
        assertFalse(AndroidDrivingEligibility.permits(now,car,fix,false,vector))
        assertFalse(AndroidDrivingEligibility.permits(now,car,fix.copy(speedMS=null),true,vector))
        assertFalse(AndroidDrivingEligibility.permits(now,car,fix.copy(speedAccuracyMS=null),true,vector))
        assertFalse(AndroidDrivingEligibility.permits(now,car,fix.copy(timestamp=Instant.fromEpochSeconds(1799999994)),true,vector))
        assertFalse(AndroidDrivingEligibility.permits(now,car,fix,true,vector.copy(aLatG=null)))
    }
}
