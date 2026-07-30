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
        val pins = pinSet.pins

        // Pinning nothing is not pinning. One clear message; the rest is moot.
        if (pins.isEmpty()) return listOf(PinViolation.EmptyPinSet)

        val violations = mutableListOf<PinViolation>()

        // Validity is a precondition for every custody/rotation question below: an expired
        // key cannot serve traffic and cannot be a backup, so those checks reason over LIVE
        // pins only. Reason over all pins and a key that died eight months ago still counts
        // as your second key, your offline backup, and one end of your rotation window —
        // three "healthy" verdicts about a set with exactly one usable pin.
        val livePins = pins.filter { it.notAfterMs > nowMs }

        // Something must actually be serving the pinned key (structural: is a primary even
        // declared). Its liveness is reported separately by ExpiredPin.
        if (pins.none { it.role == PinRole.PRIMARY }) {
            violations += PinViolation.NoPrimaryPin
        }

        // Fewer than two DISTINCT *live* keys means no recovery path when the one usable
        // key must change.
        val distinctLiveSpkis = livePins.map { it.spki }.distinct()
        if (distinctLiveSpkis.size < MIN_DISTINCT_PINS) {
            violations += PinViolation.NoBackupPin
        }

        // The same key listed twice is redundancy on paper, one key in reality. A
        // duplicate is a duplicate regardless of expiry, so this reads all pins.
        pins.groupBy { it.spki }
            .filter { (_, group) -> group.size > 1 }
            .forEach { (spki, _) -> violations += PinViolation.DuplicateSpki(spki) }

        // At least one LIVE BACKUP must be held offline. An expired offline backup cannot
        // be deployed, so it is not a backup. A PRIMARY is serving by definition, so an
        // "offline primary" is a bookkeeping error and must not satisfy the rule either.
        if (livePins.none { it.role == PinRole.BACKUP && it.keyHeldOffline }) {
            violations += PinViolation.NoOfflineBackupKey
        }

        // Expiry: already-expired and expiring-soon are mutually exclusive — one fact,
        // one violation, so a release check isn't fed noise.
        pins.forEach { pin ->
            val remainingMs = pin.notAfterMs - nowMs
            when {
                remainingMs <= 0 -> violations += PinViolation.ExpiredPin(pin)
                remainingMs <= EXPIRY_WARNING_MS ->
                    violations += PinViolation.PinExpiringSoon(pin, remainingMs)
            }
        }

        // Every live pin being a leaf means the set survives only as long as the leaf key
        // survives renewal — which ACME clients do not guarantee and a CDN will not promise.
        // Checked over live pins because an expired intermediate protects nothing.
        if (livePins.isNotEmpty() && livePins.none { it.tier != PinTier.LEAF }) {
            violations += PinViolation.NoNonLeafPin
        }

        // Staggered expiry is the whole reason for holding more than one key — measured
        // across LIVE pins, so a long-dead pin cannot manufacture a comfortable-looking
        // window out of nothing. Only meaningful with two distinct live keys to stagger.
        if (distinctLiveSpkis.size >= MIN_DISTINCT_PINS) {
            val spreadMs = livePins.maxOf { it.notAfterMs } - livePins.minOf { it.notAfterMs }
            if (spreadMs < MIN_ROTATION_WINDOW_MS) {
                violations += PinViolation.NoRotationWindow(spreadMs)
            }
        }

        return violations
    }
}
