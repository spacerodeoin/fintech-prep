package dev.prep.payments.outbox

/**
 * A claim on one entry, together with the lease the caller must persist for it.
 *
 * The lease expiry is computed here rather than left to the caller: pick a value shorter
 * than the effect's own timeout budget and the row is reclaimed while the first worker is
 * still legitimately running, which a perfectly correct compare-and-set will happily
 * permit because both claims are sequentially valid. Lease duration is scheduler policy.
 */
data class LeaseClaim(
    val entry: OutboxEntry,
    val leaseExpiresAtMs: Long,
)

/**
 * The result of one scheduler tick.
 *
 * [nextEligibleAtMs] is what lets the caller sleep correctly. Without it, an empty
 * [claims] is indistinguishable from "nothing will ever be ready", so the caller either
 * polls hot — burning battery over a queue of backed-off rows — or sleeps on a guess and
 * overshoots every backoff the retry policy computed. On Android this is the timestamp you
 * hand to `WorkManager` / `AlarmManager`.
 *
 * Null means nothing is waiting on a clock: the outbox is drained, or everything left is
 * quarantined or leased without an expiry and needs an operator rather than a timer.
 */
data class DispatchTick(
    val claims: List<LeaseClaim>,
    val nextEligibleAtMs: Long?,
)

/**
 * Decides which outbox entries a worker pool may execute right now.
 *
 * Pure: no clock, no storage. Everything time-dependent arrives as `nowMs`.
 *
 * The invariants, in the order they bite:
 *
 *  1. **One in-flight entry per payment.** Two concurrent effects against the same
 *     payment reorder against each other, and the PSP sees a capture before its
 *     authorize. Different payments run in parallel freely.
 *  2. **Lowest seq first, within a payment.** A backed-off head parks its whole payment;
 *     a later seq must never leapfrog it.
 *  3. **Expired leases are reclaimable.** A worker that died cannot release its lease.
 *     The reclaiming worker cannot know whether the original attempt reached the PSP —
 *     which is exactly why every effect must be idempotent.
 *  4. **Quarantine poisons the payment, not the queue.**
 *  5. **Fairness by eligibility, not enqueue.** Ordering on `enqueuedAtMs` alone lets a
 *     payment that keeps failing hold its original position forever: it takes the slot,
 *     fails, backs off, and takes it again, while later work never runs.
 *  6. **`freeSlots` caps what this tick hands out**, not global concurrency. Entries
 *     already leased and in flight exclude their payment but consume no budget, because
 *     the caller is telling us how many idle workers it has.
 *
 * ## What this function deliberately does NOT do
 *
 * It computes a claim; it does not persist one. Between this returning and the caller's
 * lease write there is a gap, and two workers ticking concurrently will both see the same
 * PENDING row. The lease write MUST therefore be a compare-and-set on
 * `(id, status = PENDING)` so exactly one worker wins. A pure function cannot close that
 * race; only the atomic store can.
 */
object OutboxScheduler {

    /**
     * How long a claimed entry stays leased. Must comfortably exceed the effect's own
     * network budget, or a slow-but-alive worker gets its work stolen.
     */
    const val LEASE_DURATION_MS: Long = 60_000

    fun selectDispatchable(
        entries: List<OutboxEntry>,
        nowMs: Long,
        freeSlots: Int,
        leaseDurationMs: Long = LEASE_DURATION_MS,
    ): DispatchTick {
        val ready = mutableListOf<OutboxEntry>()
        val wakeUpAt = mutableListOf<Long>()

        entries.groupBy { it.paymentId }.values.forEach { group ->
            when (val outcome = evaluate(group, nowMs)) {
                is Eligibility.Ready -> ready += outcome.entry
                is Eligibility.WaitUntil -> wakeUpAt += outcome.atMs
                Eligibility.Never -> Unit
            }
        }

        val ordered = ready.sortedWith(
            compareBy({ eligibleSince(it) }, { it.paymentId.value }),
        )
        val granted = if (freeSlots > 0) ordered.take(freeSlots) else emptyList()

        // Anything ready that did not fit is eligible the instant a worker frees up, so
        // the caller should come straight back rather than waiting on a timer.
        if (granted.size < ordered.size) wakeUpAt += nowMs

        return DispatchTick(
            claims = granted.map { LeaseClaim(it, leaseExpiresAtMs = nowMs + leaseDurationMs) },
            nextEligibleAtMs = wakeUpAt.minOrNull(),
        )
    }

    private sealed interface Eligibility {
        data class Ready(val entry: OutboxEntry) : Eligibility
        data class WaitUntil(val atMs: Long) : Eligibility
        /** Nothing a clock can fix — drained, quarantined, or awaiting an operator. */
        data object Never : Eligibility
    }

    private fun evaluate(group: List<OutboxEntry>, nowMs: Long): Eligibility {
        // A poison entry taints the whole payment: earlier and later effects alike must
        // not run against a state its failed effect never established. It must NOT block
        // other payments, which is why this decision is scoped to one payment's group.
        if (group.any { it.status == OutboxStatus.QUARANTINED }) return Eligibility.Never

        // A live lease means a worker already owns this payment. It becomes reclaimable
        // when the lease lapses, so that instant is a legitimate wake-up time. A LEASED
        // row with no expiry is ambiguous and fails closed — no timer will ever help it.
        group.filter { it.status == OutboxStatus.LEASED }.forEach { leased ->
            val expiry = leased.leaseExpiresAtMs ?: return Eligibility.Never
            if (expiry > nowMs) return Eligibility.WaitUntil(expiry)
        }

        // Dispatchable: fresh PENDING work, or an expired lease whose worker died.
        // Ordering is by seq, not status, so a reclaimed entry still precedes later work.
        val head = group
            .filter { it.status == OutboxStatus.PENDING || isExpiredLease(it, nowMs) }
            .minByOrNull { it.seq }
            ?: return Eligibility.Never

        // Honour backoff. The head may still be waiting out its retry delay; if so the
        // payment waits with it, or the PSP sees effects out of order.
        return if (head.notBeforeMs <= nowMs) {
            Eligibility.Ready(head)
        } else {
            Eligibility.WaitUntil(head.notBeforeMs)
        }
    }

    /**
     * When this entry *became* runnable — enqueue time for fresh work, or the end of its
     * backoff for a retry. Sorting on this stops a repeatedly-failing payment from
     * holding the front of the queue on the strength of an old enqueue timestamp.
     */
    private fun eligibleSince(e: OutboxEntry): Long = maxOf(e.enqueuedAtMs, e.notBeforeMs)

    private fun isExpiredLease(e: OutboxEntry, nowMs: Long): Boolean =
        e.status == OutboxStatus.LEASED &&
            e.leaseExpiresAtMs != null &&
            e.leaseExpiresAtMs <= nowMs
}
