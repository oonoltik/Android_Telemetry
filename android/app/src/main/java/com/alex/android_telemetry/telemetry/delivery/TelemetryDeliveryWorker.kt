package com.alex.android_telemetry.telemetry.delivery

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.alex.android_telemetry.telemetry.trips.finish.FinishRetryScheduler

class TelemetryDeliveryWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = deliveryMutex.withLock { runDelivery() }

    private suspend fun runDelivery(): Result {
        android.util.Log.d(
            "TelemetryWorker",
            "doWork started"
        )
        Log.d(
            "TelemetryDelivery",
            "Worker started workId=$id runAttemptCount=$runAttemptCount"
        )

        return runCatching {
            val graph = TelemetryDeliveryGraph.from(applicationContext)

            var deliveredTotal = 0

            repeat(MAX_RUN_LOOPS) { loopIndex ->
                when (val result = graph.processor.runOnce()) {
                    is DeliveryRunResult.Idle -> {
                        Log.d(
                            "TelemetryDelivery",
                            "Worker idle workId=$id loop=$loopIndex deliveredTotal=$deliveredTotal result=$result"
                        )

                        schedulePendingFinishReports(graph)

                        android.util.Log.d(
                            "TelemetryWorker",
                            "runOnce finished"
                        )

                        Log.d(
                            "TelemetryDelivery",
                            "Worker success workId=$id deliveredTotal=$deliveredTotal"
                        )

                        return Result.success()
                    }

                    is DeliveryRunResult.Blocked -> {
                        schedulePendingFinishReports(graph)
                        // A single named recheck retries itself rather than spawning a new job.
                        if (TelemetryDeliveryScheduler.DRAIN_RECHECK_TAG in tags) return Result.retry()
                        TelemetryDeliveryScheduler(applicationContext).scheduleDrainRecheck()
                        return Result.success()
                    }
                    is DeliveryRunResult.Progress -> {
                        deliveredTotal += result.deliveredCount

                        Log.d(
                            "TelemetryDelivery",
                            "Worker progress workId=$id loop=$loopIndex deliveredTotal=$deliveredTotal result=$result"
                        )
                    }
                }
            }

            schedulePendingFinishReports(graph)

            Log.d(
                "TelemetryDelivery",
                "Worker maxLoopsReached workId=$id deliveredTotal=$deliveredTotal"
            )

            android.util.Log.d(
                "TelemetryWorker",
                "runOnce finished"
            )

            // The run limit is a scheduling boundary, not a drained queue.
            if (TelemetryDeliveryScheduler.DRAIN_RECHECK_TAG in tags) Result.retry()
            else {
                TelemetryDeliveryScheduler(applicationContext).scheduleDrainRecheck()
                Result.success()
            }
        }.getOrElse {
            if (it is CancellationException) throw it
            Log.e(
                "TelemetryDelivery",
                "Worker failed workId=$id runAttemptCount=$runAttemptCount",
                it
            )
            Result.retry()
        }
    }

    private fun schedulePendingFinishReports(graph: TelemetryDeliveryGraph) {
        if (graph.tripRepository.hasPendingFinishes()) FinishRetryScheduler(applicationContext).scheduleImmediate()
    }

    private companion object {
        const val MAX_RUN_LOOPS = 100
        val deliveryMutex = Mutex()
    }
}