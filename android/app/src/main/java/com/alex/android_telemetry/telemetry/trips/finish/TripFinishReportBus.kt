package com.alex.android_telemetry.telemetry.trips.finish

import com.alex.android_telemetry.telemetry.trips.api.TripReportDto
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

object TripFinishReportBus {
    private val mutableReports = MutableSharedFlow<TripReportDto>(extraBufferCapacity = 8)

    val reports: SharedFlow<TripReportDto> = mutableReports.asSharedFlow()

    suspend fun emit(report: TripReportDto) {
        mutableReports.emit(report)
    }
}
