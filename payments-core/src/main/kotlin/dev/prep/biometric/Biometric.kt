package dev.prep.biometric

import dev.prep.money.MonetaryAmount

/**
 * Which authenticator satisfied the prompt.
 *
 * `BIOMETRIC_WEAK` exists because some sensors — 2D face unlock on cheap handsets, older
 * optical readers — have spoof-acceptance rates Android will not vouch for. Crucially, a
 * weak authenticator **cannot** be used with a `CryptoObject`: the framework refuses to
 * release a key for it. So a flow that accepts weak authentication is, necessarily, a flow
 * with no cryptographic proof behind it.
 */
enum class Authenticator {
    BIOMETRIC_STRONG,
    BIOMETRIC_WEAK,
    DEVICE_CREDENTIAL,
}

/**
 * The result of a `BiometricPrompt`.
 *
 * ## The whole session in one type
 *
 * [Unbound] models what `onAuthenticationSucceeded` gives you when the prompt was started
 * *without* a `CryptoObject`: a callback firing. That is a control-flow event inside your
 * process, and an attacker with Frida owns your control flow. Hooking the callback to
 * invoke unconditionally is a one-line script, and there is nothing to verify afterwards
 * because nothing was produced.
 *
 * [Signed] models a prompt started *with* a `CryptoObject` wrapping a Keystore-held private
 * key. The hardware releases the key only on a successful strong authentication, and the
 * output is a signature over a server-issued challenge. Frida can still make the callback
 * fire — but it cannot make the hardware sign, and the server verifies the signature, not
 * the callback.
 *
 * The difference is not "more secure". It is that one is verifiable off-device and the
 * other is not verifiable at all.
 */
sealed interface AuthResult {

    /** The prompt succeeded and produced nothing but the fact that it succeeded. */
    data class Unbound(val authenticator: Authenticator) : AuthResult

    /** The prompt succeeded and the hardware signed the challenge. */
    data class Signed(
        val authenticator: Authenticator,
        val challenge: ByteArray,
        val signature: ByteArray,
        /** Alias of the Keystore key that produced [signature]. */
        val keyAlias: String,
    ) : AuthResult {
        override fun equals(other: Any?): Boolean =
            other is Signed &&
                authenticator == other.authenticator &&
                challenge.contentEquals(other.challenge) &&
                signature.contentEquals(other.signature) &&
                keyAlias == other.keyAlias

        override fun hashCode(): Int =
            (((authenticator.hashCode() * 31 + challenge.contentHashCode()) * 31) +
                signature.contentHashCode()) * 31 + keyAlias.hashCode()
    }

    /** User cancelled, sensor failed, lockout, no enrolment. Not an attack. */
    data class Failed(val reason: String) : AuthResult
}

/** What the server expects this authentication to be about. */
data class AuthChallenge(
    /** Server-generated, single-use, bound to one authorisation. */
    val bytes: ByteArray,
    val expectedKeyAlias: String,
    /** What is being authorised. Determines how strong the proof must be. */
    val amount: MonetaryAmount,
) {
    override fun equals(other: Any?): Boolean =
        other is AuthChallenge &&
            bytes.contentEquals(other.bytes) &&
            expectedKeyAlias == other.expectedKeyAlias &&
            amount == other.amount

    override fun hashCode(): Int =
        (bytes.contentHashCode() * 31 + expectedKeyAlias.hashCode()) * 31 + amount.hashCode()
}

sealed interface AuthDecision {
    /** The signature verifies against the challenge. Proceed. */
    data class Accepted(val keyAlias: String) : AuthDecision

    /**
     * Authentication happened but produced no cryptographic evidence, or evidence that
     * does not match. Never proceed on this for value.
     */
    data class Rejected(val reason: String) : AuthDecision

    /** The user did not authenticate. Offer a retry, not an alarm. */
    data class NotAuthenticated(val reason: String) : AuthDecision
}
