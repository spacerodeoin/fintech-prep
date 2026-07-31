package dev.prep.biometric

/**
 * Turns a `BiometricPrompt` outcome into an authorisation decision.
 *
 * Conceptually server-side: the signature is verified where the public key lives, not on
 * the device that produced it. A client that verifies its own signature and reports the
 * boolean has rebuilt [AuthResult.Unbound] with extra steps.
 *
 * ## The rule
 *
 * **[AuthResult.Unbound] is never accepted for value.** A callback firing is a control-flow
 * event inside a process the attacker controls; hooking it is a one-line Frida script, and
 * there is nothing to verify afterwards because nothing was produced. Only a signature over
 * a server-issued challenge is evidence, because only the hardware can produce it and only
 * the server needs to check it.
 *
 * The corollary that catches people: `BIOMETRIC_WEAK` cannot be used with a `CryptoObject`
 * at all — the framework will not release a key for it. So "we accept weak biometrics for
 * small payments" is not a risk trade-off, it is a decision to have no proof.
 */
object AuthPolicy {

    /**
     * Verify a signature over a challenge.
     *
     * Injected rather than implemented: the real one is a `Signature.verify` against the
     * attested public key, and stubbing it in tests is the only way to exercise the policy
     * without a Keystore. Note the shape — the policy *depends* on verification rather than
     * assuming it, which is what stops an unverified result reaching a decision.
     */
    fun interface SignatureVerifier {
        fun verify(keyAlias: String, challenge: ByteArray, signature: ByteArray): Boolean
    }

    fun evaluate(
        result: AuthResult,
        challenge: AuthChallenge,
        verifier: SignatureVerifier,
    ): AuthDecision {
        TODO("Session 8: implement me")
    }
}
