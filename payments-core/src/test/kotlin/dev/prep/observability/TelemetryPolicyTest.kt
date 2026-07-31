package dev.prep.observability

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * This suite IS the spec. The first group is the one that ships a customer's phone number
 * to a third-party APM vendor and keeps doing it for months.
 */
class TelemetryPolicyTest {

    private val salt = "deployment-specific-salt"

    private fun field(key: String, value: String, classification: FieldClass) =
        TelemetryField(key, value, classification)

    // ------------------------------------------------------------ per-field rules

    @Nested
    inner class Redaction {

        @Test
        fun `public fields survive verbatim`() {
            val r = TelemetryPolicy.redact(field("state", "PENDING", FieldClass.PUBLIC), salt)
            assertEquals("PENDING", assertIs<Redaction.Keep>(r).value)
        }

        @Test
        fun `internal ids survive verbatim`() {
            // Pseudonymous already. Removing them destroys your ability to debug one
            // specific failure, which is the entire point of having logs.
            val r = TelemetryPolicy.redact(field("payment_id", "pay_001", FieldClass.INTERNAL_ID), salt)
            assertEquals("pay_001", assertIs<Redaction.Keep>(r).value)
        }

        @Test
        fun `PII is pseudonymised not merely dropped`() {
            // Correlation without identification: you can see the same VPA across a
            // thousand failures without learning whose it is.
            val r = TelemetryPolicy.redact(field("vpa", "aditya@okhdfc", FieldClass.PII), salt)
            assertIs<Redaction.Pseudonymise>(r, "got $r")
        }

        @Test
        fun `pseudonymisation is stable for the same input`() {
            val a = TelemetryPolicy.redact(field("vpa", "aditya@okhdfc", FieldClass.PII), salt)
            val b = TelemetryPolicy.redact(field("vpa", "aditya@okhdfc", FieldClass.PII), salt)
            assertEquals(a, b, "unstable digests make correlation impossible")
        }

        @Test
        fun `pseudonymisation differs for different inputs`() {
            val a = TelemetryPolicy.redact(field("vpa", "a@okhdfc", FieldClass.PII), salt)
            val b = TelemetryPolicy.redact(field("vpa", "b@okhdfc", FieldClass.PII), salt)
            assertTrue(a != b, "both digested to $a")
        }

        @Test
        fun `the digest never contains the original value`() {
            val r = TelemetryPolicy.redact(field("phone", "9876543210", FieldClass.PII), salt)
            assertTrue(
                !assertIs<Redaction.Pseudonymise>(r).digest.contains("9876543210"),
                "got $r",
            )
        }

        @Test
        fun `the salt changes the digest`() {
            // An UNSALTED hash of a phone number is not a redaction: the space is ten
            // digits and enumerable in seconds. The salt is what makes it one.
            val a = TelemetryPolicy.redact(field("phone", "9876543210", FieldClass.PII), "salt-a")
            val b = TelemetryPolicy.redact(field("phone", "9876543210", FieldClass.PII), "salt-b")
            assertTrue(a != b, "an unsalted digest is reversible by enumeration; both gave $a")
        }

        @Test
        fun `cardholder data is dropped entirely never pseudonymised`() {
            // A digest of a PAN is still derived from a PAN, and the log store stays in
            // PCI scope. The only safe amount is none.
            val r = TelemetryPolicy.redact(field("pan", "4111111111111111", FieldClass.CARDHOLDER), salt)
            assertIs<Redaction.Drop>(r, "got $r")
        }

        @Test
        fun `dropping keeps a placeholder so the event shape survives`() {
            val r = TelemetryPolicy.redact(field("cvv", "123", FieldClass.CARDHOLDER), salt)
            assertTrue(assertIs<Redaction.Drop>(r).placeholder.isNotEmpty())
        }
    }

    // ----------------------------------------------------- allowlist, not denylist

