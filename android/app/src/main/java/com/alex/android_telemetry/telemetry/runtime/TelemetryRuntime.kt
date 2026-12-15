package com.alex.android_telemetry.telemetry.runtime

import android.util.Log

import com.alex.android_telemetry.sensors.api.AccelerometerSource
import com.alex.android_telemetry.sensors.api.DeviceStateSource
import com.alex.android_telemetry.sensors.api.GyroscopeSource
import com.alex.android_telemetry.sensors.api.HeadingSource
import com.alex.android_telemetry.sensors.api.LocationSource
import com.alex.android_telemetry.sensors.api.NetworkStateSource

import com.alex.android_telemetry.telemetry.batching.TelemetryBatchBuilder
import com.alex.android_telemetry.telemetry.batching.TelemetryFrameAssembler
import com.alex.android_telemetry.telemetry.detectors.AccelEventDetector
import com.alex.android_telemetry.telemetry.detectors.BrakeEventDetector
import com.alex.android_telemetry.telemetry.detectors.MotionVectorComputer
import com.alex.android_telemetry.telemetry.detectors.RoadAnomalyDetector
import com.alex.android_telemetry.telemetry.detectors.TelemetryEventDetector
import com.alex.android_telemetry.telemetry.detectors.TurnEventDetector
import com.alex.android_telemetry.telemetry.domain.TripRepository
import com.alex.android_telemetry.telemetry.domain.FinishReason
import com.alex.android_telemetry.telemetry.domain.model.ActivitySample
import com.alex.android_telemetry.telemetry.domain.model.DeviceStateSnapshot
import com.alex.android_telemetry.telemetry.domain.model.HeadingSample
import com.alex.android_telemetry.telemetry.domain.model.ImuSample
import com.alex.android_telemetry.telemetry.domain.model.LocationFix
import com.alex.android_telemetry.telemetry.domain.model.NetworkStateSnapshot
import com.alex.android_telemetry.telemetry.domain.model.TelemetryMode
import com.alex.android_telemetry.telemetry.domain.model.TrackingMode
import com.alex.android_telemetry.telemetry.domain.model.TripRuntimeState
import com.alex.android_telemetry.telemetry.domain.policy.EventThresholdResolver
import com.alex.android_telemetry.telemetry.ingest.TelemetryBatchEnqueuer
import com.alex.android_telemetry.telemetry.trips.api.ClientAggDto
import com.alex.android_telemetry.telemetry.trips.api.ClientTripMetricsDto
import com.alex.android_telemetry.telemetry.batching.LegacyBatchSequenceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.datetime.Instant

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

import com.alex.android_telemetry.telemetry.domain.TripFinishResult
import com.alex.android_telemetry.telemetry.domain.model.TripFinishUiState

import com.alex.android_telemetry.telemetry.domain.model.AltimeterSample
import com.alex.android_telemetry.telemetry.domain.model.PedometerSample
import com.alex.android_telemetry.telemetry.domain.model.ScreenInteractionSample

import com.alex.android_telemetry.sensors.api.ActivityRecognitionSource
import com.alex.android_telemetry.sensors.api.AltimeterSource
import com.alex.android_telemetry.sensors.api.PedometerSource
import com.alex.android_telemetry.sensors.api.ScreenInteractionSource

import kotlin.math.abs

import com.alex.android_telemetry.telemetry.domain.model.TelemetryEventType
import com.alex.android_telemetry.telemetry.dashcam.DashcamTelemetrySessionSnapshotStore


interface TripRuntimeStateStore {
    suspend fun save(state: TripRuntimeState)
    suspend fun restore(): TripRuntimeState?
    suspend fun clear()
}

class InMemoryTripRuntimeStateStore : TripRuntimeStateStore {
    private var state: TripRuntimeState? = null
    override suspend fun save(state: TripRuntimeState) { this.state = state }
    override suspend fun restore(): TripRuntimeState? = state
    override suspend fun clear() { state = null }
}

sealed interface TripLifecycleDecision {
    data object StartCollection : TripLifecycleDecision
    data object ContinueCollection : TripLifecycleDecision
    data object PauseCollection : TripLifecycleDecision
    data object FinishTrip : TripLifecycleDecision
    data object Ignore : TripLifecycleDecision
}
class LegacyTripStateMachine {
    fun start(mode: TrackingMode, now: Instant): TripRuntimeState = TripRuntimeState(
        sessionId = java.util.UUID.randomUUID().toString(),
        trackingMode = mode,
        telemetryMode = TelemetryMode.COLLECTING,
        startedAt = now,
        lastSampleAt = now,
        isForegroundCollection = true,
    )

    fun pause(state: TripRuntimeState): TripRuntimeState =
        state.copy(telemetryMode = TelemetryMode.PAUSED)

    fun resume(state: TripRuntimeState): TripRuntimeState =
        state.copy(telemetryMode = TelemetryMode.COLLECTING)

    fun finish(state: TripRuntimeState, now: Instant): TripRuntimeState =
        state.copy(
            telemetryMode = TelemetryMode.FINISHING,
            pendingFinish = false,
            finishUiState = TripFinishUiState.FINISHING_IN_PROGRESS,
            lastFinishError = null,
            lastTripReport = null,
            lastSampleAt = now,
        )

    fun stop(): TripRuntimeState = TripRuntimeState()
}


