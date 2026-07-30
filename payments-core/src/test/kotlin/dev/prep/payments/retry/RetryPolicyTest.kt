package dev.prep.payments.retry

import dev.prep.payments.FailureReason
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * This suite IS the spec. Groups are ordered by blast radius: the first group is the one
 * that charges a customer twice.
 */
class RetryPolicyTest {

    /** Identity jitter so delays are exact. Production uses full jitter. */
    private val policy = RetryPolicy(jitter = { it })

    private fun ctx(
        attempt: Int = 0,
        elapsedMs: Long = 0,
        idempotent: Boolean = true,
        replaySafe: Boolean = true,
    ) = RetryContext(
        attempt = attempt,
        elapsedMs = elapsedMs,
        requestIsIdempotent = idempotent,
        replayIsStillDeduplicated = replaySafe,
    )

    // ------------------------------------------------- the double-charge boundary

    @Nested
    inner class NeverBlindRetryWhatMayHaveLanded {

        @Test
        fun `a read timeout on a non-idempotent request stops and reconciles`() {
            // The bytes were written. The charge may have committed. Without a key the
            // server cannot dedupe us, so a retry is a second charge.
            val d = policy.decide(
                CallOutcome.Failed(RetryCause.READ_TIMEOUT),
                ctx(idempotent = false),
            )
            assertIs<RetryDecision.StopAndReconcile>(d, "got $d")
        }

        @Test
        fun `a 500 on a non-idempotent request stops and reconciles`() {
            // A 500 can be raised after the ledger write commits.
            val d = policy.decide(
                CallOutcome.Failed(RetryCause.SERVER_ERROR_5XX),
                ctx(idempotent = false),
            )
            assertIs<RetryDecision.StopAndReconcile>(d, "got $d")
        }

        @Test
        fun `a connect timeout on a non-idempotent request is still safe to retry`() {
            // Nothing was ever sent, so there is nothing to deduplicate.
            val d = policy.decide(
                CallOutcome.Failed(RetryCause.CONNECT_TIMEOUT),
                ctx(idempotent = false),
            )
            assertIs<RetryDecision.Retry>(d, "got $d")
        }

        @Test
        fun `a read timeout on an idempotent request is retried`() {
            val d = policy.decide(CallOutcome.Failed(RetryCause.READ_TIMEOUT), ctx())
            assertIs<RetryDecision.Retry>(d, "got $d")
        }

        @Test
        fun `every cause that may have landed is blocked without idempotency`() {
            RetryCause.entries.filter { it.mayHaveLanded }.forEach { cause ->
                val d = policy.decide(CallOutcome.Failed(cause), ctx(idempotent = false))
                assertIs<RetryDecision.StopAndReconcile>(
                    d,
                    "$cause may have landed and must not be blind-retried; got $d",
                )
            }
        }
    }

    // -------------------------------------------------- the key retention contract

    @Nested
    inner class IdempotencyWindow {

        @Test
        fun `a retry past the server key retention stops and reconciles`() {
            // The key has expired server-side. It no longer dedupes. Retrying now is a
            // brand-new charge even though we are "using idempotency".
            val d = policy.decide(
                CallOutcome.Failed(RetryCause.READ_TIMEOUT),
                ctx(replaySafe = false),
            )
            assertIs<RetryDecision.StopAndReconcile>(d, "got $d")
        }

        @Test
        fun `an expired key does not block causes that never landed`() {
            // Nothing to dedupe, so key expiry is irrelevant.
            val d = policy.decide(
                CallOutcome.Failed(RetryCause.DNS_FAILURE),
                ctx(replaySafe = false),
            )
            assertIs<RetryDecision.Retry>(d, "got $d")
        }
    }

    // ------------------------------------------- giving up is not the same as failing

