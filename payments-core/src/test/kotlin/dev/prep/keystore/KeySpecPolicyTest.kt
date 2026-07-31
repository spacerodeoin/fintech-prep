package dev.prep.keystore

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * This suite IS the spec. Every violation is a key that reads as correctly configured and
 * delivers materially less than its name implies.
 */
class KeySpecPolicyTest {

    private fun spec(
        purpose: KeyPurpose = KeyPurpose.TRANSACTION_SIGNING,
        backing: KeyBacking = KeyBacking.STRONGBOX,
        requiresUserAuthentication: Boolean = true,
        authValiditySeconds: Int = 0,
        invalidationPolicy: InvalidationPolicy = InvalidationPolicy.ON_NEW_BIOMETRIC_ENROLMENT,
        includedInBackup: Boolean = false,
    ) = KeySpec(
        alias = "key_${purpose.name.lowercase()}",
        purpose = purpose,
        backing = backing,
        requiresUserAuthentication = requiresUserAuthentication,
        authValiditySeconds = authValiditySeconds,
        invalidationPolicy = invalidationPolicy,
        includedInBackup = includedInBackup,
    )

    @Test
    fun `a correctly specified transaction key has no violations`() {
        assertEquals(emptyList(), KeySpecPolicy.validate(spec()))
    }

    // -------------------------------------------------- the one that hardware cannot fix

    @Nested
    inner class BiometricEnrolmentInvalidation {

        @Test
        fun `a transaction key that survives new enrolment is rejected`() {
            // The attack: someone holding your unlocked phone enrols their own thumb.
            // Every later payment is then signed by your hardware-backed, non-extractable,
            // user-authenticated key — every property intact, wrong human behind it.
            val violations = KeySpecPolicy.validate(
                spec(invalidationPolicy = InvalidationPolicy.NEVER),
            )
            assertTrue(
                violations.any { it is KeyViolation.SurvivesBiometricEnrolment },
                "got $violations",
            )
        }

        @Test
        fun `strongbox backing does not excuse it`() {
            // Hardware backing is orthogonal. This is the reason the violation gets missed:
            // the key looks maximally protected on every other axis.
            val violations = KeySpecPolicy.validate(
                spec(backing = KeyBacking.STRONGBOX, invalidationPolicy = InvalidationPolicy.NEVER),
            )
            assertTrue(
                violations.any { it is KeyViolation.SurvivesBiometricEnrolment },
                "got $violations",
            )
        }

        @Test
        fun `a device binding key must also invalidate on enrolment`() {
            val violations = KeySpecPolicy.validate(
                spec(
                    purpose = KeyPurpose.DEVICE_BINDING,
                    backing = KeyBacking.TEE,
                    invalidationPolicy = InvalidationPolicy.NEVER,
                ),
            )
            assertTrue(
                violations.any { it is KeyViolation.SurvivesBiometricEnrolment },
                "got $violations",
            )
        }

        @Test
        fun `a token-at-rest key may survive enrolment`() {
            // It protects a cached token, not an authorisation. Invalidating it on every
            // enrolment change would log users out for adding a fingerprint — friction with
            // no threat behind it.
            val violations = KeySpecPolicy.validate(
                spec(
                    purpose = KeyPurpose.TOKEN_AT_REST,
                    backing = KeyBacking.TEE,
                    requiresUserAuthentication = false,
                    invalidationPolicy = InvalidationPolicy.NEVER,
                ),
            )
            assertTrue(
                violations.none { it is KeyViolation.SurvivesBiometricEnrolment },
                "got $violations",
            )
        }
    }

    // ------------------------------------------------------------------- backing

    @Nested
    inner class HardwareBacking {

        @Test
        fun `transaction signing requires strongbox`() {
            assertEquals(KeyBacking.STRONGBOX, KeySpecPolicy.minimumBackingFor(KeyPurpose.TRANSACTION_SIGNING))
        }

        @Test
        fun `device binding requires at least the TEE`() {
            assertEquals(KeyBacking.TEE, KeySpecPolicy.minimumBackingFor(KeyPurpose.DEVICE_BINDING))
        }

        @Test
        fun `a software backed transaction key is rejected`() {
            // Root reads a software key. Root can only *ask* a hardware key to sign, which
            // is a completely different blast radius: theft versus temporary misuse.
            val violations = KeySpecPolicy.validate(spec(backing = KeyBacking.SOFTWARE))
            val weak = assertIs<KeyViolation.BackingTooWeak>(
                violations.first { it is KeyViolation.BackingTooWeak },
                "got $violations",
            )
            assertEquals(KeyBacking.SOFTWARE, weak.actual)
            assertEquals(KeyBacking.STRONGBOX, weak.required)
        }

        @Test
        fun `TEE is not enough for transaction signing`() {
            val violations = KeySpecPolicy.validate(spec(backing = KeyBacking.TEE))
            assertTrue(violations.any { it is KeyViolation.BackingTooWeak }, "got $violations")
        }

        @Test
        fun `strongbox satisfies a TEE requirement`() {
            // Stronger than required is not a violation.
            val violations = KeySpecPolicy.validate(
                spec(purpose = KeyPurpose.DEVICE_BINDING, backing = KeyBacking.STRONGBOX),
            )
            assertTrue(violations.none { it is KeyViolation.BackingTooWeak }, "got $violations")
        }
    }

