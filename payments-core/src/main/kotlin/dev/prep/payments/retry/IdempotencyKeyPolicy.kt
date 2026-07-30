package dev.prep.payments.retry

import dev.prep.payments.PaymentId

/**
 * Rules for deriving and expiring idempotency keys.
 *
 * The key must depend on the logical payment and *nothing else*. Not the attempt number
 * (retries would stop deduping), not the device (two devices would double-charge), not
 * the wall clock (a retry after midnight would be a new charge).
 */
object IdempotencyKeyPolicy {

    /**
     * How long the PSP retains keys before a replay is treated as a brand-new request.
     * This is a cross-team contract, not an implementation detail: the client's total
     * retry-and-reconcile window must stay strictly inside it.
     */
    const val SERVER_KEY_RETENTION_MS: Long = 24 * 60 * 60 * 1000

    /** Slack for clock skew between handset and PSP. Fail closed, not at the boundary. */
    const val SAFETY_MARGIN_MS: Long = 60 * 60 * 1000

    /** Stable for the lifetime of one logical payment. */
    fun keyFor(paymentId: PaymentId): IdempotencyKey =
        IdempotencyKey("idem-${paymentId.value}")

    /**
     * Is a replay still guaranteed to be deduplicated by the server?
     *
     * False means a retry would create a *second* charge, so the caller must stop and
     * reconcile instead. Must fail closed on a backwards clock.
     */
    fun isReplaySafe(firstAttemptAtMs: Long, nowMs: Long): Boolean {
        val age = nowMs - firstAttemptAtMs
        // Backwards clock (NTP correction, manual date change, bad RTC): the age is
        // uncomputable, so we cannot claim the key is still deduping. Fail closed.
        if (age < 0) return false
        // Stop a full safety margin before the true server expiry, because the handset
        // and PSP clocks disagree and being wrong at the boundary is a duplicate charge.
        return age < SERVER_KEY_RETENTION_MS - SAFETY_MARGIN_MS
    }
}
