package dev.prep.payments.retry

import dev.prep.payments.PaymentId

/**
 * Rules for deriving and expiring idempotency keys.
 *
 * The key depends on the logical operation and *nothing else*. Not the attempt number
 * (retries would stop deduping), not the device (two devices would double-charge), not
 * the wall clock (a retry after midnight would be a new charge).
 */
object IdempotencyKeyPolicy {

    /**
     * How long the PSP retains keys before a replay is treated as a brand-new request.
     * A cross-team contract, not an implementation detail: the client's total
     * retry-and-reconcile window must stay strictly inside it.
     *
     * Used only as a fallback. When the PSP declares an expiry, that wins — see
     * [KeyValidity.ServerDeclared].
     */
    const val SERVER_KEY_RETENTION_MS: Long = 24 * 60 * 60 * 1000

    /** Slack for clock skew between handset and PSP. Fail closed, not at the boundary. */
    const val SAFETY_MARGIN_MS: Long = 60 * 60 * 1000

    /** Stable for the lifetime of one operation on one payment. */
    fun keyFor(paymentId: PaymentId, operation: PaymentOperation): IdempotencyKey =
        IdempotencyKey("${paymentId.value}:${operation.slug}")

    /**
     * Is a replay still guaranteed to be deduplicated by the server?
     *
     * False means a retry would create a *second* charge, so the caller must stop and
     * reconcile instead. Every unmeasurable case fails closed: being wrong in the
     * optimistic direction costs a customer real money.
     */
    fun isReplaySafe(validity: KeyValidity, now: Now): Boolean = when (validity) {

        is KeyValidity.ServerDeclared ->
            now.epochMs < validity.expiresAtEpochMs - SAFETY_MARGIN_MS

        is KeyValidity.LocallyMeasured -> {
            val first = validity.firstAttempt
            when {
                // Different boot: elapsedRealtime restarted at zero, so these two stamps
                // are not on the same timeline. The age is not merely wrong, it is
                // undefined — and after a reboot the key is usually long expired anyway.
                first.bootId != now.monotonic.bootId -> false

                else -> {
                    val age = now.monotonic.elapsedRealtimeMs - first.elapsedRealtimeMs
                    // A monotonic clock should never run backwards; if it did, our
                    // assumptions are broken and guessing is not an option.
                    age >= 0 && age < SERVER_KEY_RETENTION_MS - SAFETY_MARGIN_MS
                }
            }
        }
    }
}
