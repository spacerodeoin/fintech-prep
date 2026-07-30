package dev.prep.pinning

/**
 * Decides whether the server may start serving a new key yet.
 *
 * The insight this encodes, and the one that catches teams out: **pin rotation is an app
 * adoption problem, not a crypto problem.** Any installed version whose pin set does not
 * already contain the incoming key stops working the instant the server switches. So the
 * order is always:
 *
 *  1. Ship an app release whose pin set contains BOTH the current and the incoming key.
 *  2. Wait for adoption of that release to reach effectively everyone.
 *  3. Only then let the server start serving the new key.
 *  4. Drop the old pin in a later release.
 *
 * Skip step 2 and you brick everyone who has not updated — including, critically, their
 * ability to receive the update prompt, since that call is pinned too.
 *
 * Fail closed: an unknown fleet is not a safe fleet.
 */
object RotationPlanner {

    /**
     * How much of the install base you are willing to hard-break.
     *
     * Non-zero because waiting for literally 100% means never rotating — there is always
     * some ancient version on a device that has not opened the app in a year. 0.1% of a
     * ten-million install base is still ten thousand people who cannot pay, so this number
     * is a business decision, not a default to accept unexamined.
     */
    const val MAX_TOLERATED_BRICK_SHARE = 0.001

    fun plan(targetSpki: Spki, fleet: Fleet): RotationDecision {
        // Fail closed: no adoption data is not the same as no risk.
        if (fleet.versions.isEmpty()) {
            return RotationDecision.Unsafe(brickedVersions = emptyList(), brickedShare = 0.0)
        }

        // A version is bricked unless it ALREADY pins the incoming key. The question is
        // whether the target is trusted, not whether the current key still is — a release
        // that already dropped the old pin is fine.
        val bricked = fleet.versions.filter { targetSpki !in it.pinnedSpkis }
        val brickedShare = bricked.sumOf { it.installShare }

        return if (brickedShare <= MAX_TOLERATED_BRICK_SHARE) {
            RotationDecision.Safe(
                reason = if (bricked.isEmpty()) {
                    "every live version already pins the target key"
                } else {
                    "bricked share $brickedShare within tolerance $MAX_TOLERATED_BRICK_SHARE"
                },
                brickedVersions = bricked,
                brickedShare = brickedShare,
            )
        } else {
            RotationDecision.Unsafe(brickedVersions = bricked, brickedShare = brickedShare)
        }
    }
}
