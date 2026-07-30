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

/**
 * Which certificate in the chain a pin's key belongs to.
 *
 * This is the field whose absence causes the most common pinning outage in production.
 * Pin only [LEAF] SPKIs and every leaf renewal that changes the key pair — the default
 * for ACME/Let's Encrypt clients, and the norm for Cloudflare / Fastly / Akamai, none of
 * which will commit to a key schedule — silently changes the pin and bricks the next
 * release. Pinning an [INTERMEDIATE] survives leaf renewals because intermediates last
 * years; the trade-off is that you now trust any cert that CA issues for your domain,
 * which is weaker. That trade-off is exactly why the tier must be an explicit, reviewable
 * field rather than an implicit property of whichever hash someone pasted in — and why
 * [Pin.label] must not be left carrying this meaning by convention.
 */
enum class PinTier {
    LEAF,
    INTERMEDIATE,
    ROOT,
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

    /**
     * Which chain position this key sits at. Required: a default here would be a silent
     * safety-relevant default, which is exactly what this field exists to eliminate — and
     * defaulting it to [PinTier.LEAF] would default to the dangerous value. See [PinTier].
     */
    val tier: PinTier,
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

    /**
     * Every pin is a leaf. Survives only while the leaf key survives renewal — which is
     * not the default for ACME clients and is not something a CDN will promise you.
     *
     * Deliberately opinionated: for a directly-controlled origin whose key you manage and
     * reuse across renewals, an all-leaf set is legitimate and strictly stronger, and this
     * violation is one to suppress with a comment. For anything CA- or CDN-fronted it is
     * the outage waiting to happen.
     */
    data object NoNonLeafPin : PinViolation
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

/**
 * Who a rotation breaks, split by how confidently we know it.
 *
 * The two numbers must stay separate. [measuredBrickedShare] is versions the data named;
 * [unmeasuredShare] is fleet the data never accounted for, and an incomplete analytics
 * query drops exactly the ancient, un-updated installs that a rotation strands. Folding
 * them into one figure hides which half you could actually act on, and discarding the
 * second is how a 1% blind spot sails past a 0.1% tolerance.
 */
data class RotationRisk(
    val brickedVersions: List<DeployedVersion>,
    val measuredBrickedShare: Double,
    /** Fleet the data did not account for. Assumed hostile. */
    val unmeasuredShare: Double,
) {
    /** What the decision is actually made on. */
    val worstCaseShare: Double get() = measuredBrickedShare + unmeasuredShare
}

sealed interface RotationDecision {

    /** Every arm reports its casualties. "Safe" never means "nobody was counted". */
    val risk: RotationRisk
    val reason: String

    /**
     * Safe to rotate — but "safe" can still mean "breaks a tolerated tail." A rotation
     * that bricks 0.0005 of a 40M-install fleet is twenty thousand people who cannot pay,
     * and a naive `Safe(reason)` throws that number on the floor: the caller flips the
     * server key, sees a green light, and never learns who it stranded.
     */
    data class Safe(
        override val risk: RotationRisk,
        override val reason: String,
    ) : RotationDecision

    /**
     * Rotating now hard-fails TLS for these versions. Not a degraded experience — every
     * request fails, including the one that would tell them to update.
     *
     * [reason] distinguishes the very different refusals that all land here: "40% of your
     * fleet breaks", "the denominator is incomplete", "the version rows are double
     * counted". A caller reacts differently to each, so the arm cannot stay mute.
     */
    data class Unsafe(
        override val risk: RotationRisk,
        override val reason: String,
    ) : RotationDecision
}
