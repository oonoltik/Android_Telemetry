package com.alex.android_telemetry.telemetry.delivery

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * A cancelled worker must not leave a durable outbox claim stuck in-flight.
 * Only the short database operations are non-cancellable; network I/O remains cancellable.
 * The release operation must compare status=IN_FLIGHT, preserving any committed ACK/retry.
 */
internal suspend fun <T, R> withDeliveryClaims(
    claim: suspend () -> List<T>,
    release: suspend (List<T>) -> Unit,
    block: suspend (List<T>) -> R,
): R {
    var claimed = emptyList<T>()
    try {
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            claimed = claim()
        }
        currentCoroutineContext().ensureActive()
        return block(claimed)
    } catch (failure: Throwable) {
        if (claimed.isNotEmpty()) {
            try {
                withContext(NonCancellable) { release(claimed) }
            } catch (cleanupFailure: Throwable) {
                if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
            }
        }
        throw failure
    }
}
