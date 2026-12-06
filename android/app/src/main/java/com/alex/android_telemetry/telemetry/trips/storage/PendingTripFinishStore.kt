package com.alex.android_telemetry.telemetry.trips.storage

import android.content.Context
import android.util.Log
import com.alex.android_telemetry.telemetry.trips.api.PendingTripFinishDto
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

interface PendingTripFinishGateway {
    fun getAll(): List<PendingTripFinishDto>

    fun getBySessionId(sessionId: String): PendingTripFinishDto?

    fun upsert(item: PendingTripFinishDto)

    fun markAttempt(
        sessionId: String,
        attemptedAt: String,
        errorMessage: String?,
    )

    fun remove(sessionId: String)

    fun exists(sessionId: String): Boolean
}

class PendingTripFinishStore(
    context: Context,
    private val json: Json,
) : PendingTripFinishGateway {

    private val prefs =
        context.getSharedPreferences(
            "telemetry_trip_finish",
            Context.MODE_PRIVATE
        )

    override fun getAll(): List<PendingTripFinishDto> {
        val raw = prefs.getString(KEY_ITEMS, null)
            ?: return emptyList()

        return runCatching {
            json.decodeFromString(
                ListSerializer(PendingTripFinishDto.serializer()),
                raw
            )
        }.getOrElse {
            Log.e(
                "TelemetryTrip",
                "PendingTripFinishStore.getAll(): decode failed ${it.message}",
                it
            )
            // Treat malformed storage as an error, not an empty queue.
            // Otherwise the next save can silently erase all pending finishes.
            throw IllegalStateException("Unparseable persistent trip finish queue", it)
        }
    }

    override fun getBySessionId(
        sessionId: String
    ): PendingTripFinishDto? {

        val item = getAll().firstOrNull {
            it.sessionId == sessionId
        }

        Log.d(
            "TelemetryTrip",
            "PendingTripFinishStore.getBySessionId(): sessionId=$sessionId found=${item != null}"
        )

        return item
    }

    override fun upsert(
        item: PendingTripFinishDto
    ) {

        val current = getAll().toMutableList()

        val index = current.indexOfFirst {
            it.sessionId == item.sessionId
        }

        if (index >= 0) {
            current[index] = item
        } else {
            current.add(item)
        }

        saveAll(current)

        Log.d(
            "TelemetryTrip",
            "PendingTripFinishStore.upsert(): sessionId=${item.sessionId} retryCount=${item.retryCount} queuedBecauseNoDeliveredBatches=${item.queuedBecauseNoDeliveredBatches}"
        )
    }

    override fun markAttempt(
        sessionId: String,
        attemptedAt: String,
        errorMessage: String?,
    ) {

        val current = getAll().toMutableList()

        val index = current.indexOfFirst {
            it.sessionId == sessionId
        }

        if (index < 0) {

            Log.d(
                "TelemetryTrip",
                "PendingTripFinishStore.markAttempt(): sessionId=$sessionId not found"
            )

            return
        }

        val item = current[index]

        current[index] = item.copy(
            retryCount = item.retryCount + 1,
            lastAttemptAt = attemptedAt,
            lastError = errorMessage,
        )

        saveAll(current)

        Log.d(
            "TelemetryTrip",
            "PendingTripFinishStore.markAttempt(): sessionId=$sessionId retryCount=${item.retryCount + 1} error=$errorMessage"
        )
    }

    override fun remove(
        sessionId: String
    ) {

        saveAll(
            getAll().filterNot {
                it.sessionId == sessionId
            }
        )

        Log.d(
            "TelemetryTrip",
            "PendingTripFinishStore.remove(): sessionId=$sessionId removed=true"
        )
    }

    override fun exists(
        sessionId: String
    ): Boolean {

        val exists = getBySessionId(sessionId) != null

        Log.d(
            "TelemetryTrip",
            "PendingTripFinishStore.exists(): sessionId=$sessionId exists=$exists"
        )

        return exists
    }

    private fun saveAll(
        items: List<PendingTripFinishDto>
    ) {

        val raw = json.encodeToString(
            ListSerializer(PendingTripFinishDto.serializer()),
            items
        )

        // A finish record must survive an immediate ignition-off after recovery.
        // commit() is synchronous; apply() could be lost with the next power cut.
        if (!prefs.edit().putString(KEY_ITEMS, raw).commit()) {
            throw IllegalStateException("Unable to persist pending trip finishes")
        }
    }

    private companion object {
        const val KEY_ITEMS = "items"
    }
}