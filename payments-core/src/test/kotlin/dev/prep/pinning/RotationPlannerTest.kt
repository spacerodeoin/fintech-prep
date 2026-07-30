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
            assertEquals(listOf(109), unsafe.brickedVersions.map { it.versionCode })
        }

        @Test
        fun `the bricked share is the sum of the affected versions`() {
            val decision = plan(
                version(110, 0.50, setOf(current, incoming)),
                version(109, 0.30, setOf(current)),
                version(108, 0.20, setOf(current)),
            )
            val unsafe = assertIs<RotationDecision.Unsafe>(decision)
            assertEquals(0.50, unsafe.brickedShare, 1e-9)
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
            assertIs<RotationDecision.Safe>(decision)
            // The Safe arm has nowhere to put it. That is the point — see SESSION-04.md.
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
            assertTrue(unsafe.brickedVersions.any { it.versionCode == 100 })
        }
    }
}
