package dev.prep.payments.outbox

import dev.prep.payments.Effect
import dev.prep.payments.Money
import dev.prep.payments.PaymentId
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * This suite IS the spec. Groups are ordered by blast radius: the first one sends a
 * capture to the PSP before its own authorize.
 */
class OutboxSchedulerTest {

    private val now = 1_785_000_000_000L
    private val payA = PaymentId("pay_a")
    private val payB = PaymentId("pay_b")
    private val payC = PaymentId("pay_c")

    private var idCounter = 0

    private fun entry(
        payment: PaymentId,
        seq: Long,
        status: OutboxStatus = OutboxStatus.PENDING,
        enqueuedAtMs: Long = now,
        leaseExpiresAtMs: Long? = null,
        notBeforeMs: Long = 0,
        effect: Effect = Effect.CallPspAuthorize(payment, Money(100_00)),
    ) = OutboxEntry(
        id = OutboxId("ob_${idCounter++}"),
        paymentId = payment,
        effect = effect,
        seq = seq,
        status = status,
        attempt = 0,
        enqueuedAtMs = enqueuedAtMs,
        leaseExpiresAtMs = leaseExpiresAtMs,
        notBeforeMs = notBeforeMs,
    )

    private fun tick(entries: List<OutboxEntry>, freeSlots: Int = 8) =
        OutboxScheduler.selectDispatchable(entries, nowMs = now, freeSlots = freeSlots)

    /** The entries granted this tick, unwrapped from their lease claims. */
    private fun select(entries: List<OutboxEntry>, freeSlots: Int = 8) =
        tick(entries, freeSlots).claims.map { it.entry }

    // --------------------------------------------- per-payment serialisation

    @Nested
    inner class OneInFlightPerPayment {

        @Test
        fun `never returns two entries for the same payment`() {
            // Two concurrent effects on one payment reorder against each other, and the
            // PSP sees the capture before the authorize.
            val selected = select(listOf(entry(payA, 1), entry(payA, 2), entry(payA, 3)))
            assertEquals(1, selected.size, "got $selected")
        }

        @Test
        fun `picks the lowest sequence within a payment`() {
            val selected = select(listOf(entry(payA, 3), entry(payA, 1), entry(payA, 2)))
            assertEquals(1L, selected.single().seq)
        }

        @Test
        fun `a payment with a live lease is skipped entirely`() {
            val selected = select(
                listOf(
                    entry(payA, 1, OutboxStatus.LEASED, leaseExpiresAtMs = now + 30_000),
                    entry(payA, 2),
                ),
            )
            assertTrue(selected.isEmpty(), "a worker already holds this payment; got $selected")
        }

        @Test
        fun `distinct payments dispatch in parallel`() {
            val selected = select(listOf(entry(payA, 1), entry(payB, 1), entry(payC, 1)))
            assertEquals(3, selected.size)
            assertEquals(setOf(payA, payB, payC), selected.map { it.paymentId }.toSet())
        }

        @Test
        fun `completed entries are skipped`() {
            val selected = select(
                listOf(entry(payA, 1, OutboxStatus.DONE), entry(payA, 2)),
            )
            assertEquals(2L, selected.single().seq)
        }

        @Test
        fun `an all-done payment yields nothing`() {
            val selected = select(
                listOf(entry(payA, 1, OutboxStatus.DONE), entry(payA, 2, OutboxStatus.DONE)),
            )
            assertTrue(selected.isEmpty(), "got $selected")
        }
    }

    // ------------------------------------------------------ lease reclamation

    @Nested
    inner class LeaseReclamation {

        @Test
        fun `an expired lease is reclaimable`() {
            // The worker died. It cannot release its own lease, so the lease times out.
            val selected = select(
                listOf(entry(payA, 1, OutboxStatus.LEASED, leaseExpiresAtMs = now - 1)),
            )
            assertEquals(1L, selected.single().seq, "got $selected")
        }

        @Test
        fun `a lease expiring exactly now is reclaimable`() {
            val selected = select(
                listOf(entry(payA, 1, OutboxStatus.LEASED, leaseExpiresAtMs = now)),
            )
            assertEquals(1, selected.size, "the boundary must reclaim, not stall; got $selected")
        }

        @Test
        fun `a reclaimed entry still wins over a later pending one`() {
            // Ordering is by seq, not by status. The dead worker's entry is still first.
            val selected = select(
                listOf(
                    entry(payA, 1, OutboxStatus.LEASED, leaseExpiresAtMs = now - 1),
                    entry(payA, 2),
                ),
            )
            assertEquals(1L, selected.single().seq)
        }

        @Test
        fun `a leased entry with no expiry is treated as live`() {
            // Missing expiry is ambiguous. Fail closed: double-sending is worse than
            // waiting for an operator to notice a stuck row.
            val selected = select(
                listOf(entry(payA, 1, OutboxStatus.LEASED, leaseExpiresAtMs = null)),
            )
            assertTrue(selected.isEmpty(), "got $selected")
        }
    }

