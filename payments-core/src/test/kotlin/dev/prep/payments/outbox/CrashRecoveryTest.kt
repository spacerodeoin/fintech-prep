package dev.prep.payments.outbox

import dev.prep.payments.Effect
import dev.prep.payments.FailureReason
import dev.prep.payments.Money
import dev.prep.payments.Payment
import dev.prep.payments.PaymentId
import dev.prep.payments.PaymentState
import dev.prep.payments.PspRef
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CrashRecoveryTest {

    private val now = 1_785_000_000_000L
    private val amount = Money(125_00)
    private val ref = PspRef("psp_txn_abc")
    private val payA = PaymentId("pay_a")
    private val payB = PaymentId("pay_b")

    private var idCounter = 0

    private fun payment(id: PaymentId, state: PaymentState) =
        Payment(id = id, amount = amount, state = state, lastSeq = null)

    private fun entry(
        payment: PaymentId,
        seq: Long = 1,
        status: OutboxStatus = OutboxStatus.PENDING,
        effect: Effect = Effect.CallPspAuthorize(payment, amount),
    ) = OutboxEntry(
        id = OutboxId("ob_${idCounter++}"),
        paymentId = payment,
        effect = effect,
        seq = seq,
        status = status,
        attempt = 0,
        enqueuedAtMs = now - 1_000,
    )

    private fun plan(payments: List<Payment>, entries: List<OutboxEntry>) =
        CrashRecovery.plan(payments, entries, nowMs = now)

    // ---------------------------------------------------- the unknown-outcome case

    @Nested
    inner class NonTerminalWithNothingQueued {

        @Test
        fun `a pending payment with no queued work must be reconciled`() {
            // Either the effect ran and its row was reaped, or it never ran. Identical
            // from here. Guessing either way is how you double-charge or lose money.
            val actions = plan(
                listOf(payment(payA, PaymentState.Pending(ref, sinceEpochMs = now - 60_000))),
                emptyList(),
            )
            assertIs<RecoveryAction.Reconcile>(actions.single(), "got $actions")
        }

        @Test
        fun `every non-terminal state with no queued work is reconciled`() {
            val states = listOf(
                PaymentState.Pending(ref, sinceEpochMs = now),
                PaymentState.Initiated(ref),
                PaymentState.Authorized(ref),
            )
            states.forEach { state ->
                val actions = plan(listOf(payment(payA, state)), emptyList())
                assertIs<RecoveryAction.Reconcile>(
                    actions.single(),
                    "$state with an empty outbox must reconcile; got $actions",
                )
            }
        }

        @Test
        fun `a healthy pending payment with queued work needs no recovery`() {
            // The scheduler owns this. Recovery must not duplicate its job.
            val actions = plan(
                listOf(payment(payA, PaymentState.Pending(ref, sinceEpochMs = now))),
                listOf(entry(payA)),
            )
            assertTrue(actions.isEmpty(), "got $actions")
        }

        @Test
        fun `an expired lease is left to the scheduler not to recovery`() {
            val stale = entry(payA, status = OutboxStatus.LEASED).copy(leaseExpiresAtMs = now - 1)
            val actions = plan(
                listOf(payment(payA, PaymentState.Pending(ref, sinceEpochMs = now))),
                listOf(stale),
            )
            assertTrue(actions.isEmpty(), "reclamation is the scheduler's job; got $actions")
        }

        @Test
        fun `a payment whose only entry is done must be reconciled`() {
            // The effect executed, but nothing advanced the state afterwards — so we
            // crashed between executing it and applying the result.
            val actions = plan(
                listOf(payment(payA, PaymentState.Pending(ref, sinceEpochMs = now))),
                listOf(entry(payA, status = OutboxStatus.DONE)),
            )
            assertIs<RecoveryAction.Reconcile>(actions.single(), "got $actions")
        }
    }

    // ---------------------------------------------------- the write-ahead invariant

    @Nested
    inner class WriteAheadInvariant {

        @Test
        fun `a created payment with nothing queued is an abandoned draft`() {
            val actions = plan(listOf(payment(payA, PaymentState.Created)), emptyList())
            assertIs<RecoveryAction.Discard>(actions.single(), "got $actions")
        }

        @Test
        fun `a created payment with queued work is corruption`() {
            // Write-ahead ordering says the state reaches Pending and enqueues its effect
            // in ONE transaction. Observing Created plus a queued effect means that write
            // was not atomic. This is the invariant Session 1 leans on when it calls a
            // PSP event on a Created payment Illegal.
            val actions = plan(listOf(payment(payA, PaymentState.Created)), listOf(entry(payA)))
            assertIs<RecoveryAction.ReportCorruption>(actions.single(), "got $actions")
        }

        @Test
        fun `an outbox entry with no payment record is corruption`() {
            val actions = plan(emptyList(), listOf(entry(payA)))
            assertIs<RecoveryAction.ReportCorruption>(actions.single(), "got $actions")
        }

        @Test
        fun `corruption is reported never silently repaired`() {
            // A reconciliation built on corrupt local state is worse than none at all.
            val actions = plan(listOf(payment(payA, PaymentState.Created)), listOf(entry(payA)))
            assertTrue(
                actions.none { it is RecoveryAction.Reconcile || it is RecoveryAction.Discard },
                "corrupt state must not be quietly patched up; got $actions",
            )
        }
    }

    // --------------------------------------------------------- resolved payments

    @Nested
    inner class TerminalPayments {

        @Test
        fun `a queued authorize for a resolved payment is dropped`() {
            val actions = plan(
                listOf(payment(payA, PaymentState.Succeeded(ref, amount))),
                listOf(entry(payA)),
            )
            assertIs<RecoveryAction.DropStaleEntry>(actions.single(), "got $actions")
        }

        @Test
        fun `a queued terminal notification survives`() {
            // The payment resolved but the user was never told. Dropping this is how a
            // successful payment silently never confirms.
            val notify = entry(
                payA,
                effect = Effect.NotifyTerminal(payA, PaymentState.Succeeded(ref, amount)),
            )
            val actions = plan(
                listOf(payment(payA, PaymentState.Succeeded(ref, amount))),
                listOf(notify),
            )
            assertTrue(
                actions.none { it is RecoveryAction.DropStaleEntry },
                "the user still needs telling; got $actions",
            )
        }

        @Test
        fun `a resolved payment with nothing queued needs no action`() {
            val actions = plan(
                listOf(payment(payA, PaymentState.Failed(ref, FailureReason.INSUFFICIENT_FUNDS))),
                emptyList(),
            )
            assertTrue(actions.isEmpty(), "got $actions")
        }

        @Test
        fun `a resolved payment is never reconciled`() {
            // Terminal is terminal. Re-asking the PSP invites a stale answer to reopen it.
            val actions = plan(
                listOf(payment(payA, PaymentState.Succeeded(ref, amount))),
                listOf(entry(payA, status = OutboxStatus.DONE)),
            )
            assertTrue(actions.none { it is RecoveryAction.Reconcile }, "got $actions")
        }
    }

    // ------------------------------------------------------------------ batching

    @Nested
    inner class MultiplePayments {

        @Test
        fun `each payment is planned independently`() {
            val actions = plan(
                listOf(
                    payment(payA, PaymentState.Pending(ref, sinceEpochMs = now)),
                    payment(payB, PaymentState.Created),
                ),
                emptyList(),
            )
            assertEquals(2, actions.size, "got $actions")
            assertTrue(actions.any { it is RecoveryAction.Reconcile })
            assertTrue(actions.any { it is RecoveryAction.Discard })
        }

        @Test
        fun `an empty store yields no actions`() {
            assertTrue(plan(emptyList(), emptyList()).isEmpty())
        }
    }

    // ------------------------------------------------ regressions from the review

    @Nested
    inner class RegressionsFromReview {

        @Test
        fun `a quarantined payment escalates instead of looping or going silent`() {
            // Reconciling it every cold start makes recovery and the scheduler argue
            // forever. Saying nothing leaves stuck money with zero signal, because the
            // alert raised at quarantine time dies with the process that raised it.
            val actions = plan(
                listOf(payment(payA, PaymentState.Pending(ref, sinceEpochMs = now))),
                listOf(entry(payA, status = OutboxStatus.QUARANTINED)),
            )
            assertIs<RecoveryAction.EscalateQuarantined>(actions.single(), "got $actions")
        }

        @Test
        fun `escalation reports how long the payment has been parked`() {
            val parked = now - 3 * 24 * 60 * 60 * 1000L
            val poison = entry(payA, status = OutboxStatus.QUARANTINED).copy(enqueuedAtMs = parked)
            val actions = plan(
                listOf(payment(payA, PaymentState.Pending(ref, sinceEpochMs = now))),
                listOf(poison),
            )
            val escalation = assertIs<RecoveryAction.EscalateQuarantined>(actions.single())
            assertEquals(parked, escalation.parkedSinceMs, "an operator needs to see the age")
        }

        @Test
        fun `a quarantined payment is never reconciled`() {
            val actions = plan(
                listOf(payment(payA, PaymentState.Pending(ref, sinceEpochMs = now))),
                listOf(
                    entry(payA, seq = 1, status = OutboxStatus.QUARANTINED),
                    entry(payA, seq = 2, status = OutboxStatus.PENDING),
                ),
            )
            assertTrue(
                actions.none { it is RecoveryAction.Reconcile },
                "asking the PSP again changes nothing while the queue stays blocked; got $actions",
            )
        }

        @Test
        fun `completed rows the pipeline has moved past are reaped`() {
            // Otherwise a long-lived payment accumulates DONE rows for the life of the
            // install -- terminal payments were already reaped, non-terminal ones were not.
            val actions = plan(
                listOf(payment(payA, PaymentState.Authorized(ref))),
                listOf(
                    entry(payA, seq = 1, status = OutboxStatus.DONE),
                    entry(payA, seq = 2, status = OutboxStatus.PENDING),
                ),
            )
            assertIs<RecoveryAction.DropStaleEntry>(actions.single(), "got $actions")
        }

        @Test
        fun `a completed row with no live successor is kept as evidence`() {
            val actions = plan(
                listOf(payment(payA, PaymentState.Pending(ref, sinceEpochMs = now))),
                listOf(entry(payA, status = OutboxStatus.DONE)),
            )
            assertTrue(
                actions.none { it is RecoveryAction.DropStaleEntry },
                "it may be the only record of what happened; got $actions",
            )
        }
    }
}
