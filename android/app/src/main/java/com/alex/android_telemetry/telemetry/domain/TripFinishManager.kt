package com.alex.android_telemetry.telemetry.domain

import android.os.Build
import android.util.Log
import com.alex.android_telemetry.BuildConfig
import com.alex.android_telemetry.telemetry.math.NumericSanitizer
import com.alex.android_telemetry.telemetry.trips.api.ClientAggDto
import com.alex.android_telemetry.telemetry.trips.api.ClientTripMetricsDto
import com.alex.android_telemetry.telemetry.trips.api.DeviceMetaDto
import com.alex.android_telemetry.telemetry.trips.api.FinishCommand
import com.alex.android_telemetry.telemetry.trips.api.PendingTripFinishDto
import com.alex.android_telemetry.telemetry.trips.api.TripApi
import com.alex.android_telemetry.telemetry.trips.api.TripCoreDto
import com.alex.android_telemetry.telemetry.trips.api.TripMetricsRawDto
import com.alex.android_telemetry.telemetry.trips.api.TripReportDto
import com.alex.android_telemetry.telemetry.trips.api.TripSummaryPayloadDto
import com.alex.android_telemetry.telemetry.trips.finish.FinishRetryGateway
import com.alex.android_telemetry.telemetry.trips.storage.PendingTripFinishGateway
import com.alex.android_telemetry.telemetry.trips.storage.TripDeliveryStatsReader
import com.alex.android_telemetry.telemetry.trips.storage.TripDeliveryDrainPriorityGateway
import kotlinx.datetime.Clock
import java.util.Locale
import kotlinx.coroutines.sync.Mutex
import java.util.TimeZone
import kotlin.math.exp

interface PendingTelemetryBatchesReader {
    suspend fun countUndeliveredForSession(sessionId: String): Int
}

