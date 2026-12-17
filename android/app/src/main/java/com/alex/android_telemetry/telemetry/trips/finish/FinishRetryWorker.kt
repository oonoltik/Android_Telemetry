package com.alex.android_telemetry.telemetry.trips.finish

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import com.alex.android_telemetry.telemetry.delivery.TelemetryDeliveryGraph
import com.alex.android_telemetry.telemetry.trips.finish.TripFinishReportBus

class FinishRetryWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        return runCatching {
            Log.d("TelemetryTrip", "FinishRetryWorker started")

            val graph = TelemetryDeliveryGraph.from(applicationContext)
            val reports = graph.tripRepository.retryPendingFinishes()
            reports.forEach { report ->
                Log.d(
                    "TelemetryTrip",
                    "FinishRetryWorker emitting pending finish report sessionId=${report.sessionId}"
                )
                TripFinishReportBus.emit(report)
            }

            if (graph.tripRepository.hasPendingFinishes()) {
                if (graph.reconcileRuReceipts()) {
                    com.alex.android_telemetry.telemetry.delivery.TelemetryDeliveryScheduler(applicationContext).scheduleImmediate()
                }
                if (FinishRetryScheduler.RECHECK_TAG in tags) return Result.retry()
                FinishRetryScheduler(applicationContext).scheduleRecheck()
            }
            Result.success()
        }.getOrElse {
            if (it is CancellationException) throw it
            Log.e("TelemetryTrip", "FinishRetryWorker failed", it)
            Result.retry()
        }
    }
}