class TelemetryOrchestrator(
    private val scope: CoroutineScope,
    private val deviceIdProvider: () -> String,
    private val driverIdProvider: () -> String?,
    private val transportModeProvider: () -> String?,
    private val tripRepository: TripRepository,
    private val accelerometerSource: AccelerometerSource,
    private val gyroscopeSource: GyroscopeSource,
    private val locationSource: LocationSource,
    private val headingSource: HeadingSource?,
    private val deviceStateSource: DeviceStateSource,
    private val networkStateSource: NetworkStateSource,
    private val activityRecognitionSource: ActivityRecognitionSource,
    private val pedometerSource: PedometerSource,
    private val altimeterSource: AltimeterSource,
    private val screenInteractionSource: ScreenInteractionSource,
    private val thresholdResolver: EventThresholdResolver,
    private val frameAssembler: TelemetryFrameAssembler,
    private val motionVectorComputer: MotionVectorComputer,
    private val batchBuilder: TelemetryBatchBuilder,

    private val batchEnqueuer: TelemetryBatchEnqueuer,
    private val outboxRepository: com.alex.android_telemetry.telemetry.ingest.repository.TelemetryOutboxRepository,
    private val tripDeliveryStatsStore: com.alex.android_telemetry.telemetry.trips.storage.TripDeliveryStatsStore,
    private val runtimeStateStore: TripRuntimeStateStore,
    private val stateMachine: LegacyTripStateMachine = LegacyTripStateMachine(),
    private val batchSequenceStore: LegacyBatchSequenceStore,
    private val onAutoStopEvidence: (String, String) -> Unit = { _, _ -> },
) {
    private val roadDetector = RoadAnomalyDetector { thresholdResolver.getEffectiveThresholds() }
    private val detectors: List<TelemetryEventDetector> = listOf(
        AccelEventDetector { thresholdResolver.getEffectiveThresholds() },
        BrakeEventDetector { thresholdResolver.getEffectiveThresholds() },
        TurnEventDetector { thresholdResolver.getEffectiveThresholds() },
        roadDetector,
    )

    private val mutableState = MutableStateFlow(TripRuntimeState())
    val state: StateFlow<TripRuntimeState> = mutableState.asStateFlow()

    private var latestAccel: ImuSample? = null
    private var latestGyro: ImuSample? = null
    private var latestLocation: LocationFix? = null
    private var latestHeading: HeadingSample? = null
    private var latestDeviceState: DeviceStateSnapshot? = null
    private var latestNetworkState: NetworkStateSnapshot? = null
    private var latestActivity: ActivitySample? = null

    private var latestPedometer: PedometerSample? = null
    private var latestAltimeter: AltimeterSample? = null
    private var latestScreenInteraction: ScreenInteractionSample? = null

    // TelemetryFrame creation is driven by one canonical stream only.
    // Raw gyro/location callbacks update the latest snapshots but never create frames.
    private var lastCanonicalFrameAtMs: Long? = null

    private val manualFinishEvidence = ManualFinishEvidence()
    private val autoFinishEvidence = AutoFinishEvidence()
    private var lastAutoStopRequestMs: Long? = null
    private var lastStillnessDiagnosticMs = Long.MIN_VALUE
    private var stillnessMotionWindowMs: Long? = null
    private var stillnessMaxAccel = 0.0
    private var stillnessMaxRotation = 0.0


    private var collectionJob: Job? = null
    private val flushMutex = Mutex()
    private val recordingMutex = Mutex()
    private val tripMetricsAccumulator = TripMetricsAccumulator()

    private suspend fun shouldResumeCollectedSession(
        restoredState: TripRuntimeState,
        now: Instant,
    ): Boolean {
        val sessionId = restoredState.sessionId
        val startedAt = restoredState.startedAt

        if (sessionId.isNullOrBlank()) {
            Log.d("TelemetryTrip", "restoreGuard(): reject, missing sessionId")
            return false
        }

        if (restoredState.telemetryMode != TelemetryMode.COLLECTING) {
            Log.d(
                "TelemetryTrip",
                "restoreGuard(): reject, telemetryMode=${restoredState.telemetryMode} sessionId=$sessionId"
            )
            return false
        }

        if (startedAt == null) {
            Log.d("TelemetryTrip", "restoreGuard(): reject, missing startedAt sessionId=$sessionId")
            return false
        }

        val ageSec =
            ((now.toEpochMilliseconds() - startedAt.toEpochMilliseconds()).coerceAtLeast(0L)) / 1000.0

        val deliveredBatches = runCatching {
            tripDeliveryStatsStore.get(sessionId).deliveredBatches
        }.getOrElse {
            Log.e("TelemetryTrip", "restoreGuard(): deliveryStats read failed sessionId=$sessionId", it)
            0
        }

        val sessionQueued = runCatching {
            outboxRepository.countUndeliveredForSession(sessionId)
        }.getOrElse {
            Log.e("TelemetryTrip", "restoreGuard(): outbox count failed sessionId=$sessionId", it)
            0
        }

        Log.d(
            "TelemetryTrip",
            "restoreGuard(): inspect sessionId=$sessionId ageSec=$ageSec deliveredBatches=$deliveredBatches sessionQueued=$sessionQueued"
        )

        if (ageSec > MAX_RESTORE_SESSION_AGE_SEC) {
            Log.d(
                "TelemetryTrip",
                "restoreGuard(): reject, too old sessionId=$sessionId ageSec=$ageSec"
            )
            return false
        }

        if (deliveredBatches <= 0 && sessionQueued <= 0) {
            Log.d(
                "TelemetryTrip",
                "restoreGuard(): reject, no delivered and no queued data sessionId=$sessionId"
            )
            return false
        }

        Log.d(
            "TelemetryTrip",
            "restoreGuard(): accept sessionId=$sessionId deliveredBatches=$deliveredBatches sessionQueued=$sessionQueued"
        )
        return true
    }

    private suspend fun detachFromStaleActiveSession(restoredState: TripRuntimeState) {
        val sessionId = restoredState.sessionId

        Log.w(
            "TelemetryTrip",
            "restoreGuard(): detaching from stale active runtime sessionId=$sessionId"
        )

        mutableState.emit(stateMachine.stop())
        runtimeStateStore.clear()
        batchSequenceStore.reset()

        collectionJob?.cancel()
        collectionJob = null

        accelerometerSource.stop()
        gyroscopeSource.stop()
        locationSource.stop()
        headingSource?.stop()

        val sessionQueued = runCatching {
            if (sessionId.isNullOrBlank()) 0 else outboxRepository.countUndeliveredForSession(sessionId)
        }.getOrDefault(0)

        Log.d(
            "TelemetryTrip",
            "restoreGuard(): runtime detached only, queued batches preserved sessionId=$sessionId sessionQueued=$sessionQueued"
        )
    }

    private suspend fun logOutboxBeforeNewTripStart() {
        val totalQueued = runCatching {
            outboxRepository.countAll()
        }.getOrElse {
            Log.e("TelemetryTrip", "startTrip(): failed to read totalQueued", it)
            -1
        }

        Log.d(
            "TelemetryTrip",
            "startTrip(): proceeding even with old outbox tail totalQueued=$totalQueued"
        )
    }

    suspend fun restore(now: Instant = kotlinx.datetime.Clock.System.now()) {
        val restoredState = runtimeStateStore.restore()

        if (restoredState == null) {
            Log.d("TelemetryTrip", "restore(): nothing to restore")
            return
        }

        Log.d(
            "TelemetryTrip",
            "restore(): found state telemetryMode=${restoredState.telemetryMode} sessionId=${restoredState.sessionId} startedAt=${restoredState.startedAt}"
        )

        if (restoredState.sessionId != null && restoredState.telemetryMode == TelemetryMode.COLLECTING) {
            val shouldResume = shouldResumeCollectedSession(
                restoredState = restoredState,
                now = now,
            )

            if (!shouldResume) {
                detachFromStaleActiveSession(restoredState)
                Log.d(
                    "TelemetryTrip",
                    "restore(): skipped auto resume for sessionId=${restoredState.sessionId}, queued batches kept"
                )
                return
            }

            mutableState.emit(restoredState)
            lastCanonicalFrameAtMs = null
            startSourcesIfNeeded()
            subscribeIfNeeded()

            Log.d(
                "TelemetryTrip",
                "restore(): sources started and subscriptions attached sessionId=${restoredState.sessionId}"
            )

            Log.d(
                "TelemetryTrip",
                "restore(): resumed collecting sessionId=${restoredState.sessionId}"
            )
            return
        }

        mutableState.emit(restoredState)
        Log.d(
            "TelemetryTrip",
            "restore(): restored passive state=${restoredState.telemetryMode} sessionId=${restoredState.sessionId}"
        )
    }

    suspend fun startTrip(
        mode: TrackingMode = TrackingMode.SINGLE_TRIP,
        now: Instant = kotlinx.datetime.Clock.System.now(),
    ) {
        val current = state.value

        if (current.sessionId != null && (current.telemetryMode == TelemetryMode.COLLECTING ||
                    current.telemetryMode == TelemetryMode.FINISHING)) {
            Log.d(
                "TelemetryTrip",
                "startTrip(): ignored, already collecting sessionId=${current.sessionId}"
            )
            return
        }

        val previousSessionId = current.sessionId
        val previousMode = current.telemetryMode

        val previousSessionQueued = runCatching {
            previousSessionId?.let { outboxRepository.countUndeliveredForSession(it) } ?: 0
        }.getOrElse {
            Log.e(
                "TelemetryTrip",
                "startTrip(): failed to read previous session queued sessionId=$previousSessionId",
                it
            )
            -1
        }

        Log.d(
            "TelemetryTrip",
            "startTrip(): requested with previousSessionId=$previousSessionId previousTelemetryMode=$previousMode previousSessionQueued=$previousSessionQueued"
        )

        logOutboxBeforeNewTripStart()

        latestAccel = null
        latestGyro = null
        latestLocation = null
        latestHeading = null
        latestDeviceState = null
        latestNetworkState = null
        latestActivity = null
        latestPedometer = null
        latestAltimeter = null
        latestScreenInteraction = null
        lastCanonicalFrameAtMs = null

        batchBuilder.resetWindow()

        batchSequenceStore.reset()

        tripMetricsAccumulator.reset()
        roadDetector.clearBuffer()

        manualFinishEvidence.reset()
        autoFinishEvidence.reset()
        lastAutoStopRequestMs = null
        stillnessMotionWindowMs = null
        stillnessMaxAccel = 0.0; stillnessMaxRotation = 0.0
        lastStillnessDiagnosticMs = Long.MIN_VALUE

        val started = stateMachine.start(mode, now).copy(dayMonitoringEnabled = current.dayMonitoringEnabled)
        mutableState.emit(started)
        runtimeStateStore.save(started)
        com.alex.android_telemetry.telemetry.analytics.OperationalUsage.begin(started.sessionId)
        com.alex.android_telemetry.telemetry.analytics.UsageAnalytics.record("trip_started", trip = started.sessionId, kind = started.trackingMode?.name?.lowercase())

        startSourcesIfNeeded()
        subscribeIfNeeded()

        Log.d(
            "TelemetryTrip",
            "startTrip(): sources started and subscriptions attached sessionId=${started.sessionId}"
        )

        Log.d(
            "TelemetryTrip",
            "startTrip(): started new sessionId=${started.sessionId} replacingPreviousSessionId=$previousSessionId oldSessionQueued=$previousSessionQueued"
        )

        scope.launch {
            runCatching {
                val startedSessionId = started.sessionId ?: return@runCatching
                val totalQueued = outboxRepository.countAll()
                val sessionQueued = outboxRepository.countUndeliveredForSession(startedSessionId)

                Log.d(
                    "TelemetryTrip",
                    "outbox@start sessionId=$startedSessionId totalQueued=$totalQueued sessionQueued=$sessionQueued"
                )
            }.onFailure {
                Log.e("TelemetryTrip", "outbox@start failed", it)
            }
        }
    }

    suspend fun stopTrip(reason: FinishReason, now: Instant = kotlinx.datetime.Clock.System.now()) =
        finishTripInternal(reason, now, null, null)

    private suspend fun finishTripInternal(
        reason: FinishReason, now: Instant, expectedSessionId: String?,
        manualDecision: ManualFinishEvidence.Decision?,
    ) {
        Log.d("TelemetryTrip", "stopTrip() CALLED")

        val current = state.value
        val sessionId = current.sessionId
        val driverId = driverIdProvider()?.trim().orEmpty()
        val deviceId = deviceIdProvider()
        val transportMode = transportModeProvider()

        if (sessionId.isNullOrBlank() || current.telemetryMode == TelemetryMode.FINISHING) {
            Log.d("TelemetryTrip", "stopTrip(): ignored, no active session or already finishing")
            return
        }

        Log.d(
            "TelemetryTrip",
            "stopTrip(): sessionId=$sessionId driverId=$driverId deviceId=$deviceId trackingMode=${current.trackingMode} transportMode=$transportMode"
        )

        // Freeze after the in-progress canonical frame and its enqueue.
        val finishingState = recordingMutex.withLock {
            val latest = state.value
            if (latest.sessionId != sessionId || latest.telemetryMode == TelemetryMode.FINISHING ||
                (expectedSessionId != null && latest.sessionId != expectedSessionId)) return
            manualFinishEvidence.reset()
            autoFinishEvidence.reset()
            lastAutoStopRequestMs = null
            stateMachine.finish(latest, now).also {
                mutableState.emit(it)
                runtimeStateStore.save(it)
            }
        }
        com.alex.android_telemetry.telemetry.analytics.OperationalUsage.end()
        com.alex.android_telemetry.telemetry.analytics.UsageAnalytics.record("trip_stopped", trip = sessionId, kind = current.trackingMode?.name?.lowercase(), result = reason.wireValue, durationMs = current.startedAt?.let { (now.toEpochMilliseconds() - it.toEpochMilliseconds()).coerceAtLeast(0L) })

        Log.d("TelemetryTrip", "stopTrip(): stopping sensors sessionId=$sessionId")
        accelerometerSource.stop()
        gyroscopeSource.stop()
        locationSource.stop()
        headingSource?.stop()
        if (!current.dayMonitoringEnabled) activityRecognitionSource.stop()
        pedometerSource.stop()
        altimeterSource.stop()
        screenInteractionSource.stop()

        // Persist the final window before sending finish or releasing this session.
        try {
            flushNowForState(finishingState, now)
        } catch (t: Throwable) {
            Log.e("TelemetryTrip", "Final telemetry persistence failed", t)
            mutableState.emit(state.value.copy(
                finishUiState = TripFinishUiState.FINISH_FAILED,
                lastFinishError = "Final telemetry persistence failed",
            ))
            throw t
        }
        val expectedBatches = batchSequenceStore.current()

        var finalUiState = TripFinishUiState.IDLE
        var finalPendingFinish = false
        var finalReport: com.alex.android_telemetry.telemetry.trips.api.TripReportDto? = null
        var finalError: String? = null

        if (driverId.isNotBlank()) {
            val tripDurationSec = current.startedAt?.let { startedAt ->
                ((now.toEpochMilliseconds() - startedAt.toEpochMilliseconds()).coerceAtLeast(0L)) / 1000.0
            }

            // Recover from Room, not the volatile accumulator. The final window
            // has already been persisted. Read one envelope at a time.
            val clientMetrics = try { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val durable = DurableTripMetrics(sessionId, deviceId, driverId, expectedBatches)
                var after = 0L
                var complete = true
                while (true) {
                    val row = outboxRepository.nextRegularForMetrics(sessionId, after) ?: break
                    after = row.id
                    if (!durable.add(row.payloadJson, row.batchId, row.batchSeq)) {
                        complete = false
                        break
                    }
                }
                if (complete) durable.finish(state.value.distanceM) else null
            } } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                Log.e("TelemetryTrip","Durable metric reconstruction failed; report without score",e)
                null
            }

            Log.d(
                "TelemetryTrip",
                "FINAL CLIENT METRICS: durableComplete=${clientMetrics != null} distanceM=${state.value.distanceM} brake=${clientMetrics?.brake?.count} accel=${clientMetrics?.accel?.count} road=${clientMetrics?.road?.count} turn=${clientMetrics?.turn?.count}"
            )

            Log.d(
                "TelemetryTrip",
                "stopTrip(): dispatch finish sessionId=$sessionId tripDurationSec=$tripDurationSec"
            )

            val command = com.alex.android_telemetry.telemetry.trips.api.FinishCommand(
                sessionId = sessionId,
                driverId = driverId,
                deviceId = deviceId,
                clientEndedAt = now.toString(),
                trackingMode = current.trackingMode?.toWireValue(),
                transportMode = when (current.trackingMode) {
                    TrackingMode.DAY_MONITORING -> "car"
                    else -> transportMode
                },
                tripDurationSec = tripDurationSec,
                finishReason = reason.wireValue,
                expectedBatchesCount = expectedBatches,
                clientMetrics = clientMetrics,
                tripSummary = null,
                tripMetricsRaw = null,
                deviceContext = null,
                tailActivityContext = kotlinx.serialization.json.buildJsonObject {
                    put("movement_filter_version", kotlinx.serialization.json.JsonPrimitive(1))
                    put("activity_scoring_policy_version", kotlinx.serialization.json.JsonPrimitive(1))
                    put("activity_metric_convention", kotlinx.serialization.json.JsonPrimitive("android_fold_combined"))
                    put("metrics_integrity_version", kotlinx.serialization.json.JsonPrimitive(1))
                    put("metrics_integrity_status", kotlinx.serialization.json.JsonPrimitive(if(clientMetrics!=null) "durable_complete" else "incomplete"))
                    manualDecision?.let { decision ->
                        put("manual_finish_activity", kotlinx.serialization.json.JsonPrimitive(decision.activity.name.lowercase()))
                        val key = if (decision.activity == ManualFinishEvidence.Activity.STATIONARY)
                            "stationary_started_at" else "non_driving_tail_started_at"
                        put(key, kotlinx.serialization.json.JsonPrimitive(decision.since.toString()))
                    }
                },
            )

            when (val finishResult = tripRepository.finishTrip(command)) {
                is TripFinishResult.Sent -> {
                    finalUiState = TripFinishUiState.FINISHED_WITH_REPORT
                    finalPendingFinish = false
                    finalReport = finishResult.report
                    finalError = null

                    Log.d(
                        "TelemetryTrip",
                        "stopTrip(): finish sent sessionId=$sessionId reportSessionId=${finishResult.report.sessionId}"
                    )
                }

                is TripFinishResult.Queued -> {
                    finalUiState = TripFinishUiState.FINISH_QUEUED
                    finalPendingFinish = true
                    finalReport = finishResult.placeholderReport
                    finalError = finishResult.reason

                    Log.w(
                        "TelemetryTrip",
                        "stopTrip(): finish queued sessionId=$sessionId reason=${finishResult.reason}"
                    )
                }

                is TripFinishResult.Failed -> {
                    finalUiState = TripFinishUiState.FINISH_FAILED
                    finalPendingFinish = false
                    finalReport = null
                    finalError = finishResult.message

                    Log.e(
                        "TelemetryTrip",
                        "stopTrip(): finish failed sessionId=$sessionId error=${finishResult.message}",
                        finishResult.error
                    )
                }
            }
        } else {
            finalUiState = TripFinishUiState.FINISH_FAILED
            finalPendingFinish = false
            finalError = "driver_id missing"

            Log.w("TelemetryTrip", "stopTrip(): finish skipped, driverId missing sessionId=$sessionId")
        }

        val stoppedState = stateMachine.stop().copy(
            dayMonitoringEnabled = state.value.dayMonitoringEnabled,
            pendingFinish = finalPendingFinish,
            finishUiState = finalUiState,
            lastTripReport = finalReport,
            lastFinishError = finalError,
        )

        // Reset before publishing idle, never in a delayed coroutine.
        runtimeStateStore.clear()
        batchSequenceStore.reset()
        latestActivity = null
        latestPedometer = null
        latestAltimeter = null
        latestScreenInteraction = null
        lastCanonicalFrameAtMs = null
        val oldCollection = collectionJob
        collectionJob = null
        mutableState.emit(stoppedState)
        oldCollection?.cancel()
        Log.d("TelemetryTrip", "stopTrip(): completed sessionId=$sessionId expectedBatches=$expectedBatches finalFlush=true")

    }



    suspend fun pauseCollection() {
        val updated = stateMachine.pause(state.value)
        mutableState.emit(updated)
        runtimeStateStore.save(updated)
    }

    suspend fun resumeCollection() {
        val updated = stateMachine.resume(state.value)
        mutableState.emit(updated)
        runtimeStateStore.save(updated)
    }

    suspend fun setDayMonitoringState(
        enabled: Boolean,
        autoTripActive: Boolean,
        autoStartedSessionId: String?,
    ) {
        val updated = state.value.copy(
            dayMonitoringEnabled = enabled,
            dayMonitoringAutoTripActive = autoTripActive,
            dayMonitoringAutoStartedSessionId = autoStartedSessionId,
        )
        mutableState.emit(updated)
        runtimeStateStore.save(updated)
    }

    suspend fun flushNow(now: Instant = kotlinx.datetime.Clock.System.now()) {
        flushNowForState(state.value, now)
    }

    private suspend fun flushNowForState(
        current: TripRuntimeState,
        now: Instant = kotlinx.datetime.Clock.System.now(),
    ) {
        flushMutex.withLock {
            flushBatchLocked(current = current, now = now, trigger = "forced")
        }
    }

    private suspend fun flushIfNeededForState(
        current: TripRuntimeState,
        now: Instant,
    ) {
        flushMutex.withLock {
            if (!batchBuilder.shouldFlush(now)) {
                return@withLock
            }

            Log.d(
                "TelemetryTrip",
                "onCanonicalFrameTick(): shouldFlush=true sessionId=${current.sessionId} now=$now"
            )

            flushBatchLocked(current = current, now = now, trigger = "policy")
        }
    }

    /**
     * Must only be called while [flushMutex] is held.
     * This keeps policy check + flush atomic relative to forced/final flushes.
     */
    private suspend fun flushBatchLocked(
        current: TripRuntimeState,
        now: Instant,
        trigger: String,
    ) {
        Log.d(
            "TelemetryTrip",
            "flushNow(): entered sessionId=${current.sessionId} trigger=$trigger"
        )
        val sessionId = current.sessionId ?: return

        val batch = batchBuilder.flush(
            deviceId = deviceIdProvider(),
            driverId = driverIdProvider(),
            sessionId = sessionId,
            trackingMode = current.trackingMode,
            transportMode = when (current.trackingMode) {
                TrackingMode.DAY_MONITORING -> "car"
                else -> transportModeProvider()
            },
            latestDeviceState = latestDeviceState,
            latestNetworkState = latestNetworkState,
            headingSummary = latestHeading,
            activitySummary = latestActivity,
            thresholds = thresholdResolver.getEffectiveThresholds(),
            now = now,
        )

        if (batch == null) {
            Log.d("TelemetryTrip", "flushNow(): no batch produced sessionId=$sessionId")
            return
        }

        val frames = batch.frames

        if (frames.isEmpty()) {
            Log.d(
                "TelemetryTrip",
                "batch stats: batchSeq=${batch.batchSeq} frames=0 events=${batch.events.size}"
            )
        } else {
            val maxLong = frames.maxOf { abs(it.motionVector?.aLongG ?: 0.0) }
            val maxLat = frames.maxOf { abs(it.motionVector?.aLatG ?: 0.0) }
            val maxVert = frames.maxOf { abs(it.motionVector?.aVertG ?: 0.0) }

            Log.d(
                "TelemetryTrip",
                "batch stats: batchSeq=${batch.batchSeq} maxLong=%.3f maxLat=%.3f maxVert=%.3f frames=${frames.size} events=${batch.events.size}"
                    .format(maxLong, maxLat, maxVert)
            )
        }

        tripMetricsAccumulator.addEvents(batch.events)

        Log.d(
            "TelemetryTrip",
            "trip metrics accumulator: brake=${tripMetricsAccumulator.brake.count} accel=${tripMetricsAccumulator.accel.count} road=${tripMetricsAccumulator.road.count} turn=${tripMetricsAccumulator.turn.count}"
        )

        Log.d(
            "TelemetryTrip",
            "flushNow(): enqueue batch sessionId=${batch.sessionId} batchId=${batch.batchId} batchSeq=${batch.batchSeq} frames=${batch.frames.size} events=${batch.events.size} motionActivity=${batch.motionActivitySummary != null} activityContext=${batch.activityContextSummary != null} pedometer=${batch.pedometerSummary != null} altimeter=${batch.altimeterSummary != null} screen=${batch.screenInteractionContextSummary != null}"
        )

        batchEnqueuer.enqueue(batch)
    }


    suspend fun recordActivitySample(sample: ActivitySample) {
        recordingMutex.withLock {
            if (state.value.telemetryMode != TelemetryMode.COLLECTING) return
            latestActivity = sample
            if (state.value.trackingMode == TrackingMode.SINGLE_TRIP) manualFinishEvidence.observeActivity(sample)
            if (state.value.trackingMode == TrackingMode.DAY_MONITORING) autoFinishEvidence.observeActivity(sample)
            batchBuilder.addActivitySample(sample)
            val updated = state.value.copy(lastSampleAt = sample.timestamp)
            mutableState.emit(updated)
            runtimeStateStore.save(updated)
        }
    }

    suspend fun recordPedometerSample(sample: PedometerSample): Unit = recordingMutex.withLock {
        if (state.value.telemetryMode == TelemetryMode.COLLECTING) {
            latestPedometer = sample
            batchBuilder.addPedometerSample(sample)
        }
    }

    suspend fun recordAltimeterSample(sample: AltimeterSample): Unit = recordingMutex.withLock {
        if (state.value.telemetryMode == TelemetryMode.COLLECTING) {
            latestAltimeter = sample
            batchBuilder.addAltimeterSample(sample)
        }
    }

    suspend fun recordScreenInteractionSample(sample: ScreenInteractionSample): Unit = recordingMutex.withLock {
        if (state.value.telemetryMode == TelemetryMode.COLLECTING) {
            latestScreenInteraction = sample
            batchBuilder.addScreenInteractionSample(sample)
        }
    }

    private suspend fun startSourcesIfNeeded() {
        accelerometerSource.start()
        gyroscopeSource.start()
        locationSource.start()
        headingSource?.start()
        activityRecognitionSource.start()
        pedometerSource.start()
        altimeterSource.start()
        screenInteractionSource.start()
    }

    private fun subscribeIfNeeded() {
        if (collectionJob != null) return

        collectionJob = scope.launch {
            accelerometerSource.samples.onEach { sample ->
                // Never carry missing/invalid acceleration axes from a previous frame.
                latestAccel = sample

                // The accelerometer stream is the only canonical TelemetryFrame clock.
                // Gyro/location callbacks only refresh their latest snapshots.
                if (shouldEmitCanonicalFrame(sample.timestamp)) {
                    onCanonicalFrameTick(sample.timestamp)?.let { (session, decision) ->
                        Log.d("TelemetryTrip", "manualAutoFinish(): confirmed activity=${decision.activity} thresholdMs=${decision.activity.thresholdMs}")
                        finishTripInternal(FinishReason.AUTO_STOP, kotlinx.datetime.Clock.System.now(), session, decision)
                    }
                }
            }.launchIn(this)

            gyroscopeSource.samples.onEach { sample ->
                latestGyro = latestGyro.merge(sample)
            }.launchIn(this)

            locationSource.fixes.onEach { fix ->
                val candidate = recordingMutex.withLock {
                    val current = state.value
                    if (current.telemetryMode != TelemetryMode.COLLECTING) return@withLock null
                    updateDistance(fix)
                    latestLocation = fix
                    updateRuntimeLocationState(fix)
                    if (current.trackingMode == TrackingMode.SINGLE_TRIP && current.sessionId != null) {
                        manualFinishEvidence.observeFix(fix, kotlinx.datetime.Clock.System.now())?.let { current.sessionId to it }
                    } else null
                }
                candidate?.let { (session, decision) ->
                    Log.d("TelemetryTrip", "manualAutoFinish(): confirmed activity=${decision.activity} thresholdMs=${decision.activity.thresholdMs}")
                    finishTripInternal(FinishReason.AUTO_STOP, kotlinx.datetime.Clock.System.now(), session, decision)
                }
            }.launchIn(this)

            headingSource?.samples?.onEach { sample ->
                latestHeading = sample
            }?.launchIn(this)

            deviceStateSource.snapshots.onEach { latestDeviceState = it }.launchIn(this)
            networkStateSource.snapshots.onEach { latestNetworkState = it }.launchIn(this)

            activityRecognitionSource.samples.onEach { sample ->
                recordActivitySample(sample)
            }.launchIn(this)

            pedometerSource.samples.onEach { sample ->
                recordPedometerSample(sample)
            }.launchIn(this)

            altimeterSource.samples.onEach { sample ->
                recordAltimeterSample(sample)
            }.launchIn(this)

            screenInteractionSource.samples.onEach { sample ->
                recordScreenInteractionSample(sample)
            }.launchIn(this)
        }
    }

    private fun shouldEmitCanonicalFrame(timestamp: Instant): Boolean {
        val nowMs = timestamp.toEpochMilliseconds()
        val previousMs = lastCanonicalFrameAtMs

        if (previousMs != null) {
            val elapsedMs = nowMs - previousMs
            if (elapsedMs in 0 until CANONICAL_FRAME_PERIOD_MS) {
                return false
            }
        }

        lastCanonicalFrameAtMs = nowMs
        return true
    }

    private suspend fun onCanonicalFrameTick(now: Instant): Pair<String, ManualFinishEvidence.Decision>? = recordingMutex.withLock {
        val current = state.value
        if (current.telemetryMode != TelemetryMode.COLLECTING) return@withLock null
        var stillnessDecision: ManualFinishEvidence.Decision? = null
        if (current.trackingMode == TrackingMode.SINGLE_TRIP || current.trackingMode == TrackingMode.DAY_MONITORING) {
            val t = now.toEpochMilliseconds()
            val accel = latestAccel
            val gyro = latestGyro
            fun norm(x: Double?, y: Double?, z: Double?): Double =
                if (x != null && y != null && z != null && x.isFinite() && y.isFinite() && z.isFinite())
                    kotlin.math.sqrt(x*x+y*y+z*z) else Double.POSITIVE_INFINITY
            val a = if (accel != null && t-accel.timestamp.toEpochMilliseconds() in 0L..1000L)
                norm(accel.accelX,accel.accelY,accel.accelZ) else Double.POSITIVE_INFINITY
            val r = if (gyro != null && t-gyro.timestamp.toEpochMilliseconds() in -100L..1000L)
                norm(gyro.gyroX,gyro.gyroY,gyro.gyroZ) else Double.POSITIVE_INFINITY
            val start = stillnessMotionWindowMs ?: t.also { stillnessMotionWindowMs = it }
            stillnessMaxAccel = maxOf(stillnessMaxAccel,a)
            stillnessMaxRotation = maxOf(stillnessMaxRotation,r)
            if (t-start>=1000) {
                val wall = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
                val fresh = wall-t in -1000L..3000L
                val av = if (fresh) stillnessMaxAccel else Double.POSITIVE_INFINITY
                val rv = if (fresh) stillnessMaxRotation else Double.POSITIVE_INFINITY
                if (current.trackingMode == TrackingMode.SINGLE_TRIP) {
                    stillnessDecision = manualFinishEvidence.observeMotion(av,rv,now)
                } else {
                    val decision = autoFinishEvidence.evaluate(now,av,rv,latestLocation)
                    val sid = current.sessionId
                    if (fresh && decision != null && sid != null &&
                        (lastAutoStopRequestMs?.let { t-it>=10_000 } ?: true)) {
                        lastAutoStopRequestMs = t
                        Log.d("TelemetryTrip","[AUTO_FUSED_STOP] activity=$decision sessionId=$sid")
                        // Request normal service-owned STOP after leaving the
                        // recording lock; guard against a superseded session.
                        scope.launch {
                            if (state.value.sessionId == sid && state.value.telemetryMode == TelemetryMode.COLLECTING) {
                                runCatching { onAutoStopEvidence(sid,decision) }
                                    .onFailure { Log.e("TelemetryTrip","Fused STOP request failed",it) }
                            }
                        }
                    }
                }
                stillnessMotionWindowMs = null
                stillnessMaxAccel = 0.0; stillnessMaxRotation = 0.0
                if (current.trackingMode == TrackingMode.SINGLE_TRIP && (lastStillnessDiagnosticMs==Long.MIN_VALUE || t-lastStillnessDiagnosticMs>=60_000)) {
                    Log.d("TelemetryTrip","[MANUAL_STILLNESS] ${manualFinishEvidence.stationaryDiagnostic}")
                    lastStillnessDiagnosticMs = t
                }
            }
        }

        com.alex.android_telemetry.telemetry.analytics.OperationalUsage.tick(current.sessionId, now, latestLocation, latestNetworkState, latestDeviceState)
        val imu = mergeImu(latestAccel, latestGyro)
        val motion = if (latestAccel?.referenceFrameValid == true)
            motionVectorComputer.compute(imu, latestLocation)
        else com.alex.android_telemetry.telemetry.domain.model.MotionVector(speedMS=latestLocation?.speedMS)
        val eligible = AndroidDrivingEligibility.permits(now, latestActivity, latestLocation,
            latestAccel?.referenceFrameValid == true, motion)

        if (!eligible) roadDetector.clearBuffer()
        if (eligible) detectors.forEach { detector ->
            detector.detect(motion, now)?.let { event ->
                batchBuilder.addEvent(event)

                DashcamTelemetrySessionSnapshotStore.recordEvent(
                    event,
                )

                mutableState.emit(state.value.copy(lastEventAt = event.timestamp))
            }
        }

        val frame = frameAssembler.assemble(
            timestamp = now,
            location = latestLocation,
            imu = imu,
            heading = latestHeading,
            deviceState = latestDeviceState,
            networkState = latestNetworkState,
            motionVector = motion,
        ).copy(drivingEligible=eligible)
        batchBuilder.addFrame(frame)

        DashcamTelemetrySessionSnapshotStore.recordFrame(
            frame,
        )

        val updated = state.value.copy(
            lastSampleAt = now,
            lastLocationAt = latestLocation?.timestamp ?: state.value.lastLocationAt,
            currentSpeedMS = latestLocation?.speedMS,
        )
        mutableState.emit(updated)
        runtimeStateStore.save(updated)

        flushIfNeededForState(current = current, now = now)
        current.sessionId?.let { sid -> stillnessDecision?.let { sid to it } }
    }

    private suspend fun updateRuntimeLocationState(fix: LocationFix) {
        val current = state.value
        if (current.telemetryMode != TelemetryMode.COLLECTING) return

        val updated = current.copy(
            lastLocationAt = fix.timestamp,
            currentSpeedMS = fix.speedMS,
        )
        mutableState.emit(updated)
        runtimeStateStore.save(updated)
    }

    private fun updateDistance(fix: LocationFix) {
        val previous = latestLocation ?: return
        val segmentMeters = ConfirmedGPSDistance.segmentMeters(previous, fix)
        val updated = state.value.copy(distanceM = state.value.distanceM + segmentMeters)
        mutableState.value = updated
    }

    private fun mergeImu(accel: ImuSample?, gyro: ImuSample?): ImuSample? {
        if (accel == null && gyro == null) return null
        val ts = accel?.timestamp ?: gyro!!.timestamp
        return ImuSample(
            timestamp = ts,
            accelX = accel?.accelX,
            accelY = accel?.accelY,
            accelZ = accel?.accelZ,
            gyroX = gyro?.gyroX,
            gyroY = gyro?.gyroY,
            gyroZ = gyro?.gyroZ,
        )
    }
}

