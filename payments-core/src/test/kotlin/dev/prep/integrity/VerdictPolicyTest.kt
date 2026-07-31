package dev.prep.integrity

import dev.prep.payments.Money
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * This suite IS the spec. Groups are ordered by how expensive the mistake is: the first
 * one locks paying customers out of their own money during a Google outage.
 */
class VerdictPolicyTest {

    private val pkg = "com.example.payments"
    private val nonce = "c2VydmVyLWdlbmVyYXRlZC1ub25jZQ=="

    private val smallAmount = Money(50_00)
    private val mediumAmount = Money(5_000_00)
    private val largeAmount = Money(1_00_000_00)

    private fun verdict(
        appRecognition: AppRecognitionVerdict = AppRecognitionVerdict.PLAY_RECOGNIZED,
        deviceIntegrity: DeviceIntegrity = DeviceIntegrity.Evaluated(
            setOf(DeviceRecognitionLabel.MEETS_DEVICE_INTEGRITY),
        ),
        licensing: LicensingVerdict = LicensingVerdict.LICENSED,
    ) = IntegrityVerdict(
        appRecognition = appRecognition,
        deviceIntegrity = deviceIntegrity,
        licensing = licensing,
        requestPackageName = pkg,
        nonceBase64 = nonce,
        timestampMs = 0,
    )

    private fun context(
        amount: Money,
        thresholds: RiskThresholds = RiskThresholds.DEFAULT,
    ) = RequestContext(
        expectedPackageName = pkg,
        expectedNonceBase64 = nonce,
        amount = amount,
        requestMode = IntegrityRequestMode.CLASSIC,
        thresholds = thresholds,
    )

    private fun evaluate(verdict: IntegrityVerdict, amount: Money) =
        VerdictPolicy.evaluate(verdict, context(amount))

    private fun labels(vararg l: DeviceRecognitionLabel) = DeviceIntegrity.Evaluated(l.toSet())

    // --------------------------------------------------- unknown is not failure

    @Nested
    inner class UnevaluatedMustNeverBlock {

        @Test
        fun `an unevaluated device is allowed for a small payment`() {
            // Play could not answer — outage, no network, exhausted quota, no GMS at all.
            // That is absence of evidence, not evidence of tampering.
            val decision = evaluate(verdict(deviceIntegrity = DeviceIntegrity.Unevaluated), smallAmount)
            assertIs<IntegrityDecision.Allow>(decision, "got $decision")
        }

        @Test
        fun `an unevaluated device is challenged not blocked for a large payment`() {
            val decision = evaluate(verdict(deviceIntegrity = DeviceIntegrity.Unevaluated), largeAmount)
            assertIs<IntegrityDecision.Challenge>(
                decision,
                "step up, but never refuse on a signal we failed to collect; got $decision",
            )
        }

        @Test
        fun `an unevaluated device is never blocked at any amount`() {
            listOf(smallAmount, mediumAmount, largeAmount, Money(10_00_00_000)).forEach { amount ->
                val decision = evaluate(verdict(deviceIntegrity = DeviceIntegrity.Unevaluated), amount)
                assertTrue(
                    decision !is IntegrityDecision.Block,
                    "a Google outage must not become a payments outage at $amount; got $decision",
                )
            }
        }

        @Test
        fun `an unevaluated app recognition is never blocked`() {
            val decision = evaluate(
                verdict(appRecognition = AppRecognitionVerdict.UNEVALUATED),
                largeAmount,
            )
            assertTrue(decision !is IntegrityDecision.Block, "got $decision")
        }

        @Test
        fun `an empty label set is treated differently from unevaluated`() {
            // Evaluated(empty) means Play looked and the device met nothing. That IS a
            // signal. Conflating the two is the bug this whole model exists to prevent.
            val evaluatedEmpty = evaluate(verdict(deviceIntegrity = labels()), largeAmount)
            val unevaluated = evaluate(
                verdict(deviceIntegrity = DeviceIntegrity.Unevaluated),
                largeAmount,
            )
            assertTrue(
                evaluatedEmpty::class != unevaluated::class,
                "'we looked and it failed' must outrank 'we could not look'; both gave $evaluatedEmpty",
            )
        }
    }

    // ------------------------------------------------------- affirmative tampering