    // ---------------------------------------------------------------- poison

    @Nested
    inner class QuarantinePoisonsThePaymentNotTheQueue {

        @Test
        fun `a quarantined entry blocks later effects for its own payment`() {
            // Running seq 2 would act on a state that seq 1 never established.
            val selected = select(
                listOf(entry(payA, 1, OutboxStatus.QUARANTINED), entry(payA, 2)),
            )
            assertTrue(selected.isEmpty(), "got $selected")
        }

        @Test
        fun `a quarantined entry blocks earlier pending effects too`() {
            // The payment is untrustworthy as a whole, regardless of sequence position.
            val selected = select(
                listOf(entry(payA, 1), entry(payA, 5, OutboxStatus.QUARANTINED)),
            )
            assertTrue(selected.isEmpty(), "got $selected")
        }

        @Test
        fun `a quarantined payment does not block unrelated payments`() {
            // Head-of-line blocking: one poison row must not freeze everyone's money.
            val selected = select(
                listOf(entry(payA, 1, OutboxStatus.QUARANTINED), entry(payB, 1)),
            )
            assertEquals(payB, selected.single().paymentId)
        }
    }

    // ------------------------------------------------------ fairness and caps

    @Nested
    inner class FairnessAndConcurrency {

        @Test
        fun `respects the global concurrency cap`() {
            val selected = select(
                listOf(entry(payA, 1), entry(payB, 1), entry(payC, 1)),
                freeSlots = 2,
            )
            assertEquals(2, selected.size)
        }

        @Test
        fun `oldest enqueued payment goes first when capacity is scarce`() {
            // Otherwise a chatty payment starves everyone behind it.
            val selected = select(
                listOf(
                    entry(payA, 1, enqueuedAtMs = now - 1_000),
                    entry(payB, 1, enqueuedAtMs = now - 9_000),
                    entry(payC, 1, enqueuedAtMs = now - 5_000),
                ),
                freeSlots = 1,
            )
            assertEquals(payB, selected.single().paymentId)
        }

        @Test
        fun `selection is deterministic when timestamps tie`() {
            val entries = listOf(entry(payC, 1), entry(payA, 1), entry(payB, 1))
            assertEquals(
                select(entries, freeSlots = 2).map { it.id },
                select(entries.reversed(), freeSlots = 2).map { it.id },
                "a tie must not depend on input order, or replay diverges",
            )
        }

        @Test
        fun `a zero cap dispatches nothing`() {
            assertTrue(select(listOf(entry(payA, 1)), freeSlots = 0).isEmpty())
        }

        @Test
        fun `an empty outbox yields nothing`() {
            assertTrue(select(emptyList()).isEmpty())
        }

        @Test
        fun `live leases consume no capacity but still exclude their payment`() {
            val selected = select(
                listOf(
                    entry(payA, 1, OutboxStatus.LEASED, leaseExpiresAtMs = now + 30_000),
                    entry(payB, 1),
                    entry(payC, 1),
                ),
                freeSlots = 2,
            )
            assertEquals(setOf(payB, payC), selected.map { it.paymentId }.toSet())
        }
    }

    // ------------------------------------------------ backoff and wake-up timing