class TripFinishManager(
    private val tripApi: TripApi,
    private val pendingStore: PendingTripFinishGateway,
    private val deliveryStatsStore: TripDeliveryStatsReader,
    private val finishRetryScheduler: FinishRetryGateway,
    private val pendingBatchesReader: PendingTelemetryBatchesReader? = null,
    private val deliveryDrainPriorityStore: TripDeliveryDrainPriorityGateway? = null,
) {
    // All manager instances in this app process share one finish lock.
    // A second retry worker re-reads the queue after the first has completed.
    private companion object { val finishGate = Mutex() }

    private suspend fun <T> serialized(action: suspend () -> T): T {
        finishGate.lock()
        try { return action() } finally { finishGate.unlock() }
    }

    suspend fun finishTrip(command: FinishCommand): TripFinishResult =
        serialized { finishTripLocked(command) }

    private suspend fun finishTripLocked(command: FinishCommand): TripFinishResult {
        // Persist a finish intent before reading stats or calling the network.
        // An abrupt power cut must leave a retryable record.
        val pending = pendingStore.getBySessionId(command.sessionId)
            ?: buildPending(command).also { pendingStore.upsert(it) }
        val deliveredBatches = deliveryStatsStore.getDeliveredBatches(command.sessionId)
        val undeliveredBatches =
            pendingBatchesReader?.countUndeliveredForSession(command.sessionId) ?: 0

        Log.d(
            "TelemetryTrip",
            "finishTrip(): sessionId=${command.sessionId} deliveredBatches=$deliveredBatches queuedBecauseNoDeliveredBatches=${pending.queuedBecauseNoDeliveredBatches} retryCount=${pending.retryCount}"
        )

        if (deliveredBatches <= 0) {
            val queued = pending.copy(
                queuedBecauseNoDeliveredBatches = true,
                lastError = "No delivered ingest batches yet",
            )

            pendingStore.upsert(queued)

            Log.w(
                "TelemetryTrip",
                "finishTrip(): queued pending finish sessionId=${queued.sessionId} deliveredBatches=$deliveredBatches queuedBecauseNoDeliveredBatches=${queued.queuedBecauseNoDeliveredBatches} retryCount=${queued.retryCount}"
            )

            finishRetryScheduler.scheduleImmediate()

            return TripFinishResult.Queued(
                placeholderReport = queuedReport(command),
                reason = "waiting_for_first_delivered_batch"
            )
        }

        return try {
            Log.d(
                "TelemetryTrip",
                "finishTrip(): sending immediately sessionId=${pending.sessionId} deliveredBatches=$deliveredBatches retryCount=${pending.retryCount}"
            )

            val report = performFinishTripLocked(
                pending = pending,
                attempt = 0,
                storePendingOnFailure = true,
            )

            TripFinishResult.Sent(report)
        } catch (t: Throwable) {
            val failed = (pendingStore.getBySessionId(command.sessionId) ?: pending).copy(
                lastError = t.message,
                queuedBecauseNoDeliveredBatches = false,
            )

            pendingStore.upsert(failed)

            Log.e(
                "TelemetryTrip",
                "finishTrip(): send failed, stored pending sessionId=${failed.sessionId} deliveredBatches=$deliveredBatches queuedBecauseNoDeliveredBatches=${failed.queuedBecauseNoDeliveredBatches} retryCount=${failed.retryCount} error=${t.message}",
                t
            )

            finishRetryScheduler.scheduleImmediate()

            TripFinishResult.Queued(
                placeholderReport = queuedReport(command),
                reason = t.message ?: "retryable_finish_error"
            )
        }
    }

    /**
     * Power may have disappeared before a normal stopTrip() could run.
     * Persist a finish request FIRST; network delivery is handled by the
     * existing retry worker. Never depend on connectivity during recovery.
     */
    suspend fun queuePowerLossFinish(command: FinishCommand): TripFinishResult =
        serialized { queuePowerLossFinishLocked(command) }

    private suspend fun queuePowerLossFinishLocked(command: FinishCommand): TripFinishResult {
        require(command.sessionId.isNotBlank() && command.driverId.isNotBlank())
        // Preserve a previously queued finish and its original end timestamp.
        val pending = pendingStore.getBySessionId(command.sessionId)
            ?: buildPending(command).copy(
                queuedBecauseNoDeliveredBatches = true,
                lastError = "Recovered after abrupt power loss",
            ).also { pendingStore.upsert(it) }
        finishRetryScheduler.scheduleImmediate()
        Log.w("TelemetryTrip", "queued durable power-loss finish sessionId=${command.sessionId}")
        return TripFinishResult.Queued(
            placeholderReport = queuedReport(command),
            reason = "power_loss_recovered",
        )
    }

    suspend fun performFinishTrip(
        pending: PendingTripFinishDto,
        attempt: Int = 0,
        storePendingOnFailure: Boolean = true,
    ): TripReportDto = serialized {
        if (pendingStore.getBySessionId(pending.sessionId) == null) {
            pendingStore.upsert(pending)
        }
        performFinishTripLocked(pending, attempt, storePendingOnFailure)
    }

    private suspend fun performFinishTripLocked(
        pending: PendingTripFinishDto,
        attempt: Int = 0,
        storePendingOnFailure: Boolean = true,
    ): TripReportDto {
        Log.d(
            "TelemetryTrip",
            "performFinishTrip(): attemptStart sessionId=${pending.sessionId} retryCount=${pending.retryCount} queuedBecauseNoDeliveredBatches=${pending.queuedBecauseNoDeliveredBatches} attempt=$attempt"
        )

        pendingStore.markAttempt(
            sessionId = pending.sessionId,
            attemptedAt = Clock.System.now().toString(),
            errorMessage = null,
        )

        return try {
            // A successful HTTP POST alone does not prove that EU stored the finish.
            // On retries first check whether a previous attempt was committed:
            // this avoids duplicate POSTs after a lost acknowledgement.
            val alreadyCommitted = if (attempt > 0 || pending.retryCount > 0) {
                runCatching { verifiedFinishReport(pending) }.getOrNull()
            } else {
                null
            }
            val report = alreadyCommitted ?: run {
                tripApi.performFinishTrip(pending)
                // EU may have accepted the request but not persisted an end time.
                // Keep the durable finish pending until the report verifies it.
                verifiedFinishReport(pending)
            }

            Log.d(
                "TelemetryTrip",
                "performFinishTrip(): success sessionId=${pending.sessionId} reportSessionId=${report.sessionId} retryCount=${pending.retryCount}"
            )

            // Preserve absolute delivery priority across the finish transition.
            // This must happen before the pending-finish record is removed, otherwise
            // the just-finished session can briefly lose priority and fall behind the old tail.
            runCatching {
                deliveryDrainPriorityStore?.retain(
                    sessionId = pending.sessionId,
                    driverId = pending.driverId,
                    deviceId = pending.deviceId,
                )
            }.onFailure {
                // The server already ACKed. Do not resend a finish when retaining
                // local drain priority fails.
                Log.e("TelemetryTrip", "Non-fatal drain priority failure after finish ACK", it)
            }

            if (deliveryDrainPriorityStore != null) {
                Log.d(
                    "TelemetryTrip",
                    "performFinishTrip(): drain priority retained sessionId=${pending.sessionId}"
                )
            }

            pendingStore.remove(pending.sessionId)

            Log.d(
                "TelemetryTrip",
                "performFinishTrip(): pending removed sessionId=${pending.sessionId}"
            )

            report
        } catch (t: Throwable) {
            if (storePendingOnFailure) {
                val updated = pending.copy(
                    retryCount = pending.retryCount + 1,
                    lastAttemptAt = Clock.System.now().toString(),
                    lastError = t.message,
                )

                pendingStore.upsert(updated)

                Log.e(
                    "TelemetryTrip",
                    "performFinishTrip(): failed and re-stored pending sessionId=${updated.sessionId} retryCount=${updated.retryCount} queuedBecauseNoDeliveredBatches=${updated.queuedBecauseNoDeliveredBatches} error=${t.message}",
                    t
                )

                finishRetryScheduler.scheduleImmediate()
            } else {
                Log.e(
                    "TelemetryTrip",
                    "performFinishTrip(): failed without storing pending sessionId=${pending.sessionId} retryCount=${pending.retryCount} error=${t.message}",
                    t
                )
            }

            throw t
        }
    }

    suspend fun retryPendingFinishes(): List<TripReportDto> =
        serialized { retryPendingFinishesLocked() }

    private suspend fun retryPendingFinishesLocked(): List<TripReportDto> {
        val items = pendingStore.getAll()
        val reports = mutableListOf<TripReportDto>()

        Log.d(
            "TelemetryTrip",
            "retryPendingFinishes(): foundPending=${items.size}"
        )

        for (item in items) {
            val deliveredBatches = deliveryStatsStore.getDeliveredBatches(item.sessionId)
            val undeliveredBatches =
                pendingBatchesReader?.countUndeliveredForSession(item.sessionId) ?: 0

            Log.d(
                "TelemetryTrip",
                "retryPendingFinishes(): inspecting sessionId=${item.sessionId} deliveredBatches=$deliveredBatches queuedBecauseNoDeliveredBatches=${item.queuedBecauseNoDeliveredBatches} retryCount=${item.retryCount}"
            )

            if (deliveredBatches <= 0) {
                Log.d(
                    "TelemetryTrip",
                    "retryPendingFinishes(): skipped sessionId=${item.sessionId} deliveredBatches=$deliveredBatches queuedBecauseNoDeliveredBatches=${item.queuedBecauseNoDeliveredBatches} retryCount=${item.retryCount}"
                )
                continue
            }

            runCatching {
                performFinishTripLocked(
                    pending = item.copy(queuedBecauseNoDeliveredBatches = false),
                    attempt = item.retryCount + 1,
                    storePendingOnFailure = true,
                )
            }.onSuccess { report ->
                reports += report
            }.onFailure {
                pendingStore.markAttempt(
                    sessionId = item.sessionId,
                    attemptedAt = Clock.System.now().toString(),
                    errorMessage = it.message,
                )

                Log.e(
                    "TelemetryTrip",
                    "retryPendingFinishes(): retry failed sessionId=${item.sessionId} deliveredBatches=$deliveredBatches retryCount=${item.retryCount + 1} error=${it.message}",
                    it
                )
            }
        }

        return reports
    }

    suspend fun retryPendingFinishForSession(sessionId: String): TripReportDto? =
        serialized { retryPendingFinishForSessionLocked(sessionId) }

    private suspend fun retryPendingFinishForSessionLocked(sessionId: String): TripReportDto? {
        val item = pendingStore.getBySessionId(sessionId)

        if (item == null) {
            Log.d(
                "TelemetryTrip",
                "retryPendingFinishForSession(): no pending finish sessionId=$sessionId"
            )
            return null
        }

        val deliveredBatches = deliveryStatsStore.getDeliveredBatches(sessionId)
        val undeliveredBatches =
            pendingBatchesReader?.countUndeliveredForSession(sessionId) ?: 0

        Log.d(
            "TelemetryTrip",
            "retryPendingFinishForSession(): inspecting sessionId=$sessionId deliveredBatches=$deliveredBatches undeliveredBatches=$undeliveredBatches queuedBecauseNoDeliveredBatches=${item.queuedBecauseNoDeliveredBatches} retryCount=${item.retryCount}"
        )

        if (deliveredBatches <= 0) {
            Log.d(
                "TelemetryTrip",
                "retryPendingFinishForSession(): skipped sessionId=$sessionId deliveredBatches=$deliveredBatches"
            )
            return null
        }

        return runCatching {
            performFinishTripLocked(
                pending = item.copy(queuedBecauseNoDeliveredBatches = false),
                attempt = item.retryCount + 1,
                storePendingOnFailure = true,
            )
        }.onFailure {
            pendingStore.markAttempt(
                sessionId = item.sessionId,
                attemptedAt = Clock.System.now().toString(),
                errorMessage = it.message,
            )

            Log.e(
                "TelemetryTrip",
                "retryPendingFinishForSession(): retry failed sessionId=${item.sessionId} deliveredBatches=$deliveredBatches retryCount=${item.retryCount + 1} error=${it.message}",
                it
            )
        }.getOrNull()
    }

    /**
     * EU confirmation is authoritative. HTTP 200, a report for the wrong
     * session, or a report with a missing end timestamp are not acknowledgements.
     * Also wait for all previously accepted RU batches to appear on EU.
     */
    private suspend fun verifiedFinishReport(
        pending: PendingTripFinishDto,
    ): TripReportDto {
        val report = tripApi.fetchTripReport(
            deviceId = pending.deviceId,
            sessionId = pending.sessionId,
            driverId = pending.driverId,
        )
        check(
            report.sessionId == pending.sessionId &&
                report.driverId == pending.driverId &&
                report.deviceId == pending.deviceId
        ) { "EU trip report identity mismatch for " + pending.sessionId }

        val expectedEnd = runCatching {
            kotlinx.datetime.Instant.parse(pending.clientEndedAt)
        }.getOrElse {
            throw IllegalStateException("Invalid persisted finish time for " + pending.sessionId, it)
        }
        val actualEnd = report.clientEndedAt?.let {
            runCatching { kotlinx.datetime.Instant.parse(it) }.getOrNull()
        }
        // Late-arriving batches may legitimately advance the end time on EU.
        // Never require strict equality or move the end backwards.
        check(actualEnd != null && actualEnd >= expectedEnd) {
            "EU has not persisted a sufficient client_ended_at for " + pending.sessionId +
                " (minimum=" + pending.clientEndedAt +
                ", actual=" + report.clientEndedAt + ")"
        }

        val undelivered = pendingBatchesReader
            ?.countUndeliveredForSession(pending.sessionId) ?: 0
        val accepted = deliveryStatsStore.getDeliveredBatches(pending.sessionId)
        check(undelivered == 0 && report.batchesCount >= accepted) {
            "EU trip report needs catch-up for " + pending.sessionId +
                " (outbox=" + undelivered + ", accepted=" + accepted +
                ", reported=" + report.batchesCount + ")"
        }
        return report
    }

    private fun buildPending(command: FinishCommand): PendingTripFinishDto {
        val safeMetrics = command.clientMetrics?.let(::sanitizeMetrics)
        val tripMetricsRaw = safeMetrics?.toTripMetricsRawDto()
        val tripSummary = command.tripSummary ?: safeMetrics?.let {
            publicAlphaSummary(it, command.tripDurationSec)
        }

        return PendingTripFinishDto(
            sessionId = command.sessionId,
            driverId = command.driverId.trim(),
            deviceId = command.deviceId,
            clientEndedAt = command.clientEndedAt,
            createdAt = Clock.System.now().toString(),
            tripCore = TripCoreDto(
                tripId = command.sessionId,
                sessionId = command.sessionId,
                clientEndedAt = command.clientEndedAt,
            ),
            deviceMeta = DeviceMetaDto(
                platform = "Android",
                appVersion = BuildConfig.VERSION_NAME,
                appBuild = BuildConfig.VERSION_CODE.toString(),
                iosVersion = Build.VERSION.RELEASE,
                deviceModel = Build.MODEL,
                locale = Locale.getDefault().toLanguageTag(),
                timezone = TimeZone.getDefault().id,
            ),
            trackingMode = command.trackingMode,
            transportMode = command.transportMode,
            tripDurationSec = command.tripDurationSec?.let { NumericSanitizer.metric(it) },
            finishReason = command.finishReason,
            clientMetrics = safeMetrics,
            tripSummary = tripSummary,
            tripMetricsRaw = tripMetricsRaw,
            deviceContext = command.deviceContext,
            tailActivityContext = command.tailActivityContext,
            appVersion = BuildConfig.VERSION_NAME,
            appBuild = BuildConfig.VERSION_CODE.toString(),
            iosVersion = Build.VERSION.RELEASE,
            deviceModel = Build.MODEL,
            locale = Locale.getDefault().toLanguageTag(),
            timezone = TimeZone.getDefault().id,
        )
    }

    private fun sanitizeMetrics(metrics: ClientTripMetricsDto): ClientTripMetricsDto {
        fun agg(a: ClientAggDto): ClientAggDto {
            return ClientAggDto(
                count = a.count,
                sumIntensity = NumericSanitizer.metric(a.sumIntensity),
                maxIntensity = NumericSanitizer.metric(a.maxIntensity),
                countPerKm = NumericSanitizer.metric(a.countPerKm),
                sumPerKm = NumericSanitizer.metric(a.sumPerKm),
            )
        }

        return ClientTripMetricsDto(
            tripDistanceM = NumericSanitizer.metric(metrics.tripDistanceM),
            tripDistanceKmFromGps = NumericSanitizer.metric(metrics.tripDistanceKmFromGps),
            brake = agg(metrics.brake),
            accel = agg(metrics.accel),
            road = agg(metrics.road),
            turn = agg(metrics.turn),
        )
    }

    private fun ClientTripMetricsDto.toTripMetricsRawDto(): TripMetricsRawDto {
        return TripMetricsRawDto(
            tripDistanceM = tripDistanceM,
            tripDistanceKmFromGps = tripDistanceKmFromGps,
            brake = brake,
            accel = accel,
            turn = turn,
            road = road,
        )
    }

    private fun publicAlphaSummary(
        metrics: ClientTripMetricsDto,
        durationSec: Double?,
    ): TripSummaryPayloadDto {
        fun load(agg: ClientAggDto): Double {
            if (agg.count <= 0) return 0.0
            val mean = agg.sumIntensity / agg.count.toDouble()
            return NumericSanitizer.metric(agg.count.toDouble() * mean * mean)
        }

        val distanceKm = maxOf(0.001, metrics.tripDistanceKmFromGps)
        val tripLoad = load(metrics.brake) + load(metrics.accel) + load(metrics.turn) + load(metrics.road)
        val drivingLoad = NumericSanitizer.metric(tripLoad / distanceKm)
        val scoreV2 = NumericSanitizer.metric(100.0 * exp(-0.15 * drivingLoad), digits = 2)

        val avgSpeedKmh = if (durationSec != null && durationSec > 0.0) {
            val hours = durationSec / 3600.0
            if (hours > 0.0) NumericSanitizer.metric(distanceKm / hours, digits = 2) else 0.0
        } else {
            0.0
        }

        val drivingMode = when {
            avgSpeedKmh >= 60.0 -> "Highway"
            avgSpeedKmh > 0.0 && avgSpeedKmh <= 35.0 -> "City"
            else -> "Mixed"
        }

        return TripSummaryPayloadDto(
            scoreV2 = scoreV2,
            drivingLoad = drivingLoad,
            distanceKm = NumericSanitizer.metric(distanceKm),
            avgSpeedKmh = avgSpeedKmh,
            drivingMode = drivingMode,
            tripDurationSec = NumericSanitizer.metric(durationSec ?: 0.0),
        )
    }

    private fun queuedReport(command: FinishCommand): TripReportDto {
        Log.d(
            "TelemetryTrip",
            "queuedReport(): sessionId=${command.sessionId} deviceId=${command.deviceId}"
        )

        return TripReportDto(
            sessionId = command.sessionId,
            driverId = command.driverId,
            deviceId = command.deviceId,
            clientEndedAt = command.clientEndedAt,
            tripDurationSec = command.tripDurationSec,
            tripScore = 0.0,
            worstBatchScore = 0.0,
            batchesCount = 0,
            samplesCount = 0,
            eventsCount = 0,
        )
    }
}