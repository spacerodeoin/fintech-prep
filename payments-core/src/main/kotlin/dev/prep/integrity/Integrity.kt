package dev.prep.integrity

import dev.prep.payments.Money

/**
 * Was the running APK produced and signed by us, as Play knows it?
 */
enum class AppRecognitionVerdict {
    /** Signed by the key Play has on record for this package. */
    PLAY_RECOGNIZED,

    /**
     * Something is running under our package name that Play does not recognise —
     * a repackaged, re-signed, or patched build. Not a grey area.
     */
    UNRECOGNIZED_VERSION,

    /** Play could not determine this. Absence of evidence, not evidence of tampering. */
    UNEVALUATED,
}

enum class DeviceRecognitionLabel {
    /** Passes basic checks; a rooted device can still reach this. */
    MEETS_BASIC_INTEGRITY,

    /** Genuine device, unmodified OS, Play-certified. */
    MEETS_DEVICE_INTEGRITY,

    /** Device integrity plus a hardware-backed attestation. */
    MEETS_STRONG_INTEGRITY,

    /** An emulator with Play services — CI, automated testing, some power users. */
    MEETS_VIRTUAL_INTEGRITY,
}

/**
 * The distinction this type exists to make unrepresentable-if-confused:
 *
 *  - [Evaluated] with an **empty** label set means Play looked and the device met *nothing*.
 *    Rooted, unlocked bootloader, or otherwise uncertifiable. That is a real signal.
 *  - [Unevaluated] means Play could not look at all — no network, Play services outage,
 *    quota exhausted, a device without GMS.
 *
 * The JSON conflates them if you read it carelessly: an absent `deviceRecognitionVerdict`
 * and an empty one deserialize to the same empty list, and treating "we couldn't check"
 * as "it failed" locks legitimate customers out of their own money during a Google outage.
 * This is the same shape as `PaymentState.Pending` from Session 1 — unknown is not failure.
 */
sealed interface DeviceIntegrity {
    data class Evaluated(val labels: Set<DeviceRecognitionLabel>) : DeviceIntegrity
    data object Unevaluated : DeviceIntegrity
}

enum class LicensingVerdict {
    /** Installed from Play by an account that owns it. */
    LICENSED,

    /** Sideloaded, or installed from another store. */
    UNLICENSED,

    /** Common and benign for free apps. Do not treat as a signal. */
    UNEVALUATED,
}

/**
 * The decoded Play Integrity payload.
 *
 * Decoding and signature verification happen **on your server**, never on the device. A
 * verdict the client parses and reports is a verdict the client can fabricate, which makes
 * the entire mechanism decorative. Everything in this package is server-side logic; the
 * Android app's only job is to request a token and ferry the opaque string.
 *
 * ## Model deficiency: nothing here proves this was verified
 *
 * This type is constructible by anyone, from any JSON. A verdict that came out of Google's
 * signed JWS is, at this type, identical to one an attacker hand-rolled and never signed —
 * yet the entire session premise is that the client cannot be trusted to report its own
 * verdict. The precondition that "this was signature-verified" is upheld by convention, in
 * the one codebase where illegal states are otherwise made unrepresentable.
 *
 * The fix is a `VerifiedVerdict` wrapper whose constructor is private to the decoder, so
 * the only way to obtain one is to have run verification. [TokenBinding.verify] and
 * [VerdictPolicy.evaluate] would then take `VerifiedVerdict`, making an unverified verdict
 * impossible to pass in. Not done here because the spec's fixtures construct
 * [IntegrityVerdict] directly; this is the additive change to make once the seam is real.
 */
data class IntegrityVerdict(
    val appRecognition: AppRecognitionVerdict,
    val deviceIntegrity: DeviceIntegrity,
    val licensing: LicensingVerdict,
    val requestPackageName: String,
    val nonceBase64: String,
    val timestampMs: Long,
)

/** How the token was requested. Google offers two modes with different freshness contracts. */
enum class IntegrityRequestMode {
    /** A fresh token minted per call: expensive, rate-limited, seconds old. */
    CLASSIC,

    /**
     * A warmed, cached token Google intends you to reuse within a session; it can be
     * minutes old *by design*, and exists precisely to keep a cold `requestIntegrityToken`
     * off the payment critical path.
     */
    STANDARD,
}

/**
 * Value limits at which the response to a weak signal changes.
 *
 * Carried on the request rather than fixed on [VerdictPolicy] because risk appetite is a
 * per-market, per-instrument business decision — RBI caps differ by instrument, and a UPI
 * collect and a card-not-present transfer do not share a threshold. A constant on the
 * policy object forces every market onto one number.
 */
data class RiskThresholds(
    /** At or below this, a weak-but-not-hostile signal is worth a challenge, not a refusal. */
    val lowValueCeiling: Money,

    /** Above this, anything short of a clean device warrants step-up. */
    val highValueThreshold: Money,
) {
    companion object {
        /** A starting point, not a recommendation. Tune per market before shipping. */
        val DEFAULT = RiskThresholds(
            lowValueCeiling = Money(500_00),
            highValueThreshold = Money(50_000_00),
        )
    }
}

/**
 * What the caller expected this token to be about.
 */
data class RequestContext(
    val expectedPackageName: String,

    /**
     * Server-generated, single-use, and bound to this specific request. A client-chosen
     * nonce is no nonce: an attacker replays one valid token for every future request.
     */
    val expectedNonceBase64: String,

    /** What is at stake. The response to a weak signal scales with this. */
    val amount: Money,

    /**
     * Which mode produced this token. No default: the mode *determines* the freshness
     * bound, and defaulting it would silently apply one mode's window to the other —
     * either rejecting valid Standard tokens or widening the Classic replay window.
     *
     * The bound itself is derived in [TokenBinding.maxTokenAgeMsFor] rather than passed
     * in, so no call site can get the mapping wrong on its own.
     */
    val requestMode: IntegrityRequestMode,

    /**
     * Optional tightening of the mode's freshness bound — for a transfer large enough to
     * justify paying for a fresh token.
     *
     * May only ever **tighten**: the effective bound is the smaller of this and the mode's.
     * A caller cannot widen the replay window by supplying a larger number, so this knob
     * has no unsafe setting.
     */
    val maxTokenAgeOverrideMs: Long? = null,

    /** Defaulted because there is a defensible starting value; see [RiskThresholds]. */
    val thresholds: RiskThresholds = RiskThresholds.DEFAULT,
)

sealed interface BindingFailure {
    /** The token describes a different app. */
    data class PackageMismatch(val actual: String, val expected: String) : BindingFailure

    /** Replayed or relayed from another request. */
    data class NonceMismatch(val actual: String, val expected: String) : BindingFailure

    /** Outside the replay window. */
    data class TokenTooOld(val ageMs: Long, val maxAgeMs: Long) : BindingFailure

    /** Issued in the future beyond tolerable skew — a forged or misdated token. */
    data class TokenFromTheFuture(val skewMs: Long) : BindingFailure
}

/**
 * What to do about this request.
 *
 * Note there is no "silently degrade" arm. Every outcome is something the user
 * experiences, so each one is a product decision as much as a security one.
 */
sealed interface IntegrityDecision {

    /** Proceed normally. */
    data class Allow(val reason: String) : IntegrityDecision

    /**
     * Proceed only behind step-up: biometric re-auth, an OTP, a support call for very
     * large sums. The escape valve that keeps a weak or missing signal from becoming a
     * lockout.
     */
    data class Challenge(val reason: String) : IntegrityDecision

    /** Refuse. Reserve for signals that are affirmative evidence of tampering. */
    data class Block(val reason: String) : IntegrityDecision
}
