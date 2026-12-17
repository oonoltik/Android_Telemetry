package com.alex.android_telemetry.telemetry.ingest.repository

import android.util.Log
import com.alex.android_telemetry.telemetry.ingest.storage.TelemetryOutboxDao
import com.alex.android_telemetry.telemetry.ingest.storage.TelemetryOutboxEntity
import kotlinx.datetime.Clock


class TelemetryOutboxRepository(
    private val dao: TelemetryOutboxDao,
    private val clock: Clock = Clock.System,
) {
    suspend fun enqueue(entity: TelemetryOutboxEntity): Boolean {
        val inserted = dao.insertOrIgnore(entity)
        return inserted != -1L
    }

    suspend fun getNextPending(limit: Int): List<TelemetryOutboxEntity> =
        dao.getNextPending(
            limit = limit,
            nowEpochMs = clock.now().toEpochMilliseconds(),
        )

    private fun prioritizeCrashEvents(
        candidates: List<TelemetryOutboxEntity>,
    ): List<TelemetryOutboxEntity> {
        return candidates.sortedWith(
            compareBy<TelemetryOutboxEntity> {
                if (it.batchId.startsWith("crash_event_")) 0 else 1
            }.thenBy {
                it.id
            }
        )
    }

    suspend fun markSending(id: Long) {
        dao.markInFlightById(
            id = id,
            updatedAtEpochMs = clock.now().toEpochMilliseconds(),
        )
    }

    suspend fun markDelivered(
        id: Long,
        serverStatus: String?,
        duplicate: Boolean?,
    ) {
        val now = clock.now().toEpochMilliseconds()
        dao.markDelivered(
            id = id,
            deliveredAtEpochMs = now,
            updatedAtEpochMs = now,
            serverStatus = serverStatus,
            serverDuplicate = duplicate,
        )
    }

    suspend fun markRetryWait(
        id: Long,
        attemptCount: Int,
        httpCode: Int?,
        error: String?,
        nextRetryAtEpochMs: Long,
    ) {
        dao.markRetryWait(
            id = id,
            attemptCount = attemptCount,
            httpCode = httpCode,
            error = error,
            nextRetryAtEpochMs = nextRetryAtEpochMs,
            updatedAtEpochMs = clock.now().toEpochMilliseconds(),
        )
    }

    suspend fun releaseInFlight(ids: List<Long>) {
        if (ids.isNotEmpty()) {
            dao.releaseInFlight(ids, clock.now().toEpochMilliseconds())
        }
    }

    suspend fun reclaimStaleInFlight(staleBeforeEpochMs: Long) {
        val now = clock.now().toEpochMilliseconds()
        dao.reclaimStaleInFlight(
            staleBeforeEpochMs = staleBeforeEpochMs,
            updatedAtEpochMs = now,
        )
    }

    suspend fun claimNextForDelivery(
        limit: Int,
        prioritySessionIds: Set<String> = emptySet(),
        pauseNormalQueueOnPriorityMiss: Boolean = false,
    ): List<TelemetryOutboxEntity> {
        if (limit <= 0) return emptyList()

        val now = Clock.System.now().toEpochMilliseconds()
        val normalizedPrioritySessionIds = prioritySessionIds
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

        val candidates = if (normalizedPrioritySessionIds.isEmpty()) {
            dao.findCandidatesForDelivery(
                nowEpochMs = now,
                limit = limit,
            )
        } else {
            val priority = dao.findPriorityCandidatesForDelivery(
                sessionIds = normalizedPrioritySessionIds.toList(),
                nowEpochMs = now,
                limit = limit,
            )

            if (priority.isNotEmpty()) {
                Log.d(
                    "TelemetryDelivery",
                    "claimNextForDelivery(): strict priority hit sessions=$normalizedPrioritySessionIds priorityCandidates=${priority.size}"
                )
                priority
            } else if (pauseNormalQueueOnPriorityMiss) {
                Log.d(
                    "TelemetryDelivery",
                    "claimNextForDelivery(): strict blocking priority miss sessions=$normalizedPrioritySessionIds -> normal queue paused"
                )
                emptyList()
            } else {
                Log.d(
                    "TelemetryDelivery",
                    "claimNextForDelivery(): strict priority miss sessions=$normalizedPrioritySessionIds, falling back to normal queue"
                )
                dao.findCandidatesForDelivery(
                    nowEpochMs = now,
                    limit = limit,
                )
            }
        }

        if (candidates.isEmpty()) {
            Log.d("TelemetryDelivery", "claimNextForDelivery(): candidates=0")
            return emptyList()
        }

        val orderedCandidates = if (normalizedPrioritySessionIds.isEmpty()) {
            prioritizeCrashEvents(candidates)
        } else {
            candidates
        }

        val ids = orderedCandidates.map { it.id }
        val crashPriorityCount = orderedCandidates.count {
            it.batchId.startsWith("crash_event_")
        }
        val priorityCandidateCount = orderedCandidates.count {
            it.sessionId in normalizedPrioritySessionIds
        }

        val updated = dao.markInFlight(
            ids = ids,
            updatedAtEpochMs = now,
        )

        Log.d(
            "TelemetryDelivery",
            "claimNextForDelivery(): prioritySessions=$normalizedPrioritySessionIds candidates=${orderedCandidates.size} priorityCandidates=$priorityCandidateCount crashPriority=$crashPriorityCount"
        )
        Log.d(
            "TelemetryDelivery",
            "claimNextForDelivery(): updated=$updated ids=$ids"
        )

        if (updated <= 0) return emptyList()

        return orderedCandidates
    }
    suspend fun markTerminalFailed(
        id: Long,
        httpCode: Int?,
        error: String?,
    ) {
        dao.markTerminalFailed(
            id = id,
            httpCode = httpCode,
            error = error,
            updatedAtEpochMs = clock.now().toEpochMilliseconds(),
        )
    }

    suspend fun markAuthFailed(
        id: Long,
        httpCode: Int?,
        error: String?,
    ) {
        dao.markAuthFailed(
            id = id,
            httpCode = httpCode,
            error = error,
            updatedAtEpochMs = clock.now().toEpochMilliseconds(),
        )
    }

    suspend fun countReadyForDelivery(nowEpochMs: Long): Int =
        dao.countReadyForDelivery(nowEpochMs)

    suspend fun countUndeliveredForSession(sessionId: String): Int =
        dao.countUndeliveredForSession(sessionId)

    suspend fun countUnconfirmedRegularForSession(sessionId: String): Int =
        dao.countUnconfirmedRegularForSession(sessionId)

    suspend fun countConfirmedRegularForSession(sessionId: String): Int =
        dao.countConfirmedRegularForSession(sessionId)

    suspend fun nextRegularForMetrics(sessionId: String, afterId: Long): TelemetryOutboxEntity? =
        dao.nextRegularForMetrics(sessionId, afterId)

    suspend fun restoreTransientTerminalFailures(): Int =
        dao.restoreTransientTerminalFailures(clock.now().toEpochMilliseconds())

    suspend fun countAwaitingDelivery(): Int = dao.countAwaitingDelivery()

    suspend fun countAll(): Int {
        return dao.countAll()
    }
}