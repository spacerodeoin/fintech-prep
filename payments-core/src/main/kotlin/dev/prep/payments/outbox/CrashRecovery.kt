package dev.prep.payments.outbox

import dev.prep.payments.Effect
import dev.prep.payments.Payment
import dev.prep.payments.PaymentId
import dev.prep.payments.PaymentState

sealed interface RecoveryAction {

    /**
     * We hold a non-terminal payment with nothing queued to advance it. Either the work
     * finished and the entry was reaped, or it never ran. Both look identical from here,
     * so ask the server rather than guessing.
     */
    data class Reconcile(val paymentId: PaymentId, val reason: String) : RecoveryAction

    /** The payment already resolved; this queued effect is meaningless now. */
    data class DropStaleEntry(val id: OutboxId, val reason: String) : RecoveryAction

    /**
     * An observed state that the write-ahead invariant says cannot happen. Something
     * wrote non-atomically, or storage lost a write. Never repair silently — a
     * reconciliation built on corrupt local state is worse than no reconciliation.
     */
    data class ReportCorruption(val paymentId: PaymentId, val detail: String) : RecoveryAction

    /** An abandoned draft that never left the device. Safe to forget. */
    data class Discard(val paymentId: PaymentId) : RecoveryAction
}

/**
 * Cold-start planner. Runs once on process launch, before any worker starts.
 *
 * This is where Session 1's rule that a PSP event on a `Created` payment is *Illegal*
 * finally earns its keep: it is only true because write-ahead ordering guarantees a
 * payment reaches `Pending` — and enqueues its effect in the same transaction — before
 * anything is sent. If that invariant holds, `Created` with a queued effect is impossible.
 * So when you observe it, you have found real corruption, not an edge case to paper over.
 *
 * Emit nothing for healthy rows: a non-terminal payment that already has work queued is
 * simply the scheduler's job, not recovery's.
 */
object CrashRecovery {

    fun plan(
        payments: List<Payment>,
        entries: List<OutboxEntry>,
        nowMs: Long,
    ): List<RecoveryAction> {
        val actions = mutableListOf<RecoveryAction>()
        val entriesByPayment = entries.groupBy { it.paymentId }
        val known = payments.mapTo(HashSet()) { it.id }

        for (payment in payments) {
            val queued = entriesByPayment[payment.id].orEmpty()
            val state = payment.state
            when {
                // Created + queued effect is impossible under atomic write-ahead ordering.
                // Report it; never patch it into something plausible. Created + nothing is
                // just an abandoned draft.
                state is PaymentState.Created ->
                    actions += if (queued.isEmpty()) {
                        RecoveryAction.Discard(payment.id)
                    } else {
                        RecoveryAction.ReportCorruption(
                            payment.id,
                            "Created payment has ${queued.size} queued effect(s); write-ahead invariant broken",
                        )
                    }

                // Terminal: the payment is resolved. Stale effects are meaningless and
                // dropped — except a terminal notification, which the user still needs.
                state.isTerminal ->
                    queued.forEach { e ->
                        if (isStaleForResolved(e)) {
                            actions += RecoveryAction.DropStaleEntry(e.id, "payment already resolved")
                        }
                    }

                // Non-terminal with no active work: the effect either ran and was reaped or
                // never ran — indistinguishable from here, so ask the server. A DONE-only or
                // empty outbox means we crashed between executing and applying the result.
                else ->
                    if (queued.none { it.status == OutboxStatus.PENDING || it.status == OutboxStatus.LEASED }) {
                        actions += RecoveryAction.Reconcile(
                            payment.id,
                            "non-terminal payment with no queued work; outcome unknown",
                        )
                    }
            }
        }

        // An outbox row with no owning payment cannot exist if the write was atomic.
        entries.asSequence()
            .map { it.paymentId }
            .filter { it !in known }
            .distinct()
            .forEach { orphan ->
                actions += RecoveryAction.ReportCorruption(orphan, "outbox entry has no payment record")
            }

        return actions
    }

    private fun isStaleForResolved(e: OutboxEntry): Boolean =
        (e.status == OutboxStatus.PENDING || e.status == OutboxStatus.LEASED) &&
            e.effect !is Effect.NotifyTerminal
}
