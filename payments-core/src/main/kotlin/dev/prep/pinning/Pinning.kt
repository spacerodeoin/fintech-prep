package dev.prep.pinning

/**
 * A pin: base64 SHA-256 over the certificate's **SubjectPublicKeyInfo**, prefixed
 * `sha256/` to match OkHttp's and the HPKP wire format.
 *
 * Pinning the SPKI rather than the whole certificate is what makes rotation survivable:
 * a certificate can be reissued — new serial, new dates, new signature — and as long as
 * the same key pair is used, the pin still matches. Pin the certificate bytes instead and
 * every routine renewal becomes an emergency app release.
 */
@JvmInline
value class Spki(val value: String)

enum class PinRole {
    /** The key currently serving traffic. */
    PRIMARY,

    /** Standby. Exists so a compromised primary can be replaced without an app release. */
    BACKUP,
}

data class Pin(
    val spki: Spki,
    val label: String,
    val role: PinRole,

    /**
     * True when the private key exists but has never been deployed to a server.
     *
     * A "backup" key that is already sitting on the same load balancer as the primary is
     * not a backup — one breach takes both, and you are left with no pin the fleet
     * already trusts. At least one backup must be held offline, typically in an HSM.
     */
    val keyHeldOffline: Boolean,

    /** When the certificate carrying this key expires. */
    val notAfterMs: Long,
)

data class PinSet(
    val host: String,
    val pins: List<Pin>,
)

sealed interface PinViolation {

    /** Pinning nothing is not pinning. */
    data object EmptyPinSet : PinViolation

    /** No primary means nothing is actually serving the pinned key. */
    data object NoPrimaryPin : PinViolation

    /**
     * Fewer than two distinct keys. The moment the single pinned key must change — expiry,
     * compromise, a CA forcing reissue — every installed copy of the app is bricked until
     * users update. There is no recovery path that does not involve a release.
     */
    data object NoBackupPin : PinViolation

    /** The same key listed twice. Redundancy on paper, one key in reality. */
    data class DuplicateSpki(val spki: Spki) : PinViolation

    /** Already past its certificate's expiry. */
    data class ExpiredPin(val pin: Pin) : PinViolation

    /** Close enough to expiry that a rotation needs to be in flight already. */
    data class PinExpiringSoon(val pin: Pin, val inMs: Long) : PinViolation

    /**
     * Every pin expires inside the same short window, so there is no moment at which one
     * pin is valid and another can be rotated behind it. Staggered expiry is the whole
     * point of holding more than one.
     */
    data class NoRotationWindow(val spreadMs: Long) : PinViolation

    /** Every backup key is already deployed, so one breach takes the whole set. */
    data object NoOfflineBackupKey : PinViolation
}

/**
 * One app version still in the wild, and the pins it shipped with.
 *
 * This is the table that decides whether a TLS rotation is survivable, which is the part
 * teams discover too late: pinning couples your certificate rotation cadence to your app
 * *adoption curve*. You cannot rotate faster than your slowest-updating user.
 */
data class DeployedVersion(
    val versionCode: Int,
    /** Fraction of active installs on this version, 0.0..1.0. */
    val installShare: Double,
    val pinnedSpkis: Set<Spki>,
)

data class Fleet(val versions: List<DeployedVersion>)

sealed interface RotationDecision {

    /**
     * Safe to rotate — but "safe" can still mean "breaks a tolerated tail." A rotation
     * that brick 0.0005 of a 40M-install fleet is twenty thousand people who cannot pay,
     * and the naive `Safe(reason)` throws that number on the floor: the caller flips the
     * server key, sees a green light, and never learns who it stranded. That silent tail
     * is the single most common pinning mistake in production. So Safe carries the same
     * casualty figures Unsafe does — they are just under the tolerance, not absent.
     */
    data class Safe(
        val reason: String,
        val brickedVersions: List<DeployedVersion> = emptyList(),
        val brickedShare: Double = 0.0,
    ) : RotationDecision

    /**
     * Rotating now hard-fails TLS for these versions. Not a degraded experience — every
     * request fails, including the one that would tell them to update.
     */
    data class Unsafe(
        val brickedVersions: List<DeployedVersion>,
        val brickedShare: Double,
    ) : RotationDecision
}
