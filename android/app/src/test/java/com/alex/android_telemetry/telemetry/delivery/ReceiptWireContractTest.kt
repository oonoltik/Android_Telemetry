package com.alex.android_telemetry.telemetry.delivery

import com.alex.android_telemetry.telemetry.delivery.api.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class ReceiptWireContractTest {
    private val payload = """{"batch_id":"b","session_id":"s","device_id":"d","driver_id":"v","batch_seq":1,"samples":[{}]}"""
    private fun api(route: DeliveryRoute, body: String, code: Int = 200): OkHttpTelemetryDeliveryApi {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(code).message("fixture").body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        return OkHttpTelemetryDeliveryApi("https://example.invalid",route,{"test"}, {},client,Json { ignoreUnknownKeys = true })
    }

    @Test fun queuedRuReceiptDoesNotBecomeEuDurable() = runBlocking {
        val ru = api(DeliveryRoute.RU, """{"status":"ok","ack":"durable_eu","device_id":"d","received_batch_ids":[],"accepted_batch_ids":["b"],"ru_checked":true}""")
        assertEquals(ReceiptState.RU_QUEUED,ru.findReceipts(listOf(payload))?.state("b"))
        assertEquals("accepted",ru.findReceipt(payload)?.status)
    }
    @Test fun receiptMustBelongToExactRequestedDeviceAndIds() = runBlocking {
        assertNull(api(DeliveryRoute.RU, """{"status":"ok","ack":"durable_eu","device_id":"other","received_batch_ids":["b"],"ru_checked":true}""").findReceipts(listOf(payload)))
        assertNull(api(DeliveryRoute.EU, """{"status":"ok","ack":"durable_eu","device_id":"d","received_batch_ids":["foreign"]}""").findReceipts(listOf(payload)))
        assertNull(api(DeliveryRoute.RU, """{"status":"ok","ack":"durable_eu","device_id":"d","received_batch_ids":["b"],"accepted_batch_ids":["b"],"ru_checked":true}""").findReceipts(listOf(payload)))
    }
    @Test fun absenceOnEuAloneIsUnknown() = runBlocking {
        val eu=api(DeliveryRoute.EU, """{"status":"ok","ack":"durable_eu","device_id":"d","received_batch_ids":[]}""")
        assertEquals(ReceiptState.UNKNOWN,eu.findReceipts(listOf(payload))?.state("b"))
        val ru=api(DeliveryRoute.RU, """{"status":"ok","ack":"durable_eu","device_id":"d","received_batch_ids":[],"accepted_batch_ids":[],"ru_checked":true}""")
        assertEquals(ReceiptState.ABSENT_BOTH,ru.findReceipts(listOf(payload))?.state("b"))
    }
    @Test fun httpConflictOrWrongIdIsNeverAcknowledged() = runBlocking {
        assertTrue(api(DeliveryRoute.EU, """{"status":"ok","batch_id":"b"}""",409).sendBatch(payload) is TelemetryApiResult.HttpError)
        assertTrue(api(DeliveryRoute.EU, """{"status":"ok","batch_id":"other"}""").sendBatch(payload) is TelemetryApiResult.NetworkError)
        assertEquals("accepted",(api(DeliveryRoute.RU, """{"status":"accepted","batch_id":"b"}""").sendBatch(payload) as TelemetryApiResult.Success).status)
        assertEquals("ok",(api(DeliveryRoute.EU, """{"status":"ok","batch_id":"b"}""").sendBatch(payload) as TelemetryApiResult.Success).status)
    }
}
