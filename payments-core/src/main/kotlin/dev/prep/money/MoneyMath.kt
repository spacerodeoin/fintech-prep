package dev.prep.money

/**
 * The two money operations that actually go wrong in production.
 *
 * ## `allocate` — splitting without losing or inventing money
 *
 * Split ₹100 three ways. ₹33.33 each leaves a paise on the floor; ₹33.34 each conjures
 * one from nowhere. Both are ledger breaks, and the second is worse because it means your
 * books credit money that was never debited.
 *
 * The invariant is absolute: **the parts must sum to the total, exactly, always.** Not
 * approximately, not within a paise. Distribute the remainder one minor unit at a time,
 * deterministically, so the same inputs always produce the same split — a settlement that
 * reshuffles between runs cannot be reconciled.
 *
 * ## `applyRate` — a fee is a rounding policy with a number attached
 *
 * Rates are basis points (1 bp = 0.01%) because expressing 2.35% as a `Double` reintroduces
 * exactly the representation error minor units exist to avoid.
 */
object MoneyMath {

    /**
     * Split [total] across [ratios], preserving every minor unit.
     *
     * Requirements the tests enforce:
     *  - the parts sum to exactly [total]
     *  - each part is proportional, floor-first, with the remainder distributed one unit
     *    at a time to the earliest ratios
     *  - the split is deterministic for identical inputs
     *  - a zero ratio receives nothing, even while remainder is being handed out
     */
    fun allocate(
        total: MonetaryAmount,
        ratios: List<Long>,
    ): MoneyResult<List<MonetaryAmount>> {
        TODO("Session 6: implement me")
    }

    /**
     * Apply a rate in basis points, rounding per [rounding].
     *
     * 250 bp of ₹1,000.00 is ₹25.00 exactly. 235 bp of ₹999.99 is not exact, and what you
     * do with the fraction is a business decision the caller must make explicitly — which
     * is why [rounding] has no default.
     */
    fun applyRate(
        amount: MonetaryAmount,
        rateBasisPoints: Long,
        rounding: Rounding,
    ): MoneyResult<MonetaryAmount> {
        TODO("Session 6: implement me")
    }

    /** Addition, refusing to pretend two currencies are one. */
    fun add(left: MonetaryAmount, right: MonetaryAmount): MoneyResult<MonetaryAmount> {
        TODO("Session 6: implement me")
    }
}
