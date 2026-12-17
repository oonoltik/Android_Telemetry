package com.alex.android_telemetry.telemetry.delivery

import android.os.SystemClock
import android.util.Log
import com.alex.android_telemetry.telemetry.delivery.api.TelemetryApiResult
import com.alex.android_telemetry.telemetry.delivery.api.TelemetryDeliveryApi

/**
 * Process-local, monotonic circuit preference for ingestion. Only a successful
 * RU response after an EU network failure opens the bounded RU window.
 * A fresh EU probe is made at expiry; normal RU successes do not extend it.
 * Never changes batch identity, HTTP error classification or acknowledgement.
 */
class IngestRoutePreference(
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val ruWindowMs: Long = 120_000L,
) {
    private var ruUntilMs = 0L

    @Synchronized fun prefersRu(): Boolean = nowMs() < ruUntilMs

    @Synchronized fun confirmedRuFallback() {
        ruUntilMs = nowMs() + ruWindowMs
    }

    @Synchronized fun reset() {
        ruUntilMs = 0L
    }
}

class FallbackTelemetryDeliveryApi(
    private val primary: TelemetryDeliveryApi,
    private val fallback: TelemetryDeliveryApi,
    private val routePreference: IngestRoutePreference = IngestRoutePreference(),
) : TelemetryDeliveryApi {

    override suspend fun findReceipt(payloadJson: String): TelemetryApiResult.Success? =
        if (routePreference.prefersRu()) fallback.findReceipt(payloadJson) ?: primary.findReceipt(payloadJson)
        else primary.findReceipt(payloadJson) ?: fallback.findReceipt(payloadJson)

    // RU checks its own queue and the authenticated EU receipts. A direct EU
    // response alone can confirm presence, but can never prove absence on RU.
    override suspend fun findReceipts(payloads: List<String>) =
        fallback.findReceipts(payloads) ?: primary.findReceipts(payloads)

    override suspend fun sendBatch(payloadJson: String): TelemetryApiResult {
        if (routePreference.prefersRu()) {
            val result = fallback.sendBatch(payloadJson)
            when (result) {
                is TelemetryApiResult.Success -> return result
                is TelemetryApiResult.HttpError -> {
                    // Preserve existing HTTP/auth handling; do not retry an
                    // explicitly rejected payload through another endpoint.
                    routePreference.reset()
                    return result
                }
                is TelemetryApiResult.NetworkError -> {
                    routePreference.reset()
                    Log.d("TelemetryDelivery", "Preferred RU network failed, trying EU")
                    return primary.findReceipt(payloadJson) ?: primary.sendBatch(payloadJson)
                }
            }
        }

        return when (val result = primary.sendBatch(payloadJson)) {
            is TelemetryApiResult.Success -> {
                routePreference.reset()
                result
            }
            is TelemetryApiResult.HttpError -> {
                routePreference.reset()
                result
            }
            is TelemetryApiResult.NetworkError -> {
                Log.d("TelemetryDelivery", "EU network failed, trying RU")
                val fallbackResult = fallback.findReceipt(payloadJson) ?: fallback.sendBatch(payloadJson)
                if (fallbackResult is TelemetryApiResult.Success) {
                    routePreference.confirmedRuFallback()
                } else {
                    routePreference.reset()
                }
                fallbackResult
            }
        }
    }
}
