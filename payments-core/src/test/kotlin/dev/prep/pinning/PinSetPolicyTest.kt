package dev.prep.pinning

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * This suite IS the spec. Every violation here corresponds to a way a shipped app stops
 * being able to reach its own backend, with no server-side fix available.
 */
class PinSetPolicyTest {

    private val now = 1_785_000_000_000L
    private val day = 24 * 60 * 60 * 1000L

    private val primarySpki = Spki("sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
    private val backupSpki = Spki("sha256/BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=")
    private val thirdSpki = Spki("sha256/CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC=")

    private fun pin(
        spki: Spki,
        role: PinRole = PinRole.PRIMARY,
        keyHeldOffline: Boolean = false,
        expiresInDays: Long = 365,
        tier: PinTier = PinTier.LEAF,
        label: String = "pin-${spki.value.take(12)}",
    ) = Pin(
        spki = spki,
        label = label,
        role = role,
        keyHeldOffline = keyHeldOffline,
        notAfterMs = now + expiresInDays * day,
        tier = tier,
    )

    private fun validate(vararg pins: Pin) =
        PinSetPolicy.validate(PinSet("api.example.com", pins.toList()), now)

    /** A pin set with nothing wrong with it, used as the baseline for each test. */
    private fun healthy() = arrayOf(
        pin(primarySpki, PinRole.PRIMARY, expiresInDays = 365, tier = PinTier.LEAF),
        pin(
            backupSpki,
            PinRole.BACKUP,
            keyHeldOffline = true,
            expiresInDays = 730,
            tier = PinTier.INTERMEDIATE,
        ),
    )

    @Test
    fun `a well formed pin set has no violations`() {
        assertEquals(emptyList(), validate(*healthy()))
    }

    // ------------------------------------------------------- the bricking guards

    @Nested
    inner class StructuralGuards {

        @Test
        fun `an empty pin set is rejected`() {
            assertTrue(
                validate().any { it is PinViolation.EmptyPinSet },
                "pinning nothing is not pinning",
            )
        }

        @Test
        fun `a single pin has no recovery path`() {
            // When that one key must change, every installed copy is bricked until users
            // update — and there is no server-side switch to undo it.
            val violations = validate(pin(primarySpki, PinRole.PRIMARY, keyHeldOffline = true))
            assertTrue(violations.any { it is PinViolation.NoBackupPin }, "got $violations")
        }

        @Test
        fun `a pin set with no primary is rejected`() {
            val violations = validate(
                pin(primarySpki, PinRole.BACKUP, keyHeldOffline = true),
                pin(backupSpki, PinRole.BACKUP, keyHeldOffline = true),
            )
            assertTrue(violations.any { it is PinViolation.NoPrimaryPin }, "got $violations")
        }

        @Test
        fun `the same key listed twice is not two pins`() {
            // Redundancy on paper, one key in reality. This is the mistake that looks
            // correct in code review.
            val violations = validate(
                pin(primarySpki, PinRole.PRIMARY),
                pin(primarySpki, PinRole.BACKUP, keyHeldOffline = true),
            )
            assertTrue(violations.any { it is PinViolation.DuplicateSpki }, "got $violations")
            assertTrue(violations.any { it is PinViolation.NoBackupPin }, "got $violations")
        }

        @Test
        fun `the duplicate violation names the offending key`() {
            val violations = validate(
                pin(primarySpki, PinRole.PRIMARY),
                pin(primarySpki, PinRole.BACKUP, keyHeldOffline = true),
            )
            val dup = assertIs<PinViolation.DuplicateSpki>(
                violations.first { it is PinViolation.DuplicateSpki },
            )
            assertEquals(primarySpki, dup.spki)
        }
    }

    // ----------------------------------------------------------------- key custody

    @Nested
    inner class KeyCustody {

        @Test
        fun `a backup key already deployed is not a backup`() {
            // Both keys sit on the same load balancer, so one breach takes the pair and
            // leaves no key the installed fleet already trusts.
            val violations = validate(
                pin(primarySpki, PinRole.PRIMARY, keyHeldOffline = false),
                pin(backupSpki, PinRole.BACKUP, keyHeldOffline = false, expiresInDays = 730),
            )
            assertTrue(violations.any { it is PinViolation.NoOfflineBackupKey }, "got $violations")
        }

        @Test
        fun `one offline backup is enough`() {
            val violations = validate(
                pin(primarySpki, PinRole.PRIMARY, keyHeldOffline = false),
                pin(backupSpki, PinRole.BACKUP, keyHeldOffline = false, expiresInDays = 730),
                pin(thirdSpki, PinRole.BACKUP, keyHeldOffline = true, expiresInDays = 1095),
            )
            assertTrue(violations.none { it is PinViolation.NoOfflineBackupKey }, "got $violations")
        }

        @Test
        fun `an offline primary does not satisfy the backup requirement`() {
            // The primary is serving traffic by definition; marking it offline is a
            // bookkeeping error, and it must not silently satisfy the custody rule.
            val violations = validate(
                pin(primarySpki, PinRole.PRIMARY, keyHeldOffline = true),
                pin(backupSpki, PinRole.BACKUP, keyHeldOffline = false, expiresInDays = 730),
            )
            assertTrue(violations.any { it is PinViolation.NoOfflineBackupKey }, "got $violations")
        }
    }

    // --------------------------------------------------------------------- expiry

    @Nested
    inner class Expiry {

        @Test
        fun `an already expired pin is reported`() {
            val violations = validate(
                pin(primarySpki, PinRole.PRIMARY, expiresInDays = -1),
                pin(backupSpki, PinRole.BACKUP, keyHeldOffline = true, expiresInDays = 730),
            )
            assertTrue(violations.any { it is PinViolation.ExpiredPin }, "got $violations")
        }

        @Test
        fun `a pin inside the warning window is reported with its remaining time`() {
            val violations = validate(
                pin(primarySpki, PinRole.PRIMARY, expiresInDays = 30),
                pin(backupSpki, PinRole.BACKUP, keyHeldOffline = true, expiresInDays = 730),
            )
            val soon = assertIs<PinViolation.PinExpiringSoon>(
                violations.first { it is PinViolation.PinExpiringSoon },
            )
            assertEquals(30 * day, soon.inMs)
        }

        @Test
        fun `a pin outside the warning window is not reported`() {
            assertTrue(validate(*healthy()).none { it is PinViolation.PinExpiringSoon })
        }

        @Test
        fun `an expired pin is not also reported as expiring soon`() {
            // Two violations for one fact is noise in a release check.
            val violations = validate(
                pin(primarySpki, PinRole.PRIMARY, expiresInDays = -1),
                pin(backupSpki, PinRole.BACKUP, keyHeldOffline = true, expiresInDays = 730),
            )
            assertEquals(
                1,
                violations.count { it is PinViolation.ExpiredPin || it is PinViolation.PinExpiringSoon },
                "got $violations",
            )
        }

        @Test
        fun `pins that all expire together leave no rotation window`() {
            // Staggered expiry is the entire reason for holding more than one key. Expire
            // them on the same day and you have two pins and one deadline.
            val violations = validate(
                pin(primarySpki, PinRole.PRIMARY, expiresInDays = 365),
                pin(backupSpki, PinRole.BACKUP, keyHeldOffline = true, expiresInDays = 370),
            )
            val window = assertIs<PinViolation.NoRotationWindow>(
                violations.first { it is PinViolation.NoRotationWindow },
                "got $violations",
            )
            assertEquals(5 * day, window.spreadMs)
        }

        @Test
        fun `a staggered pin set has a rotation window`() {
            assertTrue(validate(*healthy()).none { it is PinViolation.NoRotationWindow })
        }
    }

    // ------------------------------------------------------------------ reporting

    @Nested
    inner class Reporting {

        @Test
        fun `every violation is returned not just the first`() {
            // A release check wants the whole list; fixing them one build at a time is
            // how a rotation deadline gets missed.
            val violations = validate(pin(primarySpki, PinRole.PRIMARY, expiresInDays = -1))
            assertTrue(violations.size >= 3, "expected several distinct problems; got $violations")
            assertTrue(violations.any { it is PinViolation.NoBackupPin })
            assertTrue(violations.any { it is PinViolation.ExpiredPin })
            assertTrue(violations.any { it is PinViolation.NoOfflineBackupKey })
        }
    }

    // ------------------------------------------------ regressions from the review

    @Nested
    inner class RegressionsFromReview {

        @Test
        fun `an expired pin does not count as the backup`() {
            // One live key and one long-dead key is not two keys. Reasoning over all pins
            // reports a healthy backup for a set with no recovery path at all.
            val violations = validate(
                pin(primarySpki, PinRole.PRIMARY, expiresInDays = 365, tier = PinTier.INTERMEDIATE),
                pin(backupSpki, PinRole.BACKUP, keyHeldOffline = true, expiresInDays = -240),
            )
            assertTrue(violations.any { it is PinViolation.NoBackupPin }, "got $violations")
        }

        @Test
        fun `an expired offline backup does not satisfy key custody`() {
            // It cannot be deployed. It is not a backup.
            val violations = validate(
                pin(primarySpki, PinRole.PRIMARY, expiresInDays = 365, tier = PinTier.INTERMEDIATE),
                pin(backupSpki, PinRole.BACKUP, keyHeldOffline = true, expiresInDays = -1),
            )
            assertTrue(violations.any { it is PinViolation.NoOfflineBackupKey }, "got $violations")
        }

        @Test
        fun `a dead pin cannot manufacture a rotation window`() {
            // Two live pins expiring five days apart, plus a corpse from two years ago.
            // Spanning all three hides the fact that there is no real stagger.
            val violations = validate(
                pin(primarySpki, PinRole.PRIMARY, expiresInDays = 365, tier = PinTier.INTERMEDIATE),
                pin(backupSpki, PinRole.BACKUP, keyHeldOffline = true, expiresInDays = 370),
                pin(thirdSpki, PinRole.BACKUP, keyHeldOffline = true, expiresInDays = -730),
            )
            val window = assertIs<PinViolation.NoRotationWindow>(
                violations.first { it is PinViolation.NoRotationWindow },
                "got $violations",
            )
            assertEquals(5 * day, window.spreadMs, "the spread must span live pins only")
        }

        @Test
        fun `a set of nothing but leaf pins is flagged`() {
            // The most common pinning outage: ACME clients generate a fresh key at each
            // renewal by default, and no CDN will commit to a key schedule. Every renewal
            // silently changes the SPKI and the next one bricks every install.
            val violations = validate(
                pin(primarySpki, PinRole.PRIMARY, expiresInDays = 365, tier = PinTier.LEAF),
                pin(
                    backupSpki,
                    PinRole.BACKUP,
                    keyHeldOffline = true,
                    expiresInDays = 730,
                    tier = PinTier.LEAF,
                ),
            )
            assertTrue(violations.any { it is PinViolation.NoNonLeafPin }, "got $violations")
        }

        @Test
        fun `one intermediate pin satisfies the tier rule`() {
            assertTrue(validate(*healthy()).none { it is PinViolation.NoNonLeafPin })
        }

        @Test
        fun `a root pin also satisfies the tier rule`() {
            val violations = validate(
                pin(primarySpki, PinRole.PRIMARY, expiresInDays = 365, tier = PinTier.LEAF),
                pin(
                    backupSpki,
                    PinRole.BACKUP,
                    keyHeldOffline = true,
                    expiresInDays = 730,
                    tier = PinTier.ROOT,
                ),
            )
            assertTrue(violations.none { it is PinViolation.NoNonLeafPin }, "got $violations")
        }

        @Test
        fun `an expired intermediate does not satisfy the tier rule`() {
            // It protects nothing once it is dead.
            val violations = validate(
                pin(primarySpki, PinRole.PRIMARY, expiresInDays = 365, tier = PinTier.LEAF),
                pin(
                    backupSpki,
                    PinRole.BACKUP,
                    keyHeldOffline = true,
                    expiresInDays = 730,
                    tier = PinTier.LEAF,
                ),
                pin(thirdSpki, PinRole.BACKUP, expiresInDays = -1, tier = PinTier.INTERMEDIATE),
            )
            assertTrue(violations.any { it is PinViolation.NoNonLeafPin }, "got $violations")
        }
    }
}