    @Nested
    inner class RepackagedAppIsHostile {

        @Test
        fun `an unrecognised app version is blocked even for a trivial amount`() {
            // Something is running under our package name that Play does not recognise:
            // re-signed, patched, or repackaged. There is no benign reading.
            val decision = evaluate(
                verdict(appRecognition = AppRecognitionVerdict.UNRECOGNIZED_VERSION),
                smallAmount,
            )
            assertIs<IntegrityDecision.Block>(decision, "got $decision")
        }

        @Test
        fun `an unrecognised app version outranks a perfect device verdict`() {
            val decision = evaluate(
                verdict(
                    appRecognition = AppRecognitionVerdict.UNRECOGNIZED_VERSION,
                    deviceIntegrity = labels(DeviceRecognitionLabel.MEETS_STRONG_INTEGRITY),
                ),
                smallAmount,
            )
            assertIs<IntegrityDecision.Block>(decision, "got $decision")
        }
    }

    // ------------------------------------------------------------ scaling by stake

    @Nested
    inner class ResponseScalesWithAmount {

        @Test
        fun `a clean device is allowed at any amount`() {
            listOf(smallAmount, mediumAmount, largeAmount).forEach { amount ->
                val decision = evaluate(
                    verdict(deviceIntegrity = labels(DeviceRecognitionLabel.MEETS_STRONG_INTEGRITY)),
                    amount,
                )
                assertIs<IntegrityDecision.Allow>(decision, "at $amount; got $decision")
            }
        }

        @Test
        fun `a failing device is challenged below the low value ceiling`() {
            // A rooted enthusiast is a customer, not an attacker. Refusing their bus fare
            // is a support ticket you did not need.
            val decision = evaluate(verdict(deviceIntegrity = labels()), smallAmount)
            assertIs<IntegrityDecision.Challenge>(decision, "got $decision")
        }

        @Test
        fun `a failing device is blocked above the low value ceiling`() {
            val decision = evaluate(verdict(deviceIntegrity = labels()), largeAmount)
            assertIs<IntegrityDecision.Block>(decision, "got $decision")
        }

        @Test
        fun `basic integrity alone is allowed for ordinary amounts`() {
            // Basic can be reached by a rooted device, so it is weaker than DEVICE — but
            // it is not evidence of anything on its own.
            val decision = evaluate(
                verdict(deviceIntegrity = labels(DeviceRecognitionLabel.MEETS_BASIC_INTEGRITY)),
                mediumAmount,
            )
            assertIs<IntegrityDecision.Allow>(decision, "got $decision")
        }

        @Test
        fun `basic integrity alone is challenged above the high value threshold`() {
            val decision = evaluate(
                verdict(deviceIntegrity = labels(DeviceRecognitionLabel.MEETS_BASIC_INTEGRITY)),
                largeAmount,
            )
            assertIs<IntegrityDecision.Challenge>(decision, "got $decision")
        }

        @Test
        fun `an emulator is challenged for small amounts and blocked for large ones`() {
            assertIs<IntegrityDecision.Challenge>(
                evaluate(
                    verdict(deviceIntegrity = labels(DeviceRecognitionLabel.MEETS_VIRTUAL_INTEGRITY)),
                    smallAmount,
                ),
            )
            assertIs<IntegrityDecision.Block>(
                evaluate(
                    verdict(deviceIntegrity = labels(DeviceRecognitionLabel.MEETS_VIRTUAL_INTEGRITY)),
                    largeAmount,
                ),
            )
        }

        @Test
        fun `device integrity outranks a virtual label when both are present`() {
            // A real device that also reports virtual is still a real device.
            val decision = evaluate(
                verdict(
                    deviceIntegrity = labels(
                        DeviceRecognitionLabel.MEETS_DEVICE_INTEGRITY,
                        DeviceRecognitionLabel.MEETS_VIRTUAL_INTEGRITY,
                    ),
                ),
                largeAmount,
            )
            assertIs<IntegrityDecision.Allow>(decision, "got $decision")
        }

        @Test
        fun `the low value ceiling boundary is inclusive`() {
            val decision = evaluate(
                verdict(deviceIntegrity = labels()),
                RiskThresholds.DEFAULT.lowValueCeiling,
            )
            assertIs<IntegrityDecision.Challenge>(decision, "got $decision")
        }
    }

    // ------------------------------------------------------------------ licensing

