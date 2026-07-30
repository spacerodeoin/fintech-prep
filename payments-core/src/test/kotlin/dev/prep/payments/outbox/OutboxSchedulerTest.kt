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
    )

    private fun select(entries: List<OutboxEntry>, maxConcurrent: Int = 8) =
        OutboxScheduler.selectDispatchable(entries, nowMs = now, maxConcurrent = maxConcurrent)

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
                maxConcurrent = 2,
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
                maxConcurrent = 1,
            )
            assertEquals(payB, selected.single().paymentId)
        }

        @Test
        fun `selection is deterministic when timestamps tie`() {
            val entries = listOf(entry(payC, 1), entry(payA, 1), entry(payB, 1))
            assertEquals(
                select(entries, maxConcurrent = 2).map { it.id },
                select(entries.reversed(), maxConcurrent = 2).map { it.id },
                "a tie must not depend on input order, or replay diverges",
            )
        }

        @Test
        fun `a zero cap dispatches nothing`() {
            assertTrue(select(listOf(entry(payA, 1)), maxConcurrent = 0).isEmpty())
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
                maxConcurrent = 2,
            )
            assertEquals(setOf(payB, payC), selected.map { it.paymentId }.toSet())
        }
    }
}
