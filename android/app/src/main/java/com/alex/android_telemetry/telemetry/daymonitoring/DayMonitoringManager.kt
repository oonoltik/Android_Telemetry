package com.alex.android_telemetry.telemetry.daymonitoring

import android.util.Log
import com.alex.android_telemetry.telemetry.domain.FinishReason
import com.alex.android_telemetry.sensors.api.ActivityRecognitionSource
import com.alex.android_telemetry.telemetry.domain.model.ActivitySample
import com.alex.android_telemetry.telemetry.runtime.TelemetryFacade
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

class DayMonitoringManager(
    private val scope: CoroutineScope,
    private val activityRecognitionSource: ActivityRecognitionSource,
    private val telemetryFacade: TelemetryFacade,
    private val stateStore: DayMonitoringStateStore,
    private val tripGate: ActivityRecognitionTripGate = ActivityRecognitionTripGate(),
    private val onAutoStartRequested: suspend () -> Unit,
    private val onAutoStopRequested: suspend (FinishReason) -> Unit,
) {
    private var collectionJob: Job? = null
    @Volatile private var transitionRequested = false

    fun isEnabled(): Boolean = stateStore.load().enabled

    fun start() {
        if (collectionJob != null) return

        scope.launch {
            syncRuntimeState()
            if (isEnabled()) activityRecognitionSource.start()
        }

        collectionJob = activityRecognitionSource.samples
            .onEach { sample ->
                handleSample(sample)
            }
            .launchIn(scope)
    }

    fun stop() {
        collectionJob?.cancel()
        collectionJob = null
        tripGate.reset()
        transitionRequested = false
        if (telemetryFacade.observeState().value.sessionId == null) {
            scope.launch { activityRecognitionSource.stop() }
        }
    }

    fun enable() {
        stateStore.setEnabled(true)
        scope.launch {
            syncRuntimeState()
            if (isEnabled()) activityRecognitionSource.start()
        }
        Log.d("DayMonitoring", "enabled=true")
    }

    suspend fun disable() {
        stateStore.setEnabled(false)
        tripGate.reset()

        val dmState = stateStore.load()
        val runtime = telemetryFacade.observeState().value
        val currentSessionId = runtime.sessionId
        if (dmState.autoStartedTripActive && currentSessionId != null && dmState.autoStartedSessionId == currentSessionId) {
            transitionRequested = true
            onAutoStopRequested(FinishReason.MONITORING_DISABLED)
        } else {
            stateStore.markAutoTripStopped()
            transitionRequested = false
            if (currentSessionId == null) activityRecognitionSource.stop()
        }
        syncRuntimeState()

        Log.d("DayMonitoring", "enabled=false")
    }

    suspend fun markAutoTripStartedFromService() {
        val currentState = telemetryFacade.observeState().value
        if (currentState.trackingMode == com.alex.android_telemetry.telemetry.domain.model.TrackingMode.DAY_MONITORING && currentState.sessionId != null) {
            stateStore.markAutoTripStarted(currentState.sessionId)
        }
        transitionRequested = false
        syncRuntimeState()
    }

    suspend fun markTripStoppedFromService() {
        stateStore.markAutoTripStopped()
        tripGate.reset()
        transitionRequested = false
        syncRuntimeState()
        if (isEnabled()) activityRecognitionSource.start()
    }

    private suspend fun handleSample(sample: ActivitySample) {
        // Active trips already collect these samples in TelemetryRuntime.
        val dmState = stateStore.load()
        if (!dmState.enabled || transitionRequested) return

        val runtime = telemetryFacade.observeState().value
        val currentSessionId = runtime.sessionId
        if (runtime.telemetryMode == com.alex.android_telemetry.telemetry.domain.model.TelemetryMode.FINISHING) return

        val decision = tripGate.evaluate(
            sample = sample,
            tripIsActive = currentSessionId != null,
            tripWasAutoStarted = dmState.autoStartedTripActive,
            manualTripActive = isManualTripActive(
                currentSessionId = currentSessionId,
                dmState = dmState,
            ),
        )

        when (decision) {
            DayMonitoringDecision.None -> Unit

            DayMonitoringDecision.AutoStart -> {
                if (currentSessionId == null) {
                    Log.d(
                        "DayMonitoring",
                        "AUTO_START activity=${sample.dominant} confidence=${sample.confidence}"
                    )
                    transitionRequested = true
                    try { onAutoStartRequested() } catch (e: Exception) {
                        transitionRequested = false
                        Log.e("DayMonitoring", "auto start request failed", e)
                    }
                }
            }

            DayMonitoringDecision.AutoStop -> {
                if (currentSessionId != null && dmState.autoStartedTripActive) {
                    Log.d(
                        "DayMonitoring",
                        "AUTO_STOP activity=${sample.dominant} confidence=${sample.confidence} sessionId=$currentSessionId"
                    )
                    transitionRequested = true
                    try { onAutoStopRequested(FinishReason.AUTO_STOP) } catch (e: Exception) {
                        transitionRequested = false
                        Log.e("DayMonitoring", "auto stop request failed", e)
                    }
                }
            }
        }
    }

    private suspend fun syncRuntimeState() {
        val dmState = stateStore.load()
        telemetryFacade.setDayMonitoringState(
            enabled = dmState.enabled,
            autoTripActive = dmState.autoStartedTripActive,
            autoStartedSessionId = dmState.autoStartedSessionId,
        )
    }

    private fun isManualTripActive(
        currentSessionId: String?,
        dmState: DayMonitoringState,
    ): Boolean {
        val sessionId = currentSessionId ?: return false
        if (!dmState.autoStartedTripActive) return true
        return dmState.autoStartedSessionId != sessionId
    }
}