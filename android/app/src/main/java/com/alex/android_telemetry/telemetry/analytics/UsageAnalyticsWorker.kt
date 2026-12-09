package com.alex.android_telemetry.telemetry.analytics

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.alex.android_telemetry.BuildConfig
import com.alex.android_telemetry.telemetry.auth.*
import com.alex.android_telemetry.telemetry.delivery.TelemetryBackendConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

@Serializable
internal data class UsageBatch(val events: List<UsageEvent>)
@Serializable
internal data class UsageAck(val accepted_event_ids: List<String>)

class UsageAnalyticsWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = deliveryMutex.withLock { runDelivery() }

    private suspend fun runDelivery(): Result = withContext(Dispatchers.IO) {
        if (!UsageAnalytics.enabled()) return@withContext Result.success()
        val provider = TelemetryDeviceIdProvider(applicationContext)
        val device = provider.get()
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val client = OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS).callTimeout(8, TimeUnit.SECONDS).build()
        val auth = TelemetryAuthManager(
            TelemetryAuthApi(euBaseUrl = TelemetryBackendConfig.EU_BASE_URL,
                ruBaseUrl = TelemetryBackendConfig.RU_BASE_URL,
                androidRegisterKey = BuildConfig.ANDROID_REGISTER_KEY, client = client, json = json),
            TelemetryTokenStore(applicationContext), TelemetryKeyIdStore(applicationContext), provider
        )
        try {
            repeat(10) {
                val events = UsageAnalytics.batch(device)
                if (events.isEmpty() || !UsageAnalytics.enabled()) return@withContext Result.success()
                val token = auth.getValidToken()
                suspend fun send(base: String, items: List<UsageEvent>): Set<String> {
                    if (items.isEmpty() || !UsageAnalytics.enabled() || isStopped) return emptySet()
                    val body = json.encodeToString(UsageBatch(items)).toRequestBody("application/json".toMediaType())
                    return try {
                        val req = Request.Builder().url(base.trimEnd('/') + "/app/events")
                            .header("Authorization", "Bearer $token").post(body).build()
                        client.newCall(req).execute().use { r ->
                            if (r.code == 401) auth.invalidateToken()
                            if (!r.isSuccessful) emptySet()
                            else json.decodeFromString<UsageAck>(r.body?.string().orEmpty()).accepted_event_ids.toSet()
                                .intersect(items.map { it.event_id }.toSet())
                        }
                    } catch (e: CancellationException) { throw e } catch (_: Exception) { emptySet() }
                }
                val accepted = send(TelemetryBackendConfig.EU_BASE_URL, events)
                if (accepted.isNotEmpty()) UsageAnalytics.ack(device, accepted, primary = true)
                if (accepted.size != events.size) {
                    // RU /app/events returns HTTP 200 only after EU commits every ID.
                    // A queued-only response is HTTP 503 and never removes local data.
                    // Include old ru_acked rows so existing installations drain as well.
                    val fallbackEvents = events.filterNot { it.event_id in accepted }
                    val fallbackAck = send(TelemetryBackendConfig.RU_BASE_URL, fallbackEvents)
                    UsageAnalytics.ack(device, fallbackAck, primary = true)
                    if (fallbackAck.size != fallbackEvents.size) return@withContext Result.retry()
                }
            }
            if (UsageAnalytics.batch(device).isEmpty()) Result.success() else Result.retry()
        } catch (e: CancellationException) { throw e } catch (_: Exception) { Result.retry() }
    }
    private companion object {
        val deliveryMutex = Mutex()
    }
}
