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

    private fun context(
        mode: IntegrityRequestMode = IntegrityRequestMode.CLASSIC,
        maxTokenAgeOverrideMs: Long? = null,
    ) = RequestContext(
        expectedPackageName = pkg,
        expectedNonceBase64 = nonce,
        amount = Money(100_00),
        requestMode = mode,
        maxTokenAgeOverrideMs = maxTokenAgeOverrideMs,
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
                context(IntegrityRequestMode.CLASSIC),
            )
            val old = assertIs<BindingFailure.TokenTooOld>(
                failures.first { it is BindingFailure.TokenTooOld },
                "got $failures",
            )
            assertEquals(300_000, old.ageMs)
            assertEquals(TokenBinding.CLASSIC_MAX_TOKEN_AGE_MS, old.maxAgeMs)
        }

        @Test
        fun `a token exactly at the age limit is still accepted`() {
            // The boundary must not reject: a token minted at the limit is legitimate,
            // and rejecting it turns a tuning constant into random payment failures.
            val failures = verify(
                verdict(timestampMs = now - TokenBinding.CLASSIC_MAX_TOKEN_AGE_MS),
                context(IntegrityRequestMode.CLASSIC),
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

    // ------------------------------------------------ regressions from the review

    @Nested
    inner class FreshnessDerivesFromRequestMode {

        @Test
        fun `a standard token is allowed to be minutes old`() {
            // Standard tokens are warmed and cached by design. A bound tuned for Classic
            // rejects perfectly valid ones, which reads to users as random payment
            // failures and to you as an outage with no cause.
            val failures = verify(
                verdict(timestampMs = now - 5 * 60_000),
                context(IntegrityRequestMode.STANDARD),
            )
            assertTrue(failures.isEmpty(), "got $failures")
        }

        @Test
        fun `the same token age is refused on the classic path`() {
            // One maxTokenAgeMs cannot be right for both modes. That is the whole point.
            val failures = verify(
                verdict(timestampMs = now - 5 * 60_000),
                context(IntegrityRequestMode.CLASSIC),
            )
            assertTrue(failures.any { it is BindingFailure.TokenTooOld }, "got $failures")
        }

        @Test
        fun `an override may tighten the mode bound`() {
            // A transfer large enough to justify paying for a fresher token.
            val failures = verify(
                verdict(timestampMs = now - 5 * 60_000),
                context(IntegrityRequestMode.STANDARD, maxTokenAgeOverrideMs = 30_000),
            )
            assertTrue(failures.any { it is BindingFailure.TokenTooOld }, "got $failures")
        }

        @Test
        fun `an override can never widen the mode bound`() {
            // The knob has no unsafe setting: asking for an hour on the Classic path still
            // gets you the Classic minute.
            assertEquals(
                TokenBinding.CLASSIC_MAX_TOKEN_AGE_MS,
                TokenBinding.maxTokenAgeMsFor(
                    context(IntegrityRequestMode.CLASSIC, maxTokenAgeOverrideMs = 60 * 60_000),
                ),
            )
        }

        @Test
        fun `each mode reports its own bound in the failure`() {
            val failures = verify(
                verdict(timestampMs = now - 30 * 60_000),
                context(IntegrityRequestMode.STANDARD),
            )
            val old = assertIs<BindingFailure.TokenTooOld>(
                failures.first { it is BindingFailure.TokenTooOld },
            )
            assertEquals(TokenBinding.STANDARD_MAX_TOKEN_AGE_MS, old.maxAgeMs)
        }
    }
}
