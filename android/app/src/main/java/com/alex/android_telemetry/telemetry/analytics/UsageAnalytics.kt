package com.alex.android_telemetry.telemetry.analytics

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import androidx.work.*
import com.alex.android_telemetry.BuildConfig
import com.alex.android_telemetry.telemetry.auth.TelemetryDeviceIdProvider
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.concurrent.TimeUnit

@Serializable
data class UsageEvent(
    val event_id: String = UUID.randomUUID().toString(),
    val event_type: String,
    val occurred_at_ms: Long = System.currentTimeMillis(),
    val app_version: String = BuildConfig.VERSION_NAME,
    val app_build: Int = BuildConfig.VERSION_CODE,
    val platform: String = "android",
    val video_session_id: String? = null,
    val trip_session_id: String? = null,
    val camera: String? = null,
    val kind: String? = null,
    val result: String? = null,
    val duration_ms: Long? = null,
    val count: Long? = null,
    val bytes: Long? = null,
)

internal class UsageQueue(context: Context) : SQLiteOpenHelper(context, "usage_events.db", null, 2) {
    private val codec = Json { encodeDefaults = true }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE outbox (id INTEGER PRIMARY KEY AUTOINCREMENT, event_id TEXT NOT NULL UNIQUE, device_id TEXT NOT NULL, payload TEXT NOT NULL, ru_acked INTEGER NOT NULL DEFAULT 0)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE outbox ADD COLUMN ru_acked INTEGER NOT NULL DEFAULT 0")
    }
    fun insert(event: UsageEvent, deviceId: String) {
        val v = ContentValues().apply {
            put("event_id", event.event_id); put("device_id", deviceId); put("payload", codec.encodeToString(event))
        }
        writableDatabase.insertOrThrow("outbox", null, v)
    }
    fun batch(deviceId: String, fallbackOnly: Boolean = false): List<UsageEvent> = readableDatabase.query(
        "outbox", arrayOf("payload"), if (fallbackOnly) "device_id=? AND ru_acked=0" else "device_id=?", arrayOf(deviceId), null, null, "id ASC", "100"
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(codec.decodeFromString<UsageEvent>(cursor.getString(0))) } }
    fun ack(deviceId: String, ids: Set<String>, primary: Boolean) {
        if (ids.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            ids.forEach { id ->
                if (primary) db.delete("outbox", "device_id=? AND event_id=?", arrayOf(deviceId, id))
                else db.update("outbox", ContentValues().apply { put("ru_acked", 1) }, "device_id=? AND event_id=?", arrayOf(deviceId, id))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    fun clear() { writableDatabase.delete("outbox", null, null) }
}

object UsageAnalytics {
    private const val PREFS = "usage_analytics_v1"
    private const val ENABLED = "consent_enabled"
    private const val WORK = "usage_analytics_delivery"
    private const val ACK_RETRY_MIGRATED = "ack_retry_migrated_v2"
    @Volatile private var context: Context? = null
    private val lock = Any()
    private var queue: UsageQueue? = null
    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun enabled(): Boolean = context?.let { prefs(it).getBoolean(ENABLED, true) } ?: false
    fun initialize(c: Context) = synchronized(lock) {
        if (context == null) {
            context = c.applicationContext
            queue = UsageQueue(c.applicationContext)
        }
        if (enabled()) {
            // Old versions may have an hour-long retry backoff even after an upgrade.
            // Replace only the immediate analytics work once; the durable queue is untouched.
            val restart = !prefs(c).getBoolean(ACK_RETRY_MIGRATED, false)
            schedulePeriodic(c.applicationContext, restartImmediate = restart)
        }
    }
    fun setEnabled(value: Boolean) = synchronized(lock) {
        val c = context ?: return@synchronized
        if (!prefs(c).edit().putBoolean(ENABLED, value).commit()) return@synchronized
        if (value) {
            schedulePeriodic(c)
            record("analytics_enabled")
        } else {
            WorkManager.getInstance(c).cancelAllWorkByTag(WORK)
            queue?.clear()
        }
    }
    fun record(type: String, video: String? = null, trip: String? = null,
               camera: String? = null, kind: String? = null, result: String? = null,
               durationMs: Long? = null, count: Long? = null, bytes: Long? = null) = synchronized(lock) {
        val c = context ?: return@synchronized
        if (!enabled()) return@synchronized
        try {
            queue?.insert(UsageEvent(event_type = type, video_session_id = video,
                trip_session_id = trip, camera = camera, kind = kind, result = result,
                duration_ms = durationMs, count = count, bytes = bytes), TelemetryDeviceIdProvider(c).get())
            schedule(c)
        } catch (e: Exception) { Log.e("UsageAnalytics", "Unable to persist usage event", e) }
    }
    internal fun batch(device: String, fallbackOnly: Boolean = false): List<UsageEvent> = synchronized(lock) {
        if (enabled()) queue?.batch(device, fallbackOnly).orEmpty() else emptyList()
    }
    internal fun ack(device: String, ids: Set<String>, primary: Boolean) = synchronized(lock) { queue?.ack(device, ids, primary); Unit }
    private fun constraints() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    private fun schedule(c: Context, restart: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<UsageAnalyticsWorker>().setConstraints(constraints())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).addTag(WORK).build()
        val operation = WorkManager.getInstance(c).enqueueUniqueWork(
            WORK, if (restart) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, request
        )
        if (restart) {
            operation.result.addListener({
                runCatching {
                    operation.result.get()
                    prefs(c).edit().putBoolean(ACK_RETRY_MIGRATED, true).apply()
                }.onFailure { Log.w("UsageAnalytics", "Unable to reset legacy delivery retry", it) }
            }, androidx.core.content.ContextCompat.getMainExecutor(c))
        }
    }
    private fun schedulePeriodic(c: Context, restartImmediate: Boolean = false) {
        val request = PeriodicWorkRequestBuilder<UsageAnalyticsWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints()).addTag(WORK).build()
        WorkManager.getInstance(c).enqueueUniquePeriodicWork(WORK + "_periodic", ExistingPeriodicWorkPolicy.KEEP, request)
        schedule(c, restart = restartImmediate)
    }
}
