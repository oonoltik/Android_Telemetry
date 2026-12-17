package com.alex.android_telemetry.telemetry.delivery.api

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class OkHttpTelemetryDeliveryApi(
    private val baseUrl: String,
    private val route: DeliveryRoute,
    private val authTokenProvider: suspend () -> String?,
    private val onUnauthorized: suspend () -> Unit,
    private val client: OkHttpClient,
    private val json: Json,
) : TelemetryDeliveryApi {

    @Serializable
    private data class ReceiptResponse(
        val status: String,
        val ack: String,
        @SerialName("device_id") val deviceId: String,
        @SerialName("received_batch_ids") val receivedBatchIds: List<String>,
        @SerialName("accepted_batch_ids") val acceptedBatchIds: List<String> = emptyList(),
        @SerialName("ru_checked") val ruChecked: Boolean = false,
    )

    private fun identity(payloadJson: String): JsonObject? =
        runCatching { json.parseToJsonElement(payloadJson) as? JsonObject }.getOrNull()

    override suspend fun findReceipt(payloadJson: String): TelemetryApiResult.Success? {
        val bid = (identity(payloadJson)?.get("batch_id") as? JsonPrimitive)?.contentOrNull ?: return null
        return when (findReceipts(listOf(payloadJson))?.state(bid)) {
            ReceiptState.EU_DURABLE -> TelemetryApiResult.Success("ok", true, route)
            ReceiptState.RU_QUEUED -> TelemetryApiResult.Success("accepted", true, DeliveryRoute.RU)
            else -> null
        }
    }

    override suspend fun findReceipts(payloads: List<String>): ReceiptSnapshot? = withContext(Dispatchers.IO) {
        if (payloads.size !in 1..100) return@withContext null
        val items = mutableListOf<JsonObject>()
        var deviceId: String? = null
        val ids = mutableSetOf<String>()
        for (payload in payloads) {
            val batch = identity(payload) ?: return@withContext null
            fun string(key: String) = (batch[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            val bid = string("batch_id") ?: return@withContext null
            if (bid.startsWith("crash_event_") || !ids.add(bid)) return@withContext null
            val device = string("device_id") ?: return@withContext null
            if (deviceId != null && deviceId != device) return@withContext null
            deviceId = device
            val session = string("session_id") ?: return@withContext null
            val driver = string("driver_id") ?: return@withContext null
            val seq = (batch["batch_seq"] as? JsonPrimitive)?.intOrNull ?: return@withContext null
            val samples = (batch["samples"] as? JsonArray)?.size ?: return@withContext null
            if (samples <= 0) return@withContext null
            items.add(buildJsonObject {
                put("batch_id", bid)
                put("session_id", session)
                put("driver_id", driver)
                put("batch_seq", seq)
                put("samples_count", samples)
            })
        }
        val device = deviceId ?: return@withContext null
        val body = buildJsonObject {
            put("device_id", device)
            put("items", JsonArray(items))
        }
        try {
            val token = authTokenProvider() ?: return@withContext null
            val request = Request.Builder().url(baseUrl.trimEnd('/') + "/ingest/receipts")
                .header("Authorization", "Bearer " + token)
                .post(body.toString().toRequestBody("application/json".toMediaType())).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val receipt = json.decodeFromString<ReceiptResponse>(response.body?.string().orEmpty())
                val received = receipt.receivedBatchIds.toSet()
                val accepted = receipt.acceptedBatchIds.toSet()
                val checked = route == DeliveryRoute.RU && receipt.ruChecked
                if (receipt.status != "ok" || receipt.ack != "durable_eu" || receipt.deviceId != device ||
                    !ids.containsAll(received) || !ids.containsAll(accepted) ||
                    received.any { it in accepted } || (accepted.isNotEmpty() && !checked)) return@withContext null
                ReceiptSnapshot(received, accepted, checked)
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            null
        }
    }

    override suspend fun sendBatch(payloadJson: String): TelemetryApiResult =
        withContext(Dispatchers.IO) {
            val token = authTokenProvider()
            val body = payloadJson.toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("${baseUrl.trimEnd('/')}/ingest")
                .post(body)
                .header("X-Telemetry-Ack", "v1")
                .apply {
                    if (!token.isNullOrBlank()) {
                        header("Authorization", "Bearer $token")
                    }
                }
                .build()

            val startedAtNs = System.nanoTime()
            Log.d(
                "TelemetryDelivery",
                "HTTP POST /ingest route=$route bytes=${body.contentLength()}"
            )

            try {
                client.newCall(request).execute().use { response ->
                    val responseBody = response.body?.string()

                    Log.d(
                        "TelemetryDelivery",
                        "HTTP response code=${response.code} route=$route elapsedMs=${(System.nanoTime() - startedAtNs) / 1_000_000L}"
                    )

                    if (response.code == 200 || response.code == 201) {
                        val parsed = runCatching {
                            json.decodeFromString<TelemetryIngestSuccessDto>(responseBody.orEmpty())
                        }.getOrNull()
                        val expected = (identity(payloadJson)?.get("batch_id") as? JsonPrimitive)?.contentOrNull
                        val validStatus = if (route == DeliveryRoute.EU) parsed?.status == "ok"
                            else parsed?.status == "accepted" || parsed?.status == "ok"
                        if (expected.isNullOrBlank() || parsed?.batchId != expected || !validStatus) {
                            return@withContext TelemetryApiResult.NetworkError("unverified acknowledgement")
                        }
                        return@withContext TelemetryApiResult.Success(parsed.status, parsed.duplicate, route)
                    }

                    // HTTP 409 is not a receipt. A conflicting identity must
                    // never be marked delivered just because of its status code.
                    if (response.code == 401 || response.code == 403) {
                        onUnauthorized()
                    }

                    return@withContext TelemetryApiResult.HttpError(
                        code = response.code,
                        body = responseBody,
                    )
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.d(
                    "TelemetryDelivery",
                    "HTTP exception route=$route type=${t::class.java.simpleName} elapsedMs=${(System.nanoTime() - startedAtNs) / 1_000_000L}"
                )

                return@withContext TelemetryApiResult.NetworkError(t.message)
            }
        }
}