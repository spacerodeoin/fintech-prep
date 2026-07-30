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
 */
data class IntegrityVerdict(
    val appRecognition: AppRecognitionVerdict,
    val deviceIntegrity: DeviceIntegrity,
    val licensing: LicensingVerdict,
    val requestPackageName: String,
    val nonceBase64: String,
    val timestampMs: Long,
)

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

    /** How stale a token may be before it is refused. */
    val maxTokenAgeMs: Long,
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
