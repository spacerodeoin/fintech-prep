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
 * Fail closed: an unknown fleet is not a safe fleet, and a *partially* known fleet is not
 * a known fleet.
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

    /**
     * Minimum share of installs the fleet must account for before its denominator is worth
     * looking at. An analytics query returning the top few versions covering 60% of
     * installs hides the long tail — precisely where the un-updated, about-to-be-bricked
     * versions live.
     *
     * This gate alone is NOT sufficient, and treating it as if it were is the subtle form
     * of the same mistake: at 0.99 coverage the unmeasured remainder can be 1%, which is
     * ten times [MAX_TOLERATED_BRICK_SHARE]. A threshold that admits a blind spot larger
     * than the entire tolerance has not made anything safe. So the remainder is folded
     * into [RotationRisk.worstCaseShare] rather than discarded, and this constant only
     * decides when the data is too poor to produce a useful answer at all.
     */
    const val MIN_FLEET_COVERAGE = 0.99

    /** Slack for floating-point accumulation across many version shares. */
    const val EPSILON = 1e-9

    fun plan(targetSpki: Spki, fleet: Fleet): RotationDecision {
        // Fail closed: no adoption data is not the same as no risk.
        if (fleet.versions.isEmpty()) {
            return RotationDecision.Unsafe(
                risk = RotationRisk(emptyList(), measuredBrickedShare = 0.0, unmeasuredShare = 1.0),
                reason = "empty fleet: no adoption data; refusing to guess",
            )
        }

        val coverage = fleet.versions.sumOf { it.installShare }

        // Over 100% means version rows overlap or are double counted. The arithmetic errs
        // safe — an inflated denominator overstates the bricked share — but the pipeline
        // feeding this is broken, and a number derived from fiction is not evidence.
        if (coverage > 1.0 + EPSILON) {
            return RotationDecision.Unsafe(
                risk = RotationRisk(emptyList(), measuredBrickedShare = 0.0, unmeasuredShare = 0.0),
                reason = "fleet shares sum to $coverage; version rows overlap or are double counted",
            )
        }

        if (coverage < MIN_FLEET_COVERAGE) {
            return RotationDecision.Unsafe(
                risk = RotationRisk(
                    emptyList(),
                    measuredBrickedShare = 0.0,
                    unmeasuredShare = 1.0 - coverage,
                ),
                reason = "fleet covers only $coverage of installs; denominator incomplete, refusing to guess",
            )
        }

        // A version is bricked unless it ALREADY pins the incoming key. The question is
        // whether the target is trusted, not whether the current key still is — a release
        // that already dropped the old pin is fine.
        val bricked = fleet.versions.filter { targetSpki !in it.pinnedSpkis }

        val risk = RotationRisk(
            brickedVersions = bricked,
            measuredBrickedShare = bricked.sumOf { it.installShare },
            // Whatever the data failed to account for is assumed hostile: un-updated
            // installs are exactly what an incomplete analytics query drops.
            unmeasuredShare = (1.0 - coverage).let { if (it < EPSILON) 0.0 else it },
        )

        return if (risk.worstCaseShare <= MAX_TOLERATED_BRICK_SHARE + EPSILON) {
            RotationDecision.Safe(
                risk = risk,
                reason = if (risk.worstCaseShare == 0.0) {
                    "every live version already pins the target key"
                } else {
                    "worst case ${risk.worstCaseShare} within tolerance $MAX_TOLERATED_BRICK_SHARE"
                },
            )
        } else {
            RotationDecision.Unsafe(
                risk = risk,
                reason = "worst case ${risk.worstCaseShare} (measured ${risk.measuredBrickedShare} " +
                    "+ unmeasured ${risk.unmeasuredShare}) exceeds tolerance $MAX_TOLERATED_BRICK_SHARE",
            )
        }
    }
}
