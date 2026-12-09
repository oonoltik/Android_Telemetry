package com.alex.android_telemetry.telemetry.delivery

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class DeliveryClaimsTest {
    @Test
    fun cancelledSendReleasesClaimBeforeAnotherWorkerCanRun() = runBlocking {
        var state = "pending"
        val sending = CompletableDeferred<Unit>()
        var releases = 0
        val job = launch {
            withDeliveryClaims(
                claim = { state = "in_flight"; listOf(33L) },
                release = { ids ->
                    assertEquals(listOf(33L), ids)
                    yield()
                    if (state == "in_flight") state = "pending"
                    releases++
                },
            ) {
                sending.complete(Unit)
                awaitCancellation()
            }
        }
        sending.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals("pending", state)
        assertEquals(1, releases)
        // The same batch can be claimed and acknowledged immediately, not after a lease timeout.
        withDeliveryClaims(
            claim = { assertEquals("pending", state); state = "in_flight"; listOf(33L) },
            release = { fail("Unexpected release") },
        ) { state = "sent" }
        assertEquals("sent", state)
    }

    @Test
    fun cancellationDuringClaimStillReleasesPersistedClaim() = runBlocking {
        var state = "pending"
        val claimStarted = CompletableDeferred<Unit>()
        val allowClaimReturn = CompletableDeferred<Unit>()
        var sent = false
        val job = launch {
            withDeliveryClaims(
                claim = {
                    state = "in_flight"
                    claimStarted.complete(Unit)
                    allowClaimReturn.await()
                    listOf(33L)
                },
                release = { state = "pending" },
            ) { sent = true }
        }
        claimStarted.await()
        job.cancel()
        allowClaimReturn.complete(Unit)
        job.join()
        assertEquals("pending", state)
        assertFalse(sent)
    }

    @Test
    fun cancellationAfterAckDoesNotRequeueCommittedAck() = runBlocking {
        var state = "pending"
        val acked = CompletableDeferred<Unit>()
        val job = launch {
            withDeliveryClaims(
                claim = { state = "in_flight"; listOf(33L) },
                release = { if (state == "in_flight") state = "pending" },
            ) {
                state = "sent"
                acked.complete(Unit)
                awaitCancellation()
            }
        }
        acked.await()
        job.cancelAndJoin()
        assertEquals("sent", state)
    }

    @Test
    fun unexpectedFailureReleasesOnlyUnresolvedClaimsAndPropagates() = runBlocking {
        val states = mutableMapOf(1L to "in_flight", 2L to "in_flight", 3L to "in_flight")
        val error = IllegalStateException("test failure")
        try {
            withDeliveryClaims(
                claim = { states.keys.toList() },
                release = { ids -> ids.forEach { if (states[it] == "in_flight") states[it] = "pending" } },
            ) {
                states[1L] = "sent"
                states[2L] = "retry_wait"
                throw error
            }
        } catch (actual: IllegalStateException) {
            assertSame(error, actual)
        }
        assertEquals(mapOf(1L to "sent", 2L to "retry_wait", 3L to "pending"), states)
    }
}
