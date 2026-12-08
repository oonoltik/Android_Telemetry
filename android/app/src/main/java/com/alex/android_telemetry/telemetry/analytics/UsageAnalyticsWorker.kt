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
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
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
                val body = json.encodeToString(UsageBatch(events)).toRequestBody("application/json".toMediaType())
                val token = auth.getValidToken()
                var ack: UsageAck? = null
                for (base in listOf(TelemetryBackendConfig.EU_BASE_URL, TelemetryBackendConfig.RU_BASE_URL)) {
                    if (!UsageAnalytics.enabled() || isStopped) return@withContext Result.success()
                    try {
                        val req = Request.Builder().url(base.trimEnd('/') + "/app/events")
                            .header("Authorization", "Bearer $token").post(body).build()
                        client.newCall(req).execute().use { r ->
                            if (r.code == 401) auth.invalidateToken()
                            if (r.isSuccessful) ack = json.decodeFromString<UsageAck>(r.body?.string().orEmpty())
                        }
                    } catch (e: CancellationException) { throw e } catch (_: Exception) { }
                    if (ack != null) break
                }
                val expected = events.map { it.event_id }.toSet()
                val accepted = ack?.accepted_event_ids?.toSet()?.intersect(expected).orEmpty()
                if (accepted.isEmpty()) return@withContext Result.retry()
                UsageAnalytics.ack(device, accepted)
            }
            if (UsageAnalytics.batch(device).isEmpty()) Result.success() else Result.retry()
        } catch (e: CancellationException) { throw e } catch (_: Exception) { Result.retry() }
    }
}
