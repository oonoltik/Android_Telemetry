package com.alex.android_telemetry.telemetry.delivery.api

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName

@Serializable
data class TelemetryIngestSuccessDto(
    val status: String? = null,
    val duplicate: Boolean? = null,
    @SerialName("batch_id") val batchId: String? = null,
)

enum class DeliveryRoute {
    EU,
    RU,
}

sealed interface TelemetryApiResult {
    data class Success(
        val status: String?,
        val duplicate: Boolean?,
        val route: DeliveryRoute,
    ) : TelemetryApiResult

    data class HttpError(
        val code: Int,
        val body: String?,
    ) : TelemetryApiResult

    data class NetworkError(
        val message: String?,
    ) : TelemetryApiResult
}

data class ReceiptSnapshot(
    val received: Set<String>,
    val accepted: Set<String>,
    val ruChecked: Boolean,
) {
    fun state(batchId: String): ReceiptState = when {
        batchId in received -> ReceiptState.EU_DURABLE
        batchId in accepted -> ReceiptState.RU_QUEUED
        ruChecked -> ReceiptState.ABSENT_BOTH
        else -> ReceiptState.UNKNOWN
    }
}
enum class ReceiptState { EU_DURABLE, RU_QUEUED, ABSENT_BOTH, UNKNOWN }

interface TelemetryDeliveryApi {
    suspend fun findReceipts(payloads: List<String>): ReceiptSnapshot? = null
    suspend fun sendBatch(payloadJson: String): TelemetryApiResult
    suspend fun findReceipt(payloadJson: String): TelemetryApiResult.Success? = null
}