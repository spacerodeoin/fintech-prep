package dev.prep.handoff

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * This suite IS the spec. The first group is a payment handed to an app the user did not
 * install on purpose.
 */
class HandoffPolicyTest {

    private val realCert = "AA:BB:CC:DD:EE:FF:00:11"
    private val rotatedCert = "11:22:33:44:55:66:77:88"
    private val forgedCert = "DE:AD:BE:EF:DE:AD:BE:EF"

    private val phonePe = TrustedPsp(
        displayName = "PhonePe",
        packageName = "com.phonepe.app",
        signingCertSha256 = setOf(realCert, rotatedCert),
    )
    private val gpay = TrustedPsp(
        displayName = "Google Pay",
        packageName = "com.google.android.apps.nbu.paisa.user",
        signingCertSha256 = setOf("99:88:77:66:55:44:33:22"),
    )
    private val trusted = listOf(phonePe, gpay)

    private fun handler(
        packageName: String = phonePe.packageName,
        cert: String = realCert,
        installer: String? = "com.android.vending",
        isSystemApp: Boolean = false,
    ) = ResolvedHandler(packageName, cert, installer, isSystemApp)

    private fun choose(vararg handlers: ResolvedHandler) =
        HandoffPolicy.choose(handlers.toList(), trusted)

    // -------------------------------------------------- identity is the signature

    @Nested
    inner class PackageNameIsNotIdentity {

        @Test
        fun `a genuine handler is launched explicitly`() {
            val decision = choose(handler())
            val launch = assertIs<HandoffDecision.LaunchExplicit>(decision, "got $decision")
            assertEquals(phonePe, launch.psp)
        }

        @Test
        fun `a trusted package name with the wrong signature is impersonation`() {
            // Anyone can publish an app called com.phonepe.app and declare the upi filter.
            // The certificate is the only thing Play holds immutable for a package.
            val decision = choose(handler(cert = forgedCert))
            val attack = assertIs<HandoffDecision.ImpersonationDetected>(decision, "got $decision")
            assertEquals(phonePe, attack.impersonating)
        }

        @Test
        fun `impersonation is not reported as a missing handler`() {
            // "No app found" hides an active attack and sends the user to install the
            // attacker's app from wherever they found the first one.
            val decision = choose(handler(cert = forgedCert))
            assertTrue(decision !is HandoffDecision.NoTrustedHandler, "got $decision")
        }

        @Test
        fun `a rotated signing certificate is still trusted`() {
            // Play App Signing key rotation exists. A single-value check breaks on the day
            // the PSP rotates, and it breaks for every user at once.
            val decision = choose(handler(cert = rotatedCert))
            assertIs<HandoffDecision.LaunchExplicit>(decision, "got $decision")
        }

        @Test
        fun `an unknown package is simply not trusted`() {
            // Not impersonation — it never claimed to be one of ours.
            val decision = choose(handler(packageName = "com.random.wallet", cert = forgedCert))
            assertIs<HandoffDecision.NoTrustedHandler>(decision, "got $decision")
        }

        @Test
        fun `a system app claiming a trusted package still needs the right signature`() {
            // Preinstalled is not the same as genuine; OEM images ship all sorts of things.
            val decision = choose(handler(cert = forgedCert, isSystemApp = true))
            assertIs<HandoffDecision.ImpersonationDetected>(decision, "got $decision")
        }
    }

    // ------------------------------------------------------------ choosing safely

    @Nested
    inner class NeverChooseForTheUser {

        @Test
        fun `several trusted handlers produce a chooser`() {
            val decision = choose(
                handler(),
                handler(packageName = gpay.packageName, cert = "99:88:77:66:55:44:33:22"),
            )
            val chooser = assertIs<HandoffDecision.PresentChooser>(decision, "got $decision")
            assertEquals(2, chooser.handlers.size)
        }

        @Test
        fun `the chooser excludes untrusted handlers`() {
            // The impostor must not appear in a list the user is about to tap.
            val decision = choose(
                handler(),
                handler(packageName = gpay.packageName, cert = "99:88:77:66:55:44:33:22"),
                handler(packageName = "com.evil.wallet", cert = forgedCert),
            )
            val chooser = assertIs<HandoffDecision.PresentChooser>(decision, "got $decision")
            assertTrue(
                chooser.handlers.none { it.packageName == "com.evil.wallet" },
                "got ${chooser.handlers}",
            )
        }

        @Test
        fun `an impostor alongside genuine apps is still reported`() {
            // Silently filtering it means nobody ever learns the attack happened.
            val decision = choose(
                handler(),
                handler(packageName = phonePe.packageName, cert = forgedCert),
            )
            assertTrue(
                decision is HandoffDecision.ImpersonationDetected,
                "an impersonation attempt outranks a routine chooser; got $decision",
            )
        }

        @Test
        fun `no resolved handlers at all is not an error`() {
            // A device with no UPI app installed. Fall back to a web flow.
            val decision = HandoffPolicy.choose(emptyList(), trusted)
            assertIs<HandoffDecision.NoTrustedHandler>(decision, "got $decision")
        }
    }

    // ---------------------------------------------------------- the callback lies

    @Nested
    inner class ReturnUrlIsAHintNotAnOutcome {

        private fun url(
            scheme: String = "myapp",
            host: String = "payment-return",
            path: String = "/upi",
            params: Map<String, String> = mapOf("nonce" to "abc123", "status" to "SUCCESS"),
        ) = ReturnUrl(scheme, host, path, params)

        private fun verify(u: ReturnUrl) =
            HandoffPolicy.verifyReturnUrl(u, "myapp", "payment-return", "abc123")

        @Test
        fun `a well formed return url is accepted only as a hint`() {
            // Note the type name. Accepting it does NOT mean the payment succeeded.
            assertEquals(ReturnUrlVerdict.AcceptAsHint, verify(url()))
        }

        @Test
        fun `a foreign scheme is rejected`() {
            assertIs<ReturnUrlVerdict.Reject>(verify(url(scheme = "evilapp")), "got a pass")
        }

        @Test
        fun `a foreign host is rejected`() {
            assertIs<ReturnUrlVerdict.Reject>(verify(url(host = "attacker.example")))
        }

        @Test
        fun `a missing nonce is rejected`() {
            // Without it, any app that knows your scheme can fabricate a return.
            assertIs<ReturnUrlVerdict.Reject>(verify(url(params = mapOf("status" to "SUCCESS"))))
        }

        @Test
        fun `a mismatched nonce is rejected`() {
            assertIs<ReturnUrlVerdict.Reject>(
                verify(url(params = mapOf("nonce" to "someone-elses", "status" to "SUCCESS"))),
            )
        }

        @Test
        fun `a failure status still verifies structurally`() {
            // The verdict is about provenance, not outcome. A structurally valid callback
            // reporting FAILURE is still just a hint — the server decides.
            assertEquals(
                ReturnUrlVerdict.AcceptAsHint,
                verify(url(params = mapOf("nonce" to "abc123", "status" to "FAILURE"))),
            )
        }

        @Test
        fun `scheme comparison is case insensitive`() {
            // Android lowercases scheme and host during intent matching; comparing with a
            // case-sensitive equals rejects valid callbacks from some PSPs.
            assertEquals(ReturnUrlVerdict.AcceptAsHint, verify(url(scheme = "MyApp")))
        }
    }
}
