package dev.prep.integrity

/**
 * Stage one: is this token authentic *about this request*?
 *
 * Deliberately separate from [VerdictPolicy]. A nonce mismatch and a rooted device are not
 * the same kind of fact: one is an attack in progress, the other is a customer with an
 * unlocked bootloader. Running them through one risk score is how a replay attempt ends up
 * "challenged" instead of blocked, and how a rooted enthusiast ends up permanently
 * refused. Binding is a yes/no gate; policy is a judgement call. Only policy scales with
 * what is at stake.
 *
 * Return every failure, not just the first — a partial diagnosis of a forged token is how
 * you chase the wrong attack for a week.
 */
object TokenBinding {

    /** Tolerance for the gap between Google's clock and yours. */
    const val MAX_CLOCK_SKEW_MS: Long = 60_000

    fun verify(
        verdict: IntegrityVerdict,
        context: RequestContext,
        nowMs: Long,
    ): List<BindingFailure> {
        TODO("Session 5: implement me")
    }
}
