package com.alex.android_telemetry.telemetry.service

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import com.alex.android_telemetry.TelemetryAppGraph
import com.alex.android_telemetry.BuildConfig
import com.alex.android_telemetry.core.di.ServiceLocator
import com.alex.android_telemetry.core.foreground.ForegroundIds
import com.alex.android_telemetry.telemetry.domain.model.TrackingMode
import com.alex.android_telemetry.telemetry.daymonitoring.ChipseeModeStore
import com.alex.android_telemetry.telemetry.daymonitoring.DayMonitoringStateStore
import com.alex.android_telemetry.telemetry.runtime.toSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch


class TelemetryForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val initialized = CompletableDeferred<Unit>()
    private val voiceAnnouncer by lazy { TripVoiceAnnouncer(applicationContext) }

    private val appGraph: TelemetryAppGraph by lazy {
        TelemetryAppGraph.get(applicationContext)
    }

    override fun onCreate() {
        super.onCreate()

        startForeground(
            ForegroundIds.TELEMETRY_NOTIFICATION_ID,
            ServiceLocator.appContainer.notificationFactory.buildIdleNotification()
        )

        // Startup recovery must run before standby monitoring can save IDLE
        // and overwrite an unclosed trip from the previous power cycle.
        serviceScope.launch {
            try {
                appGraph.facade.restore()
                if (appGraph.facade.observeState().value.sessionId == null &&
                    DayMonitoringStateStore(applicationContext).load().autoStartedTripActive
                ) {
                    appGraph.dayMonitoringManager.markTripStoppedFromService()
                }
            } catch (t: Throwable) {
                Log.e("TelemetryService", "Early trip recovery failed; durable journal retained", t)
            } finally {
                appGraph.dayMonitoringManager.start()
                initialized.complete(Unit)
            }
        }

        // A separate low-cost status loop must not interrupt telemetry capture.
        serviceScope.launch {
            initialized.await()
            while (isActive) {
                delay(5_000L)
                if (BuildConfig.USES_GMS_ACTIVITY_RECOGNITION ||
                    ChipseeModeStore(applicationContext).isBenchMode()
                ) continue
                runCatching {
                    voiceAnnouncer.poll(appGraph.facade.observeState().value)
                }.onFailure { Log.w("ChipseeVoice", "voice poll skipped", it) }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            TelemetryServiceActions.ACTION_START_TRIP -> handleStartTrip(intent)
            TelemetryServiceActions.ACTION_STOP_TRIP -> handleStopTrip()
            TelemetryServiceActions.ACTION_RECOVER_TRIP -> handleRecoverTrip()

            TelemetryServiceActions.ACTION_ENABLE_DAY_MONITORING -> handleEnableDayMonitoring()
            TelemetryServiceActions.ACTION_DISABLE_DAY_MONITORING -> handleDisableDayMonitoring()
            TelemetryServiceActions.ACTION_AUTO_START_TRIP -> handleAutoStartTrip()
            TelemetryServiceActions.ACTION_AUTO_STOP_TRIP -> handleAutoStopTrip()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        voiceAnnouncer.release()
        appGraph.dayMonitoringManager.stop()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun handleStartTrip(intent: Intent) {
        val trackingMode = runCatching {
            TrackingMode.valueOf(
                intent.getStringExtra(TelemetryServiceActions.EXTRA_TRACKING_MODE).orEmpty()
            )
        }.getOrDefault(TrackingMode.SINGLE_TRIP)

        serviceScope.launch {
            initialized.await()
            val before = appGraph.facade.observeState().value.sessionId
            appGraph.facade.startTrip(mode = trackingMode)
            val startedSession = appGraph.facade.observeState().value.sessionId
            if (startedSession != before && !BuildConfig.USES_GMS_ACTIVITY_RECOGNITION &&
                !ChipseeModeStore(applicationContext).isBenchMode()
            ) {
                voiceAnnouncer.tripStarted(startedSession)
            }
            appGraph.dayMonitoringManager.markTripStoppedFromService()

            startForeground(
                ForegroundIds.TELEMETRY_NOTIFICATION_ID,
                ServiceLocator.appContainer.notificationFactory.buildActiveTripNotification(
                    appGraph.facade.observeState().value.toSnapshot()
                )
            )
        }
    }

    private fun handleStopTrip() {
        serviceScope.launch {
            initialized.await()
            startForeground(
                ForegroundIds.TELEMETRY_NOTIFICATION_ID,
                ServiceLocator.appContainer.notificationFactory.buildStoppingNotification(
                    appGraph.facade.observeState().value.toSnapshot()
                )
            )

            appGraph.facade.stopTrip()
            appGraph.dayMonitoringManager.markTripStoppedFromService()
            keepMonitoringOrStop()
        }
    }

    private fun handleRecoverTrip() {
        serviceScope.launch {
            initialized.await()
            appGraph.facade.restore()
            appGraph.recoveryUxStore.markTelemetryRestored()
            appGraph.recoveryUxStore.markReplayResumed()

            startForeground(
                ForegroundIds.TELEMETRY_NOTIFICATION_ID,
                ServiceLocator.appContainer.notificationFactory.buildReplayingNotification(
                    appGraph.facade.observeState().value.toSnapshot()
                )
            )
        }
    }

    private fun handleEnableDayMonitoring() {
        serviceScope.launch {
            initialized.await()
            appGraph.dayMonitoringManager.enable()
            startForeground(
                ForegroundIds.TELEMETRY_NOTIFICATION_ID,
                ServiceLocator.appContainer.notificationFactory.buildDayMonitoringNotification()
            )
            Log.d("TelemetryService", "day monitoring enabled")
        }
    }

    private fun handleDisableDayMonitoring() {
        serviceScope.launch {
            initialized.await()
            appGraph.dayMonitoringManager.disable()
            startForeground(
                ForegroundIds.TELEMETRY_NOTIFICATION_ID,
                ServiceLocator.appContainer.notificationFactory.buildIdleNotification()
            )
            Log.d("TelemetryService", "day monitoring disabled")
        }
    }

    private fun handleAutoStartTrip() {
        serviceScope.launch {
            initialized.await()
            val before = appGraph.facade.observeState().value.sessionId
            appGraph.facade.startTrip(mode = TrackingMode.DAY_MONITORING)
            val startedSession = appGraph.facade.observeState().value.sessionId
            if (startedSession != before && !BuildConfig.USES_GMS_ACTIVITY_RECOGNITION &&
                !ChipseeModeStore(applicationContext).isBenchMode()
            ) {
                voiceAnnouncer.tripStarted(startedSession)
            }
            appGraph.dayMonitoringManager.markAutoTripStartedFromService()

            startForeground(
                ForegroundIds.TELEMETRY_NOTIFICATION_ID,
                ServiceLocator.appContainer.notificationFactory.buildActiveTripNotification(
                    appGraph.facade.observeState().value.toSnapshot()
                )
            )

            Log.d("TelemetryService", "auto trip started")
        }
    }

    private fun handleAutoStopTrip() {
        serviceScope.launch {
            initialized.await()
            startForeground(
                ForegroundIds.TELEMETRY_NOTIFICATION_ID,
                ServiceLocator.appContainer.notificationFactory.buildStoppingNotification(
                    appGraph.facade.observeState().value.toSnapshot()
                )
            )

            appGraph.facade.stopTrip()
            appGraph.dayMonitoringManager.markTripStoppedFromService()

            Log.d("TelemetryService", "auto trip stopped")
            keepMonitoringOrStop()
        }
    }

    private fun keepMonitoringOrStop() {
        if (BuildConfig.USES_GMS_ACTIVITY_RECOGNITION) {
            stopSelf()
            return
        }
        if (DayMonitoringStateStore(applicationContext).load().enabled &&
            !ChipseeModeStore(applicationContext).isBenchMode()
        ) {
            startForeground(
                ForegroundIds.TELEMETRY_NOTIFICATION_ID,
                ServiceLocator.appContainer.notificationFactory.buildDayMonitoringNotification()
            )
        } else {
            stopSelf()
        }
    }
}