class TelemetryFacade(
    private val orchestrator: TelemetryOrchestrator,
) {
    fun observeState(): StateFlow<TripRuntimeState> = orchestrator.state

    suspend fun restore() = orchestrator.restore()

    suspend fun startTrip(
        mode: TrackingMode = TrackingMode.SINGLE_TRIP,
    ) = orchestrator.startTrip(mode = mode)

    suspend fun stopTrip(reason: FinishReason) = orchestrator.stopTrip(reason)

    suspend fun pauseCollection() = orchestrator.pauseCollection()

    suspend fun resumeCollection() = orchestrator.resumeCollection()

    suspend fun flushNow() = orchestrator.flushNow()

    suspend fun setDayMonitoringState(
        enabled: Boolean,
        autoTripActive: Boolean,
        autoStartedSessionId: String?,
    ) = orchestrator.setDayMonitoringState(
        enabled = enabled,
        autoTripActive = autoTripActive,
        autoStartedSessionId = autoStartedSessionId,
    )

    suspend fun recordActivitySample(sample: ActivitySample) =
        orchestrator.recordActivitySample(sample)

    suspend fun recordPedometerSample(sample: PedometerSample) =
        orchestrator.recordPedometerSample(sample)

    suspend fun recordAltimeterSample(sample: AltimeterSample) =
        orchestrator.recordAltimeterSample(sample)

    suspend fun recordScreenInteractionSample(sample: ScreenInteractionSample) =
        orchestrator.recordScreenInteractionSample(sample)
}
private fun ImuSample?.merge(newValue: ImuSample): ImuSample =
    ImuSample(
        timestamp = newValue.timestamp,
        accelX = newValue.accelX ?: this?.accelX,
        accelY = newValue.accelY ?: this?.accelY,
        accelZ = newValue.accelZ ?: this?.accelZ,
        gyroX = newValue.gyroX ?: this?.gyroX,
        gyroY = newValue.gyroY ?: this?.gyroY,
        gyroZ = newValue.gyroZ ?: this?.gyroZ,
    )

