package com.alex.android_telemetry.telemetry.trips.finish

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.alex.android_telemetry.telemetry.delivery.TelemetryDeliveryGraph
import com.alex.android_telemetry.telemetry.trips.finish.TripFinishReportBus
import com.alex.android_telemetry.telemetry.trips.storage.PendingTripFinishStore
import kotlinx.serialization.json.Json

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

            // KEEP policies do not enqueue another run while this worker runs.
            // Returning success with unconfirmed finishes would strand the
            // durable queue indefinitely after a temporary EU mismatch.
            val pending = PendingTripFinishStore(
                applicationContext,
                Json { ignoreUnknownKeys = true },
            ).getAll()
            if (pending.isNotEmpty()) {
                Log.w(
                    "TelemetryTrip",
                    "FinishRetryWorker: unconfirmed finishes remain=" + pending.size + "; retry with backoff",
                )
                Result.retry()
            } else {
                Result.success()
            }
        }.getOrElse {
            Log.e("TelemetryTrip", "FinishRetryWorker failed", it)
            Result.retry()
        }
    }
}