    @Nested
    inner class ExhaustionNeverFailsThePayment {

        @Test
        fun `exhausting attempts stops and reconciles rather than failing`() {
            val d = policy.decide(
                CallOutcome.Failed(RetryCause.BAD_GATEWAY),
                ctx(attempt = policy.maxAttempts - 1),
            )
            assertIs<RetryDecision.StopAndReconcile>(
                d,
                "running out of retries tells you nothing about the money; got $d",
            )
        }

        @Test
        fun `the last permitted attempt still retries`() {
            val d = policy.decide(
                CallOutcome.Failed(RetryCause.BAD_GATEWAY),
                ctx(attempt = policy.maxAttempts - 2),
            )
            assertIs<RetryDecision.Retry>(d, "got $d")
        }

        @Test
        fun `exceeding the elapsed budget stops and reconciles`() {
            val d = policy.decide(
                CallOutcome.Failed(RetryCause.CONNECT_TIMEOUT),
                ctx(elapsedMs = policy.maxElapsedMs + 1),
            )
            assertIs<RetryDecision.StopAndReconcile>(d, "got $d")
        }

        @Test
        fun `no network failure ever produces a Terminal decision`() {
            RetryCause.entries.forEach { cause ->
                listOf(true, false).forEach { idempotent ->
                    listOf(true, false).forEach { replaySafe ->
                        val d = policy.decide(
                            CallOutcome.Failed(cause),
                            ctx(
                                attempt = 99,
                                elapsedMs = 999_999,
                                idempotent = idempotent,
                                replaySafe = replaySafe,
                            ),
                        )
                        assertTrue(
                            d !is RetryDecision.Terminal,
                            "$cause (idempotent=$idempotent, replaySafe=$replaySafe) must never " +
                                "terminally fail a payment; got $d",
                        )
                    }
                }
            }
        }
    }

    // ------------------------------------------------------- authoritative answers

    @Nested
    inner class AuthoritativeOutcomes {

        @Test
        fun `success is done`() {
            assertEquals(RetryDecision.Done, policy.decide(CallOutcome.Success(), ctx()))
        }

        @Test
        fun `a replayed success is still done`() {
            // The server recognised our key and returned the original response. That is
            // the mechanism working correctly, not an error.
            val d = policy.decide(
                CallOutcome.Success(replayedFromIdempotencyCache = true),
                ctx(attempt = 3),
            )
            assertEquals(RetryDecision.Done, d)
        }

        @Test
        fun `a decline is terminal and carries the reason through`() {
            val d = policy.decide(
                CallOutcome.Declined(FailureReason.INSUFFICIENT_FUNDS),
                ctx(),
            )
            assertEquals(RetryDecision.Terminal(FailureReason.INSUFFICIENT_FUNDS), d)
        }

        @Test
        fun `a decline is terminal even on the very last attempt`() {
            val d = policy.decide(
                CallOutcome.Declined(FailureReason.RISK_REJECTED),
                ctx(attempt = 99, elapsedMs = 999_999),
            )
            assertEquals(RetryDecision.Terminal(FailureReason.RISK_REJECTED), d)
        }
    }

    // ----------------------------------------------------------------- the backoff

    @Nested
    inner class Backoff {

        @Test
        fun `delay doubles per attempt`() {
            val delays = (0..3).map {
                val d = policy.decide(CallOutcome.Failed(RetryCause.CONNECT_TIMEOUT), ctx(attempt = it))
                assertIs<RetryDecision.Retry>(d).delayMs
            }
            assertEquals(listOf(500L, 1_000L, 2_000L, 4_000L), delays)
        }

        @Test
        fun `delay is capped at maxDelayMs`() {
            val wide = RetryPolicy(maxAttempts = 40, maxElapsedMs = Long.MAX_VALUE, jitter = { it })
            val d = wide.decide(CallOutcome.Failed(RetryCause.CONNECT_TIMEOUT), ctx(attempt = 20))
            assertEquals(wide.maxDelayMs, assertIs<RetryDecision.Retry>(d).delayMs)
        }

        @Test
        fun `jitter is applied to the computed delay`() {
            val jittered = RetryPolicy(jitter = { it / 2 })
            val d = jittered.decide(CallOutcome.Failed(RetryCause.CONNECT_TIMEOUT), ctx(attempt = 1))
            assertEquals(500L, assertIs<RetryDecision.Retry>(d).delayMs)
        }

        @Test
        fun `a concurrent in-progress response backs off rather than giving up`() {
            // 409: our first request is executing right now. Wait it out and poll.
            val d = policy.decide(
                CallOutcome.Failed(RetryCause.CONCURRENT_IN_PROGRESS),
                ctx(attempt = 0),
            )
            assertIs<RetryDecision.Retry>(d, "got $d")
        }
    }