    @Nested
    inner class BackoffAndWakeUp {

        @Test
        fun `an entry inside its backoff window is not dispatched`() {
            // Session 2 computed Retry(4000). If the scheduler ignores notBeforeMs, all
            // of that jittered backoff is discarded and we hammer the PSP on every tick.
            val t = tick(listOf(entry(payA, 1, notBeforeMs = now + 4_000)))
            assertTrue(t.claims.isEmpty(), "got ${t.claims}")
        }

        @Test
        fun `an entry eligible exactly now is dispatched`() {
            val t = tick(listOf(entry(payA, 1, notBeforeMs = now)))
            assertEquals(1, t.claims.size, "the boundary must dispatch, not stall")
        }

        @Test
        fun `a backed-off head parks its whole payment`() {
            // A later seq must never leapfrog a waiting earlier one, or the PSP sees
            // effects out of order.
            val t = tick(listOf(entry(payA, 1, notBeforeMs = now + 4_000), entry(payA, 2)))
            assertTrue(t.claims.isEmpty(), "seq 2 must not jump the queue; got ${t.claims}")
        }

        @Test
        fun `the next eligible time is the earliest backoff expiry`() {
            // Without this the caller cannot schedule a wake-up: an empty result is
            // indistinguishable from "nothing will ever be ready", so it either polls hot
            // and burns battery or sleeps on a guess and overshoots the backoff.
            val t = tick(
                listOf(
                    entry(payA, 1, notBeforeMs = now + 9_000),
                    entry(payB, 1, notBeforeMs = now + 2_000),
                    entry(payC, 1, notBeforeMs = now + 5_000),
                ),
            )
            assertTrue(t.claims.isEmpty())
            assertEquals(now + 2_000, t.nextEligibleAtMs)
        }

        @Test
        fun `a live lease reports its expiry as the next eligible time`() {
            // That is when the row becomes reclaimable if its worker never comes back.
            val t = tick(listOf(entry(payA, 1, OutboxStatus.LEASED, leaseExpiresAtMs = now + 30_000)))
            assertEquals(now + 30_000, t.nextEligibleAtMs)
        }

        @Test
        fun `work that did not fit reports now so the caller comes straight back`() {
            val t = tick(listOf(entry(payA, 1), entry(payB, 1), entry(payC, 1)), freeSlots = 1)
            assertEquals(1, t.claims.size)
            assertEquals(now, t.nextEligibleAtMs, "a freed slot should be used immediately")
        }

        @Test
        fun `a drained outbox has no next eligible time`() {
            val t = tick(listOf(entry(payA, 1, OutboxStatus.DONE)))
            assertEquals(null, t.nextEligibleAtMs, "nothing a timer can fix")
        }

        @Test
        fun `a quarantined payment has no next eligible time`() {
            // It needs an operator, not a wake-up. Reporting a timestamp here would spin
            // the caller forever on a row that will never become runnable.
            val t = tick(listOf(entry(payA, 1, OutboxStatus.QUARANTINED)))
            assertEquals(null, t.nextEligibleAtMs)
        }

        @Test
        fun `a lease with no expiry has no next eligible time`() {
            val t = tick(listOf(entry(payA, 1, OutboxStatus.LEASED, leaseExpiresAtMs = null)))
            assertEquals(null, t.nextEligibleAtMs, "ambiguous rows await an operator, not a timer")
        }
    }

    // ------------------------------------------------------------ lease claims

    @Nested
    inner class LeaseClaims {

        @Test
        fun `every claim carries the lease the caller must persist`() {
            // Lease duration is scheduler policy. Left to the caller, a value shorter than
            // the effect's own network budget lets a slow-but-alive worker be reclaimed --
            // a duplicate dispatch that a correct compare-and-set happily permits.
            val claim = tick(listOf(entry(payA, 1))).claims.single()
            assertEquals(now + OutboxScheduler.LEASE_DURATION_MS, claim.leaseExpiresAtMs)
        }

        @Test
        fun `the lease duration is overridable per call site`() {
            val t = OutboxScheduler.selectDispatchable(
                listOf(entry(payA, 1)),
                nowMs = now,
                freeSlots = 1,
                leaseDurationMs = 5_000,
            )
            assertEquals(now + 5_000, t.claims.single().leaseExpiresAtMs)
        }
    }

    // ------------------------------------------------ regressions from the review

    @Nested
    inner class RegressionsFromReview {

        @Test
        fun `fairness follows eligibility not the original enqueue time`() {
            // payA has failed repeatedly and is only now leaving backoff. Sorting on
            // enqueuedAtMs alone would hand it the slot every tick on the strength of an
            // old timestamp -- it fails, backs off, takes the slot again, and payB never
            // runs. Order by when each became runnable instead.
            val t = tick(
                listOf(
                    entry(payA, 1, enqueuedAtMs = now - 60_000, notBeforeMs = now),
                    entry(payB, 1, enqueuedAtMs = now - 10_000),
                ),
                freeSlots = 1,
            )
            assertEquals(payB, t.claims.single().entry.paymentId, "the retrier must not starve payB")
        }

        @Test
        fun `a fresh entry still beats a later-enqueued one`() {
            // Sanity: the eligibility rule must not break plain FIFO for work that has
            // never been retried.
            val t = tick(
                listOf(
                    entry(payA, 1, enqueuedAtMs = now - 60_000),
                    entry(payB, 1, enqueuedAtMs = now - 10_000),
                ),
                freeSlots = 1,
            )
            assertEquals(payA, t.claims.single().entry.paymentId)
        }
    }
}
