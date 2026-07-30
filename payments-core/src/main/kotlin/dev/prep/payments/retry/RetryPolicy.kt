package dev.prep.payments.retry

/**
 * Pure decision function for "should I try that again, and when?"
 *
 * Evaluation order:
 *
 *  1. [CallOutcome.Success]  -> Done
 *  2. [CallOutcome.Declined] -> Terminal. This is the ONLY path that may fail a payment.
 *  3. [CallOutcome.Failed]:
 *     a. cause.mayHaveLanded && !requestIsIdempotent      -> StopAndReconcile
 *     b. cause.mayHaveLanded && !replayIsStillDeduplicated -> StopAndReconcile
 *     c. attempts exhausted                               -> StopAndReconcile
 *     d. the next attempt would not finish inside the budget -> StopAndReconcile
 *     e. otherwise                                        -> Retry
 *
 * Note what is absent: no path from a network failure to [RetryDecision.Terminal].
 * Giving up on retrying is not the same as the payment failing, and conflating them is
 * the same bug as Session 1's "timeout means failed".
 *
 * The budget check is deliberately *predictive* — it runs after the delay is computed and
 * asks whether the next attempt could plausibly complete in time. A retrospective check
 * ("have I already overrun?") always overshoots by one delay plus one call duration,
 * which the user experiences as a spinner that outlives its own timeout.
 */
class RetryPolicy(
    val maxAttempts: Int = 5,
    val baseDelayMs: Long = 500,
    val maxDelayMs: Long = 8_000,
    val maxElapsedMs: Long = 30_000,

    /**
     * Rough p95 of a single attempt, used to keep the budget check predictive. Set from
     * real telemetry per endpoint; the default is a placeholder, not a measurement.
     */
    val expectedAttemptDurationMs: Long = 5_000,

    /**
     * Spread of the *additive* jitter layered on top of a server `Retry-After`.
     *
     * Additive rather than full jitter because `Retry-After` is a floor: multiplying it
     * down would return before the server asked us to.
     */
    val retryAfterJitterSpreadMs: Long = 2_000,

    /**
     * Injected so tests are deterministic. Production wants full jitter
     * (`Random.nextLong(0, it + 1)`) — synchronised retries from a million handsets after
     * an outage are how you take down the PSP a second time.
     */
    val jitter: (Long) -> Long = { it },
) {
    fun decide(outcome: CallOutcome, ctx: RetryContext): RetryDecision = when (outcome) {
        // Authoritative yes.
        is CallOutcome.Success -> RetryDecision.Done

        // Authoritative no. The ONLY path that may terminally fail a payment.
        is CallOutcome.Declined -> RetryDecision.Terminal(outcome.reason)

        // No authoritative answer: decide whether another attempt is safe.
        is CallOutcome.Failed -> decideOnFailure(outcome, ctx)
    }

    private fun decideOnFailure(outcome: CallOutcome.Failed, ctx: RetryContext): RetryDecision {
        val cause = outcome.cause

        // a. It may have executed and we have no key to dedupe a retry: a blind retry
        //    here is the double-charge. Hand it to reconciliation.
        if (cause.mayHaveLanded && !ctx.requestIsIdempotent) {
            return RetryDecision.StopAndReconcile("may have landed on a non-idempotent request")
        }

        // b. It may have executed but the key has aged out of the server's retention, so
        //    the "idempotent" retry would no longer dedupe — a second charge.
        if (cause.mayHaveLanded && !ctx.replayIsStillDeduplicated) {
            return RetryDecision.StopAndReconcile("idempotency key outside server retention window")
        }

        // c. Out of attempts. Giving up retrying is NOT the payment failing.
        if (ctx.attempt + 1 >= maxAttempts) {
            return RetryDecision.StopAndReconcile("retry attempts exhausted")
        }

        val delay = delayFor(outcome, ctx)

        // d. The next attempt could not finish in time. Stop before sleeping rather than
        //    after overrunning. Also the guard against an absurd server Retry-After:
        //    a `Retry-After: 86400` becomes reconciliation, not a day-long sleep.
        val remainingMs = maxElapsedMs - ctx.elapsedMs
        if (remainingMs <= 0 || delay + expectedAttemptDurationMs > remainingMs) {
            return RetryDecision.StopAndReconcile("next attempt would not finish inside the budget")
        }

        // e. Safe to try again.
        return RetryDecision.Retry(delay)
    }

    /**
     * A server `Retry-After` sets the floor; jitter is layered on top so a fleet that the
     * server just synchronised does not stampede it a second time. Absent that, plain
     * jittered exponential backoff.
     */
    private fun delayFor(outcome: CallOutcome.Failed, ctx: RetryContext): Long {
        val floorMs = outcome.retryAfterMs
        return if (floorMs != null) {
            floorMs + jitter(retryAfterJitterSpreadMs)
        } else {
            jitter(backoffFor(ctx.attempt))
        }
    }

    /** `min(baseDelayMs * 2^attempt, maxDelayMs)`, capped every step to avoid overflow. */
    private fun backoffFor(attempt: Int): Long {
        var delay = baseDelayMs
        repeat(attempt) { delay = minOf(delay * 2, maxDelayMs) }
        return delay
    }
}