    // ------------------------------------------------------------- user presence

    @Nested
    inner class UserAuthentication {

        @Test
        fun `a transaction key without user authentication is rejected`() {
            // A key that authorises money without proving a human is present authorises
            // any process that can reach it.
            val violations = KeySpecPolicy.validate(spec(requiresUserAuthentication = false))
            assertTrue(
                violations.any { it is KeyViolation.MissingUserAuthentication },
                "got $violations",
            )
        }

        @Test
        fun `a wide authentication window on a value key is rejected`() {
            // Whoever holds the unlocked phone inside the window can spend without
            // authenticating. "Authenticated five minutes ago" is not "present now".
            val violations = KeySpecPolicy.validate(spec(authValiditySeconds = 300))
            val window = assertIs<KeyViolation.AuthWindowTooWide>(
                violations.first { it is KeyViolation.AuthWindowTooWide },
                "got $violations",
            )
            assertEquals(300, window.seconds)
            assertEquals(KeySpecPolicy.MAX_AUTH_VALIDITY_SECONDS_FOR_VALUE, window.maxSeconds)
        }

        @Test
        fun `a window at the limit is accepted`() {
            val violations = KeySpecPolicy.validate(
                spec(authValiditySeconds = KeySpecPolicy.MAX_AUTH_VALIDITY_SECONDS_FOR_VALUE),
            )
            assertTrue(violations.none { it is KeyViolation.AuthWindowTooWide }, "got $violations")
        }

        @Test
        fun `a token-at-rest key needs no user authentication`() {
            // It must work in the background to refresh a session.
            val violations = KeySpecPolicy.validate(
                spec(
                    purpose = KeyPurpose.TOKEN_AT_REST,
                    backing = KeyBacking.TEE,
                    requiresUserAuthentication = false,
                    invalidationPolicy = InvalidationPolicy.NEVER,
                ),
            )
            assertTrue(
                violations.none { it is KeyViolation.MissingUserAuthentication },
                "got $violations",
            )
        }
    }

    // ------------------------------------------------------------------- backup

    @Nested
    inner class BackupExfiltration {

        @Test
        fun `a key included in backup is rejected for every purpose`() {
            // Restorable onto another device means it binds nothing, whatever the alias
            // says. Real Keystore keys cannot be backed up — this models the wrapped-key
            // pattern people reach for when they want key material to survive a reinstall.
            KeyPurpose.entries.forEach { purpose ->
                val violations = KeySpecPolicy.validate(
                    spec(
                        purpose = purpose,
                        backing = KeyBacking.STRONGBOX,
                        includedInBackup = true,
                        invalidationPolicy = if (purpose == KeyPurpose.TOKEN_AT_REST) {
                            InvalidationPolicy.NEVER
                        } else {
                            InvalidationPolicy.ON_NEW_BIOMETRIC_ENROLMENT
                        },
                        requiresUserAuthentication = purpose != KeyPurpose.TOKEN_AT_REST,
                    ),
                )
                assertTrue(
                    violations.any { it is KeyViolation.BackupWouldExfiltrateKey },
                    "$purpose; got $violations",
                )
            }
        }
    }

    // ---------------------------------------------------------------- reporting

    @Nested
    inner class Reporting {

        @Test
        fun `every violation is returned not just the first`() {
            val violations = KeySpecPolicy.validate(
                spec(
                    backing = KeyBacking.SOFTWARE,
                    requiresUserAuthentication = false,
                    authValiditySeconds = 600,
                    invalidationPolicy = InvalidationPolicy.NEVER,
                    includedInBackup = true,
                ),
            )
            assertEquals(5, violations.size, "got $violations")
        }
    }
}
