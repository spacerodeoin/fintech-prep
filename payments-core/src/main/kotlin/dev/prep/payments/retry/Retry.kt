package dev.prep.payments.retry

import dev.prep.payments.FailureReason

/**
 * Why a call did not return an authoritative answer.
 *
 * [mayHaveLanded] is the single most important bit in this entire file. The client cannot
 * distinguish "the request never arrived" from "the request executed and the response was
 * lost" — but it *can* know which failures are capable of that ambiguity. Retrying a
 * non-idempotent request whose cause may have landed is how you double-charge someone.
 */
enum class RetryCause(val mayHaveLanded: Boolean) {
    /** Never resolved a host. Nothing was sent. */
    DNS_FAILURE(false),

    /** TCP handshake never completed. Nothing was sent. */
    CONNECT_TIMEOUT(false),

    /** Actively refused. Nothing was sent. */
    CONNECTION_REFUSED(false),

    /** TLS negotiation failed — including a pin mismatch. Nothing was sent. */
    TLS_HANDSHAKE_FAILURE(false),

    /** 429. The edge rejected us before the handler ran. */
    RATE_LIMITED(false),

    /** Request was fully written; the response never came. It may have executed. */
    READ_TIMEOUT(true),

    /** 500. Can be thrown *after* the charge commits. */
    SERVER_ERROR_5XX(true),

    /** 502/503/504. The gateway does not know what the origin did. */
    BAD_GATEWAY(true),

    /** 409. A request with this key is executing right now. It definitely landed. */
    CONCURRENT_IN_PROGRESS(true),
}

/** What came back from one attempt. */
sealed interface CallOutcome {
    /**
     * The PSP accepted it. [replayedFromIdempotencyCache] is true when the server
     * recognised our key and returned the original response instead of re-executing.
     * Still a success — this is the mechanism working, not a problem.
     */
    data class Success(val replayedFromIdempotencyCache: Boolean = false) : CallOutcome

    /** An authoritative no. The only outcome that may terminally fail a payment. */
    data class Declined(val reason: FailureReason) : CallOutcome

    /** No authoritative answer. [retryAfterMs] is the server's `Retry-After`, if sent. */
    data class Failed(
        val cause: RetryCause,
        val retryAfterMs: Long? = null,
    ) : CallOutcome
}

data class RetryContext(
    /** 0-based index of the attempt that just finished. */
    val attempt: Int,

    /**
     * Time spent on this payment so far, measured with a **monotonic** clock.
     *
     * Deliberately a duration rather than a pair of wall-clock instants: a difference of
     * two wall-clock readings is not a duration, because the clock can move between them.
     */
    val elapsedMs: Long,

    /**
     * Does this endpoint actually honour our idempotency key? A `POST /payments` does.
     * A legacy endpoint that ignores the header does not, and that changes everything.
     */
    val requestIsIdempotent: Boolean,

    /**
     * Is our key still inside the server's dedup window? Computed by the caller via
     * [IdempotencyKeyPolicy.isReplaySafe].
     *
     * Supplied rather than derived because retention is a per-PSP parameter and this
     * class has no business knowing the mechanics — the same reason every other tunable
     * here is a constructor argument. No default: an unconsidered `true` fails open.
     */
    val replayIsStillDeduplicated: Boolean,
)

sealed interface RetryDecision {
    /** Try again after [delayMs]. */
    data class Retry(val delayMs: Long) : RetryDecision

    /**
     * Stop hammering the network — but the payment's outcome is still UNKNOWN.
     * Hand it to the state machine as Pending and let reconciliation resolve it.
     * This must never be rendered to the user as a failure.
     */
    data class StopAndReconcile(val reason: String) : RetryDecision

    /** The PSP gave an authoritative no. Safe to fail the payment. */
    data class Terminal(val reason: FailureReason) : RetryDecision

    /** Authoritative yes. Nothing more to do. */
    data object Done : RetryDecision
}