private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val r = 6_371_000.0
    val dLat = Math.toRadians(lat2 - lat1)
    val dLon = Math.toRadians(lon2 - lon1)
    val a = kotlin.math.sin(dLat / 2) * kotlin.math.sin(dLat / 2) +
            kotlin.math.cos(Math.toRadians(lat1)) * kotlin.math.cos(Math.toRadians(lat2)) *
            kotlin.math.sin(dLon / 2) * kotlin.math.sin(dLon / 2)
    val c = 2 * kotlin.math.atan2(kotlin.math.sqrt(a), kotlin.math.sqrt(1 - a))
    return r * c
}

private data class TripEventAgg(
    var count: Int = 0,
    var sumIntensity: Double = 0.0,
    var maxIntensity: Double = 0.0,
) {
    fun add(intensity: Double) {
        val safeIntensity = abs(intensity)
        count += 1
        sumIntensity += safeIntensity
        if (safeIntensity > maxIntensity) {
            maxIntensity = safeIntensity
        }
    }

    fun reset() {
        count = 0
        sumIntensity = 0.0
        maxIntensity = 0.0
    }

    fun toDto(distanceKm: Double): ClientAggDto {
        val safeDistanceKm = distanceKm.takeIf { it > 0.0 } ?: 0.0

        return ClientAggDto(
            count = count,
            sumIntensity = sumIntensity,
            maxIntensity = maxIntensity,
            countPerKm = if (safeDistanceKm > 0.0) count / safeDistanceKm else 0.0,
            sumPerKm = if (safeDistanceKm > 0.0) sumIntensity / safeDistanceKm else 0.0,
        )
    }
}

