package dev.prep.pinning

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * This suite IS the spec. Everything here is one question: can the server start serving
 * the new key without hard-failing TLS for people who have not updated the app?
 */
class RotationPlannerTest {

    private val current = Spki("sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
    private val incoming = Spki("sha256/BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=")

    // Not vararg: Kotlin prohibits vararg parameters of inline value classes.
    private fun version(code: Int, share: Double, pins: Set<Spki> = emptySet()) =
        DeployedVersion(versionCode = code, installShare = share, pinnedSpkis = pins)

    private fun plan(vararg versions: DeployedVersion) =
        RotationPlanner.plan(incoming, Fleet(versions.toList()))

    // ------------------------------------------------------------- the core rule

    @Nested
    inner class AdoptionGatesRotation {

        @Test
        fun `rotation is safe once every live version already pins the incoming key`() {
            val decision = plan(
                version(110, 0.70, setOf(current, incoming)),
                version(109, 0.30, setOf(current, incoming)),
            )
            assertIs<RotationDecision.Safe>(decision, "got $decision")
        }

        @Test
        fun `a version that does not pin the incoming key is bricked`() {
            // Not degraded — every request fails, including the one that would tell them
            // to update, because that call is pinned too.
            val decision = plan(
                version(110, 0.60, setOf(current, incoming)),
                version(109, 0.40, setOf(current)),
            )
            val unsafe = assertIs<RotationDecision.Unsafe>(decision, "got $decision")
            assertEquals(listOf(109), unsafe.risk.brickedVersions.map { it.versionCode })
        }

        @Test
        fun `the bricked share is the sum of the affected versions`() {
            val decision = plan(
                version(110, 0.50, setOf(current, incoming)),
                version(109, 0.30, setOf(current)),
                version(108, 0.20, setOf(current)),
            )
            val unsafe = assertIs<RotationDecision.Unsafe>(decision)
            assertEquals(0.50, unsafe.risk.measuredBrickedShare, 1e-9)
        }

        @Test
        fun `a version pinning only the incoming key is safe`() {
            // The old pin has already been dropped in this release. Fine — this planner
            // asks whether the TARGET is trusted, not whether the current one still is.
            val decision = plan(
                version(110, 0.60, setOf(incoming)),
                version(109, 0.40, setOf(current, incoming)),
            )
            assertIs<RotationDecision.Safe>(decision, "got $decision")
        }
    }

    // -------------------------------------------------------------- the tolerance

    @Nested
    inner class Tolerance {

        @Test
        fun `a negligible tail below the tolerance does not block rotation`() {
            // Waiting for literally 100% means never rotating: there is always some
            // ancient build on a device nobody has opened in a year.
            val decision = plan(
                version(110, 0.9995, setOf(current, incoming)),
                version(90, 0.0005, setOf(current)),
            )
            assertIs<RotationDecision.Safe>(decision, "got $decision")
        }

        @Test
        fun `a tail exactly at the tolerance does not block rotation`() {
            val decision = plan(
                version(110, 1.0 - RotationPlanner.MAX_TOLERATED_BRICK_SHARE, setOf(current, incoming)),
                version(90, RotationPlanner.MAX_TOLERATED_BRICK_SHARE, setOf(current)),
            )
            assertIs<RotationDecision.Safe>(decision, "got $decision")
        }

        @Test
        fun `a tail just over the tolerance blocks rotation`() {
            val decision = plan(
                version(110, 0.99, setOf(current, incoming)),
                version(90, RotationPlanner.MAX_TOLERATED_BRICK_SHARE * 2, setOf(current)),
            )
            assertIs<RotationDecision.Unsafe>(decision, "got $decision")
        }

        @Test
        fun `even a tolerated rotation still reports who it breaks`() {
            // 0.1% of ten million installs is ten thousand people who cannot pay. The
            // caller has to be able to see that number, not just a green light.
            val decision = plan(
                version(110, 0.9995, setOf(current, incoming)),
                version(90, 0.0005, setOf(current)),
            )
            val safe = assertIs<RotationDecision.Safe>(decision)
            assertEquals(0.0005, safe.risk.measuredBrickedShare, 1e-9)
            assertEquals(listOf(90), safe.risk.brickedVersions.map { it.versionCode })
        }
    }

    // --------------------------------------------------------------- fail closed

    @Nested
    inner class FailClosed {

        @Test
        fun `an empty fleet is never safe`() {
            // No adoption data is not the same as no risk. Refusing to answer is correct.
            val decision = RotationPlanner.plan(incoming, Fleet(emptyList()))
            assertIs<RotationDecision.Unsafe>(decision, "an unknown fleet is not a safe fleet")
        }

        @Test
        fun `a version pinning nothing at all is bricked`() {
            val decision = plan(
                version(110, 0.90, setOf(current, incoming)),
                version(100, 0.10),
            )
            val unsafe = assertIs<RotationDecision.Unsafe>(decision, "got $decision")
            assertTrue(unsafe.risk.brickedVersions.any { it.versionCode == 100 })
        }
    }

    // ------------------------------------------------ regressions from the review

    @Nested
    inner class RegressionsFromReview {

        @Test
        fun `an incomplete fleet is refused even above the coverage floor`() {
            // 0.99 coverage leaves a 1% blind spot -- ten times the entire tolerance. A
            // threshold that admits a gap larger than the thing it guards has not made
            // anything safe, so the remainder counts against the budget.
            val decision = plan(version(110, 0.99, setOf(current, incoming)))
            val unsafe = assertIs<RotationDecision.Unsafe>(decision, "got $decision")
            assertEquals(0.0, unsafe.risk.measuredBrickedShare, 1e-9)
            assertEquals(0.01, unsafe.risk.unmeasuredShare, 1e-9)
        }

        @Test
        fun `measured and unmeasured risk stay separately reported`() {
            // Folding them into one number hides which half the caller can act on.
            // Coverage is 0.99 — just inside the floor — so this exercises the real
            // bricked-share path rather than the incomplete-data refusal.
            val decision = plan(
                version(110, 0.98, setOf(current, incoming)),
                version(100, 0.01, setOf(current)),
            )
            val unsafe = assertIs<RotationDecision.Unsafe>(decision)
            assertEquals(0.01, unsafe.risk.measuredBrickedShare, 1e-6)
            assertEquals(0.01, unsafe.risk.unmeasuredShare, 1e-6)
            assertEquals(0.02, unsafe.risk.worstCaseShare, 1e-6)
        }

        @Test
        fun `a badly under-covered fleet is refused for incomplete data not for casualties`() {
            val decision = plan(version(110, 0.60, setOf(current, incoming)))
            val unsafe = assertIs<RotationDecision.Unsafe>(decision)
            assertTrue(
                unsafe.reason.contains("incomplete"),
                "the caller must be able to tell bad data from real casualties; got '${unsafe.reason}'",
            )
        }

        @Test
        fun `a fleet summing over one hundred percent is refused as corrupt`() {
            // Double-counted version rows. The arithmetic errs safe, but a number derived
            // from fiction is not evidence.
            val decision = plan(
                version(110, 0.80, setOf(current, incoming)),
                version(109, 0.80, setOf(current, incoming)),
            )
            val unsafe = assertIs<RotationDecision.Unsafe>(decision, "got $decision")
            assertTrue(
                unsafe.reason.contains("double counted"),
                "got '${unsafe.reason}'",
            )
        }

        @Test
        fun `a fully covered clean fleet reports zero unmeasured risk`() {
            val decision = plan(
                version(110, 0.70, setOf(current, incoming)),
                version(109, 0.30, setOf(current, incoming)),
            )
            val safe = assertIs<RotationDecision.Safe>(decision)
            assertEquals(0.0, safe.risk.worstCaseShare, 1e-9)
        }

        @Test
        fun `every decision arm carries its risk through the interface`() {
            // Reading casualties must not require knowing which arm you got.
            val decisions: List<RotationDecision> = listOf(
                plan(version(110, 1.0, setOf(current, incoming))),
                plan(version(110, 1.0, setOf(current))),
            )
            decisions.forEach { assertTrue(it.risk.worstCaseShare >= 0.0 && it.reason.isNotBlank()) }
        }
    }
}
