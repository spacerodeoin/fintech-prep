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

    /**
     * A poisoned payment that no timer will ever un-stick: the scheduler refuses to
     * dispatch it and nothing else will move it.
     *
     * Emitted once per cold start rather than never, because the alert raised at
     * quarantine time can be lost with the process that raised it, and cold start is the
     * natural place to notice that money has been parked for three days. Deliberately not
     * a [Reconcile] — asking the PSP again changes nothing while the queue stays blocked.
     */
    data class EscalateQuarantined(
        val paymentId: PaymentId,
        val parkedSinceMs: Long,
    ) : RecoveryAction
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

                // Terminal: the payment is resolved. Every remaining row is now dead
                // weight and gets reaped — DONE, QUARANTINED, and stale PENDING/LEASED
                // effects alike — with ONE exception: a terminal notification that has not
                // yet fired, because the user still has to be told the outcome.
                state.isTerminal ->
                    queued.forEach { e ->
                        if (isStaleForResolved(e)) {
                            actions += RecoveryAction.DropStaleEntry(e.id, "payment already resolved")
                        }
                    }

                // Non-terminal.
                else -> {
                    val hasActiveWork = queued.any {
                        it.status == OutboxStatus.PENDING || it.status == OutboxStatus.LEASED
                    }
                    val quarantined = queued.filter { it.status == OutboxStatus.QUARANTINED }
                    when {
                        // A poison entry parks the payment: the scheduler already refuses
                        // to dispatch it, so recovery must NOT reconcile it on every cold
                        // start or the two components loop against each other forever.
                        // Escalating instead keeps stuck money visible without the loop.
                        quarantined.isNotEmpty() -> actions += RecoveryAction.EscalateQuarantined(
                            payment.id,
                            parkedSinceMs = quarantined.minOf { it.enqueuedAtMs },
                        )

                        // Active work exists: the scheduler owns it. Recovery must not
                        // duplicate its job.
                        hasActiveWork -> Unit

                        // No active work: the effect either ran and was reaped or never
                        // ran — indistinguishable from here, so ask the server. A DONE-only
                        // or empty outbox means we crashed between executing and applying.
                        else -> actions += RecoveryAction.Reconcile(
                            payment.id,
                            "non-terminal payment with no queued work; outcome unknown",
                        )
                    }

                    // Reap completed rows the pipeline has already moved past. Without
                    // this a long-lived payment accumulates DONE entries for the life of
                    // the install. A DONE row with no live successor is kept: it may be
                    // the only evidence of what happened.
                    val highestLiveSeq = queued
                        .filter { it.status != OutboxStatus.DONE }
                        .maxOfOrNull { it.seq }
                    if (highestLiveSeq != null) {
                        queued.filter { it.status == OutboxStatus.DONE && it.seq < highestLiveSeq }
                            .forEach {
                                actions += RecoveryAction.DropStaleEntry(
                                    it.id,
                                    "completed and superseded by later work",
                                )
                            }
                    }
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

    /**
     * On a resolved payment, everything is stale and reapable except a terminal
     * notification still waiting to be delivered — dropping that is how a successful
     * payment silently never confirms to the user.
     */
    private fun isStaleForResolved(e: OutboxEntry): Boolean {
        val isUndeliveredNotification = e.effect is Effect.NotifyTerminal &&
            (e.status == OutboxStatus.PENDING || e.status == OutboxStatus.LEASED)
        return !isUndeliveredNotification
    }
}
