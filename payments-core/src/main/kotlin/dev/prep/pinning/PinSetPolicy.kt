package dev.prep.pinning

/**
 * Guards against the ways a pin set bricks your installed base.
 *
 * Pinning is the one security control in this whole track that can take your app down
 * harder than the attack it prevents. A wrong pin is not a degraded experience — every
 * TLS handshake fails, so every request fails, including the remote-config fetch you were
 * hoping would let you turn pinning off. There is no recovery path except an app release
 * that users must voluntarily install while the app is entirely non-functional.
 *
 * So this validator is not a lint pass. It is the thing standing between you and an
 * outage with no server-side fix.
 *
 * Return every violation found, not just the first — a release check wants the full list.
 */
object PinSetPolicy {

    /** Primary plus at least one standby. */
    const val MIN_DISTINCT_PINS = 2

    /** Inside this window a rotation must already be in flight. */
    const val EXPIRY_WARNING_MS: Long = 90L * 24 * 60 * 60 * 1000

    /**
     * Minimum stagger between the earliest and latest pin expiry. Below this there is no
     * moment where one pin is comfortably valid while another is being rotated behind it.
     */
    const val MIN_ROTATION_WINDOW_MS: Long = 30L * 24 * 60 * 60 * 1000

    fun validate(pinSet: PinSet, nowMs: Long): List<PinViolation> {
        TODO("Session 4: implement me")
    }
}