private class TripMetricsAccumulator {
    val brake = TripEventAgg()
    val accel = TripEventAgg()
    val road = TripEventAgg()
    val turn = TripEventAgg()

    fun addEvents(events: List<com.alex.android_telemetry.telemetry.domain.model.DetectedTelemetryEvent>) {
        events.forEach { event ->
            when (event.type) {
                TelemetryEventType.BRAKE,
                TelemetryEventType.BRAKE_IN_TURN -> brake.add(event.intensity)

                TelemetryEventType.ACCEL,
                TelemetryEventType.ACCEL_IN_TURN -> accel.add(event.intensity)

                TelemetryEventType.TURN -> turn.add(event.intensity)

                TelemetryEventType.ROAD_ANOMALY -> road.add(event.intensity)

                TelemetryEventType.CRASH -> Unit
            }
        }
    }

    fun reset() {
        brake.reset()
        accel.reset()
        road.reset()
        turn.reset()
    }
}

private fun buildClientTripMetrics(
    distanceM: Double,
    accumulator: TripMetricsAccumulator,
): ClientTripMetricsDto {
    val distanceKm = distanceM / 1000.0

    return ClientTripMetricsDto(
        tripDistanceM = distanceM,
        tripDistanceKmFromGps = distanceKm,
        brake = accumulator.brake.toDto(distanceKm),
        accel = accumulator.accel.toDto(distanceKm),
        road = accumulator.road.toDto(distanceKm),
        turn = accumulator.turn.toDto(distanceKm),
    )
}

private const val CANONICAL_FRAME_PERIOD_MS = 20L // 50 Hz maximum
private const val MAX_RESTORE_SESSION_AGE_SEC = 60 * 60.0

private fun TrackingMode.toWireValue(): String = when (this) {
    TrackingMode.SINGLE_TRIP -> "single_trip"
    TrackingMode.DAY_MONITORING -> "day_monitoring"
}