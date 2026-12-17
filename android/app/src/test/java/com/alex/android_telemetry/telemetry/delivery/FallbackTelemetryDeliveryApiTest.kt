package com.alex.android_telemetry.telemetry.delivery

import com.alex.android_telemetry.telemetry.delivery.api.DeliveryRoute
import com.alex.android_telemetry.telemetry.delivery.api.TelemetryApiResult
import com.alex.android_telemetry.telemetry.delivery.api.TelemetryDeliveryApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class FallbackTelemetryDeliveryApiTest {
    private val euOk = TelemetryApiResult.Success("ok", false, DeliveryRoute.EU)
    private val ruOk = TelemetryApiResult.Success("ok", false, DeliveryRoute.RU)
    private val offline = TelemetryApiResult.NetworkError("timeout")

    private class Api(var response: TelemetryApiResult) : TelemetryDeliveryApi {
        val sent = mutableListOf<String>()
        var advance: () -> Unit = {}
        var cancel = false
        var receipt: TelemetryApiResult.Success? = null
        override suspend fun findReceipt(payloadJson: String): TelemetryApiResult.Success? = receipt
        override suspend fun sendBatch(payloadJson: String): TelemetryApiResult {
            sent.add(payloadJson)
            advance()
            if (cancel) throw CancellationException("test")
            return response
        }
    }

    @Test fun lostEuAckIsReconciledBeforeResendingToRu() = runBlocking {
        val eu = Api(offline)
        val ru = Api(ruOk).apply { receipt = ruOk.copy(duplicate = true) }
        val api = FallbackTelemetryDeliveryApi(eu, ru, IngestRoutePreference({ 0 }))
        assertEquals(ru.receipt, api.sendBatch("immutable-batch"))
        assertEquals(listOf("immutable-batch"), eu.sent)
        assertTrue(ru.sent.isEmpty())
    }

    @Test fun transientFailuresNeverAbandonDurablePayload() {
        val decider = TelemetryRetryDecider(TelemetryDeliveryPolicy())
        assertTrue(decider.decide(DeliveryFailure.Network("timeout"), 140) is RetryDecision.Retry)
        assertTrue(decider.decide(DeliveryFailure.Http(503, null), 140) is RetryDecision.Retry)
        assertTrue(decider.decide(DeliveryFailure.Http(429, null), 140) is RetryDecision.Retry)
        assertTrue(decider.decide(DeliveryFailure.Http(409, null), 1) is RetryDecision.FailTerminal)
    }

    @Test fun receiptStatesDistinguishQueuedCommittedAndUnknown() {
        val s = com.alex.android_telemetry.telemetry.delivery.api.ReceiptSnapshot(setOf("eu"),setOf("ru"),true)
        assertEquals(com.alex.android_telemetry.telemetry.delivery.api.ReceiptState.EU_DURABLE,s.state("eu"))
        assertEquals(com.alex.android_telemetry.telemetry.delivery.api.ReceiptState.RU_QUEUED,s.state("ru"))
        assertEquals(com.alex.android_telemetry.telemetry.delivery.api.ReceiptState.ABSENT_BOTH,s.state("missing"))
        assertEquals(com.alex.android_telemetry.telemetry.delivery.api.ReceiptState.UNKNOWN,s.copy(ruChecked=false).state("missing"))
    }

    @Test fun healthyEuDoesNotCallRu() = runBlocking {
        val eu = Api(euOk)
        val ru = Api(ruOk)
        val api = FallbackTelemetryDeliveryApi(eu, ru, IngestRoutePreference({ 0 }))
        repeat(5) { assertEquals(euOk, api.sendBatch("batch-$it")) }
        assertEquals(5, eu.sent.size)
        assertTrue(ru.sent.isEmpty())
    }

    @Test fun offlineBacklogUsesOneProbeAndIdenticalPayloadsAcrossGraphRecreation() = runBlocking {
        var now = 0L
        val preference = IngestRoutePreference({ now })
        val eu = Api(offline).apply { advance = { now += 3_000 } }
        val ru = Api(ruOk).apply { advance = { now += 100 } }
        val payloads = (1..100).map { "batch-$it" }
        for (payload in payloads) {
            val api = FallbackTelemetryDeliveryApi(eu, ru, preference)
            assertEquals(ruOk, api.sendBatch(payload))
        }
        assertEquals(listOf(payloads.first()), eu.sent)
        assertEquals(payloads, ru.sent)
        assertEquals(13_000L, now)
    }

    @Test fun boundedRuWindowProbesEuEvenWhenRuRemainsHealthy() = runBlocking {
        var now = 0L
        val p = IngestRoutePreference({ now }, 120_000)
        val eu = Api(offline)
        val ru = Api(ruOk)
        val api = FallbackTelemetryDeliveryApi(eu, ru, p)
        assertEquals(ruOk, api.sendBatch("a"))
        now = 119_999
        assertEquals(ruOk, api.sendBatch("b"))
        eu.response = euOk
        now = 120_000
        assertEquals(euOk, api.sendBatch("c"))
        assertEquals(euOk, api.sendBatch("d"))
        assertEquals(listOf("a", "c", "d"), eu.sent)
        assertEquals(listOf("a", "b"), ru.sent)
    }

    @Test fun ruNetworkFailureRecoversImmediatelyThroughEu() = runBlocking {
        val p = IngestRoutePreference({ 0 })
        val eu = Api(offline)
        val ru = Api(ruOk)
        val api = FallbackTelemetryDeliveryApi(eu, ru, p)
        assertEquals(ruOk, api.sendBatch("a"))
        eu.response = euOk
        ru.response = offline
        assertEquals(euOk, api.sendBatch("b"))
        assertEquals(euOk, api.sendBatch("c"))
        assertEquals(listOf("a", "b", "c"), eu.sent)
        assertEquals(listOf("a", "b"), ru.sent)
    }

    @Test fun explicitHttpErrorsAreNotRetriedAcrossServers() = runBlocking {
        val p = IngestRoutePreference({ 0 })
        val forbidden = TelemetryApiResult.HttpError(403, "device mismatch")
        val eu = Api(forbidden)
        val ru = Api(ruOk)
        val api = FallbackTelemetryDeliveryApi(eu, ru, p)
        assertEquals(forbidden, api.sendBatch("a"))
        assertTrue(ru.sent.isEmpty())
        eu.response = offline
        assertEquals(ruOk, api.sendBatch("b"))
        ru.response = forbidden
        assertEquals(forbidden, api.sendBatch("c"))
        assertEquals(listOf("a", "b"), eu.sent)
        assertFalse(p.prefersRu())
    }

    @Test fun bothUnavailableDoNotCacheUnconfirmedRu() = runBlocking {
        val p = IngestRoutePreference({ 0 })
        val eu = Api(offline)
        val ru = Api(offline)
        val api = FallbackTelemetryDeliveryApi(eu, ru, p)
        assertEquals(offline, api.sendBatch("a"))
        assertFalse(p.prefersRu())
        assertEquals(offline, api.sendBatch("b"))
        assertEquals(listOf("a", "b"), eu.sent)
        assertEquals(listOf("a", "b"), ru.sent)
    }

    @Test fun cancellationDoesNotTriggerFallbackOrClaimSuccess() = runBlocking {
        val p = IngestRoutePreference({ 0 })
        val eu = Api(euOk).apply { cancel = true }
        val ru = Api(ruOk)
        val api = FallbackTelemetryDeliveryApi(eu, ru, p)
        try {
            api.sendBatch("a")
            fail("Cancellation must propagate")
        } catch (_: CancellationException) {
            assertTrue(ru.sent.isEmpty())
            assertFalse(p.prefersRu())
        }
    }
}
