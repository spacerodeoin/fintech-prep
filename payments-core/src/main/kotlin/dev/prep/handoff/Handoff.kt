package dev.prep.handoff

/**
 * An app that claims it can handle your UPI intent.
 *
 * Package name is **not** identity. Anyone can publish an app declaring an intent filter
 * for `upi://pay`, and on a sideloaded device anyone can publish one *called*
 * `com.phonepe.app`. The only thing that actually identifies the publisher is the SHA-256
 * of the certificate their APK was signed with, which Play enforces as immutable for the
 * lifetime of a package.
 *
 * A resolver that matches on package name alone is a payment sent to whoever registered
 * the filter first.
 */
data class ResolvedHandler(
    val packageName: String,

    /** SHA-256 of the signing certificate, as returned by the package manager. */
    val signingCertSha256: String,

    /** Installed by Play, another store, or sideloaded — from the install-source API. */
    val installerPackage: String?,

    /** True when the app is on the system image. */
    val isSystemApp: Boolean,
)

/** A publisher we are willing to hand a payment to. */
data class TrustedPsp(
    val displayName: String,
    val packageName: String,
    /**
     * Every signing certificate this publisher legitimately uses. Plural because Play App
     * Signing key rotation exists and a single-value check breaks on the day they rotate.
     */
    val signingCertSha256: Set<String>,
)

sealed interface HandoffDecision {
    /** Exactly one trusted handler. Launch it explicitly, never by implicit intent. */
    data class LaunchExplicit(val handler: ResolvedHandler, val psp: TrustedPsp) : HandoffDecision

    /** Several trusted handlers. The user must pick; we must not. */
    data class PresentChooser(val handlers: List<ResolvedHandler>) : HandoffDecision

    /** Nothing trustworthy resolved. Fall back to a web flow or tell the user. */
    data class NoTrustedHandler(val reason: String) : HandoffDecision

    /**
     * A handler claimed a trusted package name with the wrong signature. That is an
     * impersonation attempt, not a missing app, and it should be reported as one.
     */
    data class ImpersonationDetected(
        val handler: ResolvedHandler,
        val impersonating: TrustedPsp,
    ) : HandoffDecision
}

/** Where the PSP sends the user back after the payment. */
data class ReturnUrl(
    val scheme: String,
    val host: String,
    val path: String,
    val params: Map<String, String>,
)

sealed interface ReturnUrlVerdict {
    /**
     * Structurally acceptable — but this only means it came back to us, never that the
     * payment succeeded. The callback is attacker-controllable input; only the server
     * knows the outcome.
     */
    data object AcceptAsHint : ReturnUrlVerdict

    data class Reject(val reason: String) : ReturnUrlVerdict
}
