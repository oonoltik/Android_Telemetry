package com.alex.android_telemetry.telemetry.ingest.storage

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface TelemetryOutboxDao {

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertOrIgnore(entity: TelemetryOutboxEntity): Long

    @Query("SELECT * FROM telemetry_outbox WHERE batch_id = :batchId LIMIT 1")
    suspend fun getByBatchId(batchId: String): TelemetryOutboxEntity?

    @Query(
        """
        SELECT * FROM telemetry_outbox
        WHERE status IN (:pendingStatus, :retryWaitStatus)
          AND (next_retry_at_epoch_ms IS NULL OR next_retry_at_epoch_ms <= :nowEpochMs)
        ORDER BY created_at_epoch_ms ASC
        LIMIT :limit
        """
    )
    suspend fun getNextPending(
        limit: Int,
        nowEpochMs: Long,
        pendingStatus: String = TelemetryOutboxStatus.PENDING,
        retryWaitStatus: String = TelemetryOutboxStatus.RETRY_WAIT,
    ): List<TelemetryOutboxEntity>

    @Query(
        """
        UPDATE telemetry_outbox
        SET status = :status,
            updated_at_epoch_ms = :updatedAtEpochMs
        WHERE id = :id
        """
    )
    suspend fun markInFlightById(
        id: Long,
        updatedAtEpochMs: Long,
        status: String = TelemetryOutboxStatus.IN_FLIGHT,
    )

    @Query(
        """
        UPDATE telemetry_outbox
        SET status = :status,
            updated_at_epoch_ms = :updatedAtEpochMs,
            delivered_at_epoch_ms = :deliveredAtEpochMs,
            server_status = :serverStatus,
            server_duplicate = :serverDuplicate
        WHERE id = :id
        """
    )
    suspend fun markDelivered(
        id: Long,
        deliveredAtEpochMs: Long,
        updatedAtEpochMs: Long,
        serverStatus: String?,
        serverDuplicate: Boolean?,
        status: String = TelemetryOutboxStatus.SENT,
    )

    @Query(
        """
        UPDATE telemetry_outbox
        SET status = :status,
            attempt_count = :attemptCount,
            last_http_code = :httpCode,
            last_error = :error,
            next_retry_at_epoch_ms = :nextRetryAtEpochMs,
            updated_at_epoch_ms = :updatedAtEpochMs
        WHERE id = :id
        """
    )
    suspend fun markRetryWait(
        id: Long,
        attemptCount: Int,
        httpCode: Int?,
        error: String?,
        nextRetryAtEpochMs: Long,
        updatedAtEpochMs: Long,
        status: String = TelemetryOutboxStatus.RETRY_WAIT,
    )

    @Query(
        """
    SELECT * FROM telemetry_outbox
    WHERE (
        status = :pendingStatus
        OR (status = :retryWaitStatus AND next_retry_at_epoch_ms <= :nowEpochMs)
    )
    ORDER BY
        CASE WHEN batch_id LIKE 'crash_event_%' THEN 0 ELSE 1 END,
        created_at_epoch_ms ASC
    LIMIT :limit
    """
    )
    suspend fun findCandidatesForDelivery(
        nowEpochMs: Long,
        limit: Int,
        pendingStatus: String = TelemetryOutboxStatus.PENDING,
        retryWaitStatus: String = TelemetryOutboxStatus.RETRY_WAIT,
    ): List<TelemetryOutboxEntity>

    @Query(
        """
        UPDATE telemetry_outbox
        SET status = :inFlightStatus,
            updated_at_epoch_ms = :updatedAtEpochMs
        WHERE id IN (:ids)
          AND status IN (:pendingStatus, :retryWaitStatus)
        """
    )
    suspend fun markInFlight(
        ids: List<Long>,
        updatedAtEpochMs: Long,
        inFlightStatus: String = TelemetryOutboxStatus.IN_FLIGHT,
        pendingStatus: String = TelemetryOutboxStatus.PENDING,
        retryWaitStatus: String = TelemetryOutboxStatus.RETRY_WAIT,
    ): Int

    // Release only claims that have not already been acknowledged or failed.
    @Query(
        """
        UPDATE telemetry_outbox
        SET status = :pendingStatus,
            next_retry_at_epoch_ms = NULL,
            updated_at_epoch_ms = :updatedAtEpochMs
        WHERE id IN (:ids) AND status = :inFlightStatus
        """
    )
    suspend fun releaseInFlight(
        ids: List<Long>,
        updatedAtEpochMs: Long,
        inFlightStatus: String = TelemetryOutboxStatus.IN_FLIGHT,
        pendingStatus: String = TelemetryOutboxStatus.PENDING,
    ): Int

    @Query(
        """
        UPDATE telemetry_outbox
        SET status = :pendingStatus,
            updated_at_epoch_ms = :updatedAtEpochMs
        WHERE status = :inFlightStatus
          AND updated_at_epoch_ms <= :staleBeforeEpochMs
        """
    )
    suspend fun reclaimStaleInFlight(
        staleBeforeEpochMs: Long,
        updatedAtEpochMs: Long,
        inFlightStatus: String = TelemetryOutboxStatus.IN_FLIGHT,
        pendingStatus: String = TelemetryOutboxStatus.PENDING,
    ): Int

    @Query(
        """
        UPDATE telemetry_outbox
        SET status = :failedStatus,
            last_http_code = :httpCode,
            last_error = :error,
            updated_at_epoch_ms = :updatedAtEpochMs
        WHERE id = :id
        """
    )
    suspend fun markTerminalFailed(
        id: Long,
        httpCode: Int?,
        error: String?,
        updatedAtEpochMs: Long,
        failedStatus: String = TelemetryOutboxStatus.FAILED_TERMINAL,
    )

    @Query(
        """
        UPDATE telemetry_outbox
        SET status = :failedStatus,
            last_http_code = :httpCode,
            last_error = :error,
            updated_at_epoch_ms = :updatedAtEpochMs
        WHERE id = :id
        """
    )
    suspend fun markAuthFailed(
        id: Long,
        httpCode: Int?,
        error: String?,
        updatedAtEpochMs: Long,
        failedStatus: String = TelemetryOutboxStatus.FAILED_AUTH,
    )

    // Includes acknowledged batches: they remain the durable source of metrics.
    @Query("""SELECT * FROM telemetry_outbox WHERE session_id=:sessionId
        AND batch_id NOT LIKE 'crash_event_%' AND id>:afterId ORDER BY id LIMIT 1""")
    suspend fun nextRegularForMetrics(sessionId: String, afterId: Long): TelemetryOutboxEntity?

    @Query("SELECT COUNT(*) FROM telemetry_outbox")
    suspend fun countAll(): Int

    @Query("""UPDATE telemetry_outbox SET status='retry_wait',
        next_retry_at_epoch_ms=:now, updated_at_epoch_ms=:now
        WHERE status='failed_terminal' AND last_error='max attempts reached'
        AND (last_http_code IS NULL OR last_http_code IN (408,425,429)
             OR last_http_code BETWEEN 500 AND 599)""")
    suspend fun restoreTransientTerminalFailures(now: Long): Int

    @Query("SELECT COUNT(*) FROM telemetry_outbox WHERE status IN ('pending','retry_wait','in_flight')")
    suspend fun countAwaitingDelivery(): Int

    @Query("""SELECT * FROM telemetry_outbox
        WHERE session_id IN (:sessions) AND status='sent' AND server_status='accepted'
        AND batch_id NOT LIKE 'crash_event_%' AND updated_at_epoch_ms <= :before
        ORDER BY updated_at_epoch_ms,id LIMIT :limit""")
    suspend fun ruAcceptedForReconciliation(sessions: List<String>, before: Long, limit: Int): List<TelemetryOutboxEntity>

    @Query("""UPDATE telemetry_outbox SET server_status='ok',updated_at_epoch_ms=:now
        WHERE id=:id AND status='sent' AND server_status='accepted'""")
    suspend fun confirmRuForwarded(id: Long, now: Long): Int

    @Query("""UPDATE telemetry_outbox SET updated_at_epoch_ms=:now
        WHERE id=:id AND status='sent' AND server_status='accepted'""")
    suspend fun deferRuReceiptCheck(id: Long, now: Long): Int

    @Query("""UPDATE telemetry_outbox SET status='retry_wait',next_retry_at_epoch_ms=:now,
        updated_at_epoch_ms=:now,attempt_count=CASE WHEN attempt_count<1 THEN 1 ELSE attempt_count END
        WHERE id=:id AND status='sent' AND server_status='accepted'""")
    suspend fun requeueUnconfirmedRu(id: Long, now: Long): Int

    // Terminal/auth failures are not confirmed deliveries.
    @Query("""
        SELECT COUNT(*) FROM telemetry_outbox
        WHERE session_id = :sessionId AND batch_id NOT LIKE 'crash_event_%'
          AND status != :sentStatus
    """)
    suspend fun countUnconfirmedRegularForSession(
        sessionId: String,
        sentStatus: String = TelemetryOutboxStatus.SENT,
    ): Int

    // Room is the durable source of acknowledged batch sequences, even if
    // the process died before its separate delivery-stat counter was updated.
    @Query("""
        SELECT COUNT(DISTINCT batch_seq) FROM telemetry_outbox
        WHERE session_id = :sessionId AND batch_id NOT LIKE 'crash_event_%'
          AND status = :sentStatus
    """)
    suspend fun countConfirmedRegularForSession(
        sessionId: String,
        sentStatus: String = TelemetryOutboxStatus.SENT,
    ): Int



    @Query(
        """
        SELECT COUNT(*) FROM telemetry_outbox
        WHERE (
            status = :pendingStatus
            OR (status = :retryWaitStatus AND next_retry_at_epoch_ms <= :nowEpochMs)
        )
        """
    )
    suspend fun countReadyForDelivery(
        nowEpochMs: Long,
        pendingStatus: String = TelemetryOutboxStatus.PENDING,
        retryWaitStatus: String = TelemetryOutboxStatus.RETRY_WAIT,
    ): Int

    @Query(
        """
        SELECT COUNT(*) FROM telemetry_outbox
        WHERE session_id = :sessionId
          AND status IN (:pendingStatus, :retryWaitStatus, :inFlightStatus)
        """
    )


    suspend fun countUndeliveredForSession(
        sessionId: String,
        pendingStatus: String = TelemetryOutboxStatus.PENDING,
        retryWaitStatus: String = TelemetryOutboxStatus.RETRY_WAIT,
        inFlightStatus: String = TelemetryOutboxStatus.IN_FLIGHT,
    ): Int

    @Query(
        """
    SELECT * FROM telemetry_outbox
    WHERE (
        status = :pendingStatus
        OR (status = :retryWaitStatus AND next_retry_at_epoch_ms <= :nowEpochMs)
    )
      AND session_id IN (:sessionIds)
    ORDER BY
    CASE WHEN batch_id LIKE 'crash_event_%' THEN 0 ELSE 1 END,
    created_at_epoch_ms ASC,
    batch_seq ASC,
    id ASC
    LIMIT :limit
    """
    )
    suspend fun findPriorityCandidatesForDelivery(
        sessionIds: List<String>,
        nowEpochMs: Long,
        limit: Int,
        pendingStatus: String = TelemetryOutboxStatus.PENDING,
        retryWaitStatus: String = TelemetryOutboxStatus.RETRY_WAIT,
    ): List<TelemetryOutboxEntity>

    @Query(
        """
    SELECT * FROM telemetry_outbox
    WHERE (
        status = :pendingStatus
        OR (status = :retryWaitStatus AND next_retry_at_epoch_ms <= :nowEpochMs)
    )
      AND session_id NOT IN (:excludedSessionIds)
    ORDER BY
    CASE WHEN batch_id LIKE 'crash_event_%' THEN 0 ELSE 1 END,
    created_at_epoch_ms ASC
    LIMIT :limit
    """
    )
    suspend fun findNonPriorityCandidatesForDelivery(
        excludedSessionIds: List<String>,
        nowEpochMs: Long,
        limit: Int,
        pendingStatus: String = TelemetryOutboxStatus.PENDING,
        retryWaitStatus: String = TelemetryOutboxStatus.RETRY_WAIT,
    ): List<TelemetryOutboxEntity>
}