package dev.prep.keystore

/**
 * Validates that a key's parameters actually deliver what its purpose claims.
 *
 * Every violation here is a key that looks correctly configured in a code review and
 * provides materially less protection than its name implies. That gap is the whole point:
 * `KeyGenParameterSpec` has a dozen builder methods, all optional, and the defaults are
 * tuned for a note-taking app rather than a payments one.
 *
 * Return every violation, not the first — a release check wants the whole list.
 *
 * ## The requirement that surprises people
 *
 * A [KeyPurpose.TRANSACTION_SIGNING] key must invalidate on new biometric enrolment.
 * Without it, an attacker holding your unlocked phone enrols their own fingerprint and
 * every subsequent payment is signed by your hardware-backed, non-extractable,
 * user-authenticated key — every property intact, and the wrong human behind it. Hardware
 * backing does not help here at all, which is exactly why it gets missed.
 */
object KeySpecPolicy {

    /**
     * Longest tolerable authentication validity for a key that authorises value.
     *
     * Zero would be strictest — re-auth per signature — but a legitimate flow may sign
     * twice in quick succession, so a small window is the pragmatic bound. Anything longer
     * and "authenticated" stops meaning "the account holder is present right now".
     */
    const val MAX_AUTH_VALIDITY_SECONDS_FOR_VALUE = 30

    fun validate(spec: KeySpec): List<KeyViolation> {
        TODO("Session 7: implement me")
    }

    /** The weakest backing acceptable for a given purpose. */
    fun minimumBackingFor(purpose: KeyPurpose): KeyBacking {
        TODO("Session 7: implement me")
    }
}
