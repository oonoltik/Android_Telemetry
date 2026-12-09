package com.alex.android_telemetry

import android.app.Application
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.work.WorkManager
import com.alex.android_telemetry.core.di.AppContainer
import com.alex.android_telemetry.core.di.ServiceLocator
import com.alex.android_telemetry.core.foreground.NotificationChannels
import com.alex.android_telemetry.telemetry.delivery.TelemetryDeliveryScheduler
import com.alex.android_telemetry.telemetry.trips.finish.FinishRetryScheduler

class TelemetryApplication : Application() {
    lateinit var appContainer: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        appContainer = AppContainer(applicationContext = this)
        ServiceLocator.init(appContainer)
        NotificationChannels.create(this)
        com.alex.android_telemetry.telemetry.analytics.UsageAnalytics.initialize(this)
        com.alex.android_telemetry.telemetry.analytics.OperationalUsage.initialize(this)
        appContainer.tripRecoveryManager.onAppStarted()

        TelemetryDeliveryScheduler(this).scheduleImmediate()
        TelemetryDeliveryScheduler(this).schedulePeriodic()
        FinishRetryScheduler(this).scheduleImmediate()
        pruneLegacyCompletedWork()
    }

    private fun pruneLegacyCompletedWork() {
        val prefs = getSharedPreferences("work_history_maintenance", MODE_PRIVATE)
        if (prefs.getBoolean("legacy_drain_pruned_v1", false)) return
        // WorkManager prunes only finished work without unfinished dependents.
        // Never manipulate its internal database or delete trip/analytics payloads.
        val operation = WorkManager.getInstance(this).pruneWork()
        operation.result.addListener({
            runCatching {
                operation.result.get()
                prefs.edit().putBoolean("legacy_drain_pruned_v1", true).apply()
                Log.i("WorkHistoryMaintenance", "Completed-work pruning succeeded")
            }.onFailure { Log.w("WorkHistoryMaintenance", "Completed-work pruning failed", it) }
        }, ContextCompat.getMainExecutor(this))
    }
}