package dev.prep.payments.outbox

/**
 * Decides which outbox entries a worker pool may execute right now.
 *
 * Pure: no clock, no storage. Everything time-dependent arrives as [nowMs].
 *
 * The invariants, in the order they bite:
 *
 *  1. **One in-flight entry per payment.** Two concurrent effects against the same
 *     payment reorder against each other, and the PSP sees a capture before its
 *     authorize. Different payments run in parallel freely.
 *  2. **Lowest seq first, within a payment.** Ordering is per payment, not global.
 *  3. **Expired leases are reclaimable.** A worker that died cannot release its lease,
 *     so the lease times out. The reclaiming worker cannot know whether the original
 *     attempt reached the PSP — which is exactly why every effect must be idempotent.
 *  4. **Quarantine poisons the payment, not the queue.** A poison entry must not block
 *     unrelated payments (head-of-line blocking), but later effects for *its own*
 *     payment must not proceed either, because they would run against a state the
 *     earlier effect never established.
 *  5. **Fairness.** Oldest [OutboxEntry.enqueuedAtMs] first, so one chatty payment
 *     cannot starve the rest. Ties break on payment id for deterministic output.
 *  6. **Global concurrency cap.** At most [maxConcurrent] entries returned.
 */
object OutboxScheduler {

    fun selectDispatchable(
        entries: List<OutboxEntry>,
        nowMs: Long,
        maxConcurrent: Int,
    ): List<OutboxEntry> {
        if (maxConcurrent <= 0) return emptyList()

        return entries.groupBy { it.paymentId }.values
            .mapNotNull { group -> candidateFor(group, nowMs) }
            // Fairness: oldest enqueued first so a chatty payment cannot starve the
            // rest; payment id breaks ties so replay is deterministic.
            .sortedWith(compareBy({ it.enqueuedAtMs }, { it.paymentId.value }))
            .take(maxConcurrent)
    }

    /** The single dispatchable entry for one payment, or null if the payment is excluded. */
    private fun candidateFor(group: List<OutboxEntry>, nowMs: Long): OutboxEntry? {
        // A poison entry taints the whole payment: earlier and later effects alike must
        // not run against a state its failed effect never established. It must NOT block
        // other payments, which is why this decision is scoped to one payment's group.
        if (group.any { it.status == OutboxStatus.QUARANTINED }) return null

        // A live lease means a worker already owns this payment. A LEASED row with no
        // expiry is ambiguous and fails closed — treated as live, not reclaimable.
        val liveLease = group.any {
            it.status == OutboxStatus.LEASED &&
                (it.leaseExpiresAtMs == null || it.leaseExpiresAtMs > nowMs)
        }
        if (liveLease) return null

        // Dispatchable: fresh PENDING work, or an expired lease whose worker died.
        // Ordering is by seq, not status, so a reclaimed entry still precedes later work.
        return group
            .filter { it.status == OutboxStatus.PENDING || isExpiredLease(it, nowMs) }
            .minByOrNull { it.seq }
    }

    private fun isExpiredLease(e: OutboxEntry, nowMs: Long): Boolean =
        e.status == OutboxStatus.LEASED &&
            e.leaseExpiresAtMs != null &&
            e.leaseExpiresAtMs <= nowMs
}
