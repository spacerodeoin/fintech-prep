package dev.prep.payments.outbox

import dev.prep.payments.Effect
import dev.prep.payments.PaymentId

@JvmInline
value class OutboxId(val value: String)

enum class OutboxStatus {
    /** Durably recorded, not yet claimed by a worker. */
    PENDING,

    /** A worker holds a lease and is executing it right now. */
    LEASED,

    /** Executed and acknowledged. Kept briefly for auditing, then reaped. */
    DONE,

    /**
     * Failed in a way that repeating will not fix. Poisons its whole payment: later
     * effects must not run against a payment whose earlier effect never applied.
     */
    QUARANTINED,
}

/**
 * One durable side effect, written in the *same transaction* as the state change that
 * produced it.
 *
 * That atomicity is the entire point of the pattern. Persist the state and then enqueue,
 * and a crash between the two loses the effect forever — the payment sits in Pending with
 * nothing on Earth about to send it. Enqueue and then persist the state, and a crash
 * replays an effect the state machine never authorised.
 */
data class OutboxEntry(
    val id: OutboxId,
    val paymentId: PaymentId,
    val effect: Effect,

    /**
     * Monotonic per payment. Defines execution order *within* one payment; entries for
     * different payments are unordered with respect to each other.
     */
    val seq: Long,

    val status: OutboxStatus,
    val attempt: Int,
    val enqueuedAtMs: Long,

    /**
     * Wall-clock expiry of the current lease, set while [status] is [OutboxStatus.LEASED].
     *
     * A worker that dies mid-execution cannot release its own lease, so the lease has to
     * time out instead. This is why execution must be idempotent: the reclaiming worker
     * has no way to learn whether the original attempt reached the PSP.
     */
    val leaseExpiresAtMs: Long? = null,

    /**
     * Earliest wall-clock time this entry may be dispatched. This is where Session 2's
     * backoff actually lands: a failed attempt computes `Retry(delayMs)`, and the executor
     * persists `nowMs + delayMs` here so the row genuinely waits instead of being
     * re-sent on the next scheduler tick. Default 0 means "eligible immediately" — a
     * freshly enqueued entry has no reason to wait.
     *
     * Without this field the scheduler cannot express backoff at all, so it hammers the
     * PSP as fast as it can loop, which is exactly the stampede the jitter was meant to
     * prevent.
     */
    val notBeforeMs: Long = 0,
)
