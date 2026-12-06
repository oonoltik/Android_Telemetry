package com.alex.android_telemetry.telemetry.delivery

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

class TelemetryDeliveryScheduler(
    private val context: Context,
) {
    fun scheduleImmediate() {
        val request = OneTimeWorkRequestBuilder<TelemetryDeliveryWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()

        Log.d(
            "TelemetryDelivery",
            "scheduleImmediate() workId=${request.id}"
        )

        WorkManager.getInstance(context).enqueueUniqueWork(
            IMMEDIATE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request,
        )
    }

    fun scheduleImmediateDebug() {
        val request = OneTimeWorkRequestBuilder<TelemetryDeliveryWorker>()
            .build()

        Log.d(
            "TelemetryDelivery",
            "scheduleImmediateDebug() workId=${request.id}"
        )

        WorkManager.getInstance(context).enqueueUniqueWork(
            IMMEDIATE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request,
        )
    }


    fun scheduleDrainRecheck(delayMs: Long = 3_000L) {
        val request = OneTimeWorkRequestBuilder<TelemetryDeliveryWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()

        Log.d(
            "TelemetryDelivery",
            "scheduleDrainRecheck() workId=${request.id} delayMs=$delayMs"
        )

        WorkManager.getInstance(context).enqueue(request)
    }

    fun schedulePeriodic() {
        Log.d("TelemetryDelivery", "schedulePeriodic()")

        val request = PeriodicWorkRequestBuilder<TelemetryDeliveryWorker>(15, TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()

        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    companion object {
        private const val IMMEDIATE_WORK_NAME = "telemetry_delivery_immediate"
        private const val PERIODIC_WORK_NAME = "telemetry_delivery_periodic"
    }
}