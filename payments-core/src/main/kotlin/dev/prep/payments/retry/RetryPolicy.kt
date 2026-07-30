package dev.prep.payments.retry

/**
 * Pure decision function for "should I try that again, and when?"
 *
 * Evaluate in this order — the tests depend on it, and the order encodes the priorities:
 *
 *  1. [CallOutcome.Success]  -> Done
 *  2. [CallOutcome.Declined] -> Terminal. This is the ONLY path that may fail a payment.
 *  3. [CallOutcome.Failed]:
 *     a. cause.mayHaveLanded && !requestIsIdempotent -> StopAndReconcile
 *        (blind-retrying here is the double-charge)
 *     b. cause.mayHaveLanded && outside the server's key retention -> StopAndReconcile
 *        (the key no longer dedupes, so a "safe" retry creates a second charge)
 *     c. attempts exhausted  -> StopAndReconcile
 *     d. elapsed exhausted   -> StopAndReconcile
 *     e. otherwise           -> Retry
 *
 * Note what is absent: no path from a network failure to [RetryDecision.Terminal].
 * Giving up on retrying is not the same as the payment failing, and conflating them is
 * the same bug as Session 1's "timeout means failed".
 *
 * Backoff for the attempt after index `n` is `min(baseDelayMs * 2^n, maxDelayMs)`, then
 * passed through [jitter]. A server-supplied `retryAfterMs` overrides the computed value
 * outright — it is not a floor, it is an instruction.
 */
class RetryPolicy(
    val maxAttempts: Int = 5,
    val baseDelayMs: Long = 500,
    val maxDelayMs: Long = 8_000,
    val maxElapsedMs: Long = 30_000,
    /**
     * Injected so tests are deterministic. Production wants full jitter
     * (`Random.nextLong(0, it + 1)`) — synchronised retries from a million handsets after
     * an outage are how you take down the PSP a second time.
     */
    val jitter: (Long) -> Long = { it },
) {
    fun decide(outcome: CallOutcome, ctx: RetryContext): RetryDecision {
        TODO("Session 2: implement me")
    }
}
