package dev.prep.keystore

/**
 * Where the private key material physically lives.
 *
 * This is the axis that decides what an attacker with root actually gets. Software keys
 * are files the OS protects; root defeats the OS. TEE and StrongBox keys never leave
 * dedicated hardware — the app asks the chip to sign and receives a signature, never the
 * key. Root gets you the ability to *ask*, not the key itself, which is a completely
 * different blast radius.
 */
enum class KeyBacking {
    /** In-process or filesystem. Extractable by anyone who can read the process. */
    SOFTWARE,

    /** Trusted Execution Environment. Non-extractable, shares the main SoC. */
    TEE,

    /** Discrete secure element with its own CPU and tamper resistance. */
    STRONGBOX,
}

/**
 * When the OS must destroy the key on its own initiative.
 *
 * The distinction that matters, and the one Android's API names badly:
 *
 * - [ON_NEW_BIOMETRIC_ENROLMENT] — invalidate when a *new* fingerprint or face is added.
 *   This is what protects you from an attacker who has your unlocked phone and enrols
 *   their own thumb: any key bound this way dies the moment they do it.
 * - [NEVER] — the key survives enrolment changes. Convenient, and it means the thumb the
 *   attacker just added now authorises payments signed with your key.
 */
enum class InvalidationPolicy {
    ON_NEW_BIOMETRIC_ENROLMENT,
    NEVER,
}

/** What the key is for. Determines how strict the requirements are. */
enum class KeyPurpose {
    /** Signs a server challenge to prove device possession. */
    DEVICE_BINDING,

    /** Encrypts a locally cached auth token. */
    TOKEN_AT_REST,

    /** Authorises a payment. The strictest tier. */
    TRANSACTION_SIGNING,
}

data class KeySpec(
    val alias: String,
    val purpose: KeyPurpose,
    val backing: KeyBacking,

    /** Requires a user authentication (biometric or device credential) before each use. */
    val requiresUserAuthentication: Boolean,

    /**
     * How long an authentication stays valid for this key, in seconds.
     *
     * Zero means every single use needs a fresh authentication. Any positive value opens a
     * window in which the key can be used without re-authenticating — including by whoever
     * is holding the unlocked phone thirty seconds after you authenticated.
     */
    val authValiditySeconds: Int,

    val invalidationPolicy: InvalidationPolicy,

    /**
     * Whether the key may be included in cloud/local backup and restored onto a *different*
     * device. A key that can be restored elsewhere is not device-bound, whatever the alias
     * claims.
     */
    val includedInBackup: Boolean,
)

sealed interface KeyViolation {
    /** Software-backed key holding something that must survive root. */
    data class BackingTooWeak(val required: KeyBacking, val actual: KeyBacking) : KeyViolation

    /** A key that authorises money without proving a human is present. */
    data object MissingUserAuthentication : KeyViolation

    /**
     * A non-zero auth validity window on a key that authorises value: whoever holds the
     * unlocked device inside the window can spend without authenticating.
     */
    data class AuthWindowTooWide(val seconds: Int, val maxSeconds: Int) : KeyViolation

    /** Survives an attacker enrolling their own biometric. */
    data object SurvivesBiometricEnrolment : KeyViolation

    /** Restorable onto another device, so it binds nothing. */
    data object BackupWouldExfiltrateKey : KeyViolation
}
