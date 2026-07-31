package dev.prep.biometric

import dev.prep.money.Currency
import dev.prep.money.MonetaryAmount
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * This suite IS the spec. The first group is the difference between evidence and a
 * callback an attacker owns.
 */
class AuthPolicyTest {

    private val challengeBytes = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
    private val signatureBytes = byteArrayOf(9, 9, 9, 9)
    private val alias = "key_transaction_signing"

    private val challenge = AuthChallenge(
        bytes = challengeBytes,
        expectedKeyAlias = alias,
        amount = MonetaryAmount(1_000_00, Currency.INR),
    )

    /** Accepts only the exact triple the real hardware would have produced. */
    private val honestVerifier = AuthPolicy.SignatureVerifier { keyAlias, chal, sig ->
        keyAlias == alias && chal.contentEquals(challengeBytes) && sig.contentEquals(signatureBytes)
    }

    /** Stands in for a compromised or misconfigured verifier. */
    private val alwaysTrue = AuthPolicy.SignatureVerifier { _, _, _ -> true }

    private fun signed(
        authenticator: Authenticator = Authenticator.BIOMETRIC_STRONG,
        chal: ByteArray = challengeBytes,
        sig: ByteArray = signatureBytes,
        keyAlias: String = alias,
    ) = AuthResult.Signed(authenticator, chal, sig, keyAlias)

    private fun evaluate(
        result: AuthResult,
        verifier: AuthPolicy.SignatureVerifier = honestVerifier,
    ) = AuthPolicy.evaluate(result, challenge, verifier)

    // ------------------------------------------- a callback is not evidence

    @Nested
    inner class UnboundIsNeverEvidence {

        @Test
        fun `an unbound success is rejected even from a strong authenticator`() {
            // onAuthenticationSucceeded firing is a control-flow event inside a process
            // the attacker controls. Hooking it is one line of Frida, and there is nothing
            // to verify afterwards because nothing was produced.
            val decision = evaluate(AuthResult.Unbound(Authenticator.BIOMETRIC_STRONG))
            assertIs<AuthDecision.Rejected>(decision, "got $decision")
        }

        @Test
        fun `an unbound success is rejected for every authenticator`() {
            Authenticator.entries.forEach { authenticator ->
                val decision = evaluate(AuthResult.Unbound(authenticator))
                assertIs<AuthDecision.Rejected>(
                    decision,
                    "$authenticator without a CryptoObject produces no evidence; got $decision",
                )
            }
        }

        @Test
        fun `an unbound success is rejected rather than reported as not authenticated`() {
            // The user DID authenticate. Calling it NotAuthenticated would prompt a retry
            // that can never succeed, because the flow was built without a CryptoObject.
            // This is a developer error and must read as one.
            val decision = evaluate(AuthResult.Unbound(Authenticator.BIOMETRIC_STRONG))
            assertTrue(decision !is AuthDecision.NotAuthenticated, "got $decision")
        }
    }

    // ------------------------------------------------ weak sensors cannot sign

    @Nested
    inner class WeakBiometricsCannotProduceProof {

        @Test
        fun `a signed result claiming a weak authenticator is rejected`() {
            // The framework will not release a Keystore key to BIOMETRIC_WEAK, so this
            // combination cannot occur honestly. Its presence means the result was
            // fabricated or the flow was misconfigured.
            val decision = evaluate(signed(authenticator = Authenticator.BIOMETRIC_WEAK))
            assertIs<AuthDecision.Rejected>(decision, "got $decision")
        }

        @Test
        fun `device credential can sign`() {
            // A PIN/pattern/password is a valid CryptoObject authenticator, and it is the
            // fallback for users with no enrolled biometric at all.
            val decision = evaluate(signed(authenticator = Authenticator.DEVICE_CREDENTIAL))
            assertIs<AuthDecision.Accepted>(decision, "got $decision")
        }
    }

    // ------------------------------------------------------ the signature is checked

    @Nested
    inner class SignatureVerification {

        @Test
        fun `a valid signature over the expected challenge is accepted`() {
            val decision = evaluate(signed())
            assertEquals(alias, assertIs<AuthDecision.Accepted>(decision).keyAlias)
        }

        @Test
        fun `a signature over a different challenge is rejected`() {
            // Replay: a signature captured from an earlier, smaller authorisation.
            val decision = evaluate(signed(chal = byteArrayOf(42, 42, 42)))
            assertIs<AuthDecision.Rejected>(decision, "got $decision")
        }

        @Test
        fun `a signature from an unexpected key is rejected`() {
            // Signed by a key the attacker generated, not the attested one.
            val decision = evaluate(signed(keyAlias = "key_someone_elses"))
            assertIs<AuthDecision.Rejected>(decision, "got $decision")
        }

        @Test
        fun `a signature that fails verification is rejected`() {
            val decision = evaluate(
                signed(),
                verifier = AuthPolicy.SignatureVerifier { _, _, _ -> false },
            )
            assertIs<AuthDecision.Rejected>(decision, "got $decision")
        }

        @Test
        fun `the challenge is compared by content not identity`() {
            // Equal bytes in a different array must still match; ByteArray equality is
            // reference equality in Kotlin and this is where that bites.
            val decision = evaluate(signed(chal = challengeBytes.copyOf()))
            assertIs<AuthDecision.Accepted>(decision, "got $decision")
        }

        @Test
        fun `an empty signature is rejected`() {
            val decision = evaluate(signed(sig = byteArrayOf()), verifier = alwaysTrue)
            assertIs<AuthDecision.Rejected>(decision, "nothing is not a signature; got $decision")
        }

        @Test
        fun `an empty challenge is rejected`() {
            // A zero-length challenge binds nothing, so a signature over it proves nothing.
            val emptyChallenge = AuthChallenge(byteArrayOf(), alias, challenge.amount)
            val decision = AuthPolicy.evaluate(
                signed(chal = byteArrayOf()),
                emptyChallenge,
                alwaysTrue,
            )
            assertIs<AuthDecision.Rejected>(decision, "got $decision")
        }

        @Test
        fun `the key alias mismatch is checked before the verifier is trusted`() {
            // Defence in depth: a verifier that returns true for everything must not turn
            // a wrong-key result into an acceptance.
            val decision = evaluate(signed(keyAlias = "key_someone_elses"), verifier = alwaysTrue)
            assertIs<AuthDecision.Rejected>(decision, "got $decision")
        }
    }

    // ----------------------------------------------------------- genuine failure

    @Nested
    inner class UserDidNotAuthenticate {

        @Test
        fun `a failed prompt is reported as not authenticated`() {
            // Cancelled, sensor error, lockout, no enrolment. Offer a retry, do not alarm.
            val decision = evaluate(AuthResult.Failed("user cancelled"))
            assertIs<AuthDecision.NotAuthenticated>(decision, "got $decision")
        }

        @Test
        fun `the failure reason is carried through for the retry prompt`() {
            val decision = evaluate(AuthResult.Failed("lockout: too many attempts"))
            assertTrue(
                assertIs<AuthDecision.NotAuthenticated>(decision).reason.contains("lockout"),
                "got $decision",
            )
        }
    }
}
