package dev.prep.integrity

import dev.prep.payments.Money

/**
 * Stage two: given a token that is authentic and about this request, how much do we trust
 * the device — and what does that mean for *this* amount?
 *
 * Assumes binding already passed. Call [TokenBinding.verify] first; a token that fails
 * binding never reaches here.
 *
 * ## The rule that matters
 *
 * **[DeviceIntegrity.Unevaluated] must never produce [IntegrityDecision.Block].**
 *
 * Unevaluated means Play could not answer: a GMS outage, no network, exhausted quota, a
 * device without Play services at all. Blocking on it converts every Google incident into
 * a total payments outage for a slice of your users, and the users it hits are
 * disproportionately the ones on older devices and worse connectivity. This is
 * `PaymentState.Pending` wearing a different hat — the fourth time in this track that
 * "unknown" has needed its own handling rather than being folded into "bad".
 *
 * An **empty** [DeviceIntegrity.Evaluated] label set is the opposite: Play looked and the
 * device met nothing. That is a real signal and may be acted on.
 *
 * ## Scaling by stake
 *
 * A weak signal on a ₹50 top-up and on a ₹5,00,000 transfer are not the same risk. A
 * policy that returns one answer regardless of amount is either too strict to use or too
 * loose to matter.
 */
object VerdictPolicy {

    /** Below this, a weak-but-not-hostile signal is worth a challenge rather than a refusal. */
    val LOW_VALUE_CEILING = Money(500_00)

    /** Above this, even a good signal warrants step-up on anything less than a clean device. */
    val HIGH_VALUE_THRESHOLD = Money(50_000_00)

    fun evaluate(
        verdict: IntegrityVerdict,
        context: RequestContext,
    ): IntegrityDecision {
        TODO("Session 5: implement me")
    }
}
