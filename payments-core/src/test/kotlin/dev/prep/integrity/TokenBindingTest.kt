package dev.prep.integrity

import dev.prep.payments.Money
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * This suite IS the spec. Binding is a yes/no gate: every failure here is affirmative
 * evidence that the token is not about this request.
 */
class TokenBindingTest {

    private val now = 1_785_000_000_000L
    private val pkg = "com.example.payments"
    private val nonce = "c2VydmVyLWdlbmVyYXRlZC1ub25jZQ=="

    private fun verdict(
        packageName: String = pkg,
        nonceBase64: String = nonce,
        timestampMs: Long = now - 1_000,
    ) = IntegrityVerdict(
        appRecognition = AppRecognitionVerdict.PLAY_RECOGNIZED,
        deviceIntegrity = DeviceIntegrity.Evaluated(
            setOf(DeviceRecognitionLabel.MEETS_DEVICE_INTEGRITY),
        ),
        licensing = LicensingVerdict.LICENSED,
        requestPackageName = packageName,
        nonceBase64 = nonceBase64,
        timestampMs = timestampMs,
    )

    private fun context(maxTokenAgeMs: Long = 120_000) = RequestContext(
        expectedPackageName = pkg,
        expectedNonceBase64 = nonce,
        amount = Money(100_00),
        maxTokenAgeMs = maxTokenAgeMs,
    )

    private fun verify(
        verdict: IntegrityVerdict = verdict(),
        context: RequestContext = context(),
    ) = TokenBinding.verify(verdict, context, now)

    @Test
    fun `a well bound token has no failures`() {
        assertEquals(emptyList(), verify())
    }

    // ------------------------------------------------------------------- identity

    @Nested
    inner class Identity {

        @Test
        fun `a token for another package is rejected`() {
            // Someone is relaying a token minted for a different app.
            val failures = verify(verdict(packageName = "com.attacker.app"))
            val mismatch = assertIs<BindingFailure.PackageMismatch>(
                failures.first { it is BindingFailure.PackageMismatch },
                "got $failures",
            )
            assertEquals("com.attacker.app", mismatch.actual)
            assertEquals(pkg, mismatch.expected)
        }

        @Test
        fun `a token carrying a different nonce is rejected`() {
            // The nonce is what binds a token to one request. Without this check a single
            // captured token authorises every future payment.
            val failures = verify(verdict(nonceBase64 = "b3RoZXItcmVxdWVzdA=="))
            assertTrue(failures.any { it is BindingFailure.NonceMismatch }, "got $failures")
        }

        @Test
        fun `an empty nonce never matches`() {
            val failures = verify(verdict(nonceBase64 = ""))
            assertTrue(failures.any { it is BindingFailure.NonceMismatch }, "got $failures")
        }
    }

    // --------------------------------------------------------------- replay window

    @Nested
    inner class Freshness {

        @Test
        fun `a token older than the allowed age is rejected`() {
            val failures = verify(
                verdict(timestampMs = now - 300_000),
                context(maxTokenAgeMs = 120_000),
            )
            val old = assertIs<BindingFailure.TokenTooOld>(
                failures.first { it is BindingFailure.TokenTooOld },
                "got $failures",
            )
            assertEquals(300_000, old.ageMs)
            assertEquals(120_000, old.maxAgeMs)
        }

        @Test
        fun `a token exactly at the age limit is still accepted`() {
            // The boundary must not reject: a token minted at the limit is legitimate,
            // and rejecting it turns a tuning constant into random payment failures.
            val failures = verify(
                verdict(timestampMs = now - 120_000),
                context(maxTokenAgeMs = 120_000),
            )
            assertTrue(failures.none { it is BindingFailure.TokenTooOld }, "got $failures")
        }

        @Test
        fun `a token from the near future is tolerated as clock skew`() {
            // Google's clock and yours will disagree by seconds. That is not an attack.
            val failures = verify(verdict(timestampMs = now + 30_000))
            assertTrue(failures.isEmpty(), "got $failures")
        }

        @Test
        fun `a token from far in the future is rejected`() {
            val failures = verify(
                verdict(timestampMs = now + TokenBinding.MAX_CLOCK_SKEW_MS + 60_000),
            )
            val future = assertIs<BindingFailure.TokenFromTheFuture>(
                failures.first { it is BindingFailure.TokenFromTheFuture },
                "got $failures",
            )
            assertEquals(60_000, future.skewMs)
        }

        @Test
        fun `a future token is not also reported as too old`() {
            // A negative age must not underflow into the staleness branch.
            val failures = verify(verdict(timestampMs = now + 600_000))
            assertTrue(failures.none { it is BindingFailure.TokenTooOld }, "got $failures")
        }
    }

    // ------------------------------------------------------------------ reporting

    @Nested
    inner class Reporting {

        @Test
        fun `every binding failure is reported not just the first`() {
            // A partial diagnosis of a forged token is how you chase the wrong attack.
            val failures = verify(
                verdict(
                    packageName = "com.attacker.app",
                    nonceBase64 = "d3Jvbmc=",
                    timestampMs = now - 900_000,
                ),
            )
            assertEquals(3, failures.size, "got $failures")
        }
    }
}