    @Nested
    inner class UnknownKeysFailClosed {

        private val allowed = setOf("state", "payment_id", "vpa")

        @Test
        fun `an allowlisted public field appears`() {
            val out = TelemetryPolicy.sanitiseEvent(
                listOf(field("state", "PENDING", FieldClass.PUBLIC)),
                allowed,
                salt,
            )
            assertEquals("PENDING", out["state"])
        }

        @Test
        fun `a field whose key is not allowlisted is dropped entirely`() {
            // The field nobody classified is always the one added last week. A denylist
            // waves it through; an allowlist does not.
            val out = TelemetryPolicy.sanitiseEvent(
                listOf(field("customer_full_name", "A Kumar", FieldClass.PUBLIC)),
                allowed,
                salt,
            )
            assertTrue(out.isEmpty(), "got $out")
        }

        @Test
        fun `a misclassified new field is still dropped by the allowlist`() {
            // Defence in depth: someone marked a name PUBLIC. The key gate catches it
            // before the classification gets a say.
            val out = TelemetryPolicy.sanitiseEvent(
                listOf(field("payer_name", "A Kumar", FieldClass.PUBLIC)),
                allowed,
                salt,
            )
            assertTrue(out.isEmpty(), "got $out")
        }

        @Test
        fun `an allowlisted PII field is pseudonymised not passed through`() {
            // Allowlisting a key permits the field to appear, not to appear in the clear.
            val out = TelemetryPolicy.sanitiseEvent(
                listOf(field("vpa", "aditya@okhdfc", FieldClass.PII)),
                allowed,
                salt,
            )
            assertTrue(out["vpa"] != null && out["vpa"] != "aditya@okhdfc", "got $out")
        }

        @Test
        fun `a mixed event keeps only what it should`() {
            val out = TelemetryPolicy.sanitiseEvent(
                listOf(
                    field("state", "FAILED", FieldClass.PUBLIC),
                    field("payment_id", "pay_001", FieldClass.INTERNAL_ID),
                    field("vpa", "aditya@okhdfc", FieldClass.PII),
                    field("pan", "4111111111111111", FieldClass.CARDHOLDER),
                    field("device_imei", "35xxxxxxx", FieldClass.PII),
                ),
                allowed,
                salt,
            )
            assertEquals(setOf("state", "payment_id", "vpa"), out.keys)
            assertEquals("FAILED", out["state"])
            assertEquals("pay_001", out["payment_id"])
        }
    }

    // -------------------------------------------------------------- alert on rate

    @Nested
    inner class AlertOnStuckRateNotCrashes {

        private fun window(
            total: Int,
            stuck: Int = 0,
            declined: Int = 0,
            unresolved: Int = 0,
        ) = PaymentHealthWindow(
            windowMinutes = 15,
            totalPayments = total,
            stuckPayments = stuck,
            declinedPayments = declined,
            unresolvedAfterRetry = unresolved,
        )

        @Test
        fun `a healthy window is quiet`() {
            assertEquals(AlertDecision.Quiet, TelemetryPolicy.evaluate(window(total = 5_000)))
        }

        @Test
        fun `a low-volume window cannot produce a rate`() {
            // Three stuck out of four is 75% and means nothing at 3am on a Tuesday.
            val decision = TelemetryPolicy.evaluate(window(total = 4, stuck = 3))
            val insufficient = assertIs<AlertDecision.InsufficientVolume>(decision, "got $decision")
            assertEquals(TelemetryPolicy.MIN_VOLUME_FOR_RATE, insufficient.minimum)
        }

        @Test
        fun `a stuck rate above the warn threshold warns`() {
            val decision = TelemetryPolicy.evaluate(window(total = 1_000, stuck = 8))
            assertIs<AlertDecision.Warn>(decision, "got $decision")
        }

        @Test
        fun `a stuck rate above the page threshold pages`() {
            val decision = TelemetryPolicy.evaluate(window(total = 1_000, stuck = 30))
            val page = assertIs<AlertDecision.Page>(decision, "got $decision")
            assertEquals(0.03, page.stuckRate, 1e-9)
        }

        @Test
        fun `declines do not count toward stuck`() {
            // A decline is an ANSWER. The PSP told us no. Alerting on it pages you every
            // payday when insufficient-funds declines spike, and that is normal traffic.
            val decision = TelemetryPolicy.evaluate(window(total = 1_000, declined = 400))
            assertEquals(AlertDecision.Quiet, decision, "got $decision")
        }

        @Test
        fun `unresolved retries count as stuck`() {
            // Session 2's StopAndReconcile: we gave up retrying WITHOUT an answer. That is
            // money in an unknown state, which is exactly what stuck means.
            val decision = TelemetryPolicy.evaluate(window(total = 1_000, unresolved = 30))
            assertIs<AlertDecision.Page>(decision, "got $decision")
        }

        @Test
        fun `stuck and unresolved are summed not counted separately`() {
            // 15 + 15 out of 1000 is 3%, over the page threshold; neither alone would be.
            val decision = TelemetryPolicy.evaluate(window(total = 1_000, stuck = 15, unresolved = 15))
            assertIs<AlertDecision.Page>(decision, "got $decision")
        }

        @Test
        fun `high volume with a tiny absolute count stays quiet`() {
            // Count-based alerting pages you on Diwali because volume tripled. Rate holds.
            val decision = TelemetryPolicy.evaluate(window(total = 1_000_000, stuck = 900))
            assertEquals(AlertDecision.Quiet, decision, "got $decision")
        }
    }
}