    // ------------------------------------------------ regressions from the review

    @Nested
    inner class RegressionsFromReview {

        @Test
        fun `a server Retry-After is honoured as a floor`() {
            val d = policy.decide(
                CallOutcome.Failed(RetryCause.RATE_LIMITED, retryAfterMs = 12_000),
                ctx(attempt = 0),
            )
            assertTrue(
                assertIs<RetryDecision.Retry>(d).delayMs >= 12_000,
                "Retry-After means 'not before', so we must never return early; got $d",
            )
        }

        @Test
        fun `a server Retry-After is jittered so a synchronised fleet does not stampede`() {
            // 429 and 503 are exactly when every client is handed the SAME number. An
            // un-jittered sleep re-synchronises a million handsets onto one instant and
            // takes the PSP down a second time.
            val d = policy.decide(
                CallOutcome.Failed(RetryCause.RATE_LIMITED, retryAfterMs = 12_000),
                ctx(attempt = 0),
            )
            assertEquals(
                12_000 + policy.retryAfterJitterSpreadMs,
                assertIs<RetryDecision.Retry>(d).delayMs,
                "identity jitter must add the full spread on top of the floor",
            )
        }

        @Test
        fun `an absurd Retry-After becomes reconciliation rather than a day-long sleep`() {
            // A PSP bug or a misconfigured edge sends Retry-After: 86400.
            val d = policy.decide(
                CallOutcome.Failed(RetryCause.BAD_GATEWAY, retryAfterMs = 86_400_000),
                ctx(attempt = 0),
            )
            assertIs<RetryDecision.StopAndReconcile>(
                d,
                "a server instruction must not silently override our own budget; got $d",
            )
        }

        @Test
        fun `a retry whose delay would blow the budget stops before sleeping`() {
            // Retrospective budget checks ("have I already overrun?") always overshoot by
            // one delay plus one call duration. The user sees a spinner that outlives its
            // own timeout. Check predictively instead.
            val remaining = policy.expectedAttemptDurationMs + 100
            val d = policy.decide(
                CallOutcome.Failed(RetryCause.CONNECT_TIMEOUT),
                ctx(attempt = 3, elapsedMs = policy.maxElapsedMs - remaining),
            )
            assertIs<RetryDecision.StopAndReconcile>(
                d,
                "a 4000ms delay plus a 5000ms attempt cannot fit in ${remaining}ms; got $d",
            )
        }

        @Test
        fun `a retry that fits inside the remaining budget still proceeds`() {
            val comfortable = policy.expectedAttemptDurationMs + 4_000 + 1
            val d = policy.decide(
                CallOutcome.Failed(RetryCause.CONNECT_TIMEOUT),
                ctx(attempt = 3, elapsedMs = policy.maxElapsedMs - comfortable),
            )
            assertIs<RetryDecision.Retry>(d, "got $d")
        }

        @Test
        fun `retention policy is injected rather than reached for globally`() {
            // Onboarding a second PSP with a 1-hour window must not require editing a
            // const. The same decision flips purely on the context flag.
            val outcome = CallOutcome.Failed(RetryCause.READ_TIMEOUT)
            assertIs<RetryDecision.Retry>(policy.decide(outcome, ctx(replaySafe = true)))
            assertIs<RetryDecision.StopAndReconcile>(policy.decide(outcome, ctx(replaySafe = false)))
        }
    }
}
