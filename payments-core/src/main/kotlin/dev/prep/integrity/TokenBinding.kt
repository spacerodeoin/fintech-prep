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
 *
 * ## What this function deliberately does NOT do
 *
 * - **It does not prove the token was Google-signed.** It accepts any [IntegrityVerdict],
 *   and a decoded-and-verified verdict is indistinguishable, at this type, from one built
 *   out of attacker-supplied JSON that skipped signature verification entirely. Signature
 *   verification is the caller's precondition and must happen in the decoder *before* a
 *   verdict ever reaches here. The type cannot enforce it today; see [IntegrityVerdict]'s
 *   note on the missing `VerifiedVerdict` wrapper.
 *
 * - **It does not prove the nonce is single-use.** A pure function has no memory, so it can
 *   only confirm the token carries the nonce this request expected — not that the nonce was
 *   never redeemed before. A token captured and resubmitted for the *same* request, inside
 *   the freshness window, passes binding completely. Real replay defence is server-side
 *   nonce consumption: mark a nonce spent when it is issued-and-redeemed, and reject a
 *   second redemption. An empty return here means "this token matches this request", NOT
 *   "this token has never been seen".
 */
object TokenBinding {

    /** Tolerance for the gap between Google's clock and yours. */
    const val MAX_CLOCK_SKEW_MS: Long = 60_000

    /** A Classic token is minted per call and should be seconds old. */
    const val CLASSIC_MAX_TOKEN_AGE_MS: Long = 60_000

    /**
     * A Standard token is warmed and cached by design — Google intends it to be reused
     * within a session, so a bound tuned for Classic would reject perfectly valid ones.
     */
    const val STANDARD_MAX_TOKEN_AGE_MS: Long = 10 * 60_000

    /**
     * The freshness bound for this request, derived from the mode rather than supplied.
     *
     * Deriving it here — not at the call site — is the point: a per-caller constant is
     * unsettable in principle, because one number cannot be right for both modes. An
     * override may only tighten, so there is no way to widen the replay window from
     * outside.
     */
    fun maxTokenAgeMsFor(context: RequestContext): Long {
        val modeBound = when (context.requestMode) {
            IntegrityRequestMode.CLASSIC -> CLASSIC_MAX_TOKEN_AGE_MS
            IntegrityRequestMode.STANDARD -> STANDARD_MAX_TOKEN_AGE_MS
        }
        val override = context.maxTokenAgeOverrideMs ?: return modeBound
        return minOf(modeBound, override)
    }

    fun verify(
        verdict: IntegrityVerdict,
        context: RequestContext,
        nowMs: Long,
    ): List<BindingFailure> {
        val failures = mutableListOf<BindingFailure>()

        if (verdict.requestPackageName != context.expectedPackageName) {
            failures += BindingFailure.PackageMismatch(
                actual = verdict.requestPackageName,
                expected = context.expectedPackageName,
            )
        }

        // An empty nonce never matches: a token with no binding is not bound to anything.
        if (verdict.nonceBase64.isEmpty() ||
            verdict.nonceBase64 != context.expectedNonceBase64
        ) {
            failures += BindingFailure.NonceMismatch(
                actual = verdict.nonceBase64,
                expected = context.expectedNonceBase64,
            )
        }

        // Freshness. A negative age is a future token, not a stale one — the two branches
        // are mutually exclusive so an underflow can never masquerade as staleness.
        val ageMs = nowMs - verdict.timestampMs
        val maxAgeMs = maxTokenAgeMsFor(context)
        if (ageMs < 0) {
            val skewBeyondTolerance = -ageMs - MAX_CLOCK_SKEW_MS
            if (skewBeyondTolerance > 0) {
                failures += BindingFailure.TokenFromTheFuture(skewMs = skewBeyondTolerance)
            }
        } else if (ageMs > maxAgeMs) {
            failures += BindingFailure.TokenTooOld(ageMs = ageMs, maxAgeMs = maxAgeMs)
        }

        return failures
    }
}