    @Nested
    inner class Licensing {

        @Test
        fun `an unlicensed install escalates an otherwise clean verdict`() {
            // Sideloaded onto a clean device. Not proof of fraud, but worth a step-up
            // before large sums.
            val decision = evaluate(
                verdict(licensing = LicensingVerdict.UNLICENSED),
                largeAmount,
            )
            assertIs<IntegrityDecision.Challenge>(decision, "got $decision")
        }

        @Test
        fun `unevaluated licensing is not a signal`() {
            // Routine for free apps. Treating it as risk would challenge most of the base.
            val decision = evaluate(
                verdict(licensing = LicensingVerdict.UNEVALUATED),
                mediumAmount,
            )
            assertIs<IntegrityDecision.Allow>(decision, "got $decision")
        }

        @Test
        fun `an unlicensed install does not block a small payment`() {
            val decision = evaluate(
                verdict(licensing = LicensingVerdict.UNLICENSED),
                smallAmount,
            )
            assertTrue(decision !is IntegrityDecision.Block, "got $decision")
        }
    }

    // ------------------------------------------------ regressions from the review

    @Nested
    inner class RegressionsFromReview {

        @Test
        fun `an emulator that also meets basic is not treated more leniently`() {
            // {BASIC, VIRTUAL} is the ordinary Play-enabled emulator, not an exotic case.
            // If basic were checked first, adding the weaker VIRTUAL label would buy a MORE
            // permissive outcome -- an inversion that rewards emitting extra labels.
            val virtualOnly = evaluate(
                verdict(deviceIntegrity = labels(DeviceRecognitionLabel.MEETS_VIRTUAL_INTEGRITY)),
                largeAmount,
            )
            val virtualPlusBasic = evaluate(
                verdict(
                    deviceIntegrity = labels(
                        DeviceRecognitionLabel.MEETS_BASIC_INTEGRITY,
                        DeviceRecognitionLabel.MEETS_VIRTUAL_INTEGRITY,
                    ),
                ),
                largeAmount,
            )
            assertIs<IntegrityDecision.Block>(virtualOnly)
            assertIs<IntegrityDecision.Block>(
                virtualPlusBasic,
                "an extra weak label must never soften the verdict; got $virtualPlusBasic",
            )
        }

        @Test
        fun `emulator and rooted device give distinguishable reasons`() {
            // The fraud team reads these. An emulator at high value is usually a farm and
            // wants an investigation; a rooted phone is usually one customer and wants a
            // support macro. Same decision, different response.
            val emulator = evaluate(
                verdict(deviceIntegrity = labels(DeviceRecognitionLabel.MEETS_VIRTUAL_INTEGRITY)),
                largeAmount,
            ) as IntegrityDecision.Block
            val rooted = evaluate(verdict(deviceIntegrity = labels()), largeAmount)
                    as IntegrityDecision.Block
            assertTrue(
                emulator.reason != rooted.reason,
                "both said '${emulator.reason}'",
            )
        }

        @Test
        fun `sideloaded plus unevaluable device compounds below the high value line`() {
            // Two absences: no licensing evidence and no device evidence. That is an
            // attacker's test rig -- and also a Huawei user, which is why it challenges
            // rather than blocks.
            val decision = evaluate(
                verdict(
                    deviceIntegrity = DeviceIntegrity.Unevaluated,
                    licensing = LicensingVerdict.UNLICENSED,
                ),
                smallAmount,
            )
            assertIs<IntegrityDecision.Challenge>(decision, "got $decision")
        }

        @Test
        fun `sideloaded on a device that passed basic does not compound`() {
            // BASIC is positive evidence, weak but real -- Play looked and it passed
            // something. Compounding on it would challenge every sideloaded install on a
            // mid-range handset, which is routine traffic where sideloading is common.
            val decision = evaluate(
                verdict(
                    deviceIntegrity = labels(DeviceRecognitionLabel.MEETS_BASIC_INTEGRITY),
                    licensing = LicensingVerdict.UNLICENSED,
                ),
                smallAmount,
            )
            assertIs<IntegrityDecision.Allow>(decision, "got $decision")
        }

        @Test
        fun `thresholds come from the request not from a global constant`() {
            // Risk appetite is per-market and per-instrument. A stricter market refuses
            // what the default would have allowed, with no code change.
            val strict = RiskThresholds(
                lowValueCeiling = Money(10_00),
                highValueThreshold = Money(100_00),
            )
            val decision = VerdictPolicy.evaluate(
                verdict(deviceIntegrity = labels()),
                context(Money(50_00), thresholds = strict),
            )
            assertIs<IntegrityDecision.Block>(
                decision,
                "the default thresholds would have challenged this; got $decision",
            )
        }
    }
}
