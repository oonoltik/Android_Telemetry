package com.alex.android_telemetry.telemetry.trips.storage

import android.content.Context
import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

@Serializable
data class TripDeliveryDrainPriorityItem(
    val sessionId: String,
    val driverId: String,
    val deviceId: String,
    val createdAtEpochMs: Long,
    val lastServerCheckAtEpochMs: Long = 0L,
)

interface TripDeliveryDrainPriorityGateway {
    fun getAll(): List<TripDeliveryDrainPriorityItem>

    fun retain(
        sessionId: String,
        driverId: String,
        deviceId: String,
    )

    fun markServerCheck(
        sessionId: String,
        checkedAtEpochMs: Long,
    )

    fun remove(sessionId: String)

    fun exists(sessionId: String): Boolean
}

class TripDeliveryDrainPriorityStore(
    context: Context,
    private val json: Json,
) : TripDeliveryDrainPriorityGateway {

    private val prefs = context.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE,
    )

    override fun getAll(): List<TripDeliveryDrainPriorityItem> = synchronized(lock) {
        readAllLocked()
    }

    override fun retain(
        sessionId: String,
        driverId: String,
        deviceId: String,
    ) = synchronized(lock) {
        val normalizedSessionId = sessionId.trim()
        if (normalizedSessionId.isEmpty()) return@synchronized

        val current = readAllLocked().toMutableList()
        val existingIndex = current.indexOfFirst { it.sessionId == normalizedSessionId }
        val existing = current.getOrNull(existingIndex)

        val updated = TripDeliveryDrainPriorityItem(
            sessionId = normalizedSessionId,
            driverId = driverId.trim(),
            deviceId = deviceId.trim(),
            createdAtEpochMs = existing?.createdAtEpochMs ?: System.currentTimeMillis(),
            lastServerCheckAtEpochMs = existing?.lastServerCheckAtEpochMs ?: 0L,
        )

        if (existingIndex >= 0) {
            current[existingIndex] = updated
        } else {
            current.add(updated)
        }

        saveAllLocked(current)

        Log.d(
            TAG,
            "TripDeliveryDrainPriorityStore.retain(): sessionId=$normalizedSessionId total=${current.size}",
        )
    }

    override fun markServerCheck(
        sessionId: String,
        checkedAtEpochMs: Long,
    ) = synchronized(lock) {
        val current = readAllLocked().toMutableList()
        val index = current.indexOfFirst { it.sessionId == sessionId }
        if (index < 0) return@synchronized

        current[index] = current[index].copy(
            lastServerCheckAtEpochMs = checkedAtEpochMs,
        )
        saveAllLocked(current)
    }

    override fun remove(sessionId: String) = synchronized(lock) {
        val current = readAllLocked()
        val updated = current.filterNot { it.sessionId == sessionId }
        if (updated.size == current.size) return@synchronized

        saveAllLocked(updated)

        Log.d(
            TAG,
            "TripDeliveryDrainPriorityStore.remove(): sessionId=$sessionId total=${updated.size}",
        )
    }

    override fun exists(sessionId: String): Boolean = synchronized(lock) {
        readAllLocked().any { it.sessionId == sessionId }
    }

    private fun readAllLocked(): List<TripDeliveryDrainPriorityItem> {
        val raw = prefs.getString(KEY_ITEMS, null) ?: return emptyList()
        return runCatching {
            json.decodeFromString(
                ListSerializer(TripDeliveryDrainPriorityItem.serializer()),
                raw,
            )
        }.getOrElse { error ->
            Log.e(
                TAG,
                "TripDeliveryDrainPriorityStore.getAll(): decode failed ${error.message}",
                error,
            )
            emptyList()
        }
    }

    private fun saveAllLocked(items: List<TripDeliveryDrainPriorityItem>) {
        val raw = json.encodeToString(
            ListSerializer(TripDeliveryDrainPriorityItem.serializer()),
            items,
        )
        prefs.edit().putString(KEY_ITEMS, raw).commit()
    }

    private companion object {
        const val TAG = "TelemetryDelivery"
        const val PREFS_NAME = "telemetry_trip_delivery_drain_priority"
        const val KEY_ITEMS = "items"
        val lock = Any()
    }
}
